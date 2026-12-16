package ch.plum.re7recomp;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.database.Cursor;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.provider.OpenableColumns;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Enumeration;
import java.util.Map;
import java.util.zip.ZipFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import java.util.zip.ZipInputStream;

/**
 * Start screen for Project Biohazard (RE Engine 2017): locates or imports PC game data
 * (including removable SD cards via getExternalFilesDirs), manages Vulkan drivers
 * (Auto / Bundled Turnip / System / Custom .zip/.so), saves, presets, and launches the game.
 */
public class Launcher extends Activity {
    private static final int PICK_FOLDER = 1, PICK_PACK = 2, PICK_DRIVER = 3, EXPORT_LOG = 4, PICK_CACHE = 5, EXPORT_SAVES = 6;
    private static final String CACHE_ZIP_NAME = "re7_mali_cache.zip";
    // Owner-uploaded ready-made Mali cache (283 MB ZIP) on Google Drive.
    private static final String CACHE_DRIVE_FILE_ID = "1jRY9UjiZwzTXjuXEOo3lFSQ8_vh1zvay";
    private static final long CACHE_DOWNLOAD_EXPECTED_BYTES = 283L * 1024L * 1024L;
    private static final String PREF_CACHE_ZIP_ATTEMPT = "cache_zip_auto_attempt";
    private static final long MAX_CACHE_ZIP_BYTES = 2L * 1024L * 1024L * 1024L;
    private static final long MAX_CACHE_EXTRACTED_BYTES = 2L * 1024L * 1024L * 1024L;
    private static final long MAX_CACHE_FILE_BYTES = 1536L * 1024L * 1024L;
    private static final int MAX_CACHE_ENTRIES = 4096; // extracted cache entries only
    // A whole app-data ZIP is accepted and its non-cache entries are skipped,
    // so the total scanned entries get their own, larger bound. Skipped
    // entries extract nothing; the compressed-size and extracted-bytes limits
    // below still bound the actual work and disk use.
    private static final int MAX_CACHE_ZIP_ENTRIES = 65536;
    static final String PREFS = "re7recomp";
    static final String PREF_RES = "res_mode";     // 540 | 720 | 900 | 1080 | native
    static final String PREF_PRESET = "gfx_preset"; // low | balanced | high
    static final String PREF_FPS = "fps_cap";      // 30 | 48 | 60
    static final String PREF_TOUCH = "touch_mode"; // auto | on | off
    static final String PREF_FPS_HUD = "fps_hud";
    static final String PREF_ADRENO_TURBO = "adreno_turbo";
    static final String PREF_PERF_LOG = "perf_log"; // opt-in, default off (0.4.4); a stored value is always respected
    static final String PREF_JIT_COMPAT = "jit_compat"; // true = pre-0.4.4 JIT (full reload, no staging pack); default off
    static final String PREF_JIT_PRECOMPILE = "jit_precompile"; // default ON (0.4.6): background precompile of stale-cache manifest; forced off in JIT Compat
    static final String PREF_JIT_PRECOMPILE_ALL = "jit_precompile_all"; // opt-in .pdata sweep, resumable; default OFF
    static final String PREF_RES_IDX_FIX = "res_idx_fix"; // default ON (0.4.5): patch FullScreenDisplayMode to the render-mode index in a preserved config; off = kill-switch
    static final String PREF_CPU_CORES = "cpu_cores";         // auto | 6 | 4 | 8
    static final String PREF_SHADER_THREADS = "shader_threads"; // 2 | 4
    static final String PREF_ASPECT = "aspect_mode";          // full | 16_9 | 16_10 | 4_3
    static final String PREF_INTERLACED = "interlaced_mode";  // auto | on | off
    static final String PREF_GPU_PROF = "gpu_prof";
    static final String PREF_FRAME_QUEUE = "frame_queue";     // 1 | 2 | 3
    static final String PREF_TBDR_SAFE = "tbdr_safe";         // true | false
    static final String PREF_DXVK_VER = "dxvk_ver";           // 1.9.2 | 2.6.9 | 1.10.3-async
    static final String PREF_DXVK_ASYNC = "dxvk_async";       // gpl_async | async | off
    static final String PREF_VRAM_MB = "vram_mb";             // auto | 1800 | 2048 | 3072 | 4096 | 6144; first-run default 2048 (0.4.7 Mali), saved value always respected
    static final String PREF_RUMBLE = "rumble_mode";          // 3=both | 1=gamepad | 2=phone | 0=off
    static final String PREF_MOUSE_SENS = "mouse_sens";       // float 0.5..2.0
    static final String PREF_THERMAL_ADAPTIVE = "thermal_adaptive"; // opt-in, default OFF (A2): lower live pacer cap at MODERATE/SEVERE thermal status; telemetry logged either way
    static final String PREF_TOUCH_OPACITY = "touch_opacity"; // float 0.3..1.0
    static final String PREF_TOUCH_SCALE = "touch_scale";     // float 0.8..1.3

    private TextView status, helpView;
    private ProgressBar bar;
    private Button play, importBtn, packBtn, cancelBtn;
    private Button maliPresetBtn, presetBtn, resBtn, fpsBtn, touchBtn, drvBtn, importDrvBtn, removeDrvBtn, clearJitBtn, clearDxvkBtn, clearMesaBtn, copyLogBtn, exportLogBtn, importCacheBtn, downloadCacheBtn, summaryBtn, backupSavesBtn;
    private Button hudBtn, turboBtn, perfLogBtn, thermalBtn, jitCompatBtn, jitPrecompileBtn, jitPrecompileAllBtn, resIdxFixBtn, cpuBtn, shaderBtn, aspectBtn, interlacedBtn, gpuProfBtn, frameQueueBtn, tbdrSafeBtn;
    private long clearArmUntilMs; private int clearArmWhich; // 1=JIT 2=DXVK 3=Mesa; 2-tap confirm for cache clears
    private Button dxvkBtn, asyncBtn, vramBtn, rumbleBtn;
    private Button heroProfileBtn, heroCacheBtn, heroSettingsBtn, heroExportBtn;
    private TextView heroGpuPill, heroDriverPill, heroCachePill;
    private View advancedPanel;
    static final String PREF_HERO_PROFILE = "hero_profile"; // mali_g99 | balanced | custom
    private android.os.ParcelFileDescriptor packFd;
    private GameImporter importer;
    private volatile boolean cacheImporting;
    private volatile boolean cacheImportCancel;
    private volatile boolean cacheImportEmbedded;
    private volatile HttpURLConnection cacheDownloadConnection;
    private boolean pendingAutostart;
    private final Handler ui = new Handler(Looper.getMainLooper());

    /** All mounted app-specific game directories (internal + removable SD cards). */
    static List<File> allImportDirs(Activity a) {
        List<File> out = new ArrayList<>();
        File[] ext = a.getExternalFilesDirs(null);
        if (ext != null) {
            for (File f : ext) {
                if (f != null && Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState(f))) {
                    out.add(new File(f, "game"));
                }
            }
        }
        if (out.isEmpty()) {
            File def = a.getExternalFilesDir(null);
            if (def != null) out.add(new File(def, "game"));
        }
        return out;
    }

    /** All mounted OBB directories (internal + removable SD cards). */
    static List<File> allObbDirs(Activity a) {
        List<File> out = new ArrayList<>();
        File[] obbs = a.getObbDirs();
        if (obbs != null) {
            for (File f : obbs) {
                if (f != null && Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState(f))) {
                    out.add(f);
                }
            }
        }
        return out;
    }

    /** Preferred import destination: mounted volume with the most free space (prefers SD card for 23.5 GB PAK). */
    static File bestImportDir(Activity a) {
        List<File> dirs = allImportDirs(a);
        File best = dirs.get(0);
        long bestFree = GameImporter.freeBytes(best);
        for (int i = 1; i < dirs.size(); i++) {
            File cand = dirs.get(i);
            long free = GameImporter.freeBytes(cand);
            if (free > bestFree) { best = cand; bestFree = free; }
        }
        return best;
    }

    static boolean isSdCard(Activity a, File dir) {
        File[] ext = a.getExternalFilesDirs(null);
        if (ext != null && ext.length > 1) {
            String p = dir.getAbsolutePath();
            for (int i = 1; i < ext.length; i++) {
                if (ext[i] != null && p.startsWith(ext[i].getAbsolutePath())) return true;
            }
        }
        return false;
    }

    /** Locates installed game data across internal storage, removable SD card, and OBB dirs. */
    static File gameDir(Activity a) {
        for (File d : allImportDirs(a)) {
            if (GameImporter.installed(d)) return d;
        }
        for (File o : allObbDirs(a)) {
            if (GameImporter.installed(o)) return o;
        }
        File[] media = a.getExternalMediaDirs();
        if (media != null) {
            for (File m : media) {
                if (m != null) {
                    File mg = new File(m, "game");
                    if (GameImporter.installed(mg)) return mg;
                }
            }
        }
        return bestImportDir(a);
    }

    /** Accessible save directory in Android/media/<pkg>/saves with .nomedia (falls back to userDir/steam_saves). */
    @SuppressWarnings("deprecation")
    static File saveDir(Activity a) {
        File[] media = a.getExternalMediaDirs();
        if (media != null && media.length > 0 && media[0] != null
                && Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState(media[0]))) {
            File s = new File(media[0], "saves");
            s.mkdirs();
            try { new File(media[0], ".nomedia").createNewFile(); } catch (Exception ignored) { }
            return s;
        }
        File fallback = new File(userDir(a), "steam_saves");
        fallback.mkdirs();
        return fallback;
    }

    static File userDir(Activity a) { return new File(a.getExternalFilesDir(null), "user"); }
    static File jitCacheDir(Activity a) { return new File(userDir(a), "jit_cache"); }

    private int dp(int v) { return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()); }

    private static long dirSize(File f) {
        if (f == null || !f.exists()) return 0L;
        if (f.isFile()) return f.length();
        File[] list = f.listFiles();
        if (list == null) return 0L;
        long s = 0L;
        for (File c : list) s += dirSize(c);
        return s;
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] list = f.listFiles();
        if (list != null) for (File c : list) deleteRecursive(c);
        f.delete();
    }

    private String driverLabel(SharedPreferences p) {
        String mode = p.getString(VulkanDriverManager.PREF_DRIVER_MODE, "auto");
        if ("turnip".equals(mode)) return getString(R.string.drv_turnip);
        if ("system".equals(mode)) return getString(R.string.drv_system);
        VulkanDriverManager.CustomDriver cd = VulkanDriverManager.findSelected(this, p);
        if (cd != null) return getString(R.string.drv_custom, cd.name);
        if ("auto".equals(mode)) {
            VulkanDriverManager.CustomDriver pan = VulkanDriverManager.findPanVk(this);
            if (pan != null) return getString(R.string.drv_auto_custom, pan.name);
        }
        return getString(R.string.drv_auto);
    }

    private boolean isLowRamDevice() {
        android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
        if (am == null) return false;
        android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        return mi.totalMem > 0L && mi.totalMem <= (9L << 30);
    }

    private String defaultPreset() { return "balanced"; }
    private int defaultFps() { return isLowRamDevice() ? 30 : 60; }
    private String defaultRes() {
        if (!isLowRamDevice()) return "720";
        android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(dm);
        int maxDim = Math.max(dm.widthPixels, dm.heightPixels);
        if (maxDim >= 2400) return "1080";
        if (maxDim >= 1600) return "900";
        return "720";
    }

    private void updateSettingButtons() {
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);

        String preset = p.getString(PREF_PRESET, defaultPreset());
        int pStr = R.string.preset_low;
        if ("balanced".equals(preset)) pStr = R.string.preset_balanced;
        else if ("high".equals(preset)) pStr = R.string.preset_high;
        presetBtn.setText(getString(R.string.setting_preset, getString(pStr)));

        String res = p.getString(PREF_RES, defaultRes());
        int resStr = R.string.res_720p;
        if ("540".equals(res)) resStr = R.string.res_540p;
        else if ("900".equals(res)) resStr = R.string.res_900p;
        else if ("1080".equals(res)) resStr = R.string.res_1080p;
        else if ("native".equals(res)) resStr = R.string.res_native;
        resBtn.setText(getString(R.string.setting_res, getString(resStr)));

        int fps = p.getInt(PREF_FPS, defaultFps());
        int fpsStr = (fps == 30) ? R.string.fps_30 : (fps == 48) ? R.string.fps_48 : R.string.fps_60;
        fpsBtn.setText(getString(R.string.setting_fps, getString(fpsStr)));

        String touch = p.getString(PREF_TOUCH, "auto");
        int tStr = R.string.touch_auto;
        if ("on".equals(touch)) tStr = R.string.touch_on;
        else if ("off".equals(touch)) tStr = R.string.touch_off;
        touchBtn.setText(getString(R.string.setting_touch, getString(tStr)));

        drvBtn.setText(getString(R.string.setting_driver, driverLabel(p)));
        VulkanDriverManager.CustomDriver selCustom = VulkanDriverManager.findSelected(this, p);
        removeDrvBtn.setVisibility(selCustom != null ? View.VISIBLE : View.GONE);

        boolean hud = p.getBoolean(PREF_FPS_HUD, false);
        hudBtn.setText(getString(R.string.setting_fps_hud, getString(hud ? R.string.opt_on : R.string.opt_off)));
        boolean turbo = p.getBoolean(PREF_ADRENO_TURBO, false);
        turboBtn.setText(getString(R.string.setting_turbo, getString(turbo ? R.string.opt_on : R.string.opt_off)));
        boolean perf = p.getBoolean(PREF_PERF_LOG, false);
        perfLogBtn.setText(getString(R.string.setting_perf_log, getString(perf ? R.string.opt_on : R.string.opt_off)));
        boolean jitCompat = p.getBoolean(PREF_JIT_COMPAT, false);
        jitCompatBtn.setText(getString(R.string.setting_jit_compat, getString(jitCompat ? R.string.opt_on : R.string.opt_off)));
        boolean jitPrecompile = p.getBoolean(PREF_JIT_PRECOMPILE, true);
        if (jitPrecompileBtn != null) jitPrecompileBtn.setText(getString(R.string.setting_jit_precompile, getString(jitPrecompile ? R.string.opt_on : R.string.opt_off)));
        boolean jitPrecompileAll = p.getBoolean(PREF_JIT_PRECOMPILE_ALL, false);
        if (jitPrecompileAllBtn != null) jitPrecompileAllBtn.setText(getString(R.string.setting_jit_precompile_all, getString(jitPrecompileAll ? R.string.opt_on : R.string.opt_off)));
        boolean resIdxFix = p.getBoolean(PREF_RES_IDX_FIX, true);
        if (resIdxFixBtn != null) resIdxFixBtn.setText(getString(R.string.setting_res_idx_fix, getString(resIdxFix ? R.string.opt_on : R.string.opt_off)));

        String cpus = p.getString(PREF_CPU_CORES, "auto");
        cpuBtn.setText(getString(R.string.setting_cpu_cores, "auto".equals(cpus) ? "Auto" : cpus));
        String sh = p.getString(PREF_SHADER_THREADS, "2");
        shaderBtn.setText(getString(R.string.setting_shader_threads, sh));
        String asp = p.getString(PREF_ASPECT, "full");
        int aspStr = R.string.aspect_full;
        if ("16_9".equals(asp)) aspStr = R.string.aspect_16_9;
        else if ("16_10".equals(asp)) aspStr = R.string.aspect_16_10;
        else if ("4_3".equals(asp)) aspStr = R.string.aspect_4_3;
        aspectBtn.setText(getString(R.string.setting_aspect, getString(aspStr)));

        String il = p.getString(PREF_INTERLACED, "auto");
        int ilStr = R.string.opt_auto;
        if ("on".equals(il)) ilStr = R.string.opt_on;
        else if ("off".equals(il)) ilStr = R.string.opt_off;
        interlacedBtn.setText(getString(R.string.setting_interlaced, getString(ilStr)));

        boolean gprof = p.getBoolean(PREF_GPU_PROF, false);
        gpuProfBtn.setText(getString(R.string.setting_gpu_prof, getString(gprof ? R.string.opt_on : R.string.opt_off)));

        int fq = p.getInt(PREF_FRAME_QUEUE, 1);
        int fqStr = (fq == 2) ? R.string.fq_2 : (fq == 3) ? R.string.fq_3 : R.string.fq_1;
        frameQueueBtn.setText(getString(R.string.setting_frame_queue, getString(fqStr)));

        boolean tbdrSafe = p.getBoolean(PREF_TBDR_SAFE, true);
        tbdrSafeBtn.setText(getString(R.string.setting_tbdr_safe, getString(tbdrSafe ? R.string.opt_on : R.string.opt_off)));
        boolean thermalAdaptive = p.getBoolean(PREF_THERMAL_ADAPTIVE, false);
        if (thermalBtn != null) thermalBtn.setText(getString(R.string.setting_thermal_adaptive, getString(thermalAdaptive ? R.string.opt_on : R.string.opt_off)));

        String dxvkVer = p.getString(PREF_DXVK_VER, "1.9.2");
        int dxvkStr = R.string.dxvk_192;
        if ("2.6.9".equals(dxvkVer)) dxvkStr = R.string.dxvk_269;
        else if ("1.10.3-async".equals(dxvkVer)) dxvkStr = R.string.dxvk_1103_async;
        dxvkBtn.setText(getString(R.string.setting_dxvk, getString(dxvkStr)));

        String asyncMode = p.getString(PREF_DXVK_ASYNC, "gpl_async");
        int aStr = R.string.async_gpl;
        if ("async".equals(asyncMode)) aStr = R.string.async_only;
        else if ("off".equals(asyncMode)) aStr = R.string.async_off;
        asyncBtn.setText(getString(R.string.setting_async, getString(aStr)));

        String vram = p.getString(PREF_VRAM_MB, "2048");
        int vStr = R.string.vram_auto;
        if ("1800".equals(vram)) vStr = R.string.vram_1800;
        else if ("2048".equals(vram)) vStr = R.string.vram_2g;
        else if ("3072".equals(vram)) vStr = R.string.vram_3g;
        else if ("4096".equals(vram)) vStr = R.string.vram_4g;
        else if ("6144".equals(vram)) vStr = R.string.vram_6g;
        vramBtn.setText(getString(R.string.setting_vram, getString(vStr)));

        int rumble = p.getInt(PREF_RUMBLE, 3);
        int rStr = R.string.rumble_both;
        if (rumble == 1) rStr = R.string.rumble_pad;
        else if (rumble == 2) rStr = R.string.rumble_phone;
        else if (rumble == 0) rStr = R.string.rumble_off;
        rumbleBtn.setText(getString(R.string.setting_rumble, getString(rStr)));
        updateHero(p);
    }

    private GradientDrawable heroBg(int fill, int stroke, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        if (stroke != 0) d.setStroke(dp(1), stroke);
        return d;
    }

    private TextView heroPill(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(Color.rgb(232, 226, 214));
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        t.setSingleLine(true);
        t.setPadding(dp(10), dp(5), dp(10), dp(5));
        t.setBackground(heroBg(Color.argb(150, 24, 30, 24), Color.argb(120, 190, 170, 120), 14));
        return t;
    }

    private void styleHeroButton(Button btn, int fill, int stroke) {
        btn.setTextColor(Color.rgb(240, 234, 222));
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        btn.setAllCaps(false);
        btn.setBackground(heroBg(fill, stroke, 14));
        btn.setPadding(dp(10), dp(8), dp(10), dp(8));
    }

    private void updateHero(SharedPreferences p) {
        if (heroProfileBtn == null) return;
        String profile = p.getString(PREF_HERO_PROFILE, "mali_g99");
        int name = "balanced".equals(profile) ? R.string.hero_profile_balanced
                : "custom".equals(profile) ? R.string.hero_profile_custom
                : R.string.hero_profile_mali;
        String summary = getString(R.string.hero_profile_summary,
                p.getString(PREF_RES, defaultRes()),
                "on".equals(p.getString(PREF_INTERLACED, "auto")) ? "Interlaced" : "Progressive",
                p.getInt(PREF_FPS, defaultFps()),
                p.getString(PREF_VRAM_MB, "2048"));
        heroProfileBtn.setText(getString(name) + "\n" + summary);
        boolean all = p.getBoolean(PREF_JIT_PRECOMPILE_ALL, false);
        heroCacheBtn.setText(getString(R.string.hero_cache_pdata,
                getString(all ? R.string.opt_on : R.string.opt_off)));
        if (heroDriverPill != null) heroDriverPill.setText(driverLabel(p));
        if (heroCachePill != null) {
            long bytes = optimizedCacheBytes();
            heroCachePill.setText(getString(R.string.hero_cache_pill, cacheSizeLabel(bytes)));
        }
    }

    private void cycleHeroProfile() {
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        String cur = p.getString(PREF_HERO_PROFILE, "mali_g99");
        String next = "mali_g99".equals(cur) ? "balanced" : "balanced".equals(cur) ? "custom" : "mali_g99";
        p.edit().putString(PREF_HERO_PROFILE, next).apply();
        if ("mali_g99".equals(next)) {
            applyMaliG99Preset();
        } else if ("balanced".equals(next)) {
            p.edit()
                .putString(PREF_PRESET, "balanced")
                .putString(PREF_RES, "720")
                .putString(PREF_INTERLACED, "auto")
                .putString(PREF_DXVK_VER, "2.6.9")
                .putInt(PREF_FPS, 48)
                .putString(PREF_SHADER_THREADS, "2")
                .putString(PREF_VRAM_MB, "2048")
                .apply();
            updateSettingButtons();
            if (status != null) status.setText(R.string.hero_profile_balanced_applied);
        } else {
            updateSettingButtons();
            if (status != null) status.setText(R.string.hero_profile_custom_hint);
        }
    }

    /** One-tap Mali Helio G99 preset (explicit tap only; never auto-applied,
     *  so it never overrides an explicit user choice). Everything stays
     *  adjustable afterwards in the normal setting buttons. */
    private void applyMaliG99Preset() {
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        p.edit()
            .putString(PREF_PRESET, "low")
            .putString(PREF_RES, "540")
            .putString(PREF_ASPECT, "full")
            .putString(PREF_INTERLACED, "on")
            .putString(PREF_DXVK_VER, "2.6.9")
            .putString(PREF_DXVK_ASYNC, "gpl_async")
            .putBoolean(PREF_TBDR_SAFE, true)
            .putInt(PREF_FPS, 30)
            .putString(PREF_SHADER_THREADS, "2")
            .putString(PREF_VRAM_MB, "1800")
            .putBoolean(PREF_FPS_HUD, true)
            .putBoolean(PREF_RES_IDX_FIX, true)
            .apply();
        updateSettingButtons();
        if (status != null) status.setText(R.string.mali_g99_preset_applied);
    }

    private void cycleDriver() {
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        List<String> modes = new ArrayList<>();
        modes.add("auto");
        modes.add("turnip");
        modes.add("system");
        for (VulkanDriverManager.CustomDriver d : VulkanDriverManager.list(this)) {
            modes.add("custom:" + d.id);
        }
        String cur = p.getString(VulkanDriverManager.PREF_DRIVER_MODE, "auto");
        int idx = modes.indexOf(cur);
        String next = modes.get((idx + 1) % modes.size());
        p.edit().putString(VulkanDriverManager.PREF_DRIVER_MODE, next).apply();
        updateSettingButtons();
    }

    private String cacheSizeLabel(long bytes) {
        return bytes <= 0L
                ? getString(R.string.status_jit_cache_empty)
                : String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    private void updateJitCacheButton() {
        File u = userDir(this);
        long jitBytes = dirSize(jitCacheDir(this));
        long dxvkBytes = dirSize(new File(u, "dxvk_cache"))
                + dirSize(new File(u, "dxvk269_cache"))
                + dirSize(new File(u, "dxvk1103_cache"))
                + dirSize(new File(u, "app_process64.dxvk-cache"))
                + dirSize(new File(u, "vk_pipeline.cache"))
                + dirSize(new File(u, "vk_pipeline.cache.tmp"));
        long mesaBytes = dirSize(new File(u, "mesa_cache"))
                + dirSize(new File(getCacheDir(), "mesa_cache"))
                + dirSize(new File(getCacheDir(), "adrenotools"));
        if (clearJitBtn != null) {
            clearJitBtn.setText(getString(R.string.btn_clear_jit_cache, cacheSizeLabel(jitBytes)));
            clearJitBtn.setEnabled(jitBytes > 0L);
        }
        if (clearDxvkBtn != null) {
            clearDxvkBtn.setText(getString(R.string.btn_clear_dxvk_cache, cacheSizeLabel(dxvkBytes)));
            clearDxvkBtn.setEnabled(dxvkBytes > 0L);
        }
        if (clearMesaBtn != null) {
            clearMesaBtn.setText(getString(R.string.btn_clear_mesa_cache, cacheSizeLabel(mesaBytes)));
            clearMesaBtn.setEnabled(mesaBytes > 0L);
        }
    }

    private interface CacheSource {
        InputStream open() throws Exception;
        long size();
        String label();
    }

    private static final class CountingInputStream extends FilterInputStream {
        long count;
        CountingInputStream(InputStream in) { super(in); }
        @Override public int read() throws IOException {
            int n = super.read();
            if (n >= 0) count++;
            return n;
        }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) count += n;
            return n;
        }
    }

    private long optimizedCacheBytes() {
        return dirSize(jitCacheDir(this)) + dirSize(new File(userDir(this), "dxvk269_cache"));
    }

    private File findDownloadCacheZip() {
        Set<String> seen = new LinkedHashSet<>();
        List<File> candidates = new ArrayList<>();
        try {
            File pub = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (pub != null) candidates.add(new File(pub, CACHE_ZIP_NAME));
        } catch (Exception ignored) { }
        try {
            File root = Environment.getExternalStorageDirectory();
            if (root != null) {
                candidates.add(new File(new File(root, "Download"), CACHE_ZIP_NAME));
                candidates.add(new File(new File(root, "Downloads"), CACHE_ZIP_NAME));
            }
        } catch (Exception ignored) { }
        for (File f : candidates) {
            if (f == null || !seen.add(f.getAbsolutePath())) continue;
            try {
                if (f.isFile() && f.canRead() && f.length() > 0L) return f;
            } catch (Exception ignored) { }
        }
        return null;
    }

    /** Embedded ready-made cache: when the APK carries
     *  assets/re7_mali_cache.zip (fetched by CI, never committed) and the
     *  JIT cache is empty, extract it through the same staging/rollback
     *  import as a picked ZIP, so a fresh install starts with a warm cache
     *  and no external file. A failed attempt is remembered by asset size
     *  so a bad bundle is not retried on every launch. */
    private boolean maybeAutoImportEmbeddedCache() {
        if (cacheImporting || importer != null) return false;
        if (dirSize(jitCacheDir(this)) > 0L) return false;
        long assetSize = -1L;
        try {
            String[] assets = getAssets().list("");
            boolean found = false;
            if (assets != null) {
                for (String name : assets) if (CACHE_ZIP_NAME.equals(name)) { found = true; break; }
            }
            if (!found) return false;
            try (android.content.res.AssetFileDescriptor fd = getAssets().openFd(CACHE_ZIP_NAME)) {
                assetSize = fd.getLength();
            } catch (Exception ignored) {
                // Compressed asset: length unknown, progress falls back to MB.
            }
        } catch (Exception e) {
            return false;
        }
        String signature = "embedded|" + assetSize;
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (signature.equals(p.getString(PREF_CACHE_ZIP_ATTEMPT, ""))) return false;
        final long size = assetSize;
        cacheImportEmbedded = true;
        startCacheImport(new CacheSource() {
            @Override public InputStream open() throws Exception { return getAssets().open(CACHE_ZIP_NAME); }
            @Override public long size() { return size; }
            @Override public String label() { return CACHE_ZIP_NAME; }
        }, dirSize(new File(userDir(this), "dxvk269_cache")) > 0L, signature);
        if (!cacheImporting) cacheImportEmbedded = false;
        return cacheImporting;
    }

    /** Startup fast path requested for a ready-made Mali cache: only when both
     *  cache folders are empty, so an existing cache is never replaced silently.
     *  Scoped storage may hide Download/ from a direct File check on modern
     *  Android; the manual document picker below is the reliable fallback. */
    private boolean maybeAutoImportDownloadCache() {
        if (cacheImporting || importer != null) return false;
        if (dirSize(jitCacheDir(this)) > 0L) return false;
        if (dirSize(new File(userDir(this), "dxvk269_cache")) > 0L) return false;
        File zip = findDownloadCacheZip();
        if (zip == null) return false;
        String signature = zip.getAbsolutePath() + "|" + zip.length() + "|" + zip.lastModified();
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (signature.equals(p.getString(PREF_CACHE_ZIP_ATTEMPT, ""))) return false;
        startCacheImport(new CacheSource() {
            @Override public InputStream open() throws Exception { return new FileInputStream(zip); }
            @Override public long size() { return zip.length(); }
            @Override public String label() { return CACHE_ZIP_NAME; }
        }, false, signature);
        return true;
    }

    private void pickCacheZip() {
        if (cacheImporting || importer != null) return;
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES,
                new String[] { "application/zip", "application/x-zip-compressed", "application/octet-stream" });
        try {
            startActivityForResult(i, PICK_CACHE);
        } catch (Exception e) {
            status.setText(getString(R.string.status_cache_import_failed, String.valueOf(e.getMessage())));
        }
    }

    private long queryDocumentSize(Uri uri) {
        try (Cursor c = getContentResolver().query(uri,
                new String[] { OpenableColumns.SIZE }, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getLong(0);
        } catch (Exception ignored) { }
        return -1L;
    }

    private String queryDocumentName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri,
                new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) {
                String name = c.getString(0);
                if (name != null && !name.isEmpty()) return name;
            }
        } catch (Exception ignored) { }
        String last = uri.getLastPathSegment();
        return last != null && !last.isEmpty() ? last : CACHE_ZIP_NAME;
    }

    private void confirmAndImportCache(Uri uri) {
        CacheSource source = new CacheSource() {
            @Override public InputStream open() throws Exception {
                InputStream in = getContentResolver().openInputStream(uri);
                if (in == null) throw new IOException(getString(R.string.status_cache_import_invalid));
                return in;
            }
            @Override public long size() { return queryDocumentSize(uri); }
            @Override public String label() { return queryDocumentName(uri); }
        };
        long existing = optimizedCacheBytes();
        if (existing <= 0L) {
            startCacheImport(source, false, null);
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.status_cache_import_confirm_title)
                .setMessage(getString(R.string.status_cache_import_confirm_message,
                        cacheSizeLabel(existing)))
                .setNegativeButton(android.R.string.cancel, (d, w) ->
                        status.setText(R.string.status_cache_import_cancelled))
                .setPositiveButton(R.string.btn_import_optimized_cache, (d, w) ->
                        startCacheImport(source, true, null))
                .show();
    }


    /** Download the owner-uploaded ready-made cache from Google Drive, verify
     *  the ZIP, then run it through the exact same staging/rollback import as
     *  a manually picked file. Confirmation happens up front so a 283 MB
     *  download is never wasted on a cache the user does not want replaced. */
    private void confirmAndDownloadCache() {
        if (cacheImporting || importer != null) return;
        long existing = optimizedCacheBytes();
        String message = existing > 0L
                ? getString(R.string.status_cache_download_confirm_replace,
                        cacheSizeLabel(existing))
                : getString(R.string.status_cache_download_confirm_message);
        new AlertDialog.Builder(this)
                .setTitle(R.string.status_cache_download_confirm_title)
                .setMessage(message)
                .setNegativeButton(android.R.string.cancel, (d, w) ->
                        status.setText(R.string.status_cache_import_cancelled))
                .setPositiveButton(R.string.btn_download_optimized_cache, (d, w) ->
                        startCacheDownload(existing > 0L))
                .show();
    }

    private void startCacheDownload(boolean overwriteConfirmed) {
        if (cacheImporting || importer != null) return;
        cacheImporting = true;
        cacheImportCancel = false;
        setBusy(true);
        bar.setIndeterminate(true);
        bar.setProgress(0);
        status.setText(R.string.status_cache_download_starting);
        new Thread(() -> {
            long extracted = -1L;
            Exception failure = null;
            File tmp = new File(getCacheDir(), CACHE_ZIP_NAME + ".download");
            try {
                downloadCacheZip(tmp);
                if (cacheImportCancel) {
                    throw new IOException(getString(R.string.status_cache_import_cancelled));
                }
                ui.post(() -> {
                    if (cacheImporting) {
                        bar.setIndeterminate(true);
                        status.setText(R.string.status_cache_download_verifying);
                    }
                });
                verifyCacheZip(tmp);
                if (cacheImportCancel) {
                    throw new IOException(getString(R.string.status_cache_import_cancelled));
                }
                final File zipFile = tmp;
                extracted = extractCacheZip(new CacheSource() {
                    @Override public InputStream open() throws Exception {
                        return new FileInputStream(zipFile);
                    }
                    @Override public long size() { return zipFile.length(); }
                    @Override public String label() { return CACHE_ZIP_NAME; }
                }, overwriteConfirmed);
            } catch (Exception e) {
                failure = e;
            } finally {
                cacheDownloadConnection = null;
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
            final long doneBytes = extracted;
            final Exception error = failure;
            ui.post(() -> {
                boolean cancelled = cacheImportCancel;
                cacheImporting = false;
                if (isFinishing() || isDestroyed()) return;
                cacheImportCancel = false;
                bar.setIndeterminate(false);
                setBusy(false);
                updateJitCacheButton();
                refresh();
                if (error == null) {
                    status.setText(getString(R.string.status_cache_import_done,
                            String.format(Locale.ROOT, "%.1f", doneBytes / (1024.0 * 1024.0))));
                } else if (cancelled) {
                    status.setText(R.string.status_cache_import_cancelled);
                } else {
                    status.setText(getString(R.string.status_cache_download_failed,
                            String.valueOf(error.getMessage())));
                }
            });
        }, "cache-download").start();
    }

    /** Streams the Drive file to {@code dest}. Uses the usercontent endpoint
     *  with confirm=t (the large-file virus-scan interstitial bypass); if
     *  Drive still answers with an HTML interstitial, the confirm link/token
     *  and cookies from that page are followed once. Anything that is not a
     *  ZIP payload is rejected here with a clear error, before extraction. */
    private void downloadCacheZip(File dest) throws Exception {
        File dir = dest.getParentFile();
        if (dir != null && !dir.exists() && !dir.mkdirs()) {
            throw new IOException(getString(R.string.imp_write_failed, dir.getAbsolutePath()));
        }
        long available = new StatFs(dir.getAbsolutePath()).getAvailableBytes();
        if (available < CACHE_DOWNLOAD_EXPECTED_BYTES + 64L * 1024L * 1024L) {
            throw new IOException(getString(R.string.status_cache_import_no_space));
        }
        String url = "https://drive.usercontent.google.com/download?id="
                + CACHE_DRIVE_FILE_ID + "&export=download&confirm=t";
        String cookies = null;
        for (int attempt = 0; attempt < 5; attempt++) {
            HttpURLConnection conn = openDriveConnection(url, cookies);
            cacheDownloadConnection = conn;
            try {
                int code = conn.getResponseCode();
                String setCookies = collectCookies(conn);
                if (setCookies != null) cookies = setCookies;
                if (code >= 300 && code < 400) {
                    String location = conn.getHeaderField("Location");
                    if (location == null || !location.startsWith("https://")) {
                        throw new IOException(getString(R.string.status_cache_download_http, code));
                    }
                    url = location;
                    continue;
                }
                if (code != HttpURLConnection.HTTP_OK) {
                    throw new IOException(getString(R.string.status_cache_download_http, code));
                }
                String type = conn.getContentType();
                long length = conn.getContentLengthLong();
                if (length > MAX_CACHE_ZIP_BYTES) {
                    throw new IOException(getString(R.string.status_cache_import_too_large));
                }
                try (InputStream in = new BufferedInputStream(conn.getInputStream())) {
                    if (type != null && type.toLowerCase(Locale.ROOT).contains("text/html")) {
                        // Virus-scan / sign-in interstitial, not the file.
                        String html = readLimitedUtf8(in, 512 * 1024);
                        String next = driveConfirmUrl(html);
                        if (next == null) {
                            throw new IOException(getString(R.string.status_cache_download_not_zip));
                        }
                        url = next;
                        continue;
                    }
                    streamDownloadToFile(in, dest, length);
                    return;
                }
            } finally {
                conn.disconnect();
                if (cacheDownloadConnection == conn) cacheDownloadConnection = null;
            }
        }
        throw new IOException(getString(R.string.status_cache_download_not_zip));
    }

    private HttpURLConnection openDriveConnection(String url, String cookies) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setInstanceFollowRedirects(false); // manual: keep cookies across hops
        conn.setConnectTimeout(30_000);
        conn.setReadTimeout(60_000);
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) ProjectBiohazard");
        conn.setRequestProperty("Accept", "application/zip,application/octet-stream,*/*");
        if (cookies != null && !cookies.isEmpty()) conn.setRequestProperty("Cookie", cookies);
        return conn;
    }

    private String collectCookies(HttpURLConnection conn) {
        StringBuilder sb = null;
        for (Map.Entry<String, List<String>> e : conn.getHeaderFields().entrySet()) {
            if (e.getKey() == null || !"Set-Cookie".equalsIgnoreCase(e.getKey())) continue;
            for (String v : e.getValue()) {
                if (v == null) continue;
                int semi = v.indexOf(';');
                String pair = (semi >= 0 ? v.substring(0, semi) : v).trim();
                if (pair.isEmpty()) continue;
                if (sb == null) sb = new StringBuilder();
                if (sb.length() > 0) sb.append("; ");
                sb.append(pair);
            }
        }
        return sb != null ? sb.toString() : null;
    }

    private String readLimitedUtf8(InputStream in, int maxBytes) throws IOException {
        byte[] buf = new byte[8192];
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int n;
        while (out.size() < maxBytes && (n = in.read(buf)) > 0) {
            out.write(buf, 0, Math.min(n, maxBytes - out.size()));
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    /** Extracts the confirm/download URL from a Drive interstitial page:
     *  either a full usercontent href or a bare confirm token. */
    private String driveConfirmUrl(String html) {
        if (html == null) return null;
        String unescaped = html.replace("&amp;", "&");
        int idx = unescaped.indexOf("drive.usercontent.google.com/download");
        if (idx >= 0) {
            int start = unescaped.lastIndexOf("https://", idx);
            int end = unescaped.indexOf('"', idx);
            if (start >= 0 && end > start) return unescaped.substring(start, end);
        }
        String token = null;
        int c = unescaped.indexOf("confirm=");
        if (c >= 0) {
            int start = c + "confirm=".length();
            int end = start;
            while (end < unescaped.length()) {
                char ch = unescaped.charAt(end);
                if (Character.isLetterOrDigit(ch) || ch == '-' || ch == '_') end++;
                else break;
            }
            if (end > start) token = unescaped.substring(start, end);
        }
        if (token == null || "t".equals(token)) return null;
        String uuid = null;
        int u = unescaped.indexOf("uuid=");
        if (u >= 0) {
            int start = u + "uuid=".length();
            int end = start;
            while (end < unescaped.length()) {
                char ch = unescaped.charAt(end);
                if (Character.isLetterOrDigit(ch) || ch == '-' || ch == '_') end++;
                else break;
            }
            if (end > start) uuid = unescaped.substring(start, end);
        }
        String url = "https://drive.usercontent.google.com/download?id="
                + CACHE_DRIVE_FILE_ID + "&export=download&confirm=" + token;
        if (uuid != null) url += "&uuid=" + uuid;
        return url;
    }

    private void streamDownloadToFile(InputStream in, File dest, long length) throws IOException {
        //noinspection ResultOfMethodCallIgnored
        dest.delete();
        long total = 0L;
        long shownTotal = length > 0L ? length : CACHE_DOWNLOAD_EXPECTED_BYTES;
        long lastProgressMs = 0L;
        byte[] buf = new byte[128 * 1024];
        boolean ok = false;
        try (OutputStream out = new FileOutputStream(dest)) {
            int n;
            while ((n = in.read(buf)) > 0) {
                if (cacheImportCancel) {
                    throw new IOException(getString(R.string.status_cache_import_cancelled));
                }
                total += n;
                if (total > MAX_CACHE_ZIP_BYTES) {
                    throw new IOException(getString(R.string.status_cache_import_too_large));
                }
                out.write(buf, 0, n);
                long now = System.currentTimeMillis();
                if (now - lastProgressMs >= 250L) {
                    lastProgressMs = now;
                    final long shown = total;
                    ui.post(() -> {
                        if (!cacheImporting) return;
                        String mb = String.format(Locale.ROOT, "%.1f", shown / (1024.0 * 1024.0));
                        int pct = (int) Math.min(99L, shown * 100L / shownTotal);
                        bar.setIndeterminate(false);
                        bar.setProgress((int) Math.min(1000L, shown * 1000L / shownTotal));
                        status.setText(getString(R.string.status_cache_download_progress, mb, pct));
                    });
                }
            }
            ok = true;
        } finally {
            if (!ok) {
                //noinspection ResultOfMethodCallIgnored
                dest.delete();
            }
        }
        if (cacheImportCancel) {
            //noinspection ResultOfMethodCallIgnored
            dest.delete();
            throw new IOException(getString(R.string.status_cache_import_cancelled));
        }
        if (total <= 0L || (length > 0L && total < length)) {
            //noinspection ResultOfMethodCallIgnored
            dest.delete();
            throw new IOException(getString(R.string.status_cache_download_incomplete));
        }
    }

    /** Pre-extraction verification of a downloaded ZIP: PK signature, central
     *  directory readable, every entry passes the same path rules the
     *  extractor enforces, and a real jit_cache/ payload is present. */
    private void verifyCacheZip(File zip) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(zip, "r")) {
            if (raf.length() < 4L) {
                throw new IOException(getString(R.string.status_cache_download_not_zip));
            }
            byte[] magic = new byte[4];
            raf.readFully(magic);
            if (magic[0] != 'P' || magic[1] != 'K' || magic[2] != 3 || magic[3] != 4) {
                throw new IOException(getString(R.string.status_cache_download_not_zip));
            }
        }
        int entries = 0;      // every ZIP entry scanned, skipped ones included
        int cacheEntries = 0; // entries the extractor would stage, dirs included
        int jitFiles = 0;
        long total = 0L;
        Set<String> seenPaths = new HashSet<>();
        try (ZipFile zf = new ZipFile(zip)) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry entry = en.nextElement();
                // Mirror extractCacheZip exactly: the whole archive gets the
                // large scanned-entries bound (a whole app-data ZIP skips
                // most entries), while only cache entries count against the
                // smaller extracted-entries bound.
                if (++entries > MAX_CACHE_ZIP_ENTRIES) {
                    throw new IOException(getString(R.string.status_cache_import_too_large));
                }
                String rel = normalizeCacheEntry(entry.getName());
                if (rel == null) continue;
                if (++cacheEntries > MAX_CACHE_ENTRIES) {
                    throw new IOException(getString(R.string.status_cache_import_too_large));
                }
                if (!seenPaths.add(rel)) {
                    throw new IOException(getString(R.string.status_cache_import_invalid));
                }
                if (entry.isDirectory() || rel.endsWith("/")) continue;
                long size = entry.getSize();
                if (size > MAX_CACHE_FILE_BYTES) {
                    throw new IOException(getString(R.string.status_cache_import_too_large));
                }
                if (size > 0L) {
                    total += size;
                    if (total > MAX_CACHE_EXTRACTED_BYTES) {
                        throw new IOException(getString(R.string.status_cache_import_too_large));
                    }
                }
                if (rel.startsWith("jit_cache/")) jitFiles++;
            }
        } catch (java.util.zip.ZipException e) {
            throw new IOException(getString(R.string.status_cache_download_not_zip));
        }
        if (entries == 0 || jitFiles == 0) {
            throw new IOException(getString(R.string.status_cache_import_invalid));
        }
    }

    private void startCacheImport(CacheSource source, boolean overwriteConfirmed, String autoSignature) {
        if (cacheImporting || importer != null) return;
        cacheImporting = true;
        cacheImportCancel = false;
        setBusy(true);
        bar.setIndeterminate(source.size() <= 0L);
        bar.setProgress(0);
        status.setText(cacheImportEmbedded
                ? getString(R.string.status_cache_embedded_extracting)
                : getString(R.string.status_cache_import_starting, source.label()));
        new Thread(() -> {
            long extracted = -1L;
            Exception failure = null;
            try {
                extracted = extractCacheZip(source, overwriteConfirmed);
            } catch (Exception e) {
                failure = e;
            }
            final long doneBytes = extracted;
            final Exception error = failure;
            ui.post(() -> {
                boolean cancelled = cacheImportCancel;
                boolean embedded = cacheImportEmbedded;
                cacheImporting = false;
                cacheImportEmbedded = false;
                if (isFinishing() || isDestroyed()) return;
                cacheImportCancel = false;
                bar.setIndeterminate(false);
                setBusy(false);
                updateJitCacheButton();
                refresh();
                if (error == null) {
                    status.setText(getString(embedded
                                    ? R.string.status_cache_embedded_done
                                    : R.string.status_cache_import_done,
                            String.format(Locale.ROOT, "%.1f", doneBytes / (1024.0 * 1024.0))));
                    if (pendingAutostart && GameImporter.installed(gameDir(this))) {
                        pendingAutostart = false;
                        startGame();
                    }
                } else {
                    pendingAutostart = false;
                    if (autoSignature != null) {
                        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                                .putString(PREF_CACHE_ZIP_ATTEMPT, autoSignature).apply();
                    }
                    if (cancelled) status.setText(R.string.status_cache_import_cancelled);
                    else status.setText(getString(R.string.status_cache_import_failed,
                            String.valueOf(error.getMessage())));
                }
            });
        }, "cache-import").start();
    }

    /** Extracts only jit_cache/ and dxvk269_cache/ (at the ZIP root or nested
     *  at any depth, e.g. inside a whole app-data folder) into a staging
     *  folder, then swaps whole folders into files/user/. Every other entry
     *  (saves, config, logs, ...) is skipped and never extracted. A bad,
     *  oversized or traversing ZIP therefore cannot partially replace a
     *  working cache. Returns extracted bytes. */
    private long extractCacheZip(CacheSource source, boolean overwriteConfirmed) throws Exception {
        long sourceSize = source.size();
        if (sourceSize > MAX_CACHE_ZIP_BYTES) {
            throw new IOException(getString(R.string.status_cache_import_too_large));
        }
        File user = userDir(this);
        if (!user.exists() && !user.mkdirs()) {
            throw new IOException(getString(R.string.imp_write_failed, user.getAbsolutePath()));
        }
        long available = new StatFs(user.getAbsolutePath()).getAvailableBytes();
        long reserve = 64L * 1024L * 1024L;
        if (available <= reserve) throw new IOException(getString(R.string.status_cache_import_no_space));
        long extractLimit = Math.min(MAX_CACHE_EXTRACTED_BYTES, available - reserve);

        String stamp = Long.toString(System.currentTimeMillis());
        File staging = new File(user, ".cache-import-" + stamp);
        deleteRecursive(staging);
        if (!staging.mkdirs()) {
            throw new IOException(getString(R.string.imp_write_failed, staging.getAbsolutePath()));
        }
        try {
            String stagingCanon = staging.getCanonicalPath();
            Set<String> seenPaths = new HashSet<>();
            long total = 0L;
            long jitBytes = 0L;
            int entries = 0;      // every ZIP entry scanned, skipped ones included
            int cacheEntries = 0; // entries actually extracted into staging
            int jitFiles = 0;
            long lastProgressMs = 0L;
            byte[] buf = new byte[128 * 1024];

            InputStream raw = source.open();
            if (raw == null) throw new IOException(getString(R.string.status_cache_import_invalid));
            try (CountingInputStream counting = new CountingInputStream(new BufferedInputStream(raw));
                 ZipInputStream zis = new ZipInputStream(counting)) {
                ZipEntry entry;
                while ((entry = zis.getNextEntry()) != null) {
                    if (++entries > MAX_CACHE_ZIP_ENTRIES
                            || counting.count > MAX_CACHE_ZIP_BYTES) {
                        throw new IOException(getString(R.string.status_cache_import_too_large));
                    }
                    if (cacheImportCancel) {
                        throw new IOException(getString(R.string.status_cache_import_cancelled));
                    }
                    String rel = normalizeCacheEntry(entry.getName());
                    if (rel == null) {
                        // Non-cache entry (saves/config/metadata/...): drain it
                        // in chunks so progress and cancel stay responsive even
                        // when most of the ZIP is data we will never extract.
                        int skipped;
                        while ((skipped = zis.read(buf)) > 0) {
                            if (cacheImportCancel) {
                                throw new IOException(getString(R.string.status_cache_import_cancelled));
                            }
                            long now = System.currentTimeMillis();
                            if (now - lastProgressMs >= 250L) {
                                lastProgressMs = now;
                                postCacheImportProgress(total, counting.count, sourceSize);
                            }
                        }
                        continue;
                    }
                    if (++cacheEntries > MAX_CACHE_ENTRIES) {
                        throw new IOException(getString(R.string.status_cache_import_too_large));
                    }
                    if (!seenPaths.add(rel)) {
                        throw new IOException(getString(R.string.status_cache_import_invalid));
                    }
                    File dest = new File(staging, rel);
                    String destCanon = dest.getCanonicalPath();
                    if (!destCanon.equals(stagingCanon)
                            && !destCanon.startsWith(stagingCanon + File.separator)) {
                        throw new IOException(getString(R.string.status_cache_import_unsafe));
                    }
                    if (entry.isDirectory() || rel.endsWith("/")) {
                        if (!dest.exists() && !dest.mkdirs()) {
                            throw new IOException(getString(R.string.imp_write_failed, dest.getAbsolutePath()));
                        }
                        continue;
                    }
                    long declared = entry.getSize();
                    if (declared > MAX_CACHE_FILE_BYTES || declared > extractLimit - total) {
                        throw new IOException(getString(R.string.status_cache_import_too_large));
                    }
                    File parent = dest.getParentFile();
                    if (parent != null && !parent.exists() && !parent.mkdirs()) {
                        throw new IOException(getString(R.string.imp_write_failed, parent.getAbsolutePath()));
                    }
                    long fileBytes = 0L;
                    try (OutputStream out = new FileOutputStream(dest)) {
                        int n;
                        while ((n = zis.read(buf)) > 0) {
                            if (cacheImportCancel) {
                                throw new IOException(getString(R.string.status_cache_import_cancelled));
                            }
                            fileBytes += n;
                            total += n;
                            if (fileBytes > MAX_CACHE_FILE_BYTES || total > extractLimit) {
                                throw new IOException(getString(R.string.status_cache_import_too_large));
                            }
                            out.write(buf, 0, n);
                            long now = System.currentTimeMillis();
                            if (now - lastProgressMs >= 250L) {
                                lastProgressMs = now;
                                postCacheImportProgress(total, counting.count, sourceSize);
                            }
                        }
                    }
                    if (rel.startsWith("jit_cache/")) {
                        jitFiles++;
                        jitBytes += fileBytes;
                    }
                }
                // Also bounds a source whose size was unknown up front (the
                // document picker may not report one): compressed bytes read
                // can never exceed the ZIP limit, skipped entries included.
                if (counting.count > MAX_CACHE_ZIP_BYTES) {
                    throw new IOException(getString(R.string.status_cache_import_too_large));
                }
            }
            if (entries == 0 || jitFiles == 0 || jitBytes <= 0L) {
                throw new IOException(getString(R.string.status_cache_import_invalid));
            }
            installStagedCache(staging, overwriteConfirmed, stamp);
            return total;
        } finally {
            deleteRecursive(staging);
        }
    }

    private void postCacheImportProgress(long extractedTotal, long zipRead, long sourceSize) {
        ui.post(() -> {
            if (!cacheImporting) return;
            String mb = String.format(Locale.ROOT, "%.1f",
                    extractedTotal / (1024.0 * 1024.0));
            if (sourceSize > 0L) {
                int pct = (int) Math.min(100L, zipRead * 100L / sourceSize);
                bar.setIndeterminate(false);
                bar.setProgress((int) Math.min(1000L, zipRead * 1000L / sourceSize));
                status.setText(getString(cacheImportEmbedded
                        ? R.string.status_cache_embedded_progress
                        : R.string.status_cache_import_progress, mb, pct));
            } else {
                status.setText(getString(cacheImportEmbedded
                        ? R.string.status_cache_embedded_progress_unknown
                        : R.string.status_cache_import_progress_unknown, mb));
            }
        });
    }

    /** Returns a safe path under jit_cache/ or dxvk269_cache/, null for an
     *  entry that is not cache (container folders, saves, config, macOS
     *  metadata: skipped, never extracted), and throws for an unsafe name.
     *  The cache folder may sit at any depth, so a ZIP of the whole app-data
     *  folder (data/.../files/user/jit_cache/...) works as-is; everything
     *  before the first jit_cache/dxvk269_cache component is dropped. Two
     *  different prefixes mapping to the same cache path still collide in
     *  the caller's seenPaths check and reject the ZIP. */
    private String normalizeCacheEntry(String rawName) throws IOException {
        if (rawName == null) throw new IOException(getString(R.string.status_cache_import_unsafe));
        String name = rawName.replace('\\', '/').trim();
        while (name.startsWith("./")) name = name.substring(2);
        if (name.isEmpty() || ".".equals(name)) return null;
        // Absolute paths and drive/colon names stay hard errors, even on
        // entries that would otherwise be skipped: a ZIP made from a real
        // data folder never contains them, so they mark a hostile or
        // corrupt archive rather than data to silently step over.
        if (name.startsWith("/") || name.contains(":")) {
            throw new IOException(getString(R.string.status_cache_import_unsafe));
        }
        String[] parts = name.split("/");
        for (String part : parts) {
            // Same reasoning for ".." anywhere in the name, cache or not:
            // fail closed instead of guessing which entries are harmless.
            // Nothing has been installed at this point; the staging folder
            // is discarded and the existing cache is untouched.
            if ("..".equals(part)) {
                throw new IOException(getString(R.string.status_cache_import_unsafe));
            }
        }
        int offset = -1;
        for (int i = 0; i < parts.length; i++) {
            // macOS resource-fork copies (__MACOSX/.../jit_cache/._file)
            // are metadata, not the real cache.
            if ("__MACOSX".equals(parts[i])) return null;
            if ("jit_cache".equals(parts[i]) || "dxvk269_cache".equals(parts[i])) {
                offset = i;
                break;
            }
        }
        if (offset < 0) return null; // not cache: skip, never extract
        StringBuilder rel = new StringBuilder();
        for (int i = offset; i < parts.length; i++) {
            if (parts[i].isEmpty() || ".".equals(parts[i])) continue;
            if (rel.length() > 0) rel.append('/');
            rel.append(parts[i]);
        }
        if (name.endsWith("/") && rel.length() > 0) rel.append('/');
        return rel.toString();
    }

    private void installStagedCache(File staging, boolean overwriteConfirmed, String stamp)
            throws IOException {
        File user = userDir(this);
        String[] tops = { "jit_cache", "dxvk269_cache" };
        List<File> installed = new ArrayList<>();
        List<File> backups = new ArrayList<>();
        try {
            for (String top : tops) {
                File staged = new File(staging, top);
                if (!staged.isDirectory()) continue;
                File dest = new File(user, top);
                if (dest.exists() && dirSize(dest) > 0L && !overwriteConfirmed) {
                    throw new IOException(getString(R.string.status_cache_import_exists));
                }
                File backup = null;
                if (dest.exists()) {
                    backup = new File(user, ".cache-backup-" + top + "-" + stamp);
                    deleteRecursive(backup);
                    if (!dest.renameTo(backup)) {
                        throw new IOException(getString(R.string.imp_write_failed, dest.getAbsolutePath()));
                    }
                }
                if (!staged.renameTo(dest)) {
                    if (backup != null) backup.renameTo(dest);
                    throw new IOException(getString(R.string.imp_write_failed, dest.getAbsolutePath()));
                }
                installed.add(dest);
                backups.add(backup);
            }
            if (installed.isEmpty()) {
                throw new IOException(getString(R.string.status_cache_import_invalid));
            }
            for (File backup : backups) if (backup != null) deleteRecursive(backup);
        } catch (IOException | RuntimeException e) {
            // Roll back any folder already swapped if the second one failed.
            for (int i = installed.size() - 1; i >= 0; i--) {
                File dest = installed.get(i);
                File backup = backups.get(i);
                deleteRecursive(dest);
                if (backup != null && backup.exists()) backup.renameTo(dest);
            }
            throw e;
        }
    }

    private void showDriverFailureWarning() {
        File marker = new File(new File(getCacheDir(), "adrenotools"), "driver_failed.txt");
        if (!marker.isFile()) return;
        String detail = readSmallFile(marker);
        if (detail.isEmpty()) detail = marker.getAbsolutePath();
        status.setText(getString(R.string.drv_failed_warning, detail));
    }

    private String readSmallFile(File f) {
        if (!f.isFile()) return "";
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] b = new byte[(int) Math.min(f.length(), 4096)];
            int n = fis.read(b);
            return n > 0 ? new String(b, 0, n, StandardCharsets.UTF_8).trim() : "";
        } catch (Exception e) {
            return "";
        }
    }

    private void appendDiagnosticHeader(StringBuilder sb) {
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        sb.append("=== Resident Evil 7: Biohazard (Project Biohazard) Diagnostic Header ===\n");
        boolean hasAot = Re7Activity.hasBundledAot(this);
        sb.append("App: v").append(BuildConfig.VERSION_NAME)
          .append(" (code ").append(BuildConfig.VERSION_CODE)
          .append(hasAot ? ", ARM64 AOT + Lazy JIT re2jit-v4" : (BuildConfig.LAZY_JIT ? ", Lazy JIT re2jit-v4" : ", AOT")).append(")\n");
        sb.append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
          .append(" (Android ").append(Build.VERSION.RELEASE).append(" / API ").append(Build.VERSION.SDK_INT);
        if (Build.VERSION.SDK_INT >= 31 && Build.SOC_MODEL != null && !Build.SOC_MODEL.isEmpty()) {
            sb.append(" / SoC ").append(Build.SOC_MODEL);
        }
        sb.append(")\n");
        sb.append("Launcher Settings: res=").append(p.getString(PREF_RES, defaultRes()))
          .append(" aspect=").append(p.getString(PREF_ASPECT, "full"))
          .append(" interlaced=").append(p.getString(PREF_INTERLACED, "auto"))
          .append(" gpuprof=").append(p.getBoolean(PREF_GPU_PROF, false))
          .append(" fq=").append(p.getInt(PREF_FRAME_QUEUE, 1))
          .append(" tbdrSafe=").append(p.getBoolean(PREF_TBDR_SAFE, true))
          .append(" thermalAdaptive=").append(p.getBoolean(PREF_THERMAL_ADAPTIVE, false))
          .append(" dxvk=").append(p.getString(PREF_DXVK_VER, "1.9.2"))
          .append(" async=").append(p.getString(PREF_DXVK_ASYNC, "gpl_async"))
          .append(" vram=").append(p.getString(PREF_VRAM_MB, "2048"))
          .append(" rumble=").append(p.getInt(PREF_RUMBLE, 3))
          .append(" preset=").append(p.getString(PREF_PRESET, defaultPreset()))
          .append(" fps=").append(p.getInt(PREF_FPS, defaultFps()))
          .append(" driver=").append(p.getString(VulkanDriverManager.PREF_DRIVER_MODE, "auto"))
          .append(" touch=").append(p.getString(PREF_TOUCH, "auto"))
          .append(" hud=").append(p.getBoolean(PREF_FPS_HUD, false))
          .append(" turbo=").append(p.getBoolean(PREF_ADRENO_TURBO, false))
          .append(" perf=").append(p.getBoolean(PREF_PERF_LOG, false))
          .append(" jitCompat=").append(p.getBoolean(PREF_JIT_COMPAT, false))
          .append(" jitPrecompile=").append(p.getBoolean(PREF_JIT_PRECOMPILE, true))
          .append(" jitPrecompileAll=").append(p.getBoolean(PREF_JIT_PRECOMPILE_ALL, false))
          .append(" resIdxFix=").append(p.getBoolean(PREF_RES_IDX_FIX, true))
          .append(" cpu=").append(p.getString(PREF_CPU_CORES, "6"))
          .append(" shaders=").append(p.getString(PREF_SHADER_THREADS, "2")).append('\n');
        VulkanDriverManager.CustomDriver cd = VulkanDriverManager.findSelected(this, p);
        if (cd != null) {
            sb.append("Custom Vulkan Driver: ").append(cd.name).append(" (").append(cd.dirPath).append('/').append(cd.libName).append(")\n");
        }
        String lastDiag = readSmallFile(new File(userDir(this), "last_diag.txt"));
        if (!lastDiag.isEmpty()) {
            sb.append(lastDiag).append('\n');
        } else {
            String gpuModel = readSmallFile(new File("/sys/class/kgsl/kgsl-3d0/gpu_model"));
            if (!gpuModel.isEmpty()) sb.append("GPU: ").append(gpuModel).append('\n');
        }
        sb.append("GameDir: ").append(gameDir(this).getAbsolutePath()).append('\n');
        File jitDir = new File(userDir(this), "jit_cache");
        File[] jfs = jitDir.listFiles();
        if (jfs != null && jfs.length > 0) {
            long aotBytes = 0, ovlBytes = 0;
            for (File jf : jfs) {
                if (jf == null || !jf.isFile()) continue;
                if (jf.getName().contains("-aot-")) aotBytes += jf.length();
                else if (jf.getName().endsWith(".bin")) ovlBytes += jf.length();
            }
            sb.append("JIT Cache: AOT=").append(aotBytes / (1024 * 1024)).append(" MiB, Overlay=")
              .append(ovlBytes >= 1024 * 1024 ? (ovlBytes / (1024 * 1024)) + " MiB" : (ovlBytes / 1024) + " KiB").append('\n');
        }
        String preProgress = readSmallFile(new File(jitDir, "precompile_all.progress"));
        if (!preProgress.isEmpty()) sb.append("JIT Precompile All: ").append(preProgress.trim()).append('\n');
        /* B1: last-session verdict up top, so whoever reads the exported
         * log sees duration/worst frame windows/thermal/fatals before
         * the megabyte tail. Bounded tail read; marked when truncated. */
        File runtimeLog = new File(userDir(this), "runtime.log");
        if (runtimeLog.isFile() && runtimeLog.length() > 0L) {
            String one = LogSummary.parse(readLogTailText(runtimeLog, 1024L * 1024L)).oneLine();
            if (!one.isEmpty()) {
                sb.append(one);
                if (runtimeLog.length() > 1024L * 1024L) sb.append(" [log tail]");
                sb.append('\n');
            }
        }
        sb.append("=================================================\n");
    }

    private void appendTailFiltered(StringBuilder sb, File f, long maxBytes, String tag) {
        if (!f.isFile()) { sb.append("(not present)\n"); return; }
        long len = f.length();
        if (len <= 0L) { sb.append("(empty)\n"); return; }
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            int cap = (int) Math.min(len, maxBytes);
            if (len > cap) {
                raf.seek(len - cap);
                sb.append("[").append(tag).append("] truncated first ").append((len - cap) / 1024L).append(" KB of ").append(f.getName()).append('\n');
            }
            byte[] buf = new byte[cap];
            raf.readFully(buf);
            String text = new String(buf, StandardCharsets.UTF_8);
            String[] lines = text.split("\n");
            int start = len > cap && lines.length > 1 ? 1 : 0;
            int suppressed = 0;
            for (int i = start; i < lines.length; i++) {
                String line = lines[i];
                /* Collapse repetitive teardown/DXGI query spam so real errors stay visible */
                if (line.contains("Unknown interface query") || line.contains("DeleteCriticalSection")
                        || line.contains("VirtualFree") || line.startsWith("warn:  hp: fence sync")) {
                    suppressed++;
                    continue;
                }
                sb.append(line).append('\n');
            }
            if (suppressed > 0) sb.append("[").append(tag).append("] filtered ").append(suppressed).append(" noisy lines\n");
        } catch (Exception e) {
            sb.append("[").append(tag).append("] read error (").append(f.getName()).append("): ").append(e.getMessage()).append('\n');
        }
    }

    /** Bounded tail of a log file as text ("" when absent/unreadable).
     *  First partial line of a truncated tail is dropped. */
    private String readLogTailText(File f, long maxBytes) {
        if (!f.isFile() || f.length() <= 0L) return "";
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            long len = f.length();
            int cap = (int) Math.min(len, maxBytes);
            if (len > cap) raf.seek(len - cap);
            byte[] buf = new byte[cap];
            raf.readFully(buf);
            String text = new String(buf, StandardCharsets.UTF_8);
            if (len > cap) {
                int nl = text.indexOf('\n');
                if (nl >= 0) text = text.substring(nl + 1);
            }
            return text;
        } catch (Exception e) {
            return "";
        }
    }

    /* B1: last-session summary dialog. Parses a bounded runtime.log tail
     * on a background thread (LogSummary, pure Java); only sections the
     * log actually recorded are shown. Read-only: no settings, caches or
     * saves are touched. */
    private void showSessionSummary() {
        File logFile = new File(userDir(this), "runtime.log");
        new Thread(() -> {
            final long tailBytes = 4L * 1024L * 1024L;
            LogSummary sum = LogSummary.parse(readLogTailText(logFile, tailBytes));
            boolean truncated = logFile.isFile() && logFile.length() > tailBytes;
            ui.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                String msg;
                if (!sum.hasAnything()) {
                    msg = getString(R.string.summary_empty);
                } else {
                    StringBuilder sb = new StringBuilder();
                    if (sum.sessionMs >= 0)
                        sb.append(getString(R.string.summary_duration, sum.sessionMs / 60000.0)).append("\n\n");
                    if (!sum.diagLine.isEmpty()) sb.append(sum.diagLine).append("\n\n");
                    if (sum.presents >= 0 || sum.lastFps >= 0)
                        sb.append(getString(R.string.summary_presents, Math.max(0L, sum.presents),
                                sum.lastFps >= 0 ? String.format(Locale.US, "%.1f", sum.lastFps) : "-")).append("\n\n");
                    if (sum.stutterWindows > 0)
                        sb.append(getString(R.string.summary_stutter, sum.stutterWindows,
                                sum.worstP99Ms, sum.worstMaxMs, sum.lastP99Ms)).append("\n\n");
                    if (sum.spikes > 0)
                        sb.append(getString(R.string.summary_spikes, sum.spikes, sum.worstSpikeMs)).append("\n\n");
                    if (sum.thermalMaxStatus >= 0)
                        sb.append(getString(R.string.summary_thermal,
                                sum.thermalMaxStatus + " (" + sum.thermalMaxName + ")",
                                sum.thermalLastEffectiveCap,
                                getString(sum.thermalAdaptiveSeen ? R.string.opt_on : R.string.opt_off))).append("\n\n");
                    if (sum.memoryTrims > 0)
                        sb.append(getString(R.string.summary_memory, sum.memoryTrims, sum.memoryLowEvents)).append("\n\n");
                    if (sum.jitCachedFunctions >= 0)
                        sb.append(getString(R.string.summary_jit, sum.jitCachedFunctions)).append("\n\n");
                    if (sum.fatalMarkers > 0) {
                        sb.append(getString(R.string.summary_fatal, sum.fatalMarkers)).append('\n');
                        for (String ex : sum.fatalExamples) sb.append("• ").append(ex).append('\n');
                        sb.append('\n');
                    }
                    if (truncated) sb.append(getString(R.string.summary_tail_note));
                    msg = sb.toString().trim();
                }
                final String shown = msg;
                new AlertDialog.Builder(this)
                        .setTitle(R.string.summary_title)
                        .setMessage(shown)
                        .setPositiveButton(android.R.string.ok, null)
                        .setNeutralButton(R.string.summary_copy, (d, w) -> {
                            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                            if (cm != null) {
                                cm.setPrimaryClip(ClipData.newPlainText("re7-session-summary", shown));
                                status.setText(R.string.summary_copied);
                            }
                        })
                        .show();
            });
        }, "session-summary").start();
    }

    /* B2: one-tap save backup. Zips the flat save files the Steam shim
     * writes into saveDir (W64_SAVEDIR; see runtime/src/steam.c
     * steam_save_path -- names are flattened, no subdirectories) to a
     * user-picked document, so no storage permission is needed and the
     * backup can leave the phone (Drive/USB). In-flight atomic-write
     * ".tmp" files are skipped; ".bak" files are kept. If the fallback
     * userDir/steam_saves also holds saves (media dir was unavailable
     * on some earlier launch) they ride along under steam_saves/ so
     * nothing is silently left behind. Restore = unzip into the
     * accessible saves folder (Help shows the path). Read-only. */
    private List<File> saveFilesIn(File dir) {
        List<File> out = new ArrayList<>();
        File[] list = dir != null ? dir.listFiles() : null;
        if (list != null) {
            java.util.Arrays.sort(list, (a, b) -> a.getName().compareTo(b.getName()));
            for (File f : list) {
                if (f.isFile() && !f.getName().endsWith(".tmp")) out.add(f);
            }
        }
        return out;
    }

    private void backupSaves() {
        File primary = saveDir(this);
        File fallback = new File(userDir(this), "steam_saves");
        boolean sameDir;
        try { sameDir = primary.getCanonicalPath().equals(fallback.getCanonicalPath()); }
        catch (Exception e) { sameDir = primary.equals(fallback); }
        if (saveFilesIn(primary).isEmpty() && (sameDir || saveFilesIn(fallback).isEmpty())) {
            status.setText(R.string.status_saves_empty);
            return;
        }
        String ts = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new java.util.Date());
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/zip");
        i.putExtra(Intent.EXTRA_TITLE, "re7-saves-" + ts + ".zip");
        try {
            startActivityForResult(i, EXPORT_SAVES);
        } catch (Exception e) {
            status.setText(getString(R.string.status_saves_backup_failed, String.valueOf(e.getMessage())));
        }
    }

    private void writeSavesBackup(Uri uri) {
        new Thread(() -> {
            try {
                File primary = saveDir(this);
                File fallback = new File(userDir(this), "steam_saves");
                boolean sameDir;
                try { sameDir = primary.getCanonicalPath().equals(fallback.getCanonicalPath()); }
                catch (Exception e) { sameDir = primary.equals(fallback); }
                List<File> main = saveFilesIn(primary);
                List<File> extra = sameDir ? new ArrayList<>() : saveFilesIn(fallback);
                long total = 0;
                for (File f : main) total += f.length();
                for (File f : extra) total += f.length();
                if (main.size() + extra.size() > 4096)
                    throw new IOException("too many save files: " + (main.size() + extra.size()));
                if (total > 1024L * 1024L * 1024L)
                    throw new IOException("saves too large: " + (total >> 20) + " MiB");
                int count = 0;
                long written = 0;
                try (OutputStream os = getContentResolver().openOutputStream(uri, "wt")) {
                    if (os == null) throw new IOException("openOutputStream returned null");
                    try (ZipOutputStream zos = new ZipOutputStream(os)) {
                        byte[] buf = new byte[65536];
                        for (int pass = 0; pass < 2; pass++) {
                            List<File> files = pass == 0 ? main : extra;
                            String prefix = pass == 0 ? "" : "steam_saves/";
                            for (File f : files) {
                                zos.putNextEntry(new ZipEntry(prefix + f.getName()));
                                try (FileInputStream fis = new FileInputStream(f)) {
                                    int n;
                                    while ((n = fis.read(buf)) > 0) { zos.write(buf, 0, n); written += n; }
                                }
                                zos.closeEntry();
                                count++;
                            }
                        }
                    }
                }
                final int c = count;
                final long kb = Math.max(1L, (written + 1023L) / 1024L);
                ui.post(() -> status.setText(getString(R.string.status_saves_backed_up, c, kb)));
            } catch (Exception e) {
                ui.post(() -> status.setText(getString(R.string.status_saves_backup_failed,
                        String.valueOf(e.getMessage()))));
            }
        }, "saves-backup").start();
    }

    private void copyRuntimeLog() {
        StringBuilder sb = new StringBuilder();
        appendDiagnosticHeader(sb);
        File logFile = new File(userDir(this), "runtime.log");
        boolean hasLog = logFile.isFile() && logFile.length() > 0L;
        if (hasLog) {
            appendTailFiltered(sb, logFile, 256L * 1024L, "copy-log");
        }
        File errFile = new File(userDir(this), "mali_crash_log.txt");
        if (!errFile.isFile()) errFile = new File(userDir(this), "stderr.log");
        if (errFile.isFile() && errFile.length() > 0L) {
            String errTail = readSmallFile(errFile);
            if (!errTail.isEmpty()) {
                sb.append("\n--- stderr / JIT ---\n").append(errTail).append('\n');
            }
        }
        String out = sb.toString();
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("re7-runtime.log", out));
            if (hasLog) status.setText(getString(R.string.status_log_copied, Math.max(1, out.length() / 1024)));
            else status.setText(R.string.status_log_empty);
        }
    }

    private String buildExportLog() {
        StringBuilder sb = new StringBuilder(65536);
        appendDiagnosticHeader(sb);
        File u = userDir(this);
        sb.append("\n=== runtime.log ===\n");
        appendTailFiltered(sb, new File(u, "runtime.log"), 2L * 1024L * 1024L, "export-log");

        File errFile = new File(u, "mali_crash_log.txt");
        if (!errFile.isFile()) errFile = new File(u, "stderr.log");
        if (errFile.isFile() && errFile.length() > 0L) {
            sb.append("\n=== ").append(errFile.getName()).append(" ===\n");
            appendTailFiltered(sb, errFile, 512L * 1024L, "export-log");
        }

        File[] extras = u.listFiles((dir, name) -> {
            String lo = name.toLowerCase(Locale.US);
            return lo.startsWith("crash") || lo.startsWith("stopdump") || lo.startsWith("port-last-trap")
                    || lo.endsWith("_d3d11.log") || lo.endsWith("_dxgi.log") || lo.endsWith(".dmp.txt");
        });
        if (extras != null && extras.length > 0) {
            java.util.Arrays.sort(extras, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            int count = Math.min(extras.length, 4);
            for (int i = 0; i < count; i++) {
                if (!extras[i].isFile() || extras[i].length() <= 0L) continue;
                sb.append("\n=== ").append(extras[i].getName()).append(" ===\n");
                appendTailFiltered(sb, extras[i], 256L * 1024L, "export-log");
            }
        }

        sb.append("\n=== logcat (recent process lines) ===\n");
        try {
            Process proc = new ProcessBuilder("logcat", "-d", "-t", "200", "--pid=" + android.os.Process.myPid())
                    .redirectErrorStream(true).start();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                int totalChars = 0;
                while ((line = br.readLine()) != null && totalChars < 65536) {
                    sb.append(line).append('\n');
                    totalChars += line.length() + 1;
                }
            }
            proc.destroy();
        } catch (Exception e) {
            sb.append("(logcat unavailable: ").append(e.getMessage()).append(")\n");
        }
        return sb.toString();
    }

    private void exportRuntimeLog() {
        String ts = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new java.util.Date());
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("text/plain");
        i.putExtra(Intent.EXTRA_TITLE, "re7-log-" + ts + ".txt");
        try {
            startActivityForResult(i, EXPORT_LOG);
        } catch (Exception e) {
            status.setText(getString(R.string.status_log_export_failed, String.valueOf(e.getMessage())));
        }
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Intent launchIntent = getIntent();
        if (!isTaskRoot() && launchIntent != null
                && Intent.ACTION_MAIN.equals(launchIntent.getAction())
                && launchIntent.hasCategory(Intent.CATEGORY_LAUNCHER)) {
            finish();
            return;
        }
        for (File d : allImportDirs(this)) d.mkdirs();
        userDir(this).mkdirs();
        saveDir(this);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(28), dp(22), dp(28), dp(22));
        col.setBackgroundColor(Color.rgb(18, 14, 16));

        TextView title = new TextView(this);
        title.setText(R.string.app_name);
        title.setTextColor(Color.rgb(218, 56, 58));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 32);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        col.addView(title);

        TextView credit = new TextView(this);
        credit.setText("Modified and Enhanced by XHYN_PH");
        credit.setTextColor(Color.rgb(236, 132, 134));
        credit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        credit.setPaintFlags(credit.getPaintFlags() | android.graphics.Paint.UNDERLINE_TEXT_FLAG);
        credit.setPadding(0, dp(2), 0, dp(4));
        credit.setOnClickListener(v -> {
            try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://youtube.com/@xhyn_ph"))); }
            catch (Throwable ignored) { }
        });
        col.addView(credit);

        TextView sub = new TextView(this);
        sub.setText(getString((!BuildConfig.LAZY_JIT || Re7Activity.hasBundledAot(this)) ? R.string.subtitle_aot : R.string.subtitle_lazy, BuildConfig.VERSION_NAME));
        sub.setTextColor(Color.rgb(182, 174, 170));
        sub.setPadding(0, 0, 0, dp(14));
        col.addView(sub);

        status = new TextView(this);
        status.setTextColor(Color.rgb(236, 232, 228));
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        status.setPadding(0, 0, 0, dp(8));
        col.addView(status);

        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        bar.setVisibility(View.GONE);
        col.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(14)));

        LinearLayout.LayoutParams wp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(8), 0, 0);
        play = new Button(this);
        play.setText(R.string.btn_play);
        play.setOnClickListener(v -> startGame());
        importBtn = new Button(this);
        importBtn.setText(R.string.btn_import_folder);
        importBtn.setOnClickListener(v -> pickFolder());
        packBtn = new Button(this);
        packBtn.setText(R.string.btn_import_pack);
        packBtn.setOnClickListener(v -> pickPack());
        cancelBtn = new Button(this);
        cancelBtn.setText(R.string.btn_cancel);
        cancelBtn.setVisibility(View.GONE);
        cancelBtn.setOnClickListener(v -> {
            if (cacheImporting) {
                cacheImportCancel = true;
                HttpURLConnection conn = cacheDownloadConnection;
                if (conn != null) conn.disconnect();
            }
            else if (importer != null) importer.cancel();
        });
        row.addView(play, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.8f));
        row.addView(importBtn, wp);
        row.addView(packBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.2f));
        row.addView(cancelBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        col.addView(row);

        maliPresetBtn = new Button(this);
        maliPresetBtn.setText(R.string.btn_mali_g99_preset);
        maliPresetBtn.setOnClickListener(v -> applyMaliG99Preset());
        LinearLayout.LayoutParams maliLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        maliLp.topMargin = dp(8);
        col.addView(maliPresetBtn, maliLp);

        LinearLayout settingsRow1 = new LinearLayout(this);
        settingsRow1.setOrientation(LinearLayout.HORIZONTAL);
        settingsRow1.setPadding(0, dp(8), 0, 0);
        presetBtn = new Button(this);
        presetBtn.setOnClickListener(v -> {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            String cur = p.getString(PREF_PRESET, defaultPreset());
            String next = "low".equals(cur) ? "balanced" : "balanced".equals(cur) ? "high" : "low";
            p.edit().putString(PREF_PRESET, next).apply();
            updateSettingButtons();
        });
        resBtn = new Button(this);
        resBtn.setOnClickListener(v -> {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            String cur = p.getString(PREF_RES, defaultRes());
            String next = "720".equals(cur) ? "900" : "900".equals(cur) ? "1080" : "1080".equals(cur) ? "native" : "native".equals(cur) ? "540" : "720";
            p.edit().putString(PREF_RES, next).apply();
            updateSettingButtons();
        });
        fpsBtn = new Button(this);
        fpsBtn.setOnClickListener(v -> {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            int cur = p.getInt(PREF_FPS, defaultFps());
            int next = (cur == 60) ? 48 : (cur == 48) ? 30 : 60;
            p.edit().putInt(PREF_FPS, next).apply();
            updateSettingButtons();
        });
        settingsRow1.addView(presetBtn, wp);
        settingsRow1.addView(resBtn, wp);
        settingsRow1.addView(fpsBtn, wp);
        col.addView(settingsRow1);

        LinearLayout settingsRow2 = new LinearLayout(this);
        settingsRow2.setOrientation(LinearLayout.HORIZONTAL);
        settingsRow2.setPadding(0, dp(6), 0, 0);
        drvBtn = new Button(this);
        drvBtn.setOnClickListener(v -> cycleDriver());
        importDrvBtn = new Button(this);
        importDrvBtn.setText(R.string.btn_import_driver);
        importDrvBtn.setOnClickListener(v -> pickDriver());
        removeDrvBtn = new Button(this);
        removeDrvBtn.setText(R.string.btn_remove_driver);
        removeDrvBtn.setOnClickListener(v -> {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            VulkanDriverManager.CustomDriver cd = VulkanDriverManager.findSelected(this, p);
            if (cd != null) {
                VulkanDriverManager.remove(this, cd.id);
                p.edit().putString(VulkanDriverManager.PREF_DRIVER_MODE, "auto").apply();
                updateSettingButtons();
                status.setText(R.string.drv_removed);
            }
        });
        touchBtn = new Button(this);
        touchBtn.setOnClickListener(v -> {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            String cur = p.getString(PREF_TOUCH, "auto");
            String next = "auto".equals(cur) ? "on" : "on".equals(cur) ? "off" : "auto";
            p.edit().putString(PREF_TOUCH, next).apply();
            updateSettingButtons();
        });
        settingsRow2.addView(drvBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.3f));
        settingsRow2.addView(importDrvBtn, wp);
        settingsRow2.addView(removeDrvBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        settingsRow2.addView(touchBtn, wp);
        col.addView(settingsRow2);

        LinearLayout settingsRow3 = new LinearLayout(this);
        settingsRow3.setOrientation(LinearLayout.HORIZONTAL);
        settingsRow3.setPadding(0, dp(6), 0, 0);
        hudBtn = new Button(this);
        hudBtn.setOnClickListener(v -> {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            p.edit().putBoolean(PREF_FPS_HUD, !p.getBoolean(PREF_FPS_HUD, false)).apply();
            updateSettingButtons();
        });
        turboBtn = new Button(this);
        turboBtn.setOnClickListener(v -> {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            p.edit().putBoolean(PREF_ADRENO_TURBO, !p.getBoolean(PREF_ADRENO_TURBO, false)).apply();
            updateSettingButtons();
        });
        perfLogBtn = new Button(this);
        perfLogBtn.setOnClickListener(v -> {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            p.edit().putBoolean(PREF_PERF_LOG, !p.getBoolean(PREF_PERF_LOG, false)).apply();
            updateSettingButtons();
        });
        jitCompatBtn = new Button(this);
        jitCompatBtn.setOnClickListener(v -> {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            p.edit().putBoolean(PREF_JIT_COMPAT, !p.getBoolean(PREF_JIT_COMPAT, false)).apply();
            updateSettingButtons();
        });
        resIdxFixBtn = new Button(this);
        resIdxFixBtn.setOnClickListener(v -> {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            p.edit().putBoolean(PREF_RES_IDX_FIX, !p.getBoolean(PREF_RES_IDX_FIX, true)).apply();
            updateSettingButtons();
        });
        settingsRow3.addView(hudBtn, wp);
        settingsRow3.addView(turboBtn, wp);
        settingsRow3.addView(perfLogBtn, wp);
        settingsRow3.addView(jitCompatBtn, wp);
        settingsRow3.addView(resIdxFixBtn, wp);
        col.addView(settingsRow3);

        LinearLayout settingsRow4 = new LinearLayout(this);
        settingsRow4.setOrientation(LinearLayout.HORIZONTAL);
        settingsRow4.setPadding(0, dp(6), 0, 0);
        cpuBtn = new Button(this);
        cpuBtn.setOnClickListener(v -> {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            String cur = p.getString(PREF_CPU_CORES, "auto");
            String next = "auto".equals(cur) ? "6" : "6".equals(cur) ? "4" : "4".equals(cur) ? "8" : "auto";
            p.edit().putString(PREF_CPU_CORES, next).apply();
            updateSettingButtons();
        });
        shaderBtn = new Button(this);
        shaderBtn.setOnClickListener(v -> {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            String cur = p.getString(PREF_SHADER_THREADS, "2");
            String next = "2".equals(cur) ? "4" : "2";
            p.edit().putString(PREF_SHADER_THREADS, next).apply();
            updateSettingButtons();
        });
        aspectBtn = new Button(this);
        aspectBtn.setOnClickListener(v -> {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            String cur = p.getString(PREF_ASPECT, "full");
            String next = "full".equals(cur) ? "16_9" : "16_9".equals(cur) ? "16_10" : "16_10".equals(cur) ? "4_3" : "full";
            p.edit().putString(PREF_ASPECT, next).apply();
            updateSettingButtons();
        });
        jitPrecompileBtn = new Button(this);
        jitPrecompileBtn.setOnClickListener(v -> {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            p.edit().putBoolean(PREF_JIT_PRECOMPILE, !p.getBoolean(PREF_JIT_PRECOMPILE, true)).apply();
            updateSettingButtons();
        });
        settingsRow4.addView(cpuBtn, wp);
        settingsRow4.addView(shaderBtn, wp);
        settingsRow4.addView(aspectBtn, wp);
        settingsRow4.addView(jitPrecompileBtn, wp);
        col.addView(settingsRow4);

        LinearLayout settingsRow5 = new LinearLayout(this);
        settingsRow5.setOrientation(LinearLayout.HORIZONTAL);
        settingsRow5.setPadding(0, dp(6), 0, 0);
        interlacedBtn = new Button(this);
        interlacedBtn.setOnClickListener(v -> {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            String cur = p.getString(PREF_INTERLACED, "auto");
            String next = "auto".equals(cur) ? "on" : "on".equals(cur) ? "off" : "auto";
            p.edit().putString(PREF_INTERLACED, next).apply();
            updateSettingButtons();
        });
        gpuProfBtn = new Button(this);
        gpuProfBtn.setOnClickListener(v -> {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            p.edit().putBoolean(PREF_GPU_PROF, !p.getBoolean(PREF_GPU_PROF, false)).apply();
            updateSettingButtons();
        });
        jitPrecompileAllBtn = new Button(this);
        jitPrecompileAllBtn.setOnClickListener(v -> {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            boolean next = !p.getBoolean(PREF_JIT_PRECOMPILE_ALL, false);
            p.edit().putBoolean(PREF_JIT_PRECOMPILE_ALL, next).apply();
            File cancel = new File(jitCacheDir(this), "precompile_all.cancel");
            try {
                if (next) {
                    if (cancel.exists()) cancel.delete();
                    status.setText(getString(R.string.status_jit_precompile_all_armed));
                } else {
                    jitCacheDir(this).mkdirs();
                    cancel.createNewFile();
                    status.setText(getString(R.string.status_jit_precompile_all_cancelled));
                }
            } catch (Exception ignored) { }
            updateSettingButtons();
        });
        settingsRow5.addView(interlacedBtn, wp);
        settingsRow5.addView(gpuProfBtn, wp);
        settingsRow5.addView(jitPrecompileAllBtn, wp);
        col.addView(settingsRow5);

        LinearLayout settingsRow6 = new LinearLayout(this);
        settingsRow6.setOrientation(LinearLayout.HORIZONTAL);
        settingsRow6.setPadding(0, dp(6), 0, 0);
        frameQueueBtn = new Button(this);
        frameQueueBtn.setOnClickListener(v -> {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            int cur = p.getInt(PREF_FRAME_QUEUE, 1);
            int next = (cur == 1) ? 2 : (cur == 2) ? 3 : 1;
            p.edit().putInt(PREF_FRAME_QUEUE, next).apply();
            updateSettingButtons();
        });
        tbdrSafeBtn = new Button(this);
        tbdrSafeBtn.setOnClickListener(v -> {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            p.edit().putBoolean(PREF_TBDR_SAFE, !p.getBoolean(PREF_TBDR_SAFE, true)).apply();
            updateSettingButtons();
        });
        thermalBtn = new Button(this);
        thermalBtn.setOnClickListener(v -> {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            p.edit().putBoolean(PREF_THERMAL_ADAPTIVE, !p.getBoolean(PREF_THERMAL_ADAPTIVE, false)).apply();
            updateSettingButtons();
        });
        settingsRow6.addView(frameQueueBtn, wp);
        settingsRow6.addView(tbdrSafeBtn, wp);
        settingsRow6.addView(thermalBtn, wp);
        col.addView(settingsRow6);

        LinearLayout settingsRow7 = new LinearLayout(this);
        settingsRow7.setOrientation(LinearLayout.HORIZONTAL);
        settingsRow7.setPadding(0, dp(6), 0, 0);
        dxvkBtn = new Button(this);
        dxvkBtn.setOnClickListener(v -> {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            String cur = p.getString(PREF_DXVK_VER, "1.9.2");
            String next = "1.9.2".equals(cur) ? "2.6.9" : "2.6.9".equals(cur) ? "1.10.3-async" : "1.9.2";
            p.edit().putString(PREF_DXVK_VER, next).apply();
            updateSettingButtons();
        });
        asyncBtn = new Button(this);
        asyncBtn.setOnClickListener(v -> {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            String cur = p.getString(PREF_DXVK_ASYNC, "gpl_async");
            String next = "gpl_async".equals(cur) ? "async" : "async".equals(cur) ? "off" : "gpl_async";
            p.edit().putString(PREF_DXVK_ASYNC, next).apply();
            updateSettingButtons();
        });
        vramBtn = new Button(this);
        vramBtn.setOnClickListener(v -> {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            String cur = p.getString(PREF_VRAM_MB, "2048");
            String next = "auto".equals(cur) ? "1800" : "1800".equals(cur) ? "2048" : "2048".equals(cur) ? "3072"
                    : "3072".equals(cur) ? "4096" : "4096".equals(cur) ? "6144" : "auto";
            p.edit().putString(PREF_VRAM_MB, next).apply();
            updateSettingButtons();
        });
        rumbleBtn = new Button(this);
        rumbleBtn.setOnClickListener(v -> {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            int cur = p.getInt(PREF_RUMBLE, 3);
            int next = (cur == 3) ? 1 : (cur == 1) ? 2 : (cur == 2) ? 0 : 3;
            p.edit().putInt(PREF_RUMBLE, next).apply();
            updateSettingButtons();
        });
        settingsRow7.addView(dxvkBtn, wp);
        settingsRow7.addView(asyncBtn, wp);
        settingsRow7.addView(vramBtn, wp);
        settingsRow7.addView(rumbleBtn, wp);
        col.addView(settingsRow7);

        updateSettingButtons();

        LinearLayout toolsRow = new LinearLayout(this);
        toolsRow.setOrientation(LinearLayout.HORIZONTAL);
        toolsRow.setPadding(0, dp(6), 0, 0);
        if (BuildConfig.LAZY_JIT) {
            clearJitBtn = new Button(this);
            clearJitBtn.setOnClickListener(v -> {
                if (!confirmClear(1, "JIT")) return;
                deleteRecursive(jitCacheDir(this));
                updateJitCacheButton();
                status.setText(R.string.status_jit_cache_cleared);
            });
            toolsRow.addView(clearJitBtn, wp);
        }
        clearDxvkBtn = new Button(this);
        clearDxvkBtn.setOnClickListener(v -> {
            if (!confirmClear(2, "DXVK/pipeline")) return;
            File u = userDir(this);
            deleteRecursive(new File(u, "dxvk_cache"));
            deleteRecursive(new File(u, "dxvk269_cache"));
            deleteRecursive(new File(u, "dxvk1103_cache"));
            new File(u, "app_process64.dxvk-cache").delete();
            new File(u, "vk_pipeline.cache").delete();
            new File(u, "vk_pipeline.cache.tmp").delete();
            updateJitCacheButton();
            status.setText(R.string.status_dxvk_cache_cleared);
        });
        toolsRow.addView(clearDxvkBtn, wp);
        clearMesaBtn = new Button(this);
        clearMesaBtn.setOnClickListener(v -> {
            if (!confirmClear(3, "Mesa/driver")) return;
            File u = userDir(this);
            deleteRecursive(new File(u, "mesa_cache"));
            deleteRecursive(new File(getCacheDir(), "mesa_cache"));
            deleteRecursive(new File(getCacheDir(), "adrenotools"));
            updateJitCacheButton();
            status.setText(R.string.status_mesa_cache_cleared);
        });
        toolsRow.addView(clearMesaBtn, wp);
        col.addView(toolsRow);
        updateJitCacheButton();

        LinearLayout cacheRow = new LinearLayout(this);
        cacheRow.setOrientation(LinearLayout.HORIZONTAL);
        cacheRow.setPadding(0, dp(6), 0, 0);
        importCacheBtn = new Button(this);
        importCacheBtn.setText(R.string.btn_import_optimized_cache);
        importCacheBtn.setOnClickListener(v -> pickCacheZip());
        cacheRow.addView(importCacheBtn, wp);
        downloadCacheBtn = new Button(this);
        downloadCacheBtn.setText(R.string.btn_download_optimized_cache);
        downloadCacheBtn.setOnClickListener(v -> confirmAndDownloadCache());
        cacheRow.addView(downloadCacheBtn, wp);
        col.addView(cacheRow);

        LinearLayout logRow = new LinearLayout(this);
        logRow.setOrientation(LinearLayout.HORIZONTAL);
        logRow.setPadding(0, dp(6), 0, 0);
        copyLogBtn = new Button(this);
        copyLogBtn.setText(R.string.btn_copy_log);
        copyLogBtn.setOnClickListener(v -> copyRuntimeLog());
        logRow.addView(copyLogBtn, wp);
        exportLogBtn = new Button(this);
        exportLogBtn.setText(R.string.btn_export_log);
        exportLogBtn.setOnClickListener(v -> exportRuntimeLog());
        logRow.addView(exportLogBtn, wp);
        col.addView(logRow);

        LinearLayout sessionRow = new LinearLayout(this);
        sessionRow.setOrientation(LinearLayout.HORIZONTAL);
        sessionRow.setPadding(0, dp(6), 0, 0);
        summaryBtn = new Button(this);
        summaryBtn.setText(R.string.btn_session_summary);
        summaryBtn.setOnClickListener(v -> showSessionSummary());
        sessionRow.addView(summaryBtn, wp);
        backupSavesBtn = new Button(this);
        backupSavesBtn.setText(R.string.btn_backup_saves);
        backupSavesBtn.setOnClickListener(v -> backupSaves());
        sessionRow.addView(backupSavesBtn, wp);
        col.addView(sessionRow);

        helpView = new TextView(this);
        helpView.setTextColor(Color.rgb(164, 156, 154));
        helpView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        helpView.setPadding(0, dp(14), 0, 0);
        col.addView(helpView);

        // ---- Model 2: Hero Banner (cinematic, single screen) ----
        // The original column above (every setting button, ID and listener)
        // becomes the Advanced Settings overlay unchanged; only Play,
        // status, progress and Cancel are reparented onto the hero layer.
        ((ViewGroup) play.getParent()).removeView(play);
        ((ViewGroup) cancelBtn.getParent()).removeView(cancelBtn);
        col.removeView(status);
        col.removeView(bar);

        FrameLayout root = new FrameLayout(this);
        GradientDrawable heroGradient = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[] { Color.rgb(38, 48, 34), Color.rgb(18, 22, 17), Color.rgb(8, 9, 8) });
        root.setBackground(heroGradient);
        View vignette = new View(this);
        vignette.setBackground(new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[] { Color.argb(40, 0, 0, 0), Color.TRANSPARENT, Color.argb(215, 0, 0, 0) }));
        root.addView(vignette, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.VERTICAL);
        hero.setPadding(dp(18), dp(14), dp(18), dp(16));
        root.addView(hero, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout topHud = new LinearLayout(this);
        topHud.setOrientation(LinearLayout.HORIZONTAL);
        topHud.setGravity(Gravity.CENTER_VERTICAL);
        topHud.setPadding(dp(14), dp(8), dp(14), dp(8));
        topHud.setBackground(heroBg(Color.argb(150, 16, 20, 16), Color.argb(110, 190, 170, 120), 18));
        TextView heroTitle = new TextView(this);
        heroTitle.setText(getString(R.string.hero_title, BuildConfig.VERSION_NAME));
        heroTitle.setTextColor(Color.rgb(240, 234, 222));
        heroTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        heroTitle.setTypeface(Typeface.DEFAULT_BOLD);
        heroTitle.setSingleLine(true);
        topHud.addView(heroTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        heroGpuPill = heroPill(getString(R.string.hero_gpu_pill));
        topHud.addView(heroGpuPill);
        heroDriverPill = heroPill("");
        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pillLp.leftMargin = dp(8);
        topHud.addView(heroDriverPill, pillLp);
        heroCachePill = heroPill("");
        topHud.addView(heroCachePill, pillLp);
        heroExportBtn = new Button(this);
        heroExportBtn.setText(R.string.hero_export_log);
        heroExportBtn.setOnClickListener(v -> exportRuntimeLog());
        styleHeroButton(heroExportBtn, Color.argb(170, 34, 40, 32), Color.argb(140, 190, 170, 120));
        LinearLayout.LayoutParams exportLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        exportLp.leftMargin = dp(8);
        topHud.addView(heroExportBtn, exportLp);
        hero.addView(topHud);

        View spacer = new View(this);
        hero.addView(spacer, new LinearLayout.LayoutParams(1, 0, 1f));

        status.setTextColor(Color.rgb(236, 232, 228));
        status.setBackground(heroBg(Color.argb(140, 10, 12, 10), 0, 12));
        status.setPadding(dp(12), dp(8), dp(12), dp(8));
        hero.addView(status);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(14));
        barLp.topMargin = dp(8);
        hero.addView(bar, barLp);

        LinearLayout dock = new LinearLayout(this);
        dock.setOrientation(LinearLayout.HORIZONTAL);
        dock.setGravity(Gravity.CENTER_VERTICAL);
        dock.setPadding(dp(10), dp(10), dp(10), dp(10));
        dock.setBackground(heroBg(Color.argb(175, 14, 17, 14), Color.argb(110, 190, 170, 120), 20));
        LinearLayout.LayoutParams dockLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dockLp.topMargin = dp(12);

        heroProfileBtn = new Button(this);
        heroProfileBtn.setOnClickListener(v -> cycleHeroProfile());
        styleHeroButton(heroProfileBtn, Color.argb(190, 30, 36, 28), Color.argb(170, 205, 180, 125));
        heroProfileBtn.setGravity(Gravity.CENTER_VERTICAL);
        dock.addView(heroProfileBtn, new LinearLayout.LayoutParams(0, dp(64), 1.5f));

        heroCacheBtn = new Button(this);
        heroCacheBtn.setOnClickListener(v -> {
            if (jitPrecompileAllBtn != null) jitPrecompileAllBtn.performClick();
        });
        styleHeroButton(heroCacheBtn, Color.argb(190, 30, 36, 28), Color.argb(120, 190, 170, 120));
        LinearLayout.LayoutParams centerLp = new LinearLayout.LayoutParams(0, dp(64), 0.8f);
        centerLp.leftMargin = dp(10);
        dock.addView(heroCacheBtn, centerLp);

        heroSettingsBtn = new Button(this);
        heroSettingsBtn.setText(R.string.hero_advanced_settings);
        heroSettingsBtn.setOnClickListener(v -> {
            if (advancedPanel != null) {
                advancedPanel.setVisibility(advancedPanel.getVisibility() == View.VISIBLE
                        ? View.GONE : View.VISIBLE);
            }
        });
        styleHeroButton(heroSettingsBtn, Color.argb(190, 30, 36, 28), Color.argb(120, 190, 170, 120));
        dock.addView(heroSettingsBtn, centerLp);

        play.setText(R.string.hero_play);
        play.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        play.setTypeface(Typeface.DEFAULT_BOLD);
        styleHeroButton(play, Color.rgb(178, 44, 32), Color.rgb(255, 150, 80));
        play.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        LinearLayout.LayoutParams playLp = new LinearLayout.LayoutParams(0, dp(64), 1.1f);
        playLp.leftMargin = dp(10);
        dock.addView(play, playLp);

        cancelBtn.setVisibility(View.GONE);
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(64));
        cancelLp.leftMargin = dp(10);
        dock.addView(cancelBtn, cancelLp);
        hero.addView(dock, dockLp);

        // Advanced Settings overlay: original column, untouched listeners.
        FrameLayout panel = new FrameLayout(this);
        panel.setBackgroundColor(Color.argb(242, 14, 16, 14));
        panel.setVisibility(View.GONE);
        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.addView(col);
        panel.addView(sv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        Button closePanelBtn = new Button(this);
        closePanelBtn.setText(R.string.hero_close);
        closePanelBtn.setOnClickListener(v -> panel.setVisibility(View.GONE));
        styleHeroButton(closePanelBtn, Color.argb(220, 40, 34, 30), Color.argb(170, 205, 180, 125));
        FrameLayout.LayoutParams closeLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        closeLp.gravity = Gravity.TOP | Gravity.END;
        closeLp.setMargins(dp(12), dp(12), dp(12), dp(12));
        panel.addView(closePanelBtn, closeLp);
        advancedPanel = panel;
        root.addView(panel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(root);
        updateSettingButtons();
        updateJitCacheButton();
        refresh();
        boolean autoCacheImport = maybeAutoImportEmbeddedCache() || maybeAutoImportDownloadCache();
        if (launchIntent != null && launchIntent.getBooleanExtra("autostart", false)
                && GameImporter.installed(gameDir(this))) {
            if (autoCacheImport) pendingAutostart = true;
            else startGame();
        }
    }

    @Override protected void onResume() {
        super.onResume();
        updateJitCacheButton();
        updateSettingButtons();
        if (play != null && importer == null) refresh();
        showDriverFailureWarning();
    }

    private void refresh() {
        File target = bestImportDir(this);
        String targetKind = getString(isSdCard(this, target) ? R.string.status_source_sdcard : R.string.status_source_internal);
        File obb = getObbDir();
        helpView.setText(getString(R.string.help_text,
                targetKind,
                GameImporter.freeBytes(target) / 1e9,
                target.getAbsolutePath(),
                obb != null ? obb.getAbsolutePath() : "Android/obb/ch.plum.re7recomp",
                saveDir(this).getAbsolutePath(),
                userDir(this).getAbsolutePath()));
        if (cacheImporting) {
            play.setEnabled(false);
            return;
        }

        File found = gameDir(this);
        boolean ok = GameImporter.installed(found);
        List<File> packSearch = new ArrayList<>(allObbDirs(this));
        packSearch.add(GameImporter.HUB_FALLBACK);
        File pack = ok ? null : GameImporter.findPack(packSearch);
        if (pack != null && importer == null) { unpack(pack, pack::delete); return; }
        play.setEnabled(ok);
        if (ok) {
            String src;
            if (isSdCard(this, found)) src = getString(R.string.status_source_sdcard);
            else if (obb != null && found.getAbsolutePath().startsWith(obb.getAbsolutePath())) src = getString(R.string.status_source_hub);
            else src = getString(R.string.status_source_internal);
            status.setText(getString(R.string.status_data_found, src, found.getAbsolutePath()));
        } else {
            status.setText(R.string.status_no_data);
        }
    }

    private void setBusy(boolean busy) {
        play.setEnabled(!busy && !cacheImporting && GameImporter.installed(gameDir(this)));
        importBtn.setEnabled(!busy);
        packBtn.setEnabled(!busy);
        if (importCacheBtn != null) importCacheBtn.setEnabled(!busy);
        if (backupSavesBtn != null) backupSavesBtn.setEnabled(!busy);
        if (downloadCacheBtn != null) downloadCacheBtn.setEnabled(!busy);
        if (busy) {
            if (clearJitBtn != null) clearJitBtn.setEnabled(false);
            if (clearDxvkBtn != null) clearDxvkBtn.setEnabled(false);
            if (clearMesaBtn != null) clearMesaBtn.setEnabled(false);
        } else {
            updateJitCacheButton();
        }
        cancelBtn.setVisibility(busy ? View.VISIBLE : View.GONE);
        bar.setVisibility(busy ? View.VISIBLE : View.GONE);
    }

    private void unpack(File pack, Runnable afterwards) {
        setBusy(true);
        File dest = bestImportDir(this);
        importer = new GameImporter(this, dest, (file, done, total, bps) -> ui.post(() -> {
            bar.setProgress(total > 0 ? (int) (done * 1000 / total) : 0);
            String rate = bps > 0 ? String.format(Locale.ROOT, " (%.0f MB/s)", bps / 1e6) : "";
            status.setText(getString(R.string.progress_extracting, file, done / 1e9, total / 1e9, rate));
        }));
        final GameImporter imp = importer;
        final android.os.ParcelFileDescriptor pfd = packFd;
        new Thread(() -> {
            GameImporter.Result r;
            if (pfd != null) {
                try (java.io.FileInputStream fis = new java.io.FileInputStream(pfd.getFileDescriptor())) {
                    r = imp.extractPack(fis.getChannel(), afterwards);
                } catch (Exception e) {
                    r = new GameImporter.Result(false, getString(R.string.imp_extract_failed, String.valueOf(e.getMessage())));
                }
            } else {
                r = imp.extractPack(pack, afterwards);
            }
            final GameImporter.Result res = r;
            ui.post(() -> {
                importer = null;
                if (packFd != null) { try { packFd.close(); } catch (Exception ignored) { } packFd = null; }
                setBusy(false);
                refresh();
                boolean ok = GameImporter.installed(gameDir(this));
                play.setEnabled(ok);
                status.setText(ok ? getString(R.string.status_ready_to_play, res.message) : res.message);
            });
        }, "unpack").start();
    }

    /** 2-tap confirm for cache-clear buttons: first tap arms for 3 s and explains the cost. */
    private boolean confirmClear(int which, String label) {
        long now = System.currentTimeMillis();
        if (clearArmWhich == which && now < clearArmUntilMs) {
            clearArmWhich = 0; clearArmUntilMs = 0;
            return true;
        }
        clearArmWhich = which; clearArmUntilMs = now + 3000;
        status.setText(getString(R.string.status_clear_confirm, label));
        return false;
    }

    private void startGame() {
        if (cacheImporting) {
            status.setText(R.string.status_cache_import_wait);
            return;
        }
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        Intent i = new Intent(this, Re7Activity.class);
        i.putExtra("game_dir", gameDir(this).getAbsolutePath());
        i.putExtra("user_dir", userDir(this).getAbsolutePath());
        i.putExtra("save_dir", saveDir(this).getAbsolutePath());
        i.putExtra("res_mode", p.getString(PREF_RES, defaultRes()));
        i.putExtra("gfx_preset", p.getString(PREF_PRESET, defaultPreset()));
        i.putExtra("fps_cap", p.getInt(PREF_FPS, defaultFps()));
        i.putExtra("touch_mode", p.getString(PREF_TOUCH, "auto"));
        i.putExtra("fps_hud", p.getBoolean(PREF_FPS_HUD, false));
        i.putExtra("adreno_turbo", p.getBoolean(PREF_ADRENO_TURBO, false));
        i.putExtra("perf_log", p.getBoolean(PREF_PERF_LOG, false));
        i.putExtra("jit_compat", p.getBoolean(PREF_JIT_COMPAT, false));
        i.putExtra("jit_precompile", p.getBoolean(PREF_JIT_PRECOMPILE, true));
        i.putExtra("jit_precompile_all", p.getBoolean(PREF_JIT_PRECOMPILE_ALL, false));
        i.putExtra("res_idx_fix", p.getBoolean(PREF_RES_IDX_FIX, true));
        i.putExtra("cpu_cores", p.getString(PREF_CPU_CORES, "auto"));
        i.putExtra("shader_threads", p.getString(PREF_SHADER_THREADS, "2"));
        i.putExtra("aspect_mode", p.getString(PREF_ASPECT, "full"));
        i.putExtra("interlaced_mode", p.getString(PREF_INTERLACED, "auto"));
        i.putExtra("gpu_prof", p.getBoolean(PREF_GPU_PROF, false));
        i.putExtra("frame_queue", p.getInt(PREF_FRAME_QUEUE, 1));
        i.putExtra("tbdr_safe", p.getBoolean(PREF_TBDR_SAFE, true));
        i.putExtra("thermal_adaptive", p.getBoolean(PREF_THERMAL_ADAPTIVE, false));
        String overrideDxvk = getIntent() != null ? getIntent().getStringExtra("dxvk_ver") : null;
        i.putExtra("dxvk_ver", overrideDxvk != null ? overrideDxvk : p.getString(PREF_DXVK_VER, "1.9.2"));
        i.putExtra("dxvk_async", p.getString(PREF_DXVK_ASYNC, "gpl_async"));
        i.putExtra("vram_mb", p.getString(PREF_VRAM_MB, "2048"));
        i.putExtra("rumble_mode", p.getInt(PREF_RUMBLE, 3));
        i.putExtra("mouse_sens", p.getFloat(PREF_MOUSE_SENS, 1.0f));
        VulkanDriverManager.CustomDriver cd = VulkanDriverManager.findSelected(this, p);
        if (cd != null) {
            i.putExtra("vk_driver", "custom");
            i.putExtra("vk_dir", cd.dirPath);
            i.putExtra("vk_lib", cd.libName);
            i.putExtra("vk_name", cd.name);
        } else {
            i.putExtra("vk_driver", p.getString(VulkanDriverManager.PREF_DRIVER_MODE, "auto"));
        }
        startActivity(i);
    }

    private void pickPack() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[] { "application/zip", "application/x-zip-compressed", "application/octet-stream" });
        startActivityForResult(i, PICK_PACK);
    }

    private void pickDriver() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        startActivityForResult(i, PICK_DRIVER);
    }

    private void pickFolder() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        startActivityForResult(i, PICK_FOLDER);
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        /* Defensive: a result Intent without extras has been seen to
           NPE in framework result delivery (Bundle.getString on null).
           Normalize to an empty extras Bundle; reads below already
           null-check data/getData. */
        if (data != null && data.getExtras() == null) data.putExtras(new Bundle());
        super.onActivityResult(req, res, data);
        if (req == EXPORT_LOG && res == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            new Thread(() -> {
                try {
                    byte[] payload = buildExportLog().getBytes(StandardCharsets.UTF_8);
                    try (java.io.OutputStream os = getContentResolver().openOutputStream(uri, "wt")) {
                        if (os == null) throw new java.io.IOException("openOutputStream returned null");
                        os.write(payload);
                        os.flush();
                    }
                    int kb = Math.max(1, (payload.length + 1023) / 1024);
                    ui.post(() -> status.setText(getString(R.string.status_log_exported, kb)));
                } catch (Exception e) {
                    ui.post(() -> status.setText(getString(R.string.status_log_export_failed, String.valueOf(e.getMessage()))));
                }
            }, "log-export").start();
            return;
        }
        if (req == EXPORT_SAVES && res == RESULT_OK && data != null && data.getData() != null) {
            writeSavesBackup(data.getData());
            return;
        }
        if (req == PICK_CACHE && res == RESULT_OK && data != null && data.getData() != null) {
            confirmAndImportCache(data.getData());
            return;
        }
        if (req == PICK_DRIVER && res == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            new Thread(() -> {
                try {
                    VulkanDriverManager.CustomDriver drv = VulkanDriverManager.importUri(this, uri);
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                            .putString(VulkanDriverManager.PREF_DRIVER_MODE, "custom:" + drv.id).apply();
                    ui.post(() -> {
                        updateSettingButtons();
                        status.setText(getString(R.string.drv_imported, drv.name));
                    });
                } catch (Exception e) {
                    ui.post(() -> status.setText(getString(R.string.drv_import_failed, String.valueOf(e.getMessage()))));
                }
            }, "drv-import").start();
            return;
        }
        if (req == PICK_PACK && res == RESULT_OK && data != null && data.getData() != null) {
            Uri doc = data.getData();
            try {
                packFd = getContentResolver().openFileDescriptor(doc, "r");
                if (packFd == null) { status.setText(R.string.status_pack_unreadable); return; }
                unpack(null, () -> {
                    try { android.provider.DocumentsContract.deleteDocument(getContentResolver(), doc); } catch (Exception ignored) { }
                });
            } catch (Exception e) {
                status.setText(getString(R.string.status_pack_unreadable_err, String.valueOf(e.getMessage())));
            }
            return;
        }
        if (req != PICK_FOLDER || res != RESULT_OK || data == null || data.getData() == null) return;
        Uri tree = data.getData();
        setBusy(true);
        File dest = bestImportDir(this);
        importer = new GameImporter(this, dest, (file, done, total, bps) -> ui.post(() -> {
            bar.setProgress(total > 0 ? (int) (done * 1000 / total) : 0);
            String rate = bps > 0 ? String.format(Locale.ROOT, " (%.0f MB/s)", bps / 1e6) : "";
            status.setText(getString(R.string.progress_copying, file, done / 1e9, total / 1e9, rate));
        }));
        new Thread(() -> {
            GameImporter.Result r = importer.importTree(tree);
            ui.post(() -> {
                importer = null;
                setBusy(false);
                refresh();
                if (!r.ok || !GameImporter.installed(gameDir(this))) status.setText(r.message);
                else status.setText(getString(R.string.status_ready_to_play, r.message));
            });
        }, "import").start();
    }
}
