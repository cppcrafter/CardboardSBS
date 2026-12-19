package com.cardboardsbs;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.Surface;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Склеивает реальный геймпад, гироскоп телефона и внешний контроллер (Gear VR / Joy-Con)
 * и отправляет виртуальный стик/триггеры в игру на виртуальном дисплее через Shizuku.
 */
final class PadMixer implements SensorEventListener {

    private static final int[] AX = {
            MotionEvent.AXIS_X, MotionEvent.AXIS_Y, MotionEvent.AXIS_Z, MotionEvent.AXIS_RZ,
            MotionEvent.AXIS_RX, MotionEvent.AXIS_RY, MotionEvent.AXIS_HAT_X, MotionEvent.AXIS_HAT_Y,
            MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_RTRIGGER, MotionEvent.AXIS_BRAKE, MotionEvent.AXIS_GAS};
    private static final float RATE_DZ = 0.04f;

    private final Context ctx;
    private final Injector inj;
    private final float gain, gameDz;
    private final boolean invH, invV;
    private final float[] val = new float[AX.length];
    private final long downTime = SystemClock.uptimeMillis();

    private int deviceId = -1;
    private int source = InputDevice.SOURCE_JOYSTICK;
    private int rxAxis = MotionEvent.AXIS_Z, ryAxis = MotionEvent.AXIS_RZ;
    private int ix = 2, iy = 3;
    private volatile int displayId = -1;
    private volatile boolean usePhoneGyro = true;

    // Вклад от гироскопа телефона и внешнего контроллера (Gear VR / Joy-Con)
    private float gx, gy;
    private float extLx, extLy, extRx, extRy, extRTrig, extLTrig;
    private boolean extActive = false;
    private boolean lastNonZero;
    private volatile boolean paused = false;
    // Накопленное смещение камеры (стик·сек) для возврата в исходное положение жестом ОК (5с)
    private float accumRx = 0f, accumRy = 0f;
    private float recenterRemX = 0f, recenterRemY = 0f;
    private long lastTickMs = 0L;

    private final SensorManager sm;
    private final Sensor gyro;
    private final HandlerThread ht;
    private final Handler h;
    private volatile boolean running;
    private final AtomicBoolean pending = new AtomicBoolean(false);

    PadMixer(Context ctx, Injector inj, float gain, float gameDz, boolean invH, boolean invV) {
        this.ctx = ctx; this.inj = inj;
        this.gain = gain; this.gameDz = gameDz; this.invH = invH; this.invV = invV;
        sm = (SensorManager) ctx.getSystemService(Context.SENSOR_SERVICE);
        gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        ht = new HandlerThread("pad");
        ht.start();
        h = new Handler(ht.getLooper());
        findPad();
    }

    boolean hasGyro() { return gyro != null; }
    boolean hasPad() { return deviceId != -1; }
    void setDisplay(int id) { displayId = id; Debug.displayId = id; }
    void setPaused(boolean p) {
        paused = p;
        if (p) {
            synchronized (this) { gx = 0f; gy = 0f; extLx = extLy = extRx = extRy = extRTrig = extLTrig = 0f; }
            requestSend();
        }
    }
    /** Плавно возвращает камеру Android-игры в исходное положение, компенсируя накопленный поворот. */
    void recenterCamera() {
        synchronized (this) {
            recenterRemX = -accumRx;
            recenterRemY = -accumRy;
            accumRx = 0f;
            accumRy = 0f;
            gx = 0f; gy = 0f;
        }
        requestSend();
    }
    void setUsePhoneGyro(boolean on) {
        usePhoneGyro = on;
        if (!on) synchronized (this) { gx = 0f; gy = 0f; }
    }

    private void findPad() {
        for (int id : InputDevice.getDeviceIds()) {
            InputDevice d = InputDevice.getDevice(id);
            if (d == null || d.isVirtual()) continue;
            if ((d.getSources() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) {
                synchronized (this) { adopt(d); }
                return;
            }
        }
    }

    private void adopt(InputDevice d) {
        deviceId = d.getId();
        boolean z = d.getMotionRange(MotionEvent.AXIS_Z) != null;
        boolean rz = d.getMotionRange(MotionEvent.AXIS_RZ) != null;
        boolean rx = d.getMotionRange(MotionEvent.AXIS_RX) != null;
        boolean ry = d.getMotionRange(MotionEvent.AXIS_RY) != null;
        if (rx && ry && !(z && rz)) { rxAxis = MotionEvent.AXIS_RX; ryAxis = MotionEvent.AXIS_RY; }
        else { rxAxis = MotionEvent.AXIS_Z; ryAxis = MotionEvent.AXIS_RZ; }
        for (int i = 0; i < AX.length; i++) {
            if (AX[i] == rxAxis) ix = i;
            if (AX[i] == ryAxis) iy = i;
        }
        Debug.pad = d.getName() + " (id " + d.getId() + ")";
        Debug.axes = T.t("правый стик ") + (rxAxis == MotionEvent.AXIS_Z ? "Z/RZ" : "RX/RY");
    }

    /** Принимает виртуальный стик/курок от Gear VR Controller или Joy-Con IMU (работает даже без обычного геймпада). */
    void setExternalInput(float lx, float ly, float rx, float ry, float rTrig, float lTrig, boolean active) {
        synchronized (this) {
            extLx = clamp(lx);
            extLy = clamp(ly);
            extRx = clamp(rx);
            extRy = clamp(ry);
            extRTrig = clamp01(rTrig);
            extLTrig = clamp01(lTrig);
            extActive = active;
        }
        if (active) requestSend();
    }

    /** Преобразует угловую скорость (рад/с) в отклонение правого стика по тем же настройкам gain/gameDz. */
    float shapeRate(float radPerSec) {
        return shape(radPerSec);
    }

    boolean accept(MotionEvent e) {
        if ((e.getSource() & InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK) return false;
        Debug.realMotion++;
        synchronized (this) {
            if (e.getDeviceId() != deviceId) {
                InputDevice d = e.getDevice();
                if (d != null) adopt(d); else deviceId = e.getDeviceId();
            }
            for (int i = 0; i < AX.length; i++) val[i] = e.getAxisValue(AX[i]);
        }
        requestSend();
        return true;
    }

    private static float clamp(float v) { return v > 1f ? 1f : (v < -1f ? -1f : v); }
    private static float clamp01(float v) { return v > 1f ? 1f : (v < 0f ? 0f : v); }

    private void requestSend() {
        if (pending.compareAndSet(false, true)) h.post(sendTask);
    }

    private final Runnable sendTask = new Runnable() {
        @Override public void run() {
            pending.set(false);
            sendCurrent();
        }
    };

    private void sendCurrent() {
        MotionEvent ev;
        int disp = displayId;
        synchronized (this) {
            if (disp < 0) return;
            // Если реального геймпада нет, но активен Gear VR / Joy-Con — шлём с виртуальным deviceId=0
            if (deviceId == -1 && !extActive) return;
            int sendDevId = (deviceId != -1) ? deviceId : 0;

            MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
            pp.id = 0;
            pp.toolType = MotionEvent.TOOL_TYPE_UNKNOWN;
            MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
            for (int i = 0; i < AX.length; i++) pc.setAxisValue(AX[i], val[i]);

            float outLx, outLy, outRx, outRy, outRt, outLt;
            if (paused) {
                outLx = outLy = outRx = outRy = outRt = outLt = 0f;
            } else if (Math.abs(recenterRemX) > 0.008f || Math.abs(recenterRemY) > 0.008f) {
                // Активный плавный возврат камеры в исходное положение
                float stepRate = 0.72f;
                outLx = 0f; outLy = 0f; outRt = 0f; outLt = 0f;
                outRx = Math.abs(recenterRemX) > 0.008f ? Math.copySign(Math.min(stepRate, Math.abs(recenterRemX) / 0.016f), recenterRemX) : 0f;
                outRy = Math.abs(recenterRemY) > 0.008f ? Math.copySign(Math.min(stepRate, Math.abs(recenterRemY) / 0.016f), recenterRemY) : 0f;
            } else {
                outLx = clamp(val[0] + extLx);
                outLy = clamp(val[1] + extLy);
                outRx = clamp(val[ix] + (usePhoneGyro ? gx : 0f) + extRx);
                outRy = clamp(val[iy] + (usePhoneGyro ? gy : 0f) + extRy);
                outRt = clamp01(Math.max(val[9], extRTrig));
                outLt = clamp01(Math.max(val[8], extLTrig));
            }

            pc.setAxisValue(MotionEvent.AXIS_X, outLx);
            pc.setAxisValue(MotionEvent.AXIS_Y, outLy);
            pc.setAxisValue(rxAxis, outRx);
            pc.setAxisValue(ryAxis, outRy);
            pc.setAxisValue(MotionEvent.AXIS_RTRIGGER, outRt);
            pc.setAxisValue(MotionEvent.AXIS_GAS, outRt);
            pc.setAxisValue(MotionEvent.AXIS_LTRIGGER, outLt);
            pc.setAxisValue(MotionEvent.AXIS_BRAKE, outLt);

            ev = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE,
                    1, new MotionEvent.PointerProperties[]{pp}, new MotionEvent.PointerCoords[]{pc},
                    0, 0, 1f, 1f, sendDevId, 0, source, 0);
        }
        inj.sendNow(ev, disp);
        ev.recycle();
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!running) return;
            boolean send;
            synchronized (PadMixer.this) {
                long now = SystemClock.uptimeMillis();
                float dt = lastTickMs == 0L ? 0.016f : Math.max(0.004f, Math.min(0.06f, (now - lastTickMs) * 0.001f));
                lastTickMs = now;
                boolean recActive = !paused && (Math.abs(recenterRemX) > 0.008f || Math.abs(recenterRemY) > 0.008f);
                if (recActive) {
                    float step = 0.72f * dt;
                    if (Math.abs(recenterRemX) <= step) recenterRemX = 0f;
                    else recenterRemX -= Math.copySign(step, recenterRemX);
                    if (Math.abs(recenterRemY) <= step) recenterRemY = 0f;
                    else recenterRemY -= Math.copySign(step, recenterRemY);
                } else if (!paused) {
                    float curRx = clamp((usePhoneGyro ? gx : 0f) + extRx);
                    float curRy = clamp((usePhoneGyro ? gy : 0f) + extRy);
                    if (Math.abs(curRx) > 0.02f) accumRx = Math.max(-3.2f, Math.min(3.2f, accumRx + curRx * dt));
                    if (Math.abs(curRy) > 0.02f) accumRy = Math.max(-1.6f, Math.min(1.6f, accumRy + curRy * dt));
                }
                boolean phoneNz = !paused && usePhoneGyro && (gx != 0f || gy != 0f);
                boolean extNz = !paused && extActive && (extLx != 0f || extLy != 0f || extRx != 0f || extRy != 0f
                        || extRTrig > 0f || extLTrig > 0f);
                boolean nz = phoneNz || extNz || recActive;
                send = nz || lastNonZero;
                lastNonZero = nz;
            }
            if (send) sendCurrent();
            h.postDelayed(this, 16);
        }
    };

    void start() {
        if (running) return;
        running = true;
        if (gyro != null) {
            sm.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME, h);
        }
        h.post(tick);
    }

    void stop() {
        if (!running) return;
        running = false;
        if (gyro != null) sm.unregisterListener(this);
        h.removeCallbacks(tick);
        synchronized (this) {
            gx = 0f; gy = 0f;
            extLx = extLy = extRx = extRy = extRTrig = extLTrig = 0f;
            extActive = false;
            lastNonZero = false;
        }
        requestSend();
    }

    void release() {
        running = false;
        if (gyro != null) sm.unregisterListener(this);
        h.removeCallbacksAndMessages(null);
        ht.quitSafely();
    }

    @Override public void onSensorChanged(SensorEvent e) {
        if (!running || !usePhoneGyro) return;
        int rot = Compat.displayRotation(ctx);
        float vx = e.values[0], vy = e.values[1];
        float sx, sy;
        if (rot == Surface.ROTATION_90) { sx = -vy; sy = vx; }
        else if (rot == Surface.ROTATION_270) { sx = vy; sy = -vx; }
        else { sx = vx; sy = vy; }
        float yaw = sy;
        float pitch = sx;
        float hx = -yaw * (invH ? -1f : 1f);
        float hy = -pitch * (invV ? -1f : 1f);
        float nx = shape(hx), ny = shape(hy);
        Debug.gyroEvents++;
        Debug.lastGx = nx; Debug.lastGy = ny; Debug.lastYaw = yaw; Debug.lastPitch = pitch;
        synchronized (this) { gx = nx; gy = ny; }
    }

    private float shape(float r) {
        float a = Math.abs(r);
        if (a < RATE_DZ) return 0f;
        float s = gameDz + (a - RATE_DZ) * gain * (1f - gameDz);
        if (s > 1f) s = 1f;
        return r < 0 ? -s : s;
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) { }
}
