package com.cardboardsbs;

import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.opengl.Matrix;
import android.view.Surface;

/**
 * Одно независимое парящее 3D-окно внутри VR-оболочки:
 * - Либо встроенный лаунчер «Android-приложения» (isLauncher = true),
 * - Либо реальное Android-приложение на собственном VirtualDisplay + OES SurfaceTexture.
 * Имеет собственную 3D-позицию, размер, сворачивание в док и нижнюю панель (заголовок, назад, перенос, размер, свернуть, закрыть).
 */
final class ShellWindow {

    static final int KIND_APP = 0, KIND_LAUNCHER = 1, KIND_MEDIA = 2, KIND_SETTINGS = 3;
    static final int CHROME_NONE = -1;
    static final int CHROME_BACK = 0;    // ◁ Назад
    static final int CHROME_MOVE = 1;    // ··· Перенос
    static final int CHROME_SIZE = 2;    // [ ] Увеличить / вернуть размер
    static final int CHROME_MIN  = 3;    // — Свернуть в док
    static final int CHROME_CLOSE = 4;   // × Закрыть окно и освободить память

    static final float BEZEL = 0.028f;
    static final float CHROME_Y0 = -0.140f;
    static final float CHROME_Y1 = -0.042f;
    static final float MIN_WIDTH = 0.60f;
    static final float MAX_WIDTH = 3.20f;
    static final float MIN_DIST = 0.30f;
    static final float MAX_DIST = 3.20f;

    final int id;
    final int kind;
    final boolean isLauncher;
    final String pkg;
    final String title;
    final Bitmap icon;
    final int bufW, bufH;
    final float aspect;

    // Состояние жизненного цикла окна
    volatile boolean minimized = false;
    volatile boolean closed = false;
    volatile boolean expanded = false;
    private float savedWidth = 1.46f;

    // 3D-пространственное положение
    float anchorX, anchorY, anchorZ;
    float targetAnchorX, targetAnchorY, targetAnchorZ;
    float yaw, pitch, dist, width;
    float targetYaw, targetPitch, targetDist, targetWidth;

    final float[] center = new float[3];
    final float[] axisU = new float[3];
    final float[] axisV = new float[3];
    final float[] axisN = new float[3];
    final float[] modelMat = new float[16];

    // Интерактивное состояние наведения
    boolean hovered = false;
    boolean moveBarHovered = false;
    int hoveredCorner = -1;
    int hoveredChromeBtn = CHROME_NONE;

    // Ресурсы реального Android-приложения (только при !isLauncher)
    int oesTexId = 0;
    SurfaceTexture st;
    Surface surface;
    final float[] texMat = new float[16];
    volatile boolean newFrame = false;
    VirtualDisplayHelper vd;
    volatile int displayId = -1;

    // Кэш текстуры нижней плашки окна (перерисовывается только при смене наведения/фокуса)
    int chromeTexId = 0;
    String lastChromeKey = "";

    ShellWindow(int id, boolean isLauncher, String pkg, String title, Bitmap icon,
                int bufW, int bufH, float initWidth, float initDist, float initYaw, float initPitch) {
        this(id, isLauncher ? KIND_LAUNCHER : KIND_APP, pkg, title, icon, bufW, bufH, initWidth, initDist, initYaw, initPitch);
    }
    ShellWindow(int id, int kind, String pkg, String title, Bitmap icon,
                int bufW, int bufH, float initWidth, float initDist, float initYaw, float initPitch) {
        this.id = id;
        this.kind = kind;
        this.isLauncher = (kind == KIND_LAUNCHER);
        this.pkg = pkg == null ? "" : pkg;
        this.title = title == null ? "" : title;
        this.icon = icon;
        this.bufW = Math.max(320, bufW);
        this.bufH = Math.max(240, bufH);
        this.aspect = Math.max(0.5f, Math.min(2.4f, this.bufW / (float) this.bufH));
        this.width = this.targetWidth = this.savedWidth = clamp(initWidth, MIN_WIDTH, MAX_WIDTH);
        this.dist = this.targetDist = clamp(initDist, MIN_DIST, MAX_DIST);
        this.yaw = this.targetYaw = initYaw;
        this.pitch = this.targetPitch = clamp(initPitch, -0.55f, 0.55f);
        Matrix.setIdentityM(texMat, 0);
        rebuildBasis();
    }

    float height() { return width / aspect; }
    float halfW() { return width * 0.5f; }
    float halfH() { return height() * 0.5f; }
    float chromeHalfW() { return Math.min(Math.max(0.46f, halfW() * 0.86f), 0.78f); }

    void toggleExpand() {
        if (!expanded) {
            savedWidth = targetWidth;
            targetWidth = clamp(Math.max(2.15f, targetWidth * 1.45f), MIN_WIDTH, MAX_WIDTH);
            expanded = true;
        } else {
            targetWidth = clamp(savedWidth, MIN_WIDTH, MAX_WIDTH);
            expanded = false;
        }
    }

    void stepSize(float delta) {
        targetWidth = clamp(targetWidth + delta, MIN_WIDTH, MAX_WIDTH);
    }

    void stepDist(float delta) {
        targetDist = clamp(targetDist + delta, MIN_DIST, MAX_DIST);
    }

    void reanchorAroundHead(float hx, float hy, float hz) {
        float vx = center[0] - hx;
        float vy = center[1] - hy;
        float vz = center[2] - hz;
        float d = (float) Math.sqrt(vx * vx + vy * vy + vz * vz);
        if (d < 0.30f) d = 0.30f;
        float ny = (float) Math.atan2(vx, -vz);
        float np = (float) Math.asin(clamp(vy / d, -0.95f, 0.95f));
        anchorX = targetAnchorX = hx;
        anchorY = targetAnchorY = hy;
        anchorZ = targetAnchorZ = hz;
        yaw = targetYaw = ny;
        pitch = targetPitch = np;
        dist = targetDist = clamp(d, MIN_DIST, MAX_DIST);
        rebuildBasis();
    }

    void updateTransform(float dt) {
        float k = 1f - (float) Math.exp(-13.0 * dt);
        anchorX += (targetAnchorX - anchorX) * k;
        anchorY += (targetAnchorY - anchorY) * k;
        anchorZ += (targetAnchorZ - anchorZ) * k;
        yaw += wrapAngle(targetYaw - yaw) * k;
        pitch += (targetPitch - pitch) * k;
        dist += (targetDist - dist) * k;
        width += (targetWidth - width) * k;
        rebuildBasis();
    }

    void rebuildBasis() {
        float sy = (float) Math.sin(yaw), cy = (float) Math.cos(yaw);
        float sp = (float) Math.sin(pitch), cp = (float) Math.cos(pitch);
        float dx = sy * cp, dy = sp, dz = -cy * cp;

        center[0] = anchorX + dx * dist;
        center[1] = anchorY + dy * dist;
        center[2] = anchorZ + dz * dist;

        axisN[0] = -dx; axisN[1] = -dy; axisN[2] = -dz;
        axisU[0] = cy; axisU[1] = 0f; axisU[2] = sy;
        axisV[0] = -sp * sy; axisV[1] = cp; axisV[2] = sp * cy;

        modelMat[0]  = axisU[0]; modelMat[1]  = axisU[1]; modelMat[2]  = axisU[2]; modelMat[3]  = 0f;
        modelMat[4]  = axisV[0]; modelMat[5]  = axisV[1]; modelMat[6]  = axisV[2]; modelMat[7]  = 0f;
        modelMat[8]  = axisN[0]; modelMat[9]  = axisN[1]; modelMat[10] = axisN[2]; modelMat[11] = 0f;
        modelMat[12] = center[0]; modelMat[13] = center[1]; modelMat[14] = center[2]; modelMat[15] = 1f;
    }

    /**
     * Пересечение луча (origin, dir) с плоскостью окна в пределах его прямоугольника + рамки + нижней плашки.
     * Возвращает t (>0) при попадании или -1f при промахе; заполняет outLocal[2] и outWorld[3].
     */
    float intersectBounds(float ox, float oy, float oz, float rx, float ry, float rz,
                          float[] outLocal, float[] outWorld) {
        float denom = rx * axisN[0] + ry * axisN[1] + rz * axisN[2];
        if (denom >= -0.10f) return -1f;
        float num = (center[0] - ox) * axisN[0] + (center[1] - oy) * axisN[1] + (center[2] - oz) * axisN[2];
        float t = num / denom;
        if (t <= 0.12f || t >= 9.0f) return -1f;
        float px = ox + rx * t, py = oy + ry * t, pz = oz + rz * t;
        float dx = px - center[0], dy = py - center[1], dz = pz - center[2];
        float mx = dx * axisU[0] + dy * axisU[1] + dz * axisU[2];
        float my = dx * axisV[0] + dy * axisV[1] + dz * axisV[2];

        float hw = halfW(), hh = halfH();
        float maxW = Math.max(hw + 0.14f, chromeHalfW() + 0.08f);
        if (Math.abs(mx) > maxW) return -1f;
        if (my > hh + 0.15f || my < -hh + CHROME_Y0 - 0.045f) return -1f;

        outLocal[0] = mx;
        outLocal[1] = my;
        outWorld[0] = px;
        outWorld[1] = py;
        outWorld[2] = pz;
        return t;
    }

    /** Безусловное пересечение с бесконечной плоскостью окна (используется во время активного drag/resize). */
    boolean intersectPlane(float ox, float oy, float oz, float rx, float ry, float rz,
                           float[] outLocal, float[] outWorld) {
        float denom = rx * axisN[0] + ry * axisN[1] + rz * axisN[2];
        if (denom >= -0.10f) return false;
        float num = (center[0] - ox) * axisN[0] + (center[1] - oy) * axisN[1] + (center[2] - oz) * axisN[2];
        float t = num / denom;
        if (t <= 0.12f || t >= 9.0f) return false;
        float px = ox + rx * t, py = oy + ry * t, pz = oz + rz * t;
        float dx = px - center[0], dy = py - center[1], dz = pz - center[2];
        outLocal[0] = dx * axisU[0] + dy * axisU[1] + dz * axisU[2];
        outLocal[1] = dx * axisV[0] + dy * axisV[1] + dz * axisV[2];
        outWorld[0] = px; outWorld[1] = py; outWorld[2] = pz;
        return true;
    }

    int hitCorner(float mx, float my) {
        float hw = halfW(), hh = halfH();
        float r = 0.14f;
        float cx = hw + 0.02f, cy = hh + 0.02f;
        if (Math.hypot(mx + cx, my - cy) < r) return 0;
        if (Math.hypot(mx - cx, my - cy) < r) return 1;
        if (Math.hypot(mx + cx, my + cy) < r) return 2;
        if (Math.hypot(mx - cx, my + cy) < r) return 3;
        return -1;
    }

    /** Кнопки нижней плашки под окном (как на фото: заголовок слева, кнопки справа: ◁, ···, [ ], —, ×). */
    int hitChromeBtn(float mx, float my) {
        float hh = halfH();
        float cw = chromeHalfW();
        if (Math.abs(mx) > cw + 0.03f || my < -hh + CHROME_Y0 - 0.025f || my > -hh + CHROME_Y1 + 0.025f) {
            return CHROME_NONE;
        }
        // Нормализованная координата u в [0..1] по ширине плашки
        float u = (mx + cw) / (cw * 2f);
        if (u < 0.44f) return CHROME_MOVE; // Левая часть (название окна) тоже удобно таскает окно!
        if (u < 0.56f) return (kind != KIND_APP) ? CHROME_MOVE : CHROME_BACK;
        if (u < 0.67f) return CHROME_MOVE;
        if (u < 0.78f) return CHROME_SIZE;
        if (u < 0.89f) return CHROME_MIN;
        return CHROME_CLOSE;
    }

    boolean hitTopRim(float mx, float my) {
        float hw = halfW(), hh = halfH();
        return Math.abs(mx) <= hw * 0.85f && my >= hh + 0.002f && my <= hh + 0.14f;
    }

    static float wrapAngle(float a) {
        while (a > Math.PI) a -= (float) (2.0 * Math.PI);
        while (a < -Math.PI) a += (float) (2.0 * Math.PI);
        return a;
    }

    static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
