//! 0.4.6: background JIT precompilation during loading.
//!
//! Target: the stale-cache demand manifest (see `cache::stale_manifest`).
//! When a build legitimately invalidates the JIT cache (codegen/helper
//! change), the previous cache file's record order is the previous
//! session's first-demand order -- almost exactly the sequence this boot
//! will request. Two little-core threads recompile those VAs ahead of
//! demand, overlapping loading I/O instead of serializing compilation on
//! the demand path behind `compile_lock`.
//!
//! Safety shape (the whole point):
//! - Compile OUTSIDE `compile_lock` (`compile_one` is pure: fresh Cranelift
//!   Context per call, only immutable OnceLock globals). Publish INSIDE
//!   the lock in batches of <=128 KiB / <=128 functions (memcpy + mprotect
//!   + insert, sub-ms). Cache appends happen after the lock is released,
//!   only by the publish winner. A demand can therefore only ever wait
//!   behind one small publish -- measured via `demand_lock_wait_*`.
//! - Only VAs that already compiled and executed in a previous version
//!   (the manifest). No `.pdata` sweep: a lowerer panic is `panic=abort`,
//!   and blind-compiling never-called functions would risk the process
//!   for dead code plus permanent arena RSS.
//! - Auto-gate: warm cache (loaded >= half the manifest), no/small
//!   manifest, staging off (JIT Compat), or env off = zero threads.
//! - Hard caps: 240 s active, 120 CPU-s, 24_576 published functions
//!   (env-tunable), 600 s wall window. Duty-cycle by phase from the
//!   present counter: 100% before the first present, 50% while presents
//!   crawl (<15 fps, the measured loading window), parked at >=25 fps
//!   sustained, resumed (1 thread, 50%) if fps collapses again inside
//!   the window, paused immediately in background.
//! - Kill-switches: `W64_JIT_PRECOMPILE=0` (or the launcher toggle, which
//!   also forces off in JIT Compat), `W64_JIT_PRECOMPILE_CAP` for the
//!   function cap. Cache format is unchanged.

use crate::cache;
use crate::decoder::MappedPe;
use crate::{compile_one, staging_target_bytes, CompileFail, JitEngine, StagedFn};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};

const BATCH_MAX_BYTES: usize = 128 * 1024;
const BATCH_MAX_FUNCS: usize = 128;
const SLICE_MS: u64 = 8;
const ACTIVE_CAP: Duration = Duration::from_secs(240);
const CPU_CAP_MS: u64 = 120_000;
const WALL_WINDOW: Duration = Duration::from_secs(600);
const DEFAULT_CAP_FUNCS: u64 = 24_576;
const MIN_MANIFEST: usize = 1000;

// ---------------------------------------------------------------------------
// Phase signal from the host (presents + paused), fed by w64_jit_precompile_note
// ---------------------------------------------------------------------------

struct PhaseState {
    presents: AtomicU64,
    paused: AtomicBool,
    /// fps estimate x10 from the last two note() samples (u64::MAX = unknown).
    fps_x10: AtomicU64,
    sample: Mutex<Option<(Instant, u64)>>,
    high_since: Mutex<Option<Instant>>,
    low_since: Mutex<Option<Instant>>,
    ever_parked: AtomicBool,
}

fn phase() -> &'static PhaseState {
    static PHASE: OnceLock<PhaseState> = OnceLock::new();
    PHASE.get_or_init(|| PhaseState {
        presents: AtomicU64::new(0),
        paused: AtomicBool::new(false),
        fps_x10: AtomicU64::new(u64::MAX),
        sample: Mutex::new(None),
        high_since: Mutex::new(None),
        low_since: Mutex::new(None),
        ever_parked: AtomicBool::new(false),
    })
}

pub fn note(presents: u64, paused: bool) {
    let ph = phase();
    ph.presents.store(presents, Ordering::Relaxed);
    ph.paused.store(paused, Ordering::Relaxed);
    let now = Instant::now();
    let mut sample = ph.sample.lock().unwrap();
    if let Some((t0, p0)) = *sample {
        let dt = now.duration_since(t0).as_secs_f64();
        if dt >= 0.5 {
            let fps = (presents.saturating_sub(p0) as f64) / dt;
            ph.fps_x10.store((fps * 10.0) as u64, Ordering::Relaxed);
            *sample = Some((now, presents));
            let mut high = ph.high_since.lock().unwrap();
            let mut low = ph.low_since.lock().unwrap();
            if fps >= 25.0 {
                if high.is_none() {
                    *high = Some(now);
                }
                *low = None;
            } else if fps < 10.0 {
                if low.is_none() {
                    *low = Some(now);
                }
                *high = None;
            } else {
                *high = None;
                *low = None;
            }
        }
    } else {
        *sample = Some((now, presents));
    }
}

#[derive(Clone, Copy, PartialEq)]
enum Duty {
    Full,   // before first present: game is in I/O/init
    Half,   // presents crawling: loading window
    Parked, // healthy fps sustained: do not compete with gameplay
    Paused, // background
}

fn current_duty() -> Duty {
    let ph = phase();
    if ph.paused.load(Ordering::Relaxed) {
        return Duty::Paused;
    }
    if ph.presents.load(Ordering::Relaxed) == 0 {
        return Duty::Full;
    }
    let fps_x10 = ph.fps_x10.load(Ordering::Relaxed);
    if fps_x10 == u64::MAX {
        return Duty::Half; // presents flowing, rate unknown yet
    }
    if fps_x10 >= 250 {
        let high = ph.high_since.lock().unwrap();
        if let Some(t) = *high {
            if t.elapsed() >= Duration::from_secs(10) {
                ph.ever_parked.store(true, Ordering::Relaxed);
                return Duty::Parked;
            }
        }
        return Duty::Half;
    }
    if fps_x10 < 150 {
        // Crawling. If we had parked and fps collapsed again, the caller
        // restricts resumption to one thread; duty itself is Half either way.
        return Duty::Half;
    }
    Duty::Half
}

fn resumed_after_park() -> bool {
    phase().ever_parked.load(Ordering::Relaxed)
}

// ---------------------------------------------------------------------------
// Shared run state / counters
// ---------------------------------------------------------------------------

struct Run {
    vas: Vec<u64>,
    next: AtomicUsize,
    published: AtomicU64,
    published_bytes: AtomicU64,
    dup_dropped: AtomicU64,
    skip_cached: AtomicU64,
    decode_err: AtomicU64,
    compile_err: AtomicU64,
    cpu_ms: AtomicU64,
    publish_max_us: AtomicU64,
    workers_left: AtomicUsize,
    stop_reason: Mutex<Option<&'static str>>,
    start: Instant,
    cap_funcs: u64,
    manifest_name: String,
    entries: usize,
}

impl Run {
    fn request_stop(&self, reason: &'static str) {
        let mut slot = self.stop_reason.lock().unwrap();
        if slot.is_none() {
            *slot = Some(reason);
        }
    }
    fn stop_requested(&self) -> bool {
        self.stop_reason.lock().unwrap().is_some()
    }
    fn progress(&self, eng: &JitEngine, tag: &str) {
        eprintln!(
            "[jit-pre] {tag} t={}s published={} dup_dropped={} skip_cached={} decode_err={} compile_err={} bytes={} cpu_ms={} publish_max_ms={:.2} demand_compiled={} demand_lock_wait_max_ms={:.2} demand_lock_wait_over5ms={} presents={} phase={}",
            self.start.elapsed().as_secs(),
            self.published.load(Ordering::Relaxed),
            self.dup_dropped.load(Ordering::Relaxed),
            self.skip_cached.load(Ordering::Relaxed),
            self.decode_err.load(Ordering::Relaxed),
            self.compile_err.load(Ordering::Relaxed),
            self.published_bytes.load(Ordering::Relaxed),
            self.cpu_ms.load(Ordering::Relaxed),
            self.publish_max_us.load(Ordering::Relaxed) as f64 / 1000.0,
            eng.compiled_count.load(Ordering::Relaxed),
            eng.demand_lock_wait_max_us.load(Ordering::Relaxed) as f64 / 1000.0,
            eng.demand_lock_wait_over5ms.load(Ordering::Relaxed),
            phase().presents.load(Ordering::Relaxed),
            match current_duty() {
                Duty::Full => "pre_present",
                Duty::Half => "loading",
                Duty::Parked => "parked",
                Duty::Paused => "background",
            },
        );
    }
}

// ---------------------------------------------------------------------------
// Thread placement: little cores + nice +10 (best effort, logged once)
// ---------------------------------------------------------------------------

fn pin_little_and_nice() -> String {
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        let mut caps: Vec<(usize, u64)> = Vec::new();
        for cpu in 0..64usize {
            let path = format!("/sys/devices/system/cpu/cpu{cpu}/cpu_capacity");
            if let Ok(txt) = std::fs::read_to_string(&path) {
                if let Ok(v) = txt.trim().parse::<u64>() {
                    caps.push((cpu, v));
                }
            }
        }
        let mut affinity = "none".to_string();
        if !caps.is_empty() {
            let min = caps.iter().map(|&(_, v)| v).min().unwrap();
            let max = caps.iter().map(|&(_, v)| v).max().unwrap();
            if min < max {
                let little: Vec<usize> =
                    caps.iter().filter(|&&(_, v)| v == min).map(|&(c, _)| c).collect();
                unsafe {
                    let mut set: libc::cpu_set_t = core::mem::zeroed();
                    libc::CPU_ZERO(&mut set);
                    for &c in &little {
                        libc::CPU_SET(c, &mut set);
                    }
                    if libc::sched_setaffinity(
                        0,
                        core::mem::size_of::<libc::cpu_set_t>(),
                        &set,
                    ) == 0
                    {
                        affinity = format!("little({little:?})");
                    } else {
                        affinity = "pin_failed".to_string();
                    }
                }
            } else {
                affinity = "none(same_capacity)".to_string();
            }
        }
        // nice is per-thread on Linux: setpriority needs our tid, not pid.
        let tid = unsafe { libc::syscall(libc::SYS_gettid) } as libc::id_t;
        let nice_rc = unsafe { libc::setpriority(libc::PRIO_PROCESS, tid, 10) };
        format!("affinity={affinity} nice={}", if nice_rc == 0 { "10" } else { "failed" })
    }
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    {
        "affinity=none nice=none".to_string()
    }
}

// ---------------------------------------------------------------------------
// Worker
// ---------------------------------------------------------------------------

fn worker(
    eng: &'static JitEngine,
    pe: Arc<MappedPe>,
    run: Arc<Run>,
    thread_idx: usize,
    gen: u64,
) {
    let placement = pin_little_and_nice();
    if thread_idx == 0 {
        eprintln!(
            "[jit-pre] start manifest={} entries={} threads={} cap={} {} duty=phase",
            run.manifest_name,
            run.entries,
            run.workers_left.load(Ordering::Relaxed),
            run.cap_funcs,
            placement,
        );
    }
    let mut batch: Vec<StagedFn> = Vec::new();
    let mut batch_bytes = 0usize;
    let mut active = Duration::ZERO;
    let mut last_progress = Instant::now();
    let mut last_progress_published = 0u64;

    let flush = |batch: &mut Vec<StagedFn>, batch_bytes: &mut usize| -> bool {
        if batch.is_empty() {
            return true;
        }
        let taken = core::mem::take(batch);
        *batch_bytes = 0;
        match eng.publish_precompiled(taken) {
            Ok((published, dup, bytes, hold_us)) => {
                run.published.fetch_add(published as u64, Ordering::Relaxed);
                run.dup_dropped.fetch_add(dup as u64, Ordering::Relaxed);
                run.published_bytes.fetch_add(bytes, Ordering::Relaxed);
                run.publish_max_us.fetch_max(hold_us, Ordering::Relaxed);
                true
            }
            Err(e) => {
                eprintln!("[jit-pre] publish failed err={e}; stopping precompile");
                run.request_stop("arena_failed");
                false
            }
        }
    };

    'outer: loop {
        if eng.pre_gen.load(Ordering::Relaxed) != gen {
            run.request_stop("reinit");
            break;
        }
        if run.stop_requested() {
            break;
        }
        if run.start.elapsed() > WALL_WINDOW {
            run.request_stop("window_expired");
            break;
        }
        if active > ACTIVE_CAP {
            run.request_stop("active_cap");
            break;
        }
        if run.cpu_ms.load(Ordering::Relaxed) > CPU_CAP_MS {
            run.request_stop("cpu_cap");
            break;
        }
        if run.published.load(Ordering::Relaxed) >= run.cap_funcs {
            run.request_stop("func_cap");
            break;
        }
        match current_duty() {
            Duty::Paused | Duty::Parked => {
                if !flush(&mut batch, &mut batch_bytes) {
                    break;
                }
                std::thread::sleep(Duration::from_millis(250));
                continue;
            }
            Duty::Half if thread_idx > 0 && resumed_after_park() => {
                // Resumption after a park is single-threaded by design.
                if !flush(&mut batch, &mut batch_bytes) {
                    break;
                }
                std::thread::sleep(Duration::from_millis(250));
                continue;
            }
            _ => {}
        }

        // One compile slice (<=8 ms of compilation), then duty sleep.
        let slice_start = Instant::now();
        loop {
            if batch_bytes >= BATCH_MAX_BYTES || batch.len() >= BATCH_MAX_FUNCS {
                if !flush(&mut batch, &mut batch_bytes) {
                    break 'outer;
                }
            }
            if run.published.load(Ordering::Relaxed) + batch.len() as u64 >= run.cap_funcs {
                break;
            }
            let idx = run.next.fetch_add(1, Ordering::Relaxed);
            if idx >= run.vas.len() {
                run.request_stop("queue_empty");
                break;
            }
            let va = run.vas[idx];
            if eng.nt_table.contains_quiet(va) {
                run.skip_cached.fetch_add(1, Ordering::Relaxed);
            } else {
                match compile_one(&pe, va, None) {
                    Ok(one) => {
                        batch_bytes += (one.staged.patched.len() + 15) & !15;
                        batch.push(one.staged);
                    }
                    Err(CompileFail::Decode(_)) => {
                        run.decode_err.fetch_add(1, Ordering::Relaxed);
                    }
                    Err(CompileFail::Compile(_)) | Err(CompileFail::Reloc(_)) => {
                        run.compile_err.fetch_add(1, Ordering::Relaxed);
                    }
                    Err(CompileFail::TooBig) => {}
                }
            }
            if slice_start.elapsed() >= Duration::from_millis(SLICE_MS) {
                break;
            }
        }
        let slice = slice_start.elapsed();
        active += slice;
        run.cpu_ms
            .fetch_add(slice.as_millis() as u64, Ordering::Relaxed);
        if batch_bytes >= BATCH_MAX_BYTES || batch.len() >= BATCH_MAX_FUNCS {
            if !flush(&mut batch, &mut batch_bytes) {
                break;
            }
        }
        if thread_idx == 0 {
            let published = run.published.load(Ordering::Relaxed);
            if last_progress.elapsed() >= Duration::from_secs(15)
                || published - last_progress_published >= 4096
            {
                run.progress(eng, "progress");
                last_progress = Instant::now();
                last_progress_published = published;
            }
        }
        if current_duty() == Duty::Half {
            std::thread::sleep(Duration::from_millis(SLICE_MS));
            active += Duration::from_millis(SLICE_MS);
        }
    }
    let _ = flush(&mut batch, &mut batch_bytes);
    if run.workers_left.fetch_sub(1, Ordering::Relaxed) == 1 {
        let reason = run
            .stop_reason
            .lock()
            .unwrap()
            .unwrap_or("queue_empty");
        eprintln!(
            "[jit-pre] end reason={reason} elapsed={}s published={} dup_dropped={} skip_cached={} decode_err={} compile_err={} bytes={} cpu_ms={} publish_max_ms={:.2} demand_compiled={} demand_lock_wait_max_ms={:.2} demand_lock_wait_over5ms={}",
            run.start.elapsed().as_secs(),
            run.published.load(Ordering::Relaxed),
            run.dup_dropped.load(Ordering::Relaxed),
            run.skip_cached.load(Ordering::Relaxed),
            run.decode_err.load(Ordering::Relaxed),
            run.compile_err.load(Ordering::Relaxed),
            run.published_bytes.load(Ordering::Relaxed),
            run.cpu_ms.load(Ordering::Relaxed),
            run.publish_max_us.load(Ordering::Relaxed) as f64 / 1000.0,
            eng.compiled_count.load(Ordering::Relaxed),
            eng.demand_lock_wait_max_us.load(Ordering::Relaxed) as f64 / 1000.0,
            eng.demand_lock_wait_over5ms.load(Ordering::Relaxed),
        );
    }
}

// ---------------------------------------------------------------------------
// Spawn with auto-gate
// ---------------------------------------------------------------------------

/// Entry point: the auto-gate includes scanning stale cache files for the
/// demand manifest (reloc validation over potentially several ~176 MiB
/// files on FUSE storage). That scan used to run synchronously inside
/// w64_jit_init, delaying the game entry even when precompilation then
/// turned out to be off (reason=no_manifest / warm_cache). Run the whole
/// gate on a short-lived spawner thread so boot never waits for it; the
/// workers themselves are unchanged. A re-init during the scan is caught
/// by the generation check before workers spawn (and again in workers).
pub fn maybe_spawn(
    eng: &'static JitEngine,
    pe: Arc<MappedPe>,
    cache_dir: String,
    cache_path: Option<PathBuf>,
    pe_sha16: String,
    pe_size: u64,
    loaded: usize,
    gen: u64,
) {
    let spawned = std::thread::Builder::new()
        .name("jit-pre-spawn".to_string())
        .spawn(move || {
            maybe_spawn_inner(eng, pe, cache_dir, cache_path, pe_sha16, pe_size, loaded, gen)
        });
    if let Err(e) = spawned {
        eprintln!("[jit-pre] off reason=spawn_gate_failed err={e}");
    }
}

fn maybe_spawn_inner(
    eng: &'static JitEngine,
    pe: Arc<MappedPe>,
    cache_dir: String,
    cache_path: Option<PathBuf>,
    pe_sha16: String,
    pe_size: u64,
    loaded: usize,
    gen: u64,
) {
    let raw = std::env::var("W64_JIT_PRECOMPILE").unwrap_or_default();
    let threads: usize = match raw.trim() {
        "0" => {
            eprintln!("[jit-pre] off reason=env_off (W64_JIT_PRECOMPILE=0)");
            return;
        }
        "" | "1" => 2,
        other => other.parse::<usize>().map(|v| v.clamp(1, 4)).unwrap_or(2),
    };
    if staging_target_bytes(eng.arena.page_size()) == 0 {
        eprintln!("[jit-pre] off reason=staging_off (JIT Compat / W64_JIT_STAGING=0)");
        return;
    }
    let Some(cache_path) = cache_path else {
        eprintln!("[jit-pre] off reason=no_cache");
        return;
    };
    if cache_dir.is_empty() {
        eprintln!("[jit-pre] off reason=no_cache_dir");
        return;
    }
    let Some((manifest_path, vas)) = cache::stale_manifest(
        std::path::Path::new(&cache_dir),
        &pe_sha16,
        pe_size,
        &cache_path,
        pe.code_lo,
        pe.code_hi,
    ) else {
        eprintln!("[jit-pre] off reason=no_manifest loaded={loaded}");
        return;
    };
    if vas.len() < MIN_MANIFEST {
        eprintln!(
            "[jit-pre] off reason=manifest_small entries={} loaded={loaded}",
            vas.len()
        );
        return;
    }
    if loaded * 2 >= vas.len() {
        eprintln!(
            "[jit-pre] off reason=warm_cache loaded={loaded} manifest={}",
            vas.len()
        );
        return;
    }
    let cap_funcs = std::env::var("W64_JIT_PRECOMPILE_CAP")
        .ok()
        .and_then(|v| v.trim().parse::<u64>().ok())
        .map(|v| v.clamp(1024, 65_536))
        .unwrap_or(DEFAULT_CAP_FUNCS);
    let manifest_name = manifest_path
        .file_name()
        .map(|n| n.to_string_lossy().into_owned())
        .unwrap_or_else(|| manifest_path.display().to_string());
    let entries = vas.len();
    let run = Arc::new(Run {
        vas,
        next: AtomicUsize::new(0),
        published: AtomicU64::new(0),
        published_bytes: AtomicU64::new(0),
        dup_dropped: AtomicU64::new(0),
        skip_cached: AtomicU64::new(0),
        decode_err: AtomicU64::new(0),
        compile_err: AtomicU64::new(0),
        cpu_ms: AtomicU64::new(0),
        publish_max_us: AtomicU64::new(0),
        workers_left: AtomicUsize::new(threads),
        stop_reason: Mutex::new(None),
        start: Instant::now(),
        cap_funcs,
        manifest_name,
        entries,
    });
    if eng.pre_gen.load(Ordering::Relaxed) != gen {
        eprintln!("[jit-pre] off reason=reinit_during_scan");
        return;
    }
    for idx in 0..threads {
        let pe = Arc::clone(&pe);
        let run_thread = Arc::clone(&run);
        let spawned = std::thread::Builder::new()
            .name(format!("jit-pre-{idx}"))
            .spawn(move || worker(eng, pe, run_thread, idx, gen));
        if let Err(e) = spawned {
            eprintln!("[jit-pre] spawn failed thread={idx} err={e}");
            run.workers_left.fetch_sub(1, Ordering::Relaxed);
        }
    }
}
