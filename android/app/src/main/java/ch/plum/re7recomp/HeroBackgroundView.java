package ch.plum.re7recomp;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Base64;
import android.util.Base64InputStream;
import android.view.View;

import java.io.InputStream;

/**
 * Animated Model 2 hero backdrop: photorealistic Baker-house photo
 * (assets/hero_house.webp.b64 — the 2400x1080 WebP stored as
 * base64 text so it survives text-only push tooling, decoded at
 * runtime via Base64InputStream; the Figma
 * "01 — Launcher · Model 2 Hero Banner" frame size — regenerated
 * in high resolution from the owner's Model 2 mockup after the
 * first 691x245 crop proved too soft stretched over a landscape
 * phone; no mockup UI/text is baked into the asset).
 *
 * Motion is meant to be SEEN (owner rejected the first pass as
 * imperceptible) while staying smooth, not nauseating:
 *  - Ken Burns: +11% zoom over 18 s and back, with a ±2.2%-of-width
 *    lateral drift and a slight vertical settle, smoothstep-eased.
 *  - Fog: 7 layered ground-fog banks drifting visibly across the
 *    yard (a full crossing in ~25-45 s), breathing alpha.
 *  - Particles: 70 warm motes rising and swaying with halos.
 *  - Window flicker: the two lit windows breathe and occasionally
 *    dip like a failing bulb (radial warm glow pinned to the photo
 *    so it tracks the Ken Burns transform).
 *
 * Cheap for a Mali-G57 launcher screen: ~30 fps cap, preallocated
 * paints/rects/tables, no allocation in onDraw, bitmap decoded
 * once sampled against the view size, stops when detached, hidden,
 * covered by the settings panel (setAnimationPaused), or when the
 * system animator duration scale is 0 (reduced motion -> one
 * static frame). Decorative only: never takes touches or focus.
 */
public final class HeroBackgroundView extends View {
    private static final int PARTICLES = 70;
    private static final int FOG_BANDS = 7;
    private static final long FRAME_MS = 33L; // ~30 fps is plenty
    // Ken Burns: 18 s in, 18 s back out, +11% zoom at the peak.
    private static final float ZOOM_PERIOD_S = 18f;
    private static final float ZOOM_MAX = 0.11f;
    // Focal point of the photo (house/silhouette sit just right of
    // centre); cover-crop overflow is taken mostly from the dark
    // edge trees instead of the porch.
    private static final float FOCAL_X = 0.52f;
    private static final float FOCAL_Y = 0.46f;
    private static final int FALLBACK = Color.rgb(13, 16, 13);
    // Lit windows in normalized photo coordinates (measured on the
    // 2400x1080 asset): upper window, then the brighter lower one.
    private static final float[] WINDOW_X = {0.331f, 0.326f};
    private static final float[] WINDOW_Y = {0.435f, 0.600f};
    private static final float[] WINDOW_R = {0.045f, 0.058f};
    private static final String ASSET = "hero_house.webp.b64";

    private final Paint bitmapPaint =
            new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final RectF dest = new RectF();
    private final Matrix glowMatrix = new Matrix();
    // Unit radial glow, scaled/translated per window per frame.
    private final Shader glowShader = new RadialGradient(0f, 0f, 1f,
            new int[]{Color.argb(255, 255, 176, 92),
                    Color.argb(120, 255, 140, 60),
                    Color.argb(0, 255, 120, 40)},
            new float[]{0f, 0.45f, 1f}, Shader.TileMode.CLAMP);

    private final float[] partX = new float[PARTICLES];
    private final float[] partY = new float[PARTICLES];
    private final float[] partPhase = new float[PARTICLES];
    private final float[] partSpeed = new float[PARTICLES];
    private final float[] partSize = new float[PARTICLES];

    private Bitmap bitmap;
    private Shader groundShader;
    private boolean attached;
    private boolean paused;
    private boolean reducedMotion;
    private long startMs;

    public HeroBackgroundView(Context context) {
        super(context);
        setClickable(false);
        setFocusable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        // Deterministic particle table (fixed seed): same motes
        // every launch, no Random allocation. Coordinates are
        // normalized 0..1000 x 0..620 and scaled to the view.
        long seed = 0xB10A2D5L;
        for (int i = 0; i < PARTICLES; i++) {
            seed = seed * 1664525L + 1013904223L;
            partX[i] = (seed >>> 8) % 1000;
            seed = seed * 1664525L + 1013904223L;
            partY[i] = 260 + (seed >>> 8) % 350;
            partPhase[i] = i * 1.37f;
            partSpeed[i] = 11f + (i % 6) * 3.2f;   // visibly rising
            partSize[i] = 0.55f + (i % 4) * 0.3f;  // varied motes
        }
        try {
            float scale = Settings.Global.getFloat(
                    context.getContentResolver(),
                    Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
            reducedMotion = scale == 0f;
        } catch (Exception ignored) {
            reducedMotion = false;
        }
    }

    /** Launcher pauses the backdrop while the settings panel covers it. */
    public void setAnimationPaused(boolean value) {
        if (paused == value) return;
        paused = value;
        if (!paused) invalidate();
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attached = true;
        startMs = SystemClock.uptimeMillis();
        ensureBitmap(getWidth(), getHeight());
        invalidate();
    }

    @Override protected void onDetachedFromWindow() {
        attached = false;
        if (bitmap != null) {
            bitmap.recycle();
            bitmap = null;
        }
        super.onDetachedFromWindow();
    }

    @Override protected void onVisibilityChanged(View changed, int visibility) {
        super.onVisibilityChanged(changed, visibility);
        if (visibility == VISIBLE) invalidate();
    }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility == VISIBLE) invalidate();
    }

    @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        super.onSizeChanged(w, h, oldW, oldH);
        if (w <= 0 || h <= 0) return;
        ensureBitmap(w, h);
        groundShader = new LinearGradient(0, h * 0.72f, 0, h,
                Color.TRANSPARENT, Color.argb(225, 0, 0, 0),
                Shader.TileMode.CLAMP);
    }

    /**
     * Decode the 2400x1080 house photo once from its base64 text
     * asset, sampled down only while the result still covers the
     * view (on the target 2400x1080 landscape phone sample = 1,
     * native resolution, no upscale blur; on a small window it
     * halves instead of holding a full-size bitmap for nothing).
     * inScaled off: density never resizes it behind our back. The
     * asset is opened twice — bounds first, then pixels — because
     * a Base64InputStream cannot be rewound reliably; both passes
     * stream, nothing is buffered whole in memory.
     */
    private void ensureBitmap(int w, int h) {
        if (bitmap != null || w <= 0 || h <= 0) return;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            bounds.inScaled = false;
            try (InputStream in = openPhoto()) {
                BitmapFactory.decodeStream(in, null, bounds);
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return;
            int sample = 1;
            while (bounds.outWidth / (sample * 2) >= w
                    && bounds.outHeight / (sample * 2) >= h) {
                sample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            opts.inScaled = false;
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            try (InputStream in = openPhoto()) {
                bitmap = BitmapFactory.decodeStream(in, null, opts);
            }
        } catch (Exception | OutOfMemoryError ignored) {
            // 2400x1080 ARGB_8888 is ~10 MiB decoded; on a low-RAM
            // phone OOM here must degrade to the flat night fill,
            // never crash the launcher.
            bitmap = null; // onDraw falls back to a flat night fill
        }
    }

    /** Base64-decoding stream over the hero photo asset. */
    private InputStream openPhoto() throws Exception {
        return new Base64InputStream(
                getContext().getAssets().open(ASSET), Base64.DEFAULT);
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        float t = reducedMotion ? 12f
                : (SystemClock.uptimeMillis() - startMs) / 1000f;

        boolean havePhoto = bitmap != null && !bitmap.isRecycled();
        if (havePhoto) {
            // Ken Burns phase: triangle wave 0..1..0 over
            // 2*ZOOM_PERIOD_S, smoothstep-eased so the turnarounds
            // have no visible kink.
            float cycle = (t % (2f * ZOOM_PERIOD_S)) / ZOOM_PERIOD_S;
            float phase = cycle <= 1f ? cycle : 2f - cycle;
            float eased = phase * phase * (3f - 2f * phase);
            float zoom = 1f + ZOOM_MAX * eased;
            float scale = Math.max(w / (float) bitmap.getWidth(),
                    h / (float) bitmap.getHeight()) * zoom;
            float destW = bitmap.getWidth() * scale;
            float destH = bitmap.getHeight() * scale;
            // Evident but gentle drift with the zoom: ±2.2% of
            // width laterally, slight downward settle, clamped so
            // an edge can never enter the frame.
            float left = w / 2f - FOCAL_X * destW
                    + (eased - 0.5f) * 0.044f * w;
            float top = h / 2f - FOCAL_Y * destH
                    + (eased - 0.5f) * 0.018f * h;
            left = clamp(left, w - destW, 0f);
            top = clamp(top, h - destH, 0f);
            dest.set(left, top, left + destW, top + destH);
            canvas.drawBitmap(bitmap, null, dest, bitmapPaint);
            drawWindowGlow(canvas, t);
        } else {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(FALLBACK);
            canvas.drawRect(0, 0, w, h, paint);
        }

        drawFog(canvas, w, h, t);
        drawParticles(canvas, w, h, t);

        paint.setShader(groundShader);
        paint.setColor(Color.WHITE);
        canvas.drawRect(0, 0, w, h, paint);
        paint.setShader(null);

        if (attached && !paused && !reducedMotion && isShown()
                && getWindowVisibility() == VISIBLE) {
            postInvalidateDelayed(FRAME_MS);
        }
    }

    /**
     * Warm flicker over the two lit windows. Pinned to the photo
     * rect (dest), so the glow tracks zoom/drift exactly. Level =
     * slow breathing + fast shimmer + occasional deep dip, like a
     * failing bulb; the two windows run out of phase.
     */
    private void drawWindowGlow(Canvas canvas, float t) {
        glowPaint.setShader(glowShader);
        for (int i = 0; i < WINDOW_X.length; i++) {
            float cx = dest.left + WINDOW_X[i] * dest.width();
            float cy = dest.top + WINDOW_Y[i] * dest.height();
            float r = WINDOW_R[i] * dest.width();
            float breathe = 0.72f + 0.28f
                    * (float) Math.sin(t * 1.7f + i * 2.4f);
            float shimmer = 0.82f + 0.18f
                    * (float) Math.sin(t * 13f + i * 5f)
                    * (float) Math.sin(t * 7.3f + i);
            // Deterministic dip: hash of the 90 ms time slot; a
            // slot hashing low drops the light hard for that beat.
            long slot = (long) (t * 11f) + i * 7919L;
            long hash = (slot * 2654435761L) >>> 24;
            float dip = hash < 18 ? 0.35f : 1f;
            int alpha = (int) (150f * breathe * shimmer * dip);
            glowMatrix.setScale(r, r * 0.82f);
            glowMatrix.postTranslate(cx, cy);
            glowShader.setLocalMatrix(glowMatrix);
            glowPaint.setAlpha(clampInt(alpha, 0, 255));
            canvas.drawCircle(cx, cy, r, glowPaint);
        }
        glowPaint.setShader(null);
        glowPaint.setAlpha(255);
    }

    private void drawFog(Canvas canvas, int w, int h, float t) {
        // Design space 1000x620, stretched to the view: fog banks
        // hug the ground line in front of the house and drift
        // across it at a clearly visible pace, alternating
        // direction per band for parallax depth. Three stacked
        // ovals per bank fake a soft edge without a blur filter.
        float sx = w / 1000f;
        float sy = h / 620f;
        paint.setStyle(Paint.Style.FILL);
        for (int i = 0; i < FOG_BANDS; i++) {
            float dir = (i % 2 == 0) ? 1f : -0.65f;
            float speed = (26f + i * 7f) * dir;
            float cx = wrap(i * 230f + t * speed, -460f, 1460f) * sx;
            float cy = (452f + i * 26f
                    + 10f * (float) Math.sin(t * 0.45f + i * 1.3f)) * sy;
            float rx = (320f + i * 42f) * sx;
            float alpha = 30f + i * 5f
                    + 14f * (float) Math.sin(t * 0.55f + i * 1.9f);
            for (int layer = 0; layer < 3; layer++) {
                float shrink = 1f - layer * 0.24f;
                paint.setColor(Color.argb(
                        clampInt((int) (alpha * (0.45f + layer * 0.3f)),
                                0, 255),
                        226, 232, 214));
                rect.set(cx - rx * shrink, cy - (34f - layer * 8f) * sy,
                        cx + rx * shrink, cy + (30f - layer * 7f) * sy);
                canvas.drawOval(rect, paint);
            }
        }
    }

    private void drawParticles(Canvas canvas, int w, int h, float t) {
        float sx = w / 1000f;
        float sy = h / 620f;
        float baseR = Math.max(1.2f, 1.35f * sx);
        paint.setStyle(Paint.Style.FILL);
        for (int i = 0; i < PARTICLES; i++) {
            float y = partY[i] - (t * partSpeed[i]) % 380f;
            if (y < 230f) y += 380f;
            float x = partX[i]
                    + 26f * (float) Math.sin(t * 0.8f + partPhase[i]);
            float tw = 0.5f + 0.5f
                    * (float) Math.sin(t * 2.4f + partPhase[i]);
            float r = baseR * partSize[i];
            // Soft halo first, bright core on top: reads as a
            // glowing mote instead of a hard dot.
            paint.setColor(Color.argb((int) (22 + 55 * tw),
                    255, 205, 130));
            canvas.drawCircle(x * sx, y * sy, r * 2.6f, paint);
            paint.setColor(Color.argb((int) (60 + 135 * tw),
                    255, 218, 160));
            canvas.drawCircle(x * sx, y * sy, r, paint);
        }
    }

    private static float clamp(float v, float min, float max) {
        return v < min ? min : (v > max ? max : v);
    }

    private static int clampInt(int v, int min, int max) {
        return v < min ? min : (v > max ? max : v);
    }

    private static float wrap(float v, float min, float max) {
        float span = max - min;
        float r = (v - min) % span;
        if (r < 0) r += span;
        return min + r;
    }
}
