package com.cardboardsbs;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Стабильный нативный BLE-драйвер Samsung Gear VR Controller (SM-R324 / SM-R325) для любых Android 8–17:
 * - Все операции BluetoothGatt строго сериализованы на главном потоке (защита от гонок и ошибок status=133/8).
 * - Автоматически запрашивает CONNECTION_PRIORITY_HIGH и MTU=247 (полные 60-байтные пакеты без обрезки до 20 Б),
 *   выдерживает паузу 450 мс после подключения, чтобы Android успел завершить шифрование сопряжения (SMP).
 * - 6 щадящих режимов связи с автоподбором и запоминанием стабильного, без спама keepalive.
 * - Надёжная калибровка: быстрый ноль покоя (2 с) и 3-шаговый мастер (оси + гироскоп + масштаб) с медианной
 *   фильтрацией выбросов и без ложных отказов от заводского смещения гироскопа.
 */
@SuppressLint("MissingPermission")
final class GearVrController {

    interface Listener {
        void onStateChanged(int state, String message);
        void onButtonEvent(int btnMask, boolean down);
        void onTouchScroll(float deltaY, float deltaX);
    }

    interface WizardCallback {
        void onStepMessage(String msg, boolean isError, boolean finished);
    }

    static final UUID SERVICE_UUID     = UUID.fromString("4f63756c-7573-2054-6872-65656d6f7465"); // "Oculus Threemote"
    static final UUID NOTIFY_CHAR_UUID = UUID.fromString("c8c51726-81bc-483b-a052-f7a14ea3d281");
    static final UUID WRITE_CHAR_UUID  = UUID.fromString("c8c51726-81bc-483b-a052-f7a14ea3d282");
    static final UUID CCCD_UUID        = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    static final byte[] CMD_OFF         = new byte[]{0x00, 0x00};
    static final byte[] CMD_SENSOR      = new byte[]{0x01, 0x00};
    static final byte[] CMD_KEEPALIVE   = new byte[]{0x04, 0x00};
    static final byte[] CMD_LPM_DISABLE = new byte[]{0x07, 0x00}; // Отключение Low Power Mode (убирает сон через 10-20с!)
    static final byte[] CMD_VR_MODE     = new byte[]{0x08, 0x00}; // Высокочастотный VR-режим (~68 Гц)

    static final int BTN_TRIGGER = 0x01;
    static final int BTN_HOME    = 0x02;
    static final int BTN_BACK    = 0x04;
    static final int BTN_TOUCH   = 0x08;
    static final int BTN_VOL_UP  = 0x10;
    static final int BTN_VOL_DN  = 0x20;

    static final int STATE_IDLE = 0;
    static final int STATE_SCANNING = 1;
    static final int STATE_CONNECTING = 2;
    static final int STATE_CONNECTED = 3;
    static final int STATE_ERROR = 4;

    static final class ConnVariant {
        final String name;
        final boolean noResponse;
        final int startKind; // 0=LPM_OFF+VR+SENSOR, 1=VR+SENSOR, 2=LPM_OFF+SENSOR, 3=SENSOR+VR
        final int keepMs;
        final int settleMs;
        final boolean reqHighPrio;
        ConnVariant(String name, boolean noResponse, int startKind, int keepMs, int settleMs, boolean reqHighPrio) {
            this.name = name; this.noResponse = noResponse; this.startKind = startKind;
            this.keepMs = keepMs; this.settleMs = settleMs; this.reqHighPrio = reqHighPrio;
        }
    }

    // Официальная стабильная последовательность для Gear VR (отключение LPM 0x07 + VR 0x08 + Sensor 0x01 + keepalive с ACK)
    static final ConnVariant[] VARS = {
            new ConnVariant("VR+LPMoff + res + keep 2.5s",   false, 0, 2500,   0, false),
            new ConnVariant("VR+LPMoff + nores + keep 2.5s", true,  0, 2500,   0, false),
            new ConnVariant("VR+LPMoff + res + HIGH",        false, 0, 2500,   0, true),
            new ConnVariant("Sensor+VR + res + keep 2s",     false, 3, 2000, 150, false),
            new ConnVariant("LPMoff+Sensor + res + keep 3s", false, 2, 3000, 200, false),
            new ConnVariant("VR+LPMoff + settle 700ms",      false, 0, 2000, 700, false),
    };

    private static final float GYRO_LSB = 14.285f;
    private static final float DEG_TO_RAD = (float) (Math.PI / 180.0);

    private static final class PendingWrite {
        final boolean isDescriptor;
        final boolean isKeepalive;
        final BluetoothGattDescriptor desc;
        final byte[] value;
        final boolean noResponse;
        PendingWrite(BluetoothGattDescriptor desc, byte[] value) {
            this.isDescriptor = true; this.isKeepalive = false;
            this.desc = desc; this.value = value; this.noResponse = false;
        }
        PendingWrite(byte[] value, boolean noResponse, boolean isKeepalive) {
            this.isDescriptor = false; this.isKeepalive = isKeepalive;
            this.desc = null; this.value = value; this.noResponse = noResponse;
        }
    }

    private final Context ctx;
    private final Handler mainH = new Handler(Looper.getMainLooper());
    private volatile Listener listener;

    private BluetoothAdapter adapter;
    private BluetoothLeScanner scanner;
    private BluetoothDevice lastDevice;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic notifyChar;
    private BluetoothGattCharacteristic writeChar;

    private final ArrayDeque<PendingWrite> writeQueue = new ArrayDeque<>();
    private boolean writeInFlight = false;
    private boolean mtuDone = false;

    private final ArrayDeque<String> connLog = new ArrayDeque<>();
    private final long logT0 = SystemClock.uptimeMillis();

    private volatile int state = STATE_IDLE;
    private volatile String statusText = "";
    private volatile String deviceName = "";
    private volatile int variantIdx = 0;
    private volatile boolean savedWinner = false;
    private volatile boolean userStopped = false;
    private volatile int negotiatedMtu = 23;
    private volatile int lastPktLen = 0;
    private volatile int bondState = BluetoothDevice.BOND_NONE;
    private int reconnectAttempt = 0;

    private volatile int packetCount = 0;
    private volatile int pktHz = 0;
    private long hzWinStartMs = 0L;
    private int hzWinCount = 0;
    private volatile long firstPktMs = 0L;
    private volatile long lastPktMs = 0L;
    private volatile long lastShortPokeMs = 0L;
    private int watchPokeStage = 0;

    private volatile int buttons = 0;
    private volatile int rawTouchX = 0, rawTouchY = 0;
    private volatile boolean touching = false;
    private volatile float touchX = 0f, touchY = 0f;
    private volatile int tempC = 0;
    private volatile float accNorm = 0f;
    private volatile float magX = 0f, magY = 0f, magZ = 0f;
    private volatile float yaw = 0f, pitch = 0f, roll = 0f;
    private volatile float rateYaw = 0f, ratePitch = 0f, rateRoll = 0f;
    private volatile float rawGx = 0f, rawGy = 0f, rawGz = 0f;
    private volatile String tailHex = "";

    // Калибровка из Prefs
    private volatile float aLsb = 2048f;
    private volatile float biasX, biasY, biasZ;
    private volatile boolean invYaw, invPitch, invRoll;
    private volatile float sens = 1.0f;
    private volatile boolean tpInvX, tpInvY, tpSwapXY;
    private volatile float tpMinX = 0f, tpMaxX = 315f, tpMinY = 0f, tpMaxY = 315f;
    private final int[] mapIdx = {0, 1, 2};
    private final float[] mapSign = {1f, 1f, 1f};
    private volatile String axisMapStr = "+x,+y,+z";

    // Кватернион [w, x, y, z] + смещение yaw (off) + ZUPT
    private final Object imuLock = new Object();
    private float qw = 1f, qx = 0f, qy = 0f, qz = 0f;
    private float ow = 1f, ox = 0f, oy = 0f, oz = 0f;
    private int fastFrames = 60;
    private boolean autoCenter = true;
    private int stillFrames = 0;
    private long lastPacketNs = 0L;

    // Мастер калибровки (поддерживает как 3-шаговую калибровку осей, так и быстрый ноль за 2 с)
    private volatile boolean wizActive = false;
    private boolean wizQuickZeroOnly = false;
    private int wizStep = 0;
    private long wizT0 = 0L;
    private long wizLastProgressMs = 0L;
    private final List<float[]> wizAccSamples = new ArrayList<>(256);
    private final List<float[]> wizGyrSamples = new ArrayList<>(256);
    private final double[] wizA1 = new double[3];
    private final double[] wizStep1Bias = new double[3];
    private WizardCallback wizCb;

    // Калибровка границ тачпада
    private volatile boolean calTpActive = false;
    private float calTpMinX = 999f, calTpMaxX = -1f, calTpMinY = 999f, calTpMaxY = -1f;
    private int calTpSamples = 0;

    private boolean prevTouching = false;
    private float lastSwipeX = 0f, lastSwipeY = 0f;
    private int prevButtons = 0;
    private boolean scanning = false;
    private volatile boolean released = false;

    private final Runnable writeTimeoutTask = () -> {
        synchronized (writeQueue) { writeInFlight = false; }
        drainWriteQueue();
    };

    private final Runnable mtuFallbackTask = () -> {
        BluetoothGatt g = gatt;
        if (released || g == null || mtuDone) return;
        mtuDone = true;
        addLog("MTU таймаут -> discoverServices");
        try { g.discoverServices(); } catch (Throwable ignored) { }
    };

    private final Runnable keepAliveTask = new Runnable() {
        @Override public void run() {
            if (released || state != STATE_CONNECTED) return;
            ConnVariant v = VARS[variantIdx];
            if (v.keepMs > 0) {
                enqueueCommand(CMD_KEEPALIVE, v.noResponse, true);
                mainH.postDelayed(this, v.keepMs);
            }
        }
    };

    private final Runnable watchdogTask = new Runnable() {
        @Override public void run() {
            if (released || state != STATE_CONNECTED) return;
            long now = SystemClock.uptimeMillis();
            if (firstPktMs > 0L && !savedWinner && now - firstPktMs > 20_000L && Prefs.gvrConnMode(ctx) < 0) {
                savedWinner = true;
                Prefs.setGvrWinner(ctx, variantIdx);
                addLog("Режим " + (variantIdx + 1) + " стабилен 20с — запомнен");
            }
            long gap = now - lastPktMs;
            if (gap < 2000L) {
                watchPokeStage = 0;
            } else if (gap >= 2200L && watchPokeStage == 0) {
                watchPokeStage = 1;
                ConnVariant v = VARS[variantIdx];
                addLog("Тишина " + (gap / 1000) + "с -> LPMoff+VR+Sensor");
                enqueueStartSequence(v);
            } else if (gap >= 5200L && watchPokeStage == 1) {
                watchPokeStage = 2;
                ConnVariant v = VARS[variantIdx];
                addLog("Тишина " + (gap / 1000) + "с -> принуд. ACK старт");
                enqueueCommand(CMD_KEEPALIVE, false, false);
                enqueueCommand(CMD_LPM_DISABLE, false, false);
                enqueueCommand(CMD_VR_MODE, false, false);
                enqueueCommand(CMD_SENSOR, false, false);
            } else if (gap >= 9000L && gatt != null) {
                addLog("Пакетов нет 9с (len=" + lastPktLen + ", mtu=" + negotiatedMtu + ") -> переподключение");
                watchPokeStage = 0;
                try { gatt.disconnect(); } catch (Throwable ignored) { }
                return;
            }
            mainH.postDelayed(this, 800L);
        }
    };

    private final Runnable stopScanTask = () -> {
        if (scanning) {
            stopScan();
            if (state == STATE_SCANNING) {
                setState(STATE_ERROR, T.t("Gear VR Controller не найден. Удержи Home для сопряжения."));
            }
        }
    };

    private final Runnable reconnectTask = () -> {
        if (released || userStopped || lastDevice == null) return;
        if (state == STATE_CONNECTED || state == STATE_CONNECTING) return;
        connectDeviceOnMain(lastDevice);
    };

    GearVrController(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        reloadCalibration();
        try {
            BluetoothManager bm = (BluetoothManager) this.ctx.getSystemService(Context.BLUETOOTH_SERVICE);
            if (bm != null) adapter = bm.getAdapter();
        } catch (Throwable ignored) { }
    }

    void reloadCalibration() {
        aLsb = clamp(Prefs.gvrALsb(ctx), 1000f, 4000f);
        biasX = Prefs.gvrBiasX(ctx);
        biasY = Prefs.gvrBiasY(ctx);
        biasZ = Prefs.gvrBiasZ(ctx);
        invYaw = Prefs.gvrInvYaw(ctx);
        invPitch = Prefs.gvrInvPitch(ctx);
        invRoll = Prefs.gvrInvRoll(ctx);
        sens = clamp(Prefs.gvrSens(ctx), 0.5f, 2.0f);
        tpInvX = Prefs.gvrTpInvX(ctx);
        tpInvY = Prefs.gvrTpInvY(ctx);
        tpSwapXY = Prefs.gvrTpSwap(ctx);
        tpMinX = Prefs.gvrTpMinX(ctx);
        tpMaxX = Prefs.gvrTpMaxX(ctx);
        tpMinY = Prefs.gvrTpMinY(ctx);
        tpMaxY = Prefs.gvrTpMaxY(ctx);
        if (tpMaxX - tpMinX < 40f) { tpMinX = 0f; tpMaxX = 315f; }
        if (tpMaxY - tpMinY < 40f) { tpMinY = 0f; tpMaxY = 315f; }
        parseAxisMap(Prefs.gvrAxisMap(ctx));
    }

    private void parseAxisMap(String s) {
        axisMapStr = (s == null || s.isEmpty()) ? "+x,+y,+z" : s;
        String[] parts = axisMapStr.split(",");
        if (parts.length != 3) {
            mapIdx[0] = 0; mapIdx[1] = 1; mapIdx[2] = 2;
            mapSign[0] = mapSign[1] = mapSign[2] = 1f;
            axisMapStr = "+x,+y,+z";
            return;
        }
        for (int i = 0; i < 3; i++) {
            String p = parts[i].trim().toLowerCase(Locale.US);
            mapSign[i] = p.startsWith("-") ? -1f : 1f;
            char ch = p.isEmpty() ? 'x' : p.charAt(p.length() - 1);
            mapIdx[i] = (ch == 'y') ? 1 : (ch == 'z' ? 2 : 0);
        }
    }

    static String[] requiredPermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            return new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT};
        }
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    static boolean hasPermissions(Context c) {
        for (String p : requiredPermissions()) {
            if (c.checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return false;
        }
        return true;
    }

    static boolean isBluetoothEnabled(Context c) {
        try {
            BluetoothManager bm = (BluetoothManager) c.getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter a = bm != null ? bm.getAdapter() : null;
            return a != null && a.isEnabled();
        } catch (Throwable ignored) {
            return false;
        }
    }

    void setListener(Listener l) { listener = l; }

    int getState() { return state; }
    boolean isConnected() { return state == STATE_CONNECTED && packetCount > 0; }
    boolean isGattConnected() { return state == STATE_CONNECTED; }
    String getStatusText() { return statusText; }
    String getDeviceName() { return deviceName; }
    int getVariantIndex() { return variantIdx; }
    int getPacketCount() { return packetCount; }
    int getPacketHz() { return pktHz; }
    int getNegotiatedMtu() { return negotiatedMtu; }
    int getLastPacketLen() { return lastPktLen; }
    boolean isBonded() { return bondState == BluetoothDevice.BOND_BONDED; }
    int getButtons() { return buttons; }
    int getRawTouchX() { return rawTouchX; }
    int getRawTouchY() { return rawTouchY; }
    boolean isTouching() { return touching; }
    float getTouchX() { return touchX; }
    float getTouchY() { return touchY; }
    int getTempC() { return tempC; }
    float getAccNorm() { return accNorm; }
    String getAxisMapStr() { return axisMapStr; }
    String getTailHex() { return tailHex; }
    boolean isWizardActive() { return wizActive; }
    boolean isCalibratingTouchpad() { return calTpActive; }
    int getTouchpadCalSamples() { return calTpSamples; }
    String getTouchpadCalPreview() {
        if (calTpSamples == 0) return "—";
        return String.format(Locale.US, "X:[%.0f..%.0f] Y:[%.0f..%.0f]", calTpMinX, calTpMaxX, calTpMinY, calTpMaxY);
    }

    String getLogText() {
        synchronized (connLog) {
            if (connLog.isEmpty()) return "";
            StringBuilder sb = new StringBuilder();
            for (String s : connLog) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(s);
            }
            return sb.toString();
        }
    }

    private void addLog(String m) {
        String line = String.format(Locale.US, "%.1fs %s", (SystemClock.uptimeMillis() - logT0) * 0.001f, m);
        synchronized (connLog) {
            connLog.addLast(line);
            while (connLog.size() > 22) connLog.removeFirst();
        }
    }

    void getRawGyro(float[] out3) { out3[0] = rawGx; out3[1] = rawGy; out3[2] = rawGz; }
    void getBias(float[] out3) { out3[0] = biasX; out3[1] = biasY; out3[2] = biasZ; }
    void getMag(float[] out3) { out3[0] = magX; out3[1] = magY; out3[2] = magZ; }

    void getEuler(float[] out3) {
        synchronized (imuLock) {
            out3[0] = yaw * (invYaw ? -1f : 1f);
            out3[1] = pitch * (invPitch ? -1f : 1f);
            out3[2] = roll * (invRoll ? -1f : 1f);
        }
    }

    void getAngularRate(float[] out3) {
        out3[0] = rateYaw * (invYaw ? -1f : 1f) * sens;
        out3[1] = ratePitch * (invPitch ? -1f : 1f) * sens;
        out3[2] = rateRoll * (invRoll ? -1f : 1f) * sens;
    }

    void recenter() {
        synchronized (imuLock) {
            setYawOffsetLocked();
            updateEulerLocked();
        }
    }

    /** Инициирует системное Bluetooth-сопряжение (Bond), если контроллер ещё не сопряжён. */
    boolean requestBond() {
        BluetoothDevice d = lastDevice;
        if (d == null) return false;
        try {
            if (d.getBondState() == BluetoothDevice.BOND_NONE) {
                addLog("Запрос сопряжения createBond()…");
                return d.createBond();
            }
        } catch (Throwable ignored) { }
        return false;
    }

    // ---------------- Калибровка: быстрый ноль (2 с) и 3-шаговый мастер (оси + гироскоп) ----------------

    /** Быстрая калибровка нуля гироскопа + масштаба акселерометра (2 с, без наклонов). */
    void startQuickZeroCalibration(WizardCallback cb) {
        wizCb = cb;
        wizQuickZeroOnly = true;
        startWizardStep(0, null);
    }

    /** Полная 3-шаговая автокалибровка осей, смещения гироскопа и направления вперёд. */
    void startWizard(WizardCallback cb) {
        wizCb = cb;
        wizQuickZeroOnly = false;
        startWizardStep(0, null);
    }

    void cancelWizard() {
        wizActive = false;
        wizCb = null;
        synchronized (wizAccSamples) {
            wizAccSamples.clear();
            wizGyrSamples.clear();
        }
    }

    private void startWizardStep(int step, String prefix) {
        wizStep = step;
        wizT0 = SystemClock.uptimeMillis();
        wizLastProgressMs = 0L;
        synchronized (wizAccSamples) {
            wizAccSamples.clear();
            wizGyrSamples.clear();
        }
        wizActive = true;
        String stepText;
        if (wizQuickZeroOnly) {
            stepText = T.t("Не двигай контроллер 2 секунды (измеряю ноль гироскопа)…");
        } else if (step == 0) {
            stepText = T.t("Шаг 1/3: положи или держи контроллер ровно тачпадом вверх (2.5 с)…");
        } else if (step == 1) {
            stepText = T.t("Шаг 2/3: приподними нос (тачпад) вверх ~45° и держи (2.5 с)…");
        } else {
            stepText = T.t("Шаг 3/3: верни контроллер ровно прямо (как в шаге 1) (2.5 с)…");
        }
        final String full = (prefix != null && !prefix.isEmpty()) ? (prefix + "\n" + stepText) : stepText;
        addLog(wizQuickZeroOnly ? "Калибровка нуля" : ("Калибровка: шаг " + (step + 1)));
        final WizardCallback cb = wizCb;
        if (cb != null) mainH.post(() -> cb.onStepMessage(full, prefix != null, false));
    }

    private void feedWizard(long nowMs, float[] accRaw, float[] gyrRad) {
        long el = nowMs - wizT0;
        long settleMs = wizQuickZeroOnly ? 500L : 850L;
        long totalMs = wizQuickZeroOnly ? 2200L : 2900L;

        if (el >= settleMs) {
            synchronized (wizAccSamples) {
                if (wizAccSamples.size() < 260) {
                    wizAccSamples.add(new float[]{accRaw[0], accRaw[1], accRaw[2]});
                    wizGyrSamples.add(new float[]{gyrRad[0], gyrRad[1], gyrRad[2]});
                }
            }
        }
        if (el < totalMs) {
            if (nowMs - wizLastProgressMs > 300L) {
                wizLastProgressMs = nowMs;
                int pct = (int) Math.min(99, (el * 100L) / totalMs);
                final String pMsg = (wizQuickZeroOnly ? T.t("Калибровка нуля: ") : (T.t("Шаг ") + (wizStep + 1) + "/3: "))
                        + pct + "%";
                final WizardCallback cb = wizCb;
                if (cb != null) mainH.post(() -> cb.onStepMessage(pMsg, false, false));
            }
            return;
        }

        List<float[]> aList;
        List<float[]> gList;
        synchronized (wizAccSamples) {
            aList = new ArrayList<>(wizAccSamples);
            gList = new ArrayList<>(wizGyrSamples);
            wizAccSamples.clear();
            wizGyrSamples.clear();
        }
        int n = gList.size();
        if (n < 8) {
            wizActive = false;
            WizardCallback cb = wizCb; wizCb = null;
            if (cb != null) mainH.post(() -> cb.onStepMessage(T.t("Мало данных для калибровки — повтори"), true, true));
            return;
        }

        // Усечённое среднее (отбрасываем по 15% крайних выбросов — одиночный сбой пакета не срывает калибровку!)
        double[] am = trimmedMean3(aList);
        double[] gm = trimmedMean3(gList);

        // Считаем устойчивый разброс (MAD -> sigma) вокруг медианы/среднего, без учёта постоянного заводского смещения!
        double spread = robustSpread3(gList, gm);
        double maxSpread = (wizStep == 0) ? 0.22 : 0.28; // ~12–16 °/с (комфортно даже в руках, отсекает реальное вращение)

        // Для шага 1 постоянное смещение (gm) — это и есть искомый bias (отбрасываем только если контроллер реально крутят > 150°/с).
        // Для шагов 2 и 3 вычитаем уже измеренный bias из шага 1!
        double relMag;
        if (wizStep == 0) {
            relMag = Math.sqrt(gm[0] * gm[0] + gm[1] * gm[1] + gm[2] * gm[2]);
            if (spread > maxSpread || relMag > 2.6) {
                String why = String.format(Locale.US, T.t("Шум %.1f°/с — держи ровнее."), spread * 57.3);
                startWizardStep(0, why);
                return;
            }
        } else {
            double dx = gm[0] - wizStep1Bias[0], dy = gm[1] - wizStep1Bias[1], dz = gm[2] - wizStep1Bias[2];
            relMag = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (spread > maxSpread || relMag > 0.45) {
                String why = String.format(Locale.US, T.t("Движение %.1f°/с — держи ровнее."), Math.max(spread, relMag) * 57.3);
                startWizardStep(wizStep, why);
                return;
            }
        }

        if (wizStep == 0) {
            wizA1[0] = am[0]; wizA1[1] = am[1]; wizA1[2] = am[2];
            wizStep1Bias[0] = gm[0]; wizStep1Bias[1] = gm[1]; wizStep1Bias[2] = gm[2];
            biasX = (float) gm[0]; biasY = (float) gm[1]; biasZ = (float) gm[2];
            Prefs.setGvrBias(ctx, biasX, biasY, biasZ);

            float rawAcc = (float) Math.sqrt(am[0] * am[0] + am[1] * am[1] + am[2] * am[2]);
            if (Math.abs(rawAcc / aLsb - 1f) > 0.08f && rawAcc > 1200f && rawAcc < 3500f) {
                aLsb = rawAcc;
                Prefs.setGvrALsb(ctx, aLsb);
                addLog("aLsb -> " + Math.round(aLsb));
            }

            if (wizQuickZeroOnly) {
                wizActive = false;
                synchronized (imuLock) {
                    setYawOffsetLocked();
                    updateEulerLocked();
                }
                final String okMsg = String.format(Locale.US,
                        T.t("Ноль гироскопа сохранён ✓ bias=(%.1f, %.1f, %.1f)°/с"),
                        biasX * 57.3f, biasY * 57.3f, biasZ * 57.3f);
                addLog("Ноль откалиброван");
                WizardCallback cb = wizCb; wizCb = null;
                if (cb != null) mainH.post(() -> cb.onStepMessage(okMsg, false, true));
                return;
            }

            startWizardStep(1, null);
            return;
        }

        if (wizStep == 1) {
            double n1 = Math.sqrt(wizA1[0] * wizA1[0] + wizA1[1] * wizA1[1] + wizA1[2] * wizA1[2]);
            double n2 = Math.sqrt(am[0] * am[0] + am[1] * am[1] + am[2] * am[2]);
            double[] u1 = {wizA1[0] / n1, wizA1[1] / n1, wizA1[2] / n1};
            double[] u2 = {am[0] / n2, am[1] / n2, am[2] / n2};
            double[] d = {u2[0] - u1[0], u2[1] - u1[1], u2[2] - u1[2]};
            double dy = d[0] * u1[0] + d[1] * u1[1] + d[2] * u1[2];
            double[] fv = {d[0] - dy * u1[0], d[1] - dy * u1[1], d[2] - dy * u1[2]};
            double fn = Math.sqrt(fv[0] * fv[0] + fv[1] * fv[1] + fv[2] * fv[2]);
            if (fn < 0.22) {
                wizActive = false;
                WizardCallback cb = wizCb; wizCb = null;
                if (cb != null) mainH.post(() -> cb.onStepMessage(T.t("Наклон слишком мал — подними нос контроллера сильнее (~45°)"), true, true));
                return;
            }
            int[] ys = snapAxis(u1);
            int[] zs = snapAxis(new double[]{-fv[0], -fv[1], -fv[2]});
            if (axisIndex(ys) == axisIndex(zs)) {
                wizActive = false;
                WizardCallback cb = wizCb; wizCb = null;
                if (cb != null) mainH.post(() -> cb.onStepMessage(T.t("Оси не определились — наклоняй строго вверх вдоль корпуса"), true, true));
                return;
            }
            int[] xs = {
                    ys[1] * zs[2] - ys[2] * zs[1],
                    ys[2] * zs[0] - ys[0] * zs[2],
                    ys[0] * zs[1] - ys[1] * zs[0]
            };
            String newMap = axisLabel(xs) + "," + axisLabel(ys) + "," + axisLabel(zs);
            Prefs.setGvrAxisMap(ctx, newMap);
            parseAxisMap(newMap);
            addLog("Авто-оси: " + newMap);
            synchronized (imuLock) {
                qw = 1f; qx = 0f; qy = 0f; qz = 0f;
                ow = 1f; ox = 0f; oy = 0f; oz = 0f;
                fastFrames = 60;
                autoCenter = false;
            }
            startWizardStep(2, null);
            return;
        }

        wizActive = false;
        synchronized (imuLock) {
            setYawOffsetLocked();
            updateEulerLocked();
        }
        final String doneMsg = String.format(Locale.US,
                T.t("Калибровка готова ✓ Оси: %s | bias=(%.1f,%.1f,%.1f)°/с"),
                axisMapStr, biasX * 57.3f, biasY * 57.3f, biasZ * 57.3f);
        addLog("Калибровка готова: " + axisMapStr);
        WizardCallback cb = wizCb; wizCb = null;
        if (cb != null) mainH.post(() -> cb.onStepMessage(doneMsg, false, true));
    }

    private static double[] trimmedMean3(List<float[]> list) {
        int n = list.size();
        int cut = Math.max(0, Math.min(n / 6, (int) (n * 0.15)));
        double[] out = new double[3];
        float[] col = new float[n];
        for (int ax = 0; ax < 3; ax++) {
            for (int i = 0; i < n; i++) col[i] = list.get(i)[ax];
            Arrays.sort(col);
            double sum = 0.0;
            int cnt = Math.max(1, n - 2 * cut);
            for (int i = cut; i < n - cut; i++) sum += col[i];
            out[ax] = sum / cnt;
        }
        return out;
    }

    private static double robustSpread3(List<float[]> list, double[] center) {
        int n = list.size();
        float[] dev = new float[n];
        for (int i = 0; i < n; i++) {
            float[] v = list.get(i);
            double dx = v[0] - center[0], dy = v[1] - center[1], dz = v[2] - center[2];
            dev[i] = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        }
        Arrays.sort(dev);
        // 80-й перцентиль отклонения: устойчив к 1–2 шумным пакетам, но точно ловит реальное движение!
        return dev[Math.min(n - 1, (int) (n * 0.80))];
    }

    private static int[] snapAxis(double[] v) {
        int best = 0;
        for (int i = 1; i < 3; i++) if (Math.abs(v[i]) > Math.abs(v[best])) best = i;
        int[] e = {0, 0, 0};
        e[best] = v[best] < 0 ? -1 : 1;
        return e;
    }

    private static int axisIndex(int[] e) {
        for (int i = 0; i < 3; i++) if (e[i] != 0) return i;
        return 0;
    }

    private static String axisLabel(int[] e) {
        int i = axisIndex(e);
        return (e[i] < 0 ? "-" : "+") + "xyz".charAt(i);
    }

    // ---------------- Калибровка границ тачпада ----------------

    void startTouchpadCalibration() {
        calTpMinX = 999f; calTpMaxX = -1f;
        calTpMinY = 999f; calTpMaxY = -1f;
        calTpSamples = 0;
        calTpActive = true;
    }

    boolean finishTouchpadCalibration() {
        calTpActive = false;
        if (calTpSamples >= 8 && calTpMaxX - calTpMinX >= 60f && calTpMaxY - calTpMinY >= 60f) {
            Prefs.setGvrTpRange(ctx, calTpMinX, calTpMaxX, calTpMinY, calTpMaxY);
            reloadCalibration();
            return true;
        }
        return false;
    }

    // ---------------- Подключение и перебор режимов связи (строго на mainH!) ----------------

    void startConnect(final boolean allowScan) {
        mainH.post(() -> startConnectOnMain(allowScan));
    }

    private void startConnectOnMain(boolean allowScan) {
        released = false;
        userStopped = false;
        reconnectAttempt = 0;
        if (!hasPermissions(ctx)) {
            setState(STATE_ERROR, T.t("Нужно разрешение Bluetooth для Gear VR"));
            return;
        }
        if (adapter == null || !adapter.isEnabled()) {
            setState(STATE_ERROR, T.t("Включи Bluetooth на телефоне"));
            return;
        }
        if (state == STATE_CONNECTED || state == STATE_CONNECTING) return;

        int forced = Prefs.gvrConnMode(ctx);
        if (forced >= 0 && forced < VARS.length) {
            variantIdx = forced;
        } else {
            int win = Prefs.gvrWinner(ctx);
            variantIdx = (win >= 0 && win < VARS.length) ? win : 0;
        }

        String savedAddr = Prefs.gearVrAddr(ctx);
        try {
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded != null) {
                BluetoothDevice target = null;
                for (BluetoothDevice d : bonded) {
                    String name = safeName(d);
                    if (!savedAddr.isEmpty() && savedAddr.equalsIgnoreCase(d.getAddress())) { target = d; break; }
                    if (isGearVrName(name)) { target = d; break; }
                }
                if (target != null) {
                    connectDeviceOnMain(target);
                    return;
                }
            }
        } catch (Throwable ignored) { }

        // Даже если контроллер NoBond (подключался напрямую по BLE без системного сопряжения),
        // подключаемся напрямую по сохранённому MAC-адресу!
        if (!savedAddr.isEmpty()) {
            try {
                BluetoothDevice remote = adapter.getRemoteDevice(savedAddr);
                if (remote != null) {
                    addLog("Прямое подключение по MAC " + savedAddr);
                    connectDeviceOnMain(remote);
                    return;
                }
            } catch (Throwable ignored) { }
        }

        if (!allowScan) {
            setState(STATE_IDLE, T.t("Gear VR Controller не сопряжён"));
            return;
        }
        startScan();
    }

    private void startScan() {
        try {
            scanner = adapter.getBluetoothLeScanner();
            if (scanner == null) {
                setState(STATE_ERROR, T.t("BLE-сканер недоступен"));
                return;
            }
            stopScan();
            scanning = true;
            setState(STATE_SCANNING, T.t("Поиск Gear VR Controller (нажми Home)…"));
            addLog("BLE скан…");
            ScanSettings ss = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build();
            scanner.startScan(null, ss, scanCb);
            mainH.removeCallbacks(stopScanTask);
            mainH.postDelayed(stopScanTask, 16_000L);
        } catch (Throwable t) {
            scanning = false;
            setState(STATE_ERROR, "BLE: " + t.getClass().getSimpleName());
        }
    }

    private void stopScan() {
        mainH.removeCallbacks(stopScanTask);
        if (scanning && scanner != null) {
            try { scanner.stopScan(scanCb); } catch (Throwable ignored) { }
        }
        scanning = false;
    }

    private final ScanCallback scanCb = new ScanCallback() {
        @Override public void onScanResult(int callbackType, ScanResult result) {
            if (released || result == null || result.getDevice() == null) return;
            BluetoothDevice dev = result.getDevice();
            String name = safeName(dev);
            if (name.isEmpty() && result.getScanRecord() != null && result.getScanRecord().getDeviceName() != null) {
                name = result.getScanRecord().getDeviceName();
            }
            boolean matchUuid = false;
            if (result.getScanRecord() != null && result.getScanRecord().getServiceUuids() != null) {
                for (android.os.ParcelUuid pu : result.getScanRecord().getServiceUuids()) {
                    if (SERVICE_UUID.equals(pu.getUuid())) { matchUuid = true; break; }
                }
            }
            if (isGearVrName(name) || matchUuid) {
                final String foundName = name;
                mainH.post(() -> {
                    if (released || !scanning) return;
                    stopScan();
                    addLog("Найден " + (foundName.isEmpty() ? dev.getAddress() : foundName));
                    connectDeviceOnMain(dev);
                });
            }
        }
    };

    private void connectDeviceOnMain(BluetoothDevice dev) {
        stopScan();
        mainH.removeCallbacks(reconnectTask);
        closeGattOnMain(false);
        lastDevice = dev;
        bondState = safeBondState(dev);
        deviceName = safeName(dev);
        if (deviceName.isEmpty()) deviceName = "Gear VR Controller";
        Prefs.setGearVrAddr(ctx, dev.getAddress());
        setState(STATE_CONNECTING, T.t("Подключаюсь к ") + deviceName + "…");
        addLog("connectGatt (M" + (variantIdx + 1) + ": " + VARS[variantIdx].name
                + ", bond=" + (bondState == BluetoothDevice.BOND_BONDED ? "OK" : "NONE") + ")");
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                gatt = dev.connectGatt(ctx, false, gattCb, BluetoothDevice.TRANSPORT_LE);
            } else {
                gatt = dev.connectGatt(ctx, false, gattCb);
            }
        } catch (Throwable t) {
            setState(STATE_ERROR, "GATT: " + t.getClass().getSimpleName());
        }
    }

    private final BluetoothGattCallback gattCb = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (released) return;
            mainH.post(() -> {
                if (released || g != gatt) return;
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    bondState = safeBondState(g.getDevice());
                    negotiatedMtu = 23;
                    mtuDone = false;
                    setState(STATE_CONNECTING, T.t("Настройка канала Gear VR…"));
                    addLog("GATT connected (st=" + status + "), пауза 450мс…");
                    // Не вызываем requestConnectionPriority(HIGH) до discoverServices — на Xiaomi/MediaTek это ломает BLE-интервал!

                    // Пауза 450мс перед MTU/discoverServices — даёт Android завершить SMP-шифрование без обрыва!
                    mainH.postDelayed(() -> {
                        if (released || g != gatt) return;
                        boolean mtuReq = false;
                        try { mtuReq = g.requestMtu(247); } catch (Throwable ignored) { }
                        if (mtuReq) {
                            mainH.removeCallbacks(mtuFallbackTask);
                            mainH.postDelayed(mtuFallbackTask, 900L);
                        } else {
                            mtuDone = true;
                            try { g.discoverServices(); } catch (Throwable ignored) { }
                        }
                    }, 450L);
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    long now = SystemClock.uptimeMillis();
                    long lifeMs = firstPktMs > 0L ? (now - firstPktMs) : 0L;
                    addLog("Обрыв (st=" + status + ", M" + (variantIdx + 1) + ", " + String.format(Locale.US, "%.1fс", lifeMs / 1000f) + ")");
                    stopLoopTimers();
                    mainH.removeCallbacks(mtuFallbackTask);
                    notifyChar = null;
                    writeChar = null;
                    buttons = 0;
                    touching = false;
                    prevButtons = 0;
                    rateYaw = ratePitch = rateRoll = 0f;
                    pktHz = 0;
                    if (wizActive) {
                        WizardCallback cb = wizCb;
                        cancelWizard();
                        if (cb != null) cb.onStepMessage(T.t("Калибровка прервана: обрыв связи BLE"), true, true);
                    }
                    closeGattOnMain(false);

                    // Переключаем режим связи только если данные реально шли <20с или был чистый обрыв после старта (не st=133 при хендшейке)
                    if (!userStopped && Prefs.gvrConnMode(ctx) < 0 && !savedWinner
                            && (firstPktMs > 0L && lifeMs < 20_000L || (status != 133 && reconnectAttempt >= 2))) {
                        variantIdx = (variantIdx + 1) % VARS.length;
                        addLog("Автоподбор -> M" + (variantIdx + 1) + ": " + VARS[variantIdx].name);
                    }
                    firstPktMs = 0L;

                    if (!userStopped && lastDevice != null && reconnectAttempt < 25) {
                        reconnectAttempt++;
                        long delay = reconnectAttempt <= 3 ? 1000L : (reconnectAttempt <= 8 ? 1800L : 2800L);
                        setState(STATE_CONNECTING, T.t("Переподключение Gear VR (") + reconnectAttempt + ")…");
                        mainH.postDelayed(reconnectTask, delay);
                    } else {
                        setState(STATE_IDLE, T.t("Gear VR отключён"));
                    }
                }
            });
        }

        @Override public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            if (released) return;
            mainH.post(() -> {
                if (released || g != gatt) return;
                mainH.removeCallbacks(mtuFallbackTask);
                negotiatedMtu = mtu;
                addLog("MTU=" + mtu + " (st=" + status + ") -> discoverServices");
                if (!mtuDone) {
                    mtuDone = true;
                    mainH.postDelayed(() -> {
                        if (released || g != gatt) return;
                        try { g.discoverServices(); } catch (Throwable ignored) { }
                    }, 120L);
                }
            });
        }

        @Override public void onServicesDiscovered(BluetoothGatt g, int status) {
            if (released) return;
            mainH.post(() -> {
                if (released || g != gatt) return;
                BluetoothGattService svc = g.getService(SERVICE_UUID);
                if (svc == null) {
                    addLog("Сервис Oculus Threemote не найден (st=" + status + ")");
                    setState(STATE_ERROR, T.t("Сервис Gear VR не найден"));
                    return;
                }
                notifyChar = svc.getCharacteristic(NOTIFY_CHAR_UUID);
                writeChar = svc.getCharacteristic(WRITE_CHAR_UUID);
                List<BluetoothGattCharacteristic> chars = svc.getCharacteristics();
                if ((notifyChar == null || writeChar == null) && chars != null) {
                    for (BluetoothGattCharacteristic c : chars) {
                        int p = c.getProperties();
                        if ((p & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0 && notifyChar == null) notifyChar = c;
                        if (((p & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
                                || (p & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0)
                                && writeChar == null) writeChar = c;
                    }
                }
                if (notifyChar == null || writeChar == null) {
                    addLog("Не найдены notify/write каналы");
                    setState(STATE_ERROR, T.t("Канал данных Gear VR не найден"));
                    return;
                }

                final ConnVariant v = VARS[variantIdx];
                addLog("Каналы OK, старт M" + (variantIdx + 1) + " (" + v.name + ")");
                Runnable begin = () -> {
                    if (released || gatt != g) return;
                    resetQueue();
                    g.setCharacteristicNotification(notifyChar, true);
                    BluetoothGattDescriptor cccd = notifyChar.getDescriptor(CCCD_UUID);
                    packetCount = 0;
                    lastPktLen = 0;
                    hzWinStartMs = 0L;
                    hzWinCount = 0;
                    firstPktMs = 0L;
                    lastPktMs = SystemClock.uptimeMillis();
                    watchPokeStage = 0;
                    savedWinner = false;
                    synchronized (imuLock) {
                        fastFrames = 60;
                        autoCenter = true;
                    }
                    if (cccd != null) {
                        enqueueDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                    }
                    enqueueStartSequence(v);
                    if (v.reqHighPrio) {
                        mainH.postDelayed(() -> {
                            if (!released && gatt == g && state == STATE_CONNECTED) {
                                try { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH); } catch (Throwable ignored) { }
                            }
                        }, 600L);
                    }

                    setState(STATE_CONNECTED, deviceName + " (M" + (variantIdx + 1) + ") ✓");
                    stopLoopTimers();
                    if (v.keepMs > 0) mainH.postDelayed(keepAliveTask, Math.min(1200, v.keepMs));
                    mainH.postDelayed(watchdogTask, 1200L);
                };
                if (v.settleMs > 0) mainH.postDelayed(begin, v.settleMs);
                else begin.run();
            });
        }

        @Override public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            if (!released) mainH.post(() -> {
                if (status != BluetoothGatt.GATT_SUCCESS) addLog("CCCD err st=" + status);
                onWriteComplete();
            });
        }

        @Override public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            if (!released) mainH.post(() -> {
                if (status != BluetoothGatt.GATT_SUCCESS) addLog("Write err st=" + status);
                onWriteComplete();
            });
        }

        @SuppressWarnings("deprecation")
        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            if (notifyChar != null && notifyChar.getUuid().equals(c.getUuid())) {
                byte[] v = c.getValue();
                if (v != null) handlePacket(v);
            }
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
            if (notifyChar != null && notifyChar.getUuid().equals(c.getUuid()) && value != null) {
                handlePacket(value);
            }
        }
    };

    private void enqueueStartSequence(ConnVariant v) {
        if (v.startKind == 0) {
            enqueueCommand(CMD_LPM_DISABLE, v.noResponse, false);
            enqueueCommand(CMD_VR_MODE, v.noResponse, false);
            enqueueCommand(CMD_SENSOR, v.noResponse, false);
        } else if (v.startKind == 1) {
            enqueueCommand(CMD_VR_MODE, v.noResponse, false);
            enqueueCommand(CMD_SENSOR, v.noResponse, false);
        } else if (v.startKind == 2) {
            enqueueCommand(CMD_LPM_DISABLE, v.noResponse, false);
            enqueueCommand(CMD_SENSOR, v.noResponse, false);
        } else {
            enqueueCommand(CMD_SENSOR, v.noResponse, false);
            enqueueCommand(CMD_VR_MODE, v.noResponse, false);
        }
    }

    private void stopLoopTimers() {
        mainH.removeCallbacks(keepAliveTask);
        mainH.removeCallbacks(watchdogTask);
    }

    private void resetQueue() {
        mainH.removeCallbacks(writeTimeoutTask);
        synchronized (writeQueue) {
            writeQueue.clear();
            writeInFlight = false;
        }
    }

    private void enqueueDescriptor(BluetoothGattDescriptor d, byte[] val) {
        synchronized (writeQueue) { writeQueue.add(new PendingWrite(d, val)); }
        mainH.post(this::drainWriteQueue);
    }

    private void enqueueCommand(byte[] cmd, boolean noResponse, boolean isKeepalive) {
        if (writeChar == null || released) return;
        synchronized (writeQueue) {
            if (isKeepalive) {
                for (PendingWrite pw : writeQueue) if (pw.isKeepalive) return;
            }
            if (writeQueue.size() >= 8) return;
            writeQueue.add(new PendingWrite(cmd, noResponse, isKeepalive));
        }
        mainH.post(this::drainWriteQueue);
    }

    private void onWriteComplete() {
        mainH.removeCallbacks(writeTimeoutTask);
        synchronized (writeQueue) { writeInFlight = false; }
        drainWriteQueue();
    }

    private void drainWriteQueue() {
        PendingWrite op;
        BluetoothGatt g = gatt;
        BluetoothGattCharacteristic ch = writeChar;
        if (g == null || released) return;
        synchronized (writeQueue) {
            if (writeInFlight || writeQueue.isEmpty()) return;
            op = writeQueue.poll();
            writeInFlight = true;
        }
        boolean started = false;
        boolean usedNoRes = false;
        try {
            if (op.isDescriptor && op.desc != null) {
                started = writeDescriptorCompat(g, op.desc, op.value);
            } else if (!op.isDescriptor && ch != null) {
                int props = ch.getProperties();
                usedNoRes = op.noResponse && (props & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0;
                if (!usedNoRes && (props & BluetoothGattCharacteristic.PROPERTY_WRITE) == 0) {
                    usedNoRes = (props & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0;
                }
                started = writeCommandCompat(g, ch, op.value, usedNoRes);
            }
        } catch (Throwable ignored) { }

        if (started) {
            // Для WRITE_TYPE_NO_RESPONSE на многих Android onCharacteristicWrite может не прийти — освобождаем очередь через 90мс
            mainH.removeCallbacks(writeTimeoutTask);
            mainH.postDelayed(writeTimeoutTask, usedNoRes ? 90L : 800L);
        } else {
            synchronized (writeQueue) { writeInFlight = false; }
            mainH.postDelayed(this::drainWriteQueue, 150L);
        }
    }

    @SuppressWarnings("deprecation")
    private static boolean writeCommandCompat(BluetoothGatt g, BluetoothGattCharacteristic ch,
                                              byte[] cmd, boolean noResponse) {
        int wt = noResponse
                ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
        if (Build.VERSION.SDK_INT >= 33) {
            return g.writeCharacteristic(ch, cmd, wt) == android.bluetooth.BluetoothStatusCodes.SUCCESS;
        }
        ch.setValue(cmd);
        ch.setWriteType(wt);
        return g.writeCharacteristic(ch);
    }

    @SuppressWarnings("deprecation")
    private static boolean writeDescriptorCompat(BluetoothGatt g, BluetoothGattDescriptor d, byte[] val) {
        if (Build.VERSION.SDK_INT >= 33) {
            return g.writeDescriptor(d, val) == android.bluetooth.BluetoothStatusCodes.SUCCESS;
        }
        d.setValue(val);
        return g.writeDescriptor(d);
    }

    // ---------------- Декодер 60-байтного пакета ----------------

    private void handlePacket(byte[] d) {
        lastPktLen = d.length;
        long nowMs = SystemClock.uptimeMillis();
        if (d.length < 59) {
            // Короткий служебный пакет означает выход контроллера из VR-режима -> сразу возвращаем!
            if (nowMs - lastShortPokeMs > 1200L) {
                lastShortPokeMs = nowMs;
                mainH.post(() -> {
                    if (!released && state == STATE_CONNECTED) {
                        addLog("Короткий пакет (" + d.length + "Б) -> повтор VR+Sensor");
                        enqueueStartSequence(VARS[variantIdx]);
                    }
                });
            }
            return;
        }
        lastPktMs = nowMs;

        long nowNs = SystemClock.elapsedRealtimeNanos();
        if (firstPktMs == 0L) {
            firstPktMs = nowMs;
            reconnectAttempt = 0;
            addLog("Пакеты идут (" + d.length + "Б, M" + (variantIdx + 1) + ")");
        }

        float dt;
        if (lastPacketNs == 0L) dt = 0.015f;
        else {
            dt = (nowNs - lastPacketNs) * 1e-9f;
            if (dt < 0.001f || dt > 0.10f) dt = 0.015f;
        }
        lastPacketNs = nowNs;
        packetCount++;

        if (hzWinStartMs == 0L) hzWinStartMs = nowMs;
        hzWinCount++;
        if (nowMs - hzWinStartMs >= 1000L) {
            pktHz = Math.round(hzWinCount * 1000f / Math.max(1L, nowMs - hzWinStartMs));
            hzWinStartMs = nowMs;
            hzWinCount = 0;
        }

        if ((packetCount & 3) == 1) {
            tailHex = String.format(Locale.US, "%02X %02X %02X %02X %02X",
                    d[54] & 0xFF, d[55] & 0xFF, d[56] & 0xFF, d[57] & 0xFF, d[58] & 0xFF);
        }

        float[] accRaw = {readInt16LE(d, 4), readInt16LE(d, 6), readInt16LE(d, 8)};
        float[] gyrRaw = {readInt16LE(d, 10), readInt16LE(d, 12), readInt16LE(d, 14)};
        float aScale = 9.80665f / Math.max(500f, aLsb);
        float gScale = DEG_TO_RAD / GYRO_LSB;
        float[] acc = {accRaw[0] * aScale, accRaw[1] * aScale, accRaw[2] * aScale};
        float[] gyr = {gyrRaw[0] * gScale, gyrRaw[1] * gScale, gyrRaw[2] * gScale};
        magX = readInt16LE(d, 32) * 0.06f;
        magY = readInt16LE(d, 34) * 0.06f;
        magZ = readInt16LE(d, 36) * 0.06f;
        tempC = d[57] & 0xFF;
        rawGx = gyr[0]; rawGy = gyr[1]; rawGz = gyr[2];

        float an = (float) Math.sqrt(acc[0] * acc[0] + acc[1] * acc[1] + acc[2] * acc[2]);
        accNorm = an;

        if (wizActive) {
            feedWizard(nowMs, accRaw, gyr);
        }

        float dev = (float) Math.sqrt(
                (gyr[0] - biasX) * (gyr[0] - biasX)
                + (gyr[1] - biasY) * (gyr[1] - biasY)
                + (gyr[2] - biasZ) * (gyr[2] - biasZ));
        if (!wizActive && dev < 0.025f && Math.abs(an - 9.81f) < 0.7f) {
            if (++stillFrames > 40) {
                biasX += 0.01f * (gyr[0] - biasX);
                biasY += 0.01f * (gyr[1] - biasY);
                biasZ += 0.01f * (gyr[2] - biasZ);
            }
        } else {
            stillFrames = 0;
        }

        float[] gCorr = {gyr[0] - biasX, gyr[1] - biasY, gyr[2] - biasZ};
        float gx = mapSign[0] * gCorr[mapIdx[0]];
        float gy = mapSign[1] * gCorr[mapIdx[1]];
        float gz = mapSign[2] * gCorr[mapIdx[2]];
        float ax = mapSign[0] * acc[mapIdx[0]];
        float ay = mapSign[1] * acc[mapIdx[1]];
        float az = mapSign[2] * acc[mapIdx[2]];

        ratePitch = gx;
        rateYaw = gy;
        rateRoll = gz;

        synchronized (imuLock) {
            float kp = fastFrames > 0 ? 8.0f : 1.2f;
            mahonyStepLocked(gx, gy, gz, ax, ay, az, dt, kp);
            if (fastFrames > 0) {
                fastFrames--;
                if (fastFrames == 0 && autoCenter) {
                    setYawOffsetLocked();
                    autoCenter = false;
                }
            }
            updateEulerLocked();
        }

        int rtx = ((d[54] & 0x0F) << 6) | ((d[55] & 0xFC) >> 2);
        int rty = ((d[55] & 0x03) << 8) | (d[56] & 0xFF);
        rawTouchX = rtx;
        rawTouchY = rty;
        int curBtn = d[58] & 0x3F;
        boolean isTouch = ((rtx > 0 || rty > 0) && rtx <= 420 && rty <= 420)
                || ((curBtn & BTN_TOUCH) != 0 && (rtx > 0 || rty > 0));
        if (isTouch) {
            if (calTpActive) {
                if (rtx < calTpMinX) calTpMinX = rtx;
                if (rtx > calTpMaxX) calTpMaxX = rtx;
                if (rty < calTpMinY) calTpMinY = rty;
                if (rty > calTpMaxY) calTpMaxY = rty;
                calTpSamples++;
            }
            float cx = (tpMinX + tpMaxX) * 0.5f;
            float hx = Math.max(30f, (tpMaxX - tpMinX) * 0.5f);
            float cy = (tpMinY + tpMaxY) * 0.5f;
            float hy = Math.max(30f, (tpMaxY - tpMinY) * 0.5f);
            float nx = clamp((rtx - cx) / hx, -1f, 1f);
            float ny = clamp((rty - cy) / hy, -1f, 1f);
            if (tpSwapXY) { float tmp = nx; nx = ny; ny = tmp; }
            if (tpInvX) nx = -nx;
            if (tpInvY) ny = -ny;

            if (prevTouching) {
                float dx = nx - lastSwipeX;
                float dy = ny - lastSwipeY;
                if (Math.abs(dy) > 0.015f || Math.abs(dx) > 0.015f) {
                    Listener l = listener;
                    if (l != null) l.onTouchScroll(dy, dx);
                }
            }
            lastSwipeX = nx;
            lastSwipeY = ny;
            touchX = nx;
            touchY = ny;
            touching = true;
        } else {
            touching = false;
            touchX = 0f;
            touchY = 0f;
        }
        prevTouching = isTouch;

        int changed = curBtn ^ prevButtons;
        if (changed != 0) {
            Listener l = listener;
            if (l != null) {
                int[] masks = {BTN_TRIGGER, BTN_HOME, BTN_BACK, BTN_TOUCH, BTN_VOL_UP, BTN_VOL_DN};
                for (int m : masks) {
                    if ((changed & m) != 0) {
                        l.onButtonEvent(m, (curBtn & m) != 0);
                    }
                }
            }
            prevButtons = curBtn;
        }
        buttons = curBtn;
    }

    private void mahonyStepLocked(float gx, float gy, float gz, float ax, float ay, float az, float dt, float kp) {
        float n = (float) Math.sqrt(ax * ax + ay * ay + az * az);
        if (n > 5.8f && n < 13.8f) {
            float nax = ax / n, nay = ay / n, naz = az / n;
            float vx = 2f * (qx * qy + qw * qz);
            float vy = qw * qw - qx * qx + qy * qy - qz * qz;
            float vz = 2f * (qy * qz - qw * qx);
            gx += kp * (nay * vz - naz * vy);
            gy += kp * (naz * vx - nax * vz);
            gz += kp * (nax * vy - nay * vx);
        }
        float h = 0.5f * dt;
        float nw = qw + h * (-qx * gx - qy * gy - qz * gz);
        float nx = qx + h * ( qw * gx + qy * gz - qz * gy);
        float ny = qy + h * ( qw * gy - qx * gz + qz * gx);
        float nz = qz + h * ( qw * gz + qx * gy - qy * gx);
        float norm = (float) Math.sqrt(nw * nw + nx * nx + ny * ny + nz * nz);
        if (norm > 1e-6f) {
            qw = nw / norm; qx = nx / norm; qy = ny / norm; qz = nz / norm;
        }
    }

    private void setYawOffsetLocked() {
        float fx = -2f * (qx * qz + qw * qy);
        float fz = -(1f - 2f * (qx * qx + qy * qy));
        float a = (float) Math.atan2(fx, -fz);
        ow = (float) Math.cos(a * 0.5f);
        ox = 0f;
        oy = (float) Math.sin(a * 0.5f);
        oz = 0f;
    }

    private void updateEulerLocked() {
        float cw = ow * qw - ox * qx - oy * qy - oz * qz;
        float cx = ow * qx + ox * qw + oy * qz - oz * qy;
        float cy = ow * qy - ox * qz + oy * qw + oz * qx;
        float cz = ow * qz + ox * qy - oy * qx + oz * qw;

        float fx = -2f * (cx * cz + cw * cy);
        float fy = -2f * (cy * cz - cw * cx);
        float fz = -(1f - 2f * (cx * cx + cy * cy));
        float upY = 1f - 2f * (cx * cx + cz * cz);
        float rtY = 2f * (cx * cy + cw * cz);

        // Правосторонние углы OpenGL для Matrix.rotateM(yaw, Y) * rotateM(pitch, X) * rotateM(roll, Z):
        // поворот вправо (fx > 0) = отрицательный yaw вокруг +Y, крен вправо (rtY < 0) = отрицательный roll вокруг +Z
        yaw = -(float) Math.atan2(fx, -fz);
        pitch = (float) Math.asin(clamp(fy, -1f, 1f));
        roll = (float) Math.atan2(rtY, upY);
    }

    private void setState(int st, String msg) {
        state = st;
        statusText = msg;
        Listener l = listener;
        if (l != null) {
            mainH.post(() -> {
                Listener cur = listener;
                if (cur != null) cur.onStateChanged(st, msg);
            });
        }
    }

    private void closeGattOnMain(boolean sendDisconnect) {
        resetQueue();
        mainH.removeCallbacks(mtuFallbackTask);
        BluetoothGatt g = gatt;
        gatt = null;
        if (g != null) {
            if (sendDisconnect) {
                try { g.disconnect(); } catch (Throwable ignored) { }
            }
            try { g.close(); } catch (Throwable ignored) { }
        }
    }

    void disconnect() {
        userStopped = true;
        mainH.post(() -> {
            stopScan();
            stopLoopTimers();
            mainH.removeCallbacks(reconnectTask);
            cancelWizard();
            if (gatt != null && writeChar != null && state == STATE_CONNECTED) {
                try {
                    writeCommandCompat(gatt, writeChar, CMD_OFF, true);
                } catch (Throwable ignored) { }
            }
            notifyChar = null;
            writeChar = null;
            closeGattOnMain(true);
            buttons = 0;
            touching = false;
            prevButtons = 0;
            rateYaw = ratePitch = rateRoll = 0f;
            pktHz = 0;
            setState(STATE_IDLE, T.t("Gear VR отключён"));
        });
    }

    void release() {
        released = true;
        listener = null;
        disconnect();
    }

    private static boolean isGearVrName(String name) {
        if (name == null || name.isEmpty()) return false;
        String low = name.toLowerCase(Locale.US);
        return low.contains("gear vr") || low.contains("gearvr") || low.contains("sm-r324") || low.contains("sm-r325");
    }

    private static String safeName(BluetoothDevice d) {
        try {
            String n = d.getName();
            return n == null ? "" : n;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static int safeBondState(BluetoothDevice d) {
        try {
            return d != null ? d.getBondState() : BluetoothDevice.BOND_NONE;
        } catch (Throwable ignored) {
            return BluetoothDevice.BOND_NONE;
        }
    }

    private static int readInt16LE(byte[] d, int off) {
        return (short) ((d[off] & 0xFF) | ((d[off + 1] & 0xFF) << 8));
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
