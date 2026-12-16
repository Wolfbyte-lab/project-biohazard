package ch.plum.re7recomp;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Base64;
import android.util.Base64InputStream;
import android.view.View;

import java.io.InputStream;

/**
 * Animated Model 2 hero backdrop: the photographic Baker house from
 * the owner's Model 2 mockup (assets/hero_house.jpg.b64 — the JPEG
 * stored as base64 text so it survives text-only push tooling,
 * cropped inside the mockup phone frame with the baked pills/dock
 * reconstructed away, so no mockup UI is baked into the asset),
 * cover-cropped to the landscape launcher with a slow Ken Burns
 * zoom and the existing fog/particle overlay on top.
 *
 * Animation is deliberately cheap for a Mali-G57 launcher screen:
 * ~30 fps cap, preallocated paints/rects/particle tables, no
 * allocation in onDraw, the bitmap is decoded once with sampling
 * against the view size (691x245 source, ~0.7 MiB decoded), and it
 * stops when detached, hidden, covered by the settings panel
 * (setAnimationPaused), or when the system animator duration scale
 * is 0 (reduced motion -> one static frame). Decorative only: it
 * never takes touches or accessibility focus.
 */
public final class HeroBackgroundView extends View {
    private static final int PARTICLES = 42;
    private static final int FOG_BANDS = 5;
    private static final long FRAME_MS = 33L; // ~30 fps is plenty
    // Ken Burns: 40 s in, 40 s back out, +6% zoom at the peak.
    // Slow enough to read as "alive", never as camera movement.
    private static final float ZOOM_PERIOD_S = 40f;
    private static final float ZOOM_MAX = 0.06f;
    // Focal point of the photo (house/figure sit just right of
    // centre); cover-crop overflow is taken mostly from the dark
    // left trees instead of the porch.
    private static final float FOCAL_X = 0.52f;
    private static final float FOCAL_Y = 0.46f;
    private static final int FALLBACK = Color.rgb(13, 16, 13);
    private static final String ASSET = "hero_house.jpg.b64";

    private final Paint bitmapPaint =
            new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final RectF dest = new RectF();

    private final float[] partX = new float[PARTICLES];
    private final float[] partY = new float[PARTICLES];
    private final float[] partPhase = new float[PARTICLES];
    private final float[] partSpeed = new float[PARTICLES];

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
            partY[i] = 330 + (seed >>> 8) % 280;
            partPhase[i] = i * 1.37f;
            partSpeed[i] = 4f + (i % 5) * 1.6f;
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
     * Decode the house photo once from its base64 text asset,
     * sampled down only while the result still covers the view
     * (the source is smaller than the target phone's landscape
     * surface, so in practice sample = 1 and the GPU upscales; on
     * a small window it halves instead of holding a full-size
     * bitmap for nothing). The asset is opened twice — bounds
     * first, then pixels — because a Base64InputStream cannot be
     * rewound reliably; both passes stream, nothing is buffered
     * whole in memory.
     */
    private void ensureBitmap(int w, int h) {
        if (bitmap != null || w <= 0 || h <= 0) return;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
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
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            try (InputStream in = openPhoto()) {
                bitmap = BitmapFactory.decodeStream(in, null, opts);
            }
        } catch (Exception ignored) {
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

        if (bitmap != null && !bitmap.isRecycled()) {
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
            // Gentle lateral drift with the zoom (+/-1% of width),
            // clamped so an edge can never enter the frame.
            float left = w / 2f - FOCAL_X * destW
                    + (eased - 0.5f) * 0.02f * w;
            float top = h / 2f - FOCAL_Y * destH;
            left = clamp(left, w - destW, 0f);
            top = clamp(top, h - destH, 0f);
            dest.set(left, top, left + destW, top + destH);
            canvas.drawBitmap(bitmap, null, dest, bitmapPaint);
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

    private void drawFog(Canvas canvas, int w, int h, float t) {
        // Design space 1000x620, stretched to the view: fog bands
        // hug the ground line in front of the house.
        float sx = w / 1000f;
        float sy = h / 620f;
        paint.setStyle(Paint.Style.FILL);
        for (int i = 0; i < FOG_BANDS; i++) {
            float speed = 9 + i * 5;
            float cx = wrap(i * 260 + t * speed, -420, 1420) * sx;
            float cy = (478 + i * 30
                    + 7f * (float) Math.sin(t * 0.4f + i)) * sy;
            float rx = (300 + i * 45) * sx;
            float alpha = 15 + i * 4
                    + 5f * (float) Math.sin(t * 0.6f + i * 1.9f);
            paint.setColor(Color.argb((int) alpha, 226, 232, 214));
            rect.set(cx - rx, cy - 21 * sy, cx + rx, cy + 21 * sy);
            canvas.drawOval(rect, paint);
            rect.set(cx - rx * 0.62f, cy - 30 * sy,
                    cx + rx * 0.62f, cy + 14 * sy);
            canvas.drawOval(rect, paint);
        }
    }

    private void drawParticles(Canvas canvas, int w, int h, float t) {
        float sx = w / 1000f;
        float sy = h / 620f;
        float r = Math.max(1.2f, 1.8f * sx);
        paint.setStyle(Paint.Style.FILL);
        for (int i = 0; i < PARTICLES; i++) {
            float y = partY[i] - (t * partSpeed[i]) % 300f;
            if (y < 300f) y += 300f;
            float x = partX[i]
                    + 16f * (float) Math.sin(t * 0.7f + partPhase[i]);
            float tw = 0.5f + 0.5f
                    * (float) Math.sin(t * 2.1f + partPhase[i]);
            paint.setColor(Color.argb((int) (26 + 70 * tw),
                    255, 205, 130));
            canvas.drawCircle(x * sx, y * sy, r, paint);
        }
    }

    private static float clamp(float v, float min, float max) {
        return v < min ? min : (v > max ? max : v);
    }

    private static float wrap(float v, float min, float max) {
        float span = max - min;
        float r = (v - min) % span;
        if (r < 0) r += span;
        return min + r;
    }
}
