package com.cardboardsbs;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.SystemClock;
import android.view.View;
import java.io.InputStream;

/**
 * Прозрачный слой поверх интерфейса для режима «Бегающие пиксели»:
 * 3 Пикселя (1 крупный и 2 поменьше) бегают и прыгают вдоль мягкой бирюзовой волны внизу экрана,
 * не мешая нажатиям на кнопки настроек.
 */
final class FunOverlayView extends View {

    private static final class Runner {
        float xNorm;     // 0..1 по ширине экрана
        float speed;     // долей ширины в секунду
        float sizeDp;    // размер спрайта в dp
        float phase;     // фаза прыжка
        float hopFreq;   // частота прыжков
        float hopAmpDp;  // высота прыжка в dp
    }

    private final Paint bmpPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint wavePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path wavePath = new Path();
    private final Runner[] runners = new Runner[3];

    private Bitmap sprite;
    private boolean active = false;
    private long lastMs = 0L;
    private float wavePhase = 0f;

    FunOverlayView(Context c) {
        super(c);
        setClickable(false);
        setFocusable(false);

        float d = c.getResources().getDisplayMetrics().density;
        wavePaint.setStyle(Paint.Style.STROKE);
        wavePaint.setStrokeWidth(3.2f * d);
        wavePaint.setColor(0x9949B8AC);
        wavePaint.setStrokeCap(Paint.Cap.ROUND);

        // 3 Пикселя: большой в центре + 2 поменьше по бокам (бегают и отскакивают от краёв)
        runners[0] = makeRunner(0.32f,  0.19f, 74f, 0.0f, 6.2f, 12f);
        runners[1] = makeRunner(0.50f,  0.15f, 102f, 1.8f, 5.1f, 15f);
        runners[2] = makeRunner(0.68f, -0.22f, 66f, 3.6f, 6.9f, 11f);
    }

    private static Runner makeRunner(float x, float spd, float sz, float ph, float hf, float ha) {
        Runner r = new Runner();
        r.xNorm = x; r.speed = spd; r.sizeDp = sz;
        r.phase = ph; r.hopFreq = hf; r.hopAmpDp = ha;
        return r;
    }

    private void ensureSprite() {
        if (sprite != null) return;
        try (InputStream in = getContext().getAssets().open("pixel_sprite.png")) {
            sprite = BitmapFactory.decodeStream(in);
        } catch (Throwable ignored) { }
    }

    void setActive(boolean on) {
        if (active == on) return;
        active = on;
        lastMs = 0L;
        if (on) {
            ensureSprite();
            setVisibility(VISIBLE);
            postInvalidateOnAnimation();
        } else {
            setVisibility(GONE);
        }
    }

    boolean isActive() { return active; }

    @Override protected void onDraw(Canvas c) {
        if (!active) return;
        int vw = getWidth(), vh = getHeight();
        if (vw <= 0 || vh <= 0) return;
        ensureSprite();

        long now = SystemClock.uptimeMillis();
        float dt = lastMs == 0L ? 0.016f : Math.max(0.004f, Math.min(0.06f, (now - lastMs) * 0.001f));
        lastMs = now;
        wavePhase += dt * 3.4f;

        float d = getResources().getDisplayMetrics().density;
        float baseY = vh - 56f * d;
        float waveAmp = 12f * d;

        // 1. Бирюзовая волна вдоль нижней кромки экрана
        wavePath.reset();
        int steps = 48;
        for (int i = 0; i <= steps; i++) {
            float t = i / (float) steps;
            float x = t * vw;
            float y = baseY + (float) Math.sin(t * Math.PI * 5.0 - wavePhase) * waveAmp;
            if (i == 0) wavePath.moveTo(x, y);
            else wavePath.lineTo(x, y);
        }
        c.drawPath(wavePath, wavePaint);

        // 2. 3 бегающих и прыгающих Пикселя
        if (sprite != null && !sprite.isRecycled()) {
            float asp = sprite.getWidth() / (float) Math.max(1, sprite.getHeight());
            for (Runner r : runners) {
                r.xNorm += r.speed * dt;
                if (r.xNorm > 0.92f) { r.xNorm = 0.92f; r.speed = -Math.abs(r.speed); }
                else if (r.xNorm < 0.08f) { r.xNorm = 0.08f; r.speed = Math.abs(r.speed); }
                r.phase += dt * r.hopFreq;

                float cx = r.xNorm * vw;
                float waveY = baseY + (float) Math.sin(r.xNorm * Math.PI * 5.0 - wavePhase) * waveAmp;
                float hop = (float) Math.abs(Math.sin(r.phase));
                float cy = waveY - hop * r.hopAmpDp * d;

                float drawH = r.sizeDp * d;
                float drawW = drawH * asp;
                // Лёгкий весёлый squash-and-stretch и наклон при беге
                float stretchY = 0.94f + 0.10f * hop;
                float stretchX = 1.06f - 0.08f * hop;
                float tilt = (float) Math.sin(r.phase) * 7.5f * (r.speed >= 0 ? 1f : -1f);

                c.save();
                c.translate(cx, cy);
                c.rotate(tilt);
                // На исходном фото Пиксель смотрит влево -> отражаем при беге вправо!
                float flipX = r.speed > 0f ? -1f : 1f;
                c.scale(flipX * stretchX, stretchY);
                c.drawBitmap(sprite, null,
                        new android.graphics.RectF(-drawW * 0.5f, -drawH * 0.85f, drawW * 0.5f, drawH * 0.15f),
                        bmpPaint);
                c.restore();
            }
        }

        if (active && isAttachedToWindow()) {
            postInvalidateOnAnimation();
        }
    }
}
