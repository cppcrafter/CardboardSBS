package com.cardboardsbs;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.opengl.Matrix;
import android.os.Bundle;
import android.util.Size;
import android.view.Gravity;
import android.view.Surface;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.Toast;
import java.util.List;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/**
 * Экран живой проверки камеры, переключения объективов (0.6x сверхширик / 1x / физ. модули) и трекинга рук:
 * - Показывает живое видео 60 FPS + 21-точечный скелет рук, кольцо щипка и телеметрию (FPS, мс, размер кадра).
 * - В правом верхнем углу рисует мини-окошко (PiP) с ТОЧНЫМ кадром, который получает нейросеть MediaPipe.
 */
public class CameraTestActivity extends Activity implements GLSurfaceView.Renderer, SurfaceTexture.OnFrameAvailableListener {

    private static final int REQ_CAM = 95;

    private GLSurfaceView gl;
    private CameraBridge cam;
    private GlCameraGrabber grabber;
    private HandTracker hands;
    private OverlayView overlay;
    private List<CameraBridge.CameraOption> camOptions;
    private int camIdx = 0;
    private int rotOverride = 0;
    private boolean imgMode = false;
    private boolean twoHands = false;

    private int camTex = 0;
    private SurfaceTexture camSt;
    private Surface camSurface;
    private final float[] camTexMat = new float[16];
    private final Object camLock = new Object();
    private boolean newCamFrame = false;
    private volatile boolean camHasFrame = false;

    private int vw = 1, vh = 1;
    private volatile float drawOx = 0f, drawOy = 0f, drawW = 1f, drawH = 1f;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        T.load(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        Compat.enableCutout(this);
        Matrix.setIdentityM(camTexMat, 0);

        camOptions = CameraBridge.listCameraOptions(this);
        String savedSpec = Prefs.camIdPref(this);
        for (int i = 0; i < camOptions.size(); i++) {
            if (camOptions.get(i).spec.equals(savedSpec)) { camIdx = i; break; }
        }
        rotOverride = Prefs.camRotOverride(this);
        imgMode = Prefs.handImageMode(this);
        twoHands = Prefs.handTwoHands(this);

        hands = new HandTracker(this);
        grabber = new GlCameraGrabber();
        cam = new CameraBridge(this);
        cam.setRotOverride(rotOverride);
        cam.setSizeListener(sz -> {
            synchronized (camLock) {
                if (camSt != null && sz != null) {
                    try { camSt.setDefaultBufferSize(sz.getWidth(), sz.getHeight()); } catch (Throwable ignored) { }
                }
            }
        });

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        gl = new GLSurfaceView(this);
        gl.setEGLContextClientVersion(2);
        gl.setPreserveEGLContextOnPause(true);
        gl.setRenderer(this);
        root.addView(gl, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        overlay = new OverlayView(this);
        root.addView(overlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        float d = getResources().getDisplayMetrics().density;
        bar.setPadding(Math.round(8 * d), Math.round(8 * d), Math.round(8 * d), Math.round(8 * d));

        Button camBtn = new Button(this);
        camBtn.setAllCaps(false);
        camBtn.setText(T.t("Модуль") + ": " + cam.getCamId());
        camBtn.setOnClickListener(v -> {
            if (camOptions == null || camOptions.isEmpty()) return;
            camIdx = (camIdx + 1) % camOptions.size();
            CameraBridge.CameraOption opt = camOptions.get(camIdx);
            Prefs.setCamIdPref(this, opt.spec);
            cam.setCameraSpec(opt.spec);
            camBtn.setText(T.t("Модуль") + ": " + opt.shortLabel);
            Toast.makeText(this, opt.label, Toast.LENGTH_SHORT).show();
        });
        bar.addView(camBtn);

        Button rotBtn = new Button(this);
        rotBtn.setAllCaps(false);
        rotBtn.setText("↻ " + rotLabel(rotOverride));
        rotBtn.setOnClickListener(v -> {
            rotOverride = (rotOverride + 1) % 5;
            Prefs.setCamRotOverride(this, rotOverride);
            cam.setRotOverride(rotOverride);
            rotBtn.setText("↻ " + rotLabel(rotOverride));
        });
        bar.addView(rotBtn);

        Button hBtn = new Button(this);
        hBtn.setAllCaps(false);
        hBtn.setText(twoHands ? "2H" : "1H");
        hBtn.setOnClickListener(v -> {
            twoHands = !twoHands;
            Prefs.setHandTwoHands(this, twoHands);
            hands.setTwoHandsMode(twoHands);
            hBtn.setText(twoHands ? "2H" : "1H");
        });
        bar.addView(hBtn);

        Button mpBtn = new Button(this);
        mpBtn.setAllCaps(false);
        mpBtn.setText(imgMode ? "IMG" : "VID");
        mpBtn.setOnClickListener(v -> {
            imgMode = !imgMode;
            Prefs.setHandImageMode(this, imgMode);
            hands.setImageMode(imgMode);
            mpBtn.setText(imgMode ? "IMG" : "VID");
        });
        bar.addView(mpBtn);

        if (cam.hasFlash()) {
            Button torchBtn = new Button(this);
            torchBtn.setAllCaps(false);
            torchBtn.setText("🔦");
            torchBtn.setOnClickListener(v -> {
                boolean on = cam.toggleTorch();
                torchBtn.setTextColor(on ? 0xFFFFD54F : 0xFFFFFFFF);
                Toast.makeText(this, on ? T.t("Фонарик включён 🔦") : T.t("Фонарик выключен"), Toast.LENGTH_SHORT).show();
            });
            bar.addView(torchBtn);
        }

        Button closeBtn = new Button(this);
        closeBtn.setAllCaps(false);
        closeBtn.setText(T.t("Закрыть"));
        closeBtn.setOnClickListener(v -> finish());
        bar.addView(closeBtn);

        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        blp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        blp.bottomMargin = Math.round(12 * d);
        root.addView(bar, blp);

        setContentView(root);
        Compat.enableImmersive(this);
        ensurePermAndStart();
    }

    private String rotLabel(int r) {
        String[] n = {T.t("Авто"), "0°", "90°", "180°", "270°"};
        return n[Math.max(0, Math.min(4, r))];
    }

    private void ensurePermAndStart() {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            cam.start();
        } else {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAM);
        }
    }

    @Override public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req == REQ_CAM) {
            if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) cam.start();
            else Toast.makeText(this, T.t("Нет доступа к камере: MR и трекинг рук отключены"), Toast.LENGTH_LONG).show();
        }
    }

    @Override public void onFrameAvailable(SurfaceTexture st) {
        synchronized (camLock) { newCamFrame = true; }
    }

    @Override public void onSurfaceCreated(GL10 unused, EGLConfig config) {
        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        camTex = t[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        camSt = new SurfaceTexture(camTex);
        Size ps = cam != null ? cam.getPreviewSize() : new Size(960, 720);
        camSt.setDefaultBufferSize(ps.getWidth(), ps.getHeight());
        camSt.setOnFrameAvailableListener(this);
        camSurface = new Surface(camSt);

        grabber.initGl();
        if (cam != null) cam.setPreviewSurface(camSurface);
    }

    @Override public void onSurfaceChanged(GL10 unused, int width, int height) {
        vw = Math.max(1, width);
        vh = Math.max(1, height);
    }

    @Override public void onDrawFrame(GL10 unused) {
        boolean gotNew = false;
        synchronized (camLock) {
            if (newCamFrame && camSt != null) {
                camSt.updateTexImage();
                camSt.getTransformMatrix(camTexMat);
                newCamFrame = false;
                camHasFrame = true;
                gotNew = true;
            }
        }

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glViewport(0, 0, vw, vh);
        GLES20.glClearColor(0.04f, 0.05f, 0.07f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

        if (camHasFrame && cam != null) {
            int rot = cam.getRotationDeg();
            float cAsp = cam.getCameraAspect();
            boolean swap = (rot == 90 || rot == 270);
            float effAsp = swap ? (1f / Math.max(0.4f, cAsp)) : cAsp;

            int dw, dh;
            if (vw / (float) vh > effAsp) {
                dh = vh;
                dw = Math.round(vh * effAsp);
            } else {
                dw = vw;
                dh = Math.round(vw / effAsp);
            }
            int ox = (vw - dw) / 2;
            int oy = (vh - dh) / 2;
            drawOx = ox; drawOy = oy; drawW = dw; drawH = dh;

            grabber.drawPreview(camTex, camTexMat, rot, ox, oy, dw, dh);
            if (gotNew) {
                grabber.grabIfReady(camTex, camTexMat, rot, cAsp, bmp -> {
                    if (hands != null) hands.processFrame(bmp);
                    if (overlay != null) overlay.postInvalidate();
                });
            }
        }
        if (overlay != null) overlay.postInvalidate();
    }

    @Override protected void onResume() {
        super.onResume();
        if (gl != null) gl.onResume();
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED && cam != null) {
            cam.start();
        }
    }

    @Override protected void onPause() {
        if (cam != null) cam.stop();
        if (gl != null) gl.onPause();
        super.onPause();
    }

    @Override protected void onDestroy() {
        if (cam != null) cam.release();
        if (grabber != null) grabber.release();
        if (hands != null) hands.release();
        if (camSurface != null) camSurface.release();
        if (camSt != null) camSt.release();
        super.onDestroy();
    }

    private final class OverlayView extends View {
        private final Paint bmpPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final Paint bonePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint tipPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint txtPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF pipRect = new RectF();

        OverlayView(Context c) {
            super(c);
            float d = c.getResources().getDisplayMetrics().density;
            bonePaint.setStrokeWidth(3.5f * d);
            bonePaint.setStrokeCap(Paint.Cap.ROUND);
            bgPaint.setColor(0xBB10141E);
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(2f * d);
            borderPaint.setColor(0xCC5CE1E6);
            txtPaint.setColor(Color.WHITE);
            txtPaint.setTextSize(13f * d);
            txtPaint.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        }

        private void drawSkeleton(Canvas c, HandTracker.Snapshot snap, float ox, float oy, float dw, float dh, float scale) {
            if (snap == null) return;
            float d = getResources().getDisplayMetrics().density * scale;
            bonePaint.setStrokeWidth(3.5f * d);
            for (int h = 0; h < 2; h++) {
                HandTracker.HandData hd = snap.hands[h];
                if (!hd.visible) continue;
                bonePaint.setStyle(Paint.Style.STROKE);
                bonePaint.setColor(hd.pinching ? 0xFF24F588 : 0xFF33C8FF);
                for (int[] bone : HandTracker.BONES) {
                    float x0 = ox + hd.lm[bone[0] * 3] * dw;
                    float y0 = oy + hd.lm[bone[0] * 3 + 1] * dh;
                    float x1 = ox + hd.lm[bone[1] * 3] * dw;
                    float y1 = oy + hd.lm[bone[1] * 3 + 1] * dh;
                    c.drawLine(x0, y0, x1, y1, bonePaint);
                }
                dotPaint.setColor(Color.WHITE);
                for (int k = 0; k < 21; k++) {
                    c.drawCircle(ox + hd.lm[k * 3] * dw, oy + hd.lm[k * 3 + 1] * dh, 4f * d, dotPaint);
                }
                tipPaint.setColor(hd.pinching ? 0xFF24F588 : 0xFFFFD426);
                c.drawCircle(ox + hd.lm[4 * 3] * dw, oy + hd.lm[4 * 3 + 1] * dh, 8f * d, tipPaint);
                c.drawCircle(ox + hd.lm[8 * 3] * dw, oy + hd.lm[8 * 3 + 1] * dh, 8f * d, tipPaint);

                float ax = ox + hd.aimX * dw, ay = oy + hd.aimY * dh;
                c.drawCircle(ax, ay, (hd.pinching ? 10f : 18f) * d, bonePaint);
            }
        }

        @Override protected void onDraw(Canvas c) {
            super.onDraw(c);
            int w = getWidth();
            float d = getResources().getDisplayMetrics().density;

            HandTracker.Snapshot snap = hands != null ? hands.sampleInterpolated() : null;
            if (snap != null && drawW > 10f && drawH > 10f) {
                drawSkeleton(c, snap, drawOx, drawOy, drawW, drawH, 1.0f);
            }

            // Верхняя плашка телеметрии
            String eng = snap == null ? "INIT"
                    : (snap.engineStatus == HandTracker.STATUS_MEDIAPIPE
                    ? ("MP-" + (snap.usingGpu ? "GPU" : "CPU") + "-" + (snap.imageMode ? "I" : "V") + " " + snap.lastInferMs + "ms")
                    : (snap.engineStatus == HandTracker.STATUS_DOWNLOADING ? ("DL " + snap.downloadPercent + "%") : "Offline CV"));
            String err = "";
            if (cam != null && !cam.getLastError().isEmpty()) err = " | CAM:" + cam.getLastError();
            else if (grabber != null && !grabber.getLastError().isEmpty()) err = " | " + grabber.getLastError();
            else if (snap != null && snap.lastError != null && !snap.lastError.isEmpty()) err = " | " + snap.lastError;

            String grabSz = grabber != null ? (grabber.getLastWidth() + "x" + grabber.getLastHeight()) : "";
            String line1 = (cam != null ? cam.getCamId() : "?")
                    + " | " + grabSz
                    + " | ROT " + (cam != null ? cam.getRotationDeg() : 0) + "°"
                    + " | " + (grabber != null ? grabber.getFps() : 0) + " FPS";
            String line2 = eng + " | HANDS: " + (snap != null ? snap.count : 0)
                    + (snap != null && snap.count > 0 && (snap.hands[0].pinching || snap.hands[1].pinching) ? " [PINCH!]" : "")
                    + err;

            float pad = 10f * d;
            float pipW = 112f * d;
            c.drawRoundRect(new RectF(pad, pad, w - pad - pipW - 8f * d, pad + 52f * d), 12f * d, 12f * d, bgPaint);
            c.drawText(line1, pad + 12f * d, pad + 21f * d, txtPaint);
            c.drawText(line2, pad + 12f * d, pad + 42f * d, txtPaint);

            // Мини-окошко (PiP) с реальным Bitmap, который получает MediaPipe!
            Bitmap pip = grabber != null ? grabber.getLastBitmap() : null;
            if (pip != null && !pip.isRecycled()) {
                float pAsp = pip.getWidth() / (float) Math.max(1, pip.getHeight());
                float pw = pipW;
                float ph = pw / Math.max(0.5f, Math.min(2.2f, pAsp));
                float px0 = w - pad - pw;
                float py0 = pad;
                pipRect.set(px0, py0, px0 + pw, py0 + ph);
                c.drawBitmap(pip, null, pipRect, bmpPaint);
                drawSkeleton(c, snap, px0, py0, pw, ph, 0.35f);
                c.drawRect(pipRect, borderPaint);
            }
        }
    }
}
