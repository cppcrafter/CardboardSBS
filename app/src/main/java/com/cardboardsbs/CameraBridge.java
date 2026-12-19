package com.cardboardsbs;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Range;
import android.util.Size;
import android.util.SizeF;
import android.view.Surface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Управляет задней камерой (Camera2) через единый поток SurfaceTexture (OpenGL OES) с поддержкой:
 * 1) Сверхширокоугольного модуля 0.6x / 0.5x через CONTROL_ZOOM_RATIO (Android 11+).
 * 2) Скрытых физических модулей через getPhysicalCameraIds() + OutputConfiguration.setPhysicalCameraId() (Android 9+).
 * 3) Прямых модулей из getCameraIdList() и вспомогательных ID (например, Xiaomi "21").
 */
final class CameraBridge {

    interface SizeListener { void onPreviewSizeChanged(Size size); }

    /** Описание одного доступного объектива/режима задней камеры. */
    static final class CameraOption {
        final String spec;        // "", "zoom:0:0.60", "id:0", "phys:0:2", "id:21"
        final String label;       // Подпись для меню настроек
        final String shortLabel;  // Короткая подпись для кнопки в VR/тесте ("0.6x", "1.0x", "C2")
        final float equivZoom;    // Ориентировочный зум относительно основной камеры

        CameraOption(String spec, String label, String shortLabel, float equivZoom) {
            this.spec = spec;
            this.label = label;
            this.shortLabel = shortLabel;
            this.equivZoom = equivZoom;
        }
    }

    private final Activity activity;
    private final Context ctx;
    private final HandlerThread camThread;
    private final Handler camH;

    private CameraDevice camera;
    private CameraCaptureSession session;
    private Surface previewSurface;
    private volatile SizeListener sizeListener;

    private String selectedSpec = "";
    private String openCamId = "0";      // какой логический/прямой ID открываем через openCamera()
    private volatile String flashCamId = null;
    private volatile boolean openCamHasFlash = false;
    private volatile boolean torchOn = false;
    private boolean sysTorchActive = false;
    private volatile boolean releasing = false;
    private String physicalCamId = null; // если задан (API 28+), привязываем OutputConfiguration к физическому сенсору
    private float zoomRatio = 1.0f;      // если != 1.0 (API 30+), применяем CONTROL_ZOOM_RATIO (например 0.6x)
    private String activeShortLabel = "1.0x";

    private int sensorOrientation = 90;
    private Size previewSize = new Size(960, 720);

    private volatile boolean wantRunning = false;
    private volatile boolean opening = false;
    private volatile boolean hasCamera = false;
    private volatile int rotOverride = 0; // 0=Auto, 1=0, 2=90, 3=180, 4=270
    private volatile float camAspect = 4f / 3f;
    private volatile float fovTanX = 0.72f;
    private volatile float fovTanY = 0.54f;
    private volatile String lastError = "";

    CameraBridge(Activity activity) {
        this.activity = activity;
        this.ctx = activity.getApplicationContext();
        this.selectedSpec = Prefs.camIdPref(ctx);
        camThread = new HandlerThread("mr_cam");
        camThread.start();
        camH = new Handler(camThread.getLooper());
        configureFromSpec(selectedSpec);
    }

    /**
     * Собирает полный список всех доступных задних объективов:
     * - 0.6x / 0.5x Сверхширик через CONTROL_ZOOM_RATIO (Android 11+),
     * - Все прямые задние камеры из getCameraIdList(),
     * - Все скрытые физические модули из getPhysicalCameraIds() (Android 9+),
     * - Вспомогательные Xiaomi/OEM ID (например "21", "22", "2".."6"), если они доступны.
     */
    static List<CameraOption> listCameraOptions(Context c) {
        List<CameraOption> out = new ArrayList<>();
        try {
            CameraManager cm = (CameraManager) c.getApplicationContext().getSystemService(Context.CAMERA_SERVICE);
            String[] allIds = cm.getCameraIdList();

            // Находим базовый нормализованный фокус основной задней камеры ("0") для расчёта 0.6x / 1.0x / 2.0x
            String mainId = null;
            List<String> directRear = new ArrayList<>();
            for (String id : allIds) {
                CameraCharacteristics cc = safeChars(cm, id);
                if (cc == null || !isBackUsable(cc)) continue;
                directRear.add(id);
                if ("0".equals(id)) mainId = id;
            }
            if (mainId == null && !directRear.isEmpty()) mainId = directRear.get(0);
            if (mainId == null) return out;

            CameraCharacteristics mainCc = safeChars(cm, mainId);
            float mainNormF = normalizedFocal(mainCc);

            // 1. Android 11+ (API 30+): сверхширик через CONTROL_ZOOM_RATIO на основной логической камере
            if (Build.VERSION.SDK_INT >= 30 && mainCc != null) {
                try {
                    Range<Float> zr = mainCc.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
                    if (zr != null && zr.getLower() < 0.95f) {
                        float minZ = Math.max(0.45f, zr.getLower());
                        String zStr = String.format(Locale.US, "%.1fx", minZ);
                        String spec = String.format(Locale.US, "zoom:%s:%.2f", mainId, minZ);
                        out.add(new CameraOption(spec, zStr + " " + T.t("Сверхширик (Zoom)"), zStr, minZ));
                        if (minZ < 0.56f) {
                            String spec06 = String.format(Locale.US, "zoom:%s:0.60", mainId);
                            out.add(new CameraOption(spec06, "0.6x " + T.t("Сверхширик (Zoom)"), "0.6x", 0.60f));
                        }
                    }
                } catch (Throwable ignored) { }
            }

            // 2. Все прямые задние камеры из getCameraIdList()
            Set<String> seenIds = new HashSet<>();
            for (String id : directRear) {
                seenIds.add(id);
                CameraCharacteristics cc = safeChars(cm, id);
                float eq = equivZoom(cc, mainNormF, id.equals(mainId));
                String tag = formatLensLabel(eq, id, false);
                String sh = formatShortLabel(eq, id);
                out.add(new CameraOption("id:" + id, tag, sh, eq));
            }

            // 3. Android 9+ (API 28+): физические модули внутри логических задних камер (например, скрытый 0.6x)
            if (Build.VERSION.SDK_INT >= 28) {
                for (String logId : directRear) {
                    CameraCharacteristics lcc = safeChars(cm, logId);
                    if (lcc == null) continue;
                    Set<String> physIds = null;
                    try { physIds = lcc.getPhysicalCameraIds(); } catch (Throwable ignored) { }
                    if (physIds == null) continue;
                    for (String pid : physIds) {
                        if (seenIds.contains(pid)) continue;
                        CameraCharacteristics pcc = safeChars(cm, pid);
                        if (pcc == null || !isBackUsable(pcc)) continue;
                        seenIds.add(pid);
                        float eq = equivZoom(pcc, mainNormF, false);
                        String tag = formatLensLabel(eq, pid, true);
                        String sh = formatShortLabel(eq, pid);
                        out.add(new CameraOption("phys:" + logId + ":" + pid, tag, sh, eq));
                    }
                }
            }

            // 4. Пробуем популярные скрытые Xiaomi/OEM ID сверхширика ("2".."6", "20", "21", "22")
            String[] extraProbe = {"2", "3", "4", "5", "6", "20", "21", "22"};
            for (String pid : extraProbe) {
                if (seenIds.contains(pid)) continue;
                CameraCharacteristics pcc = safeChars(cm, pid);
                if (pcc == null || !isBackUsable(pcc)) continue;
                seenIds.add(pid);
                float eq = equivZoom(pcc, mainNormF, false);
                String tag = formatLensLabel(eq, pid, false);
                String sh = formatShortLabel(eq, pid);
                out.add(new CameraOption("id:" + pid, tag, sh, eq));
            }
        } catch (Throwable ignored) { }
        return out;
    }

    private static CameraCharacteristics safeChars(CameraManager cm, String id) {
        try { return cm.getCameraCharacteristics(id); } catch (Throwable ignored) { return null; }
    }

    private static boolean isBackUsable(CameraCharacteristics cc) {
        Integer facing = cc.get(CameraCharacteristics.LENS_FACING);
        if (facing == null || facing != CameraCharacteristics.LENS_FACING_BACK) return false;
        StreamConfigurationMap map = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map == null) return false;
        Size[] sizes = map.getOutputSizes(android.graphics.SurfaceTexture.class);
        if (sizes == null || sizes.length == 0) return false;
        for (Size s : sizes) {
            if (s.getWidth() >= 480 && s.getHeight() >= 320) return true;
        }
        return false;
    }

    private static float normalizedFocal(CameraCharacteristics cc) {
        if (cc == null) return 0f;
        SizeF phys = cc.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        float[] focals = cc.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        if (phys == null || focals == null || focals.length == 0 || focals[0] <= 0.1f) return 0f;
        float sw = Math.max(phys.getWidth(), phys.getHeight());
        return sw > 0.5f ? (focals[0] / sw) : 0f;
    }

    private static float equivZoom(CameraCharacteristics cc, float mainNormF, boolean isMain) {
        if (isMain) return 1.0f;
        float f = normalizedFocal(cc);
        if (f <= 0f || mainNormF <= 0f) return 1.0f;
        return clamp(f / mainNormF, 0.35f, 10.0f);
    }

    private static String formatLensLabel(float eq, String id, boolean isPhys) {
        String z = String.format(Locale.US, "%.1fx", eq);
        String kind;
        if (eq < 0.80f) kind = T.t("Сверхширик");
        else if (eq <= 1.30f) kind = T.t("Основная");
        else kind = T.t("Теле/Макро");
        return z + " " + kind + " (" + (isPhys ? "P" : "ID ") + id + ")";
    }

    private static String formatShortLabel(float eq, String id) {
        if (eq < 0.80f || eq > 1.30f) {
            return String.format(Locale.US, "%.1fx", eq) + "·" + id;
        }
        return "1x·" + id;
    }

    void setSizeListener(SizeListener l) { sizeListener = l; }

    boolean hasCamera() { return hasCamera; }
    String getCamId() { return activeShortLabel; }
    String getSelectedSpec() { return selectedSpec; }
    // Пропорции картинки ПОСЛЕ матрицы SurfaceTexture (она уже учитывает ориентацию сенсора), но ДО поворота uRot.
    float getCameraAspect() { return (sensorOrientation % 180 != 0) ? 1f / camAspect : camAspect; }
    float getFovTanX() { return fovTanX; }
    float getFovTanY() { return fovTanY; }
    String getLastError() { return lastError; }
    Size getPreviewSize() { return previewSize; }

    void setRotOverride(int mode) { rotOverride = mode; }

    /** Переключает модуль камеры или режим 0.6x на лету. */
    void setCameraSpec(final String newSpec) {
        camH.post(() -> {
            selectedSpec = newSpec == null ? "" : newSpec;
            boolean wasRunning = wantRunning;
            closeLocked();
            configureFromSpec(selectedSpec);
            if (wasRunning) openLocked();
        });
    }

    int getRotationDeg() {
        if (rotOverride == 1) return 0;
        if (rotOverride == 2) return 90;
        if (rotOverride == 3) return 180;
        if (rotOverride == 4) return 270;
        int dispRot = Compat.displayRotation(activity);
        int dispDeg = dispRot == Surface.ROTATION_90 ? 90
                : (dispRot == Surface.ROTATION_180 ? 180
                : (dispRot == Surface.ROTATION_270 ? 270 : 0));
        // SurfaceTexture.getTransformMatrix() сам поворачивает кадр на sensorOrientation,
        // поэтому компенсировать нужно только поворот экрана.
        return (360 - dispDeg) % 360;
    }

    private void configureFromSpec(String spec) {
        hasCamera = false;
        openCamId = null;
        physicalCamId = null;
        zoomRatio = 1.0f;
        activeShortLabel = "1x";
        try {
            CameraManager cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
            List<String> rearIds = new ArrayList<>();
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics cc = safeChars(cm, id);
                if (cc != null && isBackUsable(cc)) rearIds.add(id);
            }
            if (rearIds.isEmpty()) {
                lastError = "no_rear";
                return;
            }
            String mainId = rearIds.contains("0") ? "0" : rearIds.get(0);

            if (spec == null || spec.isEmpty()) {
                openCamId = mainId;
                activeShortLabel = "1x·" + mainId;
            } else if (spec.startsWith("zoom:")) {
                String[] parts = spec.split(":");
                openCamId = parts.length >= 2 ? parts[1] : mainId;
                zoomRatio = parts.length >= 3 ? parseFloatSafe(parts[2], 0.6f) : 0.6f;
                activeShortLabel = String.format(Locale.US, "%.1fx", zoomRatio);
            } else if (spec.startsWith("phys:")) {
                String[] parts = spec.split(":");
                openCamId = parts.length >= 2 ? parts[1] : mainId;
                physicalCamId = parts.length >= 3 ? parts[2] : null;
                activeShortLabel = "P" + (physicalCamId != null ? physicalCamId : openCamId);
            } else if (spec.startsWith("id:")) {
                openCamId = spec.substring(3);
                activeShortLabel = "C" + openCamId;
            } else {
                // Совместимость со старым форматом сохранённого ID ("0", "2"...)
                openCamId = spec;
                activeShortLabel = "C" + openCamId;
            }

            CameraCharacteristics openCc = safeChars(cm, openCamId);
            if (openCc == null) {
                openCamId = mainId;
                physicalCamId = null;
                zoomRatio = 1.0f;
                openCc = safeChars(cm, openCamId);
            }
            if (openCc == null) {
                lastError = "no_chars";
                return;
            }

            CameraCharacteristics activeCc = openCc;
            if (physicalCamId != null) {
                CameraCharacteristics pcc = safeChars(cm, physicalCamId);
                if (pcc != null) activeCc = pcc;
                else physicalCamId = null;
            }

            // Красивая короткая подпись с реальным зумом
            CameraCharacteristics mainCc = safeChars(cm, mainId);
            if (spec != null && !spec.startsWith("zoom:") && !spec.isEmpty()) {
                float eq = equivZoom(activeCc, normalizedFocal(mainCc), openCamId.equals(mainId) && physicalCamId == null);
                activeShortLabel = formatShortLabel(eq, physicalCamId != null ? physicalCamId : openCamId);
            }

            Integer ori = activeCc.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation = ori != null ? ori : 90;

            StreamConfigurationMap map = activeCc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map != null) {
                Size[] pSizes = map.getOutputSizes(android.graphics.SurfaceTexture.class);
                previewSize = chooseBestSize(pSizes, 960, 720, 4f / 3f);
            }
            camAspect = previewSize.getWidth() / (float) Math.max(1, previewSize.getHeight());

            SizeF phys = activeCc.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
            float[] focals = activeCc.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            if (phys != null && focals != null && focals.length > 0 && focals[0] > 0.5f) {
                float sw = Math.max(phys.getWidth(), phys.getHeight());
                float sh = Math.min(phys.getWidth(), phys.getHeight());
                float tx = sw / (2f * focals[0]);
                float ty = sh / (2f * focals[0]);
                float sensAsp = sw / Math.max(0.1f, sh);
                if (camAspect > sensAsp) ty = tx / camAspect;
                else tx = ty * camAspect;
                // При zoomRatio < 1 (0.6x сверхширик) реальный FOV расширяется в 1/zoomRatio раз
                float invZ = 1f / Math.max(0.4f, zoomRatio);
                fovTanX = clamp(tx * invZ, 0.45f, 1.75f);
                fovTanY = clamp(ty * invZ, 0.35f, 1.45f);
            } else {
                float invZ = 1f / Math.max(0.4f, zoomRatio);
                fovTanX = clamp(0.72f * invZ, 0.45f, 1.75f);
                fovTanY = clamp(fovTanX / Math.max(1f, camAspect), 0.35f, 1.45f);
            }

            flashCamId = findFlashCameraId(ctx);
            Boolean fl = openCc.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
            openCamHasFlash = Boolean.TRUE.equals(fl);

            hasCamera = true;
            lastError = "";
            SizeListener l = sizeListener;
            if (l != null) l.onPreviewSizeChanged(previewSize);
        } catch (Throwable t) {
            lastError = "pick:" + shortErr(t);
        }
    }

    private static Size chooseBestSize(Size[] sizes, int targetW, int targetH, float preferAspect) {
        if (sizes == null || sizes.length == 0) return new Size(targetW, targetH);
        Size best = sizes[0];
        double bestScore = Double.MAX_VALUE;
        for (Size s : sizes) {
            int w = s.getWidth(), h = s.getHeight();
            if (w < 320 || h < 240) continue;
            if (w > 1920 || h > 1440) continue;
            double dw = w - targetW, dh = h - targetH;
            double score = dw * dw + dh * dh;
            if (preferAspect > 0f) {
                double asp = w / (double) h;
                score += Math.abs(asp - preferAspect) * 600000.0;
            }
            if (score < bestScore) {
                bestScore = score;
                best = s;
            }
        }
        return best;
    }

    void setPreviewSurface(Surface s) {
        camH.post(() -> {
            boolean changed = (previewSurface != s);
            previewSurface = s;
            if (wantRunning && previewSurface != null && previewSurface.isValid()) {
                if (camera != null && changed) startSessionLocked();
                else openLocked();
            }
        });
    }

    /** Возвращает ID задней (или первой доступной) камеры со вспышкой, либо null. */
    static String findFlashCameraId(Context c) {
        try {
            CameraManager cm = (CameraManager) c.getApplicationContext().getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) return null;
            String anyFlash = null;
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics ch = safeChars(cm, id);
                if (ch == null) continue;
                Boolean avail = ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                if (!Boolean.TRUE.equals(avail)) continue;
                if (anyFlash == null) anyFlash = id;
                Integer facing = ch.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) return id;
            }
            return anyFlash;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Автономное включение/выключение фонарика, когда CameraBridge не открыт (например, из главного меню). */
    static boolean setStandaloneTorch(Context c, boolean on) {
        try {
            String fid = findFlashCameraId(c);
            if (fid == null) return false;
            CameraManager cm = (CameraManager) c.getApplicationContext().getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) return false;
            cm.setTorchMode(fid, on);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    boolean hasFlash() { return flashCamId != null || openCamHasFlash; }
    boolean isTorchOn() { return torchOn; }

    boolean toggleTorch() {
        boolean next = !torchOn;
        setTorch(next);
        return next;
    }

    void setTorch(final boolean on) {
        torchOn = on;
        camH.post(this::applyTorchLocked);
    }

    void start() {
        wantRunning = true;
        camH.post(this::openLocked);
    }

    void stop() {
        wantRunning = false;
        camH.post(this::closeLocked);
    }

    void release() {
        releasing = true;
        wantRunning = false;
        torchOn = false;
        camH.post(() -> {
            closeLocked();
            setSysTorchLocked(false);
            camThread.quitSafely();
        });
    }

    private void openLocked() {
        if (!wantRunning || !hasCamera || openCamId == null) return;
        if (previewSurface == null || !previewSurface.isValid()) return;
        if (ctx.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            lastError = "no_perm";
            return;
        }
        if (camera != null) {
            if (session == null) startSessionLocked();
            return;
        }
        if (opening) return;
        opening = true;
        try {
            CameraManager cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
            cm.openCamera(openCamId, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice cd) {
                    opening = false;
                    camera = cd;
                    if (!wantRunning) { closeLocked(); return; }
                    startSessionLocked();
                }
                @Override public void onDisconnected(CameraDevice cd) {
                    opening = false;
                    closeLocked();
                }
                @Override public void onError(CameraDevice cd, int error) {
                    opening = false;
                    lastError = "camErr:" + error;
                    closeLocked();
                }
            }, camH);
        } catch (Throwable t) {
            opening = false;
            lastError = "open:" + shortErr(t);
        }
    }

    @SuppressWarnings("deprecation")
    private void startSessionLocked() {
        if (camera == null || previewSurface == null || !previewSurface.isValid()) return;
        closeSessionLocked();
        try {
            final Surface target = previewSurface;
            final CameraCaptureSession.StateCallback stateCb = new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession s) {
                    if (camera == null || !wantRunning) {
                        try { s.close(); } catch (Throwable ignored) { }
                        return;
                    }
                    session = s;
                    try {
                        applySessionRequestLocked(target);
                        if (torchOn && !openCamHasFlash) {
                            setSysTorchLocked(true);
                        }
                        lastError = "";
                    } catch (Throwable t) {
                        lastError = "req:" + shortErr(t);
                    }
                }
                @Override public void onConfigureFailed(CameraCaptureSession s) {
                    lastError = "cfg_fail";
                }
            };

            // На Android 9+ (API 28+) при выборе скрытого физического модуля привязываем OutputConfiguration к нему
            if (Build.VERSION.SDK_INT >= 28 && physicalCamId != null) {
                try {
                    OutputConfiguration oc = new OutputConfiguration(target);
                    oc.setPhysicalCameraId(physicalCamId);
                    SessionConfiguration sc = new SessionConfiguration(
                            SessionConfiguration.SESSION_REGULAR,
                            Collections.singletonList(oc),
                            cmd -> camH.post(cmd),
                            stateCb);
                    camera.createCaptureSession(sc);
                    return;
                } catch (Throwable ignored) {
                    // Фолбэк на обычную сессию
                }
            }
            camera.createCaptureSession(Collections.singletonList(target), stateCb, camH);
        } catch (Throwable t) {
            lastError = "sess:" + shortErr(t);
        }
    }

    private void closeSessionLocked() {
        if (session != null) {
            try { session.close(); } catch (Throwable ignored) { }
            session = null;
        }
    }

    private void applySessionRequestLocked(Surface target) throws Exception {
        if (camera == null || session == null || target == null || !target.isValid()) return;
        CaptureRequest.Builder b = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
        b.addTarget(target);
        b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
        b.set(CaptureRequest.FLASH_MODE,
                torchOn ? CaptureRequest.FLASH_MODE_TORCH : CaptureRequest.FLASH_MODE_OFF);
        if (Build.VERSION.SDK_INT >= 30 && Math.abs(zoomRatio - 1.0f) > 0.02f) {
            try {
                b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio);
            } catch (Throwable ignored) { }
        }
        session.setRepeatingRequest(b.build(), null, camH);
    }

    private void applyTorchLocked() {
        if (camera != null && session != null && previewSurface != null && previewSurface.isValid()) {
            if (openCamHasFlash) {
                try { applySessionRequestLocked(previewSurface); } catch (Throwable ignored) { }
                sysTorchActive = false;
            } else {
                boolean ok = setSysTorchLocked(torchOn);
                if (!ok) {
                    try { applySessionRequestLocked(previewSurface); } catch (Throwable ignored) { }
                }
            }
        } else {
            setSysTorchLocked(torchOn);
        }
    }

    private boolean setSysTorchLocked(boolean on) {
        String fid = flashCamId;
        if (fid == null) fid = findFlashCameraId(ctx);
        if (fid == null) return false;
        try {
            CameraManager cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) return false;
            cm.setTorchMode(fid, on);
            sysTorchActive = on;
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void closeLocked() {
        closeSessionLocked();
        if (camera != null) {
            try { camera.close(); } catch (Throwable ignored) { }
            camera = null;
        }
        if (!releasing && torchOn) {
            setSysTorchLocked(true);
        } else if (sysTorchActive && !torchOn) {
            setSysTorchLocked(false);
        }
    }

    private static float parseFloatSafe(String s, float def) {
        try { return Float.parseFloat(s); } catch (Throwable ignored) { return def; }
    }

    private static String shortErr(Throwable t) {
        String n = t.getClass().getSimpleName();
        String m = t.getMessage();
        if (m == null || m.isEmpty()) return n;
        return n + ":" + (m.length() > 28 ? m.substring(0, 28) : m);
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
