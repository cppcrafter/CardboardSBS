package com.cardboardsbs;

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
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.util.ArrayDeque;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

@SuppressLint("MissingPermission")
final class DaydreamController {

    interface Listener {
        void onDaydreamStateChanged(int state, String message);
        void onDaydreamButton(int btnMask, boolean down);
        void onDaydreamScroll(float deltaY, float deltaX);
    }

    static final UUID SERVICE_UUID = UUID.fromString("0000fe55-0000-1000-8000-00805f9b34fb");
    static final UUID DATA_CHAR_UUID = UUID.fromString("00000001-1000-1000-8000-00805f9b34fb");
    static final UUID CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    static final int BTN_CLICK  = 0x01;
    static final int BTN_HOME   = 0x02;
    static final int BTN_APP    = 0x04;
    static final int BTN_VOL_DN = 0x08;
    static final int BTN_VOL_UP = 0x10;

    static final int STATE_IDLE = 0, STATE_SCANNING = 1, STATE_CONNECTING = 2, STATE_CONNECTED = 3, STATE_ERROR = 4;

    private static final float ORI_SCALE = (float) (2.0 * Math.PI / 4095.0);
    private static final float GYRO_SCALE = (float) (2048.0 * Math.PI / (180.0 * 4095.0));

    private final Context ctx;
    private final Handler mainH = new Handler(Looper.getMainLooper());
    private volatile Listener listener;

    private BluetoothAdapter adapter;
    private BluetoothLeScanner scanner;
    private BluetoothDevice lastDevice;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic notifyChar;

    private final ArrayDeque<String> connLog = new ArrayDeque<>();
    private final long logT0 = SystemClock.uptimeMillis();

    private volatile int state = STATE_IDLE;
    private volatile String statusText = "";
    private volatile String deviceName = "";
    private volatile int packetCount = 0;
    private volatile int pktHz = 0;
    private long hzWinStartMs = 0L;
    private int hzWinCount = 0;
    private int reconnectAttempt = 0;
    private volatile boolean userStopped = false;
    private volatile boolean released = false;
    private boolean scanning = false;

    private volatile int buttons = 0;
    private int prevButtons = 0;
    private volatile boolean touching = false;
    private boolean prevTouching = false;
    private volatile float touchX = 0f, touchY = 0f;
    private float lastSwipeX = 0f, lastSwipeY = 0f;
    private volatile int rawTx = 0, rawTy = 0;

    private final Object imuLock = new Object();
    private float qw = 1f, qx = 0f, qy = 0f, qz = 0f;
    private float ow = 1f, ox = 0f, oy = 0f, oz = 0f;
    private boolean autoCenter = true;
    private volatile float yaw = 0f, pitch = 0f, roll = 0f;
    private volatile float rateYaw = 0f, ratePitch = 0f, rateRoll = 0f;
    private volatile boolean invYaw, invPitch, invRoll;
    private volatile float sens = 1.0f;

    private final Runnable stopScanTask = () -> {
        if (scanning) {
            stopScan();
            if (state == STATE_SCANNING) setState(STATE_ERROR, T.t("Daydream Controller не найден. Нажми кнопку Home на пульте."));
        }
    };

    private final Runnable reconnectTask = () -> {
        if (released || userStopped || lastDevice == null) return;
        if (state == STATE_CONNECTED || state == STATE_CONNECTING) return;
        connectDeviceOnMain(lastDevice);
    };

    DaydreamController(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        reloadCalibration();
        try {
            BluetoothManager bm = (BluetoothManager) this.ctx.getSystemService(Context.BLUETOOTH_SERVICE);
            if (bm != null) adapter = bm.getAdapter();
        } catch (Throwable ignored) { }
    }

    void reloadCalibration() {
        invYaw = Prefs.ddInvYaw(ctx);
        invPitch = Prefs.ddInvPitch(ctx);
        invRoll = Prefs.ddInvRoll(ctx);
        sens = clamp(Prefs.gvrSens(ctx), 0.5f, 2.0f);
    }

    void setListener(Listener l) { listener = l; }
    int getState() { return state; }
    boolean isConnected() { return state == STATE_CONNECTED && packetCount > 0; }
    boolean isGattConnected() { return state == STATE_CONNECTED; }
    String getStatusText() { return statusText; }
    String getDeviceName() { return deviceName; }
    int getPacketCount() { return packetCount; }
    int getPacketHz() { return pktHz; }
    int getButtons() { return buttons; }
    boolean isTouching() { return touching; }
    float getTouchX() { return touchX; }
    float getTouchY() { return touchY; }
    int getRawTouchX() { return rawTx; }
    int getRawTouchY() { return rawTy; }

    int getGearVrMappedButtons() {
        int b = buttons, out = 0;
        if ((b & BTN_CLICK) != 0) out |= GearVrController.BTN_TRIGGER | GearVrController.BTN_TOUCH;
        if ((b & BTN_HOME) != 0)  out |= GearVrController.BTN_HOME;
        if ((b & BTN_APP) != 0)   out |= GearVrController.BTN_BACK;
        if ((b & BTN_VOL_UP) != 0) out |= GearVrController.BTN_VOL_UP;
        if ((b & BTN_VOL_DN) != 0) out |= GearVrController.BTN_VOL_DN;
        return out;
    }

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
        synchronized (imuLock) { setYawOffsetLocked(); updateEulerLocked(); }
    }

    String getLogText() {
        synchronized (connLog) {
            if (connLog.isEmpty()) return "";
            StringBuilder sb = new StringBuilder();
            for (String s : connLog) { if (sb.length() > 0) sb.append('\n'); sb.append(s); }
            return sb.toString();
        }
    }

    private void addLog(String m) {
        String line = String.format(Locale.US, "%.1fs %s", (SystemClock.uptimeMillis() - logT0) * 0.001f, m);
        synchronized (connLog) {
            connLog.addLast(line);
            while (connLog.size() > 18) connLog.removeFirst();
        }
    }

    void startConnect(final boolean allowScan) { mainH.post(() -> startConnectOnMain(allowScan)); }

    private void startConnectOnMain(boolean allowScan) {
        released = false; userStopped = false; reconnectAttempt = 0;
        if (!GearVrController.hasPermissions(ctx)) { setState(STATE_ERROR, T.t("Нужно разрешение Bluetooth для Gear VR")); return; }
        if (adapter == null || !adapter.isEnabled()) { setState(STATE_ERROR, T.t("Включи Bluetooth на телефоне")); return; }
        if (state == STATE_CONNECTED || state == STATE_CONNECTING) return;

        String savedAddr = Prefs.daydreamAddr(ctx);
        try {
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded != null) {
                BluetoothDevice target = null;
                for (BluetoothDevice d : bonded) {
                    String name = safeName(d);
                    if (!savedAddr.isEmpty() && savedAddr.equalsIgnoreCase(d.getAddress())) { target = d; break; }
                    if (isDaydreamName(name)) { target = d; break; }
                }
                if (target != null) { connectDeviceOnMain(target); return; }
            }
        } catch (Throwable ignored) { }

        if (!savedAddr.isEmpty()) {
            try {
                BluetoothDevice remote = adapter.getRemoteDevice(savedAddr);
                if (remote != null) { addLog("Direct MAC " + savedAddr); connectDeviceOnMain(remote); return; }
            } catch (Throwable ignored) { }
        }
        if (!allowScan) { setState(STATE_IDLE, T.t("Daydream Controller не подключён")); return; }
        startScan();
    }

    private void startScan() {
        try {
            scanner = adapter.getBluetoothLeScanner();
            if (scanner == null) { setState(STATE_ERROR, T.t("BLE-сканер недоступен")); return; }
            stopScan();
            scanning = true;
            setState(STATE_SCANNING, T.t("Поиск Daydream Controller (нажми Home)…"));
            addLog("BLE scan…");
            scanner.startScan(null, new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scanCb);
            mainH.removeCallbacks(stopScanTask);
            mainH.postDelayed(stopScanTask, 16_000L);
        } catch (Throwable t) {
            scanning = false;
            setState(STATE_ERROR, "BLE: " + t.getClass().getSimpleName());
        }
    }

    private void stopScan() {
        mainH.removeCallbacks(stopScanTask);
        if (scanning && scanner != null) { try { scanner.stopScan(scanCb); } catch (Throwable ignored) { } }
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
            if (isDaydreamName(name) || matchUuid) {
                final String found = name;
                mainH.post(() -> {
                    if (released || !scanning) return;
                    stopScan();
                    addLog("Found " + (found.isEmpty() ? dev.getAddress() : found));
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
        deviceName = safeName(dev);
        if (deviceName.isEmpty()) deviceName = "Daydream Controller";
        Prefs.setDaydreamAddr(ctx, dev.getAddress());
        setState(STATE_CONNECTING, T.t("Подключаюсь к ") + deviceName + "…");
        addLog("connectGatt " + dev.getAddress());
        try {
            if (Build.VERSION.SDK_INT >= 23) gatt = dev.connectGatt(ctx, false, gattCb, BluetoothDevice.TRANSPORT_LE);
            else gatt = dev.connectGatt(ctx, false, gattCb);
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
                    reconnectAttempt = 0;
                    addLog("Connected (st=" + status + ")");
                    try { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH); } catch (Throwable ignored) { }
                    mainH.postDelayed(() -> {
                        if (released || g != gatt) return;
                        try { g.discoverServices(); } catch (Throwable ignored) { }
                    }, 400L);
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    addLog("Disconnected (st=" + status + ")");
                    notifyChar = null; buttons = 0; prevButtons = 0; touching = false; pktHz = 0;
                    closeGattOnMain(false);
                    if (!userStopped && lastDevice != null && reconnectAttempt < 20) {
                        reconnectAttempt++;
                        setState(STATE_CONNECTING, T.t("Переподключение Daydream (") + reconnectAttempt + ")…");
                        mainH.postDelayed(reconnectTask, reconnectAttempt <= 3 ? 1000L : 2000L);
                    } else {
                        setState(STATE_IDLE, T.t("Daydream отключён"));
                    }
                }
            });
        }

        @Override public void onServicesDiscovered(BluetoothGatt g, int status) {
            if (released) return;
            mainH.post(() -> {
                if (released || g != gatt) return;
                BluetoothGattService svc = g.getService(SERVICE_UUID);
                if (svc == null) { setState(STATE_ERROR, T.t("Сервис Daydream не найден")); return; }
                BluetoothGattCharacteristic ch = svc.getCharacteristic(DATA_CHAR_UUID);
                if (ch == null && svc.getCharacteristics() != null) {
                    for (BluetoothGattCharacteristic c : svc.getCharacteristics()) {
                        if ((c.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) { ch = c; break; }
                    }
                }
                if (ch == null) { setState(STATE_ERROR, T.t("Канал данных Daydream не найден")); return; }
                notifyChar = ch;
                packetCount = 0; hzWinStartMs = 0L; hzWinCount = 0;
                synchronized (imuLock) { autoCenter = true; }
                g.setCharacteristicNotification(ch, true);
                BluetoothGattDescriptor cccd = ch.getDescriptor(CCCD_UUID);
                if (cccd != null) writeDescriptorCompat(g, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                addLog("Notify enabled ✓");
                setState(STATE_CONNECTED, deviceName + " ✓");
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
            if (notifyChar != null && notifyChar.getUuid().equals(c.getUuid()) && value != null) handlePacket(value);
        }
    };

    @SuppressWarnings("deprecation")
    private static void writeDescriptorCompat(BluetoothGatt g, BluetoothGattDescriptor d, byte[] val) {
        try {
            if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(d, val);
            else { d.setValue(val); g.writeDescriptor(d); }
        } catch (Throwable ignored) { }
    }

    private void handlePacket(byte[] d) {
        if (d.length < 19) return;
        long nowMs = SystemClock.uptimeMillis();
        packetCount++;
        if (hzWinStartMs == 0L) hzWinStartMs = nowMs;
        hzWinCount++;
        if (nowMs - hzWinStartMs >= 1000L) {
            pktHz = Math.round(hzWinCount * 1000f / Math.max(1L, nowMs - hzWinStartMs));
            hzWinStartMs = nowMs; hzWinCount = 0;
        }

        int xOriRaw = signExtend13(((d[1] & 0x03) << 11) | ((d[2] & 0xFF) << 3) | ((d[3] & 0xE0) >> 5));
        int yOriRaw = signExtend13(((d[3] & 0x1F) << 8) | (d[4] & 0xFF));
        int zOriRaw = signExtend13(((d[5] & 0xFF) << 5) | ((d[6] & 0xF8) >> 3));
        float oxv = xOriRaw * ORI_SCALE, oyv = yOriRaw * ORI_SCALE, ozv = zOriRaw * ORI_SCALE;
        float ang = (float) Math.sqrt(oxv * oxv + oyv * oyv + ozv * ozv);

        int xGyrRaw = signExtend13(((d[11] & 0x07) << 10) | ((d[12] & 0xFF) << 2) | ((d[13] & 0xC0) >> 6));
        int yGyrRaw = signExtend13(((d[13] & 0x3F) << 7) | ((d[14] & 0xFE) >> 1));
        int zGyrRaw = signExtend13(((d[14] & 0x01) << 12) | ((d[15] & 0xFF) << 4) | ((d[16] & 0xF0) >> 4));
        ratePitch = xGyrRaw * GYRO_SCALE; rateYaw = yGyrRaw * GYRO_SCALE; rateRoll = zGyrRaw * GYRO_SCALE;

        synchronized (imuLock) {
            if (ang > 1e-5f) {
                float half = ang * 0.5f, s = (float) Math.sin(half) / ang;
                qw = (float) Math.cos(half); qx = oxv * s; qy = oyv * s; qz = ozv * s;
            } else { qw = 1f; qx = 0f; qy = 0f; qz = 0f; }
            if (autoCenter) { setYawOffsetLocked(); autoCenter = false; }
            updateEulerLocked();
        }

        int txRaw = ((d[16] & 0x1F) << 3) | ((d[17] & 0xE0) >> 5);
        int tyRaw = ((d[17] & 0x1F) << 3) | ((d[18] & 0xE0) >> 5);
        rawTx = txRaw; rawTy = tyRaw;
        boolean isT = (txRaw > 0 || tyRaw > 0);
        if (isT) {
            float nx = clamp((txRaw - 127.5f) / 127.5f, -1f, 1f);
            float ny = clamp((tyRaw - 127.5f) / 127.5f, -1f, 1f);
            if (prevTouching) {
                float dx = nx - lastSwipeX, dy = ny - lastSwipeY;
                if (Math.abs(dy) > 0.015f || Math.abs(dx) > 0.015f) {
                    Listener l = listener;
                    if (l != null) l.onDaydreamScroll(dy, dx);
                }
            }
            lastSwipeX = nx; lastSwipeY = ny; touchX = nx; touchY = ny; touching = true;
        } else { touching = false; touchX = 0f; touchY = 0f; }
        prevTouching = isT;

        int curBtn = d[18] & 0x1F;
        int changed = curBtn ^ prevButtons;
        if (changed != 0) {
            Listener l = listener;
            if (l != null) {
                int[] masks = {BTN_CLICK, BTN_HOME, BTN_APP, BTN_VOL_UP, BTN_VOL_DN};
                for (int m : masks) if ((changed & m) != 0) l.onDaydreamButton(m, (curBtn & m) != 0);
            }
            prevButtons = curBtn;
        }
        buttons = curBtn;
    }

    private void setYawOffsetLocked() {
        float fx = -2f * (qx * qz + qw * qy);
        float fz = -(1f - 2f * (qx * qx + qy * qy));
        float a = (float) Math.atan2(fx, -fz);
        ow = (float) Math.cos(a * 0.5f); ox = 0f; oy = (float) Math.sin(a * 0.5f); oz = 0f;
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
        yaw = -(float) Math.atan2(fx, -fz);
        pitch = (float) Math.asin(clamp(fy, -1f, 1f));
        roll = (float) Math.atan2(rtY, upY);
    }

    private void setState(int st, String msg) {
        state = st; statusText = msg;
        Listener l = listener;
        if (l != null) mainH.post(() -> { Listener cur = listener; if (cur != null) cur.onDaydreamStateChanged(st, msg); });
    }

    private void closeGattOnMain(boolean sendDisconnect) {
        BluetoothGatt g = gatt; gatt = null;
        if (g != null) {
            if (sendDisconnect) { try { g.disconnect(); } catch (Throwable ignored) { } }
            try { g.close(); } catch (Throwable ignored) { }
        }
    }

    void disconnect() {
        userStopped = true;
        mainH.post(() -> {
            stopScan(); mainH.removeCallbacks(reconnectTask);
            notifyChar = null; closeGattOnMain(true);
            buttons = 0; prevButtons = 0; touching = false; pktHz = 0;
            setState(STATE_IDLE, T.t("Daydream отключён"));
        });
    }

    void release() { released = true; listener = null; disconnect(); }
    private static int signExtend13(int v) { return (v & 0x1000) != 0 ? (v | 0xFFFFE000) : v; }
    private static boolean isDaydreamName(String n) {
        if (n == null || n.isEmpty()) return false;
        String low = n.toLowerCase(Locale.US);
        return low.contains("daydream") || low.contains("google vr");
    }
    private static String safeName(BluetoothDevice d) {
        try { String n = d.getName(); return n == null ? "" : n; } catch (Throwable ignored) { return ""; }
    }
    private static float clamp(float v, float lo, float hi) { return v < lo ? lo : (v > hi ? hi : v); }
}
