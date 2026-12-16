package ch.plum.re7recomp;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Base64InputStream;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Light ambient sound for the launcher only: soft wind and leaf
 * rustle, generated procedurally offline (filtered noise with
 * slow gust modulation, 24 s seamless loop, no click at the
 * wrap) and stored as assets/ambient_wind.ogg.b64 — OGG as
 * base64 text so it survives text-only push tooling, like the
 * hero photo. Decoded once into the cache dir for MediaPlayer.
 *
 * Rules: low fixed player volume under the system media volume
 * (never touches stream volume; a muted phone stays silent),
 * audio focus requested as transient-may-duck so other audio
 * is ducked, not killed — and if focus is refused, no sound.
 * Launcher starts it on resume with the settings panel closed,
 * stops it when the panel opens, on pause, and before the game
 * launches; release() on destroy frees player and focus.
 * No new permission needed. Every failure is silent: ambient
 * audio must never break the launcher.
 */
final class LauncherAmbientAudio {
    private static final String ASSET = "ambient_wind.ogg.b64";
    private static final String CACHE_NAME = "ambient_wind_v1.ogg";
    private static final float TARGET_VOLUME = 0.30f;
    private static final int FADE_STEPS = 15;
    private static final long FADE_STEP_MS = 100L; // ~1.5 s fade-in

    private final Context context;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private MediaPlayer player;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private boolean wanted;
    private boolean focusHeld;
    private float volume;
    private Runnable fadeStep;

    LauncherAmbientAudio(Context context) {
        this.context = context.getApplicationContext();
    }

    /** Start (or resume) the loop with a gentle fade-in. */
    void start() {
        wanted = true;
        try {
            if (!requestFocus()) return; // someone else owns audio
            if (player == null && !createPlayer()) {
                // Decode/prepare failed: never keep focus (and keep
                // ducking other audio) for silence. Next start()
                // retries from scratch.
                abandonFocus();
                return;
            }
            if (!player.isPlaying()) {
                volume = 0f;
                player.setVolume(0f, 0f);
                player.start();
                fadeIn();
            }
        } catch (Exception ignored) {
            releasePlayer();
            abandonFocus();
        }
    }

    /**
     * Create and prepare the player. A corrupt/truncated cached
     * OGG would fail prepare() on every start forever, so on
     * failure the cache file is deleted and the asset re-decoded
     * for one retry; a fresh decode failing too gives up (the
     * caller then abandons focus).
     */
    private boolean createPlayer() {
        for (int attempt = 0; attempt < 2; attempt++) {
            File file = decodeAsset();
            if (file == null) return false;
            try {
                player = new MediaPlayer();
                player.setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build());
                player.setDataSource(file.getAbsolutePath());
                player.setLooping(true);
                player.prepare();
                return true;
            } catch (Exception e) {
                releasePlayer();
                file.delete(); // force re-decode on the retry
            }
        }
        return false;
    }

    /** Pause playback and give audio focus back. */
    void stop() {
        wanted = false;
        cancelFade();
        try {
            if (player != null && player.isPlaying()) player.pause();
        } catch (Exception ignored) { }
        abandonFocus();
    }

    /** Full teardown for onDestroy. */
    void release() {
        stop();
        releasePlayer();
    }

    private void fadeIn() {
        cancelFade();
        fadeStep = new Runnable() {
            @Override public void run() {
                if (!wanted || player == null) return;
                volume = Math.min(TARGET_VOLUME,
                        volume + TARGET_VOLUME / FADE_STEPS);
                try { player.setVolume(volume, volume); }
                catch (Exception ignored) { return; }
                if (volume < TARGET_VOLUME) {
                    handler.postDelayed(this, FADE_STEP_MS);
                }
            }
        };
        handler.postDelayed(fadeStep, FADE_STEP_MS);
    }

    private void cancelFade() {
        if (fadeStep != null) handler.removeCallbacks(fadeStep);
        fadeStep = null;
    }

    private boolean requestFocus() {
        if (focusHeld) return true;
        audioManager = (AudioManager)
                context.getSystemService(Context.AUDIO_SERVICE);
        if (audioManager == null) return false;
        if (focusRequest == null) {
            focusRequest = new AudioFocusRequest.Builder(
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(
                                    AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build())
                    .setOnAudioFocusChangeListener(change -> {
                        try {
                            if (change == AudioManager.AUDIOFOCUS_LOSS) {
                                stop();
                            } else if (change
                                    == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                                    || change == AudioManager
                                            .AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
                                cancelFade();
                                if (player != null && player.isPlaying()) {
                                    player.pause();
                                }
                            } else if (change
                                    == AudioManager.AUDIOFOCUS_GAIN
                                    && wanted && player != null
                                    && !player.isPlaying()) {
                                volume = TARGET_VOLUME;
                                player.setVolume(volume, volume);
                                player.start();
                            }
                        } catch (Exception ignored) { }
                    })
                    .build();
        }
        int result = audioManager.requestAudioFocus(focusRequest);
        focusHeld = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        return focusHeld;
    }

    private void abandonFocus() {
        if (focusHeld && audioManager != null && focusRequest != null) {
            try { audioManager.abandonAudioFocusRequest(focusRequest); }
            catch (Exception ignored) { }
        }
        focusHeld = false;
    }

    private void releasePlayer() {
        cancelFade();
        if (player != null) {
            try { player.release(); } catch (Exception ignored) { }
            player = null;
        }
    }

    /**
     * Decode the base64 OGG into the cache dir once (versioned
     * name, so a future loop replaces cleanly). Written to a
     * temp file and renamed, so a killed decode never leaves a
     * truncated file that later looks valid.
     */
    private File decodeAsset() {
        File out = new File(context.getCacheDir(), CACHE_NAME);
        if (out.isFile() && out.length() > 0) return out;
        File tmp = new File(context.getCacheDir(), CACHE_NAME + ".tmp");
        try (InputStream in = new Base64InputStream(
                context.getAssets().open(ASSET), Base64.DEFAULT);
             OutputStream os = new FileOutputStream(tmp)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        } catch (Exception e) {
            tmp.delete();
            return null;
        }
        if (tmp.length() == 0 || !tmp.renameTo(out)) {
            tmp.delete();
            return null;
        }
        return out;
    }
}
