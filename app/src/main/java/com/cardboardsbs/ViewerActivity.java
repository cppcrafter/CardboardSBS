package com.cardboardsbs;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.opengl.GLSurfaceView;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.content.ContentValues;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import android.view.WindowManager;
import java.io.OutputStream;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.Toast;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ViewerActivity extends Activity implements StereoRenderer.Callback, SpatialWindowState.ActionListener, GearVrController.Listener, DaydreamController.Listener, ShellWorkspace.HostCallback {

    private static final int REQ_CAM = 88;
    private static final int REQ_MEDIA = 89;

    private GLSurfaceView gl;
    private StereoRenderer renderer;
    private VirtualDisplayHelper vd;
    private static final String VD_NAME = "CardboardSBS";
    private static final String LAUNCH_PREFIX = "am start --display ";
    private static final String FORCE_RESIZE = "settings put global force_resizable_activities 1";
    private int displayId = -1;
    private Injector inj;
    private PadMixer mixer;

    private SpatialHeadTracker headTracker;
    private VisualOdometry6Dof visualOdom;
    private HandTracker handTracker;
    private CameraBridge cameraBridge;
    private SpatialWindowState windowState;
    private ShellWorkspace shellWorkspace;
    private GlScreenRecorder screenRecorder;
    private GearVrController gearVr;
    private DaydreamController daydream;
    private MotionControllerInput motionInput;
    private ControllerCameraTracker ctrlCamTracker;
    private volatile Surface mediaVideoSurface;
    private volatile Surface appSurfaceRef;
    private volatile int activeCtrlVisType = SpatialWindowState.CTRL_VISUAL_NONE;
    private GearVrGameBridge gvrGame;
    private int ctrlModelPref = Prefs.CTRL_AUTO;
    private boolean ctrlLeftHand = false;
    private boolean ctrlAutoGearVr = true;
    private boolean ctrlAutoDaydream = true;
    private boolean vrHandGestures = true;
    private VrGestureOverlayView vrGestureOverlay;
    private float prevVrTpX = 0f;
    private boolean padStartDown = false, padSelectDown = false, padR3Down = false;
    private int prevVrVolMask = 0;
    private int ctrlTrackMode = Prefs.CTRL_TRACK_ARM;
    private final float[] camCtrlPos = new float[3];
    private long ddHomeDownMs = 0L;
    private boolean ddHomeLongFired = false;
    private long gearHomeDownMs = 0L;
    private long gearHomeLastUpMs = 0L;
    private boolean gearHomeLongFired = false;
    private final float[] ctrlEuler = new float[3];
    private final float[] jcRate = new float[2];
    private float gearScrollAccum = 0f;
    private long lastGearScrollFlushMs = 0L;

    private String pkg;
    private int w, h, dpi;
    private boolean restart;
    private boolean calib;
    private float[] qrProf;
    private float lastHat;
    private float lastHatY;
    private int calibMode;
    private int displayMode = Prefs.MODE_VR;
    private int inputMode = Prefs.INPUT_CTRL_ONLY;
    private volatile boolean winHands = false;
    private boolean winHead = true;
    private boolean win6Dof = true;
    private boolean winMonoPreview = false;
    private int camRotOverride = 0;
    private boolean thumbL, thumbR;
    private boolean btnL1, btnR1;
    private boolean padL2Down;
    private float padLastHatX, padLastHatY;
    private boolean camRequested = false;
    private volatile boolean activityResumed = false;
    private volatile boolean activityDestroyed = false;
    private volatile long launchStartedMs = 0L;
    private float touchStartX = 0f, touchStartY = 0f;

    private final float[] odomR = new float[9];
    private final Handler uiH = new Handler(Looper.getMainLooper());
    private LinearLayout btnBar;
    private Button modeBtn, recenterBtn, rotBtn, lensBtn, gvrModeBtn, torchBtn, recBtn;
    private boolean glRunning = false;
    private List<CameraBridge.CameraOption> camOptions;
    private int camOptIdx = 0;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        T.load(this);
        Compat.bypassHiddenApi();
        Debug.reset();
        calib = getIntent().getBooleanExtra("calib", false);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        Compat.enableCutout(this);

        int resIdx = Math.max(0, Math.min(Prefs.RES.length - 1, Prefs.geti(this, "res", 1)));
        int[] res = Prefs.RES[resIdx];
        w = res[0]; h = res[1];
        dpi = Prefs.dpi(this);
        pkg = Prefs.gets(this, "pkg", "com.mojang.minecraftpe");
        restart = Prefs.geti(this, "restart", 1) == 1;
        inputMode = Prefs.inputMode(this);
        winHands = (inputMode != Prefs.INPUT_CTRL_ONLY);
        winHead = Prefs.winHead(this);
        win6Dof = Prefs.win6Dof(this);
        winMonoPreview = Prefs.winMonoPreview(this);
        camRotOverride = Prefs.camRotOverride(this);
        ctrlModelPref = Prefs.ctrlModelPref(this);
        ctrlLeftHand = Prefs.ctrlLeftHand(this);
        ctrlAutoGearVr = Prefs.ctrlAutoGearVr(this);
        ctrlAutoDaydream = Prefs.ctrlAutoDaydream(this);
        ctrlTrackMode = Prefs.ctrlTrackMode(this);
        vrHandGestures = Prefs.vrHandGestures(this);

        if (!calib) {
            try {
                inj = new Injector();
                Debug.injectorOk = true;
            } catch (Throwable t) {
                Debug.injectorErr = String.valueOf(t);
                Toast.makeText(this, T.t("Ввод с геймпада недоступен: ") + t, Toast.LENGTH_LONG).show();
            }
        }

        if (inj != null) {
            boolean wantPhoneGyro = Prefs.geti(this, "gyro", 1) == 1 && Prefs.gvrCamSrc(this) != Prefs.GVR_CAM_CTRL;
            mixer = new PadMixer(this, inj, Prefs.gyroGain(this), Prefs.gyroDz(this),
                    Prefs.geti(this, "gyro_invh", 0) == 1, Prefs.geti(this, "gyro_invv", 0) == 1);
            mixer.setUsePhoneGyro(wantPhoneGyro);
            if (wantPhoneGyro && !mixer.hasGyro()) {
                Toast.makeText(this, T.t("В телефоне нет гироскопа"), Toast.LENGTH_LONG).show();
            }
        }

        if (!calib) {
            headTracker = new SpatialHeadTracker(this);
            headTracker.setEnabled(winHead);
            headTracker.setSixDof(win6Dof, Prefs.win6DofSens(this));
            visualOdom = new VisualOdometry6Dof();
            boolean needHt = (inputMode != Prefs.INPUT_CTRL_ONLY) || (ctrlTrackMode == Prefs.CTRL_TRACK_HAND_HOLD) || vrHandGestures;
            handTracker = needHt ? new HandTracker(this) : null;
            ctrlCamTracker = new ControllerCameraTracker();
            cameraBridge = new CameraBridge(this);
            cameraBridge.setRotOverride(camRotOverride);
            windowState = new SpatialWindowState(w / (float) h, Prefs.winSize(this), Prefs.winDist(this), this);
            windowState.setPadPointerMode(Prefs.winPadPointer(this));
            windowState.setFingerPokeEnabled(Prefs.handFingerPoke(this));
            windowState.setControllerLeftHand(ctrlLeftHand);
            ShellConfig shellCfg = ShellConfig.loadActive(this);
            if (shellCfg != null) {
                shellWorkspace = new ShellWorkspace(this, shellCfg, w, h, this);
                shellWorkspace.setPadPointerMode(Prefs.winPadPointer(this));
                shellWorkspace.setFingerPokeEnabled(Prefs.handFingerPoke(this));
                shellWorkspace.setControllerLeftHand(ctrlLeftHand);
            }
            gearVr = new GearVrController(this);
            gearVr.setListener(this);
            daydream = new DaydreamController(this);
            daydream.setListener(this);
            motionInput = new MotionControllerInput(this);
            gvrGame = new GearVrGameBridge(inj, mixer, w, h);
            gvrGame.setMode(Prefs.gvrGameMode(this));
            gvrGame.setCamSrc(Prefs.gvrCamSrc(this));
        }

        float[] qr = Prefs.qrProfile(this);
        qrProf = qr;
        float k1 = qr != null ? qr[4] : Prefs.k1(this);
        float k2 = qr != null ? qr[5] : Prefs.k2(this);
        android.util.DisplayMetrics dm = Compat.realMetrics(this);
        renderer = new StereoRenderer(w, h, Prefs.scale(this), Prefs.ipd(this), k1, k2,
                qr, dm.xdpi, dm.ydpi, Prefs.qrFix(this), calib, this);
        GlCameraGrabber.FrameSink sink = bmp -> {
            boolean htForHands = winHands;
            boolean htForCtrl = (ctrlTrackMode == Prefs.CTRL_TRACK_HAND_HOLD);
            boolean htForVrGest = (displayMode == Prefs.MODE_VR) && vrHandGestures;
            if (handTracker != null && (htForHands || htForCtrl || htForVrGest)) {
                handTracker.processFrame(bmp);
            }
            if (ctrlCamTracker != null && ctrlTrackMode == Prefs.CTRL_TRACK_CAM_OBJ) {
                int rot = cameraBridge != null ? cameraBridge.getRotationDeg() : 0;
                boolean sw = (rot == 90 || rot == 270);
                float fx = cameraBridge != null ? (sw ? cameraBridge.getFovTanY() : cameraBridge.getFovTanX()) : 0.70f;
                float fy = cameraBridge != null ? (sw ? cameraBridge.getFovTanX() : cameraBridge.getFovTanY()) : 0.52f;
                ctrlCamTracker.processOpticalFrame(bmp, activeCtrlVisType, fx, fy, ctrlLeftHand);
            }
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
        renderer.setContext(this);
        renderer.bindSpatial(headTracker, handTracker, windowState, cameraBridge, sink);
        renderer.bindShell(shellWorkspace);
        renderer.setWinHands(winHands);
        renderer.setVrGesturesEnabled(vrHandGestures);
        renderer.setWinterMode(Prefs.winterMode(this));
        renderer.setWinMonoPreview(winMonoPreview);
        renderer.setHasGamepad(detectGamepadConnected());
        renderer.setCamZoom(Prefs.camZoom(this));

        if (!calib) {
            screenRecorder = new GlScreenRecorder(this);
            renderer.setScreenRecorder(screenRecorder, Prefs.recSingleEye(this));
        }

        gl = new GLSurfaceView(this);
        gl.setEGLContextClientVersion(2);
        gl.setEGLConfigChooser(new GlScreenRecorder.RecordableConfigChooser());
        gl.setPreserveEGLContextOnPause(true);
        renderer.setOffset(Prefs.gx(this), Prefs.gy(this));
        gl.setRenderer(renderer);

        displayMode = calib ? Prefs.MODE_VR : Prefs.displayMode(this);
        if (!calib && Prefs.isShellMode(displayMode) && shellWorkspace == null) {
            displayMode = Prefs.MODE_WINDOW_MR;
            Prefs.setDisplayMode(this, displayMode);
            Toast.makeText(this, T.t("Сначала выбери оболочку (.zip)"), Toast.LENGTH_LONG).show();
        }
        renderer.setDisplayMode(displayMode);

        gl.setOnTouchListener((v, e) -> {
            if (!calib) {
                if (displayMode == Prefs.MODE_MONO || (Prefs.isWindowMode(displayMode) && winMonoPreview)) {
                    if (inj != null && displayId >= 0) forwardTouch(e);
                } else if (Prefs.isWindowMode(displayMode) && windowState != null && windowState.isPadPointerMode()) {
                    // В режиме «Только контроллер» при подключённом контроллере касания экрана игнорируются
                    boolean ctrlBlocksTouch = (inputMode == Prefs.INPUT_CTRL_ONLY) && detectGamepadConnected();
                    if (!ctrlBlocksTouch) {
                        int act = e.getActionMasked();
                        if (act == MotionEvent.ACTION_DOWN) {
                            windowState.setScreenLaserTouch(true);
                            if (shellWorkspace != null) shellWorkspace.setScreenLaserTouch(true);
                        } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                            windowState.setScreenLaserTouch(false);
                            if (shellWorkspace != null) shellWorkspace.setScreenLaserTouch(false);
                        }
                    }
                }
            }
            return true;
        });

        FrameLayout root = new FrameLayout(this);
        root.addView(gl, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        if (!calib) {
            vrGestureOverlay = new VrGestureOverlayView(this, new VrGestureOverlayView.Listener() {
                @Override public void onGestureRecenterCamera() {
                    if (mixer != null) mixer.recenterCamera();
                    if (gvrGame != null) gvrGame.recenterCursor();
                    onRecenter();
                }
                @Override public void onGestureCloseGame() {
                    finish();
                }
                @Override public void onGesturePauseStateChanged(boolean paused) {
                    padStartDown = false; padSelectDown = false; padR3Down = false;
                    if (mixer != null) mixer.setPaused(paused);
                    if (paused && gvrGame != null) gvrGame.releaseAll();
                }
            });
            vrGestureOverlay.setGameTitle(Prefs.gets(this, "pkgname", pkg));
            vrGestureOverlay.setEnabledGestures(vrHandGestures && displayMode == Prefs.MODE_VR);
            root.addView(vrGestureOverlay, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        }

        btnBar = new LinearLayout(this);
        btnBar.setOrientation(LinearLayout.HORIZONTAL);
        modeBtn = new Button(this);
        modeBtn.setAllCaps(false);
        modeBtn.setOnClickListener(v -> cycleMode());
        btnBar.addView(modeBtn);

        recenterBtn = new Button(this);
        recenterBtn.setText("⌖");
        recenterBtn.setOnClickListener(v -> onRecenter());
        btnBar.addView(recenterBtn);

        rotBtn = new Button(this);
        rotBtn.setText("↻");
        rotBtn.setOnClickListener(v -> cycleCamRot());
        btnBar.addView(rotBtn);

        camOptions = CameraBridge.listCameraOptions(this);
        String savedSpec = Prefs.camIdPref(this);
        for (int i = 0; i < camOptions.size(); i++) {
            if (camOptions.get(i).spec.equals(savedSpec)) { camOptIdx = i; break; }
        }
        lensBtn = new Button(this);
        lensBtn.setAllCaps(false);
        lensBtn.setOnClickListener(v -> cycleCamLens());
        btnBar.addView(lensBtn);

        gvrModeBtn = new Button(this);
        gvrModeBtn.setAllCaps(false);
        gvrModeBtn.setOnClickListener(v -> cycleGvrGameMode());
        btnBar.addView(gvrModeBtn);

        torchBtn = new Button(this);
        torchBtn.setAllCaps(false);
        torchBtn.setText("🔦");
        torchBtn.setOnClickListener(v -> onToggleTorch());
        btnBar.addView(torchBtn);

        recBtn = new Button(this);
        recBtn.setAllCaps(false);
        recBtn.setOnClickListener(v -> onToggleRecord());
        btnBar.addView(recBtn);

        root.addView(btnBar, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        updateButtons();
        setContentView(root);
        hideSystemUi();

        applyModeSubsystems();
        if (Prefs.isWindowMode(displayMode)) {
            uiH.postDelayed(this::onRecenter, 600);
        }
    }

    private boolean detectGamepadConnected() {
        if (motionInput != null && motionInput.isAnyGamepadConnected()) return true;
        if (gearVr != null && gearVr.isGattConnected()) return true;
        if (daydream != null && daydream.isGattConnected()) return true;
        for (int id : InputDevice.getDeviceIds()) {
            if (MotionControllerInput.classifyDevice(InputDevice.getDevice(id)) != MotionControllerInput.KIND_NONE) {
                return true;
            }
        }
        return false;
    }

    private void cycleGvrGameMode() {
        if (gvrGame == null) return;
        int next = (gvrGame.getMode() + 1) % 3;
        gvrGame.setMode(next);
        Prefs.setGvrGameMode(this, next);
        runOnUiThread(() -> {
            updateButtons();
            Toast.makeText(this, gvrGame.modeFullName(), Toast.LENGTH_SHORT).show();
        });
    }

    private final Runnable ctrlPollTask = new Runnable() {
        @Override public void run() {
            if (activityDestroyed || calib) return;
            syncControllerState();
            uiH.postDelayed(this, 16L);
        }
    };

    private void syncControllerState() {
        if (windowState == null) return;
        boolean gvConn = gearVr != null && gearVr.isConnected();
        boolean gvGatt = gearVr != null && gearVr.isGattConnected();
        boolean ddConn = daydream != null && daydream.isConnected();
        boolean ddGatt = daydream != null && daydream.isGattConnected();
        boolean jcConn = motionInput != null && motionInput.isJoyConConnected();
        boolean jcImu = motionInput != null && motionInput.hasLiveImu();
        boolean anyPad = detectGamepadConnected();
        if (renderer != null) renderer.setHasGamepad(anyPad);

        boolean wantHands = (inputMode == Prefs.INPUT_BOTH)
                || (inputMode == Prefs.INPUT_AUTO && !(gvGatt || ddGatt || anyPad));
        boolean needCamTrack = (ctrlTrackMode != Prefs.CTRL_TRACK_ARM) && (gvGatt || ddGatt || anyPad);
        if (renderer != null) renderer.setNeedCamGrab(needCamTrack);
        if (wantHands != winHands) {
            winHands = wantHands;
            if (renderer != null) renderer.setWinHands(winHands);
            applyModeSubsystems();
        }

        if (displayMode == Prefs.MODE_VR) {
            if (vrGestureOverlay != null) {
                vrGestureOverlay.setStereo(true);
                vrGestureOverlay.setEnabledGestures(vrHandGestures);
                vrGestureOverlay.setControllerHoldsEnabled(true);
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
                if (vrGestureOverlay.isMenuOpen()) {
                    if (renderer != null) renderer.setVrCursor(false, 0.5f, 0.5f, false);
                    return;
                }
            }
            if (gvrGame != null && gvConn) {
                gvrGame.update(gearVr);
                if (renderer != null) renderer.setVrCursor(gvrGame.isTouchCursorVisible(), gvrGame.getCursorX(), gvrGame.getCursorY(), gvrGame.isCursorPressed());
            } else if (gvrGame != null && ddConn) {
                gvrGame.updateDaydream(daydream);
                if (renderer != null) renderer.setVrCursor(gvrGame.isTouchCursorVisible(), gvrGame.getCursorX(), gvrGame.getCursorY(), gvrGame.isCursorPressed());
            } else {
                if (renderer != null) renderer.setVrCursor(false, 0.5f, 0.5f, false);
                if (jcImu && mixer != null) {
                    motionInput.getAngularRate(jcRate);
                    float rx = mixer.shapeRate(jcRate[0]);
                    float ry = mixer.shapeRate(-jcRate[1]);
                    mixer.setExternalInput(0f, 0f, rx, ry, 0f, 0f, Math.abs(rx) > 0f || Math.abs(ry) > 0f);
                } else if (mixer != null && !gvConn && !ddConn) {
                    mixer.setExternalInput(0f, 0f, 0f, 0f, 0f, 0f, false);
                }
            }
            if (renderer != null) {
                renderer.setCtrlBadge(gvConn ? "GVR" : (ddConn ? "DD" : (jcImu ? "JC-IMU" : (jcConn ? "JC" : (anyPad ? "PAD" : "")))));
            }
            return;
        }

        if (gvrGame != null) gvrGame.releaseAll();
        if (renderer != null) renderer.setVrCursor(false, 0.5f, 0.5f, false);

        int visType = SpatialWindowState.CTRL_VISUAL_NONE;
        boolean useImu = false;
        boolean pinch = false;
        boolean touchingPad = false;
        float tx = 0f, ty = 0f;
        String badge = "";

        if (ctrlModelPref == Prefs.CTRL_NONE) {
            visType = SpatialWindowState.CTRL_VISUAL_NONE;
            useImu = gvConn || ddConn || jcImu;
        } else if (ctrlModelPref == Prefs.CTRL_GEARVR && (gvGatt || ddGatt || anyPad)) {
            visType = SpatialWindowState.CTRL_VISUAL_GEARVR;
            useImu = gvConn || ddConn;
        } else if (ctrlModelPref == Prefs.CTRL_DAYDREAM && (ddGatt || gvGatt || anyPad)) {
            visType = SpatialWindowState.CTRL_VISUAL_DAYDREAM;
            useImu = ddConn || gvConn;
        } else if (ctrlModelPref == Prefs.CTRL_JOYCON && (anyPad || gvGatt || ddGatt)) {
            visType = SpatialWindowState.CTRL_VISUAL_JOYCON;
            useImu = jcImu || gvConn || ddConn;
        } else {
            if (gvGatt) { visType = SpatialWindowState.CTRL_VISUAL_GEARVR; useImu = gvConn; }
            else if (ddGatt) { visType = SpatialWindowState.CTRL_VISUAL_DAYDREAM; useImu = ddConn; }
            else if (jcConn) { visType = SpatialWindowState.CTRL_VISUAL_JOYCON; useImu = jcImu; }
            else if (anyPad) { visType = SpatialWindowState.CTRL_VISUAL_JOYCON; useImu = false; }
        }
        activeCtrlVisType = visType;

        if (gvConn) {
            gearVr.getEuler(ctrlEuler);
            int btns = gearVr.getButtons();
            pinch = (btns & (GearVrController.BTN_TRIGGER | GearVrController.BTN_TOUCH)) != 0;
            touchingPad = gearVr.isTouching();
            tx = gearVr.getTouchX(); ty = gearVr.getTouchY();
            badge = "GVR";
        } else if (ddConn) {
            daydream.getEuler(ctrlEuler);
            int btns = daydream.getButtons();
            pinch = (btns & DaydreamController.BTN_CLICK) != 0;
            touchingPad = daydream.isTouching();
            tx = daydream.getTouchX(); ty = daydream.getTouchY();
            badge = "DD";
        } else if (jcImu) {
            motionInput.getEuler(ctrlEuler);
            badge = "JC-IMU";
        } else {
            ctrlEuler[0] = ctrlEuler[1] = ctrlEuler[2] = 0f;
            if (jcConn) badge = "JC";
            else if (anyPad) badge = "PAD";
        }

        // 6DOF-позиция контроллера от камеры или руки (если включено в настройках)
        boolean hasCamPos = false;
        if (ctrlCamTracker != null && ctrlTrackMode != Prefs.CTRL_TRACK_ARM) {
            int rot = cameraBridge != null ? cameraBridge.getRotationDeg() : 0;
            boolean sw = (rot == 90 || rot == 270);
            float fx = cameraBridge != null ? (sw ? cameraBridge.getFovTanY() : cameraBridge.getFovTanX()) : 0.70f;
            float fy = cameraBridge != null ? (sw ? cameraBridge.getFovTanX() : cameraBridge.getFovTanY()) : 0.52f;
            HandTracker.Snapshot hs = handTracker != null ? handTracker.getLatest() : null;
            hasCamPos = ctrlCamTracker.getCameraPosition(ctrlTrackMode, hs, fx, fy, ctrlLeftHand, camCtrlPos);
        }

        if ((gearHomeDownMs > 0L && !gearHomeLongFired && SystemClock.uptimeMillis() - gearHomeDownMs > 700L)
                || (ddHomeDownMs > 0L && !ddHomeLongFired && SystemClock.uptimeMillis() - ddHomeDownMs > 700L)) {
            gearHomeLongFired = true;
            ddHomeLongFired = true;
            if (Prefs.isShellMode(displayMode) && shellWorkspace != null) {
                shellWorkspace.openPauseMenu(null);
            } else {
                onToggleMrRoom();
            }
        }

        windowState.setExternalControllerPos(hasCamPos, camCtrlPos[0], camCtrlPos[1], camCtrlPos[2]);
        windowState.setExternalControllerPose(visType, useImu,
                ctrlEuler[0], ctrlEuler[1], ctrlEuler[2],
                pinch, touchingPad, tx, ty);
        if (shellWorkspace != null) {
            shellWorkspace.setExternalControllerPos(hasCamPos, camCtrlPos[0], camCtrlPos[1], camCtrlPos[2]);
            shellWorkspace.setExternalControllerPose(visType, useImu,
                    ctrlEuler[0], ctrlEuler[1], ctrlEuler[2],
                    pinch, touchingPad, tx, ty);
        }
        if (renderer != null) renderer.setCtrlBadge(badge);
    }

    @Override public void onStateChanged(int state, String message) {
        if (state == GearVrController.STATE_CONNECTED) {
            runOnUiThread(() -> {
                updateButtons();
                Toast.makeText(this, T.t("Gear VR подключён ✓"), Toast.LENGTH_SHORT).show();
            });
        } else if (state == GearVrController.STATE_IDLE) {
            runOnUiThread(this::updateButtons);
        }
    }

    @Override public void onButtonEvent(int btnMask, boolean down) {
        if (windowState == null || calib) return;
        if (btnMask == GearVrController.BTN_HOME) {
            long now = SystemClock.uptimeMillis();
            if (down) {
                gearHomeDownMs = now;
                gearHomeLongFired = false;
            } else {
                boolean wasLong = gearHomeLongFired;
                gearHomeDownMs = 0L;
                gearHomeLongFired = false;
                if (!wasLong) {
                    if (displayMode == Prefs.MODE_VR && now - gearHomeLastUpMs < 400L) {
                        gearHomeLastUpMs = 0L;
                        cycleGvrGameMode();
                    } else {
                        gearHomeLastUpMs = now;
                        runOnUiThread(this::onRecenter);
                    }
                }
            }
            return;
        }
        // В MODE_VR остальные кнопки полностью обрабатывает GearVrGameBridge
        if (displayMode == Prefs.MODE_VR) return;

        if (btnMask == GearVrController.BTN_BACK && down) {
            if (Prefs.isShellMode(displayMode) && shellWorkspace != null && shellWorkspace.focusedWin != null) {
                onWindowBack(shellWorkspace.focusedWin);
            } else {
                onBackKey();
            }
            return;
        }
        if (btnMask == GearVrController.BTN_VOL_UP && down) {
            if (Prefs.isShellMode(displayMode) && shellWorkspace != null) shellWorkspace.stepFocusedDist(-0.22f);
            else windowState.stepDist(-0.22f);
            return;
        }
        if (btnMask == GearVrController.BTN_VOL_DN && down) {
            if (Prefs.isShellMode(displayMode) && shellWorkspace != null) shellWorkspace.stepFocusedDist(+0.22f);
            else windowState.stepDist(+0.22f);
            return;
        }
    }

    @Override public void onTouchScroll(float deltaY, float deltaX) {
        if (windowState == null || calib || displayMode == Prefs.MODE_VR) return;
        gearScrollAccum += deltaY;
        long now = SystemClock.uptimeMillis();
        if (Math.abs(gearScrollAccum) > 0.08f && now - lastGearScrollFlushMs > 55L) {
            if (Prefs.isShellMode(displayMode) && shellWorkspace != null) shellWorkspace.queueTouchpadScroll(gearScrollAccum);
            else windowState.queueTouchpadScroll(gearScrollAccum);
            gearScrollAccum = 0f;
            lastGearScrollFlushMs = now;
        }
    }
    @Override public void onDaydreamStateChanged(int state, String message) {
        if (state == DaydreamController.STATE_CONNECTED) {
            runOnUiThread(() -> {
                updateButtons();
                Toast.makeText(this, T.t("Daydream подключён ✓"), Toast.LENGTH_SHORT).show();
            });
        } else if (state == DaydreamController.STATE_IDLE) {
            runOnUiThread(this::updateButtons);
        }
    }

    @Override public void onDaydreamButton(int btnMask, boolean down) {
        if (windowState == null || calib) return;
        if (btnMask == DaydreamController.BTN_HOME) {
            if (down) { ddHomeDownMs = SystemClock.uptimeMillis(); ddHomeLongFired = false; }
            else {
                boolean wasLong = ddHomeLongFired;
                ddHomeDownMs = 0L; ddHomeLongFired = false;
                if (!wasLong) runOnUiThread(this::onRecenter);
            }
            return;
        }
        if (displayMode == Prefs.MODE_VR) return;
        if (btnMask == DaydreamController.BTN_APP && down) {
            if (Prefs.isShellMode(displayMode) && shellWorkspace != null) {
                if (shellWorkspace.isModalOpen()) shellWorkspace.dismissModals();
                else if (shellWorkspace.focusedWin != null && shellWorkspace.focusedWin.kind == ShellWindow.KIND_APP) {
                    shellWorkspace.openPauseMenu(shellWorkspace.focusedWin);
                } else {
                    shellWorkspace.openPauseMenu(null);
                }
            } else {
                onBackKey();
            }
            return;
        }
        if (btnMask == DaydreamController.BTN_VOL_UP && down) {
            if (Prefs.isShellMode(displayMode) && shellWorkspace != null) shellWorkspace.stepFocusedDist(-0.22f);
            else windowState.stepDist(-0.22f);
            return;
        }
        if (btnMask == DaydreamController.BTN_VOL_DN && down) {
            if (Prefs.isShellMode(displayMode) && shellWorkspace != null) shellWorkspace.stepFocusedDist(+0.22f);
            else windowState.stepDist(+0.22f);
        }
    }

    @Override public void onDaydreamScroll(float deltaY, float deltaX) {
        if (windowState == null || calib || displayMode == Prefs.MODE_VR) return;
        gearScrollAccum += deltaY;
        if (Math.abs(gearScrollAccum) >= 0.08f) {
            if (Prefs.isShellMode(displayMode) && shellWorkspace != null) shellWorkspace.queueTouchpadScroll(gearScrollAccum);
            else windowState.queueTouchpadScroll(gearScrollAccum);
            gearScrollAccum = 0f;
        }
    }


    private void hideSystemUi() {
        Compat.enableImmersive(this);
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            hideSystemUi();
        } else {
            if (windowState != null) windowState.cancelTransientInputs();
        if (shellWorkspace != null) shellWorkspace.cancelTransientInputs();
            if (shellWorkspace != null) shellWorkspace.cancelTransientInputs();
        }
    }

    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        hideSystemUi();
        if (visualOdom != null) visualOdom.reset();
        if (windowState != null) windowState.cancelTransientInputs();
        if (shellWorkspace != null) shellWorkspace.cancelTransientInputs();
    }

    @Override public void onSurfaceReady(final Surface s) {
        appSurfaceRef = s;
        runOnUiThread(() -> attach(s));
    }

    @Override public void onCameraSurfaceReady(final Surface s) {
        if (cameraBridge != null) cameraBridge.setPreviewSurface(s);
    }

    // ---------------- Многооконная оболочка (ShellWorkspace.HostCallback) ----------------

    @Override public void onMediaVideoSurfaceReady(final Surface s) {
        mediaVideoSurface = s;
        if (shellWorkspace != null && s != null) {
            shellWorkspace.mediaPlayer.setVideoSurface(s);
        }
    }

    @Override public void onRequestMediaVideoSurface() {
        if (shellWorkspace != null && mediaVideoSurface != null) {
            shellWorkspace.mediaPlayer.setVideoSurface(mediaVideoSurface);
        }
    }

    @Override public void onRequestMediaPermission() {
        runOnUiThread(() -> {
            if (Build.VERSION.SDK_INT >= 33) {
                requestPermissions(new String[]{
                        Manifest.permission.READ_MEDIA_AUDIO,
                        Manifest.permission.READ_MEDIA_VIDEO,
                        Manifest.permission.READ_MEDIA_IMAGES
                }, REQ_MEDIA);
            } else {
                requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, REQ_MEDIA);
            }
        });
    }

    @Override public void onLaunchAndroidVr(final String targetPkg, final String label) {
        runOnUiThread(() -> {
            if (targetPkg == null || targetPkg.isEmpty()) return;
            pkg = targetPkg;
            Prefs.puts(this, "pkg", targetPkg);
            if (shellWorkspace != null) shellWorkspace.closeAllAppWindows();
            setDisplayMode(Prefs.MODE_VR);
            Surface s = appSurfaceRef;
            if (s != null && s.isValid()) attach(s);
            Toast.makeText(this, "VR: " + label, Toast.LENGTH_SHORT).show();
        });
    }

    @Override public void onDeleteShellApp(final ShellAppLauncher.AppItem item) {
        if (item == null) return;
        runOnUiThread(() -> {
            if (item.isSbs && item.sbsPkg != null) {
                SbsPackage.uninstall(this, item.sbsPkg.id);
                if (("sbs:" + item.sbsPkg.id).equals(Prefs.gets(this, "pkg", ""))) {
                    Prefs.puts(this, "pkg", "com.mojang.minecraftpe");
                    Prefs.puts(this, "pkgname", "Minecraft");
                }
                if (shellWorkspace != null) shellWorkspace.launcher.loadAppsAsync();
                Toast.makeText(this, T.t("Удалено: ") + item.label, Toast.LENGTH_SHORT).show();
            } else if (item.pkg != null && !item.pkg.isEmpty()) {
                try {
                    Intent i = new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + item.pkg));
                    startActivity(i);
                } catch (Throwable t) {
                    Toast.makeText(this, String.valueOf(t), Toast.LENGTH_LONG).show();
                }
            }
        });
    }

    @Override public void onLaunchSbsApp(final SbsPackage sbsPkg, final boolean vrMode) {
        runOnUiThread(() -> {
            if (sbsPkg == null) return;
            Intent i = new Intent(this, sbsPkg.isLua() ? SbsAppActivity.class : SbsWebActivity.class);
            i.putExtra(SbsAppActivity.EXTRA_APP_ID, sbsPkg.id);
            i.putExtra(SbsAppActivity.EXTRA_FORCE_MODE, vrMode ? SbsPackage.MODE_VR : SbsPackage.MODE_WINDOW);
            startActivity(i);
        });
    }

    @Override public void onTakeScreenshot() {
        if (renderer == null) return;
        renderer.requestScreenshot(bmp -> new Thread(() -> saveScreenshotBitmap(bmp), "shot-save").start());
    }

    private void saveScreenshotBitmap(Bitmap bmp) {
        if (bmp == null) return;
        try {
            String name = "CardboardSBS_" + System.currentTimeMillis() + ".png";
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Images.Media.DISPLAY_NAME, name);
            cv.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
            if (Build.VERSION.SDK_INT >= 29) {
                cv.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/CardboardSBS");
            }
            Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
            if (uri != null) {
                try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                    if (os != null) bmp.compress(Bitmap.CompressFormat.PNG, 95, os);
                }
                runOnUiThread(() -> Toast.makeText(this, T.t("Фото сохранено: ") + name, Toast.LENGTH_SHORT).show());
            }
        } catch (Throwable t) {
            runOnUiThread(() -> Toast.makeText(this, "Shot err: " + t.getMessage(), Toast.LENGTH_SHORT).show());
        } finally {
            try { bmp.recycle(); } catch (Throwable ignored) { }
        }
    }

    @Override public void onShellSettingsUpdated(final boolean reloadTheme, final boolean mrTarget, final boolean applyMr) {
        runOnUiThread(() -> {
            inputMode = Prefs.inputMode(this);
            ctrlTrackMode = Prefs.ctrlTrackMode(this);
        vrHandGestures = Prefs.vrHandGestures(this);
            if ((inputMode != Prefs.INPUT_CTRL_ONLY || ctrlTrackMode == Prefs.CTRL_TRACK_HAND_HOLD) && handTracker == null) {
                handTracker = new HandTracker(this);
            }
            boolean fp = Prefs.handFingerPoke(this);
            if (windowState != null) windowState.setFingerPokeEnabled(fp);
            if (shellWorkspace != null) shellWorkspace.setFingerPokeEnabled(fp);
            winHands = (inputMode != Prefs.INPUT_CTRL_ONLY);
            if (renderer != null) renderer.setWinHands(winHands);
            if (applyMr && Prefs.isShellMode(displayMode)) {
                setDisplayMode(mrTarget ? Prefs.MODE_SHELL_MR : Prefs.MODE_SHELL_ROOM);
            } else {
                applyModeSubsystems();
            }
            updateButtons();
        });
    }

    @Override public void onExitShell() {
        runOnUiThread(this::finish);
    }

    @Override public void onRequestCreateAppWindow(final ShellWindow win) {
        if (renderer != null && win != null) {
            renderer.requestCreateShellWindow(win);
        }
    }

    @Override public void onShellWindowSurfaceReady(final ShellWindow win) {
        runOnUiThread(() -> attachShellWindow(win));
    }

    private void attachShellWindow(final ShellWindow win) {
        if (win == null || win.closed || win.surface == null || activityDestroyed) return;
        try {
            String vdName = VD_NAME + "_W" + win.id;
            win.vd = VirtualDisplayHelper.create(this, vdName, win.bufW, win.bufH, dpi, win.surface);
            win.displayId = win.vd.displayId;
            launchPkgOnDisplay(win.pkg, win.displayId, false);
        } catch (Throwable t) {
            Toast.makeText(this, T.t("Не удалось создать виртуальный дисплей: ") + t, Toast.LENGTH_LONG).show();
            if (shellWorkspace != null) shellWorkspace.closeWindow(win);
        }
    }

    private void launchPkgOnDisplay(final String rawPkg, final int id, final boolean forceRestart) {
        final String p = rawPkg.replaceAll("[^A-Za-z0-9._]", "");
        if (p.isEmpty() || id < 0) return;
        String resolved = null;
        try {
            Intent li = getPackageManager().getLaunchIntentForPackage(p);
            if (li != null && li.getComponent() != null) {
                String c = li.getComponent().flattenToShortString();
                if (c != null && c.matches("[A-Za-z0-9._/$]+")) resolved = c;
            }
        } catch (Throwable ignored) { }
        final String comp = resolved;
        launchStartedMs = SystemClock.uptimeMillis();
        new Thread(() -> {
            if (forceRestart) {
                Shell.run("am force-stop " + p);
                try { Thread.sleep(400); } catch (InterruptedException ignored) { }
            }
            Shell.run(FORCE_RESIZE);
            Shell.run("settings put global enable_non_resizable_multi_window 1");
            Shell.run("wm user-rotation -d " + id + " lock 0");
            String target = comp != null
                    ? ("-n " + comp)
                    : ("-n $(cmd package resolve-activity --brief " + p + " | tail -n 1)");
            String out = Shell.run(LAUNCH_PREFIX + id + " -f 0x10008000 " + target);
            if (out.contains("Error") || out.contains("Unknown option") || out.contains("Exception")) {
                out = Shell.run(LAUNCH_PREFIX + id + " " + target);
            }
            final String finalOut = out;
            if (finalOut.contains("Error") || finalOut.contains("ERR") || finalOut.contains("Exception")) {
                runOnUiThread(() -> Toast.makeText(this, T.t("Запуск игры: ") + finalOut, Toast.LENGTH_LONG).show());
            }
            int[] delays = {650, 950, 1300, 1800};
            for (int ms : delays) {
                if (activityDestroyed || isFinishing()) break;
                try { Thread.sleep(ms); } catch (InterruptedException ignored) { break; }
                if (activityDestroyed || isFinishing()) break;
                pullEscapedAppBack(p, id);
            }
        }, "shell-launch-" + id).start();
    }

    @Override public void onRequestCloseAppWindow(final ShellWindow win) {
        if (win == null) return;
        final VirtualDisplayHelper toRel = win.vd;
        win.vd = null;
        win.displayId = -1;
        final String targetPkg = win.pkg.replaceAll("[^A-Za-z0-9._]", "");
        final boolean kill = shellWorkspace != null && shellWorkspace.config.killOnClose;
        new Thread(() -> {
            if (toRel != null) toRel.release();
            if (kill && !targetPkg.isEmpty()) {
                Shell.run("am force-stop " + targetPkg);
            }
        }, "shell-close-" + win.id).start();
        if (renderer != null) renderer.requestDestroyShellWindow(win);
    }

    @Override public void onWindowTouch(ShellWindow win, int action, float normX, float normY, long downTime) {
        if (inj == null || win == null || win.displayId < 0) return;
        float px = Math.max(0f, Math.min(win.bufW - 1f, normX * win.bufW));
        float py = Math.max(0f, Math.min(win.bufH - 1f, normY * win.bufH));
        long now = Math.max(downTime, SystemClock.uptimeMillis());
        if (action == MotionEvent.ACTION_DOWN) {
            touchStartX = px;
            touchStartY = py;
        }
        MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
        pp.id = 0; pp.toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
        pc.x = px; pc.y = py;
        pc.pressure = (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) ? 0f : 1f;
        pc.size = 0.1f;
        MotionEvent ev = MotionEvent.obtain(downTime, now, action, 1,
                new MotionEvent.PointerProperties[]{pp}, new MotionEvent.PointerCoords[]{pc},
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        inj.sendOwned(ev, win.displayId);
        if (action == MotionEvent.ACTION_UP && inj.didTouchBinderFail()) {
            inj.shellTouchFallback(win.displayId, touchStartX, touchStartY, px, py, now - downTime);
        }
    }

    @Override public void onWindowBack(ShellWindow win) {
        if (inj == null || win == null || win.displayId < 0) return;
        long now = SystemClock.uptimeMillis();
        inj.sendOwned(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0), win.displayId);
        inj.sendOwned(new KeyEvent(now, now + 30, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0), win.displayId);
    }

    @Override public void onToast(final String msg) {
        if (msg == null || msg.isEmpty()) return;
        runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_SHORT).show());
    }


    private void attach(Surface s) {
        if (calib || Prefs.isShellMode(displayMode)) return;
        try {
            if (vd == null) {
                vd = VirtualDisplayHelper.create(this, VD_NAME, w, h, dpi, s);
                displayId = vd.displayId;
                if (mixer != null) mixer.setDisplay(displayId);
                if (gvrGame != null) gvrGame.setDisplayId(displayId);
                launchGame();
            } else {
                vd.setSurface(s);
            }
        } catch (Throwable t) {
            Toast.makeText(this, T.t("Не удалось создать виртуальный дисплей: ") + t, Toast.LENGTH_LONG).show();
            finish();
        }
    }

    private void launchGame() {
        final String p = pkg.replaceAll("[^A-Za-z0-9._]", "");
        final int id = displayId;
        String resolved = null;
        try {
            Intent li = getPackageManager().getLaunchIntentForPackage(p);
            if (li != null && li.getComponent() != null) {
                String c = li.getComponent().flattenToShortString();
                if (c != null && c.matches("[A-Za-z0-9._/$]+")) resolved = c;
            }
        } catch (Throwable ignored) { }
        final String comp = resolved;
        launchStartedMs = SystemClock.uptimeMillis();
        new Thread(() -> {
            if (restart) {
                Shell.run("am force-stop " + p);
                try { Thread.sleep(450); } catch (InterruptedException ignored) { }
            }
            Shell.run(FORCE_RESIZE);
            Shell.run("settings put global enable_non_resizable_multi_window 1");
            Shell.run("wm user-rotation -d " + id + " lock 0");
            String target = comp != null
                    ? ("-n " + comp)
                    : ("-n $(cmd package resolve-activity --brief " + p + " | tail -n 1)");
            // Запускаем БЕЗ --windowingMode 1 (на HyperOS/MIUI и Android 13-16 он выбрасывал приложения на Display 0!)
            String out = Shell.run(LAUNCH_PREFIX + id + " -f 0x10008000 " + target);
            if (out.contains("Error") || out.contains("Unknown option") || out.contains("Exception")) {
                out = Shell.run(LAUNCH_PREFIX + id + " " + target);
            }
            final String finalOut = out;
            if (finalOut.contains("Error") || finalOut.contains("ERR") || finalOut.contains("Exception")) {
                runOnUiThread(() -> Toast.makeText(this, T.t("Запуск игры: ") + finalOut, Toast.LENGTH_LONG).show());
            }
            // Сторожевой цикл: если Telegram / Minecraft / Roblox попытается сбежать на экран 0 — возвращаем на виртуальный дисплей!
            int[] delays = {650, 850, 1100, 1400, 1800, 2200};
            for (int ms : delays) {
                if (activityDestroyed || isFinishing()) break;
                try { Thread.sleep(ms); } catch (InterruptedException ignored) { break; }
                if (activityDestroyed || isFinishing()) break;
                pullEscapedAppBack(p, id);
            }
        }, "launch-pin").start();
    }


    /**
     * Проверяет через Shizuku, не перенесла ли система (HyperOS / MIUI / singleTask) запущенное приложение
     * на главный экран (displayId=0). Если перенесла — возвращает его задачу обратно в VR-окно и восстанавливает ViewerActivity.
     */
    private void pullEscapedAppBack(final String targetPkg, final int targetDisplayId) {
        if (targetDisplayId <= 0 || targetPkg == null || targetPkg.isEmpty()) return;
        try {
            String list = Shell.run("am stack list");
            if (list.isEmpty() || list.contains("Unknown command") || list.contains("ERR:")) {
                list = Shell.run("cmd activity stack list");
            }
            if (list.isEmpty()) return;

            int curDisplay = -1;
            int curRootId = -1;
            int escapedId = -1;
            Pattern dispPat = Pattern.compile("displayId=(\\d+)");
            Pattern rootPat = Pattern.compile("(?:RootTask|Stack)\\s+id=(\\d+)");
            Pattern taskPat = Pattern.compile("taskId=(\\d+)");

            for (String line : list.split("\\r?\\n")) {
                Matcher dm = dispPat.matcher(line);
                if (dm.find()) curDisplay = Integer.parseInt(dm.group(1));
                Matcher rm = rootPat.matcher(line);
                if (rm.find()) curRootId = Integer.parseInt(rm.group(1));
                if (curDisplay == 0 && line.contains(targetPkg + "/")) {
                    Matcher tm = taskPat.matcher(line);
                    escapedId = tm.find() ? Integer.parseInt(tm.group(1)) : curRootId;
                    break;
                }
            }

            if (escapedId >= 0) {
                Shell.run("am display move-stack " + escapedId + " " + targetDisplayId);
                if (!activityResumed && !activityDestroyed && !isFinishing()) {
                    Shell.run("am start --display 0 --activity-reorder-to-front -n "
                            + getPackageName() + "/.ViewerActivity");
                }
            }
        } catch (Throwable ignored) { }
    }

    private void cycleCamLens() {
        if (camOptions == null || camOptions.isEmpty() || cameraBridge == null) return;
        camOptIdx = (camOptIdx + 1) % camOptions.size();
        CameraBridge.CameraOption opt = camOptions.get(camOptIdx);
        Prefs.setCamIdPref(this, opt.spec);
        cameraBridge.setCameraSpec(opt.spec);
        if (visualOdom != null) visualOdom.reset();
        updateButtons();
        Toast.makeText(this, opt.label, Toast.LENGTH_SHORT).show();
    }

    private void cycleCamRot() {
        camRotOverride = (camRotOverride + 1) % 5;
        Prefs.setCamRotOverride(this, camRotOverride);
        if (cameraBridge != null) cameraBridge.setRotOverride(camRotOverride);
        if (visualOdom != null) visualOdom.reset();
        String[] names = {T.t("Авто"), "0°", "90°", "180°", "270°"};
        Toast.makeText(this, T.t("Поворот камеры: ") + names[camRotOverride], Toast.LENGTH_SHORT).show();
    }

    private void cycleMode() {
        int next;
        if (displayMode == Prefs.MODE_SHELL_ROOM) next = Prefs.MODE_SHELL_MR;
        else if (displayMode == Prefs.MODE_SHELL_MR) next = Prefs.MODE_SHELL_ROOM;
        else if (displayMode == Prefs.MODE_VR) next = Prefs.MODE_WINDOW_ROOM;
        else if (displayMode == Prefs.MODE_WINDOW_ROOM) next = Prefs.MODE_WINDOW_MR;
        else if (displayMode == Prefs.MODE_WINDOW_MR) next = Prefs.MODE_MONO;
        else next = Prefs.MODE_VR;
        setDisplayMode(next);
    }

    private void setDisplayMode(int m) {
        displayMode = m;
        Prefs.setDisplayMode(this, m);
        if (renderer != null) renderer.setDisplayMode(m);
        applyModeSubsystems();
        if (Prefs.isWindowMode(m)) {
            uiH.postDelayed(this::onRecenter, 250);
        }
        runOnUiThread(this::updateButtons);
    }

    private void applyModeSubsystems() {
        if (calib) return;
        boolean winMode = Prefs.isWindowMode(displayMode);
        if (vrGestureOverlay != null) {
            vrGestureOverlay.setEnabledGestures(vrHandGestures && displayMode == Prefs.MODE_VR);
            if (displayMode != Prefs.MODE_VR && vrGestureOverlay.isMenuOpen()) vrGestureOverlay.closePauseMenu();
        }
        if (mixer != null) {
            if (displayMode == Prefs.MODE_VR) {
                mixer.setUsePhoneGyro(Prefs.gvrCamSrc(this) != Prefs.GVR_CAM_CTRL);
                mixer.start();
            } else {
                mixer.stop();
            }
        }
        if (gvrGame != null && displayMode != Prefs.MODE_VR) {
            gvrGame.releaseAll();
        }
        if (headTracker != null) {
            if (winMode && winHead) headTracker.start();
            else headTracker.stop();
        }
        boolean needCam = (displayMode == Prefs.MODE_VR && vrHandGestures)
                || (winMode && (Prefs.isMrMode(displayMode) || winHands || win6Dof || ctrlTrackMode != Prefs.CTRL_TRACK_ARM));
        if (cameraBridge != null) {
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
    }

    @Override public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req == REQ_MEDIA) {
            if (shellWorkspace != null) shellWorkspace.mediaPlayer.rescanAsync();
            return;
        }
        if (req == REQ_CAM) {
            if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) {
                applyModeSubsystems();
            } else {
                Toast.makeText(this, T.t("Нет доступа к камере: MR и трекинг рук отключены"), Toast.LENGTH_LONG).show();
            }
        }
    }

    private void updateButtons() {
        if (btnBar == null || modeBtn == null) return;
        boolean show = !calib && Prefs.geti(this, "screen_btn", 1) == 1;
        btnBar.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) return;

        boolean stereo = (displayMode == Prefs.MODE_VR)
                || (Prefs.isWindowMode(displayMode) && !winMonoPreview);
        boolean isWin = Prefs.isWindowMode(displayMode);

        String label;
        if (displayMode == Prefs.MODE_VR) label = "VR";
        else if (displayMode == Prefs.MODE_WINDOW_ROOM) label = T.t("Комната");
        else if (displayMode == Prefs.MODE_WINDOW_MR) label = "MR";
        else if (displayMode == Prefs.MODE_SHELL_ROOM) label = T.t("Оболочка");
        else if (displayMode == Prefs.MODE_SHELL_MR) label = T.t("Оболочка MR");
        else label = "2D";

        float d = getResources().getDisplayMetrics().density;
        modeBtn.setText(label);
        modeBtn.setTextSize(stereo ? 10 : 13);
        modeBtn.setAlpha(stereo ? 0.55f : 0.85f);
        modeBtn.setPadding(Math.round(4 * d), 0, Math.round(4 * d), 0);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                Math.round((stereo ? 56 : 80) * d), Math.round((stereo ? 32 : 42) * d));
        modeBtn.setLayoutParams(mlp);

        recenterBtn.setVisibility(isWin ? View.VISIBLE : View.GONE);
        recenterBtn.setTextSize(stereo ? 12 : 16);
        recenterBtn.setAlpha(stereo ? 0.55f : 0.85f);
        recenterBtn.setPadding(0, 0, 0, 0);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                Math.round((stereo ? 34 : 44) * d), Math.round((stereo ? 32 : 42) * d));
        rlp.leftMargin = Math.round(3 * d);
        recenterBtn.setLayoutParams(rlp);

        rotBtn.setVisibility(isWin ? View.VISIBLE : View.GONE);
        rotBtn.setTextSize(stereo ? 12 : 16);
        rotBtn.setAlpha(stereo ? 0.55f : 0.85f);
        rotBtn.setPadding(0, 0, 0, 0);
        LinearLayout.LayoutParams rlp2 = new LinearLayout.LayoutParams(
                Math.round((stereo ? 34 : 44) * d), Math.round((stereo ? 32 : 42) * d));
        rlp2.leftMargin = Math.round(3 * d);
        rotBtn.setLayoutParams(rlp2);

        if (lensBtn != null) {
            boolean showLens = isWin && camOptions != null && camOptions.size() > 1;
            lensBtn.setVisibility(showLens ? View.VISIBLE : View.GONE);
            lensBtn.setText(cameraBridge != null ? cameraBridge.getCamId() : "1x");
            lensBtn.setTextSize(stereo ? 9 : 12);
            lensBtn.setAlpha(stereo ? 0.55f : 0.85f);
            lensBtn.setPadding(Math.round(4 * d), 0, Math.round(4 * d), 0);
            LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                    Math.round((stereo ? 50 : 68) * d), Math.round((stereo ? 32 : 42) * d));
            llp.leftMargin = Math.round(3 * d);
            lensBtn.setLayoutParams(llp);
        }

        if (gvrModeBtn != null) {
            boolean showGvr = !calib && displayMode == Prefs.MODE_VR && gvrGame != null && ((gearVr != null && gearVr.isGattConnected()) || (daydream != null && daydream.isGattConnected()));
            gvrModeBtn.setVisibility(showGvr ? View.VISIBLE : View.GONE);
            if (showGvr) {
                gvrModeBtn.setText(gvrGame.modeShortName());
                gvrModeBtn.setTextSize(9);
                gvrModeBtn.setAlpha(0.75f);
                gvrModeBtn.setPadding(Math.round(4 * d), 0, Math.round(4 * d), 0);
                LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                        Math.round(54 * d), Math.round(32 * d));
                glp.leftMargin = Math.round(3 * d);
                gvrModeBtn.setLayoutParams(glp);
            }
        }

        if (torchBtn != null) {
            boolean showTorch = !calib && cameraBridge != null && cameraBridge.hasFlash();
            boolean isOn = showTorch && cameraBridge.isTorchOn();
            torchBtn.setVisibility(showTorch ? View.VISIBLE : View.GONE);
            torchBtn.setText("🔦");
            torchBtn.setTextColor(isOn ? 0xFFFFD54F : 0xFFFFFFFF);
            torchBtn.setTextSize(stereo ? 11 : 14);
            torchBtn.setAlpha(isOn ? 0.98f : (stereo ? 0.58f : 0.85f));
            torchBtn.setPadding(0, 0, 0, 0);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    Math.round((stereo ? 36 : 46) * d), Math.round((stereo ? 32 : 42) * d));
            tlp.leftMargin = Math.round(3 * d);
            torchBtn.setLayoutParams(tlp);
        }

        if (recBtn != null) {
            boolean isRec = screenRecorder != null && screenRecorder.isRecording();
            recBtn.setVisibility(!calib ? View.VISIBLE : View.GONE);
            recBtn.setText(isRec ? ("■ " + screenRecorder.formatElapsed()) : "● REC");
            recBtn.setTextColor(isRec ? 0xFFFF5252 : 0xFFFFFFFF);
            recBtn.setTextSize(stereo ? 9 : 12);
            recBtn.setAlpha(isRec ? 0.95f : (stereo ? 0.60f : 0.85f));
            recBtn.setPadding(Math.round(4 * d), 0, Math.round(4 * d), 0);
            LinearLayout.LayoutParams rblp = new LinearLayout.LayoutParams(
                    Math.round((stereo ? 56 : 74) * d), Math.round((stereo ? 32 : 42) * d));
            rblp.leftMargin = Math.round(3 * d);
            recBtn.setLayoutParams(rblp);
        }

        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) btnBar.getLayoutParams();
        lp.gravity = stereo ? (Gravity.TOP | Gravity.CENTER_HORIZONTAL) : (Gravity.TOP | Gravity.END);
        lp.setMargins(0, Math.round(8 * d), stereo ? 0 : Math.round(12 * d), 0);
        btnBar.setLayoutParams(lp);
    }

    // ---------------- События от жестов рук и геймпада Quest ----------------

    @Override public void onAppTouch(int action, float normX, float normY, long downTime) {
        if (inj == null || displayId < 0) return;
        float px = Math.max(0f, Math.min(w - 1f, normX * w));
        float py = Math.max(0f, Math.min(h - 1f, normY * h));
        long now = Math.max(downTime, SystemClock.uptimeMillis());

        if (action == MotionEvent.ACTION_DOWN) {
            touchStartX = px;
            touchStartY = py;
        }

        MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
        pp.id = 0;
        pp.toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
        pc.x = px;
        pc.y = py;
        pc.pressure = (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) ? 0f : 1f;
        pc.size = 0.1f;
        MotionEvent ev = MotionEvent.obtain(downTime, now, action, 1,
                new MotionEvent.PointerProperties[]{pp}, new MotionEvent.PointerCoords[]{pc},
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        inj.sendOwned(ev, displayId);

        // Если прошивка отклонила Binder-касание — дублируем клик/скролл через shell `input -d`
        if (action == MotionEvent.ACTION_UP && inj.didTouchBinderFail()) {
            inj.shellTouchFallback(displayId, touchStartX, touchStartY, px, py, now - downTime);
        }
    }

    @Override public void onToggleMrRoom() {
        runOnUiThread(() -> {
            if (Prefs.isShellMode(displayMode)) {
                setDisplayMode(displayMode == Prefs.MODE_SHELL_MR ? Prefs.MODE_SHELL_ROOM : Prefs.MODE_SHELL_MR);
            } else {
                setDisplayMode(displayMode == Prefs.MODE_WINDOW_MR ? Prefs.MODE_WINDOW_ROOM : Prefs.MODE_WINDOW_MR);
            }
        });
    }

    private final Runnable recTimerTick = new Runnable() {
        @Override public void run() {
            if (activityDestroyed || screenRecorder == null || !screenRecorder.isRecording()) return;
            updateButtons();
            uiH.postDelayed(this, 500);
        }
    };

    @Override public void onRecenter() {
        if (windowState == null) return;
        float[] yp = new float[2];
        float[] hp = new float[3];
        if (headTracker != null && winHead) {
            headTracker.resetPosition();
            headTracker.getLookYawPitch(yp);
            headTracker.getHeadPos(hp);
        }
        if (visualOdom != null) visualOdom.reset();
        if (gearVr != null) gearVr.recenter();
        if (daydream != null) daydream.recenter();
        if (motionInput != null) motionInput.recenter();
        windowState.recenterTo(hp[0], hp[1], hp[2], yp[0], yp[1], true);
        if (shellWorkspace != null) shellWorkspace.recenterAll(hp[0], hp[1], hp[2], yp[0], yp[1]);
    }

    @Override public void onToggleTorch() {
        if (calib || cameraBridge == null) return;
        if (!cameraBridge.hasFlash()) {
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
        if (calib || screenRecorder == null) return;
        if (!screenRecorder.isRecording()) {
            screenRecorder.start();
            runOnUiThread(() -> {
                updateButtons();
                uiH.removeCallbacks(recTimerTick);
                uiH.postDelayed(recTimerTick, 500);
                Toast.makeText(this, T.t("Запись экрана началась ●"), Toast.LENGTH_SHORT).show();
            });
        } else {
            uiH.removeCallbacks(recTimerTick);
            screenRecorder.stop((ok, info) -> runOnUiThread(() -> {
                updateButtons();
                String msg = ok
                        ? (T.t("Видео сохранено: ") + info)
                        : (T.t("Не удалось сохранить видео: ") + info);
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
            }));
            runOnUiThread(this::updateButtons);
        }
    }

    @Override public void onTogglePadPointer() {
        if (windowState == null) return;
        final boolean next = !windowState.isPadPointerMode();
        windowState.setPadPointerMode(next);
        if (shellWorkspace != null) shellWorkspace.setPadPointerMode(next);
        Prefs.setWinPadPointer(this, next);
        runOnUiThread(() -> Toast.makeText(this,
                next ? T.t("Геймпад: указка Quest (A/R2 — клик, L1+стик — окно, L1+R1 — игра)")
                     : T.t("Геймпад: управление игрой (L1+R1 — вернуть указку)"),
                Toast.LENGTH_SHORT).show());
    }

    @Override public void onBackKey() {
        if (inj == null || displayId < 0) return;
        long now = SystemClock.uptimeMillis();
        inj.sendOwned(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0), displayId);
        inj.sendOwned(new KeyEvent(now, now + 30, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0), displayId);
    }

    // ---------------- Клавиши и геймпад ----------------

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        if (calib) {
            if (k == KeyEvent.KEYCODE_BACK || k == KeyEvent.KEYCODE_BUTTON_B || k == KeyEvent.KEYCODE_BUTTON_START) {
                if (e.getAction() == KeyEvent.ACTION_UP) finish();
                return true;
            }
            if (k == KeyEvent.KEYCODE_DPAD_UP || k == KeyEvent.KEYCODE_BUTTON_Y) {
                if (e.getAction() == KeyEvent.ACTION_DOWN) switchMode(1);
                return true;
            }
            if (k == KeyEvent.KEYCODE_DPAD_DOWN || k == KeyEvent.KEYCODE_BUTTON_X) {
                if (e.getAction() == KeyEvent.ACTION_DOWN) switchMode(-1);
                return true;
            }
            int dir = 0;
            if (k == KeyEvent.KEYCODE_VOLUME_UP || k == KeyEvent.KEYCODE_DPAD_RIGHT || k == KeyEvent.KEYCODE_BUTTON_R1) dir = 1;
            if (k == KeyEvent.KEYCODE_VOLUME_DOWN || k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_BUTTON_L1) dir = -1;
            if (dir != 0) {
                if (e.getAction() == KeyEvent.ACTION_DOWN) adjust(dir);
                return true;
            }
            return true;
        }

        boolean gamepad = (e.getSource() & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                || (e.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
        if (gamepad && renderer != null) renderer.setHasGamepad(true);

        if (k == KeyEvent.KEYCODE_BACK && !gamepad) {
            if (e.getAction() == KeyEvent.ACTION_UP) finish();
            return true;
        }
        if (k == KeyEvent.KEYCODE_VOLUME_UP || k == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (Prefs.geti(this, "vol_toggle", 1) == 1) {
                if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) {
                    if (k == KeyEvent.KEYCODE_VOLUME_UP) cycleMode();
                    else if (Prefs.isWindowMode(displayMode)) onRecenter();
                    else cycleMode();
                }
                return true;
            }
            return super.dispatchKeyEvent(e);
        }
        if (k == KeyEvent.KEYCODE_POWER) return super.dispatchKeyEvent(e);

        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        if (gamepad) {
            if (k == KeyEvent.KEYCODE_BUTTON_START) padStartDown = down;
            if (k == KeyEvent.KEYCODE_BUTTON_SELECT) padSelectDown = down;
            if (k == KeyEvent.KEYCODE_BUTTON_THUMBR) padR3Down = down;
        }
        if (k == KeyEvent.KEYCODE_BUTTON_THUMBL || k == KeyEvent.KEYCODE_BUTTON_THUMBR) {
            if (k == KeyEvent.KEYCODE_BUTTON_THUMBL) thumbL = down; else thumbR = down;
            if (down && e.getRepeatCount() == 0 && thumbL && thumbR) cycleMode();
        }

        // Переключение «Геймпад: Указка Quest <-> Игра» комбинацией L1 + R1 или кнопкой SELECT
        if (Prefs.isWindowMode(displayMode) && windowState != null && gamepad) {
            if (k == KeyEvent.KEYCODE_BUTTON_L1) btnL1 = down;
            if (k == KeyEvent.KEYCODE_BUTTON_R1) btnR1 = down;
            if (down && e.getRepeatCount() == 0) {
                if ((k == KeyEvent.KEYCODE_BUTTON_L1 || k == KeyEvent.KEYCODE_BUTTON_R1) && btnL1 && btnR1) {
                    onTogglePadPointer();
                    return true;
                }
                if (k == KeyEvent.KEYCODE_BUTTON_SELECT || k == KeyEvent.KEYCODE_BUTTON_START) {
                    onTogglePadPointer();
                    return true;
                }
            }

            // В режиме указки Quest перехватываем управление геймпадом для окна!
            if (windowState.isPadPointerMode()) {
                if (k == KeyEvent.KEYCODE_BUTTON_L1 || k == KeyEvent.KEYCODE_BUTTON_L2) {
                    boolean mod = btnL1 || padL2Down || down;
                    windowState.setPadModifier(mod);
                    if (shellWorkspace != null) shellWorkspace.setPadModifier(mod);
                    return true;
                }
                if (k == KeyEvent.KEYCODE_BUTTON_A || k == KeyEvent.KEYCODE_BUTTON_R2 || k == KeyEvent.KEYCODE_BUTTON_R1
                        || k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER
                        || k == KeyEvent.KEYCODE_BUTTON_1 || k == KeyEvent.KEYCODE_BUTTON_C) {
                    windowState.setPadPinchButton(down);
                    if (shellWorkspace != null) shellWorkspace.setPadPinchButton(down);
                    return true;
                }
                if (down && e.getRepeatCount() == 0) {
                    if (k == KeyEvent.KEYCODE_BUTTON_B) {
                        if (Prefs.isShellMode(displayMode) && shellWorkspace != null && shellWorkspace.focusedWin != null)
                            onWindowBack(shellWorkspace.focusedWin);
                        else onBackKey();
                        return true;
                    }
                    if (k == KeyEvent.KEYCODE_BUTTON_Y) { onRecenter(); return true; }
                    if (k == KeyEvent.KEYCODE_BUTTON_X) { onToggleMrRoom(); return true; }
                    if (k == KeyEvent.KEYCODE_DPAD_RIGHT) {
                        if (Prefs.isShellMode(displayMode) && shellWorkspace != null) shellWorkspace.stepFocusedSize(+0.18f);
                        else windowState.stepSize(+0.18f);
                        return true;
                    }
                    if (k == KeyEvent.KEYCODE_DPAD_LEFT) {
                        if (Prefs.isShellMode(displayMode) && shellWorkspace != null) shellWorkspace.stepFocusedSize(-0.18f);
                        else windowState.stepSize(-0.18f);
                        return true;
                    }
                    if (k == KeyEvent.KEYCODE_DPAD_UP) {
                        if (Prefs.isShellMode(displayMode) && shellWorkspace != null) shellWorkspace.stepFocusedDist(-0.18f);
                        else windowState.stepDist(-0.18f);
                        return true;
                    }
                    if (k == KeyEvent.KEYCODE_DPAD_DOWN) {
                        if (Prefs.isShellMode(displayMode) && shellWorkspace != null) shellWorkspace.stepFocusedDist(+0.18f);
                        else windowState.stepDist(+0.18f);
                        return true;
                    }
                }
                return true;
            }
        }

        int targetDisp = (Prefs.isShellMode(displayMode) && shellWorkspace != null)
                ? shellWorkspace.getFocusedDisplayId() : displayId;
        if (inj != null && targetDisp >= 0) {
            inj.key(e, targetDisp);
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    private void forwardTouch(MotionEvent e) {
        int vw = gl.getWidth(), vh = gl.getHeight();
        if (vw <= 0 || vh <= 0) return;
        float sa = vw / (float) vh, ta = w / (float) h;
        float fx = sa > ta ? sa / ta : 1f, fy = sa > ta ? 1f : ta / sa;
        int n = e.getPointerCount();
        MotionEvent.PointerProperties[] pp = new MotionEvent.PointerProperties[n];
        MotionEvent.PointerCoords[] pc = new MotionEvent.PointerCoords[n];
        for (int i = 0; i < n; i++) {
            pp[i] = new MotionEvent.PointerProperties();
            e.getPointerProperties(i, pp[i]);
            pc[i] = new MotionEvent.PointerCoords();
            e.getPointerCoords(i, pc[i]);
            float ux = (e.getX(i) / vw - 0.5f) * fx + 0.5f;
            float uy = ((vh - e.getY(i)) / vh - 0.5f) * fy + 0.5f;
            pc[i].x = Math.max(0f, Math.min(w - 1f, ux * w));
            pc[i].y = Math.max(0f, Math.min(h - 1f, (1f - uy) * h));
        }
        MotionEvent ev = MotionEvent.obtain(e.getDownTime(), e.getEventTime(), e.getAction(), n, pp, pc,
                e.getMetaState(), e.getButtonState(), 1f, 1f, e.getDeviceId(), e.getEdgeFlags(),
                InputDevice.SOURCE_TOUCHSCREEN, e.getFlags());
        inj.sendOwned(ev, displayId);
    }

    private void switchMode(int d) {
        calibMode = (calibMode + 3 + d) % 3;
        renderer.setMode(calibMode);
    }

    private void adjust(int dir) {
        if (calibMode == 1) {
            int p = Math.max(0, Math.min(100, Prefs.geti(this, "gx", 50) + dir));
            Prefs.puti(this, "gx", p);
            renderer.setOffset(Prefs.gx(this), Prefs.gy(this));
        } else if (calibMode == 2) {
            int p = Math.max(0, Math.min(100, Prefs.geti(this, "gy", 50) + dir));
            Prefs.puti(this, "gy", p);
            renderer.setOffset(Prefs.gx(this), Prefs.gy(this));
        } else if (qrProf != null) {
            float v = qrProf[1] + dir * 0.0005f;
            v = Math.max(0.04f, Math.min(0.09f, v));
            qrProf[1] = v;
            Prefs.putf(this, "qr_ipd", v);
        } else {
            int p = Math.max(0, Math.min(100, Prefs.geti(this, "ipd2", 64) - dir));
            Prefs.puti(this, "ipd2", p);
            renderer.setIpd((p - 50) / 200f);
        }
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent e) {
        if (calib) {
            float hat = e.getAxisValue(MotionEvent.AXIS_HAT_X);
            if (hat > 0.5f && lastHat <= 0.5f) adjust(1);
            if (hat < -0.5f && lastHat >= -0.5f) adjust(-1);
            lastHat = hat;
            float hy = e.getAxisValue(MotionEvent.AXIS_HAT_Y);
            if (hy < -0.5f && lastHatY >= -0.5f) switchMode(1);
            if (hy > 0.5f && lastHatY <= 0.5f) switchMode(-1);
            lastHatY = hy;
            return true;
        }
        boolean joy = (e.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
        if (joy && renderer != null) renderer.setHasGamepad(true);
        if (joy && vrGestureOverlay != null && vrGestureOverlay.isMenuOpen()) {
            float sx = e.getAxisValue(MotionEvent.AXIS_X);
            float hx = e.getAxisValue(MotionEvent.AXIS_HAT_X);
            vrGestureOverlay.handleStickAxis(Math.abs(hx) > 0.5f ? hx : sx);
            return true;
        }

        // В режиме окна + указка геймпада: стик двигает лазер, R2 — щипок, L2 — модификатор переноса, D-pad — размер/дистанция
        if (joy && Prefs.isWindowMode(displayMode) && windowState != null && windowState.isPadPointerMode()) {
            float rx = e.getAxisValue(MotionEvent.AXIS_Z);
            float ry = e.getAxisValue(MotionEvent.AXIS_RZ);
            if (Math.abs(rx) < 0.14f && Math.abs(ry) < 0.14f) {
                float ax = e.getAxisValue(MotionEvent.AXIS_RX);
                float ay = e.getAxisValue(MotionEvent.AXIS_RY);
                if (Math.abs(ax) > 0.14f || Math.abs(ay) > 0.14f) { rx = ax; ry = ay; }
                else {
                    rx = e.getAxisValue(MotionEvent.AXIS_X);
                    ry = e.getAxisValue(MotionEvent.AXIS_Y);
                }
            }
            windowState.setPadStick(rx, ry);
            if (shellWorkspace != null) shellWorkspace.setPadStick(rx, ry);

            float rTrig = Math.max(e.getAxisValue(MotionEvent.AXIS_RTRIGGER), e.getAxisValue(MotionEvent.AXIS_GAS));
            float lTrig = Math.max(e.getAxisValue(MotionEvent.AXIS_LTRIGGER), e.getAxisValue(MotionEvent.AXIS_BRAKE));
            boolean rDown = rTrig > 0.45f;
            windowState.setPadPinchTrigger(rDown);
            if (shellWorkspace != null) shellWorkspace.setPadPinchTrigger(rDown);
            padL2Down = lTrig > 0.45f;
            boolean mod = btnL1 || padL2Down;
            windowState.setPadModifier(mod);
            if (shellWorkspace != null) shellWorkspace.setPadModifier(mod);

            float hx = e.getAxisValue(MotionEvent.AXIS_HAT_X);
            if (hx > 0.5f && padLastHatX <= 0.5f) {
                if (Prefs.isShellMode(displayMode) && shellWorkspace != null) shellWorkspace.stepFocusedSize(+0.18f);
                else windowState.stepSize(+0.18f);
            }
            if (hx < -0.5f && padLastHatX >= -0.5f) {
                if (Prefs.isShellMode(displayMode) && shellWorkspace != null) shellWorkspace.stepFocusedSize(-0.18f);
                else windowState.stepSize(-0.18f);
            }
            padLastHatX = hx;

            float hy = e.getAxisValue(MotionEvent.AXIS_HAT_Y);
            if (hy < -0.5f && padLastHatY >= -0.5f) {
                if (Prefs.isShellMode(displayMode) && shellWorkspace != null) shellWorkspace.stepFocusedDist(-0.18f);
                else windowState.stepDist(-0.18f);
            }
            if (hy > 0.5f && padLastHatY <= 0.5f) {
                if (Prefs.isShellMode(displayMode) && shellWorkspace != null) shellWorkspace.stepFocusedDist(+0.18f);
                else windowState.stepDist(+0.18f);
            }
            padLastHatY = hy;
            return true;
        }

        int targetDisp = (Prefs.isShellMode(displayMode) && shellWorkspace != null)
                ? shellWorkspace.getFocusedDisplayId() : displayId;
        if (inj != null && targetDisp >= 0) {
            if (mixer != null && displayMode == Prefs.MODE_VR && mixer.accept(e)) return true;
            inj.motion(e, targetDisp);
            return true;
        }
        return super.dispatchGenericMotionEvent(e);
    }

    @Override protected void onStart() {
        super.onStart();
        if (gl != null && !glRunning) {
            gl.onResume();
            glRunning = true;
        }
        if (motionInput != null) motionInput.start();
        if (gearVr != null && ctrlAutoGearVr && !calib
                && (displayMode == Prefs.MODE_VR || Prefs.isWindowMode(displayMode))
                && GearVrController.hasPermissions(this) && GearVrController.isBluetoothEnabled(this)) {
            gearVr.startConnect(false);
        }
        if (daydream != null && ctrlAutoDaydream && !calib
                && (displayMode == Prefs.MODE_VR || Prefs.isWindowMode(displayMode))
                && GearVrController.hasPermissions(this) && GearVrController.isBluetoothEnabled(this)) {
            daydream.startConnect(false);
        }
        if (renderer != null) renderer.setHasGamepad(detectGamepadConnected());
        applyModeSubsystems();
        uiH.removeCallbacks(ctrlPollTask);
        if (!calib) uiH.post(ctrlPollTask);
    }

    @Override protected void onResume() {
        super.onResume();
        activityResumed = true;
        if (gearVr != null) gearVr.reloadCalibration();
        if (daydream != null) daydream.reloadCalibration();
        if (motionInput != null) motionInput.reloadCalibration();
        if (shellWorkspace != null) shellWorkspace.launcher.loadAppsAsync();
        if (gl != null && !glRunning) {
            gl.onResume();
            glRunning = true;
        }
        if (renderer != null) renderer.setHasGamepad(detectGamepadConnected());
        applyModeSubsystems();
        if (screenRecorder != null && screenRecorder.isRecording()) {
            uiH.removeCallbacks(recTimerTick);
            uiH.postDelayed(recTimerTick, 500);
        }
    }

    @Override protected void onPause() {
        activityResumed = false;
        // НЕ останавливаем GL, трекер головы и камеру в onPause():
        // на Android multi-display при запуске игры на виртуальном дисплее ViewerActivity получает onPause(),
        // оставаясь полностью видимой на экране — остановка здесь замораживала VR-окно!
        if (windowState != null) windowState.cancelTransientInputs();
        if (shellWorkspace != null) shellWorkspace.cancelTransientInputs();
        if (!calib && !isFinishing() && displayId > 0
                && SystemClock.uptimeMillis() - launchStartedMs < 9500L) {
            final String p = pkg != null ? pkg.replaceAll("[^A-Za-z0-9._]", "") : "";
            final int id = displayId;
            new Thread(() -> pullEscapedAppBack(p, id), "escape-pull").start();
        }
        super.onPause();
    }

    @Override protected void onStop() {
        uiH.removeCallbacksAndMessages(null);
        if (windowState != null) windowState.cancelTransientInputs();
        if (shellWorkspace != null) shellWorkspace.cancelTransientInputs();
        if (mixer != null) mixer.stop();
        if (gvrGame != null) gvrGame.releaseAll();
        if (motionInput != null) motionInput.stop();
        if (headTracker != null) headTracker.stop();
        if (cameraBridge != null) cameraBridge.stop();
        if (gl != null && glRunning) {
            gl.onPause();
            glRunning = false;
        }
        super.onStop();
    }

    @Override protected void onDestroy() {
        activityDestroyed = true;
        uiH.removeCallbacksAndMessages(null);
        if (screenRecorder != null) { screenRecorder.releaseSync(); screenRecorder = null; }
        if (shellWorkspace != null) {
            for (ShellWindow sw : shellWorkspace.appWindows) {
                if (sw.vd != null) { sw.vd.release(); sw.vd = null; }
            }
            shellWorkspace.release();
            shellWorkspace = null;
        }
        if (vd != null) { vd.release(); vd = null; }
        if (cameraBridge != null) cameraBridge.release();
        if (handTracker != null) handTracker.release();
        if (gvrGame != null) { gvrGame.releaseAll(); gvrGame = null; }
        if (gearVr != null) { gearVr.release(); gearVr = null; }
        if (daydream != null) { daydream.release(); daydream = null; }
        if (motionInput != null) { motionInput.stop(); motionInput = null; }
        if (headTracker != null) headTracker.release();
        if (renderer != null) renderer.release();
        if (mixer != null) mixer.release();
        if (inj != null) inj.close();
        super.onDestroy();
    }
}
