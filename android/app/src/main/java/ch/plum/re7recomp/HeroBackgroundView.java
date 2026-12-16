package ch.plum.re7recomp;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.View;

/**
 * Animated Model 2 hero backdrop: the Baker-house silhouette at night,
 * drawn entirely with vector canvas primitives (no bitmap asset, so
 * the APK carries zero image weight for it). Same palette as the hero
 * HUD/dock: deep green-black night, bone highlights, warm amber
 * windows, one restrained red accent.
 *
 * Animation is deliberately cheap for a Mali-G57 launcher screen:
 * ~30 fps cap, preallocated paints/paths/particle tables, no
 * allocation in onDraw, and it stops when detached, hidden, covered
 * by the settings panel (setAnimationPaused), or when the system
 * animator duration scale is 0 (reduced motion -> one static frame).
 * Decorative only: it never takes touches or accessibility focus.
 */
public final class HeroBackgroundView extends View {
    // Hero palette (shared with Launcher's HUD/dock styling).
    private static final int SKY_TOP = Color.rgb(38, 48, 34);
    private static final int SKY_MID = Color.rgb(18, 22, 17);
    private static final int SKY_LOW = Color.rgb(8, 9, 8);
    private static final int SILHOUETTE = Color.rgb(11, 15, 12);
    private static final int SILHOUETTE_FAR = Color.rgb(20, 27, 20);
    private static final int BONE = Color.rgb(240, 234, 222);
    private static final int AMBER = Color.rgb(255, 180, 92);
    private static final int AMBER_DEEP = Color.rgb(205, 130, 55);
    private static final int EDGE = Color.argb(90, 190, 170, 120);
    private static final int RED = Color.rgb(178, 44, 32);

    private static final int STARS = 70;
    private static final int PARTICLES = 42;
    private static final int FOG_BANDS = 5;
    private static final long FRAME_MS = 33L; // ~30 fps is plenty for fog

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF rect = new RectF();

    private final float[] starX = new float[STARS];
    private final float[] starY = new float[STARS];
    private final float[] starPhase = new float[STARS];
    private final float[] partX = new float[PARTICLES];
    private final float[] partY = new float[PARTICLES];
    private final float[] partPhase = new float[PARTICLES];
    private final float[] partSpeed = new float[PARTICLES];
    // Dead-tree branch segments: x1,y1,x2,y2,width per segment.
    private final float[] branches = new float[5 * 320];
    private int branchCount;

    private Shader skyShader;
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
        linePaint.setStyle(Paint.Style.STROKE);
        linePaint.setStrokeCap(Paint.Cap.ROUND);
        // Deterministic tables (fixed seed): same sky every launch,
        // no Random allocation or per-frame math beyond sin/cos.
        long seed = 0xB10A2D5L;
        for (int i = 0; i < STARS; i++) {
            seed = seed * 1664525L + 1013904223L;
            starX[i] = (seed >>> 8) % 1000;
            seed = seed * 1664525L + 1013904223L;
            starY[i] = (seed >>> 8) % 300;
            starPhase[i] = i * 0.618f;
        }
        for (int i = 0; i < PARTICLES; i++) {
            seed = seed * 1664525L + 1013904223L;
            partX[i] = (seed >>> 8) % 1000;
            seed = seed * 1664525L + 1013904223L;
            partY[i] = 330 + (seed >>> 8) % 280;
            partPhase[i] = i * 1.37f;
            partSpeed[i] = 4f + (i % 5) * 1.6f;
        }
        addTree(105, 545, -Math.PI / 2, 150, 13, 6);
        addTree(955, 560, -Math.PI / 2 - 0.12, 175, 15, 6);
        addTree(430, 520, -Math.PI / 2 + 0.1, 95, 8, 5);
        try {
            float scale = Settings.Global.getFloat(
                    context.getContentResolver(),
                    Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
            reducedMotion = scale == 0f;
        } catch (Exception ignored) {
            reducedMotion = false;
        }
    }

    private void addTree(float x, float y, double angle, float len,
                         float width, int depth) {
        if (depth == 0 || branchCount >= branches.length / 5) return;
        float x2 = x + (float) (Math.cos(angle) * len);
        float y2 = y + (float) (Math.sin(angle) * len);
        int o = branchCount++ * 5;
        branches[o] = x;
        branches[o + 1] = y;
        branches[o + 2] = x2;
        branches[o + 3] = y2;
        branches[o + 4] = width;
        double spread = 0.34 + (depth % 3) * 0.07;
        addTree(x2, y2, angle - spread, len * 0.74f, width * 0.68f, depth - 1);
        addTree(x2, y2, angle + spread * 0.8, len * 0.78f, width * 0.68f, depth - 1);
        if (depth > 3) {
            addTree(x2, y2, angle + 0.05, len * 0.66f, width * 0.6f, depth - 2);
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
        invalidate();
    }

    @Override protected void onDetachedFromWindow() {
        attached = false;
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
        skyShader = new LinearGradient(0, 0, 0, h,
                new int[] { SKY_TOP, SKY_MID, SKY_LOW },
                new float[] { 0f, 0.55f, 1f }, Shader.TileMode.CLAMP);
        groundShader = new LinearGradient(0, h * 0.72f, 0, h,
                Color.TRANSPARENT, Color.argb(225, 0, 0, 0),
                Shader.TileMode.CLAMP);
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        float t = reducedMotion ? 12f
                : (SystemClock.uptimeMillis() - startMs) / 1000f;

        paint.setShader(skyShader);
        paint.setColor(Color.WHITE);
        canvas.drawRect(0, 0, w, h, paint);
        paint.setShader(null);

        // Design space 1000x620, cover-scaled. The launcher is
        // landscape (~2.17:1 on the target phone, design is 1.61:1),
        // so vertical crop is split with a slight downward bias:
        // moon and roof stay clear of the top HUD, and the cropped
        // foreground sits behind the bottom dock anyway.
        float scale = Math.max(w / 1000f, h / 620f);
        canvas.save();
        canvas.translate((w - 1000f * scale) / 2f,
                (h - 620f * scale) / 2f + h * 0.04f);
        canvas.scale(scale, scale);

        drawStarsAndMoon(canvas, t);
        drawTreeline(canvas);
        drawHouse(canvas, t);
        drawTrees(canvas);
        drawGroundAndFence(canvas);
        drawFog(canvas, t);
        drawParticles(canvas, t);

        canvas.restore();

        paint.setShader(groundShader);
        paint.setColor(Color.WHITE);
        canvas.drawRect(0, 0, w, h, paint);
        paint.setShader(null);

        if (attached && !paused && !reducedMotion && isShown()
                && getWindowVisibility() == VISIBLE) {
            postInvalidateDelayed(FRAME_MS);
        }
    }

    private void drawStarsAndMoon(Canvas canvas, float t) {
        paint.setStyle(Paint.Style.FILL);
        for (int i = 0; i < STARS; i++) {
            float tw = 0.45f + 0.55f * (0.5f + 0.5f
                    * (float) Math.sin(t * 1.4f + starPhase[i]));
            paint.setColor(Color.argb((int) (90 * tw), 240, 234, 222));
            canvas.drawCircle(starX[i], starY[i], 1.3f, paint);
        }
        // Moon glow (layered alpha discs, no shader allocation).
        float pulse = 0.9f + 0.1f * (float) Math.sin(t * 0.35f);
        for (int i = 4; i >= 1; i--) {
            paint.setColor(Color.argb((int) (10 * pulse), 240, 234, 222));
            canvas.drawCircle(185, 112, 34 + i * 22, paint);
        }
        paint.setColor(Color.argb(235, 240, 234, 222));
        canvas.drawCircle(185, 112, 34, paint);
        paint.setColor(SKY_TOP);
        canvas.drawCircle(204, 100, 30, paint); // crescent bite
        // Slow clouds crossing the moon.
        paint.setColor(Color.argb(105, 14, 18, 14));
        for (int i = 0; i < 3; i++) {
            float cx = wrap(120 + i * 330 + t * (5 + i * 2), -260, 1260);
            float cy = 78 + i * 46;
            rect.set(cx - 150, cy - 17, cx + 150, cy + 17);
            canvas.drawOval(rect, paint);
            rect.set(cx - 90, cy - 26, cx + 80, cy + 12);
            canvas.drawOval(rect, paint);
        }
    }

    private void drawTreeline(Canvas canvas) {
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(SILHOUETTE_FAR);
        path.reset();
        path.moveTo(0, 505);
        for (int x = 0; x <= 1000; x += 40) {
            float peak = 448 + ((x * 37) % 53);
            path.lineTo(x + 14, peak);
            path.lineTo(x + 28, 492);
        }
        path.lineTo(1000, 620);
        path.lineTo(0, 620);
        path.close();
        canvas.drawPath(path, paint);
    }

    private void drawHouse(Canvas canvas, float t) {
        // Warm horizon glow behind the house, breathing slowly.
        float glow = 0.85f + 0.15f * (float) Math.sin(t * 0.5f);
        for (int i = 4; i >= 1; i--) {
            paint.setColor(Color.argb((int) (9 * glow), 255, 180, 92));
            rect.set(700 - i * 95, 395 - i * 62, 700 + i * 95, 395 + i * 62);
            canvas.drawOval(rect, paint);
        }

        paint.setStyle(Paint.Style.FILL);
        paint.setColor(SILHOUETTE);
        // Left wing.
        canvas.drawRect(448, 372, 585, 512, paint);
        path.reset();
        path.moveTo(432, 378); path.lineTo(516, 312); path.lineTo(600, 378);
        path.close();
        canvas.drawPath(path, paint);
        // Main block.
        canvas.drawRect(578, 300, 872, 512, paint);
        // Main roof + gable.
        path.reset();
        path.moveTo(556, 306); path.lineTo(725, 196); path.lineTo(894, 306);
        path.close();
        canvas.drawPath(path, paint);
        // Chimney.
        canvas.drawRect(806, 196, 838, 268, paint);
        // Dormer.
        canvas.drawRect(690, 252, 758, 312, paint);
        path.reset();
        path.moveTo(680, 256); path.lineTo(724, 218); path.lineTo(768, 256);
        path.close();
        canvas.drawPath(path, paint);
        // Porch roof + floor.
        path.reset();
        path.moveTo(560, 438); path.lineTo(890, 438);
        path.lineTo(866, 414); path.lineTo(584, 414);
        path.close();
        canvas.drawPath(path, paint);
        canvas.drawRect(566, 500, 884, 516, paint);
        // Roof edge light (moon rim) in the HUD stroke color.
        linePaint.setColor(EDGE);
        linePaint.setStrokeWidth(2.2f);
        canvas.drawLine(556, 306, 725, 196, linePaint);
        canvas.drawLine(725, 196, 894, 306, linePaint);
        canvas.drawLine(432, 378, 516, 312, linePaint);
        canvas.drawLine(516, 312, 600, 378, linePaint);

        // Porch columns.
        paint.setColor(Color.rgb(24, 30, 24));
        for (int i = 0; i < 5; i++) {
            float x = 592 + i * 68;
            canvas.drawRect(x, 438, x + 9, 502, paint);
        }

        // Windows: lit ones flicker, dark ones stay dead.
        drawWindow(canvas, t, 492, 402, 34, 52, 1.0f);
        drawWindow(canvas, t, 614, 330, 38, 58, 0.75f);
        drawWindow(canvas, t, 690, 330, 38, 58, 0.0f);
        drawWindow(canvas, t, 766, 330, 38, 58, 0.9f);
        drawWindow(canvas, t, 706, 268, 34, 40, 1.0f);
        drawWindow(canvas, t, 622, 452, 34, 46, 0.55f);
        drawWindow(canvas, t, 786, 452, 34, 46, 0.85f);

        // Door with a thin light slit + porch lamp.
        paint.setColor(Color.rgb(6, 8, 6));
        canvas.drawRect(702, 440, 750, 504, paint);
        float slit = 0.65f + 0.35f * (float) Math.sin(t * 0.9f + 2f);
        paint.setColor(Color.argb((int) (190 * slit), 255, 180, 92));
        canvas.drawRect(746, 442, 749, 502, paint);
        float lamp = 0.8f + 0.2f * (float) Math.sin(t * 7f)
                * (float) Math.sin(t * 2.3f);
        for (int i = 3; i >= 1; i--) {
            paint.setColor(Color.argb((int) (16 * lamp), 255, 180, 92));
            canvas.drawCircle(766, 446, i * 17, paint);
        }
        paint.setColor(Color.argb((int) (235 * lamp), 255, 205, 130));
        canvas.drawCircle(766, 446, 4.5f, paint);
        // One restrained red accent: a faded sign board by the steps.
        paint.setColor(Color.argb(150, Color.red(RED), Color.green(RED),
                Color.blue(RED)));
        canvas.drawRect(656, 512, 700, 524, paint);
    }

    private void drawWindow(Canvas canvas, float t, float x, float y,
                            float w, float h, float lit) {
        paint.setStyle(Paint.Style.FILL);
        if (lit <= 0f) {
            paint.setColor(Color.rgb(16, 20, 17));
            canvas.drawRect(x, y, x + w, y + h, paint);
        } else {
            float flicker = lit * (0.82f + 0.18f
                    * (float) Math.sin(t * 6.1f + x * 0.13f)
                    * (float) Math.sin(t * 1.7f + y * 0.05f));
            for (int i = 2; i >= 1; i--) {
                paint.setColor(Color.argb((int) (20 * flicker),
                        255, 180, 92));
                rect.set(x - i * 13, y - i * 13, x + w + i * 13, y + h + i * 13);
                canvas.drawOval(rect, paint);
            }
            paint.setColor(Color.argb((int) (225 * flicker),
                    Color.red(AMBER), Color.green(AMBER), Color.blue(AMBER)));
            canvas.drawRect(x, y, x + w, y + h, paint);
            paint.setColor(Color.argb((int) (120 * flicker),
                    Color.red(AMBER_DEEP), Color.green(AMBER_DEEP),
                    Color.blue(AMBER_DEEP)));
            canvas.drawRect(x, y + h * 0.55f, x + w, y + h, paint);
        }
        linePaint.setColor(Color.argb(200, 8, 10, 8));
        linePaint.setStrokeWidth(3f);
        canvas.drawLine(x + w / 2, y, x + w / 2, y + h, linePaint);
        canvas.drawLine(x, y + h / 2, x + w, y + h / 2, linePaint);
        linePaint.setColor(EDGE);
        linePaint.setStrokeWidth(1.6f);
        canvas.drawRect(x, y, x + w, y + h, linePaint);
    }

    private void drawTrees(Canvas canvas) {
        linePaint.setColor(SILHOUETTE);
        for (int i = 0; i < branchCount; i++) {
            int o = i * 5;
            linePaint.setStrokeWidth(branches[o + 4]);
            canvas.drawLine(branches[o], branches[o + 1],
                    branches[o + 2], branches[o + 3], linePaint);
        }
    }

    private void drawGroundAndFence(Canvas canvas) {
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(Color.rgb(9, 12, 9));
        canvas.drawRect(0, 512, 1000, 620, paint);
        // Dirt path from the porch steps toward the viewer.
        paint.setColor(Color.argb(52, 190, 170, 120));
        path.reset();
        path.moveTo(688, 516); path.lineTo(762, 516);
        path.lineTo(830, 620); path.lineTo(560, 620);
        path.close();
        canvas.drawPath(path, paint);
        // Broken fence across the foreground.
        paint.setColor(SILHOUETTE);
        for (int i = 0; i < 14; i++) {
            float x = 18 + i * 74;
            float top = 548 + ((i * 29) % 17) - (i == 6 ? 16 : 0);
            canvas.drawRect(x, top, x + 9, 596, paint);
        }
        linePaint.setColor(SILHOUETTE);
        linePaint.setStrokeWidth(6f);
        canvas.drawLine(0, 562, 1000, 556, linePaint);
        canvas.drawLine(0, 584, 1000, 580, linePaint);
    }

    private void drawFog(Canvas canvas, float t) {
        paint.setStyle(Paint.Style.FILL);
        for (int i = 0; i < FOG_BANDS; i++) {
            float speed = 9 + i * 5;
            float cx = wrap(i * 260 + t * speed, -420, 1420);
            float cy = 478 + i * 30 + 7f * (float) Math.sin(t * 0.4f + i);
            float rx = 300 + i * 45;
            float alpha = 15 + i * 4
                    + 5f * (float) Math.sin(t * 0.6f + i * 1.9f);
            paint.setColor(Color.argb((int) alpha, 226, 232, 214));
            rect.set(cx - rx, cy - 21, cx + rx, cy + 21);
            canvas.drawOval(rect, paint);
            rect.set(cx - rx * 0.62f, cy - 30, cx + rx * 0.62f, cy + 14);
            canvas.drawOval(rect, paint);
        }
    }

    private void drawParticles(Canvas canvas, float t) {
        paint.setStyle(Paint.Style.FILL);
        for (int i = 0; i < PARTICLES; i++) {
            float y = partY[i] - (t * partSpeed[i]) % 300f;
            if (y < 300f) y += 300f;
            float x = partX[i] + 16f * (float) Math.sin(t * 0.7f + partPhase[i]);
            float tw = 0.5f + 0.5f * (float) Math.sin(t * 2.1f + partPhase[i]);
            paint.setColor(Color.argb((int) (26 + 70 * tw), 255, 205, 130));
            canvas.drawCircle(x, y, 1.8f, paint);
        }
    }

    private static float wrap(float v, float min, float max) {
        float span = max - min;
        float r = (v - min) % span;
        if (r < 0) r += span;
        return min + r;
    }
}
