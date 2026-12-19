package com.cardboardsbs;

import android.graphics.Bitmap;
import android.os.SystemClock;

/**
 * Улучшенное 6DOF-позиционирование 3D-контроллера по камере (v3.4):
 * - 3D One-Euro фильтр (X, Y, Z) для обоих режимов: никакой дрожи в покое + мгновенный отклик при взмахе.
 * - Защита от поворота головы (global motion rejection): если в кадре сместился весь фон (>44%),
 *   оптический трекер не «улетает» к стене.
 * - Плавное удержание позиции на 550 мс в режиме «Рука + джойстик», если кисть на мгновение выпала из кадра.
 */
final class ControllerCameraTracker {

    private static final class OneEuro1D {
        float x, dx; boolean init;
        void reset() { init = false; dx = 0f; }
        float filter(float val, float dt, float minCut, float beta) {
            if (!init) { x = val; dx = 0f; init = true; return x; }
            float sDt = Math.max(0.004f, Math.min(0.12f, dt));
            float rawDx = (val - x) / sDt;
            dx += (rawDx - dx) * alphaFor(1.2f, sDt);
            x += (val - x) * alphaFor(minCut + beta * Math.abs(dx), sDt);
            return x;
        }
        private static float alphaFor(float cut, float dt) {
            float tau = 1f / (float) (2.0 * Math.PI * Math.max(0.05f, cut));
            return 1f / (1f + tau / dt);
        }
    }

    private static final int W = 56, H = 42;
    private final byte[] prevLuma = new byte[W * H];
    private final byte[] currLuma = new byte[W * H];
    private boolean hasPrev = false;
    private int[] pxBuf = new int[0];

    private final Object lock = new Object();
    private boolean visible = false;
    private float camX = 0.16f, camY = -0.17f, camZ = -0.34f;
    private float smoothNx = 0.62f, smoothNy = 0.65f;
    private boolean smoothInit = false;
    private long lastSeenMs = 0L;
    private long lastOptMs = 0L;

    // 3D One-Euro фильтры для оптического режима и режима «Рука + джойстик»
    private final OneEuro1D optFx = new OneEuro1D(), optFy = new OneEuro1D(), optFz = new OneEuro1D();
    private final OneEuro1D handFx = new OneEuro1D(), handFy = new OneEuro1D(), handFz = new OneEuro1D();
    private float lastHandX = 0.16f, lastHandY = -0.17f, lastHandZ = -0.34f;
    private long lastHandSeenMs = 0L;
    private long lastHandEvalMs = 0L;

    void reset() {
        synchronized (lock) {
            hasPrev = false; visible = false; smoothInit = false; lastSeenMs = 0L; lastOptMs = 0L;
            optFx.reset(); optFy.reset(); optFz.reset();
            handFx.reset(); handFy.reset(); handFz.reset();
            lastHandSeenMs = 0L; lastHandEvalMs = 0L;
        }
    }

    void processOpticalFrame(Bitmap bmp, int visualType, float tanX, float tanY, boolean leftHand) {
        if (bmp == null || bmp.isRecycled()) return;
        int bw = bmp.getWidth(), bh = bmp.getHeight();
        if (bw < 32 || bh < 24) return;
        if (pxBuf.length != bw * bh) pxBuf = new int[bw * bh];
        bmp.getPixels(pxBuf, 0, bw, 0, 0, bw, bh);

        boolean preferRed = (visualType == SpatialWindowState.CTRL_VISUAL_JOYCON);
        boolean preferLight = (visualType == SpatialWindowState.CTRL_VISUAL_DAYDREAM);
        float sumX = 0f, sumY = 0f, sumW = 0f;
        int hitCells = 0, movingCells = 0;

        for (int y = 0; y < H; y++) {
            int row = ((y * bh) / H) * bw;
            int dst = y * W;
            for (int x = 0; x < W; x++) {
                int c = pxBuf[row + (x * bw) / W];
                int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
                int luma = (77 * r + 150 * g + 29 * b) >> 8;
                int idx = dst + x;
                currLuma[idx] = (byte) luma;
                if (!hasPrev) continue;
                int diff = Math.abs(luma - (prevLuma[idx] & 0xFF));
                if (diff > 22) movingCells++;

                float w = 0f;
                if (preferRed) {
                    if (r > 125 && (r - g) > 46 && (r - b) > 40) w = 2.8f + diff * 0.05f;
                } else if (diff > 20) {
                    float nx = x / (float) W, ny = y / (float) H;
                    float sideBias = leftHand ? (nx < 0.72f ? 1.25f : 0.35f) : (nx > 0.28f ? 1.25f : 0.35f);
                    float lowerBias = ny > 0.20f ? 1.25f : 0.55f;
                    float toneBias = preferLight ? (luma > 132 ? 1.35f : 0.78f) : (luma < 115 ? 1.30f : 0.82f);
                    float prox = smoothInit
                            ? Math.max(0.18f, 1.55f - (float) Math.hypot(nx - smoothNx, ny - smoothNy) * 3.2f)
                            : 1.0f;
                    w = (diff - 18) * 0.05f * sideBias * lowerBias * toneBias * prox;
                }
                if (w > 0.1f) {
                    sumX += (x + 0.5f) / W * w;
                    sumY += (y + 0.5f) / H * w;
                    sumW += w;
                    hitCells++;
                }
            }
        }
        System.arraycopy(currLuma, 0, prevLuma, 0, W * H);
        hasPrev = true;

        long now = SystemClock.uptimeMillis();
        // Если движется почти весь кадр (резкий поворот головы) и это не красный Joy-Con — игнорируем кадр
        if (!preferRed && movingCells > (W * H * 44) / 100) {
            return;
        }

        if (hitCells >= 9 && sumW > 3.8f) {
            float nx = clamp(sumX / sumW, 0.07f, 0.93f);
            float ny = clamp(sumY / sumW, 0.12f, 0.92f);
            float depth = clamp(0.46f - (hitCells / (float) (W * H)) * 0.90f, 0.22f, 0.56f);
            float rawX = clamp((nx - 0.5f) * 2f * Math.min(1.1f, tanX) * depth, -0.45f, 0.45f);
            float rawY = clamp((0.5f - ny) * 2f * Math.min(0.88f, tanY) * depth, -0.42f, 0.32f);
            float rawZ = -depth;

            synchronized (lock) {
                float dt = lastOptMs == 0L ? 0.033f : Math.max(0.01f, Math.min(0.12f, (now - lastOptMs) * 0.001f));
                lastOptMs = now;
                smoothNx = smoothInit ? (smoothNx + (nx - smoothNx) * 0.35f) : nx;
                smoothNy = smoothInit ? (smoothNy + (ny - smoothNy) * 0.35f) : ny;
                smoothInit = true;
                camX = optFx.filter(rawX, dt, 1.8f, 1.4f);
                camY = optFy.filter(rawY, dt, 1.8f, 1.4f);
                camZ = optFz.filter(rawZ, dt, 1.2f, 0.7f);
                visible = true;
                lastSeenMs = now;
            }
        } else {
            synchronized (lock) {
                if (visible && now - lastSeenMs > 950L) {
                    visible = false;
                    optFx.reset(); optFy.reset(); optFz.reset();
                }
            }
        }
    }

    boolean getCameraPosition(int trackMode, HandTracker.Snapshot handSnap,
                              float tanX, float tanY, boolean leftHand, float[] out3) {
        long now = SystemClock.uptimeMillis();
        if (trackMode == Prefs.CTRL_TRACK_HAND_HOLD) {
            HandTracker.HandData best = null;
            if (handSnap != null) {
                for (int i = 0; i < 2; i++) {
                    HandTracker.HandData hd = handSnap.hands[i];
                    if (!hd.visible) continue;
                    if (best == null) { best = hd; continue; }
                    if (leftHand && hd.aimX < best.aimX) best = hd;
                    else if (!leftHand && hd.aimX > best.aimX) best = hd;
                }
            }
            synchronized (lock) {
                if (best != null) {
                    float px = (best.lm[0] + best.lm[9 * 3]) * 0.5f;
                    float py = (best.lm[1] + best.lm[9 * 3 + 1]) * 0.5f;
                    float avgTan = (tanX + tanY) * 0.5f;
                    float z = clamp(0.052f / Math.max(0.045f, best.palmScale * avgTan), 0.22f, 0.62f);
                    float rawX = clamp((px - 0.5f) * 2f * tanX * z, -0.55f, 0.55f);
                    float rawY = clamp((0.5f - py) * 2f * tanY * z, -0.48f, 0.38f);
                    float rawZ = -z;

                    float dt = lastHandEvalMs == 0L ? 0.016f : Math.max(0.006f, Math.min(0.08f, (now - lastHandEvalMs) * 0.001f));
                    lastHandEvalMs = now;
                    lastHandX = handFx.filter(rawX, dt, 2.2f, 1.8f);
                    lastHandY = handFy.filter(rawY, dt, 2.2f, 1.8f);
                    lastHandZ = handFz.filter(rawZ, dt, 1.4f, 0.8f);
                    lastHandSeenMs = now;
                    out3[0] = lastHandX; out3[1] = lastHandY; out3[2] = lastHandZ;
                    return true;
                }
                // Плавное удержание позиции на 550 мс, если кисть на мгновение выпала из кадра
                if (lastHandSeenMs > 0L && now - lastHandSeenMs < 550L) {
                    out3[0] = lastHandX; out3[1] = lastHandY; out3[2] = lastHandZ;
                    return true;
                }
                handFx.reset(); handFy.reset(); handFz.reset();
                return false;
            }
        }
        if (trackMode == Prefs.CTRL_TRACK_CAM_OBJ) {
            synchronized (lock) {
                if (!visible) return false;
                out3[0] = camX; out3[1] = camY; out3[2] = camZ;
                return true;
            }
        }
        return false;
    }

    private static float clamp(float v, float lo, float hi) { return v < lo ? lo : (v > hi ? hi : v); }
}
