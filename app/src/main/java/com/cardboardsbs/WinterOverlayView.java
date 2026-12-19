package com.cardboardsbs;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Прозрачный новогодний слой поверх главного меню (не перехватывает нажатия):
 * - Падающий снег (65 мягких снежинок с плавным ветром).
 * - Пушистые сугробы на верхней кромке каждой видимой кнопки (двигаются синхронно со скроллом).
 * - Мерцающая гирлянда с цветными лампочками и ореолами вдоль верха экрана.
 * - Нарядная новогодняя ёлка с гирляндой, шарами, заснеженными лапами и звездой в правом нижнем углу.
 */
final class WinterOverlayView extends View {

    private static final class Flake {
        float x, y;      // 0..1
        float vy;        // долей высоты/с
        float rDp;       // радиус в dp
        float phase;
        float swayAmp;
        float swayFreq;
        int alpha;
    }

    private static final int[] BULB_COLORS = {
            0xFFFF5252, // красный
            0xFFFFD54F, // золотой
            0xFF28DF99, // изумрудный
            0xFF40C4FF, // голубой
            0xFFFF6EC7  // розовый
    };

    private final Flake[] flakes = new Flake[65];
    private final List<View> trackedButtons = new ArrayList<>();
    private final int[] selfLoc = new int[2];
    private final int[] btnLoc = new int[2];

    private final Paint snowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint snowShadePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint wirePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bulbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint treePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path tmpPath = new Path();
    private final RectF tmpRect = new RectF();

    private ViewGroup buttonRoot;
    private boolean active = false;
    private long lastMs = 0L;
    private float animT = 0f;
    private int topInsetPx = 0;

    WinterOverlayView(Context c) {
        super(c);
        setClickable(false);
        setFocusable(false);

        Random rnd = new Random(20261231L);
        for (int i = 0; i < flakes.length; i++) {
            Flake f = new Flake();
            f.x = rnd.nextFloat();
            f.y = rnd.nextFloat();
            f.vy = 0.045f + rnd.nextFloat() * 0.095f;
            f.rDp = 1.6f + rnd.nextFloat() * 3.1f;
            f.phase = rnd.nextFloat() * 6.283f;
            f.swayAmp = 0.012f + rnd.nextFloat() * 0.025f;
            f.swayFreq = 0.9f + rnd.nextFloat() * 1.4f;
            f.alpha = 155 + rnd.nextInt(95);
            flakes[i] = f;
        }

        float d = c.getResources().getDisplayMetrics().density;
        wirePaint.setStyle(Paint.Style.STROKE);
        wirePaint.setStrokeWidth(2.2f * d);
        wirePaint.setColor(0xCC1E3028);
        wirePaint.setStrokeCap(Paint.Cap.ROUND);
        snowPaint.setStyle(Paint.Style.FILL);
        snowShadePaint.setStyle(Paint.Style.FILL);
        bulbPaint.setStyle(Paint.Style.FILL);
        treePaint.setStyle(Paint.Style.FILL);
    }

    void bindButtonRoot(ViewGroup root) {
        this.buttonRoot = root;
        refreshButtonList();
    }

    void refreshButtonList() {
        trackedButtons.clear();
        if (buttonRoot != null) collectButtons(buttonRoot);
    }

    private void collectButtons(ViewGroup vg) {
        for (int i = 0; i < vg.getChildCount(); i++) {
            View ch = vg.getChildAt(i);
            if (ch instanceof Button) {
                trackedButtons.add(ch);
            } else if (ch instanceof ViewGroup) {
                collectButtons((ViewGroup) ch);
            }
        }
    }

    void setActive(boolean on) {
        if (active == on) return;
        active = on;
        lastMs = 0L;
        if (on) {
            refreshButtonList();
            setVisibility(VISIBLE);
            postInvalidateOnAnimation();
        } else {
            setVisibility(GONE);
        }
    }

    boolean isActive() { return active; }

    @Override public android.view.WindowInsets onApplyWindowInsets(android.view.WindowInsets insets) {
        if (insets != null) {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                topInsetPx = insets.getInsets(android.view.WindowInsets.Type.systemBars()
                        | android.view.WindowInsets.Type.displayCutout()).top;
            } else {
                topInsetPx = insets.getSystemWindowInsetTop();
            }
        }
        return super.onApplyWindowInsets(insets);
    }

    @Override protected void onDraw(Canvas c) {
        if (!active) return;
        int vw = getWidth(), vh = getHeight();
        if (vw <= 0 || vh <= 0) return;

        long now = SystemClock.uptimeMillis();
        float dt = lastMs == 0L ? 0.016f : Math.max(0.004f, Math.min(0.06f, (now - lastMs) * 0.001f));
        lastMs = now;
        animT += dt;

        float d = getResources().getDisplayMetrics().density;
        float topY = Math.max(topInsetPx, Math.round(6f * d));

        // 1. Сугробы на кнопках (внутри области ниже гирлянды)
        c.save();
        c.clipRect(0f, topY + 26f * d, vw, vh);
        drawButtonSnowdrifts(c, vw, vh, d);
        c.restore();

        // 2. Новогодняя ёлка в правом нижнем углу + небольшой сугроб под ней
        drawChristmasTree(c, vw, vh, d);

        // 3. Мерцающая гирлянда вдоль верхней кромки экрана
        drawTopGarland(c, vw, topY, d);

        // 4. Падающий снег поверх всего
        drawFallingSnow(c, vw, vh, dt, d);

        if (active && isAttachedToWindow()) {
            postInvalidateOnAnimation();
        }
    }

    private void drawButtonSnowdrifts(Canvas c, int vw, int vh, float d) {
        if (trackedButtons.isEmpty()) return;
        getLocationInWindow(selfLoc);
        for (int i = 0; i < trackedButtons.size(); i++) {
            View b = trackedButtons.get(i);
            if (b.getVisibility() != View.VISIBLE || !b.isShown()) continue;
            int bw = b.getWidth(), bh = b.getHeight();
            if (bw < 24 || bh < 16) continue;
            b.getLocationInWindow(btnLoc);
            float x0 = btnLoc[0] - selfLoc[0] + 5f * d;
            float y0 = btnLoc[1] - selfLoc[1] + 2f * d;
            float w = bw - 10f * d;
            if (w <= 12f || y0 + 18f * d < 0 || y0 - 12f * d > vh) continue;

            drawSnowdriftCap(c, x0, y0, w, 7.5f * d, i);
        }
    }

    private void drawSnowdriftCap(Canvas c, float x0, float y0, float w, float h, int seed) {
        float x1 = x0 + w;
        float bump1 = ((seed & 1) == 0 ? 1.15f : 0.90f) * h;
        float bump2 = ((seed & 2) == 0 ? 0.95f : 1.25f) * h;
        float bump3 = ((seed & 4) == 0 ? 1.10f : 0.85f) * h;

        // Мягкая голубоватая тень под сугробом
        tmpPath.reset();
        tmpPath.moveTo(x0, y0 + h * 0.45f);
        tmpPath.cubicTo(x0 + w * 0.16f, y0 - bump1 * 0.72f, x0 + w * 0.34f, y0 - bump1 * 0.50f, x0 + w * 0.48f, y0 - bump2 * 0.15f);
        tmpPath.cubicTo(x0 + w * 0.64f, y0 - bump2 * 0.82f, x0 + w * 0.84f, y0 - bump3 * 0.65f, x1, y0 + h * 0.45f);
        tmpPath.cubicTo(x0 + w * 0.86f, y0 + h * 1.15f, x0 + w * 0.72f, y0 + h * 0.65f, x0 + w * 0.56f, y0 + h * 0.95f);
        tmpPath.cubicTo(x0 + w * 0.40f, y0 + h * 1.25f, x0 + w * 0.24f, y0 + h * 0.62f, x0, y0 + h * 0.45f);
        tmpPath.close();

        snowShadePaint.setColor(0x99A9DCFF);
        c.save();
        c.translate(0f, h * 0.22f);
        c.drawPath(tmpPath, snowShadePaint);
        c.restore();

        // Основной белый пушистый сугроб
        snowPaint.setColor(0xF6F8FCFF);
        c.drawPath(tmpPath, snowPaint);
    }

    private void drawTopGarland(Canvas c, int vw, float topY, float d) {
        int swags = 3;
        float swagW = vw / (float) swags;
        float sag = 18f * d;
        float baseY = topY + 6f * d;

        // Провод гирлянды (3 плавные дуги)
        tmpPath.reset();
        for (int s = 0; s < swags; s++) {
            float sx0 = s * swagW;
            float sx1 = (s + 1) * swagW;
            float scx = (sx0 + sx1) * 0.5f;
            if (s == 0) tmpPath.moveTo(sx0, baseY);
            tmpPath.quadTo(scx, baseY + sag * 2f, sx1, baseY);
        }
        c.drawPath(tmpPath, wirePaint);

        // 18 мерцающих цветных лампочек вдоль дуг
        int bulbs = 18;
        for (int i = 0; i < bulbs; i++) {
            float u = (i + 0.5f) / bulbs;
            float x = u * vw;
            float local = (u * swags) % 1f;
            float y = baseY + 4f * sag * local * (1f - local);

            int rgb = BULB_COLORS[i % BULB_COLORS.length] & 0x00FFFFFF;
            float pulse = 0.55f + 0.45f * (float) Math.sin(animT * 3.1f + i * 1.05f);

            // Мягкий световой ореол
            bulbPaint.setColor(((int) (pulse * 95f) << 24) | rgb);
            c.drawCircle(x, y + 4.5f * d, (8.5f + 2.5f * pulse) * d, bulbPaint);

            // Цоколь
            bulbPaint.setColor(0xDD223228);
            c.drawRect(x - 1.8f * d, y - 0.5f * d, x + 1.8f * d, y + 2.6f * d, bulbPaint);

            // Сама лампочка
            bulbPaint.setColor(((int) (175f + 80f * pulse) << 24) | rgb);
            c.drawCircle(x, y + 5.0f * d, 4.0f * d, bulbPaint);

            // Белый блик внутри
            bulbPaint.setColor(((int) (140f + 100f * pulse) << 24) | 0x00FFFFFF);
            c.drawCircle(x - 1.1f * d, y + 3.8f * d, 1.3f * d, bulbPaint);
        }
    }

    private void drawChristmasTree(Canvas c, int vw, int vh, float d) {
        float cx = vw - 52f * d;
        float baseY = vh - 16f * d;
        float treeH = 112f * d;
        float maxW = 76f * d;

        // Небольшой заснеженный холм под ёлкой
        snowPaint.setColor(0xCCECF6FF);
        tmpRect.set(cx - maxW * 0.85f, baseY - 12f * d, cx + maxW * 0.90f, baseY + 26f * d);
        c.drawOval(tmpRect, snowPaint);

        // Ствол
        treePaint.setColor(0xEE6D4325);
        c.drawRoundRect(new RectF(cx - 7f * d, baseY - 18f * d, cx + 7f * d, baseY + 3f * d), 3f * d, 3f * d, treePaint);

        // 4 яруса хвои (от тёмного к яркому) + заснеженные кончики
        int[] greens = {0xEE0F4E2B, 0xF0156838, 0xF21D7F46, 0xF5269654};
        for (int tier = 0; tier < 4; tier++) {
            float t0 = tier / 4f;
            float tierBot = baseY - (14f + tier * 22f) * d;
            float tierTop = tierBot - (36f - tier * 3.5f) * d;
            float halfW = maxW * (0.54f - tier * 0.105f);

            tmpPath.reset();
            tmpPath.moveTo(cx, tierTop);
            tmpPath.lineTo(cx + halfW, tierBot);
            tmpPath.quadTo(cx, tierBot + 5f * d, cx - halfW, tierBot);
            tmpPath.close();
            treePaint.setColor(greens[tier]);
            c.drawPath(tmpPath, treePaint);

            // Снежок на краях веток
            snowPaint.setColor(0xE8F6FBFF);
            c.drawCircle(cx - halfW * 0.84f, tierBot - 1.5f * d, 3.6f * d, snowPaint);
            c.drawCircle(cx + halfW * 0.84f, tierBot - 1.5f * d, 3.6f * d, snowPaint);
            c.drawCircle(cx - halfW * 0.28f, tierBot + 1.5f * d, 3.2f * d, snowPaint);
            c.drawCircle(cx + halfW * 0.30f, tierBot + 1.2f * d, 3.0f * d, snowPaint);
        }

        // Тонкие золотые нити гирлянды на ёлке
        Paint tinsel = new Paint(Paint.ANTI_ALIAS_FLAG);
        tinsel.setStyle(Paint.Style.STROKE);
        tinsel.setStrokeWidth(1.8f * d);
        tinsel.setColor(0xCCFFE082);
        for (int g = 0; g < 3; g++) {
            float gy = baseY - (28f + g * 24f) * d;
            float gw = maxW * (0.38f - g * 0.09f);
            tmpPath.reset();
            tmpPath.moveTo(cx - gw, gy - 4f * d);
            tmpPath.quadTo(cx, gy + 7f * d, cx + gw, gy - 2f * d);
            c.drawPath(tmpPath, tinsel);
        }

        // Мерцающие шарики-огоньки на ёлке
        float[][] orn = {
                {-0.26f, 24f}, {0.10f, 21f}, {0.30f, 26f},
                {-0.20f, 44f}, {0.04f, 48f}, {0.22f, 45f},
                {-0.14f, 68f}, {0.14f, 66f},
                {-0.07f, 88f}, {0.08f, 86f}
        };
        for (int i = 0; i < orn.length; i++) {
            float ox = cx + orn[i][0] * maxW;
            float oy = baseY - orn[i][1] * d;
            int rgb = BULB_COLORS[i % BULB_COLORS.length] & 0x00FFFFFF;
            float pulse = 0.55f + 0.45f * (float) Math.sin(animT * 3.6f + i * 1.4f);
            bulbPaint.setColor(((int) (pulse * 95f) << 24) | rgb);
            c.drawCircle(ox, oy, 5.8f * d, bulbPaint);
            bulbPaint.setColor(0xFF000000 | rgb);
            c.drawCircle(ox, oy, 3.2f * d, bulbPaint);
            bulbPaint.setColor(0xDDFFFFFF);
            c.drawCircle(ox - 1f * d, oy - 1f * d, 1.0f * d, bulbPaint);
        }

        // Сияющая 5-конечная золотая звезда на макушке
        float starY = baseY - treeH - 2f * d;
        float sp = 0.70f + 0.30f * (float) Math.sin(animT * 4.0f);
        bulbPaint.setColor(((int) (sp * 110f) << 24) | 0x00FFD54F);
        c.drawCircle(cx, starY, 15f * d, bulbPaint);
        drawStar5(c, cx, starY, 10.5f * d, 4.5f * d, 0xFFFFE066);
    }

    private void drawStar5(Canvas c, float cx, float cy, float rOut, float rIn, int color) {
        tmpPath.reset();
        for (int i = 0; i < 10; i++) {
            double ang = -Math.PI * 0.5 + i * Math.PI / 5.0;
            float r = (i % 2 == 0) ? rOut : rIn;
            float px = cx + (float) Math.cos(ang) * r;
            float py = cy + (float) Math.sin(ang) * r;
            if (i == 0) tmpPath.moveTo(px, py);
            else tmpPath.lineTo(px, py);
        }
        tmpPath.close();
        bulbPaint.setColor(color);
        c.drawPath(tmpPath, bulbPaint);
    }

    private void drawFallingSnow(Canvas c, int vw, int vh, float dt, float d) {
        for (Flake f : flakes) {
            f.y += f.vy * dt;
            f.phase += f.swayFreq * dt;
            if (f.y > 1.03f) {
                f.y = -0.03f;
                f.x = (f.x + 0.37f) % 1.0f;
            }
            float x = (f.x + (float) Math.sin(f.phase) * f.swayAmp) * vw;
            float y = f.y * vh;
            float r = f.rDp * d;

            snowPaint.setColor((f.alpha << 24) | 0x00FFFFFF);
            c.drawCircle(x, y, r, snowPaint);
        }
    }
}
