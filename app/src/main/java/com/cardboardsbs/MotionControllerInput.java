package com.cardboardsbs;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.input.InputManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.InputDevice;
import android.view.MotionEvent;

/**
 * Распознаёт подключённые Nintendo Switch Joy-Con (L / R / Pair), Pro Controller и обычные геймпады,
 * а на Android 12+ (API 31+) читает встроенный гироскоп и акселерометр Joy-Con напрямую через
 * InputDevice.getSensorManager() с поддержкой калибровки дрейфа нуля и инверсии осей.
 */
final class MotionControllerInput implements SensorEventListener, InputManager.InputDeviceListener {

    interface GyroCalCallback {
        void onProgress(int pct);
        void onDone(float bx, float by, float bz);
    }

    static final int KIND_NONE = 0;
    static final int KIND_GAMEPAD = 1;
    static final int KIND_JOYCON_R = 2;
    static final int KIND_JOYCON_L = 3;
    static final int KIND_PRO = 4;

    private static final int VID_NINTENDO = 0x057E;
    private static final int PID_JOYCON_L = 0x2006;
    private static final int PID_JOYCON_R = 0x2007;
    private static final int PID_PRO = 0x2009;
    private static final int PID_JOYCON_PAIR = 0x2008;

    private final Context ctx;
    private final InputManager inputManager;
    private final Handler mainH = new Handler(Looper.getMainLooper());

    private volatile int activeKind = KIND_NONE;
    private volatile String activeName = "";
    private volatile String activeVidPid = "";
    private volatile boolean hasImu = false;

    private SensorManager devSm;
    private Sensor gyroSensor;
    private Sensor accelSensor;
    private boolean registered = false;

    private volatile float biasX, biasY, biasZ;
    private volatile boolean invYaw, invPitch, invRoll;
    private volatile boolean calActive = false;
    private int calCount = 0;
    private static final int CAL_TARGET = 70;
    private double calSumX = 0, calSumY = 0, calSumZ = 0;
    private GyroCalCallback calCb;

    private final Object imuLock = new Object();
    private float yaw = 0f, pitch = 0f, roll = 0f;
    private volatile float rawGx = 0f, rawGy = 0f, rawGz = 0f;
    private volatile float rateYaw = 0f, ratePitch = 0f;
    private long lastGyroNs = 0L;
    private volatile int imuSamples = 0;

    MotionControllerInput(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.inputManager = (InputManager) this.ctx.getSystemService(Context.INPUT_SERVICE);
        reloadCalibration();
        scanDevices();
    }

    void reloadCalibration() {
        biasX = Prefs.jcBiasX(ctx);
        biasY = Prefs.jcBiasY(ctx);
        biasZ = Prefs.jcBiasZ(ctx);
        invYaw = Prefs.jcInvYaw(ctx);
        invPitch = Prefs.jcInvPitch(ctx);
        invRoll = Prefs.jcInvRoll(ctx);
    }

    /** Лёгкая статическая проверка без регистрации SensorEventListener (для главного меню). */
    static String describeConnected(Context c) {
        int bestKind = KIND_NONE;
        String bestName = "";
        for (int id : InputDevice.getDeviceIds()) {
            InputDevice d = InputDevice.getDevice(id);
            int k = classifyDevice(d);
            if (k == KIND_NONE) continue;
            if (priority(k) > priority(bestKind)) {
                bestKind = k;
                bestName = d.getName() != null ? d.getName() : "Controller";
            }
        }
        if (bestKind == KIND_JOYCON_R || bestKind == KIND_JOYCON_L || bestKind == KIND_PRO) {
            return "Joy-Con: " + bestName + " ✓";
        }
        if (bestKind == KIND_GAMEPAD) {
            return T.t("Геймпад: ") + bestName + " ✓";
        }
        return T.t("Joy-Con / геймпад: не подключён");
    }

    static int classifyDevice(InputDevice d) {
        if (d == null || d.isVirtual()) return KIND_NONE;
        String name = d.getName() != null ? d.getName().toLowerCase() : "";
        if (name.contains("fingerprint") || name.contains("uinput") || name.contains("sensor")
                || name.contains("gpio") || name.contains("touchscreen")) {
            return KIND_NONE;
        }
        int vid = d.getVendorId();
        int pid = d.getProductId();
        if (vid == VID_NINTENDO) {
            if (pid == PID_JOYCON_R) return KIND_JOYCON_R;
            if (pid == PID_JOYCON_L) return KIND_JOYCON_L;
            if (pid == PID_PRO || pid == PID_JOYCON_PAIR) return KIND_PRO;
        }
        if (name.contains("joy-con (r)") || name.contains("joycon (r)") || name.contains("joy-con r")) {
            return KIND_JOYCON_R;
        }
        if (name.contains("joy-con (l)") || name.contains("joycon (l)") || name.contains("joy-con l")) {
            return KIND_JOYCON_L;
        }
        if (name.contains("joy-con") || name.contains("joycon") || name.contains("nintendo")) {
            return KIND_JOYCON_R;
        }
        int src = d.getSources();
        boolean isPad = (src & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD;
        boolean isJoy = (src & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
                && d.getMotionRange(MotionEvent.AXIS_X) != null
                && d.getMotionRange(MotionEvent.AXIS_Y) != null;
        if (isPad || isJoy) return KIND_GAMEPAD;
        return KIND_NONE;
    }

    void start() {
        if (inputManager != null) {
            try { inputManager.registerInputDeviceListener(this, mainH); } catch (Throwable ignored) { }
        }
        scanDevices();
    }

    void stop() {
        if (inputManager != null) {
            try { inputManager.unregisterInputDeviceListener(this); } catch (Throwable ignored) { }
        }
        unregisterImu();
    }

    int getActiveKind() { return activeKind; }
    boolean isJoyConConnected() {
        return activeKind == KIND_JOYCON_R || activeKind == KIND_JOYCON_L || activeKind == KIND_PRO;
    }
    boolean isAnyGamepadConnected() { return activeKind != KIND_NONE; }
    boolean hasLiveImu() { return hasImu && imuSamples > 3; }
    String getActiveName() { return activeName; }
    String getActiveVidPid() { return activeVidPid; }
    boolean isCalibratingGyro() { return calActive; }

    void getRawGyro(float[] out3) {
        out3[0] = rawGx; out3[1] = rawGy; out3[2] = rawGz;
    }

    void getBias(float[] out3) {
        out3[0] = biasX; out3[1] = biasY; out3[2] = biasZ;
    }

    void getEuler(float[] out3) {
        synchronized (imuLock) {
            out3[0] = yaw * (invYaw ? -1f : 1f);
            out3[1] = pitch * (invPitch ? -1f : 1f);
            out3[2] = roll * (invRoll ? -1f : 1f);
        }
    }

    void getAngularRate(float[] out2) {
        out2[0] = rateYaw * (invYaw ? -1f : 1f);
        out2[1] = ratePitch * (invPitch ? -1f : 1f);
    }

    void recenter() {
        synchronized (imuLock) {
            yaw = 0f;
            pitch = 0f;
            roll = 0f;
        }
    }

    void startGyroCalibration(GyroCalCallback cb) {
        calCb = cb;
        calSumX = calSumY = calSumZ = 0.0;
        calCount = 0;
        calActive = true;
    }

    void scanDevices() {
        unregisterImu();
        int bestKind = KIND_NONE;
        InputDevice bestDev = null;

        for (int id : InputDevice.getDeviceIds()) {
            InputDevice d = InputDevice.getDevice(id);
            int k = classifyDevice(d);
            if (k == KIND_NONE) continue;
            if (bestDev == null || priority(k) > priority(bestKind)) {
                bestKind = k;
                bestDev = d;
            }
        }

        if (bestDev == null) {
            activeKind = KIND_NONE;
            activeName = "";
            activeVidPid = "";
            return;
        }

        activeKind = bestKind;
        activeName = bestDev.getName() != null ? bestDev.getName() : "Controller";
        activeVidPid = String.format("%04X:%04X", bestDev.getVendorId(), bestDev.getProductId());
        tryRegisterImu(bestDev);
    }

    private static int priority(int k) {
        if (k == KIND_JOYCON_R) return 4;
        if (k == KIND_JOYCON_L) return 3;
        if (k == KIND_PRO) return 2;
        if (k == KIND_GAMEPAD) return 1;
        return 0;
    }

    private void tryRegisterImu(InputDevice d) {
        if (Build.VERSION.SDK_INT < 31 || d == null) return;
        try {
            SensorManager sm = d.getSensorManager();
            if (sm == null) return;
            Sensor g = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
            Sensor a = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
            if (g == null) return;
            devSm = sm;
            gyroSensor = g;
            accelSensor = a;
            imuSamples = 0;
            lastGyroNs = 0L;
            sm.registerListener(this, g, SensorManager.SENSOR_DELAY_GAME, mainH);
            if (a != null) sm.registerListener(this, a, SensorManager.SENSOR_DELAY_GAME, mainH);
            registered = true;
            hasImu = true;
        } catch (Throwable ignored) {
            hasImu = false;
        }
    }

    private void unregisterImu() {
        if (registered && devSm != null) {
            try { devSm.unregisterListener(this); } catch (Throwable ignored) { }
        }
        registered = false;
        hasImu = false;
        devSm = null;
        gyroSensor = null;
        accelSensor = null;
        lastGyroNs = 0L;
        imuSamples = 0;
        rateYaw = 0f;
        ratePitch = 0f;
    }

    @Override public void onSensorChanged(SensorEvent e) {
        if (e.sensor.getType() == Sensor.TYPE_GYROSCOPE) {
            float rx = e.values[0], ry = e.values[1], rz = e.values[2];
            rawGx = rx; rawGy = ry; rawGz = rz;
            if (calActive) {
                calSumX += rx; calSumY += ry; calSumZ += rz;
                calCount++;
                final GyroCalCallback cb = calCb;
                final int pct = Math.min(100, (calCount * 100) / CAL_TARGET);
                if (calCount >= CAL_TARGET) {
                    calActive = false;
                    calCb = null;
                    final float nbx = (float) (calSumX / calCount);
                    final float nby = (float) (calSumY / calCount);
                    final float nbz = (float) (calSumZ / calCount);
                    biasX = nbx; biasY = nby; biasZ = nbz;
                    Prefs.setJcBias(ctx, nbx, nby, nbz);
                    if (cb != null) mainH.post(() -> cb.onDone(nbx, nby, nbz));
                } else if (cb != null && (calCount % 5 == 0)) {
                    mainH.post(() -> cb.onProgress(pct));
                }
            }
            if (lastGyroNs != 0L) {
                float dt = (e.timestamp - lastGyroNs) * 1e-9f;
                if (dt > 0f && dt < 0.1f) {
                    float gx = rx - biasX;
                    float gy = ry - biasY;
                    float gz = rz - biasZ;
                    if (Math.abs(gx) < 0.022f) gx = 0f;
                    if (Math.abs(gy) < 0.022f) gy = 0f;
                    if (Math.abs(gz) < 0.022f) gz = 0f;
                    rateYaw = -gz;
                    ratePitch = gx;
                    synchronized (imuLock) {
                        yaw = clamp(yaw - gz * dt, -1.10f, 1.10f);
                        pitch = clamp(pitch + gx * dt, -0.85f, 0.85f);
                        roll = clamp(roll + gy * dt, -1.10f, 1.10f);
                    }
                    imuSamples++;
                }
            }
            lastGyroNs = e.timestamp;
        } else if (e.sensor.getType() == Sensor.TYPE_ACCELEROMETER) {
            float ax = e.values[0], ay = e.values[1], az = e.values[2];
            float mag = (float) Math.sqrt(ax * ax + ay * ay + az * az);
            if (mag > 7.5f && mag < 12.2f) {
                float accPitch = (float) Math.atan2(ay, Math.max(0.1f, Math.abs(az)));
                float accRoll = (float) Math.atan2(-ax, Math.max(0.1f, Math.abs(az)));
                synchronized (imuLock) {
                    pitch += (clamp(accPitch, -0.85f, 0.85f) - pitch) * 0.04f;
                    roll += (clamp(accRoll, -1.10f, 1.10f) - roll) * 0.04f;
                }
            }
        }
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) { }
    @Override public void onInputDeviceAdded(int deviceId) { scanDevices(); }
    @Override public void onInputDeviceRemoved(int deviceId) { scanDevices(); }
    @Override public void onInputDeviceChanged(int deviceId) { scanDevices(); }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
