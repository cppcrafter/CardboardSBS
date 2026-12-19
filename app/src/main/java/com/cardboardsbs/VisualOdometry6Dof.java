package com.cardboardsbs;

import android.graphics.Bitmap;
import java.util.Arrays;

/**
 * Улучшенная визуальная одометрия 6DOF (v3.4):
 * - Сетка 80×45 и 24 опорные точки (6×4) с субпиксельным уточнением (~0.12 px).
 * - Фильтр уникальности (secondSad - bestSad) отсекает однотипные обои/жалюзи и убирает резкие скачки.
 * - Корректное разделение осей: сначала медиана сдвига X/Y (medU, medV), затем вычитание X/Y перед оценкой глубины Z!
 * - Ключевой кадр (keyframe) в покое: пока голова почти не движется, дрейф практически равен нулю.
 */
final class VisualOdometry6Dof {

    private static final int W = 80, H = 45;
    private static final int PATCH_R = 2;    // патч 5x5
    private static final int SEARCH_R = 5;   // окно поиска +-5 px
    private static final int MAX_PTS = 24;   // сетка 6x4

    private final byte[] prevGray = new byte[W * H];
    private final byte[] currGray = new byte[W * H];
    private final float[] prevR = new float[9];
    private boolean hasPrev = false;
    private int keyframeAge = 0;

    private int[] pxBuf = new int[0];
    private final float[] duArr = new float[MAX_PTS];
    private final float[] dvArr = new float[MAX_PTS];
    private final float[] ptU = new float[MAX_PTS];
    private final float[] ptV = new float[MAX_PTS];
    private final float[] dzArr = new float[MAX_PTS];
    private final float[] sortBuf = new float[MAX_PTS];

    private volatile int lastTrackedPts = 0;

    int getLastTrackedPts() { return lastTrackedPts; }

    void reset() {
        hasPrev = false;
        keyframeAge = 0;
        lastTrackedPts = 0;
    }

    void process(Bitmap bmp, float[] rCurr, float fovTanX, float fovTanY,
                 HandTracker.Snapshot hands, SpatialHeadTracker head) {
        if (bmp == null || bmp.isRecycled() || head == null || !head.isSixDofEnabled()) {
            hasPrev = false;
            return;
        }
        int bw = bmp.getWidth(), bh = bmp.getHeight();
        if (bw < 32 || bh < 24) return;
        if (pxBuf.length != bw * bh) pxBuf = new int[bw * bh];
        bmp.getPixels(pxBuf, 0, bw, 0, 0, bw, bh);

        for (int y = 0; y < H; y++) {
            int sy = (y * bh) / H;
            int row = sy * bw;
            int dst = y * W;
            for (int x = 0; x < W; x++) {
                int sx = (x * bw) / W;
                int c = pxBuf[row + sx];
                int r = (c >> 16) & 0xFF;
                int g = (c >> 8) & 0xFF;
                int b = c & 0xFF;
                currGray[dst + x] = (byte) ((77 * r + 150 * g + 29 * b) >> 8);
            }
        }

        if (!hasPrev) {
            System.arraycopy(currGray, 0, prevGray, 0, W * H);
            System.arraycopy(rCurr, 0, prevR, 0, 9);
            hasPrev = true;
            keyframeAge = 0;
            return;
        }

        // Относительный поворот R_rel = R_curr^T * R_prev
        float m00 = rCurr[0] * prevR[0] + rCurr[3] * prevR[3] + rCurr[6] * prevR[6];
        float m01 = rCurr[0] * prevR[1] + rCurr[3] * prevR[4] + rCurr[6] * prevR[7];
        float m02 = rCurr[0] * prevR[2] + rCurr[3] * prevR[5] + rCurr[6] * prevR[8];
        float m10 = rCurr[1] * prevR[0] + rCurr[4] * prevR[3] + rCurr[7] * prevR[6];
        float m11 = rCurr[1] * prevR[1] + rCurr[4] * prevR[4] + rCurr[7] * prevR[7];
        float m12 = rCurr[1] * prevR[2] + rCurr[4] * prevR[5] + rCurr[7] * prevR[8];
        float m20 = rCurr[2] * prevR[0] + rCurr[5] * prevR[3] + rCurr[8] * prevR[6];
        float m21 = rCurr[2] * prevR[1] + rCurr[5] * prevR[4] + rCurr[8] * prevR[7];
        float m22 = rCurr[2] * prevR[2] + rCurr[5] * prevR[5] + rCurr[8] * prevR[8];

        // Если поворот от ключевого кадра слишком большой (>14°), обновляем ключевой кадр
        float trace = m00 + m11 + m22;
        if (trace < 2.94f) {
            System.arraycopy(currGray, 0, prevGray, 0, W * H);
            System.arraycopy(rCurr, 0, prevR, 0, 9);
            keyframeAge = 0;
            return;
        }

        float halfW = W * 0.5f;
        float halfH = H * 0.5f;
        float fx = halfW / Math.max(0.25f, fovTanX);
        float fy = halfH / Math.max(0.25f, fovTanY);

        int good = 0;
        for (int gy = 0; gy < 4; gy++) {
            int py = 8 + gy * 9; // 8, 17, 26, 35
            for (int gx = 0; gx < 6; gx++) {
                int px = 10 + gx * 12; // 10, 22, 34, 46, 58, 70
                if (isNearHand(px / (float) W, py / (float) H, hands)) continue;
                int contrast = patchContrast(prevGray, px, py);
                if (contrast < 15) continue;

                float rx = (px - halfW) / fx;
                float ry = (halfH - py) / fy;
                float rz = -1f;
                float nx = m00 * rx + m01 * ry + m02 * rz;
                float ny = m10 * rx + m11 * ry + m12 * rz;
                float nz = m20 * rx + m21 * ry + m22 * rz;
                if (nz >= -0.25f) continue;

                float predU = halfW + (nx / (-nz)) * fx;
                float predV = halfH - (ny / (-nz)) * fy;
                int baseU = Math.round(predU);
                int baseV = Math.round(predV);
                if (baseU < SEARCH_R + PATCH_R || baseU >= W - SEARCH_R - PATCH_R
                        || baseV < SEARCH_R + PATCH_R || baseV >= H - SEARCH_R - PATCH_R) continue;

                int bestSad = Integer.MAX_VALUE;
                int farBestSad = Integer.MAX_VALUE;
                int bestDx = 0, bestDy = 0;
                for (int dy = -SEARCH_R; dy <= SEARCH_R; dy++) {
                    for (int dx = -SEARCH_R; dx <= SEARCH_R; dx++) {
                        int sad = patchSad(prevGray, px, py, currGray, baseU + dx, baseV + dy);
                        if (sad < bestSad) {
                            bestSad = sad;
                            bestDx = dx;
                            bestDy = dy;
                        }
                    }
                }
                if (bestSad > 25 * 20) continue;

                // Проверяем уникальность совпадения (ищем лучший SAD на расстоянии >= 2 px от пика)
                for (int dy = -SEARCH_R; dy <= SEARCH_R; dy += 2) {
                    for (int dx = -SEARCH_R; dx <= SEARCH_R; dx += 2) {
                        if (Math.abs(dx - bestDx) <= 1 && Math.abs(dy - bestDy) <= 1) continue;
                        int sad = patchSad(prevGray, px, py, currGray, baseU + dx, baseV + dy);
                        if (sad < farBestSad) farBestSad = sad;
                    }
                }
                if (farBestSad - bestSad < 24) continue;

                float subX = 0f, subY = 0f;
                int mu = baseU + bestDx, mv = baseV + bestDy;
                if (mu > PATCH_R && mu < W - 1 - PATCH_R) {
                    int sL = patchSad(prevGray, px, py, currGray, mu - 1, mv);
                    int sR = patchSad(prevGray, px, py, currGray, mu + 1, mv);
                    int denom = (sL + sR - 2 * bestSad);
                    if (denom > 4) subX = clamp((sL - sR) / (2f * denom), -0.5f, 0.5f);
                }
                if (mv > PATCH_R && mv < H - 1 - PATCH_R) {
                    int sU = patchSad(prevGray, px, py, currGray, mu, mv - 1);
                    int sD = patchSad(prevGray, px, py, currGray, mu, mv + 1);
                    int denom = (sU + sD - 2 * bestSad);
                    if (denom > 4) subY = clamp((sU - sD) / (2f * denom), -0.5f, 0.5f);
                }

                float flowU = (mu + subX) - predU;
                float flowV = (mv + subY) - predV;
                if (Math.abs(flowU) > SEARCH_R || Math.abs(flowV) > SEARCH_R) continue;

                duArr[good] = flowU;
                dvArr[good] = flowV;
                ptU[good] = predU - halfW;
                ptV[good] = predV - halfH;
                good++;
            }
        }

        lastTrackedPts = good;
        keyframeAge++;

        if (good >= 5) {
            System.arraycopy(duArr, 0, sortBuf, 0, good);
            Arrays.sort(sortBuf, 0, good);
            float medU = sortBuf[good / 2];

            System.arraycopy(dvArr, 0, sortBuf, 0, good);
            Arrays.sort(sortBuf, 0, good);
            float medV = sortBuf[good / 2];

            // Теперь корректно вычитаем сдвиг X/Y перед расчётом радиального расширения Z!
            int goodZ = 0;
            for (int i = 0; i < good; i++) {
                float ru = duArr[i] - medU;
                float rv = dvArr[i] - medV;
                if (Math.abs(ru) > 2.4f || Math.abs(rv) > 2.4f) continue;
                float r2 = ptU[i] * ptU[i] + ptV[i] * ptV[i];
                if (r2 > 144f) {
                    dzArr[goodZ++] = -(ru * ptU[i] + rv * ptV[i]) / r2;
                }
            }

            float depth = 1.75f;
            float dxCam = -(medU / fx) * depth;
            float dyCam = +(medV / fy) * depth;
            float dzCam = 0f;
            if (goodZ >= 5) {
                Arrays.sort(dzArr, 0, goodZ);
                dzCam = clamp(dzArr[goodZ / 2] * depth * 0.70f, -0.055f, 0.055f);
            }

            boolean movedEnough = (Math.abs(medU) >= 0.30f || Math.abs(medV) >= 0.30f || Math.abs(dzCam) >= 0.005f);
            if (!movedEnough && keyframeAge < 12) {
                // Стоим на месте — удерживаем ключевой кадр, чтобы полностью убрать микро-дрейф!
                head.feedVisualDelta(0f, 0f, 0f, Math.min(1f, good / 12f));
                return;
            }

            if (Math.abs(medU) < 0.24f) dxCam = 0f;
            if (Math.abs(medV) < 0.24f) dyCam = 0f;
            if (Math.abs(dzCam) < 0.0045f) dzCam = 0f;

            dxCam = clamp(dxCam, -0.085f, 0.085f);
            dyCam = clamp(dyCam, -0.085f, 0.085f);

            float dxRoom = rCurr[0] * dxCam + rCurr[1] * dyCam + rCurr[2] * dzCam;
            float dyRoom = rCurr[3] * dxCam + rCurr[4] * dyCam + rCurr[5] * dzCam;
            float dzRoom = rCurr[6] * dxCam + rCurr[7] * dyCam + rCurr[8] * dzCam;
            head.feedVisualDelta(dxRoom, dyRoom, dzRoom, Math.min(1f, good / 12f));
        }

        System.arraycopy(currGray, 0, prevGray, 0, W * H);
        System.arraycopy(rCurr, 0, prevR, 0, 9);
        keyframeAge = 0;
    }

    private static boolean isNearHand(float nx, float ny, HandTracker.Snapshot snap) {
        if (snap == null || snap.count == 0) return false;
        for (int i = 0; i < 2; i++) {
            HandTracker.HandData hd = snap.hands[i];
            if (!hd.visible) continue;
            float r = Math.max(0.18f, hd.palmScale * 1.65f);
            if (Math.abs(nx - hd.aimX) < r && Math.abs(ny - hd.aimY) < r) return true;
            float wx = hd.lm[0], wy = hd.lm[1];
            if (Math.abs(nx - wx) < r && Math.abs(ny - wy) < r) return true;
        }
        return false;
    }

    private static int patchContrast(byte[] img, int cx, int cy) {
        int mn = 255, mx = 0;
        for (int dy = -PATCH_R; dy <= PATCH_R; dy++) {
            int row = (cy + dy) * W + cx;
            for (int dx = -PATCH_R; dx <= PATCH_R; dx++) {
                int v = img[row + dx] & 0xFF;
                if (v < mn) mn = v;
                if (v > mx) mx = v;
            }
        }
        return mx - mn;
    }

    private static int patchSad(byte[] a, int ax, int ay, byte[] b, int bx, int by) {
        int sum = 0;
        for (int dy = -PATCH_R; dy <= PATCH_R; dy++) {
            int ra = (ay + dy) * W + ax;
            int rb = (by + dy) * W + bx;
            for (int dx = -PATCH_R; dx <= PATCH_R; dx++) {
                int d = (a[ra + dx] & 0xFF) - (b[rb + dx] & 0xFF);
                sum += d < 0 ? -d : d;
            }
        }
        return sum;
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
