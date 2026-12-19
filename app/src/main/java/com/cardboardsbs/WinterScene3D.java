package com.cardboardsbs;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.opengl.GLES20;
import android.opengl.Matrix;
import android.os.SystemClock;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Random;

/**
 * 3D-новогодняя сцена OpenGL ES 2.0 для VR/MR комнат и оболочки:
 * - 3D-ёлка с 4 ярусами хвои, заснеженными краями, стволом, сугробом у основания, 28 мерцающими огоньками и звездой.
 * - 3D-гирлянда дугой над комнатой с 23 цветными лампочками.
 * - 140 3D-снежинок, плавно падающих вокруг пользователя.
 * - Утилиты отрисовки пушистых сугробов и мини-гирлянды прямо на VR-кнопках дока, тулбара и модальных окон.
 */
final class WinterScene3D {

    private static final String LIT_VS =
            "attribute vec3 aPos;\n" +
            "attribute vec3 aNorm;\n" +
            "uniform mat4 uMVP;\n" +
            "uniform mat4 uModel;\n" +
            "varying vec3 vNorm;\n" +
            "void main(){\n" +
            "  vNorm = normalize(mat3(uModel) * aNorm);\n" +
            "  gl_Position = uMVP * vec4(aPos, 1.0);\n" +
            "}\n";

    private static final String LIT_FS =
            "precision mediump float;\n" +
            "varying vec3 vNorm;\n" +
            "uniform vec4 uColor;\n" +
            "void main(){\n" +
            "  vec3 n = normalize(vNorm);\n" +
            "  vec3 l1 = normalize(vec3(0.45, 0.85, 0.50));\n" +
            "  vec3 l2 = normalize(vec3(-0.55, 0.30, -0.55));\n" +
            "  float d1 = max(dot(n, l1), 0.0);\n" +
            "  float d2 = max(dot(n, l2), 0.0);\n" +
            "  float hemi = n.y * 0.5 + 0.5;\n" +
            "  float light = mix(0.32, 0.56, hemi) + 0.62 * d1 + 0.22 * d2;\n" +
            "  gl_FragColor = vec4(uColor.rgb * light, uColor.a);\n" +
            "}\n";

    private static final String PT_VS =
            "attribute vec3 aPos;\n" +
            "uniform mat4 uMVP;\n" +
            "uniform float uPointSize;\n" +
            "void main(){ gl_Position = uMVP * vec4(aPos, 1.0); gl_PointSize = uPointSize; }\n";

    private static final String PT_FS =
            "precision mediump float;\n" +
            "uniform vec4 uColor;\n" +
            "uniform float uRound;\n" +
            "void main(){\n" +
            "  if (uRound > 0.5) {\n" +
            "    float r = length(gl_PointCoord - 0.5);\n" +
            "    if (r > 0.5) discard;\n" +
            "    gl_FragColor = vec4(uColor.rgb, uColor.a * smoothstep(0.5, 0.16, r));\n" +
            "    return;\n" +
            "  }\n" +
            "  gl_FragColor = uColor;\n" +
            "}\n";

    private static final int SNOW_COUNT = 140;
    private static final int GARLAND_BULBS = 23;
    private static final int TREE_BULBS = 28;
    private static final int CONE_SEGS = 14;

    private static final float[][] BULB_RGB = {
            {1.00f, 0.32f, 0.32f},
            {1.00f, 0.84f, 0.28f},
            {0.16f, 0.88f, 0.60f},
            {0.25f, 0.78f, 1.00f},
            {1.00f, 0.44f, 0.80f}
    };

    private static final int[] BULB_ARGB = {
            0xFFFF5252, 0xFFFFD54F, 0xFF28DF99, 0xFF40C4FF, 0xFFFF6EC7
    };

    private int pLit = 0, pPt = 0;
    private FloatBuffer coneBuf, cylBuf, starBuf;
    private FloatBuffer snowBuf, lineBuf, singlePtBuf;

    private final float[] snowX = new float[SNOW_COUNT];
    private final float[] snowY = new float[SNOW_COUNT];
    private final float[] snowZ = new float[SNOW_COUNT];
    private final float[] snowVy = new float[SNOW_COUNT];
    private final float[] snowPhase = new float[SNOW_COUNT];
    private final float[] snowScratch = new float[SNOW_COUNT * 3];
    private final float[] garlandWire = new float[GARLAND_BULBS * 3];
    private final float[] ptScratch = new float[3];

    private final float[] modelMat = new float[16];
    private final float[] mvpMat = new float[16];
    private long lastUpdateMs = 0L;
    private float animT = 0f;

    WinterScene3D() {
        Random rnd = new Random(20261225L);
        for (int i = 0; i < SNOW_COUNT; i++) {
            snowX[i] = (rnd.nextFloat() - 0.5f) * 6.4f;
            snowY[i] = -1.4f + rnd.nextFloat() * 3.8f;
            snowZ[i] = -4.2f + rnd.nextFloat() * 5.2f;
            snowVy[i] = 0.26f + rnd.nextFloat() * 0.42f;
            snowPhase[i] = rnd.nextFloat() * 6.283f;
        }
    }

    void initGl() {
        pLit = link(LIT_VS, LIT_FS);
        pPt = link(PT_VS, PT_FS);
        coneBuf = buildCone(CONE_SEGS);
        cylBuf = buildCylinder(10);
        starBuf = buildOctahedron();
        snowBuf = ByteBuffer.allocateDirect(SNOW_COUNT * 3 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        lineBuf = ByteBuffer.allocateDirect(GARLAND_BULBS * 3 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        singlePtBuf = ByteBuffer.allocateDirect(3 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
    }

    /** Вызывается 1 раз за кадр (перед рендером левого и правого глаза). */
    void updateFrame() {
        long now = SystemClock.uptimeMillis();
        float dt = lastUpdateMs == 0L ? 0.016f : Math.max(0.004f, Math.min(0.08f, (now - lastUpdateMs) * 0.001f));
        lastUpdateMs = now;
        animT += dt;

        for (int i = 0; i < SNOW_COUNT; i++) {
            snowY[i] -= snowVy[i] * dt;
            snowPhase[i] += 1.1f * dt;
            if (snowY[i] < -1.45f) {
                snowY[i] = 2.45f;
            }
            snowScratch[i * 3]     = snowX[i] + (float) Math.sin(snowPhase[i]) * 0.16f;
            snowScratch[i * 3 + 1] = snowY[i];
            snowScratch[i * 3 + 2] = snowZ[i] + (float) Math.cos(snowPhase[i] * 0.8f) * 0.10f;
        }
        if (snowBuf != null) {
            snowBuf.clear();
            snowBuf.put(snowScratch).position(0);
        }
    }

    /** Рисует 3D-ёлку, 3D-гирлянду и падающий 3D-снег в текущем глазе. */
    void draw(float[] vpMat, boolean isMr) {
        if (pLit == 0 || pPt == 0) return;

        // 1. 3D-Ёлка справа спереди (в VR чуть дальше на полу комнаты, в MR чуть ближе сбоку)
        float tx = isMr ? 1.55f : 1.88f;
        float ty = isMr ? -1.05f : -1.35f;
        float tz = isMr ? -2.25f : -2.65f;
        float scale = isMr ? 0.82f : 1.0f;
        drawTree3D(vpMat, tx, ty, tz, scale);

        // 2. 3D-Гирлянда дугой сверху спереди
        drawGarland3D(vpMat, isMr ? 1.05f : 1.38f, isMr ? -2.15f : -2.55f, isMr ? 2.1f : 2.7f);

        // 3. Падающий 3D-снег
        drawSnow3D(vpMat, isMr);
    }

    private void drawTree3D(float[] vpMat, float tx, float ty, float tz, float sc) {
        GLES20.glEnable(GLES20.GL_DEPTH_TEST);
        GLES20.glUseProgram(pLit);

        // Заснеженный холм под ёлкой
        drawLitMesh(vpMat, coneBuf, CONE_SEGS * 3, tx, ty, tz, 0.72f * sc, 0.14f * sc, 0.72f * sc, 0.93f, 0.97f, 1.00f, 1f);

        // Ствол
        drawLitMesh(vpMat, cylBuf, 10 * 6, tx, ty + 0.06f * sc, tz, 0.11f * sc, 0.34f * sc, 0.11f * sc, 0.42f, 0.25f, 0.13f, 1f);

        // 4 яруса хвои + снежная кайма на каждом ярусе
        float[] tierY = {0.32f, 0.72f, 1.10f, 1.44f};
        float[] tierR = {0.66f, 0.54f, 0.41f, 0.28f};
        float[] tierH = {0.66f, 0.58f, 0.50f, 0.42f};
        float[][] greens = {
                {0.07f, 0.34f, 0.18f},
                {0.09f, 0.42f, 0.22f},
                {0.12f, 0.50f, 0.26f},
                {0.15f, 0.58f, 0.31f}
        };
        for (int i = 0; i < 4; i++) {
            float y = ty + tierY[i] * sc;
            float r = tierR[i] * sc;
            float h = tierH[i] * sc;
            // Белый снежок чуть выглядывает из-под хвои
            drawLitMesh(vpMat, coneBuf, CONE_SEGS * 3, tx, y - 0.015f * sc, tz, r * 1.03f, h * 0.24f, r * 1.03f, 0.94f, 0.98f, 1.00f, 1f);
            drawLitMesh(vpMat, coneBuf, CONE_SEGS * 3, tx, y, tz, r, h, r, greens[i][0], greens[i][1], greens[i][2], 1f);
        }

        // Золотая пульсирующая звезда на верхушке
        float starY = ty + 1.93f * sc;
        float sp = 1.0f + 0.12f * (float) Math.sin(animT * 4.2f);
        drawLitMesh(vpMat, starBuf, 8 * 3, tx, starY, tz, 0.13f * sc * sp, 0.16f * sc * sp, 0.13f * sc * sp, 1.0f, 0.86f, 0.22f, 1f);

        // 28 спиральных мерцающих огоньков вокруг ёлки
        GLES20.glUseProgram(pPt);
        int uMvp = GLES20.glGetUniformLocation(pPt, "uMVP");
        int uCol = GLES20.glGetUniformLocation(pPt, "uColor");
        int uPs  = GLES20.glGetUniformLocation(pPt, "uPointSize");
        int uRnd = GLES20.glGetUniformLocation(pPt, "uRound");
        int aPos = GLES20.glGetAttribLocation(pPt, "aPos");
        GLES20.glUniformMatrix4fv(uMvp, 1, false, vpMat, 0);
        GLES20.glUniform1f(uRnd, 1f);
        GLES20.glEnableVertexAttribArray(aPos);

        for (int i = 0; i < TREE_BULBS; i++) {
            float t = i / (float) (TREE_BULBS - 1);
            float ang = t * 18.8f + animT * 0.25f;
            float hLocal = (0.38f + t * 1.38f) * sc;
            float rad = (0.63f * (1f - t * 0.78f) + 0.04f) * sc;
            ptScratch[0] = tx + (float) Math.cos(ang) * rad;
            ptScratch[1] = ty + hLocal;
            ptScratch[2] = tz + (float) Math.sin(ang) * rad;

            float[] rgb = BULB_RGB[i % BULB_RGB.length];
            float pulse = 0.55f + 0.45f * (float) Math.sin(animT * 3.8f + i * 1.15f);
            singlePtBuf.clear(); singlePtBuf.put(ptScratch).position(0);
            GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, singlePtBuf);
            GLES20.glUniform1f(uPs, (11f + 6f * pulse) * sc);
            GLES20.glUniform4f(uCol, rgb[0], rgb[1], rgb[2], 0.65f + 0.35f * pulse);
            GLES20.glDrawArrays(GLES20.GL_POINTS, 0, 1);
        }
    }

    private void drawGarland3D(float[] vpMat, float topY, float zPos, float halfW) {
        for (int i = 0; i < GARLAND_BULBS; i++) {
            float u = i / (float) (GARLAND_BULBS - 1);
            float x = (u - 0.5f) * 2f * halfW;
            // 2 плавные праздничные дуги над комнатой
            float seg = (u * 2f) % 1f;
            float sag = 0.24f * 4f * seg * (1f - seg);
            float y = topY - sag;
            float z = zPos + (u - 0.5f) * (u - 0.5f) * 0.85f;
            garlandWire[i * 3] = x;
            garlandWire[i * 3 + 1] = y;
            garlandWire[i * 3 + 2] = z;
        }

        GLES20.glUseProgram(pPt);
        int uMvp = GLES20.glGetUniformLocation(pPt, "uMVP");
        int uCol = GLES20.glGetUniformLocation(pPt, "uColor");
        int uPs  = GLES20.glGetUniformLocation(pPt, "uPointSize");
        int uRnd = GLES20.glGetUniformLocation(pPt, "uRound");
        int aPos = GLES20.glGetAttribLocation(pPt, "aPos");
        GLES20.glUniformMatrix4fv(uMvp, 1, false, vpMat, 0);
        GLES20.glEnableVertexAttribArray(aPos);

        // Провод гирлянды
        lineBuf.clear(); lineBuf.put(garlandWire).position(0);
        GLES20.glUniform1f(uRnd, 0f);
        GLES20.glUniform4f(uCol, 0.10f, 0.18f, 0.14f, 0.85f);
        GLES20.glLineWidth(3.5f);
        GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, lineBuf);
        GLES20.glDrawArrays(GLES20.GL_LINE_STRIP, 0, GARLAND_BULBS);

        // Цветные мерцающие лампочки
        GLES20.glUniform1f(uRnd, 1f);
        for (int i = 0; i < GARLAND_BULBS; i++) {
            ptScratch[0] = garlandWire[i * 3];
            ptScratch[1] = garlandWire[i * 3 + 1] - 0.025f;
            ptScratch[2] = garlandWire[i * 3 + 2];
            float[] rgb = BULB_RGB[i % BULB_RGB.length];
            float pulse = 0.52f + 0.48f * (float) Math.sin(animT * 3.2f + i * 0.95f);

            singlePtBuf.clear(); singlePtBuf.put(ptScratch).position(0);
            GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, singlePtBuf);
            // Мягкий ореол
            GLES20.glUniform1f(uPs, 24f + 8f * pulse);
            GLES20.glUniform4f(uCol, rgb[0], rgb[1], rgb[2], 0.24f * pulse);
            GLES20.glDrawArrays(GLES20.GL_POINTS, 0, 1);
            // Яркая лампочка
            GLES20.glUniform1f(uPs, 11f + 3f * pulse);
            GLES20.glUniform4f(uCol, rgb[0], rgb[1], rgb[2], 0.78f + 0.22f * pulse);
            GLES20.glDrawArrays(GLES20.GL_POINTS, 0, 1);
        }
    }

    private void drawSnow3D(float[] vpMat, boolean isMr) {
        if (snowBuf == null) return;
        GLES20.glUseProgram(pPt);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pPt, "uMVP"), 1, false, vpMat, 0);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pPt, "uRound"), 1f);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pPt, "uPointSize"), isMr ? 8.5f : 10.5f);
        GLES20.glUniform4f(GLES20.glGetUniformLocation(pPt, "uColor"), 0.96f, 0.99f, 1.0f, isMr ? 0.72f : 0.88f);
        int aPos = GLES20.glGetAttribLocation(pPt, "aPos");
        GLES20.glEnableVertexAttribArray(aPos);
        snowBuf.position(0);
        GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, snowBuf);
        GLES20.glDrawArrays(GLES20.GL_POINTS, 0, SNOW_COUNT);
    }

    private void drawLitMesh(float[] vpMat, FloatBuffer buf, int vertCount,
                             float x, float y, float z, float sx, float sy, float sz,
                             float r, float g, float b, float a) {
        Matrix.setIdentityM(modelMat, 0);
        Matrix.translateM(modelMat, 0, x, y, z);
        Matrix.scaleM(modelMat, 0, sx, sy, sz);
        Matrix.multiplyMM(mvpMat, 0, vpMat, 0, modelMat, 0);

        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pLit, "uMVP"), 1, false, mvpMat, 0);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pLit, "uModel"), 1, false, modelMat, 0);
        GLES20.glUniform4f(GLES20.glGetUniformLocation(pLit, "uColor"), r, g, b, a);
        int aPos = GLES20.glGetAttribLocation(pLit, "aPos");
        int aNrm = GLES20.glGetAttribLocation(pLit, "aNorm");
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glEnableVertexAttribArray(aNrm);
        buf.position(0);
        GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 6 * 4, buf);
        buf.position(3);
        GLES20.glVertexAttribPointer(aNrm, 3, GLES20.GL_FLOAT, false, 6 * 4, buf);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, vertCount);
        GLES20.glDisableVertexAttribArray(aNrm);
    }

    /** Рисует пушистый сугроб вдоль верхнего края прямоугольной VR-кнопки на 2D-текстуре. */
    static void drawSnowCapOnRect(Canvas c, RectF r, float height, int seed) {
        if (r == null || r.width() < 20f) return;
        float x0 = r.left + 6f, x1 = r.right - 6f, w = x1 - x0, y0 = r.top + 1f;
        Path p = new Path();
        float b1 = ((seed & 1) == 0 ? 1.15f : 0.90f) * height;
        float b2 = ((seed & 2) == 0 ? 0.92f : 1.22f) * height;
        p.moveTo(x0, y0 + height * 0.45f);
        p.cubicTo(x0 + w * 0.22f, y0 - b1 * 0.65f, x0 + w * 0.42f, y0 - b1 * 0.25f, x0 + w * 0.55f, y0 - b2 * 0.45f);
        p.cubicTo(x0 + w * 0.74f, y0 - b2 * 0.72f, x0 + w * 0.90f, y0 - b1 * 0.25f, x1, y0 + height * 0.45f);
        p.cubicTo(x0 + w * 0.80f, y0 + height * 1.05f, x0 + w * 0.62f, y0 + height * 0.60f, x0 + w * 0.46f, y0 + height * 0.95f);
        p.cubicTo(x0 + w * 0.28f, y0 + height * 1.15f, x0 + w * 0.14f, y0 + height * 0.55f, x0, y0 + height * 0.45f);
        p.close();

        Paint sp = new Paint(Paint.ANTI_ALIAS_FLAG);
        sp.setColor(0x99A9DCFF);
        c.save(); c.translate(0f, height * 0.22f); c.drawPath(p, sp); c.restore();
        sp.setColor(0xF6F8FCFF);
        c.drawPath(p, sp);
    }

    /** Рисует аккуратный сугроб на круглой VR-кнопке (Универсальный бар / Модальные кнопки). */
    static void drawSnowCapOnCircle(Canvas c, float cx, float cy, float rad, float height) {
        RectF r = new RectF(cx - rad * 0.76f, cy - rad - height * 0.15f, cx + rad * 0.76f, cy - rad + height);
        drawSnowCapOnRect(c, r, height, (int) cx);
    }

    /** Рисует декоративную мини-гирлянду вдоль верхнего края VR-панели или модальной карточки. */
    static void drawMiniGarland(Canvas c, float x0, float x1, float y0, float sag, int bulbs) {
        if (bulbs < 2) return;
        Path p = new Path();
        float w = x1 - x0;
        p.moveTo(x0, y0);
        p.quadTo((x0 + x1) * 0.5f, y0 + sag * 2f, x1, y0);
        Paint wp = new Paint(Paint.ANTI_ALIAS_FLAG);
        wp.setStyle(Paint.Style.STROKE);
        wp.setStrokeWidth(3f);
        wp.setColor(0xCC1E342A);
        c.drawPath(p, wp);

        Paint bp = new Paint(Paint.ANTI_ALIAS_FLAG);
        for (int i = 0; i < bulbs; i++) {
            float u = (i + 0.5f) / bulbs;
            float x = x0 + u * w;
            float y = y0 + 4f * sag * u * (1f - u);
            int rgb = BULB_ARGB[i % BULB_ARGB.length] & 0x00FFFFFF;
            bp.setColor(0x48000000 | rgb);
            c.drawCircle(x, y + 6f, 11f, bp);
            bp.setColor(0xFF000000 | rgb);
            c.drawCircle(x, y + 6f, 5.5f, bp);
            bp.setColor(0xCCFFFFFF);
            c.drawCircle(x - 1.5f, y + 4.5f, 1.8f, bp);
        }
    }

    private static FloatBuffer buildCone(int segs) {
        float[] v = new float[segs * 3 * 6];
        int p = 0;
        for (int i = 0; i < segs; i++) {
            double a0 = 2.0 * Math.PI * i / segs;
            double a1 = 2.0 * Math.PI * (i + 1) / segs;
            double am = (a0 + a1) * 0.5;
            float x0 = (float) Math.cos(a0), z0 = (float) Math.sin(a0);
            float x1 = (float) Math.cos(a1), z1 = (float) Math.sin(a1);
            float nx = (float) Math.cos(am) * 0.85f, ny = 0.52f, nz = (float) Math.sin(am) * 0.85f;
            // Apex (0,1,0), base1, base0
            v[p++]=0;  v[p++]=1; v[p++]=0;  v[p++]=nx; v[p++]=ny; v[p++]=nz;
            v[p++]=x1; v[p++]=0; v[p++]=z1; v[p++]=x1*0.85f; v[p++]=ny; v[p++]=z1*0.85f;
            v[p++]=x0; v[p++]=0; v[p++]=z0; v[p++]=x0*0.85f; v[p++]=ny; v[p++]=z0*0.85f;
        }
        return alloc(v);
    }

    private static FloatBuffer buildCylinder(int segs) {
        float[] v = new float[segs * 6 * 6];
        int p = 0;
        for (int i = 0; i < segs; i++) {
            double a0 = 2.0 * Math.PI * i / segs;
            double a1 = 2.0 * Math.PI * (i + 1) / segs;
            float x0 = (float) Math.cos(a0), z0 = (float) Math.sin(a0);
            float x1 = (float) Math.cos(a1), z1 = (float) Math.sin(a1);
            v[p++]=x0; v[p++]=0; v[p++]=z0; v[p++]=x0; v[p++]=0; v[p++]=z0;
            v[p++]=x1; v[p++]=0; v[p++]=z1; v[p++]=x1; v[p++]=0; v[p++]=z1;
            v[p++]=x1; v[p++]=1; v[p++]=z1; v[p++]=x1; v[p++]=0; v[p++]=z1;
            v[p++]=x0; v[p++]=0; v[p++]=z0; v[p++]=x0; v[p++]=0; v[p++]=z0;
            v[p++]=x1; v[p++]=1; v[p++]=z1; v[p++]=x1; v[p++]=0; v[p++]=z1;
            v[p++]=x0; v[p++]=1; v[p++]=z0; v[p++]=x0; v[p++]=0; v[p++]=z0;
        }
        return alloc(v);
    }

    private static FloatBuffer buildOctahedron() {
        float[][] pts = {{0,1,0}, {0,-1,0}, {1,0,0}, {-1,0,0}, {0,0,1}, {0,0,-1}};
        int[][] tris = {
                {0,4,2},{0,2,5},{0,5,3},{0,3,4},
                {1,2,4},{1,5,2},{1,3,5},{1,4,3}
        };
        float[] v = new float[tris.length * 3 * 6];
        int p = 0;
        for (int[] t : tris) {
            float[] a = pts[t[0]], b = pts[t[1]], c = pts[t[2]];
            float nx = (a[0]+b[0]+c[0])/3f, ny = (a[1]+b[1]+c[1])/3f, nz = (a[2]+b[2]+c[2])/3f;
            float inv = 1f / Math.max(0.01f, (float) Math.sqrt(nx*nx+ny*ny+nz*nz));
            nx*=inv; ny*=inv; nz*=inv;
            for (int k = 0; k < 3; k++) {
                float[] pt = pts[t[k]];
                v[p++]=pt[0]; v[p++]=pt[1]; v[p++]=pt[2]; v[p++]=nx; v[p++]=ny; v[p++]=nz;
            }
        }
        return alloc(v);
    }

    private static FloatBuffer alloc(float[] a) {
        FloatBuffer fb = ByteBuffer.allocateDirect(a.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        fb.put(a).position(0);
        return fb;
    }

    private static int link(String vs, String fs) {
        int v = GLES20.glCreateShader(GLES20.GL_VERTEX_SHADER);
        GLES20.glShaderSource(v, vs); GLES20.glCompileShader(v);
        int f = GLES20.glCreateShader(GLES20.GL_FRAGMENT_SHADER);
        GLES20.glShaderSource(f, fs); GLES20.glCompileShader(f);
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, v); GLES20.glAttachShader(p, f); GLES20.glLinkProgram(p);
        return p;
    }

    void release() {
        if (pLit != 0) { GLES20.glDeleteProgram(pLit); pLit = 0; }
        if (pPt != 0) { GLES20.glDeleteProgram(pPt); pPt = 0; }
    }
}
