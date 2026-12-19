package com.cardboardsbs;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.SystemClock;
import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.framework.image.MPImage;
import com.google.mediapipe.tasks.components.containers.Category;
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.core.Delegate;
import com.google.mediapipe.tasks.vision.core.RunningMode;
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker;
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Быстрый и плавный трекинг рук уровня Meta Quest (MediaPipe HandLandmarker 21pt):
 * - Аппаратное ускорение GPU Delegate (авто-фолбэк на CPU, если GPU-делегат не поддерживается).
 * - Быстрый режим 1 руки по умолчанию (пропускает тяжёлый детектор ладони на каждом кадре -> в 3–4× быстрее)
 *   с переключением на 2 руки в один клик.
 * - Привязка слотов по ближайшему расстоянию + подавление дублей (устраняет баг «2 скелета на 1 руке»).
 * - 60 FPS интерполяция всех 21 точки скелета и прицела прямо на потоке рендера (sampleInterpolated()).
 */
final class HandTracker {

    static final String MODEL_NAME = "hand_landmarker.task";
    static final String MODEL_URL =
            "https://storage.googleapis.com/mediapipe-models/hand_landmarker/hand_landmarker/float16/1/hand_landmarker.task";

    static final int STATUS_FALLBACK = 0;
    static final int STATUS_DOWNLOADING = 1;
    static final int STATUS_MEDIAPIPE = 2;

    static final int[][] BONES = {
            {0, 1}, {1, 2}, {2, 3}, {3, 4},
            {0, 5}, {5, 6}, {6, 7}, {7, 8},
            {5, 9}, {9, 10}, {10, 11}, {11, 12},
            {9, 13}, {13, 14}, {14, 15}, {15, 16},
            {13, 17}, {0, 17}, {17, 18}, {18, 19}, {19, 20}
    };

    static final class HandData {
        boolean visible;
        boolean pinching;
        boolean fingerPressed;
        boolean indexPointing;
        boolean okGesture;
        boolean thumbPinky;
        boolean isRight;
        float aimX = 0.5f, aimY = 0.5f;
        float fingerTipX = 0.5f, fingerTipY = 0.5f;
        float pinchStrength;
        float palmScale = 0.18f;
        final float[] lm = new float[21 * 3];

        void copyFrom(HandData o) {
            visible = o.visible;
            pinching = o.pinching;
            fingerPressed = o.fingerPressed;
            indexPointing = o.indexPointing;
            okGesture = o.okGesture;
            thumbPinky = o.thumbPinky;
            isRight = o.isRight;
            aimX = o.aimX;
            aimY = o.aimY;
            fingerTipX = o.fingerTipX;
            fingerTipY = o.fingerTipY;
            pinchStrength = o.pinchStrength;
            palmScale = o.palmScale;
            System.arraycopy(o.lm, 0, lm, 0, lm.length);
        }
    }

    static final class Snapshot {
        final HandData[] hands = {new HandData(), new HandData()};
        int count;
        int engineStatus;
        int downloadPercent;
        int processedFrames;
        int lastInferMs;
        boolean imageMode;
        boolean usingGpu;
        boolean twoHands;
        String lastError = "";
    }

    private static final class OneEuro1D {
        float x, dx; boolean init;
        void reset() { init = false; dx = 0f; }
        float filter(float val, float dt, float minCutoff, float beta) {
            if (!init) { x = val; dx = 0f; init = true; return x; }
            float safeDt = Math.max(0.004f, Math.min(0.15f, dt));
            float rawDx = (val - x) / safeDt;
            dx += (rawDx - dx) * alphaFor(1.0f, safeDt);
            x += (val - x) * alphaFor(minCutoff + beta * Math.abs(dx), safeDt);
            return x;
        }
        private static float alphaFor(float cutoff, float dt) {
            float tau = 1.0f / (float) (2.0 * Math.PI * Math.max(0.05f, cutoff));
            return 1.0f / (1.0f + tau / dt);
        }
    }
    private static final class SmoothFilter {
        final OneEuro1D fx = new OneEuro1D(), fy = new OneEuro1D();
        float x, y, p, s; boolean init;
        void reset() { init = false; fx.reset(); fy.reset(); }
        void update(float nx, float ny, float np, float ns, float dt) {
            if (!init) { x = fx.filter(nx, dt, 1.9f, 0.45f); y = fy.filter(ny, dt, 1.9f, 0.45f); p = np; s = ns; init = true; return; }
            float ps = np > 0.45f ? 0.62f : 1.0f;
            float baseX = fx.filter(nx, dt, 1.8f * ps, 0.52f * ps);
            float baseY = fy.filter(ny, dt, 1.8f * ps, 0.52f * ps);
            // Мягкое опережение 14 мс компенсирует задержку камеры (гасится при щипке ради точности клика)
            float lead = np > 0.40f ? 0f : 0.014f;
            x = Math.max(0f, Math.min(1f, baseX + Math.max(-0.025f, Math.min(0.025f, fx.dx * lead))));
            y = Math.max(0f, Math.min(1f, baseY + Math.max(-0.025f, Math.min(0.025f, fy.dx * lead))));
            p += (np - p) * 0.66f; s += (ns - s) * 0.42f;
        }
    }

    interface PctCb { void onPct(int pct); }
    interface DoneCb { void onDone(boolean ok); }

    private static final long HOLD_MS = 260L;

    private final Context ctx;
    private final Object mpLock = new Object();
    private HandLandmarker landmarker;
    private long lastMpTs = 0L;
    private volatile boolean useImageMode;
    private volatile boolean twoHandsMode;
    private volatile boolean wantGpu;
    private volatile boolean gpuFailed = false;
    private volatile boolean activeGpu = false;

    private volatile int status = STATUS_FALLBACK;
    private volatile int downloadPct = 0;
    private volatile String lastError = "";
    private volatile int processedFrames = 0;
    private volatile int lastInferMs = 0;
    private static final AtomicBoolean downloading = new AtomicBoolean(false);

    private volatile Snapshot latest = new Snapshot();
    private final SmoothFilter[] filters = {new SmoothFilter(), new SmoothFilter()};
    private final HandData[] lastValid = {new HandData(), new HandData()};
    private final float[] lastCenterX = {0.5f, 0.5f};
    private final float[] lastCenterY = {0.5f, 0.5f};
    private final boolean[] prevPinch = {false, false};
    private final int[] pinchConfirmFrames = {0, 0};
    private final long[] pinchCandStartMs = {0L, 0L};
    private final long[] handAppearMs = {0L, 0L};
    private final long[] pokeHoldUntilMs = {0L, 0L};
    private final long[] pokeCooldownUntilMs = {0L, 0L};
    private final float[] prevTipY = {0.5f, 0.5f};
    private final float[] prevTipZ = {0f, 0f};
    private final float[] prevWristX = {0.5f, 0.5f};
    private final float[] prevWristY = {0.5f, 0.5f};
    private final float[] prevPalmRaw = {0.18f, 0.18f};
    private final boolean[] prevTipInit = {false, false};
    private final long[] lastSeenMs = {0L, 0L};
    private long lastFrameMs = 0L;

    // 60 FPS сглаженное состояние для плавной отрисовки скелета и курсора на потоке рендера
    private final Object interpLock = new Object();
    private final Snapshot smoothSnap = new Snapshot();
    private final boolean[] smoothInit = {false, false};
    private long lastInterpMs = 0L;

    private static final int GW = 48, GH = 36;
    private final byte[] skinGrid = new byte[GW * GH];
    private final byte[] visited = new byte[GW * GH];
    private final int[] queue = new int[GW * GH];
    private int[] pixels = new int[0];

    HandTracker(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.useImageMode = Prefs.handImageMode(this.ctx);
        this.twoHandsMode = Prefs.handTwoHands(this.ctx);
        this.wantGpu = Prefs.handGpu(this.ctx);
        initMediaPipeAsync(true);
    }

    static boolean isBundledAssetPresent(Context c) {
        try (InputStream in = c.getApplicationContext().getAssets().open(MODEL_NAME)) {
            return in.available() > 100_000;
        } catch (Throwable ignored) {
            return false;
        }
    }

    static boolean isModelAvailable(Context c) {
        if (isBundledAssetPresent(c)) return true;
        File f = new File(c.getApplicationContext().getFilesDir(), MODEL_NAME);
        return f.exists() && f.length() > 1_000_000L;
    }

    int getStatus() { return status; }
    int getDownloadPercent() { return downloadPct; }
    boolean isImageMode() { return useImageMode; }
    boolean isTwoHandsMode() { return twoHandsMode; }
    boolean isUsingGpu() { return activeGpu; }
    String getLastError() { return lastError; }
    Snapshot getLatest() { return latest; }

    /**
     * Вызывается на каждом кадре рендера (60 FPS) — плавно интерполирует все 21 точку скелета,
     * прицел и щипок к последнему результату MediaPipe, убирая дрожание и «рваный» вид на низком FPS.
     */
    Snapshot sampleInterpolated() {
        Snapshot src = latest;
        long now = SystemClock.uptimeMillis();
        synchronized (interpLock) {
            float dt = lastInterpMs == 0L ? 0.016f : Math.max(0.004f, Math.min(0.08f, (now - lastInterpMs) * 0.001f));
            lastInterpMs = now;

            smoothSnap.engineStatus = src.engineStatus;
            smoothSnap.downloadPercent = src.downloadPercent;
            smoothSnap.processedFrames = src.processedFrames;
            smoothSnap.lastInferMs = src.lastInferMs;
            smoothSnap.imageMode = src.imageMode;
            smoothSnap.usingGpu = src.usingGpu;
            smoothSnap.twoHands = src.twoHands;
            smoothSnap.lastError = src.lastError;

            int visibleCount = 0;
            for (int s = 0; s < 2; s++) {
                HandData target = src.hands[s];
                HandData cur = smoothSnap.hands[s];
                if (!target.visible) {
                    cur.visible = false;
                    cur.pinching = false;
                    cur.fingerPressed = false;
                    cur.indexPointing = false;
                    cur.okGesture = false;
                    cur.thumbPinky = false;
                    cur.pinchStrength = 0f;
                    smoothInit[s] = false;
                    continue;
                }
                visibleCount++;
                if (!smoothInit[s]) {
                    cur.copyFrom(target);
                    smoothInit[s] = true;
                } else {
                    // Адаптивный коэффициент сглаживания: убирает микродрожь в покое, но без задержки при взмахе
                    float move = (float) Math.hypot(target.aimX - cur.aimX, target.aimY - cur.aimY);
                    float rate = 14.0f + Math.min(34f, move * 240f);
                    float k = 1f - (float) Math.exp(-rate * dt);
                    float kLm = 1f - (float) Math.exp(-(rate * 1.25f) * dt);

                    cur.visible = true;
                    cur.pinching = target.pinching;
                    cur.fingerPressed = target.fingerPressed;
                    cur.indexPointing = target.indexPointing;
                    cur.okGesture = target.okGesture;
                    cur.thumbPinky = target.thumbPinky;
                    cur.isRight = target.isRight;
                    cur.aimX += (target.aimX - cur.aimX) * k;
                    cur.aimY += (target.aimY - cur.aimY) * k;
                    cur.fingerTipX += (target.fingerTipX - cur.fingerTipX) * k;
                    cur.fingerTipY += (target.fingerTipY - cur.fingerTipY) * k;
                    cur.pinchStrength += (target.pinchStrength - cur.pinchStrength) * (1f - (float) Math.exp(-18f * dt));
                    cur.palmScale += (target.palmScale - cur.palmScale) * (1f - (float) Math.exp(-10f * dt));
                    for (int i = 0; i < 63; i++) {
                        float d = target.lm[i] - cur.lm[i];
                        float ad = d < 0f ? -d : d;
                        float localK = ad < 0.0025f ? (kLm * 0.28f) : (ad > 0.025f ? Math.min(1f, kLm * 1.28f) : kLm);
                        cur.lm[i] += d * localK;
                    }
                }
            }
            smoothSnap.count = visibleCount;
            return smoothSnap;
        }
    }

    /** Переключает режим MediaPipe между VIDEO и покадровым IMAGE. */
    void setImageMode(final boolean imageMode) {
        if (useImageMode == imageMode) return;
        useImageMode = imageMode;
        reloadMediaPipeAsync();
    }

    /** Переключает количество отслеживаемых рук (1 = быстро, 2 = двуручный зум). */
    void setTwoHandsMode(final boolean twoHands) {
        if (twoHandsMode == twoHands) return;
        twoHandsMode = twoHands;
        reloadMediaPipeAsync();
    }

    private void reloadMediaPipeAsync() {
        new Thread(() -> {
            synchronized (mpLock) {
                if (landmarker != null) {
                    try { landmarker.close(); } catch (Throwable ignored) { }
                    landmarker = null;
                }
                lastMpTs = 0L;
                for (int s = 0; s < 2; s++) {
                    filters[s].reset();
                    lastValid[s].visible = false;
                    lastSeenMs[s] = 0L;
                    handAppearMs[s] = 0L;
                    pokeHoldUntilMs[s] = 0L;
                    pokeCooldownUntilMs[s] = 0L;
                    prevTipInit[s] = false;
                    pinchConfirmFrames[s] = 0;
                    pinchCandStartMs[s] = 0L;
                    prevPinch[s] = false;
                }
            }
            tryLoadMediaPipe();
        }, "mp-reload").start();
    }

    void initMediaPipeAsync(final boolean allowDownload) {
        if (isModelAvailable(ctx)) {
            new Thread(this::tryLoadMediaPipe, "mp-load").start();
            return;
        }
        if (!allowDownload) return;
        downloadModelAsync(ctx, pct -> downloadPct = pct, ok -> {
            if (ok) tryLoadMediaPipe();
            else status = STATUS_FALLBACK;
        });
    }

    static void downloadModelAsync(final Context ctx, final PctCb pctCb, final DoneCb doneCb) {
        if (isModelAvailable(ctx)) {
            if (doneCb != null) doneCb.onDone(true);
            return;
        }
        if (!downloading.compareAndSet(false, true)) return;
        new Thread(() -> {
            boolean ok = false;
            File out = new File(ctx.getApplicationContext().getFilesDir(), MODEL_NAME);
            File tmp = new File(ctx.getApplicationContext().getFilesDir(), MODEL_NAME + ".tmp");
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(MODEL_URL).openConnection();
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(20000);
                conn.setInstanceFollowRedirects(true);
                if (conn.getResponseCode() == 200) {
                    long total = conn.getContentLengthLong();
                    long read = 0L;
                    try (InputStream in = conn.getInputStream();
                         FileOutputStream fos = new FileOutputStream(tmp)) {
                        byte[] buf = new byte[32768];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            fos.write(buf, 0, n);
                            read += n;
                            if (total > 0 && pctCb != null) {
                                pctCb.onPct((int) Math.min(99, (read * 100L) / total));
                            }
                        }
                    }
                    if (tmp.length() > 1_000_000L) {
                        if (out.exists()) out.delete();
                        ok = tmp.renameTo(out);
                    }
                }
            } catch (Throwable ignored) {
                tmp.delete();
            } finally {
                if (conn != null) conn.disconnect();
                downloading.set(false);
            }
            if (doneCb != null) doneCb.onDone(ok);
        }, "mp-download").start();
    }

    private void tryLoadMediaPipe() {
        synchronized (mpLock) {
            if (landmarker != null) {
                status = STATUS_MEDIAPIPE;
                return;
            }
            boolean tryGpuFirst = wantGpu && !gpuFailed;
            if (tryGpuFirst) {
                if (loadWithDelegate(Delegate.GPU)) {
                    activeGpu = true;
                    status = STATUS_MEDIAPIPE;
                    downloadPct = 100;
                    lastError = "";
                    return;
                }
                gpuFailed = true;
            }
            if (loadWithDelegate(Delegate.CPU)) {
                activeGpu = false;
                status = STATUS_MEDIAPIPE;
                downloadPct = 100;
                lastError = "";
            } else {
                activeGpu = false;
                landmarker = null;
                status = STATUS_FALLBACK;
            }
        }
    }

    private boolean loadWithDelegate(Delegate delegate) {
        if (isBundledAssetPresent(ctx)) {
            try {
                BaseOptions base = BaseOptions.builder()
                        .setDelegate(delegate)
                        .setModelAssetPath(MODEL_NAME)
                        .build();
                landmarker = createLandmarker(base, useImageMode, twoHandsMode ? 2 : 1);
                return true;
            } catch (Throwable t1) {
                try (InputStream in = ctx.getAssets().open(MODEL_NAME)) {
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    byte[] tmp = new byte[32768];
                    int n;
                    while ((n = in.read(tmp)) > 0) bo.write(tmp, 0, n);
                    byte[] bytes = bo.toByteArray();
                    ByteBuffer buf = ByteBuffer.allocateDirect(bytes.length);
                    buf.put(bytes);
                    buf.rewind();
                    BaseOptions base = BaseOptions.builder()
                            .setDelegate(delegate)
                            .setModelAssetBuffer(buf)
                            .build();
                    landmarker = createLandmarker(base, useImageMode, twoHandsMode ? 2 : 1);
                    return true;
                } catch (Throwable t2) {
                    lastError = "mp:" + shortErr(t2);
                }
            }
        }
        File model = new File(ctx.getFilesDir(), MODEL_NAME);
        if (!model.exists() || model.length() < 1_000_000L) return false;
        try {
            byte[] bytes = new byte[(int) model.length()];
            try (FileInputStream fis = new FileInputStream(model)) {
                int off = 0, n;
                while (off < bytes.length && (n = fis.read(bytes, off, bytes.length - off)) > 0) {
                    off += n;
                }
            }
            ByteBuffer buf = ByteBuffer.allocateDirect(bytes.length);
            buf.put(bytes);
            buf.rewind();
            BaseOptions base = BaseOptions.builder()
                    .setDelegate(delegate)
                    .setModelAssetBuffer(buf)
                    .build();
            landmarker = createLandmarker(base, useImageMode, twoHandsMode ? 2 : 1);
            return true;
        } catch (Throwable t) {
            lastError = "mp:" + shortErr(t);
            return false;
        }
    }

    private HandLandmarker createLandmarker(BaseOptions base, boolean imageMode, int numHands) {
        HandLandmarker.HandLandmarkerOptions opts =
                HandLandmarker.HandLandmarkerOptions.builder()
                        .setBaseOptions(base)
                        .setRunningMode(imageMode ? RunningMode.IMAGE : RunningMode.VIDEO)
                        .setNumHands(numHands)
                        .setMinHandDetectionConfidence(0.55f)
                        .setMinHandPresenceConfidence(0.50f)
                        .setMinTrackingConfidence(0.50f)
                        .build();
        return HandLandmarker.createFromOptions(ctx, opts);
    }

    void processFrame(Bitmap uprightFrame) {
        if (uprightFrame == null || uprightFrame.isRecycled()) return;
        long now = SystemClock.uptimeMillis();
        float dt = lastFrameMs == 0L ? 0.033f : Math.max(0.01f, Math.min(0.2f, (now - lastFrameMs) * 0.001f));
        lastFrameMs = now;
        processedFrames++;

        Snapshot snap = new Snapshot();
        snap.engineStatus = (downloading.get() && status != STATUS_MEDIAPIPE) ? STATUS_DOWNLOADING : status;
        snap.downloadPercent = downloadPct;
        snap.processedFrames = processedFrames;
        snap.imageMode = useImageMode;
        snap.usingGpu = activeGpu;
        snap.twoHands = twoHandsMode;
        snap.lastError = lastError;

        boolean ranMp = false;
        synchronized (mpLock) {
            if (landmarker != null) {
                MPImage mpImage = null;
                Bitmap mpBmp = null;
                try {
                    long t0 = SystemClock.uptimeMillis();
                    boolean needCopy = (uprightFrame.getConfig() != Bitmap.Config.ARGB_8888);
                    Bitmap srcBmp = needCopy ? uprightFrame.copy(Bitmap.Config.ARGB_8888, false) : uprightFrame;
                    if (srcBmp == null) return;
                    if (needCopy) mpBmp = srcBmp;
                    mpImage = new BitmapImageBuilder(srcBmp).build();
                    HandLandmarkerResult res;
                    if (useImageMode) {
                        res = landmarker.detect(mpImage);
                    } else {
                        long ts = now;
                        if (ts <= lastMpTs) ts = lastMpTs + 1L;
                        lastMpTs = ts;
                        res = landmarker.detectForVideo(mpImage, ts);
                    }
                    lastInferMs = (int) Math.max(0L, SystemClock.uptimeMillis() - t0);
                    snap.lastInferMs = lastInferMs;
                    extractMediaPipe(res, snap, dt, now);
                    snap.engineStatus = STATUS_MEDIAPIPE;
                    lastError = "";
                    snap.lastError = "";
                    ranMp = true;
                } catch (Throwable t) {
                    lastError = "det:" + shortErr(t);
                    snap.lastError = lastError;
                    ranMp = false;
                    // Если GPU-делегат упал на инференсе — откатываемся на CPU; иначе переключаемся на IMAGE
                    if (activeGpu) {
                        gpuFailed = true;
                        reloadMediaPipeAsync();
                    } else if (!useImageMode) {
                        setImageMode(true);
                    }
                } finally {
                    if (mpImage != null) {
                        try { mpImage.close(); } catch (Throwable ignored) { }
                    }
                    if (mpBmp != null && !mpBmp.isRecycled()) {
                        try { mpBmp.recycle(); } catch (Throwable ignored) { }
                    }
                }
            }
        }
        if (!ranMp) {
            extractFallbackCv(uprightFrame, snap, dt, now);
        }
        latest = snap;
    }

    private void extractMediaPipe(HandLandmarkerResult res, Snapshot snap, float dt, long now) {
        List<List<NormalizedLandmark>> all = res.landmarks();
        List<List<Category>> handed = res.handednesses();
        int maxH = twoHandsMode ? 2 : 1;
        int rawN = Math.min(maxH, all.size());

        // 1. Подавление дублей (NMS): отбрасываем второй скелет, если его ладонь ближе 0.16 к первой
        int[] validIdx = new int[2];
        float[] cxArr = new float[2];
        float[] cyArr = new float[2];
        int n = 0;
        for (int i = 0; i < rawN; i++) {
            List<NormalizedLandmark> pts = all.get(i);
            if (pts.size() < 21) continue;
            float cx = (pts.get(0).x() + pts.get(9).x()) * 0.5f;
            float cy = (pts.get(0).y() + pts.get(9).y()) * 0.5f;
            boolean dup = false;
            for (int j = 0; j < n; j++) {
                if (Math.hypot(cx - cxArr[j], cy - cyArr[j]) < 0.16f) {
                    dup = true;
                    break;
                }
            }
            if (!dup) {
                validIdx[n] = i;
                cxArr[n] = cx;
                cyArr[n] = cy;
                n++;
            }
        }

        // 2. Привязка к слотам ПО РАССТОЯНИЮ (а не по шумному handedness!) — убирает «двойной скелет»
        boolean[] usedSlot = {false, false};
        for (int m = 0; m < n; m++) {
            int i = validIdx[m];
            List<NormalizedLandmark> pts = all.get(i);
            float cx = cxArr[m], cy = cyArr[m];

            int slot;
            if (maxH == 1) {
                slot = 0;
            } else {
                slot = -1;
                float bestDist = 0.28f;
                for (int s = 0; s < 2; s++) {
                    if (usedSlot[s] || !lastValid[s].visible) continue;
                    float dist = (float) Math.hypot(cx - lastCenterX[s], cy - lastCenterY[s]);
                    if (dist < bestDist) {
                        bestDist = dist;
                        slot = s;
                    }
                }
                if (slot < 0) slot = usedSlot[0] ? 1 : 0;
            }
            usedSlot[slot] = true;

            boolean isRight = (slot == 0);
            if (handed != null && i < handed.size() && !handed.get(i).isEmpty()) {
                String cat = handed.get(i).get(0).categoryName();
                isRight = "Left".equalsIgnoreCase(cat);
            }

            HandData hd = snap.hands[slot];
            hd.visible = true;
            hd.isRight = isRight;
            for (int k = 0; k < 21; k++) {
                NormalizedLandmark p = pts.get(k);
                hd.lm[k * 3] = p.x();
                hd.lm[k * 3 + 1] = p.y();
                hd.lm[k * 3 + 2] = p.z();
            }

            NormalizedLandmark wrist = pts.get(0);
            NormalizedLandmark idxMcp = pts.get(5);
            NormalizedLandmark midMcp = pts.get(9);
            NormalizedLandmark thumb = pts.get(4);
            NormalizedLandmark index = pts.get(8);

            // Фильтр геометрии: отбрасываем растянутые/сломанные скелеты на краю кадра и фоновый мусор
            float palm2d = (float) Math.hypot(midMcp.x() - wrist.x(), midMcp.y() - wrist.y());
            float idxLen = (float) Math.hypot(index.x() - idxMcp.x(), index.y() - idxMcp.y());
            boolean badGeom = (palm2d < 0.048f || palm2d > 0.52f || idxLen > palm2d * 3.2f
                    || wrist.x() < -0.15f || wrist.x() > 1.15f || wrist.y() < -0.15f || wrist.y() > 1.15f
                    || index.x() < -0.15f || index.x() > 1.15f || index.y() < -0.15f || index.y() > 1.15f);
            if (badGeom) {
                hd.visible = false;
                usedSlot[slot] = false;
                continue;
            }

            if (handAppearMs[slot] == 0L || !lastValid[slot].visible) {
                handAppearMs[slot] = now;
                pinchConfirmFrames[slot] = 0;
                pinchCandStartMs[slot] = 0L;
                prevPinch[slot] = false;
            }

            float clampedPalm = Math.max(0.05f, Math.min(0.45f, palm2d));

            // 3D-расстояние между кончиками большого и указательного пальцев:
            // убирает ложные щипки, когда рука повернута боком к камере!
            float pdx = midMcp.x() - wrist.x();
            float pdy = midMcp.y() - wrist.y();
            float pdz = (midMcp.z() - wrist.z()) * 0.65f;
            float palm3d = (float) Math.sqrt(pdx * pdx + pdy * pdy + pdz * pdz);

            float tdx = thumb.x() - index.x();
            float tdy = thumb.y() - index.y();
            float tdz = (thumb.z() - index.z()) * 0.85f;
            float tipDist3d = (float) Math.sqrt(tdx * tdx + tdy * tdy + tdz * tdz);
            float ratio = tipDist3d / Math.max(0.050f, palm3d);

            // Определяем позы пальцев: указательный, «ОК» (👌) и «большой + мизинец» (🤏)
            NormalizedLandmark idxPip = pts.get(6);
            NormalizedLandmark midPip = pts.get(10);
            NormalizedLandmark midTip = pts.get(12);
            NormalizedLandmark ringPip = pts.get(14);
            NormalizedLandmark ringTip = pts.get(16);
            NormalizedLandmark pinkyPip = pts.get(18);
            NormalizedLandmark pinkyTip = pts.get(20);
            float dIdxTipW = (float) Math.hypot(index.x() - wrist.x(), index.y() - wrist.y());
            float dIdxPipW = (float) Math.hypot(idxPip.x() - wrist.x(), idxPip.y() - wrist.y());
            float dMidTipW = (float) Math.hypot(midTip.x() - wrist.x(), midTip.y() - wrist.y());
            float dMidPipW = (float) Math.hypot(midPip.x() - wrist.x(), midPip.y() - wrist.y());
            float dRingW = (float) Math.hypot(ringTip.x() - wrist.x(), ringTip.y() - wrist.y());
            float dRingPipW = (float) Math.hypot(ringPip.x() - wrist.x(), ringPip.y() - wrist.y());
            float dPinkyW = (float) Math.hypot(pinkyTip.x() - wrist.x(), pinkyTip.y() - wrist.y());
            float dPinkyPipW = (float) Math.hypot(pinkyPip.x() - wrist.x(), pinkyPip.y() - wrist.y());

            boolean idxExtended = (dIdxTipW > dIdxPipW * 1.15f) && (idxLen > palm2d * 0.50f);
            boolean pointingPose = idxExtended && (dRingW < dIdxTipW * 0.82f) && (dPinkyW < dIdxTipW * 0.76f);

            // 3D-расстояние между кончиками большого пальца (#4) и мизинца (#20)
            float pkdx = thumb.x() - pinkyTip.x();
            float pkdy = thumb.y() - pinkyTip.y();
            float pkdz = (thumb.z() - pinkyTip.z()) * 0.85f;
            float thumbPinkyRatio = (float) Math.sqrt(pkdx * pkdx + pkdy * pkdy + pkdz * pkdz) / Math.max(0.050f, palm3d);

            boolean midExt = (dMidTipW > dMidPipW * 1.12f) && (dMidTipW > palm2d * 1.16f);
            boolean ringExt = (dRingW > dRingPipW * 1.10f) && (dRingW > palm2d * 1.08f);
            boolean pinkyExt = (dPinkyW > dPinkyPipW * 1.08f) && (dPinkyW > palm2d * 0.92f);
            int extOther = (midExt ? 1 : 0) + (ringExt ? 1 : 0) + (pinkyExt ? 1 : 0);

            // Жест «ОК» (👌): большой + указательный сомкнуты в кольцо, остальные пальцы вытянуты, мизинец далеко от большого
            boolean isOkGesture = (ratio < 0.44f) && (thumbPinkyRatio > 0.56f) && midExt && (extOther >= 2);
            // Жест «Большой + мизинец»: кончик большого касается мизинца, а указательный НЕ сомкнут с большим
            boolean isThumbPinky = (thumbPinkyRatio < 0.46f) && (ratio > 0.48f);

            float rawStrength = Math.max(0f, Math.min(1f, (0.64f - ratio) / (0.64f - 0.30f)));
            float pinchMidX = (thumb.x() + index.x()) * 0.5f;
            float pinchMidY = (thumb.y() + index.y()) * 0.5f;
            // В позе указательного пальца прицел ведётся прямо кончиком пальца, при щипке — центром щипка
            float rawAimX = (pointingPose && ratio > 0.46f)
                    ? (index.x() * 0.86f + idxMcp.x() * 0.14f)
                    : (pinchMidX * 0.72f + idxMcp.x() * 0.28f);
            float rawAimY = (pointingPose && ratio > 0.46f)
                    ? (index.y() * 0.86f + idxMcp.y() * 0.14f)
                    : (pinchMidY * 0.72f + idxMcp.y() * 0.28f);

            float prevAx = filters[slot].init ? filters[slot].x : rawAimX;
            float prevAy = filters[slot].init ? filters[slot].y : rawAimY;
            float aimSpeed = (float) Math.hypot(rawAimX - prevAx, rawAimY - prevAy) / Math.max(dt, 0.016f);

            filters[slot].update(rawAimX, rawAimY, rawStrength, clampedPalm, dt);
            hd.aimX = filters[slot].x;
            hd.aimY = filters[slot].y;
            hd.fingerTipX = index.x();
            hd.fingerTipY = index.y();
            hd.indexPointing = pointingPose;
            hd.okGesture = isOkGesture;
            hd.thumbPinky = isThumbPinky;
            hd.pinchStrength = filters[slot].p;
            hd.palmScale = filters[slot].s;

            // Защита от ложных срабатываний щипка:
            // 1) 260 мс после появления руки клик заблокирован
            // 2) При быстром взмахе руки (aimSpeed > 1.75) новый щипок не запускается
            // 3) Щипок требует подтверждения 2 кадра подряд (>=45 мс) при ratio < 0.34
            boolean p = prevPinch[slot];
            boolean warmedUp = (now - handAppearMs[slot]) >= 180L;
            if (!p) {
                if (warmedUp && ratio < 0.34f && aimSpeed < 1.75f) {
                    if (pinchConfirmFrames[slot] == 0) pinchCandStartMs[slot] = now;
                    pinchConfirmFrames[slot]++;
                    if (pinchConfirmFrames[slot] >= 2 && (now - pinchCandStartMs[slot]) >= 32L) {
                        p = true;
                    }
                } else {
                    pinchConfirmFrames[slot] = 0;
                    pinchCandStartMs[slot] = 0L;
                }
            } else {
                if (ratio > 0.46f) {
                    p = false;
                    pinchConfirmFrames[slot] = 0;
                    pinchCandStartMs[slot] = 0L;
                }
            }
            prevPinch[slot] = p;
            hd.pinching = p;

            // Детектор нажатия указательным пальцем (тычок вперёд или кивок пальцем вниз при спокойном запястье)
            float safeDt = Math.max(dt, 0.016f);
            float tipZRel = index.z() - wrist.z();
            if (prevTipInit[slot] && warmedUp && !p && now >= pokeCooldownUntilMs[slot]) {
                float wristSpeed = (float) Math.hypot(wrist.x() - prevWristX[slot], wrist.y() - prevWristY[slot]) / safeDt;
                float tipVelY = (index.y() - prevTipY[slot]) / safeDt;
                float tipVelZ = (tipZRel - prevTipZ[slot]) / safeDt;
                float palmVel = (clampedPalm - prevPalmRaw[slot]) / safeDt;
                // Вариант 1: быстрый кивок кончиком указательного пальца вниз (как нажатие клавиши) при спокойной кисти
                boolean tapDown = pointingPose && wristSpeed < 0.32f && tipVelY > 0.58f && aimSpeed < 1.35f;
                // Вариант 2: чёткий тычок вытянутым пальцем вперёд (от камеры) при спокойном прицеле
                boolean pokeForward = idxExtended && wristSpeed < 0.65f && aimSpeed < 0.90f
                        && ((palmVel < -0.22f && tipVelZ > 0.08f) || tipVelZ > 0.42f);
                if (tapDown || pokeForward) {
                    pokeHoldUntilMs[slot] = now + 145L;
                    pokeCooldownUntilMs[slot] = now + 310L;
                }
            }
            prevTipY[slot] = index.y();
            prevTipZ[slot] = tipZRel;
            prevWristX[slot] = wrist.x();
            prevWristY[slot] = wrist.y();
            prevPalmRaw[slot] = clampedPalm;
            prevTipInit[slot] = true;
            hd.fingerPressed = (now < pokeHoldUntilMs[slot]);
            if (hd.fingerPressed && hd.pinchStrength < 0.85f) hd.pinchStrength = 0.92f;

            lastValid[slot].copyFrom(hd);
            lastCenterX[slot] = cx;
            lastCenterY[slot] = cy;
            lastSeenMs[slot] = now;
            snap.count++;
        }

        // 3. Удержание руки на HOLD_MS, но без дублирования уже активной руки!
        for (int s = 0; s < 2; s++) {
            if (s >= maxH) {
                snap.hands[s].visible = false;
                lastValid[s].visible = false;
                filters[s].reset();
                prevPinch[s] = false;
                continue;
            }
            if (!usedSlot[s]) {
                long age = now - lastSeenMs[s];
                boolean overlapsActive = false;
                for (int m = 0; m < n; m++) {
                    if (Math.hypot(lastCenterX[s] - cxArr[m], lastCenterY[s] - cyArr[m]) < 0.18f) {
                        overlapsActive = true;
                        break;
                    }
                }
                if (!overlapsActive && lastSeenMs[s] > 0L && age <= HOLD_MS && lastValid[s].visible) {
                    snap.hands[s].copyFrom(lastValid[s]);
                    // Не растягиваем щипок дольше 90 мс при пропуске кадра, чтобы тап не превращался в долгое нажатие (Long Press)
                    if (age > 45L) {
                        snap.hands[s].pinching = false;
                        snap.hands[s].fingerPressed = false;
                        snap.hands[s].okGesture = false;
                        snap.hands[s].thumbPinky = false;
                        prevPinch[s] = false;
                    }
                    snap.count++;
                } else if (overlapsActive || age > HOLD_MS) {
                    filters[s].reset();
                    prevPinch[s] = false;
                    pinchConfirmFrames[s] = 0;
                    pinchCandStartMs[s] = 0L;
                    handAppearMs[s] = 0L;
                    pokeHoldUntilMs[s] = 0L;
                    prevTipInit[s] = false;
                    lastValid[s].visible = false;
                }
            }
        }
    }

    private void extractFallbackCv(Bitmap bmp, Snapshot snap, float dt, long now) {
        int bw = bmp.getWidth(), bh = bmp.getHeight();
        if (bw <= 0 || bh <= 0) return;
        if (pixels.length != bw * bh) pixels = new int[bw * bh];
        bmp.getPixels(pixels, 0, bw, 0, 0, bw, bh);

        for (int gy = 0; gy < GH; gy++) {
            int py = (gy * bh) / GH;
            int rowOff = py * bw;
            for (int gx = 0; gx < GW; gx++) {
                int px = (gx * bw) / GW;
                int c = pixels[rowOff + px];
                int r = (c >> 16) & 0xFF;
                int g = (c >> 8) & 0xFF;
                int b = c & 0xFF;
                int y  = (77 * r + 150 * g + 29 * b) >> 8;
                int cb = ((-43 * r - 85 * g + 128 * b) >> 8) + 128;
                int cr = ((128 * r - 107 * g - 21 * b) >> 8) + 128;
                int maxC = Math.max(r, Math.max(g, b));
                int minC = Math.min(r, Math.min(g, b));
                boolean isSkin = (y > 42 && y < 240
                        && cb >= 74 && cb <= 132
                        && cr >= 129 && cr <= 180
                        && r > g && r > b && (maxC - minC) > 12);
                skinGrid[gy * GW + gx] = isSkin ? (byte) 1 : (byte) 0;
                visited[gy * GW + gx] = 0;
            }
        }

        int[] bestArea = {0, 0};
        float[] bestCx = {0, 0}, bestCy = {0, 0}, bestTopX = {0, 0}, bestTopY = {0, 0};
        float[] bestSolidity = {0, 0}, bestScale = {0, 0};

        int minCells = (GW * GH) / 90;
        int maxCells = (GW * GH) / 2;

        for (int idx = 0; idx < GW * GH; idx++) {
            if (skinGrid[idx] == 0 || visited[idx] != 0) continue;
            int head = 0, tail = 0;
            queue[tail++] = idx;
            visited[idx] = 1;
            int area = 0, sumX = 0, sumY = 0;
            int minX = GW, maxX = 0, minY = GH, maxY = 0;
            int topSumX = 0, topCnt = 0;

            while (head < tail) {
                int cur = queue[head++];
                int cx = cur % GW, cy = cur / GW;
                area++;
                sumX += cx; sumY += cy;
                if (cx < minX) minX = cx;
                if (cx > maxX) maxX = cx;
                if (cy < minY) minY = cy;
                if (cy > maxY) maxY = cy;
                int n1 = cur - 1, n2 = cur + 1, n3 = cur - GW, n4 = cur + GW;
                if (cx > 0 && skinGrid[n1] != 0 && visited[n1] == 0) { visited[n1] = 1; queue[tail++] = n1; }
                if (cx < GW - 1 && skinGrid[n2] != 0 && visited[n2] == 0) { visited[n2] = 1; queue[tail++] = n2; }
                if (cy > 0 && skinGrid[n3] != 0 && visited[n3] == 0) { visited[n3] = 1; queue[tail++] = n3; }
                if (cy < GH - 1 && skinGrid[n4] != 0 && visited[n4] == 0) { visited[n4] = 1; queue[tail++] = n4; }
            }

            if (area < minCells || area > maxCells) continue;
            int topCut = minY + Math.max(1, (maxY - minY) / 4);
            for (int k = 0; k < tail; k++) {
                int cur = queue[k];
                int cy = cur / GW;
                if (cy <= topCut) {
                    topSumX += (cur % GW);
                    topCnt++;
                }
            }
            float bboxArea = Math.max(1f, (maxX - minX + 1) * (maxY - minY + 1));
            float solidity = area / bboxArea;
            float cx = (sumX / (float) area) / GW;
            float cy = (sumY / (float) area) / GH;
            float tx = topCnt > 0 ? (topSumX / (float) topCnt) / GW : cx;
            float ty = (minY + 0.5f) / GH;
            float sc = Math.max(0.08f, Math.min(0.42f, (maxY - minY + 1f) / GH * 0.65f));

            if (area > bestArea[0]) {
                bestArea[1] = bestArea[0]; bestCx[1] = bestCx[0]; bestCy[1] = bestCy[0];
                bestTopX[1] = bestTopX[0]; bestTopY[1] = bestTopY[0];
                bestSolidity[1] = bestSolidity[0]; bestScale[1] = bestScale[0];

                bestArea[0] = area; bestCx[0] = cx; bestCy[0] = cy;
                bestTopX[0] = tx; bestTopY[0] = ty;
                bestSolidity[0] = solidity; bestScale[0] = sc;
            } else if (area > bestArea[1]) {
                bestArea[1] = area; bestCx[1] = cx; bestCy[1] = cy;
                bestTopX[1] = tx; bestTopY[1] = ty;
                bestSolidity[1] = solidity; bestScale[1] = sc;
            }
        }

        int maxH = twoHandsMode ? 2 : 1;
        int found = Math.min(maxH, (bestArea[0] > 0 ? 1 : 0) + (bestArea[1] > 0 ? 1 : 0));
        if (found == 2 && bestCx[0] < bestCx[1]) {
            float t;
            t = bestCx[0]; bestCx[0] = bestCx[1]; bestCx[1] = t;
            t = bestCy[0]; bestCy[0] = bestCy[1]; bestCy[1] = t;
            t = bestTopX[0]; bestTopX[0] = bestTopX[1]; bestTopX[1] = t;
            t = bestTopY[0]; bestTopY[0] = bestTopY[1]; bestTopY[1] = t;
            t = bestSolidity[0]; bestSolidity[0] = bestSolidity[1]; bestSolidity[1] = t;
            t = bestScale[0]; bestScale[0] = bestScale[1]; bestScale[1] = t;
        }

        for (int s = 0; s < 2; s++) {
            if (s < found) {
                HandData hd = snap.hands[s];
                hd.visible = true;
                hd.isRight = (s == 0);
                float rawStrength = Math.max(0f, Math.min(1f, (bestSolidity[s] - 0.54f) / 0.18f));
                float aimX = bestTopX[s] * 0.6f + bestCx[s] * 0.4f;
                float aimY = bestTopY[s] * 0.55f + bestCy[s] * 0.45f;
                filters[s].update(aimX, aimY, rawStrength, bestScale[s], dt);
                hd.aimX = filters[s].x;
                hd.aimY = filters[s].y;
                hd.pinchStrength = filters[s].p;
                hd.palmScale = filters[s].s;

                boolean p = prevPinch[s];
                if (!p && hd.pinchStrength > 0.62f) p = true;
                else if (p && hd.pinchStrength < 0.34f) p = false;
                prevPinch[s] = p;
                hd.pinching = p;
                synthesizeHandSkeleton(hd, bestCx[s], bestCy[s], hd.palmScale, hd.isRight, hd.pinchStrength);
                lastSeenMs[s] = now;
                snap.count++;
            } else if (now - lastSeenMs[s] > HOLD_MS) {
                filters[s].reset();
                prevPinch[s] = false;
            }
        }
    }

    private static void synthesizeHandSkeleton(HandData hd, float cx, float cy, float sc, boolean right, float pinch) {
        float dir = right ? -1f : 1f;
        float wx = cx, wy = cy + sc * 0.55f;
        setLm(hd.lm, 0, wx, wy);
        float ix = hd.aimX, iy = hd.aimY;
        setLm(hd.lm, 1, wx + dir * sc * 0.28f, wy - sc * 0.12f);
        setLm(hd.lm, 2, wx + dir * sc * 0.44f, wy - sc * 0.34f);
        setLm(hd.lm, 3, wx + dir * sc * (0.48f - 0.25f * pinch), wy - sc * (0.58f + 0.15f * pinch));
        setLm(hd.lm, 4, (wx + dir * sc * 0.42f) * (1f - pinch) + ix * pinch,
                (wy - sc * 0.78f) * (1f - pinch) + iy * pinch);

        float[] fx = {dir * 0.20f, -dir * 0.02f, -dir * 0.22f, -dir * 0.40f};
        float[] fl = {0.95f, 1.05f, 0.94f, 0.76f};
        for (int f = 0; f < 4; f++) {
            int base = 5 + f * 4;
            float bx = wx + fx[f] * sc;
            float by = wy - sc * 0.52f;
            float curl = (f == 0) ? (pinch * 0.18f) : (pinch * 0.45f);
            setLm(hd.lm, base, bx, by);
            setLm(hd.lm, base + 1, bx + fx[f] * sc * 0.15f, by - sc * fl[f] * (0.34f - curl * 0.15f));
            setLm(hd.lm, base + 2, bx + fx[f] * sc * 0.22f, by - sc * fl[f] * (0.64f - curl * 0.35f));
            if (f == 0) {
                setLm(hd.lm, base + 3, ix, iy);
            } else {
                setLm(hd.lm, base + 3, bx + fx[f] * sc * 0.26f, by - sc * fl[f] * (0.92f - curl * 0.55f));
            }
        }
    }

    private static void setLm(float[] lm, int i, float x, float y) {
        lm[i * 3] = x;
        lm[i * 3 + 1] = y;
        lm[i * 3 + 2] = 0f;
    }

    private static String shortErr(Throwable t) {
        String n = t.getClass().getSimpleName();
        String m = t.getMessage();
        if (m == null || m.isEmpty()) return n;
        return n + ":" + (m.length() > 30 ? m.substring(0, 30) : m);
    }

    void release() {
        synchronized (mpLock) {
            if (landmarker != null) {
                try { landmarker.close(); } catch (Throwable ignored) { }
                landmarker = null;
            }
        }
    }
}
