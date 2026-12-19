package com.cardboardsbs;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.view.Surface;

/**
 * Улучшенный 6DOF-трекер головы (v3.4):
 * - SENSOR_DELAY_FASTEST (100–400 Гц) вместо GAME (50 Гц) — убирает микроподёргивания на 60–120 Гц экранах.
 * - Предиктивный гироскоп (12 мс вперёд): гасит задержку поворота головы в VR и MR.
 * - Плавная 60 FPS интерполяция позиции 6DOF (targetPos -> renderPos) — убирает ступеньки от 25 Гц камеры.
 * - Умный контроль дрейфа: пока визуальная одометрия держит комнату, дрейф не «тянет» обратно в центр.
 */
final class SpatialHeadTracker implements SensorEventListener {

    private final Context ctx;
    private final SensorManager sm;
    private final Sensor rotSensor;
    private final Sensor gyroSensor;
    private final Sensor linAccel;
    private final boolean isGyroOnly;
    private final HandlerThread ht;
    private final Handler h;

    private final Object lock = new Object();
    private final float[] rawR = new float[9];
    private final float[] rCamToRoom = {
            1, 0, 0,
            0, 1, 0,
            0, 0, 1
    };
    // Угловая скорость в системе камеры (рад/с) для 12 мс предикции
    private float angRateX = 0f, angRateY = 0f, angRateZ = 0f;
    private long lastGyroRateMs = 0L;

    private float yawZero = 0f;
    private boolean hasZero = false;
    private int lastDispRot = -1;

    // Целевая и сглаженная (60 FPS) 6DOF позиция головы в метрах
    private float targetPosX = 0f, targetPosY = 0f, targetPosZ = 0f;
    private float renderPosX = 0f, renderPosY = 0f, renderPosZ = 0f;
    private float velX = 0f, velY = 0f, velZ = 0f;
    private long lastAccNs = 0L;
    private long lastVisualMs = 0L;
    private long lastRenderPosMs = 0L;

    private volatile boolean running = false;
    private volatile boolean enabled = true;
    private volatile boolean sixDofEnabled = true;
    private volatile float sixDofSens = 1.0f;
    private volatile long lastSensorEventMs = 0L;
    private volatile long lastWatchdogRestartMs = 0L;

    private float gyroYaw = 0f, gyroPitch = 0f;
    private long lastGyroNs = 0L;

    SpatialHeadTracker(Context ctx) {
        this.ctx = ctx;
        sm = (SensorManager) ctx.getSystemService(Context.SENSOR_SERVICE);
        Sensor s = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR);
        if (s == null) s = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
        Sensor g = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        if (s != null) {
            rotSensor = s;
            gyroSensor = g;
            isGyroOnly = false;
        } else {
            rotSensor = g;
            gyroSensor = null;
            isGyroOnly = true;
        }
        linAccel = sm.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION);
        ht = new HandlerThread("spatial_head");
        ht.start();
        h = new Handler(ht.getLooper());
    }

    boolean hasSensor() { return rotSensor != null; }
    boolean isSixDofEnabled() { return enabled && sixDofEnabled; }

    void setEnabled(boolean on) { enabled = on; }
    void setSixDof(boolean on, float sens) {
        sixDofEnabled = on;
        sixDofSens = sens;
        if (!on) resetPosition();
    }

    void start() {
        if (running) return;
        running = true;
        lastGyroNs = 0L;
        lastAccNs = 0L;
        lastRenderPosMs = 0L;
        lastSensorEventMs = SystemClock.uptimeMillis();
        registerListeners();
    }

    private void registerListeners() {
        try {
            if (rotSensor != null) sm.registerListener(this, rotSensor, SensorManager.SENSOR_DELAY_FASTEST, h);
            if (gyroSensor != null) sm.registerListener(this, gyroSensor, SensorManager.SENSOR_DELAY_FASTEST, h);
            if (linAccel != null) sm.registerListener(this, linAccel, SensorManager.SENSOR_DELAY_GAME, h);
        } catch (Throwable ignored) { }
    }

    void ensureAlive() {
        if (!running || !enabled || rotSensor == null) return;
        long now = SystemClock.uptimeMillis();
        if (lastSensorEventMs > 0L && now - lastSensorEventMs > 1200L
                && now - lastWatchdogRestartMs > 2000L) {
            lastWatchdogRestartMs = now;
            h.post(() -> {
                if (!running) return;
                try { sm.unregisterListener(SpatialHeadTracker.this); } catch (Throwable ignored) { }
                lastGyroNs = 0L;
                lastAccNs = 0L;
                lastSensorEventMs = SystemClock.uptimeMillis();
                registerListeners();
            });
        }
    }

    void stop() {
        if (!running) return;
        running = false;
        try { sm.unregisterListener(this); } catch (Throwable ignored) { }
    }

    void release() {
        stop();
        h.removeCallbacksAndMessages(null);
        ht.quitSafely();
    }

    void resetPosition() {
        synchronized (lock) {
            targetPosX = targetPosY = targetPosZ = 0f;
            renderPosX = renderPosY = renderPosZ = 0f;
            velX = velY = velZ = 0f;
            lastVisualMs = 0L;
        }
    }

    void recenterRoom() {
        synchronized (lock) {
            hasZero = false;
            gyroYaw = 0f;
            gyroPitch = 0f;
            targetPosX = targetPosY = targetPosZ = 0f;
            renderPosX = renderPosY = renderPosZ = 0f;
            velX = velY = velZ = 0f;
            lastVisualMs = 0L;
        }
    }

    /** Принимает визуальное смещение головы от VisualOdometry6Dof (в метрах в координатах комнаты). */
    void feedVisualDelta(float dx, float dy, float dz, float confidence) {
        if (!enabled || !sixDofEnabled) return;
        float k = sixDofSens * Math.max(0.30f, Math.min(1f, confidence)) * 0.82f;
        long now = SystemClock.uptimeMillis();
        synchronized (lock) {
            targetPosX = clamp(targetPosX + dx * k, -1.25f, 1.25f);
            targetPosY = clamp(targetPosY + dy * k, -0.50f, 0.60f);
            targetPosZ = clamp(targetPosZ + dz * k, -0.85f, 0.95f);
            if (confidence >= 0.35f) lastVisualMs = now;
        }
    }

    @Override public void onSensorChanged(SensorEvent e) {
        if (!running) return;
        lastSensorEventMs = SystemClock.uptimeMillis();
        int rot = Compat.displayRotation(ctx);
        int type = e.sensor.getType();

        if (type == Sensor.TYPE_LINEAR_ACCELERATION) {
            handleLinearAccel(e, rot);
            return;
        }

        if (type == Sensor.TYPE_GYROSCOPE && !isGyroOnly) {
            float gx = e.values[0], gy = e.values[1], gz = e.values[2];
            float cx, cy, cz;
            if (rot == Surface.ROTATION_90)       { cx = -gy; cy =  gx; cz = gz; }
            else if (rot == Surface.ROTATION_270) { cx =  gy; cy = -gx; cz = gz; }
            else if (rot == Surface.ROTATION_180) { cx = -gx; cy = -gy; cz = gz; }
            else                                  { cx =  gx; cy =  gy; cz = gz; }
            synchronized (lock) {
                angRateX = angRateX * 0.45f + cx * 0.55f;
                angRateY = angRateY * 0.45f + cy * 0.55f;
                angRateZ = angRateZ * 0.45f + cz * 0.55f;
                lastGyroRateMs = lastSensorEventMs;
            }
            return;
        }

        if (isGyroOnly) {
            if (lastGyroNs != 0L) {
                float dt = (e.timestamp - lastGyroNs) * 1e-9f;
                if (dt > 0f && dt < 0.2f) {
                    float vx = e.values[0], vy = e.values[1];
                    float pitchRate, yawRate;
                    if (rot == Surface.ROTATION_90) { pitchRate = -vy; yawRate = vx; }
                    else if (rot == Surface.ROTATION_270) { pitchRate = vy; yawRate = -vx; }
                    else { pitchRate = vx; yawRate = vy; }
                    synchronized (lock) {
                        gyroYaw -= yawRate * dt;
                        gyroPitch = clamp(gyroPitch + pitchRate * dt, -1.25f, 1.25f);
                        float cy = (float) Math.cos(gyroYaw), sy = (float) Math.sin(gyroYaw);
                        float cp = (float) Math.cos(gyroPitch), sp = (float) Math.sin(gyroPitch);
                        rCamToRoom[0] = cy;  rCamToRoom[1] = -sy * sp; rCamToRoom[2] = -sy * cp;
                        rCamToRoom[3] = 0f;  rCamToRoom[4] = cp;       rCamToRoom[5] = -sp;
                        rCamToRoom[6] = sy;  rCamToRoom[7] = cy * sp;  rCamToRoom[8] = cy * cp;
                    }
                }
            }
            lastGyroNs = e.timestamp;
            return;
        }

        SensorManager.getRotationMatrixFromVector(rawR, e.values);
        float r00, r01, r02, r10, r11, r12, r20, r21, r22;
        if (rot == Surface.ROTATION_90) {
            r00 = -rawR[1]; r01 =  rawR[0]; r02 =  rawR[2];
            r10 = -rawR[7]; r11 =  rawR[6]; r12 =  rawR[8];
            r20 =  rawR[4]; r21 = -rawR[3]; r22 = -rawR[5];
        } else if (rot == Surface.ROTATION_270) {
            r00 =  rawR[1]; r01 = -rawR[0]; r02 =  rawR[2];
            r10 =  rawR[7]; r11 = -rawR[6]; r12 =  rawR[8];
            r20 = -rawR[4]; r21 =  rawR[3]; r22 = -rawR[5];
        } else if (rot == Surface.ROTATION_180) {
            r00 = -rawR[0]; r01 = -rawR[1]; r02 =  rawR[2];
            r10 = -rawR[6]; r11 = -rawR[7]; r12 =  rawR[8];
            r20 =  rawR[3]; r21 =  rawR[4]; r22 = -rawR[5];
        } else {
            r00 =  rawR[0]; r01 =  rawR[1]; r02 =  rawR[2];
            r10 =  rawR[6]; r11 =  rawR[7]; r12 =  rawR[8];
            r20 = -rawR[3]; r21 = -rawR[4]; r22 = -rawR[5];
        }

        synchronized (lock) {
            if (lastDispRot != -1 && lastDispRot != rot) {
                velX = velY = velZ = 0f;
            }
            lastDispRot = rot;

            if (!hasZero) {
                yawZero = (float) Math.atan2(-r02, r22);
                hasZero = true;
            }
            float c = (float) Math.cos(yawZero);
            float s = (float) Math.sin(yawZero);
            rCamToRoom[0] =  c * r00 + s * r20;
            rCamToRoom[1] =  c * r01 + s * r21;
            rCamToRoom[2] =  c * r02 + s * r22;
            rCamToRoom[3] =  r10;
            rCamToRoom[4] =  r11;
            rCamToRoom[5] =  r12;
            rCamToRoom[6] = -s * r00 + c * r20;
            rCamToRoom[7] = -s * r01 + c * r21;
            rCamToRoom[8] = -s * r02 + c * r22;
        }
    }

    private void handleLinearAccel(SensorEvent e, int rot) {
        if (!enabled || !sixDofEnabled) {
            lastAccNs = e.timestamp;
            return;
        }
        if (lastAccNs == 0L) {
            lastAccNs = e.timestamp;
            return;
        }
        float dt = (e.timestamp - lastAccNs) * 1e-9f;
        lastAccNs = e.timestamp;
        if (dt <= 0f || dt > 0.15f) return;

        float ax = e.values[0], ay = e.values[1], az = e.values[2];
        float cx, cy, cz;
        if (rot == Surface.ROTATION_90)       { cx = -ay; cy =  ax; cz = az; }
        else if (rot == Surface.ROTATION_270) { cx =  ay; cy = -ax; cz = az; }
        else if (rot == Surface.ROTATION_180) { cx = -ax; cy = -ay; cz = az; }
        else                                  { cx =  ax; cy =  ay; cz = az; }

        float mag = (float) Math.sqrt(cx * cx + cy * cy + cz * cz);
        float dz = 0.24f;
        boolean still = (mag < dz);
        if (still) {
            cx = cy = cz = 0f;
        } else {
            float scale = (mag - dz) / mag;
            cx *= scale; cy *= scale; cz *= scale;
        }

        long now = SystemClock.uptimeMillis();
        synchronized (lock) {
            float rx = rCamToRoom[0] * cx + rCamToRoom[1] * cy + rCamToRoom[2] * cz;
            float ry = rCamToRoom[3] * cx + rCamToRoom[4] * cy + rCamToRoom[5] * cz;
            float rz = rCamToRoom[6] * cx + rCamToRoom[7] * cy + rCamToRoom[8] * cz;

            float gain = 0.34f * sixDofSens;
            velX += rx * dt * gain;
            velY += ry * dt * gain;
            velZ += rz * dt * gain;

            float damp = (float) Math.exp(-8.5 * dt);
            velX *= damp;
            velY *= damp;
            velZ *= damp;

            targetPosX = clamp(targetPosX + velX * dt, -1.25f, 1.25f);
            targetPosY = clamp(targetPosY + velY * dt, -0.50f, 0.60f);
            targetPosZ = clamp(targetPosZ + velZ * dt, -0.85f, 0.95f);

            // Гасим дрейф только если камера давно не видела опорных точек (>550 мс)
            boolean hasVisualLock = (lastVisualMs > 0L) && (now - lastVisualMs < 550L);
            if (still && !hasVisualLock) {
                float driftDecay = (float) Math.exp(-0.20 * dt);
                targetPosX *= driftDecay;
                targetPosY *= driftDecay;
                targetPosZ *= driftDecay;
            }
        }
    }

    /** Применяет малую предикцию поворота (12 мс) по угловой скорости гироскопа (rPred = rCurr * R_delta). */
    private void getPredictedRotationLocked(float[] out9) {
        long now = SystemClock.uptimeMillis();
        if (gyroSensor == null || now - lastGyroRateMs > 60L) {
            System.arraycopy(rCamToRoom, 0, out9, 0, 9);
            return;
        }
        float lead = 0.012f;
        float dx = clamp(angRateX * lead, -0.09f, 0.09f);
        float dy = clamp(angRateY * lead, -0.09f, 0.09f);
        float dz = clamp(angRateZ * lead, -0.09f, 0.09f);
        float mag2 = dx * dx + dy * dy + dz * dz;
        if (mag2 < 1e-7f) {
            System.arraycopy(rCamToRoom, 0, out9, 0, 9);
            return;
        }
        // Родригова формула для малого угла (ортонормированная)
        float ang = (float) Math.sqrt(mag2);
        float ux = dx / ang, uy = dy / ang, uz = dz / ang;
        float ca = (float) Math.cos(ang), sa = (float) Math.sin(ang), omc = 1f - ca;
        float d00 = ca + ux * ux * omc,      d01 = ux * uy * omc - uz * sa, d02 = ux * uz * omc + uy * sa;
        float d10 = uy * ux * omc + uz * sa, d11 = ca + uy * uy * omc,      d12 = uy * uz * omc - ux * sa;
        float d20 = uz * ux * omc - uy * sa, d21 = uz * uy * omc + ux * sa, d22 = ca + uz * uz * omc;

        float[] r = rCamToRoom;
        out9[0] = r[0] * d00 + r[1] * d10 + r[2] * d20;
        out9[1] = r[0] * d01 + r[1] * d11 + r[2] * d21;
        out9[2] = r[0] * d02 + r[1] * d12 + r[2] * d22;
        out9[3] = r[3] * d00 + r[4] * d10 + r[5] * d20;
        out9[4] = r[3] * d01 + r[4] * d11 + r[5] * d21;
        out9[5] = r[3] * d02 + r[4] * d12 + r[5] * d22;
        out9[6] = r[6] * d00 + r[7] * d10 + r[8] * d20;
        out9[7] = r[6] * d01 + r[7] * d11 + r[8] * d21;
        out9[8] = r[6] * d02 + r[7] * d12 + r[8] * d22;
    }

    private void stepRenderPosLocked() {
        long now = SystemClock.uptimeMillis();
        float dt = lastRenderPosMs == 0L ? 0.016f : Math.max(0.002f, Math.min(0.06f, (now - lastRenderPosMs) * 0.001f));
        lastRenderPosMs = now;
        float k = 1f - (float) Math.exp(-18.0 * dt);
        renderPosX += (targetPosX - renderPosX) * k;
        renderPosY += (targetPosY - renderPosY) * k;
        renderPosZ += (targetPosZ - renderPosZ) * k;
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) { }

    void getCameraToRoom(float[] out9) {
        if (!enabled) {
            out9[0] = 1; out9[1] = 0; out9[2] = 0;
            out9[3] = 0; out9[4] = 1; out9[5] = 0;
            out9[6] = 0; out9[7] = 0; out9[8] = 1;
            return;
        }
        synchronized (lock) {
            getPredictedRotationLocked(out9);
        }
    }

    void getHeadPos(float[] out3) {
        if (!enabled || !sixDofEnabled) {
            out3[0] = 0f; out3[1] = 0f; out3[2] = 0f;
            return;
        }
        synchronized (lock) {
            stepRenderPosLocked();
            out3[0] = renderPosX; out3[1] = renderPosY; out3[2] = renderPosZ;
        }
    }

    void getViewMatrix(float[] out16, float eyeOffsetX) {
        float[] r = new float[9];
        float px = 0f, py = 0f, pz = 0f;
        if (enabled) {
            synchronized (lock) {
                getPredictedRotationLocked(r);
                if (sixDofEnabled) {
                    stepRenderPosLocked();
                    px = renderPosX; py = renderPosY; pz = renderPosZ;
                }
            }
        } else {
            r[0] = 1; r[4] = 1; r[8] = 1;
        }
        out16[0]  = r[0]; out16[1]  = r[1]; out16[2]  = r[2]; out16[3]  = 0f;
        out16[4]  = r[3]; out16[5]  = r[4]; out16[6]  = r[5]; out16[7]  = 0f;
        out16[8]  = r[6]; out16[9]  = r[7]; out16[10] = r[8]; out16[11] = 0f;
        out16[12] = -(r[0] * px + r[3] * py + r[6] * pz) - eyeOffsetX;
        out16[13] = -(r[1] * px + r[4] * py + r[7] * pz);
        out16[14] = -(r[2] * px + r[5] * py + r[8] * pz);
        out16[15] = 1f;
    }

    void getLookYawPitch(float[] out2) {
        float[] r = new float[9];
        getCameraToRoom(r);
        out2[0] = (float) Math.atan2(-r[2], r[8]);
        out2[1] = (float) Math.asin(clamp(-r[5], -0.98f, 0.98f));
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
