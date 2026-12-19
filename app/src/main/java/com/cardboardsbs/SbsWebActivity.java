package com.cardboardsbs;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.opengl.Matrix;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Size;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.Toast;
import java.util.Locale;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/**
 * Среда запуска .sbs приложений на Godot (WebGL), Unity (WebGL) и HTML5:
 * - Поднимает локальный HTTP-сервер 127.0.0.1 (корректные MIME, WASM, COOP/COEP, gzip/br).
 * - В режиме MR включает прозрачный WebView поверх живой стерео/моно камеры (Camera2 + OpenGL).
 * - Пробрасывает в JS живой мост `window.CardboardSBS` с 6DOF головой, Gear VR Controller, Joy-Con,
 *   руками MediaPipe, параметрами линз Cardboard, сохранением и вибрацией.
 */
public class SbsWebActivity extends Activity implements GLSurfaceView.Renderer, SurfaceTexture.OnFrameAvailableListener {

    static final String EXTRA_APP_ID = "sbs_app_id";
    private static final int REQ_CAM = 105;

    private SbsPackage pkg;
    private SbsLocalServer server;
    private SharedPreferences appPrefs;
    private WebView webView;
    private GLSurfaceView camGl;
    private GlCameraGrabber grabber;
    private CameraBridge cameraBridge;
    private SpatialHeadTracker headTracker;
    private VisualOdometry6Dof visualOdom;
    private HandTracker handTracker;
    private GearVrController gearVr;
    private DaydreamController daydream;
    private MotionControllerInput motionInput;

    private volatile boolean isMr;
    private volatile boolean stereoCameraBg;
    private boolean vrHandGestures = true;
    private VrGestureOverlayView vrGestureOverlay;
    private boolean padStartDown = false, padSelectDown = false, padR3Down = false;
    private float prevVrTpX = 0f;
    private int prevVrVolMask = 0;
    private volatile boolean destroyed = false;
    private boolean camRequested = false;

    private int camTex = 0;
    private SurfaceTexture camSt;
    private Surface camSurface;
    private final float[] camTexMat = new float[16];
    private final Object camLock = new Object();
    private boolean newCamFrame = false;
    private volatile boolean camHasFrame = false;
    private int vw = 1, vh = 1;

    private final float[] headR = new float[9];
    private final float[] headPos = new float[3];
    private final float[] ctrlEuler = new float[3];
    private volatile String latestStateJson = "{}";
    private long startMs = 0L;
    private final Handler uiH = new Handler(Looper.getMainLooper());
    private Button mrBtn, torchBtn;

    private final Runnable bridgeTick = new Runnable() {
        @Override public void run() {
            if (destroyed) return;
            pushBridgeState();
            uiH.postDelayed(this, 20L); // ~50 Гц в JS
        }
    };

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        T.load(this);
        String appId = getIntent().getStringExtra(EXTRA_APP_ID);
        pkg = SbsPackage.findById(this, appId);
        String fm = getIntent().getStringExtra(SbsAppActivity.EXTRA_FORCE_MODE);
        if (pkg != null && fm != null && !fm.isEmpty()) { pkg.mode = fm; }
        if (pkg == null || !pkg.isWebBased()) {
            Toast.makeText(this, T.t("Приложение .sbs не найдено"), Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        Compat.enableCutout(this);
        startMs = SystemClock.uptimeMillis();
        appPrefs = getSharedPreferences("sbs_data_" + pkg.id, Context.MODE_PRIVATE);
        isMr = pkg.isMrMode();
        stereoCameraBg = !Prefs.winMonoPreview(this) && !pkg.isWindowMode();
        Matrix.setIdentityM(camTexMat, 0);

        try {
            server = new SbsLocalServer(pkg.dir);
            server.start();
        } catch (Throwable t) {
            Toast.makeText(this, "HTTP: " + t.getMessage(), Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        headTracker = new SpatialHeadTracker(this);
        headTracker.setEnabled(Prefs.winHead(this));
        headTracker.setSixDof(Prefs.win6Dof(this), Prefs.win6DofSens(this));
        visualOdom = new VisualOdometry6Dof();
        vrHandGestures = Prefs.vrHandGestures(this);
        handTracker = (Prefs.winHands(this) || vrHandGestures) ? new HandTracker(this) : null;
        grabber = new GlCameraGrabber();
        cameraBridge = new CameraBridge(this);
        cameraBridge.setRotOverride(Prefs.camRotOverride(this));
        gearVr = new GearVrController(this);
        daydream = new DaydreamController(this);
        motionInput = new MotionControllerInput(this);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        // Слой 1: живая камера MR (позади прозрачного WebView, если режим MR)
        camGl = new GLSurfaceView(this);
        camGl.setEGLContextClientVersion(2);
        camGl.setPreserveEGLContextOnPause(true);
        camGl.setRenderer(this);
        camGl.setVisibility((isMr || vrHandGestures) ? View.VISIBLE : View.GONE);
        root.addView(camGl, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // Слой 2: WebGL 2.0 WebView (Godot / Unity / HTML5)
        webView = new WebView(this);
        webView.setBackgroundColor(pkg.transparent || isMr ? Color.TRANSPARENT : Color.BLACK);
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setAllowFileAccess(false);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);
        ws.setCacheMode(WebSettings.LOAD_NO_CACHE);
        webView.addJavascriptInterface(new JsBridge(), "CardboardSBSNative");

        webView.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onConsoleMessage(ConsoleMessage cm) {
                return true;
            }
        });
        webView.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView view, String url) {
                injectJsWrapper();
            }
        });
        root.addView(webView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        vrGestureOverlay = new VrGestureOverlayView(this, new VrGestureOverlayView.Listener() {
            @Override public void onGestureRecenterCamera() { recenterAll(); }
            @Override public void onGestureCloseGame() { finish(); }
            @Override public void onGesturePauseStateChanged(boolean paused) { padStartDown = false; padSelectDown = false; padR3Down = false; }
        });
        vrGestureOverlay.setGameTitle(pkg.name);
        vrGestureOverlay.setStereo(stereoCameraBg);
        vrGestureOverlay.setEnabledGestures(vrHandGestures);
        root.addView(vrGestureOverlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // Верхняя компактная панель (MR/VR, Центр, Выход)
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        float d = getResources().getDisplayMetrics().density;

        mrBtn = new Button(this);
        mrBtn.setAllCaps(false);
        mrBtn.setText(isMr ? "MR" : "VR");
        mrBtn.setOnClickListener(v -> toggleMr());
        bar.addView(mrBtn);

        Button ctrBtn = new Button(this);
        ctrBtn.setText("⌖");
        ctrBtn.setOnClickListener(v -> recenterAll());
        bar.addView(ctrBtn);

        torchBtn = new Button(this);
        torchBtn.setAllCaps(false);
        torchBtn.setText("🔦");
        torchBtn.setVisibility(cameraBridge.hasFlash() ? View.VISIBLE : View.GONE);
        torchBtn.setOnClickListener(v -> {
            boolean on = cameraBridge.toggleTorch();
            torchBtn.setTextColor(on ? 0xFFFFD54F : 0xFFFFFFFF);
            torchBtn.setAlpha(on ? 0.98f : 0.62f);
            Toast.makeText(this, on ? T.t("Фонарик включён 🔦") : T.t("Фонарик выключен"), Toast.LENGTH_SHORT).show();
        });
        bar.addView(torchBtn);

        Button exitBtn = new Button(this);
        exitBtn.setText("✕");
        exitBtn.setOnClickListener(v -> finish());
        bar.addView(exitBtn);

        for (int i = 0; i < bar.getChildCount(); i++) {
            Button btn = (Button) bar.getChildAt(i);
            btn.setTextSize(10);
            btn.setAlpha(0.62f);
            btn.setPadding(Math.round(4 * d), 0, Math.round(4 * d), 0);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    Math.round((i == 0 ? 48 : 36) * d), Math.round(32 * d));
            if (i > 0) lp.leftMargin = Math.round(3 * d);
            btn.setLayoutParams(lp);
        }
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        blp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        blp.topMargin = Math.round(8 * d);
        root.addView(bar, blp);

        setContentView(root);
        Compat.enableImmersive(this);
        applyCameraState();
        webView.loadUrl(server.urlFor(pkg.entry));
    }

    private void injectJsWrapper() {
        String js = "window.CardboardSBS = window.CardboardSBS || {"
                + "  _state: {},"
                + "  getState: function(){ try { return JSON.parse(CardboardSBSNative.getStateJson()); } catch(e){ return this._state; } },"
                + "  setMr: function(on){ CardboardSBSNative.setMr(!!on); },"
                + "  recenter: function(){ CardboardSBSNative.recenter(); },"
                + "  vibrate: function(ms){ CardboardSBSNative.vibrate(ms|0); },"
                + "  toast: function(m){ CardboardSBSNative.toast(String(m)); },"
                + "  save: function(k,v){ CardboardSBSNative.save(String(k), String(v)); },"
                + "  load: function(k,d){ return CardboardSBSNative.load(String(k), d==null?'':String(d)); },"
                + "  exit: function(){ CardboardSBSNative.exit(); }"
                + "};";
        if (webView != null) webView.evaluateJavascript(js, null);
    }

    private void pushBridgeState() {
        if (headTracker != null) {
            headTracker.getCameraToRoom(headR);
            headTracker.getHeadPos(headPos);
        }
        float hYaw = (float) Math.atan2(-headR[2], headR[8]);
        float hPitch = (float) Math.asin(Math.max(-0.98f, Math.min(0.98f, -headR[5])));
        float hRoll = (float) Math.atan2(headR[3], headR[4]);

        boolean gvConn = gearVr != null && gearVr.isConnected();
        boolean ddConn = daydream != null && daydream.isConnected();
        boolean jcImu = motionInput != null && motionInput.hasLiveImu();
        int btns = gvConn ? gearVr.getButtons() : (ddConn ? daydream.getGearVrMappedButtons() : 0);
        if (gvConn) gearVr.getEuler(ctrlEuler);
        else if (ddConn) daydream.getEuler(ctrlEuler);
        else if (jcImu) motionInput.getEuler(ctrlEuler);
        else ctrlEuler[0] = ctrlEuler[1] = ctrlEuler[2] = 0f;

        HandTracker.Snapshot hsAll = handTracker != null ? handTracker.getLatest() : null;
        boolean menuPaused = false;
        if (vrGestureOverlay != null) {
            boolean ctrlRecHold = ((btns & GearVrController.BTN_HOME) != 0) || padSelectDown || padR3Down;
            boolean ctrlPauseHold = ((btns & GearVrController.BTN_BACK) != 0) || padStartDown;
            boolean cClick = false, cLeft = false, cRight = false, cBack = false;
            if (vrGestureOverlay.isMenuOpen()) {
                if (gvConn || ddConn || jcImu) {
                    vrGestureOverlay.setControllerAim(true, ctrlEuler[0], ctrlEuler[1]);
                } else {
                    vrGestureOverlay.setControllerAim(false, 0f, 0f);
                }
                cClick = (btns & (GearVrController.BTN_TRIGGER | GearVrController.BTN_TOUCH)) != 0;
                cBack = (btns & GearVrController.BTN_BACK) != 0;
                float tx = gvConn ? (gearVr.isTouching() ? gearVr.getTouchX() : 0f)
                        : (ddConn && daydream.isTouching() ? daydream.getTouchX() : 0f);
                if (tx < -0.45f && prevVrTpX >= -0.45f) cLeft = true;
                if (tx > 0.45f && prevVrTpX <= 0.45f) cRight = true;
                prevVrTpX = tx;
                int volMask = btns & (GearVrController.BTN_VOL_UP | GearVrController.BTN_VOL_DN);
                if ((volMask & GearVrController.BTN_VOL_DN) != 0 && (prevVrVolMask & GearVrController.BTN_VOL_DN) == 0) cLeft = true;
                if ((volMask & GearVrController.BTN_VOL_UP) != 0 && (prevVrVolMask & GearVrController.BTN_VOL_UP) == 0) cRight = true;
                prevVrVolMask = volMask;
            } else {
                vrGestureOverlay.setControllerAim(false, 0f, 0f);
                prevVrVolMask = 0;
            }
            vrGestureOverlay.update(hsAll, ctrlRecHold, ctrlPauseHold, cClick, cLeft, cRight, cBack);
            menuPaused = vrGestureOverlay.isMenuOpen();
        }
        if (menuPaused) btns = 0; // Не передаём нажатия кнопок контроллера в игру, пока открыто меню паузы
        HandTracker.Snapshot hs = (isMr && !menuPaused) ? hsAll : null;
        HandTracker.HandData hd = (hs != null && hs.hands[0].visible) ? hs.hands[0] : null;

        float[] qr = Prefs.qrProfile(this);
        float ipd = qr != null ? qr[1] : 0.062f;
        float k1 = qr != null ? qr[4] : Prefs.k1(this);
        float k2 = qr != null ? qr[5] : Prefs.k2(this);

        String json = String.format(Locale.US,
                "{\"time\":%.3f,\"mode\":\"%s\",\"isMr\":%b,"
                + "\"head\":{\"x\":%.4f,\"y\":%.4f,\"z\":%.4f,\"yaw\":%.4f,\"pitch\":%.4f,\"roll\":%.4f},"
                + "\"controller\":{\"connected\":%b,\"type\":\"%s\",\"yaw\":%.4f,\"pitch\":%.4f,\"roll\":%.4f,"
                + "\"trigger\":%b,\"touchClick\":%b,\"touching\":%b,\"tx\":%.3f,\"ty\":%.3f,"
                + "\"back\":%b,\"home\":%b,\"volUp\":%b,\"volDn\":%b},"
                + "\"hand\":{\"visible\":%b,\"x\":%.3f,\"y\":%.3f,\"pinching\":%b},"
                + "\"optics\":{\"ipd\":%.4f,\"k1\":%.4f,\"k2\":%.4f}}",
                (SystemClock.uptimeMillis() - startMs) * 0.001f, pkg.mode, isMr,
                headPos[0], headPos[1], headPos[2], hYaw, hPitch, hRoll,
                gvConn || ddConn || jcImu, gvConn ? "gearvr" : (ddConn ? "daydream" : (jcImu ? "joycon" : "none")),
                ctrlEuler[0], ctrlEuler[1], ctrlEuler[2],
                (btns & GearVrController.BTN_TRIGGER) != 0,
                (btns & GearVrController.BTN_TOUCH) != 0,
                gvConn && gearVr.isTouching(),
                gvConn ? gearVr.getTouchX() : 0f, gvConn ? gearVr.getTouchY() : 0f,
                (btns & GearVrController.BTN_BACK) != 0,
                (btns & GearVrController.BTN_HOME) != 0,
                (btns & GearVrController.BTN_VOL_UP) != 0,
                (btns & GearVrController.BTN_VOL_DN) != 0,
                hd != null, hd != null ? hd.aimX : 0.5f, hd != null ? hd.aimY : 0.5f, hd != null && hd.pinching,
                ipd, k1, k2);
        latestStateJson = json;
        if (webView != null) {
            webView.evaluateJavascript(
                    "if(window.CardboardSBS){window.CardboardSBS._state=" + json
                            + ";window.dispatchEvent(new CustomEvent('sbs-frame',{detail:window.CardboardSBS._state}));}",
                    null);
        }
    }

    private final class JsBridge {
        @JavascriptInterface public String getStateJson() { return latestStateJson; }
        @JavascriptInterface public void setMr(boolean on) { runOnUiThread(() -> setMrInternal(on)); }
        @JavascriptInterface public void recenter() { runOnUiThread(SbsWebActivity.this::recenterAll); }
        @JavascriptInterface public void toast(String msg) { runOnUiThread(() -> Toast.makeText(SbsWebActivity.this, msg, Toast.LENGTH_SHORT).show()); }
        @JavascriptInterface public void save(String k, String v) { appPrefs.edit().putString(k, v).apply(); }
        @JavascriptInterface public String load(String k, String def) { return appPrefs.getString(k, def); }
        @JavascriptInterface public void exit() { runOnUiThread(SbsWebActivity.this::finish); }
        @JavascriptInterface public void vibrate(int ms) {
            try {
                Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
                if (v == null || !v.hasVibrator()) return;
                int dur = Math.max(5, Math.min(300, ms));
                if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(dur, VibrationEffect.DEFAULT_AMPLITUDE));
                else v.vibrate(dur);
            } catch (Throwable ignored) { }
        }
    }

    private void toggleMr() { setMrInternal(!isMr); }

    private void setMrInternal(boolean on) {
        isMr = on;
        if (mrBtn != null) mrBtn.setText(isMr ? "MR" : "VR");
        if (camGl != null) camGl.setVisibility((isMr || vrHandGestures) ? View.VISIBLE : View.GONE);
        if (webView != null) webView.setBackgroundColor(isMr || pkg.transparent ? Color.TRANSPARENT : Color.BLACK);
        applyCameraState();
    }

    private void recenterAll() {
        if (headTracker != null) headTracker.recenterRoom();
        if (visualOdom != null) visualOdom.reset();
        if (gearVr != null) gearVr.recenter();
        if (daydream != null) daydream.recenter();
        if (motionInput != null) motionInput.recenter();
    }

    private void applyCameraState() {
        if (cameraBridge == null) return;
        if (isMr || vrHandGestures) {
            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                cameraBridge.start();
            } else if (!camRequested) {
                camRequested = true;
                requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAM);
            }
        } else {
            cameraBridge.stop();
        }
    }

    @Override public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req == REQ_CAM && res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) {
            applyCameraState();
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
        Size ps = cameraBridge != null ? cameraBridge.getPreviewSize() : new Size(960, 720);
        camSt.setDefaultBufferSize(ps.getWidth(), ps.getHeight());
        camSt.setOnFrameAvailableListener(this);
        camSurface = new Surface(camSt);
        grabber.initGl();
        if (cameraBridge != null) cameraBridge.setPreviewSurface(camSurface);
    }

    @Override public void onSurfaceChanged(GL10 unused, int width, int height) {
        vw = Math.max(1, width); vh = Math.max(1, height);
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
        GLES20.glClearColor(0, 0, 0, 1);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        if ((isMr || vrHandGestures) && camHasFrame && cameraBridge != null) {
            int rot = cameraBridge.getRotationDeg();
            float cAsp = cameraBridge.getCameraAspect();
            if (isMr) {
                if (stereoCameraBg) {
                    int hw = vw / 2;
                    grabber.drawPreview(camTex, camTexMat, rot, 0, 0, hw, vh);
                    grabber.drawPreview(camTex, camTexMat, rot, hw, 0, vw - hw, vh);
                } else {
                    grabber.drawPreview(camTex, camTexMat, rot, 0, 0, vw, vh);
                }
            }
            boolean wantH = handTracker != null && (vrHandGestures || (Prefs.winHands(this)
                    && (Prefs.inputMode(this) == Prefs.INPUT_BOTH
                    || !(gearVr != null && gearVr.isGattConnected()))));
            boolean needRb = wantH || (isMr && headTracker != null && headTracker.isSixDofEnabled());
            if (gotNew && needRb) {
                grabber.grabIfReady(camTex, camTexMat, rot, cAsp, bmp -> {
                    if (wantH && handTracker != null) handTracker.processFrame(bmp);
                    if (visualOdom != null && headTracker != null && headTracker.isSixDofEnabled()) {
                        headTracker.getCameraToRoom(headR);
                        boolean sw = (rot == 90 || rot == 270);
                        float fx = sw ? cameraBridge.getFovTanY() : cameraBridge.getFovTanX();
                        float fy = sw ? cameraBridge.getFovTanX() : cameraBridge.getFovTanY();
                        visualOdom.process(bmp, headR, fx, fy, handTracker != null ? handTracker.getLatest() : null, headTracker);
                    }
                });
            }
        }
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        if (vrGestureOverlay != null && vrGestureOverlay.isMenuOpen()) {
            return vrGestureOverlay.handleKeyEvent(k, down, e.getRepeatCount());
        }
        boolean gamepad = (e.getSource() & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                || (e.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
        if (gamepad) {
            if (k == KeyEvent.KEYCODE_BUTTON_START) padStartDown = down;
            if (k == KeyEvent.KEYCODE_BUTTON_SELECT) padSelectDown = down;
            if (k == KeyEvent.KEYCODE_BUTTON_THUMBR) padR3Down = down;
        }
        return super.dispatchKeyEvent(e);
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent e) {
        if ((e.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
                && vrGestureOverlay != null && vrGestureOverlay.isMenuOpen()) {
            float sx = e.getAxisValue(MotionEvent.AXIS_X), hx = e.getAxisValue(MotionEvent.AXIS_HAT_X);
            vrGestureOverlay.handleStickAxis(Math.abs(hx) > 0.5f ? hx : sx);
            return true;
        }
        return super.dispatchGenericMotionEvent(e);
    }

    @Override protected void onStart() {
        super.onStart();
        if (camGl != null) camGl.onResume();
        if (webView != null) webView.onResume();
        if (headTracker != null) headTracker.start();
        if (motionInput != null) motionInput.start();
        if (gearVr != null && Prefs.ctrlAutoGearVr(this) && GearVrController.hasPermissions(this) && GearVrController.isBluetoothEnabled(this)) {
            gearVr.startConnect(false);
        }
        if (daydream != null && Prefs.ctrlAutoDaydream(this) && GearVrController.hasPermissions(this) && GearVrController.isBluetoothEnabled(this)) {
            daydream.startConnect(false);
        }
        applyCameraState();
        uiH.removeCallbacks(bridgeTick);
        uiH.post(bridgeTick);
    }

    @Override protected void onStop() {
        uiH.removeCallbacksAndMessages(null);
        if (headTracker != null) headTracker.stop();
        if (cameraBridge != null) cameraBridge.stop();
        if (motionInput != null) motionInput.stop();
        if (webView != null) webView.onPause();
        if (camGl != null) camGl.onPause();
        super.onStop();
    }

    @Override protected void onDestroy() {
        destroyed = true;
        uiH.removeCallbacksAndMessages(null);
        if (webView != null) { webView.destroy(); webView = null; }
        if (server != null) { server.stop(); server = null; }
        if (gearVr != null) { gearVr.release(); gearVr = null; }
        if (daydream != null) { daydream.release(); daydream = null; }
        if (motionInput != null) { motionInput.stop(); motionInput = null; }
        if (cameraBridge != null) cameraBridge.release();
        if (grabber != null) grabber.release();
        if (handTracker != null) handTracker.release();
        if (headTracker != null) headTracker.release();
        if (camSurface != null) { try { camSurface.release(); } catch (Throwable ignored) { } camSurface = null; }
        if (camSt != null) { try { camSt.release(); } catch (Throwable ignored) { } camSt = null; }
        super.onDestroy();
    }
}
