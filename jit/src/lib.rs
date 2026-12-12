//! Clean-room `libre2jit.a` entrypoint: on-device x86-64 -> ARM64/x86-64 Cranelift JIT
//! for multi-module Win64 PE images (zero copyrighted game bytes).

pub mod arena;
pub mod cache;
pub mod cpu;
pub mod decoder;
pub mod lower;
pub mod lower_ext;
pub mod memory;
pub mod sha256;

use crate::arena::{CodeTable, WxArena};
use crate::cache::{DiskCache, FLAG_EH};
use crate::cpu::*;
use crate::decoder::MappedPe;
use core::ffi::{c_char, c_void, CStr};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Mutex, OnceLock, RwLock};
use std::time::Instant;

/// Staging batch caps (see `find_or_compile`): bound the extra stall a
/// single demand-miss can add while filling one packed page with
/// not-yet-compiled `.pdata` neighbors. Whichever cap hits first flushes
/// the batch; the demanded function is always first in the batch and is
/// published by that same flush, so it never waits for a later one.
const STAGING_MAX_FUNCS: usize = 24;
const STAGING_MAX_SCAN: usize = 256;
const STAGING_MAX_SPEC_INSNS: usize = 8192;
const STAGING_MAX_SPEC_ONE_INSNS: usize = 1024;
const STAGING_SPEC_BUDGET_MS: u128 = 3;

/// Staging target in bytes, from `W64_JIT_STAGING` (read once, logged once):
/// unset/`1` = one host page (16 KiB on the target device, so a full batch
/// packs into a single page instead of one page per function), `0` = off
/// (exact old `emit_live` page-per-function path), any other number =
/// explicit byte target clamped to [4 KiB, 256 KiB].
fn staging_target_bytes(page_size: usize) -> usize {
    static TARGET: OnceLock<usize> = OnceLock::new();
    *TARGET.get_or_init(|| {
        let raw = std::env::var("W64_JIT_STAGING").unwrap_or_default();
        let target = match raw.trim() {
            "" | "1" => page_size,
            "0" => 0,
            other => other
                .parse::<usize>()
                .map(|v| v.clamp(4096, 256 * 1024))
                .unwrap_or(page_size),
        };
        eprintln!(
            "[jit] staging mode={} target_bytes={} page_size={} (W64_JIT_STAGING={raw:?}; 0=emit_live page-per-function)",
            if target == 0 { "off" } else { "batch" },
            target,
            page_size
        );
        target
    })
}

/// One function staged in heap (RW, non-executable) waiting for the batch
/// publish. `unpatched` is kept only for speculative neighbors so their
/// disk-cache record is appended after a successful publish, in the exact
/// same record format as a demanded compile (cache format unchanged).
struct StagedFn {
    va: u64,
    has_eh: bool,
    patched: Vec<u8>,
    unpatched: Option<lower::CompiledCode>,
}

struct JitEngine {
    images: RwLock<Vec<MappedPe>>,
    nt_table: CodeTable,
    arena: WxArena,
    compile_lock: Mutex<()>,
    cache: RwLock<Option<DiskCache>>,
    compiled_count: AtomicU64,
    cache_loaded_count: AtomicU64,
    staging_batches: AtomicU64,
    staging_funcs: AtomicU64,
    staging_spec_funcs: AtomicU64,
    staging_bytes: AtomicU64,
    staging_pages_saved_est: AtomicU64,
}

impl JitEngine {
    fn new() -> Self {
        Self {
            images: RwLock::new(Vec::new()),
            nt_table: CodeTable::new(),
            arena: WxArena::new(),
            compile_lock: Mutex::new(()),
            cache: RwLock::new(None),
            compiled_count: AtomicU64::new(0),
            cache_loaded_count: AtomicU64::new(0),
            staging_batches: AtomicU64::new(0),
            staging_funcs: AtomicU64::new(0),
            staging_spec_funcs: AtomicU64::new(0),
            staging_bytes: AtomicU64::new(0),
            staging_pages_saved_est: AtomicU64::new(0),
        }
    }

    #[inline(always)]
    pub(crate) fn nt_fast_lookup(&self, target: u64) -> Option<(SeNtFn64, bool)> {
        if let Some(hit) = self.nt_table.get_tagged(target) {
            return Some(hit);
        }
        self.find_or_compile(target)
    }

    fn find_or_compile(&self, target: u64) -> Option<(SeNtFn64, bool)> {
        if let Some(hit) = self.nt_table.get_tagged(target) {
            return Some(hit);
        }

        let _guard = self.compile_lock.lock().unwrap();
        if let Some(hit) = self.nt_table.get_tagged(target) {
            return Some(hit);
        }

        let imgs = self.images.read().unwrap();
        let pe = imgs.iter().find(|p| p.contains_code(target))?;
        let has_eh = pe.is_eh_entry(target);

        let decoded = match decoder::decode_function(pe, target, 0) {
            Ok(d) => d,
            Err(e) => {
                eprintln!("[jit] decode_err target=0x{target:x} err={e}");
                return None;
            }
        };

        let compiled = match lower::compile_function(&decoded, 0, true) {
            Ok(c) => c,
            Err(e) => {
                eprintln!("[jit] compile_err target=0x{target:x} err={e}");
                return None;
            }
        };

        // Persist unpatched template bytes + relocs to on-device cache before patching.
        if let Ok(cache_guard) = self.cache.read() {
            if let Some(ref dc) = *cache_guard {
                let flags = if has_eh { FLAG_EH } else { 0 };
                dc.append(target, flags, &compiled);
            }
        }

        let mut patched = compiled.bytes;
        if let Err(e) = lower::patch_relocs(&mut patched, &compiled.relocs) {
            eprintln!("[jit] reloc_err target=0x{target:x} err={e}");
            return None;
        }

        // Staging batch publish (default) vs page-per-function emit_live.
        // A pure demand staging queue cannot pack anything here: the caller
        // executes the function as soon as find_or_compile returns, so
        // "flush when a thread needs it" would flush a batch of one, and
        // "wait until the batch fills" would stall gameplay (worst case
        // serially, one timeout per new function in a call chain). Instead
        // the batch is filled speculatively, under the compile_lock we
        // already hold, with the next not-yet-compiled `.pdata` neighbors
        // of the demanded function, then flushed immediately: the demanded
        // function never waits for a future batch, neighbors that get
        // called later are already packed, and neighbors never called cost
        // only their packed bytes (not a page each). If every neighbor is
        // already compiled (warm area) the batch is just the demanded
        // function in a fresh sealed page: same RSS as emit_live, no worse.
        let target_bytes = staging_target_bytes(self.arena.page_size());
        if target_bytes == 0 || patched.len() >= target_bytes {
            // Kill-switch off, or the function already fills the target on
            // its own (packing gain ~0): exact old path.
            return self.publish_live(target, has_eh, &patched, decoded.instructions.len());
        }

        let aligned = |n: usize| (n + 15) & !15;
        let mut batch: Vec<StagedFn> = vec![StagedFn {
            va: target,
            has_eh,
            patched,
            unpatched: None, // demanded record already appended above
        }];
        let mut batch_bytes = aligned(batch[0].patched.len());
        let spec_start = Instant::now();
        let mut spec_insns = 0usize;
        let mut scanned = 0usize;
        // First `.pdata` entry strictly after the demanded VA; ranges are
        // sorted and non-overlapping, so these are distinct functions.
        let start_idx = pe.pdata.partition_point(|&(lo, _)| lo <= target);
        for &(va, _hi) in pe.pdata.iter().skip(start_idx) {
            if batch.len() >= STAGING_MAX_FUNCS
                || batch_bytes >= target_bytes
                || scanned >= STAGING_MAX_SCAN
                || spec_start.elapsed().as_millis() >= STAGING_SPEC_BUDGET_MS
            {
                break;
            }
            scanned += 1;
            if va == target || self.nt_table.contains_quiet(va) {
                continue;
            }
            let Ok(dec) = decoder::decode_function(pe, va, 0) else {
                continue;
            };
            let n_insns = dec.instructions.len();
            if n_insns > STAGING_MAX_SPEC_ONE_INSNS
                || spec_insns + n_insns > STAGING_MAX_SPEC_INSNS
            {
                continue;
            }
            let Ok(comp) = lower::compile_function(&dec, 0, true) else {
                continue;
            };
            let mut bytes = comp.bytes.clone();
            if lower::patch_relocs(&mut bytes, &comp.relocs).is_err() {
                continue;
            }
            spec_insns += n_insns;
            batch_bytes += aligned(bytes.len());
            batch.push(StagedFn {
                va,
                has_eh: pe.is_eh_entry(va),
                patched: bytes,
                unpatched: Some(comp),
            });
        }

        // Publish: heap staging (RW) -> fresh page-aligned arena pages
        // flipped RW -> copy -> RX + icache flush inside emit_batch, which
        // seals the tail page. No page holding published code is ever
        // flipped, and no table entry points into staging or into a page
        // in transition: insert_tagged (Release) runs only after the RX
        // flip, so lock-free lookup sees either nothing (and waits on
        // compile_lock, then re-checks) or a complete executable pointer.
        let slices: Vec<&[u8]> = batch.iter().map(|f| f.patched.as_slice()).collect();
        let ptrs = match self.arena.emit_batch(&slices) {
            Ok(p) => p,
            Err(e) => {
                // Speculative neighbors are dropped unpublished (and not
                // appended to the disk cache); the demanded function falls
                // back to the old page-per-function path.
                eprintln!(
                    "[jit] staging emit_batch failed target=0x{target:x} batch={} err={e}; falling back to emit_live",
                    batch.len()
                );
                return self.publish_live(
                    target,
                    has_eh,
                    &batch[0].patched,
                    decoded.instructions.len(),
                );
            }
        };
        let page = self.arena.page_size() as u64;
        let live_pages: u64 = batch
            .iter()
            .map(|f| (f.patched.len() as u64 + page - 1) / page)
            .sum();
        let packed_pages = (batch_bytes as u64 + page - 1) / page;
        for (f, ptr) in batch.iter().zip(ptrs.iter()) {
            let func: SeNtFn64 = unsafe { core::mem::transmute(*ptr) };
            self.nt_table.insert_tagged(f.va, func, f.has_eh);
        }
        // Persist speculative neighbors in the unchanged cache format, now
        // that they are published; next boot loads them packed as usual.
        if batch.len() > 1 {
            if let Ok(cache_guard) = self.cache.read() {
                if let Some(ref dc) = *cache_guard {
                    for f in batch.iter().skip(1) {
                        if let Some(comp) = &f.unpatched {
                            dc.append(f.va, if f.has_eh { FLAG_EH } else { 0 }, comp);
                        }
                    }
                }
            }
        }
        self.staging_batches.fetch_add(1, Ordering::Relaxed);
        self.staging_funcs
            .fetch_add(batch.len() as u64, Ordering::Relaxed);
        self.staging_spec_funcs
            .fetch_add((batch.len() - 1) as u64, Ordering::Relaxed);
        self.staging_bytes
            .fetch_add(batch_bytes as u64, Ordering::Relaxed);
        self.staging_pages_saved_est.fetch_add(
            live_pages.saturating_sub(packed_pages),
            Ordering::Relaxed,
        );
        let prev = self
            .compiled_count
            .fetch_add(batch.len() as u64, Ordering::Relaxed);
        let n = prev + batch.len() as u64;
        if n <= 8 || prev == 0 || prev.leading_zeros() != n.leading_zeros() {
            eprintln!(
                "[jit] compiled count={n} target=0x{target:x} insns={} bytes={} eh={} staging_batches={} staging_funcs={} staging_spec={} staging_bytes={} staging_pages_saved_est={}",
                decoded.instructions.len(),
                batch[0].patched.len(),
                has_eh as u8,
                self.staging_batches.load(Ordering::Relaxed),
                self.staging_funcs.load(Ordering::Relaxed),
                self.staging_spec_funcs.load(Ordering::Relaxed),
                self.staging_bytes.load(Ordering::Relaxed),
                self.staging_pages_saved_est.load(Ordering::Relaxed),
            );
        }
        let func: SeNtFn64 = unsafe { core::mem::transmute(ptrs[0]) };
        Some((func, has_eh))
    }

    /// Old page-per-function publish, kept as kill-switch/fallback path.
    /// Concurrent-safe W^X emit: never toggles PROT_EXEC off any page with
    /// live code (emit_live always starts on an unused page).
    fn publish_live(
        &self,
        target: u64,
        has_eh: bool,
        patched: &[u8],
        insns: usize,
    ) -> Option<(SeNtFn64, bool)> {
        let ptr = match self.arena.emit_live(patched) {
            Ok(p) => p,
            Err(e) => {
                eprintln!("[jit] arena_err target=0x{target:x} err={e}");
                return None;
            }
        };
        let func: SeNtFn64 = unsafe { core::mem::transmute(ptr) };
        self.nt_table.insert_tagged(target, func, has_eh);
        let n = self.compiled_count.fetch_add(1, Ordering::Relaxed) + 1;
        if n <= 8 || (n & (n - 1)) == 0 {
            eprintln!(
                "[jit] compiled count={n} target=0x{target:x} insns={insns} bytes={} eh={}",
                patched.len(),
                has_eh as u8
            );
        }
        Some((func, has_eh))
    }
}

static ENGINE: OnceLock<JitEngine> = OnceLock::new();

fn engine() -> &'static JitEngine {
    ENGINE.get_or_init(JitEngine::new)
}

#[inline(always)]
pub(crate) fn nt_fast_lookup_global(entry: u64) -> Option<(SeNtFn64, bool)> {
    engine().nt_fast_lookup(entry)
}

// ============================================================================
// Clean-room C ABI (`runtime/src/w64_jit.h`)
// ============================================================================

#[no_mangle]
pub unsafe extern "C" fn w64_jit_lookup_host_pc(host_pc: usize, off_out: *mut usize) -> u64 {
    if let Some(eng) = ENGINE.get() {
        let (va, off) = eng.nt_table.lookup_host_pc(host_pc);
        if !off_out.is_null() {
            *off_out = off;
        }
        return va;
    }
    0
}

#[no_mangle]
pub extern "C" fn w64_jit_lookup_stats(hits_out: *mut u64, miss_out: *mut u64, slow_out: *mut u64) {
    if let Some(eng) = ENGINE.get() {
        let (hits, miss, slow) = eng.nt_table.lookup_stats();
        unsafe {
            if !hits_out.is_null() {
                *hits_out = hits;
            }
            if !miss_out.is_null() {
                *miss_out = miss;
            }
            if !slow_out.is_null() {
                *slow_out = slow;
            }
        }
    }
}

#[no_mangle]
pub unsafe extern "C" fn w64_jit_set_eh_hook(eh_call_fn: *mut c_void) {
    memory::EH_CALL_HOOK.store(eh_call_fn, Ordering::Release);
}

#[no_mangle]
pub unsafe extern "C" fn w64_jit_init(
    image_base: u64,
    image_bytes: *const u8,
    image_size: usize,
    cache_dir: *const c_char,
) -> i32 {
    if image_bytes.is_null() || image_size == 0 {
        return -1;
    }
    let eng = engine();
    let pe = MappedPe::from_memory(image_base, image_bytes, image_size);
    let pe_slice = core::slice::from_raw_parts(image_bytes, image_size);
    /* Hash the first executable (.text) section only so runtime IAT patching with
     * host ASLR data-import addresses never invalidates the persistent disk cache. */
    let mut hash_slice = pe_slice;
    if pe_slice.len() >= 0x40 {
        let pe_off = u32::from_le_bytes([pe_slice[0x3c], pe_slice[0x3d], pe_slice[0x3e], pe_slice[0x3f]]) as usize;
        if pe_off + 24 <= pe_slice.len() {
            let nsecs = u16::from_le_bytes([pe_slice[pe_off + 6], pe_slice[pe_off + 7]]) as usize;
            let opt_sz = u16::from_le_bytes([pe_slice[pe_off + 20], pe_slice[pe_off + 21]]) as usize;
            let sec_base = pe_off + 24 + opt_sz;
            for i in 0..nsecs {
                let so = sec_base + i * 40;
                if so + 40 > pe_slice.len() { break; }
                let ch = u32::from_le_bytes([pe_slice[so + 36], pe_slice[so + 37], pe_slice[so + 38], pe_slice[so + 39]]);
                if (ch & 0x2000_0000) != 0 {
                    let vs = u32::from_le_bytes([pe_slice[so + 8], pe_slice[so + 9], pe_slice[so + 10], pe_slice[so + 11]]) as usize;
                    let va = u32::from_le_bytes([pe_slice[so + 12], pe_slice[so + 13], pe_slice[so + 14], pe_slice[so + 15]]) as usize;
                    let end = va.saturating_add(vs).min(pe_slice.len());
                    if end > va {
                        hash_slice = &pe_slice[va..end];
                        break;
                    }
                }
            }
        }
    }
    let pe_sha16 = sha256::sha256_hex_prefix(hash_slice, 8);

    eng.nt_table.clear();
    let cache_dir_str = if !cache_dir.is_null() {
        CStr::from_ptr(cache_dir).to_str().unwrap_or("")
    } else {
        ""
    };
    let (dc, loaded) = DiskCache::open_and_load(
        cache_dir_str,
        &pe_sha16,
        image_size as u64,
        &eng.arena,
        &eng.nt_table,
    );
    eng.cache_loaded_count.store(loaded as u64, Ordering::Relaxed);
    *eng.cache.write().unwrap() = dc;

    eprintln!(
        "[jit] init base=0x{:x} size=0x{:x} code=0x{:x}..0x{:x} pdata={} eh={} cached={} sha16={}",
        pe.base,
        pe.size,
        pe.code_lo,
        pe.code_hi,
        pe.pdata.len(),
        pe.eh_funcs.len(),
        loaded,
        pe_sha16
    );
    let mut imgs = eng.images.write().unwrap();
    imgs.clear();
    imgs.push(pe);
    0
}

#[no_mangle]
pub extern "C" fn w64_jit_cache_sync() {
    if let Some(eng) = ENGINE.get() {
        if let Ok(cache_guard) = eng.cache.read() {
            if let Some(ref dc) = *cache_guard {
                dc.sync();
            }
        }
    }
}

#[no_mangle]
pub unsafe extern "C" fn w64_jit_add_image(
    image_base: u64,
    image_bytes: *const u8,
    image_size: usize,
) -> i32 {
    if image_bytes.is_null() || image_size == 0 {
        return -1;
    }
    let eng = engine();
    let pe = MappedPe::from_memory(image_base, image_bytes, image_size);
    eprintln!(
        "[jit] add_image base=0x{:x} size=0x{:x} code=0x{:x}..0x{:x} pdata={} eh={}",
        pe.base,
        pe.size,
        pe.code_lo,
        pe.code_hi,
        pe.pdata.len(),
        pe.eh_funcs.len()
    );
    eng.images.write().unwrap().push(pe);
    0
}

#[no_mangle]
pub unsafe extern "C" fn w64_jit_call(c: *mut SeCpu, mut target: u64) -> i32 {
    if c.is_null() {
        return SE_TARGET;
    }
    let eng = engine();
    loop {
        let Some((func, has_eh)) = eng.nt_fast_lookup(target) else {
            if let Some(disp) = (*c).dispatch {
                return disp(c, target);
            }
            (*c).rip = target;
            (*c).error = SE_TARGET;
            return SE_TARGET;
        };
        let rc = memory::invoke_jit(c, target, func, has_eh);
        if rc == SE_TAIL_PENDING && (*c).error == SE_OK {
            target = (*c).rip;
            continue;
        }
        return rc;
    }
}

/// Direct continuation entry (skips EH push since caller's landing pad is already active).
#[no_mangle]
pub unsafe extern "C" fn w64_jit_call_raw(c: *mut SeCpu, mut target: u64) -> i32 {
    if c.is_null() {
        return SE_TARGET;
    }
    let eng = engine();
    let Some((func, _)) = eng.nt_fast_lookup(target) else {
        (*c).rip = target;
        (*c).error = SE_TARGET;
        return SE_TARGET;
    };
    let mut rc = func(c);
    while rc == SE_TAIL_PENDING && (*c).error == SE_OK {
        target = (*c).rip;
        let Some((f2, eh2)) = eng.nt_fast_lookup(target) else {
            if let Some(disp) = (*c).dispatch {
                return disp(c, target);
            }
            (*c).rip = target;
            (*c).error = SE_TARGET;
            return SE_TARGET;
        };
        rc = memory::invoke_jit(c, target, f2, eh2);
    }
    rc
}

#[no_mangle]
pub extern "C" fn w64_jit_stats(compiled_out: *mut u64, cached_out: *mut u64) {
    let eng = engine();
    if !compiled_out.is_null() {
        unsafe { *compiled_out = eng.compiled_count.load(Ordering::Relaxed); }
    }
    if !cached_out.is_null() {
        unsafe { *cached_out = eng.cache_loaded_count.load(Ordering::Relaxed); }
    }
}
