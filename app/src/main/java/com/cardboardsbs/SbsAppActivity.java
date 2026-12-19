package com.cardboardsbs;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.opengl.GLSurfaceView;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.Toast;
import java.util.List;

/**
 * Полноценная стерео VR/MR-среда для запуска нативных Lua .sbs приложений (без Shizuku):
 * - Режим "window": плавающее 3D-окно с 2D Lua-холстом, переносом, масштабированием и управлением руками/контроллером.
 * - Режим "vr" / "mr": нативный 3D-мир Lua с 6DOF-головой, руками, 3D-контроллером (Gear VR / Joy-Con) и камерой MR.
 */
public class SbsAppActivity extends Activity implements
        SbsLuaRuntime.Host, SbsLuaRenderer.CameraCallback, SpatialWindowState.ActionListener, GearVrController.Listener {

    static final String EXTRA_APP_ID = "sbs_app_id";
    static final String EXTRA_FORCE_MODE = "sbs_force_mode";
    private static final int REQ_CAM = 104;

    private SbsPackage pkg;
    private SbsLuaRuntime lua;
    private GLSurfaceView gl;
    private SbsLuaRenderer renderer;
    private GlScreenRecorder screenRecorder;

    private SpatialHeadTracker headTracker;
    private VisualOdometry6Dof visualOdom;
    private HandTracker handTracker;
    private CameraBridge cameraBridge;
    private SpatialWindowState windowState;
    private GearVrController gearVr;
    private DaydreamController daydream;
    private MotionControllerInput motionInput;

    private boolean isMr;
    private int inputMode = Prefs.INPUT_CTRL_ONLY;
    private volatile boolean winHands;
    private boolean winHead, win6Dof, winMonoPreview, ctrlLeftHand, ctrlAutoGearVr;
    private boolean vrHandGestures = true;
    private VrGestureOverlayView vrGestureOverlay;
    private boolean padStartDown = false, padSelectDown = false, padR3Down = false;
    private float prevVrTpX = 0f;
    private int prevVrVolMask = 0;
    private int ctrlModelPref, camRotOverride;
    private boolean camRequested = false;
    private volatile boolean destroyed = false;
    private boolean screenTapDown = false;
    private boolean btnL1, btnR1, padL2Down;
    private float padLastHatX, padLastHatY;
    private long gearHomeDownMs = 0L;
    private boolean gearHomeLongFired = false;

    private final float[] odomR = new float[9];
    private final float[] ctrlEuler = new float[3];
    private final Handler uiH = new Handler(Looper.getMainLooper());

    private Button mrBtn, lensBtn, torchBtn, recBtn;
    private List<CameraBridge.CameraOption> camOptions;
    private int camOptIdx = 0;

    private final Runnable ctrlPollTask = new Runnable() {
        @Override public void run() {
            if (destroyed) return;
            syncControllers();
            uiH.postDelayed(this, 16L);
        }
    };

    private final Runnable recTimerTick = new Runnable() {
        @Override public void run() {
            if (destroyed || screenRecorder == null || !screenRecorder.isRecording()) return;
            updateButtons();
            uiH.postDelayed(this, 500L);
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        T.load(this);
        String appId = getIntent().getStringExtra(EXTRA_APP_ID);
        pkg = SbsPackage.findById(this, appId);
        String fm = getIntent().getStringExtra(EXTRA_FORCE_MODE);
        if (pkg != null && fm != null && !fm.isEmpty()) { pkg.mode = fm; }
        if (pkg == null || !pkg.isLua()) {
            Toast.makeText(this, T.t("Приложение .sbs не найдено"), Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        Compat.enableCutout(this);

        isMr = pkg.isMrMode();
        inputMode = Prefs.inputMode(this);
        winHands = (inputMode != Prefs.INPUT_CTRL_ONLY);
        winHead = Prefs.winHead(this);
        win6Dof = Prefs.win6Dof(this);
        winMonoPreview = Prefs.winMonoPreview(this);
        camRotOverride = Prefs.camRotOverride(this);
        ctrlModelPref = Prefs.ctrlModelPref(this);
        ctrlLeftHand = Prefs.ctrlLeftHand(this);
        ctrlAutoGearVr = Prefs.ctrlAutoGearVr(this);
        vrHandGestures = Prefs.vrHandGestures(this);

        lua = new SbsLuaRuntime(this, pkg, this);
        lua.loadAndInit();

        headTracker = new SpatialHeadTracker(this);
        headTracker.setEnabled(winHead);
        headTracker.setSixDof(win6Dof, Prefs.win6DofSens(this));
        visualOdom = new VisualOdometry6Dof();
        handTracker = (inputMode != Prefs.INPUT_CTRL_ONLY || vrHandGestures) ? new HandTracker(this) : null;
        cameraBridge = new CameraBridge(this);
        cameraBridge.setRotOverride(camRotOverride);
        gearVr = new GearVrController(this);
        gearVr.setListener(this);
        daydream = new DaydreamController(this);
        motionInput = new MotionControllerInput(this);

        if (pkg.isWindowMode()) {
            windowState = new SpatialWindowState(pkg.width / (float) pkg.height, pkg.winWidth, pkg.winDist, this);
            windowState.setPadPointerMode(true);
            windowState.setFingerPokeEnabled(Prefs.handFingerPoke(this));
            windowState.setControllerLeftHand(ctrlLeftHand);
        }

        float[] qr = Prefs.qrProfile(this);
        float k1 = qr != null ? qr[4] : Prefs.k1(this);
        float k2 = qr != null ? qr[5] : Prefs.k2(this);
        android.util.DisplayMetrics dm = Compat.realMetrics(this);

        screenRecorder = new GlScreenRecorder(this);
        renderer = new SbsLuaRenderer(this, pkg, lua, Prefs.ipd(this), k1, k2,
                qr, dm.xdpi, dm.ydpi, Prefs.qrFix(this), isMr, this);
        GlCameraGrabber.FrameSink sink = bmp -> {
            if (handTracker != null && (winHands || (vrHandGestures && !pkg.isWindowMode()))) handTracker.processFrame(bmp);
            if (visualOdom != null && headTracker != null && headTracker.isSixDofEnabled()) {
                headTracker.getCameraToRoom(odomR);
                HandTracker.Snapshot hs = handTracker != null ? handTracker.getLatest() : null;
                int rot = cameraBridge != null ? cameraBridge.getRotationDeg() : 0;
                boolean sw = (rot == 90 || rot == 270);
                float fx = cameraBridge != null ? (sw ? cameraBridge.getFovTanY() : cameraBridge.getFovTanX()) : 0.70f;
                float fy = cameraBridge != null ? (sw ? cameraBridge.getFovTanX() : cameraBridge.getFovTanY()) : 0.52f;
                visualOdom.process(bmp, odomR, fx, fy, hs, headTracker);
            }
        };
        renderer.bind(headTracker, handTracker, cameraBridge, windowState, sink,
                screenRecorder, Prefs.recSingleEye(this));
        renderer.setWinHands(winHands);
        renderer.setVrGesturesEnabled(vrHandGestures && !pkg.isWindowMode());
        renderer.setMonoPreview(winMonoPreview);
        renderer.setCamZoom(Prefs.camZoom(this));
        renderer.setControllerLeftHand(ctrlLeftHand);

        gl = new GLSurfaceView(this);
        gl.setEGLContextClientVersion(2);
        gl.setEGLConfigChooser(new GlScreenRecorder.RecordableConfigChooser());
        gl.setPreserveEGLContextOnPause(true);
        gl.setRenderer(renderer);

        gl.setOnTouchListener((v, e) -> {
            int act = e.getActionMasked();
            if (act == MotionEvent.ACTION_DOWN) {
                screenTapDown = true;
                if (windowState != null) windowState.setScreenLaserTouch(true);
            } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                screenTapDown = false;
                if (windowState != null) windowState.setScreenLaserTouch(false);
            }
            return true;
        });

        FrameLayout root = new FrameLayout(this);
        root.addView(gl, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        if (!pkg.isWindowMode()) {
            vrGestureOverlay = new VrGestureOverlayView(this, new VrGestureOverlayView.Listener() {
                @Override public void onGestureRecenterCamera() {
                    if (headTracker != null) headTracker.recenterRoom();
                    onRecenter();
                }
                @Override public void onGestureCloseGame() { finish(); }
                @Override public void onGesturePauseStateChanged(boolean paused) { padStartDown = false; padSelectDown = false; padR3Down = false; }
            });
            vrGestureOverlay.setGameTitle(pkg.name);
            vrGestureOverlay.setStereo(!winMonoPreview);
            vrGestureOverlay.setEnabledGestures(vrHandGestures);
            root.addView(vrGestureOverlay, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        }

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        float d = getResources().getDisplayMetrics().density;

        mrBtn = new Button(this);
        mrBtn.setAllCaps(false);
        mrBtn.setOnClickListener(v -> onToggleMrRoom());
        bar.addView(mrBtn);

        Button recenterBtn = new Button(this);
        recenterBtn.setText("⌖");
        recenterBtn.setOnClickListener(v -> onRecenter());
        bar.addView(recenterBtn);

        Button rotBtn = new Button(this);
        rotBtn.setText("↻");
        rotBtn.setOnClickListener(v -> {
            camRotOverride = (camRotOverride + 1) % 5;
            Prefs.setCamRotOverride(this, camRotOverride);
            if (cameraBridge != null) cameraBridge.setRotOverride(camRotOverride);
            if (visualOdom != null) visualOdom.reset();
        });
        bar.addView(rotBtn);

        camOptions = CameraBridge.listCameraOptions(this);
        String savedSpec = Prefs.camIdPref(this);
        for (int i = 0; i < camOptions.size(); i++) {
            if (camOptions.get(i).spec.equals(savedSpec)) { camOptIdx = i; break; }
        }
        lensBtn = new Button(this);
        lensBtn.setAllCaps(false);
        lensBtn.setOnClickListener(v -> {
            if (camOptions == null || camOptions.isEmpty() || cameraBridge == null) return;
            camOptIdx = (camOptIdx + 1) % camOptions.size();
            CameraBridge.CameraOption opt = camOptions.get(camOptIdx);
            Prefs.setCamIdPref(this, opt.spec);
            cameraBridge.setCameraSpec(opt.spec);
            if (visualOdom != null) visualOdom.reset();
            updateButtons();
        });
        bar.addView(lensBtn);

        torchBtn = new Button(this);
        torchBtn.setAllCaps(false);
        torchBtn.setText("🔦");
        torchBtn.setOnClickListener(v -> onToggleTorch());
        bar.addView(torchBtn);

        recBtn = new Button(this);
        recBtn.setAllCaps(false);
        recBtn.setOnClickListener(v -> onToggleRecord());
        bar.addView(recBtn);

        Button exitBtn = new Button(this);
        exitBtn.setText("✕");
        exitBtn.setOnClickListener(v -> finish());
        bar.addView(exitBtn);

        for (int i = 0; i < bar.getChildCount(); i++) {
            Button btn = (Button) bar.getChildAt(i);
            btn.setTextSize(10);
            btn.setAlpha(0.68f);
            btn.setPadding(Math.round(4 * d), 0, Math.round(4 * d), 0);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    Math.round((i == 1 || i == 2 || i == 4 || i == 6 ? 36 : 56) * d), Math.round(32 * d));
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
        updateButtons();
        applyCameraSubsystem();
        uiH.postDelayed(this::onRecenter, 500L);
    }

    private void updateButtons() {
        if (mrBtn != null) mrBtn.setText(isMr ? "MR" : "VR");
        if (lensBtn != null) {
            boolean show = camOptions != null && camOptions.size() > 1;
            lensBtn.setVisibility(show ? View.VISIBLE : View.GONE);
            lensBtn.setText(cameraBridge != null ? cameraBridge.getCamId() : "1x");
        }
        if (torchBtn != null) {
            boolean show = cameraBridge != null && cameraBridge.hasFlash();
            boolean on = show && cameraBridge.isTorchOn();
            torchBtn.setVisibility(show ? View.VISIBLE : View.GONE);
            torchBtn.setTextColor(on ? 0xFFFFD54F : 0xFFFFFFFF);
            torchBtn.setAlpha(on ? 0.98f : 0.68f);
        }
        if (recBtn != null && screenRecorder != null) {
            boolean rec = screenRecorder.isRecording();
            recBtn.setText(rec ? ("■ " + screenRecorder.formatElapsed()) : "● REC");
            recBtn.setTextColor(rec ? 0xFFFF5252 : 0xFFFFFFFF);
        }
    }

    private void applyCameraSubsystem() {
        boolean needCam = isMr || winHands || win6Dof || (vrHandGestures && !pkg.isWindowMode());
        if (cameraBridge == null) return;
        if (needCam) {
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
            applyCameraSubsystem();
        }
    }

    private void syncControllers() {
        boolean gvConn = gearVr != null && gearVr.isConnected();
        boolean gvGatt = gearVr != null && gearVr.isGattConnected();
        boolean ddConn = daydream != null && daydream.isConnected();
        boolean ddGatt = daydream != null && daydream.isGattConnected();
        boolean jcConn = motionInput != null && motionInput.isJoyConConnected();
        boolean jcImu = motionInput != null && motionInput.hasLiveImu();

        if (vrGestureOverlay != null) {
            HandTracker.Snapshot hs = handTracker != null ? handTracker.getLatest() : null;
            int cBtns = gvConn ? gearVr.getButtons() : (ddConn ? daydream.getGearVrMappedButtons() : 0);
            boolean ctrlRecHold = ((cBtns & GearVrController.BTN_HOME) != 0) || padSelectDown || padR3Down;
            boolean ctrlPauseHold = ((cBtns & GearVrController.BTN_BACK) != 0) || padStartDown;
            boolean cClick = false, cLeft = false, cRight = false, cBack = false;
            if (vrGestureOverlay.isMenuOpen()) {
                if (gvConn) {
                    gearVr.getEuler(ctrlEuler);
                    vrGestureOverlay.setControllerAim(true, ctrlEuler[0], ctrlEuler[1]);
                    cClick = (cBtns & (GearVrController.BTN_TRIGGER | GearVrController.BTN_TOUCH)) != 0;
                    cBack = (cBtns & GearVrController.BTN_BACK) != 0;
                    float tx = gearVr.isTouching() ? gearVr.getTouchX() : 0f;
                    if (tx < -0.45f && prevVrTpX >= -0.45f) cLeft = true;
                    if (tx > 0.45f && prevVrTpX <= 0.45f) cRight = true;
                    prevVrTpX = tx;
                } else if (ddConn) {
                    daydream.getEuler(ctrlEuler);
                    vrGestureOverlay.setControllerAim(true, ctrlEuler[0], ctrlEuler[1]);
                    cClick = (cBtns & (GearVrController.BTN_TRIGGER | GearVrController.BTN_TOUCH)) != 0;
                    cBack = (cBtns & GearVrController.BTN_BACK) != 0;
                    float tx = daydream.isTouching() ? daydream.getTouchX() : 0f;
                    if (tx < -0.45f && prevVrTpX >= -0.45f) cLeft = true;
                    if (tx > 0.45f && prevVrTpX <= 0.45f) cRight = true;
                    prevVrTpX = tx;
                } else if (jcImu) {
                    motionInput.getEuler(ctrlEuler);
                    vrGestureOverlay.setControllerAim(true, ctrlEuler[0], ctrlEuler[1]);
                } else {
                    vrGestureOverlay.setControllerAim(false, 0f, 0f);
                }
                int volMask = cBtns & (GearVrController.BTN_VOL_UP | GearVrController.BTN_VOL_DN);
                if ((volMask & GearVrController.BTN_VOL_DN) != 0 && (prevVrVolMask & GearVrController.BTN_VOL_DN) == 0) cLeft = true;
                if ((volMask & GearVrController.BTN_VOL_UP) != 0 && (prevVrVolMask & GearVrController.BTN_VOL_UP) == 0) cRight = true;
                prevVrVolMask = volMask;
            } else {
                vrGestureOverlay.setControllerAim(false, 0f, 0f);
                prevVrVolMask = 0;
            }
            vrGestureOverlay.update(hs, ctrlRecHold, ctrlPauseHold, cClick, cLeft, cRight, cBack);
            if (vrGestureOverlay.isMenuOpen()) return;
        }
        boolean anyPad = (motionInput != null && motionInput.isAnyGamepadConnected()) || gvGatt || ddGatt;
        if (renderer != null) renderer.setHasGamepad(anyPad);
        boolean wantHands = (inputMode == Prefs.INPUT_BOTH)
                || (inputMode == Prefs.INPUT_AUTO && !(gvGatt || anyPad));
        if (wantHands != winHands) {
            winHands = wantHands;
            if (renderer != null) renderer.setWinHands(winHands);
            applyCameraSubsystem();
        }

        int visType = SpatialWindowState.CTRL_VISUAL_NONE;
        boolean useImu = false;
        boolean pinch = screenTapDown;
        boolean touchingPad = false;
        float tx = 0f, ty = 0f;

        if (ctrlModelPref == Prefs.CTRL_NONE) {
            useImu = gvConn || jcImu;
        } else if (ctrlModelPref == Prefs.CTRL_GEARVR && (gvGatt || anyPad)) {
            visType = SpatialWindowState.CTRL_VISUAL_GEARVR; useImu = gvConn;
        } else if (ctrlModelPref == Prefs.CTRL_JOYCON && (anyPad || gvGatt)) {
            visType = SpatialWindowState.CTRL_VISUAL_JOYCON; useImu = jcImu || gvConn;
        } else if (gvGatt) {
            visType = SpatialWindowState.CTRL_VISUAL_GEARVR; useImu = gvConn;
        } else if (ddGatt) {
            visType = SpatialWindowState.CTRL_VISUAL_DAYDREAM; useImu = ddConn;
        } else if (jcConn) {
            visType = SpatialWindowState.CTRL_VISUAL_JOYCON; useImu = jcImu;
        } else if (anyPad) {
            visType = SpatialWindowState.CTRL_VISUAL_JOYCON;
        }

        SbsLuaRuntime.InputState in = lua.input;
        if (gvConn) {
            gearVr.getEuler(ctrlEuler);
            int b = gearVr.getButtons();
            boolean trig = (b & GearVrController.BTN_TRIGGER) != 0;
            boolean tap = (b & GearVrController.BTN_TOUCH) != 0;
            pinch = trig || tap || screenTapDown;
            touchingPad = gearVr.isTouching();
            tx = gearVr.getTouchX(); ty = gearVr.getTouchY();

            in.ctrlConnected = true;
            in.ctrlYaw = ctrlEuler[0]; in.ctrlPitch = ctrlEuler[1]; in.ctrlRoll = ctrlEuler[2];
            in.ctrlTrigger = trig; in.ctrlTouchClick = tap;
            in.ctrlTouching = touchingPad; in.ctrlTx = tx; in.ctrlTy = ty;
            in.ctrlBack = (b & GearVrController.BTN_BACK) != 0;
            in.ctrlHome = (b & GearVrController.BTN_HOME) != 0;
            in.ctrlVolUp = (b & GearVrController.BTN_VOL_UP) != 0;
            in.ctrlVolDn = (b & GearVrController.BTN_VOL_DN) != 0;
        } else if (ddConn) {
            daydream.getEuler(ctrlEuler);
            int b = daydream.getButtons();
            pinch = (b & DaydreamController.BTN_CLICK) != 0 || screenTapDown;
            touchingPad = daydream.isTouching(); tx = daydream.getTouchX(); ty = daydream.getTouchY();
            in.ctrlConnected = true; in.ctrlYaw = ctrlEuler[0]; in.ctrlPitch = ctrlEuler[1]; in.ctrlRoll = ctrlEuler[2];
            in.ctrlTrigger = pinch; in.ctrlTouchClick = pinch; in.ctrlTouching = touchingPad; in.ctrlTx = tx; in.ctrlTy = ty;
            in.ctrlBack = (b & DaydreamController.BTN_APP) != 0; in.ctrlHome = (b & DaydreamController.BTN_HOME) != 0;
            in.ctrlVolUp = (b & DaydreamController.BTN_VOL_UP) != 0; in.ctrlVolDn = (b & DaydreamController.BTN_VOL_DN) != 0;
        } else if (jcImu) {
            motionInput.getEuler(ctrlEuler);
            in.ctrlConnected = true;
            in.ctrlYaw = ctrlEuler[0]; in.ctrlPitch = ctrlEuler[1]; in.ctrlRoll = ctrlEuler[2];
            in.ctrlTrigger = pinch;
        } else {
            ctrlEuler[0] = ctrlEuler[1] = ctrlEuler[2] = 0f;
            in.ctrlConnected = anyPad;
            in.ctrlTrigger = pinch;
        }

        if (vrGestureOverlay == null && gearHomeDownMs > 0L && !gearHomeLongFired && SystemClock.uptimeMillis() - gearHomeDownMs > 700L) {
            gearHomeLongFired = true;
            onToggleMrRoom();
        }

        if (windowState != null) {
            windowState.setExternalControllerPose(visType, useImu,
                    ctrlEuler[0], ctrlEuler[1], ctrlEuler[2], pinch, touchingPad, tx, ty);
        }
        if (renderer != null) {
            renderer.setControllerState(visType, useImu, ctrlEuler[0], ctrlEuler[1], ctrlEuler[2], pinch);
        }
    }

    // ---------------- Callbacks ----------------

    @Override public void onCameraSurfaceReady(Surface s) {
        if (cameraBridge != null) cameraBridge.setPreviewSurface(s);
    }

    @Override public boolean isMr() { return isMr; }

    @Override public void setMr(boolean mr) {
        if (isMr == mr) return;
        isMr = mr;
        if (renderer != null) renderer.setMr(mr);
        runOnUiThread(() -> {
            applyCameraSubsystem();
            updateButtons();
        });
    }

    @Override public void onToast(String msg) {
        runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_SHORT).show());
    }

    @Override public void onVibrate(int ms) {
        try {
            Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            if (v == null || !v.hasVibrator()) return;
            if (Build.VERSION.SDK_INT >= 26) {
                v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE));
            } else {
                v.vibrate(ms);
            }
        } catch (Throwable ignored) { }
    }

    @Override public void onExit() {
        runOnUiThread(this::finish);
    }

    @Override public void onAppTouch(int action, float normX, float normY, long downTime) {
        String a = action == MotionEvent.ACTION_DOWN ? "down"
                : (action == MotionEvent.ACTION_MOVE ? "move" : "up");
        lua.dispatchTouch(a, normX * lua.getWidth(), normY * lua.getHeight());
    }

    @Override public void onToggleMrRoom() { setMr(!isMr); }

    @Override public void onRecenter() {
        float[] yp = new float[2], hp = new float[3];
        if (headTracker != null && winHead) {
            headTracker.resetPosition();
            headTracker.getLookYawPitch(yp);
            headTracker.getHeadPos(hp);
        }
        if (visualOdom != null) visualOdom.reset();
        if (gearVr != null) gearVr.recenter();
        if (daydream != null) daydream.recenter();
        if (motionInput != null) motionInput.recenter();
        if (windowState != null) windowState.recenterTo(hp[0], hp[1], hp[2], yp[0], yp[1], true);
    }

    @Override public void onTogglePadPointer() { }

    @Override public void onToggleTorch() {
        if (cameraBridge == null || !cameraBridge.hasFlash()) {
            runOnUiThread(() -> Toast.makeText(this, T.t("Вспышка недоступна на этом устройстве"), Toast.LENGTH_SHORT).show());
            return;
        }
        final boolean on = cameraBridge.toggleTorch();
        runOnUiThread(() -> {
            updateButtons();
            Toast.makeText(this, on ? T.t("Фонарик включён 🔦") : T.t("Фонарик выключен"), Toast.LENGTH_SHORT).show();
        });
    }

    @Override public void onToggleRecord() {
        if (screenRecorder == null) return;
        if (!screenRecorder.isRecording()) {
            screenRecorder.start();
            runOnUiThread(() -> {
                updateButtons();
                uiH.removeCallbacks(recTimerTick);
                uiH.postDelayed(recTimerTick, 500L);
                Toast.makeText(this, T.t("Запись экрана началась ●"), Toast.LENGTH_SHORT).show();
            });
        } else {
            uiH.removeCallbacks(recTimerTick);
            screenRecorder.stop((ok, info) -> runOnUiThread(() -> {
                updateButtons();
                Toast.makeText(this, ok ? (T.t("Видео сохранено: ") + info) : (T.t("Не удалось сохранить видео: ") + info), Toast.LENGTH_LONG).show();
            }));
            runOnUiThread(this::updateButtons);
        }
    }

    @Override public void onBackKey() { finish(); }

    @Override public void onStateChanged(int state, String message) { }

    @Override public void onButtonEvent(int btnMask, boolean down) {
        if (btnMask == GearVrController.BTN_HOME) {
            if (down) { gearHomeDownMs = SystemClock.uptimeMillis(); gearHomeLongFired = false; }
            else {
                boolean wasLong = gearHomeLongFired;
                gearHomeDownMs = 0L; gearHomeLongFired = false;
                if (!wasLong) runOnUiThread(this::onRecenter);
            }
        } else if (btnMask == GearVrController.BTN_BACK && down && vrGestureOverlay == null) {
            runOnUiThread(this::finish);
        } else if (btnMask == GearVrController.BTN_VOL_UP && down && windowState != null) {
            windowState.stepDist(-0.20f);
        } else if (btnMask == GearVrController.BTN_VOL_DN && down && windowState != null) {
            windowState.stepDist(+0.20f);
        }
    }

    @Override public void onTouchScroll(float deltaY, float deltaX) {
        if (windowState != null) windowState.queueTouchpadScroll(deltaY);
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        if (vrGestureOverlay != null && vrGestureOverlay.isMenuOpen()) {
            return vrGestureOverlay.handleKeyEvent(k, down, e.getRepeatCount());
        }
        boolean gamepad = (e.getSource() & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                || (e.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
        if (k == KeyEvent.KEYCODE_BACK && !gamepad) {
            if (!down) finish();
            return true;
        }
        if (k == KeyEvent.KEYCODE_VOLUME_UP || k == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (down && e.getRepeatCount() == 0) {
                if (k == KeyEvent.KEYCODE_VOLUME_UP) onToggleMrRoom();
                else onRecenter();
            }
            return true;
        }
        if (gamepad) {
            if (k == KeyEvent.KEYCODE_BUTTON_START) padStartDown = down;
            if (k == KeyEvent.KEYCODE_BUTTON_SELECT) padSelectDown = down;
            if (k == KeyEvent.KEYCODE_BUTTON_THUMBR) padR3Down = down;
            if (k == KeyEvent.KEYCODE_BUTTON_L1) btnL1 = down;
            if (k == KeyEvent.KEYCODE_BUTTON_R1) btnR1 = down;
            if (k == KeyEvent.KEYCODE_BUTTON_A || k == KeyEvent.KEYCODE_BUTTON_R2 || k == KeyEvent.KEYCODE_BUTTON_R1) {
                screenTapDown = down;
                if (windowState != null) windowState.setPadPinchButton(down);
            }
            if (down && e.getRepeatCount() == 0) {
                if (k == KeyEvent.KEYCODE_BUTTON_Y) onRecenter();
                else if (k == KeyEvent.KEYCODE_BUTTON_X) onToggleMrRoom();
                else if (k == KeyEvent.KEYCODE_BUTTON_B) finish();
            }
        }
        lua.dispatchKey(k, down);
        return true;
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent e) {
        if ((e.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK && vrGestureOverlay != null && vrGestureOverlay.isMenuOpen()) {
            float sx = e.getAxisValue(MotionEvent.AXIS_X), hx = e.getAxisValue(MotionEvent.AXIS_HAT_X);
            vrGestureOverlay.handleStickAxis(Math.abs(hx) > 0.5f ? hx : sx);
            return true;
        }
        if ((e.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK && windowState != null) {
            float rx = e.getAxisValue(MotionEvent.AXIS_Z), ry = e.getAxisValue(MotionEvent.AXIS_RZ);
            if (Math.abs(rx) < 0.14f && Math.abs(ry) < 0.14f) {
                rx = e.getAxisValue(MotionEvent.AXIS_X); ry = e.getAxisValue(MotionEvent.AXIS_Y);
            }
            windowState.setPadStick(rx, ry);
            float rt = Math.max(e.getAxisValue(MotionEvent.AXIS_RTRIGGER), e.getAxisValue(MotionEvent.AXIS_GAS));
            float lt = Math.max(e.getAxisValue(MotionEvent.AXIS_LTRIGGER), e.getAxisValue(MotionEvent.AXIS_BRAKE));
            windowState.setPadPinchTrigger(rt > 0.45f);
            padL2Down = lt > 0.45f;
            windowState.setPadModifier(btnL1 || padL2Down);
            float hx = e.getAxisValue(MotionEvent.AXIS_HAT_X);
            if (hx > 0.5f && padLastHatX <= 0.5f) windowState.stepSize(+0.18f);
            if (hx < -0.5f && padLastHatX >= -0.5f) windowState.stepSize(-0.18f);
            padLastHatX = hx;
            float hy = e.getAxisValue(MotionEvent.AXIS_HAT_Y);
            if (hy < -0.5f && padLastHatY >= -0.5f) windowState.stepDist(-0.18f);
            if (hy > 0.5f && padLastHatY <= 0.5f) windowState.stepDist(+0.18f);
            padLastHatY = hy;
            return true;
        }
        return super.dispatchGenericMotionEvent(e);
    }

    @Override protected void onStart() {
        super.onStart();
        if (gl != null) gl.onResume();
        if (headTracker != null && winHead) headTracker.start();
        if (motionInput != null) motionInput.start();
        if (gearVr != null && ctrlAutoGearVr && GearVrController.hasPermissions(this) && GearVrController.isBluetoothEnabled(this)) {
            gearVr.startConnect(false);
        }
        if (daydream != null && Prefs.ctrlAutoDaydream(this) && GearVrController.hasPermissions(this) && GearVrController.isBluetoothEnabled(this)) {
            daydream.startConnect(false);
        }
        applyCameraSubsystem();
        uiH.removeCallbacks(ctrlPollTask);
        uiH.post(ctrlPollTask);
    }

    @Override protected void onStop() {
        uiH.removeCallbacksAndMessages(null);
        if (headTracker != null) headTracker.stop();
        if (cameraBridge != null) cameraBridge.stop();
        if (motionInput != null) motionInput.stop();
        if (gl != null) gl.onPause();
        super.onStop();
    }

    @Override protected void onDestroy() {
        destroyed = true;
        uiH.removeCallbacksAndMessages(null);
        if (screenRecorder != null) { screenRecorder.releaseSync(); screenRecorder = null; }
        if (gearVr != null) { gearVr.release(); gearVr = null; }
        if (daydream != null) { daydream.release(); daydream = null; }
        if (motionInput != null) { motionInput.stop(); motionInput = null; }
        if (cameraBridge != null) cameraBridge.release();
        if (handTracker != null) handTracker.release();
        if (headTracker != null) headTracker.release();
        if (renderer != null) renderer.release();
        if (lua != null) lua.release();
        super.onDestroy();
    }
}
