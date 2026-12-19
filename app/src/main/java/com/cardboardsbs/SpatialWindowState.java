package com.cardboardsbs;

import android.opengl.Matrix;
import android.os.SystemClock;
import android.view.MotionEvent;

/**
 * Пространственное окно уровня Meta Quest / Gear VR:
 * - 6DOF-якорь в комнате (можно подходить вплотную до 0.42 м, наклоняться, заглядывать сбоку).
 * - Жесты руками: щипок (клик/скролл/свайп), перенос + приближение/отдаление, масштабирование.
 * - Поддержка 3D-контроллеров Samsung Gear VR Controller (BLE 3DOF) и Nintendo Switch Joy-Con (IMU / стик):
 *   лазерный луч выходит прямо из кончика 3D-модели контроллера, работает клик, скролл тачпадом,
 *   перетаскивание окна, изменение размера и дистанции.
 */
final class SpatialWindowState {

    interface ActionListener {
        void onAppTouch(int action, float normX, float normY, long downTime);
        void onToggleMrRoom();
        void onRecenter();
        void onTogglePadPointer();
        void onToggleTorch();
        void onToggleRecord();
        void onBackKey();
    }

    static final int INTERACT_NONE = 0;
    static final int INTERACT_APP = 1;
    static final int INTERACT_MOVE = 2;
    static final int INTERACT_RESIZE_CORNER = 3;
    static final int INTERACT_TWO_HAND = 4;
    static final int INTERACT_TOOLBAR = 5;

    static final int BTN_NONE = -1;
    static final int BTN_MODE = 0;
    static final int BTN_CENTER = 1;
    static final int BTN_CLOSER = 2;
    static final int BTN_FARTHER = 3;
    static final int BTN_MINUS = 4;
    static final int BTN_PLUS = 5;
    static final int BTN_PAD = 6;
    static final int BTN_TORCH = 7;
    static final int BTN_REC = 8;
    static final int BTN_BACK = 9;
    static final int BTN_COUNT = 10;

    static final int CTRL_VISUAL_NONE = 0;
    static final int CTRL_VISUAL_GEARVR = 1;
    static final int CTRL_VISUAL_JOYCON = 2;
    static final int CTRL_VISUAL_DAYDREAM = 3;

    static final float MIN_DIST = 0.30f;
    static final float MAX_DIST = 3.40f;
    static final float MIN_WIDTH = 0.55f;
    static final float MAX_WIDTH = 3.60f;

    static final float BEZEL = 0.036f;
    static final float MOVE_BAR_Y0 = -0.135f;
    static final float MOVE_BAR_Y1 = -0.042f;
    static final float TOOLBAR_Y0 = -0.275f;
    static final float TOOLBAR_Y1 = -0.160f;
    static final float TOOLBAR_HALF_W = 0.74f;

    static final int SLOT_PAD = 2;

    private final float aspect;
    private final ActionListener listener;

    private float anchorX = 0f, anchorY = 0f, anchorZ = 0f;
    private float targetAnchorX = 0f, targetAnchorY = 0f, targetAnchorZ = 0f;

    float yaw = 0f;
    float pitch = 0.02f;
    float dist;
    float width;

    private float targetYaw = 0f;
    private float targetPitch = 0.02f;
    private float targetDist;
    private float targetWidth;

    final float[] center = new float[3];
    final float[] axisU = new float[3];
    final float[] axisV = new float[3];
    final float[] axisN = new float[3];
    final float[] modelMat = new float[16];

    int activeMode = INTERACT_NONE;
    int activeSlot = -1;
    int hoveredCorner = -1;
    int hoveredBtn = BTN_NONE;
    boolean moveBarHovered = false;
    boolean windowHovered = false;

    final boolean[] cursorHit = {false, false, false};
    final float[] cursorLocalX = {0f, 0f, 0f};
    final float[] cursorLocalY = {0f, 0f, 0f};
    final float[] cursorWorld = new float[9];
    final boolean[] cursorPinch = {false, false, false};
    final float[] cursorStrength = {0f, 0f, 0f};

    final float[] padRayOrigin = new float[3];
    final float[] ctrlMissEnd = new float[3];
    final float[] ctrlModelMat = new float[16];
    boolean padRayVisible = false;
    boolean ctrlModelVisible = false;
    int ctrlVisualType = CTRL_VISUAL_NONE;
    boolean ctrlTouchingPad = false;
    float ctrlTouchX = 0f, ctrlTouchY = 0f;

    private volatile boolean padPointerMode = true;
    private volatile boolean fingerPokeEnabled = true;
    private volatile boolean ctrlLeftHand = false;
    private volatile boolean extHasImu = false;
    private volatile int extVisualType = CTRL_VISUAL_NONE;
    private volatile float extYaw = 0f, extPitch = 0f, extRoll = 0f;
    private volatile boolean extPinch = false;
    private volatile boolean extTouchingPad = false;
    private volatile float extTouchX = 0f, extTouchY = 0f;
    private volatile boolean extHasCamPos = false;
    private volatile float extCamX = 0.16f, extCamY = -0.17f, extCamZ = -0.32f;
    private volatile float pendingScrollDy = 0f;

    private float padOffYaw = 0f, padOffPitch = 0f;
    private volatile float padStickX = 0f, padStickY = 0f;
    private volatile boolean padPinchKey = false;
    private volatile boolean padPinchTrig = false;
    private volatile boolean screenTouchPinch = false;
    private volatile boolean padModL = false;

    private long touchDownTime = 0L;
    private float tapAnchorLocalX = 0f, tapAnchorLocalY = 0f;
    private boolean touchDragging = false;
    private float lastTouchUx = 0.5f, lastTouchUy = 0.5f;

    private float grabStartYaw, grabStartPitch, grabStartHandYaw, grabStartHandPitch;
    private float grabStartDist, grabStartPalm;
    private float grabStartWidth, grabStartCornerDist;
    private float twoStartSep, twoStartWidth, twoStartMidYaw, twoStartMidPitch, twoStartWinYaw, twoStartWinPitch;
    private float twoStartAvgPalm, twoStartDist;
    private int pressedBtn = BTN_NONE;
    private final boolean[] prevPinch = {false, false, false};

    private long lastUpdateMs = 0L;
    private long lastHandVisibleMs = 0L;

    SpatialWindowState(float aspect, float initWidth, float initDist, ActionListener listener) {
        this.aspect = Math.max(0.5f, Math.min(2.5f, aspect));
        this.width = this.targetWidth = clamp(initWidth, MIN_WIDTH, MAX_WIDTH);
        this.dist = this.targetDist = clamp(initDist, MIN_DIST, MAX_DIST);
        this.listener = listener;
        Matrix.setIdentityM(ctrlModelMat, 0);
        rebuildBasis();
    }

    float height() { return width / aspect; }
    float halfW() { return width * 0.5f; }
    float halfH() { return height() * 0.5f; }
    float moveBarHalfW() { return Math.min(0.42f, halfW() * 0.56f); }

    void setFingerPokeEnabled(boolean on) { fingerPokeEnabled = on; }
    boolean isPadPointerMode() { return padPointerMode; }
    void setPadPointerMode(boolean on) {
        padPointerMode = on;
        if (!on) {
            padStickX = 0f; padStickY = 0f;
            padPinchKey = false; padPinchTrig = false; screenTouchPinch = false;
            extPinch = false; padModL = false;
        } else {
            padOffYaw = 0f; padOffPitch = 0f;
        }
    }

    void setControllerLeftHand(boolean left) { ctrlLeftHand = left; }

    synchronized void setExternalControllerPos(boolean hasCamPos, float cx, float cy, float cz) {
        extHasCamPos = hasCamPos; extCamX = cx; extCamY = cy; extCamZ = cz;
    }
    synchronized void setExternalControllerPose(int visualType, boolean hasLiveImu,
                                                float yaw, float pitch, float roll,
                                                boolean pinch, boolean touchingPad, float tx, float ty) {
        extVisualType = visualType;
        extHasImu = hasLiveImu;
        extYaw = yaw;
        extPitch = pitch;
        extRoll = roll;
        extPinch = pinch;
        extTouchingPad = touchingPad;
        extTouchX = tx;
        extTouchY = ty;
    }

    synchronized void queueTouchpadScroll(float dy) {
        pendingScrollDy = clamp(pendingScrollDy + dy, -0.8f, 0.8f);
    }

    synchronized void setPadStick(float x, float y) {
        padStickX = Math.abs(x) < 0.12f ? 0f : x;
        padStickY = Math.abs(y) < 0.12f ? 0f : y;
    }

    synchronized void setPadPinchButton(boolean down) { padPinchKey = down; }
    synchronized void setPadPinchTrigger(boolean down) { padPinchTrig = down; }
    synchronized void setScreenLaserTouch(boolean down) { screenTouchPinch = down; }
    synchronized void setPadModifier(boolean down) { padModL = down; }

    synchronized void cancelTransientInputs() {
        screenTouchPinch = false;
        padPinchKey = false;
        padPinchTrig = false;
        extPinch = false;
        padModL = false;
        padStickX = 0f;
        padStickY = 0f;
        pendingScrollDy = 0f;
        cancelActiveIfNeeded();
        prevPinch[0] = prevPinch[1] = prevPinch[2] = false;
    }

    synchronized void recenterTo(float hx, float hy, float hz, float lookYaw, float lookPitch) {
        recenterTo(hx, hy, hz, lookYaw, lookPitch, false);
    }

    synchronized void recenterTo(float hx, float hy, float hz, float lookYaw, float lookPitch, boolean rescueBounds) {
        cancelActiveIfNeeded();
        targetAnchorX = hx;
        targetAnchorY = hy;
        targetAnchorZ = hz;
        targetYaw = lookYaw;
        targetPitch = clamp(lookPitch, -0.55f, 0.55f);
        padOffYaw = 0f;
        padOffPitch = 0f;
        if (rescueBounds) {
            if (targetWidth > 2.10f || targetWidth < 0.75f) targetWidth = 1.48f;
            if (targetDist < 1.05f || targetDist > 2.80f) targetDist = 1.85f;
        }
    }

    synchronized void stepSize(float delta) {
        targetWidth = clamp(targetWidth + delta, MIN_WIDTH, MAX_WIDTH);
    }

    synchronized void stepDist(float delta) {
        targetDist = clamp(targetDist + delta, MIN_DIST, MAX_DIST);
    }

    private void reanchorAroundHead(float hx, float hy, float hz) {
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

    synchronized void update(float[] rCamToRoom, float[] headPos, HandTracker.Snapshot snap,
                             boolean handsEnabled, boolean hasGamepad, float visCamTanX, float visCamTanY) {
        long now = SystemClock.uptimeMillis();
        float dt = lastUpdateMs == 0L ? 0.016f : Math.max(0.004f, Math.min(0.1f, (now - lastUpdateMs) * 0.001f));
        lastUpdateMs = now;

        float hx = headPos != null ? headPos[0] : 0f;
        float hy = headPos != null ? headPos[1] : 0f;
        float hz = headPos != null ? headPos[2] : 0f;

        if (padPointerMode && padModL && (padStickX != 0f || padStickY != 0f)) {
            targetYaw += padStickX * 1.35f * dt;
            targetPitch = clamp(targetPitch - padStickY * 1.10f * dt, -0.65f, 0.65f);
        }

        float k = 1f - (float) Math.exp(-13.0 * dt);
        anchorX += (targetAnchorX - anchorX) * k;
        anchorY += (targetAnchorY - anchorY) * k;
        anchorZ += (targetAnchorZ - anchorZ) * k;
        yaw += wrapAngle(targetYaw - yaw) * k;
        pitch += (targetPitch - pitch) * k;
        dist += (targetDist - dist) * k;
        width += (targetWidth - width) * k;
        rebuildBasis();

        hoveredCorner = -1;
        hoveredBtn = BTN_NONE;
        moveBarHovered = false;
        windowHovered = false;
        for (int i = 0; i < 3; i++) {
            cursorHit[i] = false;
            cursorPinch[i] = false;
            cursorStrength[i] = 0f;
        }
        padRayVisible = false;
        ctrlModelVisible = false;
        ctrlVisualType = CTRL_VISUAL_NONE;
        ctrlTouchingPad = false;

        float[] pYaw = new float[3];
        float[] pPitch = new float[3];
        float[] pPalm = {0.18f, 0.18f, 0.18f};
        boolean[] pinch = {false, false, false};

        boolean anyHandVisible = false;
        if (handsEnabled && snap != null) {
            for (int i = 0; i < 2; i++) {
                HandTracker.HandData hd = snap.hands[i];
                if (!hd.visible) continue;
                anyHandVisible = true;
                lastHandVisibleMs = now;
                boolean pressed = hd.pinching || (fingerPokeEnabled && hd.fingerPressed);
                pPalm[i] = hd.palmScale;

                float cx = (hd.aimX - 0.5f) * 2f * visCamTanX;
                float cy = (0.5f - hd.aimY) * 2f * visCamTanY;
                float cz = -1f;
                float inv = 1f / (float) Math.sqrt(cx * cx + cy * cy + cz * cz);
                cx *= inv; cy *= inv; cz *= inv;

                float rx = rCamToRoom[0] * cx + rCamToRoom[1] * cy + rCamToRoom[2] * cz;
                float ry = rCamToRoom[3] * cx + rCamToRoom[4] * cy + rCamToRoom[5] * cz;
                float rz = rCamToRoom[6] * cx + rCamToRoom[7] * cy + rCamToRoom[8] * cz;

                pYaw[i] = (float) Math.atan2(rx, -rz);
                pPitch[i] = (float) Math.asin(clamp(ry, -0.98f, 0.98f));

                // Прямое физическое касание кончиком указательного пальца (Meta Quest Direct Touch)
                boolean directHit = false;
                if (fingerPokeEnabled) {
                    float avgTan = (visCamTanX + visCamTanY) * 0.5f;
                    float handZ = clamp(0.052f / Math.max(0.045f, hd.palmScale * avgTan), 0.20f, 0.72f);
                    float lx = (hd.lm[8 * 3] - 0.5f) * 2f * visCamTanX * handZ;
                    float ly = (0.5f - hd.lm[8 * 3 + 1]) * 2f * visCamTanY * handZ;
                    float lz = -handZ + hd.lm[8 * 3 + 2] * 0.18f;
                    float tx = hx + rCamToRoom[0] * lx + rCamToRoom[1] * ly + rCamToRoom[2] * lz;
                    float ty = hy + rCamToRoom[3] * lx + rCamToRoom[4] * ly + rCamToRoom[5] * lz;
                    float tz = hz + rCamToRoom[6] * lx + rCamToRoom[7] * ly + rCamToRoom[8] * lz;
                    float ddx = tx - center[0], ddy = ty - center[1], ddz = tz - center[2];
                    float dN = ddx * axisN[0] + ddy * axisN[1] + ddz * axisN[2];
                    if (dN >= -0.14f && dN <= 0.065f) {
                        float mx = ddx * axisU[0] + ddy * axisU[1] + ddz * axisU[2];
                        float my = ddx * axisV[0] + ddy * axisV[1] + ddz * axisV[2];
                        float hw0 = halfW() + BEZEL + 0.08f, hh0 = halfH();
                        if (Math.abs(mx) <= Math.max(hw0, TOOLBAR_HALF_W + 0.04f)
                                && my >= -hh0 + TOOLBAR_Y0 - 0.05f && my <= hh0 + BEZEL + 0.08f) {
                            cursorHit[i] = true;
                            cursorLocalX[i] = mx;
                            cursorLocalY[i] = my;
                            cursorWorld[i * 3]     = center[0] + axisU[0] * mx + axisV[0] * my;
                            cursorWorld[i * 3 + 1] = center[1] + axisU[1] * mx + axisV[1] * my;
                            cursorWorld[i * 3 + 2] = center[2] + axisU[2] * mx + axisV[2] * my;
                            pressed = true;
                            directHit = true;
                        }
                    }
                }
                if (!directHit) {
                    intersectWindow(i, hx, hy, hz, rx, ry, rz);
                }
                pinch[i] = pressed;
                cursorPinch[i] = pressed;
                cursorStrength[i] = pressed ? 1f : hd.pinchStrength;
            }
        }

        boolean hasExtCtrl = (extVisualType != CTRL_VISUAL_NONE) || extHasImu;
        boolean handQuiet = !anyHandVisible && (now - lastHandVisibleMs > 1200L);
        boolean showLaser = padPointerMode && (hasExtCtrl || hasGamepad || handQuiet || screenTouchPinch || activeSlot == SLOT_PAD);
        if (showLaser) {
            boolean useImu = extHasImu;
            if (!useImu) {
                if (!padModL && hasGamepad) {
                    padOffYaw = clamp(padOffYaw + padStickX * 1.15f * dt, -0.78f, 0.78f);
                    padOffPitch = clamp(padOffPitch - padStickY * 0.95f * dt, -0.62f, 0.62f);
                } else if (!hasGamepad) {
                    padOffYaw = 0f;
                    padOffPitch = 0f;
                }
            }

            boolean padPinch = padPinchKey || padPinchTrig || extPinch || screenTouchPinch;
            pinch[SLOT_PAD] = padPinch;
            cursorPinch[SLOT_PAD] = padPinch;
            cursorStrength[SLOT_PAD] = padPinch ? 1f : 0.25f;

            float handSign = ctrlLeftHand ? -1f : 1f;
            float px0, py0, pz0;
            float rx, ry, rz;
            Matrix.setIdentityM(ctrlModelMat, 0);

            if (useImu && extHasCamPos) {
                px0 = hx + rCamToRoom[0] * extCamX + rCamToRoom[1] * extCamY + rCamToRoom[2] * extCamZ;
                py0 = hy + rCamToRoom[3] * extCamX + rCamToRoom[4] * extCamY + rCamToRoom[5] * extCamZ;
                pz0 = hz + rCamToRoom[6] * extCamX + rCamToRoom[7] * extCamY + rCamToRoom[8] * extCamZ;
                Matrix.translateM(ctrlModelMat, 0, px0, py0, pz0);
                Matrix.rotateM(ctrlModelMat, 0, (float) Math.toDegrees(extYaw), 0f, 1f, 0f);
                Matrix.rotateM(ctrlModelMat, 0, (float) Math.toDegrees(extPitch), 1f, 0f, 0f);
                Matrix.rotateM(ctrlModelMat, 0, (float) Math.toDegrees(extRoll), 0f, 0f, 1f);
            } else if (useImu) {
                // Модель руки Gear VR / Daydream (плечо -> локоть -> предплечье -> кисть):
                // контроллер естественно ходит по дуге при повороте кисти и всегда виден в поле зрения!
                float headYaw = (float) Math.atan2(-rCamToRoom[2], rCamToRoom[8]);
                float cHy = (float) Math.cos(headYaw), sHy = (float) Math.sin(headYaw);
                // Плечо в координатах комнаты (следует за позицией и поворотом тела)
                float shX = hx + cHy * (0.17f * handSign);
                float shY = hy - 0.14f;
                float shZ = hz + sHy * (0.17f * handSign);

                // Локоть поворачивается на половину азимута контроллера
                float halfY = extYaw * 0.5f;
                float cEy = (float) Math.cos(halfY), sEy = (float) Math.sin(halfY);
                float eLx = 0.01f * handSign, eLy = -0.11f, eLz = -0.04f;
                float elX = shX + (eLx * cEy - eLz * sEy);
                float elY = shY + eLy;
                float elZ = shZ + (eLx * sEy + eLz * cEy);

                // Предплечье (0.26 м) следует за азимутом и 85% тангажа
                float fp = clamp(extPitch * 0.85f + 0.18f, -1.0f, 1.1f);
                float cFp = (float) Math.cos(fp), sFp = (float) Math.sin(fp);
                float cCy = (float) Math.cos(extYaw), sCy = (float) Math.sin(extYaw);
                float fdX = -sCy * cFp;
                float fdY = sFp;
                float fdZ = -cCy * cFp;
                float wrX = elX + fdX * 0.26f;
                float wrY = elY + fdY * 0.26f;
                float wrZ = elZ + fdZ * 0.26f;

                // Смещение кисти вперёд вдоль оси контроллера (0.06 м)
                float cCp = (float) Math.cos(extPitch), sCp = (float) Math.sin(extPitch);
                px0 = wrX + (-sCy * cCp) * 0.06f;
                py0 = wrY + sCp * 0.06f;
                pz0 = wrZ + (-cCy * cCp) * 0.06f;

                Matrix.translateM(ctrlModelMat, 0, px0, py0, pz0);
                Matrix.rotateM(ctrlModelMat, 0, (float) Math.toDegrees(extYaw), 0f, 1f, 0f);
                Matrix.rotateM(ctrlModelMat, 0, (float) Math.toDegrees(extPitch), 1f, 0f, 0f);
                Matrix.rotateM(ctrlModelMat, 0, (float) Math.toDegrees(extRoll), 0f, 0f, 1f);
            } else {
                float ox = handSign * 0.16f, oy = -0.17f, oz = -0.25f;
                px0 = hx + rCamToRoom[0] * ox + rCamToRoom[1] * oy + rCamToRoom[2] * oz;
                py0 = hy + rCamToRoom[3] * ox + rCamToRoom[4] * oy + rCamToRoom[5] * oz;
                pz0 = hz + rCamToRoom[6] * ox + rCamToRoom[7] * oy + rCamToRoom[8] * oz;
                Matrix.translateM(ctrlModelMat, 0, px0, py0, pz0);
                float[] cam4 = {
                        rCamToRoom[0], rCamToRoom[3], rCamToRoom[6], 0f,
                        rCamToRoom[1], rCamToRoom[4], rCamToRoom[7], 0f,
                        rCamToRoom[2], rCamToRoom[5], rCamToRoom[8], 0f,
                        0f, 0f, 0f, 1f
                };
                float[] tmp = new float[16];
                Matrix.multiplyMM(tmp, 0, ctrlModelMat, 0, cam4, 0);
                System.arraycopy(tmp, 0, ctrlModelMat, 0, 16);
                Matrix.rotateM(ctrlModelMat, 0, (float) Math.toDegrees(-padOffYaw), 0f, 1f, 0f);
                Matrix.rotateM(ctrlModelMat, 0, (float) Math.toDegrees(padOffPitch), 1f, 0f, 0f);
            }

            rx = -ctrlModelMat[8];
            ry = -ctrlModelMat[9];
            rz = -ctrlModelMat[10];
            float inv = 1f / Math.max(1e-6f, (float) Math.sqrt(rx * rx + ry * ry + rz * rz));
            rx *= inv; ry *= inv; rz *= inv;

            padRayOrigin[0] = px0 + rx * 0.073f;
            padRayOrigin[1] = py0 + ry * 0.073f;
            padRayOrigin[2] = pz0 + rz * 0.073f;
            ctrlMissEnd[0] = padRayOrigin[0] + rx * 0.90f;
            ctrlMissEnd[1] = padRayOrigin[1] + ry * 0.90f;
            ctrlMissEnd[2] = padRayOrigin[2] + rz * 0.90f;

            ctrlVisualType = extVisualType;
            ctrlModelVisible = (extVisualType == CTRL_VISUAL_GEARVR || extVisualType == CTRL_VISUAL_JOYCON || extVisualType == CTRL_VISUAL_DAYDREAM);
            ctrlTouchingPad = extTouchingPad;
            ctrlTouchX = extTouchX;
            ctrlTouchY = extTouchY;

            pYaw[SLOT_PAD] = (float) Math.atan2(rx, -rz);
            pPitch[SLOT_PAD] = (float) Math.asin(clamp(ry, -0.98f, 0.98f));

            float rayOx = useImu ? padRayOrigin[0] : hx;
            float rayOy = useImu ? padRayOrigin[1] : hy;
            float rayOz = useImu ? padRayOrigin[2] : hz;
            if (!useImu) {
                float sy = (float) Math.sin(padOffYaw), cy = (float) Math.cos(padOffYaw);
                float sp = (float) Math.sin(padOffPitch), cp = (float) Math.cos(padOffPitch);
                float lx = sy * cp, ly = sp, lz = -cy * cp;
                rx = rCamToRoom[0] * lx + rCamToRoom[1] * ly + rCamToRoom[2] * lz;
                ry = rCamToRoom[3] * lx + rCamToRoom[4] * ly + rCamToRoom[5] * lz;
                rz = rCamToRoom[6] * lx + rCamToRoom[7] * ly + rCamToRoom[8] * lz;
                pYaw[SLOT_PAD] = (float) Math.atan2(rx, -rz);
                pPitch[SLOT_PAD] = (float) Math.asin(clamp(ry, -0.98f, 0.98f));
            }
            boolean hit = intersectWindow(SLOT_PAD, rayOx, rayOy, rayOz, rx, ry, rz);
            padRayVisible = hit || ctrlModelVisible;
        }

        float hw = halfW(), hh = halfH();
        for (int i = 0; i < 3; i++) {
            if (!cursorHit[i]) continue;
            float mx = cursorLocalX[i], my = cursorLocalY[i];
            int cIdx = hitCorner(mx, my, hw, hh);
            if (cIdx >= 0) hoveredCorner = cIdx;
            if (hitMoveBar(mx, my, hw, hh)) moveBarHovered = true;
            int bIdx = hitToolbar(mx, my, hh);
            if (bIdx >= 0) hoveredBtn = bIdx;
            if (Math.abs(mx) <= hw + BEZEL && Math.abs(my) <= hh + BEZEL) windowHovered = true;
        }

        if (Math.abs(pendingScrollDy) > 0.01f && activeMode == INTERACT_NONE
                && cursorHit[SLOT_PAD] && Math.abs(cursorLocalX[SLOT_PAD]) <= hw
                && Math.abs(cursorLocalY[SLOT_PAD]) <= hh && listener != null) {
            float dy = pendingScrollDy;
            pendingScrollDy = 0f;
            float ux = clamp(cursorLocalX[SLOT_PAD] / width + 0.5f, 0.05f, 0.95f);
            float uy = clamp(0.5f - cursorLocalY[SLOT_PAD] / height(), 0.10f, 0.90f);
            float uy2 = clamp(uy - dy * 0.42f, 0.05f, 0.95f);
            long t0 = now;
            listener.onAppTouch(MotionEvent.ACTION_DOWN, ux, uy, t0);
            listener.onAppTouch(MotionEvent.ACTION_MOVE, ux, uy2, t0);
            listener.onAppTouch(MotionEvent.ACTION_UP, ux, uy2, t0);
        } else if (Math.abs(pendingScrollDy) > 0.01f && activeMode != INTERACT_NONE) {
            pendingScrollDy = 0f;
        }

        if (pinch[0] && pinch[1]) {
            float sep = angularSep(pYaw[0], pPitch[0], pYaw[1], pPitch[1]);
            float midY = pYaw[0] + wrapAngle(pYaw[1] - pYaw[0]) * 0.5f;
            float midP = (pPitch[0] + pPitch[1]) * 0.5f;
            float avgPalm = (pPalm[0] + pPalm[1]) * 0.5f;
            if (activeMode != INTERACT_TWO_HAND) {
                cancelActiveIfNeeded();
                reanchorAroundHead(hx, hy, hz);
                activeMode = INTERACT_TWO_HAND;
                activeSlot = -1;
                twoStartSep = Math.max(0.06f, sep);
                twoStartWidth = targetWidth;
                twoStartMidYaw = midY;
                twoStartMidPitch = midP;
                twoStartWinYaw = targetYaw;
                twoStartWinPitch = targetPitch;
                twoStartAvgPalm = Math.max(0.06f, avgPalm);
                twoStartDist = targetDist;
            } else {
                float ratio = sep / Math.max(0.06f, twoStartSep);
                targetWidth = clamp(twoStartWidth * ratio, MIN_WIDTH, MAX_WIDTH);
                targetYaw = twoStartWinYaw + wrapAngle(midY - twoStartMidYaw);
                targetPitch = clamp(twoStartWinPitch + (midP - twoStartMidPitch), -0.65f, 0.65f);
                float palmRatio = twoStartAvgPalm / Math.max(0.06f, avgPalm);
                targetDist = clamp(twoStartDist * (0.20f + 0.80f * palmRatio), MIN_DIST, MAX_DIST);
            }
            for (int i = 0; i < 3; i++) prevPinch[i] = pinch[i];
            return;
        } else if (activeMode == INTERACT_TWO_HAND) {
            activeMode = INTERACT_NONE;
        }

        if (activeMode != INTERACT_NONE && activeSlot >= 0) {
            int i = activeSlot;
            if (!pinch[i]) finishSingleGesture();
            else continueSingleGesture(i, pYaw[i], pPitch[i], pPalm[i], now);
        }

        if (activeMode == INTERACT_NONE) {
            for (int i = 0; i < 3; i++) {
                if (pinch[i] && !prevPinch[i] && cursorHit[i]) {
                    startSingleGesture(i, cursorLocalX[i], cursorLocalY[i],
                            pYaw[i], pPitch[i], pPalm[i], hx, hy, hz, hw, hh, now);
                    break;
                }
            }
        }

        for (int i = 0; i < 3; i++) prevPinch[i] = pinch[i];
    }

    private boolean intersectWindow(int slot, float ox, float oy, float oz, float rx, float ry, float rz) {
        float denom = rx * axisN[0] + ry * axisN[1] + rz * axisN[2];
        if (denom >= -0.12f) return false;
        float num = (center[0] - ox) * axisN[0] + (center[1] - oy) * axisN[1] + (center[2] - oz) * axisN[2];
        float t = num / denom;
        if (t <= 0.12f || t >= 9.5f) return false;
        float px = ox + rx * t, py = oy + ry * t, pz = oz + rz * t;
        float dx = px - center[0], dy = py - center[1], dz = pz - center[2];
        float mx = dx * axisU[0] + dy * axisU[1] + dz * axisU[2];
        float my = dx * axisV[0] + dy * axisV[1] + dz * axisV[2];
        cursorHit[slot] = true;
        cursorLocalX[slot] = mx;
        cursorLocalY[slot] = my;
        cursorWorld[slot * 3] = px;
        cursorWorld[slot * 3 + 1] = py;
        cursorWorld[slot * 3 + 2] = pz;
        return true;
    }

    private void startSingleGesture(int i, float mx, float my, float py, float pp, float palm,
                                    float hx, float hy, float hz, float hw, float hh, long now) {
        int btn = hitToolbar(mx, my, hh);
        if (btn != BTN_NONE) {
            activeMode = INTERACT_TOOLBAR;
            activeSlot = i;
            pressedBtn = btn;
            return;
        }
        if (hitMoveBar(mx, my, hw, hh)) {
            reanchorAroundHead(hx, hy, hz);
            activeMode = INTERACT_MOVE;
            activeSlot = i;
            grabStartYaw = targetYaw;
            grabStartPitch = targetPitch;
            grabStartHandYaw = py;
            grabStartHandPitch = pp;
            grabStartDist = targetDist;
            grabStartPalm = Math.max(0.06f, palm);
            return;
        }
        int corner = hitCorner(mx, my, hw, hh);
        if (corner >= 0) {
            activeMode = INTERACT_RESIZE_CORNER;
            activeSlot = i;
            grabStartWidth = targetWidth;
            grabStartCornerDist = Math.max(0.15f, (float) Math.hypot(mx, my));
            return;
        }
        if (Math.abs(mx) <= hw && Math.abs(my) <= hh) {
            activeMode = INTERACT_APP;
            activeSlot = i;
            touchDownTime = now;
            tapAnchorLocalX = mx;
            tapAnchorLocalY = my;
            touchDragging = false;
            lastTouchUx = clamp(mx / width + 0.5f, 0f, 1f);
            lastTouchUy = clamp(0.5f - my / height(), 0f, 1f);
            if (listener != null) {
                listener.onAppTouch(MotionEvent.ACTION_DOWN, lastTouchUx, lastTouchUy, touchDownTime);
            }
        }
    }

    private void continueSingleGesture(int i, float py, float pp, float palm, long now) {
        if (activeMode == INTERACT_MOVE) {
            targetYaw = grabStartYaw + wrapAngle(py - grabStartHandYaw);
            targetPitch = clamp(grabStartPitch + (pp - grabStartHandPitch), -0.65f, 0.65f);
            if (i < SLOT_PAD) {
                float palmRatio = grabStartPalm / Math.max(0.06f, palm);
                targetDist = clamp(grabStartDist * (0.15f + 0.85f * palmRatio), MIN_DIST, MAX_DIST);
            }
        } else if (activeMode == INTERACT_RESIZE_CORNER) {
            if (cursorHit[i]) {
                float curDist = Math.max(0.15f, (float) Math.hypot(cursorLocalX[i], cursorLocalY[i]));
                targetWidth = clamp(grabStartWidth * (curDist / grabStartCornerDist), MIN_WIDTH, MAX_WIDTH);
            }
        } else if (activeMode == INTERACT_APP) {
            if (cursorHit[i]) {
                float moveDist = (float) Math.hypot(cursorLocalX[i] - tapAnchorLocalX, cursorLocalY[i] - tapAnchorLocalY);
                if (!touchDragging) {
                    if (moveDist > 0.020f || (now - touchDownTime > 120L && moveDist > 0.012f)) {
                        touchDragging = true;
                    } else {
                        return;
                    }
                }
                lastTouchUx = clamp(cursorLocalX[i] / width + 0.5f, 0f, 1f);
                lastTouchUy = clamp(0.5f - cursorLocalY[i] / height(), 0f, 1f);
                if (listener != null) {
                    listener.onAppTouch(MotionEvent.ACTION_MOVE, lastTouchUx, lastTouchUy, touchDownTime);
                }
            }
        }
    }

    private void finishSingleGesture() {
        if (activeMode == INTERACT_APP) {
            if (listener != null) {
                listener.onAppTouch(MotionEvent.ACTION_UP, lastTouchUx, lastTouchUy, touchDownTime);
            }
        } else if (activeMode == INTERACT_TOOLBAR && pressedBtn != BTN_NONE) {
            int b = pressedBtn;
            if (b == BTN_MODE && listener != null) listener.onToggleMrRoom();
            else if (b == BTN_CENTER && listener != null) listener.onRecenter();
            else if (b == BTN_CLOSER) stepDist(-0.24f);
            else if (b == BTN_FARTHER) stepDist(+0.24f);
            else if (b == BTN_MINUS) stepSize(-0.22f);
            else if (b == BTN_PLUS) stepSize(+0.22f);
            else if (b == BTN_PAD && listener != null) listener.onTogglePadPointer();
            else if (b == BTN_TORCH && listener != null) listener.onToggleTorch();
            else if (b == BTN_REC && listener != null) listener.onToggleRecord();
            else if (b == BTN_BACK && listener != null) listener.onBackKey();
        }
        activeMode = INTERACT_NONE;
        activeSlot = -1;
        pressedBtn = BTN_NONE;
        touchDragging = false;
    }

    private void cancelActiveIfNeeded() {
        if (activeMode == INTERACT_APP && listener != null) {
            listener.onAppTouch(MotionEvent.ACTION_CANCEL, lastTouchUx, lastTouchUy, touchDownTime);
        }
        activeMode = INTERACT_NONE;
        activeSlot = -1;
        pressedBtn = BTN_NONE;
        touchDragging = false;
    }

    private boolean hitMoveBar(float mx, float my, float hw, float hh) {
        float bw = moveBarHalfW();
        boolean bottomBar = (Math.abs(mx) <= bw + 0.10f && my >= -hh + MOVE_BAR_Y0 - 0.035f && my <= -hh + MOVE_BAR_Y1 + 0.045f);
        boolean topRim = (Math.abs(mx) <= hw * 0.85f && my >= hh + 0.002f && my <= hh + 0.16f);
        return bottomBar || topRim;
    }

    private int hitCorner(float mx, float my, float hw, float hh) {
        float r = 0.16f;
        float cx = hw + 0.025f, cy = hh + 0.025f;
        if (Math.hypot(mx + cx, my - cy) < r) return 0;
        if (Math.hypot(mx - cx, my - cy) < r) return 1;
        if (Math.hypot(mx + cx, my + cy) < r) return 2;
        if (Math.hypot(mx - cx, my + cy) < r) return 3;
        return -1;
    }

    private int hitToolbar(float mx, float my, float hh) {
        if (Math.abs(mx) > TOOLBAR_HALF_W || my < -hh + TOOLBAR_Y0 - 0.020f || my > -hh + TOOLBAR_Y1 + 0.020f) {
            return BTN_NONE;
        }
        float u = (mx + TOOLBAR_HALF_W) / (TOOLBAR_HALF_W * 2f);
        int idx = (int) Math.floor(u * BTN_COUNT);
        return Math.max(0, Math.min(BTN_COUNT - 1, idx));
    }

    private void rebuildBasis() {
        float sy = (float) Math.sin(yaw), cy = (float) Math.cos(yaw);
        float sp = (float) Math.sin(pitch), cp = (float) Math.cos(pitch);

        float dx = sy * cp;
        float dy = sp;
        float dz = -cy * cp;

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

    private static float wrapAngle(float a) {
        while (a > Math.PI) a -= (float) (2.0 * Math.PI);
        while (a < -Math.PI) a += (float) (2.0 * Math.PI);
        return a;
    }

    private static float angularSep(float y0, float p0, float y1, float p1) {
        return (float) Math.hypot(wrapAngle(y1 - y0), p1 - p0);
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
