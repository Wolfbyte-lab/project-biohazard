package ch.plum.re7recomp;

import android.content.Context;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Base64;
import android.util.Base64InputStream;
import android.view.Surface;
import android.view.TextureView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Looping video backdrop for the launcher hero screen: the
 * owner's house video (H.264 1600x720, 30 fps, 8 s, no audio
 * track), cover-cropped behind the vignette/HUD/dock.
 *
 * Storage follows the proven text-only-push pattern of the hero
 * photo and ambient audio (base64 assets), split into four parts
 * (launcher_bg.mp4.b64.part01..04) because the whole file as one
 * base64 asset would exceed the repo audit's 2 MiB per-file cap.
 * The parts are decoded once, on a background thread, into the
 * cache dir for MediaPlayer; the cached file is size-checked
 * against the exact source length, and a corrupt cache is
 * deleted and re-decoded once before giving up. To swap the
 * video later, replace the parts, EXPECTED_BYTES and CACHE_NAME.
 *
 * Lifecycle contract (Launcher drives it, this view enforces it):
 *  - setWanted(true) only while the hero screen is resumed with
 *    the settings panel closed; false on panel open, onPause
 *    and before the game launches. Pausing keeps the player and
 *    the last frame; resuming continues from the saved position.
 *  - The view stays INVISIBLE (animated photo showing) until
 *    the first video frame is actually rendered; only then does
 *    it cover the photo and report isCovering(), so Launcher
 *    can stop the photo animation. Any failure (decode, prepare,
 *    playback error after one retry, surface loss) hides the
 *    view and reports not-covering, which re-enables the photo
 *    fallback. The launcher must never crash over a backdrop.
 *  - Surface destruction and detach release the player and its
 *    Surface (position saved first); release() is the final
 *    teardown for onDestroy and ignores any late callbacks via
 *    a generation counter. Reduced-motion (animator scale 0)
 *    never starts the video; the static photo stays.
 *  - Silent by construction: the file has no audio track and
 *    the player volume is pinned to 0; no audio focus is taken,
 *    so the ambient piano/wind keeps sole ownership of sound.
 * Decorative only: never takes touches or focus.
 */
final class LauncherVideoBackgroundView extends TextureView
        implements TextureView.SurfaceTextureListener {

    interface Listener {
        /** True once a video frame covers the photo backdrop. */
        void onVideoCoveringChanged(boolean covering);
    }

    private static final String[] PARTS = {
            "launcher_bg.mp4.b64.part01", "launcher_bg.mp4.b64.part02",
            "launcher_bg.mp4.b64.part03", "launcher_bg.mp4.b64.part04"};
    private static final String CACHE_NAME = "launcher_bg_v1.mp4";
    private static final long EXPECTED_BYTES = 5524453L;

    private final Context appContext;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final boolean reducedMotion;

    private Listener listener;
    private SurfaceTexture surfaceTexture;
    private Surface surface;
    private MediaPlayer player;
    private boolean wanted;
    private boolean covering;
    private boolean prepared;
    private boolean pendingSeek;
    private boolean decodeReady;
    private boolean decoding;
    private boolean retryUsed;
    private boolean failed;
    private boolean released;
    private int generation;
    private int videoWidth;
    private int videoHeight;
    private int savedPositionMs;

    LauncherVideoBackgroundView(Context context) {
        super(context);
        appContext = context.getApplicationContext();
        setClickable(false);
        setFocusable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setOpaque(true);
        // Photo backdrop shows until the first frame renders.
        setVisibility(INVISIBLE);
        setSurfaceTextureListener(this);
        boolean reduced = false;
        try {
            float scale = Settings.Global.getFloat(
                    context.getContentResolver(),
                    Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
            reduced = scale == 0f;
        } catch (Exception ignored) { }
        reducedMotion = reduced;
    }

    void setListener(Listener value) { listener = value; }

    boolean isCovering() { return covering; }

    /**
     * Launcher's single switch: true only on the resumed hero
     * screen (panel closed, game not launching).
     */
    void setWanted(boolean value) {
        if (released || reducedMotion) value = false;
        if (wanted == value) {
            if (value) maybeStart();
            return;
        }
        wanted = value;
        if (wanted) {
            maybeStart();
        } else {
            pausePlayer();
        }
    }

    /** Final teardown for onDestroy; late callbacks are ignored. */
    void release() {
        released = true;
        wanted = false;
        savePosition();
        releasePlayer();
        setCovering(false);
        setVisibility(INVISIBLE);
        listener = null;
    }

    // ---- SurfaceTextureListener ----

    @Override public void onSurfaceTextureAvailable(
            SurfaceTexture st, int width, int height) {
        surfaceTexture = st;
        applyCoverTransform();
        maybeStart();
    }

    @Override public void onSurfaceTextureSizeChanged(
            SurfaceTexture st, int width, int height) {
        applyCoverTransform();
    }

    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
        // The surface is going away: the player must let go of it
        // first. Returning true lets TextureView release the
        // SurfaceTexture itself. Position is kept for the return.
        savePosition();
        releasePlayer();
        surfaceTexture = null;
        setCovering(false);
        setVisibility(INVISIBLE);
        return true;
    }

    @Override public void onSurfaceTextureUpdated(SurfaceTexture st) { }

    @Override protected void onDetachedFromWindow() {
        savePosition();
        releasePlayer();
        setCovering(false);
        setVisibility(INVISIBLE);
        super.onDetachedFromWindow();
    }

    @Override protected void onSizeChanged(
            int w, int h, int oldW, int oldH) {
        super.onSizeChanged(w, h, oldW, oldH);
        applyCoverTransform();
    }

    // ---- Playback ----

    private void maybeStart() {
        if (released || reducedMotion || failed || !wanted
                || surfaceTexture == null) {
            return;
        }
        if (player != null) {
            startIfWanted();
            return;
        }
        if (!decodeReady) {
            startDecode();
            return;
        }
        createPlayer();
    }

    private void createPlayer() {
        final int gen = ++generation;
        try {
            MediaPlayer mp = new MediaPlayer();
            player = mp;
            surface = new Surface(surfaceTexture);
            mp.setSurface(surface);
            mp.setDataSource(cacheFile().getAbsolutePath());
            mp.setLooping(true);
            mp.setVolume(0f, 0f); // no audio track; belt and braces
            mp.setOnPreparedListener(p -> {
                if (!isCurrent(gen)) return;
                prepared = true;
                videoWidth = p.getVideoWidth();
                videoHeight = p.getVideoHeight();
                applyCoverTransform();
                if (savedPositionMs > 0) {
                    pendingSeek = true;
                    try {
                        p.seekTo(savedPositionMs);
                    } catch (Exception e) {
                        pendingSeek = false;
                        startIfWanted();
                    }
                } else {
                    startIfWanted();
                }
            });
            mp.setOnSeekCompleteListener(p -> {
                if (!isCurrent(gen)) return;
                pendingSeek = false;
                savedPositionMs = 0;
                startIfWanted();
            });
            mp.setOnInfoListener((p, what, extra) -> {
                if (isCurrent(gen)
                        && what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                    setVisibility(VISIBLE);
                    setCovering(true);
                }
                return false;
            });
            mp.setOnVideoSizeChangedListener((p, w, h) -> {
                if (!isCurrent(gen)) return;
                videoWidth = w;
                videoHeight = h;
                applyCoverTransform();
            });
            mp.setOnCompletionListener(p -> {
                // Looping is on, so this should not fire; if a
                // device reports completion anyway, restart the
                // loop instead of freezing on the last frame.
                if (!isCurrent(gen) || !wanted) return;
                try {
                    p.seekTo(0);
                    p.start();
                } catch (Exception e) {
                    handleError(gen);
                }
            });
            mp.setOnErrorListener((p, what, extra) -> {
                handleError(gen);
                return true; // handled: no completion callback
            });
            mp.prepareAsync();
        } catch (Exception e) {
            handleError(gen);
        }
    }

    private void startIfWanted() {
        if (!wanted || player == null || !prepared || pendingSeek) return;
        try {
            if (!player.isPlaying()) player.start();
        } catch (Exception e) {
            handleError(generation);
        }
    }

    private void pausePlayer() {
        savePosition();
        try {
            if (player != null && prepared && player.isPlaying()) {
                player.pause();
            }
        } catch (Exception ignored) { }
        // The last frame stays up (covering stays true): every
        // pause path also pauses the photo animation in Launcher,
        // and resuming shows no photo flash in between.
    }

    private void handleError(int gen) {
        // Stale callback from an already-released player (surface
        // loss, detach, destroy): never resurrect playback or
        // burn the one retry on it.
        if (gen != generation) return;
        releasePlayer();
        setCovering(false);
        setVisibility(INVISIBLE);
        if (released) return;
        if (!retryUsed) {
            // One retry from a fresh decode: a truncated/corrupt
            // cached MP4 must not disable the backdrop forever.
            retryUsed = true;
            decodeReady = false;
            savedPositionMs = 0;
            //noinspection ResultOfMethodCallIgnored
            cacheFile().delete();
            maybeStart();
        } else {
            failed = true; // photo fallback for this session
        }
    }

    private boolean isCurrent(int gen) {
        return !released && gen == generation && player != null;
    }

    private void releasePlayer() {
        generation++; // invalidate every outstanding callback
        prepared = false;
        pendingSeek = false;
        if (player != null) {
            try { player.release(); } catch (Exception ignored) { }
            player = null;
        }
        if (surface != null) {
            try { surface.release(); } catch (Exception ignored) { }
            surface = null;
        }
    }

    private void savePosition() {
        try {
            if (player != null && prepared) {
                int pos = player.getCurrentPosition();
                int dur = player.getDuration();
                // Seeking to the very end of a looping clip is
                // device-dependent; restart cleanly instead.
                savedPositionMs = (dur > 0 && pos > dur - 250) ? 0 : pos;
            }
        } catch (Exception ignored) { }
    }

    private void setCovering(boolean value) {
        if (covering == value) return;
        covering = value;
        Listener l = listener;
        if (l != null) l.onVideoCoveringChanged(value);
    }

    /** Cover-crop: scale the video so it fills the view on both
     *  axes, cropping the overflow symmetrically (the 1600x720
     *  source matches the target phone's ratio, so there the
     *  transform is identity). */
    private void applyCoverTransform() {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0 || videoWidth <= 0 || videoHeight <= 0) return;
        float scale = Math.max(w / (float) videoWidth,
                h / (float) videoHeight);
        Matrix m = new Matrix();
        m.setScale(videoWidth * scale / w, videoHeight * scale / h,
                w / 2f, h / 2f);
        setTransform(m);
    }

    // ---- Base64 parts -> cache file (background, single-flight) ----

    private File cacheFile() {
        return new File(appContext.getCacheDir(), CACHE_NAME);
    }

    private void startDecode() {
        if (decoding) return;
        decoding = true;
        new Thread(() -> {
            boolean ok = decodeParts();
            main.post(() -> {
                decoding = false;
                if (released) return;
                if (ok) {
                    decodeReady = true;
                    maybeStart();
                } else if (!retryUsed) {
                    retryUsed = true;
                    //noinspection ResultOfMethodCallIgnored
                    cacheFile().delete();
                    maybeStart();
                } else {
                    failed = true; // photo fallback for this session
                }
            });
        }, "launcher-bg-decode").start();
    }

    /**
     * Decode the four base64 parts into the cache dir once
     * (versioned name, exact-size check). Written to a temp file
     * and renamed, so a killed decode never leaves a truncated
     * file that later looks valid. Runs off the main thread;
     * only touches the application context, so it cannot leak
     * the Activity.
     */
    private boolean decodeParts() {
        File out = cacheFile();
        if (out.isFile() && out.length() == EXPECTED_BYTES) return true;
        File tmp = new File(appContext.getCacheDir(), CACHE_NAME + ".tmp");
        long total = 0;
        try (OutputStream os = new FileOutputStream(tmp)) {
            byte[] buf = new byte[65536];
            for (String part : PARTS) {
                try (InputStream in = new Base64InputStream(
                        appContext.getAssets().open(part), Base64.DEFAULT)) {
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        os.write(buf, 0, n);
                        total += n;
                    }
                }
            }
        } catch (Exception e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return false;
        }
        if (total != EXPECTED_BYTES || !tmp.renameTo(out)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return false;
        }
        return true;
    }
}
