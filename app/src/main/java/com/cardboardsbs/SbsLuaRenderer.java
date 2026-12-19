package com.cardboardsbs;

import android.content.Context;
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
import android.opengl.GLUtils;
import android.opengl.Matrix;
import android.os.SystemClock;
import android.util.Size;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/**
 * Стерео OpenGL ES 2.0 рендерер для Lua .sbs приложений:
 * - Режим "window": плавающее 3D-окно с Lua 2D-холстом в Белой комнате или MR (с перемещением, размером, руками и 3D-контроллером).
 * - Режим "vr" / "mr": нативный 3D-мир Lua (освещённые кубы, сферы, плоскости, линии, 3D-HUD) поверх MR-камеры или VR-неба,
 *   с 6DOF головой, руками MediaPipe, 3D-моделями Gear VR / Joy-Con, искажением линз Cardboard и записью экрана.
 */
final class SbsLuaRenderer implements GLSurfaceView.Renderer, SurfaceTexture.OnFrameAvailableListener {

    interface CameraCallback {
        void onCameraSurfaceReady(Surface s);
    }

    private static final String VS_WARP =
            "attribute vec2 aPos;\n" +
            "varying vec2 vUV;\n" +
            "void main(){ vUV = aPos * 0.5 + 0.5; gl_Position = vec4(aPos, 0.0, 1.0); }\n";

    private static final String FS_WARP_2D =
            "precision highp float;\n" +
            "varying vec2 vUV;\n" +
            "uniform sampler2D uTex;\n" +
            "uniform vec2 uEyeSize, uCenter, uPxToTan, uEyeTan;\n" +
            "uniform float uK1, uK2;\n" +
            "void main(){\n" +
            "  vec2 p = (vUV * uEyeSize - uCenter) * uPxToTan;\n" +
            "  float r2 = dot(p, p);\n" +
            "  float f = 1.0 + uK1 * r2 + uK2 * r2 * r2;\n" +
            "  vec2 q = p * f;\n" +
            "  vec2 uv = vec2(q.x / uEyeTan.x, q.y / uEyeTan.y) * 0.5 + 0.5;\n" +
            "  if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) { gl_FragColor = vec4(0.0,0.0,0.0,1.0); return; }\n" +
            "  gl_FragColor = texture2D(uTex, uv);\n" +
            "}\n";

    private static final String LIT_VS =
            "attribute vec3 aPos;\n" +
            "attribute vec3 aNorm;\n" +
            "uniform mat4 uMVP;\n" +
            "uniform mat4 uModel;\n" +
            "varying vec3 vNorm;\n" +
            "void main(){\n" +
            "  vNorm = normalize(mat3(uModel) * aNorm);\n" +
            "  gl_Position = uMVP * vec4(aPos, 1.0);\n" +
            "}\n";

    private static final String LIT_FS =
            "precision mediump float;\n" +
            "varying vec3 vNorm;\n" +
            "uniform vec4 uColor;\n" +
            "void main(){\n" +
            "  vec3 n = normalize(vNorm);\n" +
            "  vec3 l1 = normalize(vec3(0.45, 0.82, 0.50));\n" +
            "  vec3 l2 = normalize(vec3(-0.55, 0.25, -0.60));\n" +
            "  float d1 = max(dot(n, l1), 0.0);\n" +
            "  float d2 = max(dot(n, l2), 0.0);\n" +
            "  float hemi = n.y * 0.5 + 0.5;\n" +
            "  float light = mix(0.28, 0.50, hemi) + 0.65 * d1 + 0.24 * d2;\n" +
            "  gl_FragColor = vec4(uColor.rgb * light, uColor.a);\n" +
            "}\n";

    private static final String CAM_VS =
            "attribute vec3 aPos;\n" +
            "attribute vec2 aUV;\n" +
            "uniform mat4 uMVP;\n" +
            "varying vec2 vUV;\n" +
            "void main(){ vUV = aUV; gl_Position = uMVP * vec4(aPos, 1.0); }\n";

    private static final String CAM_FS =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision highp float;\n" +
            "varying vec2 vUV;\n" +
            "uniform samplerExternalOES uTex;\n" +
            "uniform mat4 uTexMat;\n" +
            "uniform int uRot;\n" +
            "void main(){\n" +
            "  vec2 u = vUV; vec2 r;\n" +
            "  if (uRot == 180) r = vec2(1.0 - u.x, 1.0 - u.y);\n" +
            "  else if (uRot == 90) r = vec2(1.0 - u.y, u.x);\n" +
            "  else if (uRot == 270) r = vec2(u.y, 1.0 - u.x);\n" +
            "  else r = u;\n" +
            "  gl_FragColor = texture2D(uTex, (uTexMat * vec4(r, 0.0, 1.0)).xy);\n" +
            "}\n";

    private static final String TEX2D_FS =
            "precision highp float;\n" +
            "varying vec2 vUV;\n" +
            "uniform sampler2D uTex;\n" +
            "void main(){\n" +
            "  vec4 c = texture2D(uTex, vec2(vUV.x, 1.0 - vUV.y));\n" +
            "  if (c.a < 0.02) discard;\n" +
            "  gl_FragColor = c;\n" +
            "}\n";

    private static final String FLAT_VS =
            "attribute vec3 aPos;\n" +
            "uniform mat4 uMVP;\n" +
            "uniform float uPointSize;\n" +
            "void main(){ gl_Position = uMVP * vec4(aPos, 1.0); gl_PointSize = uPointSize; }\n";

    private static final String FLAT_FS =
            "precision mediump float;\n" +
            "uniform vec4 uColor;\n" +
            "uniform float uRoundPoint;\n" +
            "void main(){\n" +
            "  if (uRoundPoint > 0.5) {\n" +
            "    float r = length(gl_PointCoord - 0.5);\n" +
            "    if (r > 0.5) discard;\n" +
            "    gl_FragColor = vec4(uColor.rgb, uColor.a * smoothstep(0.5, 0.25, r));\n" +
            "    return;\n" +
            "  }\n" +
            "  gl_FragColor = uColor;\n" +
            "}\n";

    private final Context ctx;
    private final SbsPackage pkg;
    private final SbsLuaRuntime lua;
    private final CameraCallback camCb;

    private final float ipd, k1, k2, xdpi, ydpi, fix;
    private final float[] qr;
    private volatile boolean isMr;
    private volatile boolean monoPreview;
    private volatile boolean winHands;
    private volatile boolean vrGesturesEnabled = true;
    private volatile boolean hasGamepad;
    private volatile float camZoom = 1.0f;
    private volatile boolean recSingleEye = true;

    private final GlCameraGrabber grabber = new GlCameraGrabber();
    private volatile GlCameraGrabber.FrameSink frameSink;
    private volatile SpatialHeadTracker headTracker;
    private volatile HandTracker handTracker;
    private volatile CameraBridge cameraBridge;
    private volatile SpatialWindowState windowState;
    private volatile GlScreenRecorder screenRecorder;

    // 3D-контроллер для VR/MR Lua-сцен (когда mode != window)
    private volatile int ctrlVisType = SpatialWindowState.CTRL_VISUAL_NONE;
    private volatile boolean ctrlUseImu = false;
    private volatile float ctrlYaw, ctrlPitch, ctrlRoll;
    private volatile boolean ctrlPressed, ctrlLeftHand;
    private boolean prevRayPressed = false;

    private int vw = 1, vh = 1;
    private int fbo = 0, fboTex = 0, fboDepth = 0, fboW = 0, fboH = 0;

    private int pWarp, pLit, pCam, pTex2d, pFlat;
    private int luaCanvasTex = 0, hudTex = 0;
    private String lastHudKey = "";
    private ControllerMesh gearvrMesh, daydreamMesh, joyconMesh;

    private int camTex = 0;
    private SurfaceTexture camSt;
    private Surface camSurface;
    private final float[] camTexMat = new float[16];
    private final Object camLock = new Object();
    private boolean newCamFrame = false;
    private volatile boolean camHasFrame = false;

    private FloatBuffer quad2d, quad3dPos, quad3dUv, dynLines;
    private FloatBuffer boxBuf, sphereBuf, planeBuf;
    private ShortBuffer sphereIdx;
    private int sphereIdxCount = 0;

    private final float[] viewMat = new float[16];
    private final float[] projMat = new float[16];
    private final float[] vpMat = new float[16];
    private final float[] modelMat = new float[16];
    private final float[] mvpMat = new float[16];
    private final float[] ctrlMat = new float[16];
    private final float[] camToRoom = new float[9];
    private final float[] headPos = new float[3];
    private final float[] lineScratch = new float[256 * 3];

    private HandTracker.Snapshot frameHandSnap;
    private float visCamTanX = 1.25f, visCamTanY = 0.94f;
    private long lastFrameMs = 0L;

    SbsLuaRenderer(Context ctx, SbsPackage pkg, SbsLuaRuntime lua,
                   float ipd, float k1, float k2, float[] qr, float xdpi, float ydpi, float fix,
                   boolean startMr, CameraCallback camCb) {
        this.ctx = ctx.getApplicationContext();
        this.pkg = pkg;
        this.lua = lua;
        this.ipd = ipd; this.k1 = k1; this.k2 = k2;
        this.qr = qr; this.xdpi = xdpi; this.ydpi = ydpi; this.fix = fix;
        this.isMr = startMr;
        this.camCb = camCb;
        Matrix.setIdentityM(camTexMat, 0);
        Matrix.setIdentityM(ctrlMat, 0);
    }

    void bind(SpatialHeadTracker head, HandTracker hands, CameraBridge cam,
              SpatialWindowState win, GlCameraGrabber.FrameSink sink,
              GlScreenRecorder rec, boolean singleEyeRec) {
        this.headTracker = head;
        this.handTracker = hands;
        this.cameraBridge = cam;
        this.windowState = win;
        this.frameSink = sink;
        this.screenRecorder = rec;
        this.recSingleEye = singleEyeRec;
    }

    void setMr(boolean on) { isMr = on; }
    boolean isMr() { return isMr; }
    void setMonoPreview(boolean on) { monoPreview = on; }
    void setWinHands(boolean on) { winHands = on; }
    void setVrGesturesEnabled(boolean on) { vrGesturesEnabled = on; }
    void setHasGamepad(boolean on) { hasGamepad = on; }
    void setCamZoom(float z) { camZoom = z; }
    void setControllerLeftHand(boolean left) { ctrlLeftHand = left; }

    void setControllerState(int visType, boolean useImu, float yaw, float pitch, float roll, boolean pressed) {
        ctrlVisType = visType;
        ctrlUseImu = useImu;
        ctrlYaw = yaw; ctrlPitch = pitch; ctrlRoll = roll;
        ctrlPressed = pressed;
    }

    @Override public void onFrameAvailable(SurfaceTexture st) {
        synchronized (camLock) { newCamFrame = true; }
    }

    @Override public void onSurfaceCreated(GL10 unused, EGLConfig config) {
        pWarp  = link(VS_WARP, FS_WARP_2D);
        pLit   = link(LIT_VS, LIT_FS);
        pCam   = link(CAM_VS, CAM_FS);
        pTex2d = link(CAM_VS, TEX2D_FS);
        pFlat  = link(FLAT_VS, FLAT_FS);

        quad2d    = allocFloats(new float[]{-1, -1,  1, -1, -1, 1,  1, 1});
        quad3dPos = ByteBuffer.allocateDirect(4 * 3 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        quad3dUv  = allocFloats(new float[]{0, 0, 1, 0, 0, 1, 1, 1});
        dynLines  = ByteBuffer.allocateDirect(lineScratch.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();

        buildBoxGeometry();
        buildSphereGeometry(12, 16);
        buildPlaneGeometry();

        int[] tex = new int[3];
        GLES20.glGenTextures(3, tex, 0);
        camTex = tex[0];
        luaCanvasTex = tex[1];
        hudTex = tex[2];

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        for (int i = 1; i <= 2; i++) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[i]);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        }

        camSt = new SurfaceTexture(camTex);
        CameraBridge cam = cameraBridge;
        Size ps = cam != null ? cam.getPreviewSize() : new Size(960, 720);
        camSt.setDefaultBufferSize(ps.getWidth(), ps.getHeight());
        if (cam != null) {
            cam.setSizeListener(sz -> {
                synchronized (camLock) {
                    if (camSt != null && sz != null) {
                        try { camSt.setDefaultBufferSize(sz.getWidth(), sz.getHeight()); } catch (Throwable ignored) { }
                    }
                }
            });
        }
        camSt.setOnFrameAvailableListener(this);
        camSurface = new Surface(camSt);

        ControllerMesh.initProgram();
        gearvrMesh = ControllerMesh.load(ctx, "gearvr.c3m", "gearvr.jpg");
        daydreamMesh = ControllerMesh.load(ctx, "daydream.c3m", "daydream.jpg");
        joyconMesh = ControllerMesh.load(ctx, "joycon.c3m", "joycon.jpg");
        grabber.initGl();

        if (camCb != null) camCb.onCameraSurfaceReady(camSurface);
    }

    @Override public void onSurfaceChanged(GL10 unused, int width, int height) {
        vw = Math.max(1, width);
        vh = Math.max(1, height);
    }

    @Override public void onDrawFrame(GL10 unused) {
        if (headTracker != null) headTracker.ensureAlive();
        boolean gotNewCam = false;
        synchronized (camLock) {
            if (newCamFrame && camSt != null) {
                camSt.updateTexImage();
                camSt.getTransformMatrix(camTexMat);
                newCamFrame = false;
                camHasFrame = true;
                gotNewCam = true;
            }
        }

        CameraBridge cam = cameraBridge;
        int camRot = cam != null ? cam.getRotationDeg() : 0;
        float camAspect = cam != null ? cam.getCameraAspect() : (4f / 3f);
        boolean camReady = camHasFrame && cam != null && cam.hasCamera();
        boolean needReadback = winHands || vrGesturesEnabled || (headTracker != null && headTracker.isSixDofEnabled());
        if (needReadback && gotNewCam && camReady && frameSink != null) {
            grabber.grabIfReady(camTex, camTexMat, camRot, camAspect, frameSink);
        }

        long now = SystemClock.uptimeMillis();
        float dt = lastFrameMs == 0L ? 0.016f : Math.max(0.004f, Math.min(0.1f, (now - lastFrameMs) * 0.001f));
        lastFrameMs = now;

        float eyeW = monoPreview ? vw : (vw / 2f);
        float eyeH = vh;
        float[] opt = computeOptics(eyeW, eyeH);
        float ptx = opt[0], pty = opt[1], cy = opt[2], cxL = opt[3], cxR = opt[4], base = opt[5];
        float eyeTanY = monoPreview ? 0.62f : Math.max(0.75f, Math.min(1.65f, base * 1.15f));
        float eyeTanX = eyeTanY * (eyeW / Math.max(1f, eyeH));
        float halfIpdM = (qr != null ? qr[1] : 0.062f) * 0.5f;

        updateFrameAndLua(dt, eyeTanX, eyeTanY, camAspect, camRot);

        if (monoPreview) {
            renderEye(false, 0, 0, vw, vh, 0f, eyeTanX, eyeTanY, camReady, camRot);
            recordIfNeeded(camReady, camRot, true, 0f, eyeTanX, eyeTanY);
            return;
        }

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glViewport(0, 0, vw, vh);
        GLES20.glClearColor(0, 0, 0, 1);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

        int fboSizeW = Math.min(960, Math.max(360, (int) eyeW));
        int fboSizeH = Math.min(960, Math.max(360, (int) eyeH));

        renderEye(true, 0, 0, fboSizeW, fboSizeH, -halfIpdM, eyeTanX, eyeTanY, camReady, camRot);
        warpFboToEye(0, (int) eyeW, eyeW, eyeH, cxL, cy, ptx, pty, eyeTanX, eyeTanY);

        renderEye(true, 0, 0, fboSizeW, fboSizeH, +halfIpdM, eyeTanX, eyeTanY, camReady, camRot);
        warpFboToEye(vw - (int) eyeW, (int) eyeW, eyeW, eyeH, cxR, cy, ptx, pty, eyeTanX, eyeTanY);

        recordIfNeeded(camReady, camRot, recSingleEye, halfIpdM, eyeTanX, eyeTanY);
    }

    private void updateFrameAndLua(float dt, float eyeTanX, float eyeTanY, float camAspect, int camRotDeg) {
        if (headTracker != null) {
            headTracker.getCameraToRoom(camToRoom);
            headTracker.getHeadPos(headPos);
        } else {
            camToRoom[0]=1; camToRoom[1]=0; camToRoom[2]=0;
            camToRoom[3]=0; camToRoom[4]=1; camToRoom[5]=0;
            camToRoom[6]=0; camToRoom[7]=0; camToRoom[8]=1;
            headPos[0] = headPos[1] = headPos[2] = 0f;
        }

        boolean swap = (camRotDeg == 90 || camRotDeg == 270);
        float cAsp = Math.max(0.45f, Math.min(2.4f, camAspect));
        float effAsp = swap ? (1f / cAsp) : cAsp;
        float coverHy = Math.max(eyeTanY, eyeTanX / effAsp) * Math.max(1f, camZoom) * 1.02f;
        visCamTanX = coverHy * effAsp;
        visCamTanY = coverHy;

        frameHandSnap = (handTracker != null && winHands) ? handTracker.sampleInterpolated() : null;

        // Заполняем InputState для Lua
        SbsLuaRuntime.InputState in = lua.input;
        in.headX = headPos[0]; in.headY = headPos[1]; in.headZ = headPos[2];
        in.headYaw = (float) Math.atan2(-camToRoom[2], camToRoom[8]);
        in.headPitch = (float) Math.asin(Math.max(-0.98f, Math.min(0.98f, -camToRoom[5])));
        in.headRoll = (float) Math.atan2(camToRoom[3], camToRoom[4]);

        for (int i = 0; i < 2; i++) {
            HandTracker.HandData hd = frameHandSnap != null ? frameHandSnap.hands[i] : null;
            in.handVis[i] = hd != null && hd.visible;
            if (in.handVis[i]) {
                in.handX[i] = hd.aimX; in.handY[i] = hd.aimY;
                in.handPinch[i] = hd.pinching || hd.fingerPressed; in.handPalm[i] = hd.palmScale;
            } else {
                in.handPinch[i] = false;
            }
        }

        if (pkg.isWindowMode() && windowState != null) {
            windowState.update(camToRoom, headPos, frameHandSnap, winHands, hasGamepad, visCamTanX, visCamTanY);
        }

        // Вычисляем активный 3D-луч (приоритет: 3D-контроллер > рука > взгляд головы)
        float rayOx = headPos[0], rayOy = headPos[1], rayOz = headPos[2];
        float rayDx = -camToRoom[2], rayDy = -camToRoom[5], rayDz = -camToRoom[8];
        boolean pressed = ctrlPressed;
        String src = "gaze";

        if (ctrlUseImu || ctrlVisType != SpatialWindowState.CTRL_VISUAL_NONE) {
            float hs = ctrlLeftHand ? -1f : 1f;
            float ox = hs * 0.16f, oy = -0.17f, oz = -0.25f;
            float px0 = headPos[0] + camToRoom[0] * ox + camToRoom[1] * oy + camToRoom[2] * oz;
            float py0 = headPos[1] + camToRoom[3] * ox + camToRoom[4] * oy + camToRoom[5] * oz;
            float pz0 = headPos[2] + camToRoom[6] * ox + camToRoom[7] * oy + camToRoom[8] * oz;
            Matrix.setIdentityM(ctrlMat, 0);
            Matrix.translateM(ctrlMat, 0, px0, py0, pz0);
            if (ctrlUseImu) {
                Matrix.rotateM(ctrlMat, 0, (float) Math.toDegrees(ctrlYaw), 0f, 1f, 0f);
                Matrix.rotateM(ctrlMat, 0, (float) Math.toDegrees(ctrlPitch), 1f, 0f, 0f);
                Matrix.rotateM(ctrlMat, 0, (float) Math.toDegrees(ctrlRoll), 0f, 0f, 1f);
            } else {
                float[] cam4 = {
                        camToRoom[0], camToRoom[3], camToRoom[6], 0f,
                        camToRoom[1], camToRoom[4], camToRoom[7], 0f,
                        camToRoom[2], camToRoom[5], camToRoom[8], 0f,
                        0f, 0f, 0f, 1f
                };
                float[] tmp = new float[16];
                Matrix.multiplyMM(tmp, 0, ctrlMat, 0, cam4, 0);
                System.arraycopy(tmp, 0, ctrlMat, 0, 16);
            }
            rayDx = -ctrlMat[8]; rayDy = -ctrlMat[9]; rayDz = -ctrlMat[10];
            float inv = 1f / Math.max(1e-6f, (float) Math.sqrt(rayDx * rayDx + rayDy * rayDy + rayDz * rayDz));
            rayDx *= inv; rayDy *= inv; rayDz *= inv;
            rayOx = px0 + rayDx * 0.073f; rayOy = py0 + rayDy * 0.073f; rayOz = pz0 + rayDz * 0.073f;
            src = "controller";
        } else if (in.handVis[0] || in.handVis[1]) {
            int hi = in.handVis[0] ? 0 : 1;
            float cx = (in.handX[hi] - 0.5f) * 2f * visCamTanX;
            float cy = (0.5f - in.handY[hi]) * 2f * visCamTanY;
            float cz = -1f;
            float inv = 1f / (float) Math.sqrt(cx * cx + cy * cy + cz * cz);
            cx *= inv; cy *= inv; cz *= inv;
            rayDx = camToRoom[0] * cx + camToRoom[1] * cy + camToRoom[2] * cz;
            rayDy = camToRoom[3] * cx + camToRoom[4] * cy + camToRoom[5] * cz;
            rayDz = camToRoom[6] * cx + camToRoom[7] * cy + camToRoom[8] * cz;
            pressed = in.handPinch[hi] || ctrlPressed;
            src = "hand";
        }

        in.rayOx = rayOx; in.rayOy = rayOy; in.rayOz = rayOz;
        in.rayDx = rayDx; in.rayDy = rayDy; in.rayDz = rayDz;
        in.rayPressed = pressed;
        in.rayJustPressed = pressed && !prevRayPressed;
        in.raySource = src;
        prevRayPressed = pressed;

        // Шаг Lua-скрипта!
        lua.stepFrame(dt);

        if (pkg.isWindowMode()) {
            Bitmap b = lua.getCanvasBitmap();
            if (b != null && !b.isRecycled() && luaCanvasTex != 0) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, luaCanvasTex);
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, b, 0);
            }
        } else {
            updateHudTextureIfNeeded(lua.hudText, lua.hudColor);
        }
    }

    private void renderEye(boolean toFbo, int vpX, int vpY, int vpW, int vpH,
                           float eyeOffsetX, float eyeTanX, float eyeTanY,
                           boolean camReady, int camRotDeg) {
        if (toFbo) {
            ensureFbo(vpW, vpH);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
            GLES20.glViewport(0, 0, fboW, fboH);
        } else {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            GLES20.glViewport(vpX, vpY, vpW, vpH);
        }

        if (isMr) {
            GLES20.glClearColor(0.04f, 0.05f, 0.07f, 1f);
        } else if (pkg.isWindowMode()) {
            GLES20.glClearColor(0.88f, 0.90f, 0.93f, 1f);
        } else {
            GLES20.glClearColor(lua.skyR, lua.skyG, lua.skyB, 1f);
        }
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);

        float near = 0.06f, far = 40f;
        Matrix.frustumM(projMat, 0, -eyeTanX * near, eyeTanX * near, -eyeTanY * near, eyeTanY * near, near, far);
        if (headTracker != null) headTracker.getViewMatrix(viewMat, eyeOffsetX);
        else {
            Matrix.setIdentityM(viewMat, 0);
            viewMat[12] = -eyeOffsetX;
        }
        Matrix.multiplyMM(vpMat, 0, projMat, 0, viewMat, 0);

        if (isMr && camReady) {
            GLES20.glDisable(GLES20.GL_DEPTH_TEST);
            drawCameraBg(camRotDeg, eyeOffsetX);
        }

        GLES20.glEnable(GLES20.GL_DEPTH_TEST);
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);

        if (pkg.isWindowMode() && windowState != null) {
            drawLuaFloatingWindow();
        } else {
            drawLua3dScene();
            if (ctrlVisType != SpatialWindowState.CTRL_VISUAL_NONE) {
                ControllerMesh m = ctrlVisType == SpatialWindowState.CTRL_VISUAL_JOYCON ? joyconMesh : (ctrlVisType == SpatialWindowState.CTRL_VISUAL_DAYDREAM ? daydreamMesh : gearvrMesh);
                if (m != null && m.isReady()) {
                    m.draw(vpMat, ctrlMat, headPos, 0.20f, 0.90f, 0.70f, ctrlPressed ? 1.0f : 0.25f);
                }
            }
            drawActiveRay3D();
            drawHudOverlay();
        }

        if (winHands && frameHandSnap != null) {
            GLES20.glDisable(GLES20.GL_DEPTH_TEST);
            drawHands3D(frameHandSnap);
        }

        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        if (toFbo) GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
    }

    private void drawCameraBg(int camRotDeg, float eyeOffsetX) {
        GLES20.glUseProgram(pCam);
        float d = 4.0f, hx = visCamTanX * d, hy = visCamTanY * d, sx = -eyeOffsetX * 0.25f;
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pCam, "uMVP"), 1, false, projMat, 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pCam, "uTexMat"), 1, false, camTexMat, 0);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(pCam, "uRot"), camRotDeg);
        drawTexQuad(pCam, -hx + sx, -hy, hx + sx, hy, -d);
    }

    private void drawLuaFloatingWindow() {
        SpatialWindowState win = windowState;
        Matrix.multiplyMM(mvpMat, 0, vpMat, 0, win.modelMat, 0);
        float hw = win.halfW(), hh = win.halfH();

        GLES20.glUseProgram(pTex2d);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pTex2d, "uMVP"), 1, false, mvpMat, 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, luaCanvasTex);
        drawTexQuad(pTex2d, -hw, -hh, +hw, +hh, 0.0f);

        // Полоска переноса снизу и точка курсора
        GLES20.glUseProgram(pFlat);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pFlat, "uMVP"), 1, false, mvpMat, 0);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pFlat, "uRoundPoint"), 0f);
        int uCol = GLES20.glGetUniformLocation(pFlat, "uColor");
        int aPos = GLES20.glGetAttribLocation(pFlat, "aPos");
        GLES20.glEnableVertexAttribArray(aPos);

        float bw = win.moveBarHalfW();
        float[] bar = {-bw, -hh - 0.085f, 0.004f, +bw, -hh - 0.085f, 0.004f};
        dynLines.clear(); dynLines.put(bar).position(0);
        GLES20.glLineWidth(win.moveBarHovered ? 14f : 9f);
        GLES20.glUniform4f(uCol, win.moveBarHovered ? 0.16f : 0.90f, win.moveBarHovered ? 0.92f : 0.95f, 1f, 0.9f);
        GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, dynLines);
        GLES20.glDrawArrays(GLES20.GL_LINES, 0, 2);

        for (int i = 0; i < 3; i++) {
            if (!win.cursorHit[i]) continue;
            float[] pt = {win.cursorLocalX[i], win.cursorLocalY[i], 0.008f};
            dynLines.clear(); dynLines.put(pt).position(0);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(pFlat, "uRoundPoint"), 1f);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(pFlat, "uPointSize"), win.cursorPinch[i] ? 28f : 20f);
            GLES20.glUniform4f(uCol, win.cursorPinch[i] ? 0.16f : 0.30f, 0.96f, win.cursorPinch[i] ? 0.55f : 1.0f, 0.96f);
            GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, dynLines);
            GLES20.glDrawArrays(GLES20.GL_POINTS, 0, 1);
        }

        if (win.ctrlModelVisible) {
            ControllerMesh m = win.ctrlVisualType == SpatialWindowState.CTRL_VISUAL_JOYCON ? joyconMesh : (win.ctrlVisualType == SpatialWindowState.CTRL_VISUAL_DAYDREAM ? daydreamMesh : gearvrMesh);
            if (m != null && m.isReady()) {
                m.draw(vpMat, win.ctrlModelMat, headPos, 0.25f, 0.90f, 0.75f,
                        win.cursorPinch[SpatialWindowState.SLOT_PAD] ? 1f : 0.25f);
            }
        }
        if (win.padRayVisible) {
            int s = SpatialWindowState.SLOT_PAD;
            boolean hit = win.cursorHit[s];
            float ex = hit ? win.cursorWorld[s * 3] : win.ctrlMissEnd[0];
            float ey = hit ? win.cursorWorld[s * 3 + 1] : win.ctrlMissEnd[1];
            float ez = hit ? win.cursorWorld[s * 3 + 2] : win.ctrlMissEnd[2];
            drawLineWorld(win.padRayOrigin[0], win.padRayOrigin[1], win.padRayOrigin[2], ex, ey, ez,
                    win.cursorPinch[s] ? 0.16f : 0.35f, 0.92f, 1.0f, 0.85f, win.cursorPinch[s] ? 5.5f : 3.2f);
        }
    }

    private void drawLua3dScene() {
        int uMvp = GLES20.glGetUniformLocation(pLit, "uMVP");
        int uMod = GLES20.glGetUniformLocation(pLit, "uModel");
        int uCol = GLES20.glGetUniformLocation(pLit, "uColor");
        int aPos = GLES20.glGetAttribLocation(pLit, "aPos");
        int aNrm = GLES20.glGetAttribLocation(pLit, "aNorm");

        int n = lua.cmd3dCount;
        for (int i = 0; i < n; i++) {
            SbsLuaRuntime.DrawCmd3D c = lua.cmds3d[i];
            if (c.type == SbsLuaRuntime.CMD_LINE) {
                drawLineWorld(c.x, c.y, c.z, c.rx, c.ry, c.rz, c.r, c.g, c.b, c.a, c.width);
                continue;
            }
            Matrix.setIdentityM(modelMat, 0);
            Matrix.translateM(modelMat, 0, c.x, c.y, c.z);
            if (c.ry != 0f) Matrix.rotateM(modelMat, 0, c.ry, 0f, 1f, 0f);
            if (c.rx != 0f) Matrix.rotateM(modelMat, 0, c.rx, 1f, 0f, 0f);
            if (c.rz != 0f) Matrix.rotateM(modelMat, 0, c.rz, 0f, 0f, 1f);
            Matrix.scaleM(modelMat, 0, c.sx, c.sy, c.sz);
            Matrix.multiplyMM(mvpMat, 0, vpMat, 0, modelMat, 0);

            GLES20.glUseProgram(pLit);
            GLES20.glUniformMatrix4fv(uMvp, 1, false, mvpMat, 0);
            GLES20.glUniformMatrix4fv(uMod, 1, false, modelMat, 0);
            GLES20.glUniform4f(uCol, c.r, c.g, c.b, c.a);
            GLES20.glEnableVertexAttribArray(aPos);
            GLES20.glEnableVertexAttribArray(aNrm);

            if (c.type == SbsLuaRuntime.CMD_BOX) {
                boxBuf.position(0);
                GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 6 * 4, boxBuf);
                boxBuf.position(3);
                GLES20.glVertexAttribPointer(aNrm, 3, GLES20.GL_FLOAT, false, 6 * 4, boxBuf);
                GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 36);
            } else if (c.type == SbsLuaRuntime.CMD_PLANE) {
                planeBuf.position(0);
                GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 6 * 4, planeBuf);
                planeBuf.position(3);
                GLES20.glVertexAttribPointer(aNrm, 3, GLES20.GL_FLOAT, false, 6 * 4, planeBuf);
                GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 6);
            } else if (c.type == SbsLuaRuntime.CMD_SPHERE) {
                sphereBuf.position(0);
                GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 6 * 4, sphereBuf);
                sphereBuf.position(3);
                GLES20.glVertexAttribPointer(aNrm, 3, GLES20.GL_FLOAT, false, 6 * 4, sphereBuf);
                sphereIdx.position(0);
                GLES20.glDrawElements(GLES20.GL_TRIANGLES, sphereIdxCount, GLES20.GL_UNSIGNED_SHORT, sphereIdx);
            }
            GLES20.glDisableVertexAttribArray(aNrm);
        }
    }

    private void drawActiveRay3D() {
        SbsLuaRuntime.InputState in = lua.input;
        float len = 4.5f;
        float ex = in.rayOx + in.rayDx * len;
        float ey = in.rayOy + in.rayDy * len;
        float ez = in.rayOz + in.rayDz * len;
        if ("gaze".equals(in.raySource)) {
            // Маленькая точка-прицел по центру взгляда на 1.8 м
            float[] pt = {in.rayOx + in.rayDx * 1.8f, in.rayOy + in.rayDy * 1.8f, in.rayOz + in.rayDz * 1.8f};
            GLES20.glDisable(GLES20.GL_DEPTH_TEST);
            GLES20.glUseProgram(pFlat);
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pFlat, "uMVP"), 1, false, vpMat, 0);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(pFlat, "uRoundPoint"), 1f);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(pFlat, "uPointSize"), in.rayPressed ? 24f : 14f);
            GLES20.glUniform4f(GLES20.glGetUniformLocation(pFlat, "uColor"),
                    in.rayPressed ? 0.16f : 1f, 0.96f, in.rayPressed ? 0.55f : 1f, 0.90f);
            int aPos = GLES20.glGetAttribLocation(pFlat, "aPos");
            GLES20.glEnableVertexAttribArray(aPos);
            dynLines.clear(); dynLines.put(pt).position(0);
            GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, dynLines);
            GLES20.glDrawArrays(GLES20.GL_POINTS, 0, 1);
            GLES20.glEnable(GLES20.GL_DEPTH_TEST);
        } else {
            drawLineWorld(in.rayOx, in.rayOy, in.rayOz, ex, ey, ez,
                    in.rayPressed ? 0.16f : 0.25f, 0.94f, in.rayPressed ? 0.55f : 1.0f, 0.80f,
                    in.rayPressed ? 5.5f : 3.0f);
        }
    }

    private void drawHudOverlay() {
        if (lua.hudText == null || lua.hudText.isEmpty() || hudTex == 0) return;
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        GLES20.glUseProgram(pTex2d);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pTex2d, "uMVP"), 1, false, projMat, 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, hudTex);
        drawTexQuad(pTex2d, -0.58f, 0.36f, 0.58f, 0.50f, -1.2f);
        GLES20.glEnable(GLES20.GL_DEPTH_TEST);
    }

    private void updateHudTextureIfNeeded(String txt, int col) {
        String safe = txt == null ? "" : txt;
        String key = safe + "|" + col;
        if (key.equals(lastHudKey)) return;
        lastHudKey = key;
        if (safe.isEmpty() || hudTex == 0) return;
        Bitmap bmp = Bitmap.createBitmap(768, 96, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        c.drawColor(Color.TRANSPARENT);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(0xCC0D141E);
        c.drawRoundRect(new RectF(6, 6, 762, 90), 28, 28, p);
        p.setColor(col);
        p.setTextSize(34f);
        p.setTextAlign(Paint.Align.CENTER);
        p.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        c.drawText(safe, 384f, 60f, p);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, hudTex);
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0);
        bmp.recycle();
    }

    private void drawHands3D(HandTracker.Snapshot snap) {
        GLES20.glUseProgram(pFlat);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pFlat, "uMVP"), 1, false, vpMat, 0);
        int uCol = GLES20.glGetUniformLocation(pFlat, "uColor");
        int uPs  = GLES20.glGetUniformLocation(pFlat, "uPointSize");
        int uRp  = GLES20.glGetUniformLocation(pFlat, "uRoundPoint");
        int aPos = GLES20.glGetAttribLocation(pFlat, "aPos");
        GLES20.glEnableVertexAttribArray(aPos);

        float[] pts3 = new float[21 * 3];
        float avgTan = (visCamTanX + visCamTanY) * 0.5f;
        for (int h = 0; h < 2; h++) {
            HandTracker.HandData hd = snap.hands[h];
            if (!hd.visible) continue;
            float handZ = Math.max(0.24f, Math.min(0.62f, 0.052f / Math.max(0.045f, hd.palmScale * avgTan)));
            for (int k = 0; k < 21; k++) {
                float lx = (hd.lm[k * 3] - 0.5f) * 2f * visCamTanX * handZ;
                float ly = (0.5f - hd.lm[k * 3 + 1]) * 2f * visCamTanY * handZ;
                float lz = -handZ + hd.lm[k * 3 + 2] * 0.20f;
                pts3[k * 3]     = headPos[0] + camToRoom[0] * lx + camToRoom[1] * ly + camToRoom[2] * lz;
                pts3[k * 3 + 1] = headPos[1] + camToRoom[3] * lx + camToRoom[4] * ly + camToRoom[5] * lz;
                pts3[k * 3 + 2] = headPos[2] + camToRoom[6] * lx + camToRoom[7] * ly + camToRoom[8] * lz;
            }
            int idx = 0;
            for (int[] bone : HandTracker.BONES) {
                int a = bone[0] * 3, b = bone[1] * 3;
                lineScratch[idx++] = pts3[a]; lineScratch[idx++] = pts3[a + 1]; lineScratch[idx++] = pts3[a + 2];
                lineScratch[idx++] = pts3[b]; lineScratch[idx++] = pts3[b + 1]; lineScratch[idx++] = pts3[b + 2];
            }
            dynLines.clear(); dynLines.put(lineScratch, 0, idx).position(0);
            GLES20.glLineWidth(4.5f);
            GLES20.glUniform1f(uRp, 0f);
            GLES20.glUniform4f(uCol, hd.pinching ? 0.16f : 0.22f, hd.pinching ? 0.96f : 0.84f, 1f, 0.85f);
            GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, dynLines);
            GLES20.glDrawArrays(GLES20.GL_LINES, 0, idx / 3);

            dynLines.clear(); dynLines.put(pts3, 0, 21 * 3).position(0);
            GLES20.glUniform1f(uRp, 1f);
            GLES20.glUniform1f(uPs, 12f);
            GLES20.glUniform4f(uCol, 1f, 1f, 1f, 0.9f);
            GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, dynLines);
            GLES20.glDrawArrays(GLES20.GL_POINTS, 0, 21);
        }
    }

    private void drawLineWorld(float x1, float y1, float z1, float x2, float y2, float z2,
                               float r, float g, float b, float a, float w) {
        GLES20.glUseProgram(pFlat);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pFlat, "uMVP"), 1, false, vpMat, 0);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pFlat, "uRoundPoint"), 0f);
        GLES20.glUniform4f(GLES20.glGetUniformLocation(pFlat, "uColor"), r, g, b, a);
        int aPos = GLES20.glGetAttribLocation(pFlat, "aPos");
        GLES20.glEnableVertexAttribArray(aPos);
        float[] seg = {x1, y1, z1, x2, y2, z2};
        dynLines.clear(); dynLines.put(seg).position(0);
        GLES20.glLineWidth(w);
        GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, dynLines);
        GLES20.glDrawArrays(GLES20.GL_LINES, 0, 2);
    }

    private void drawTexQuad(int prog, float x0, float y0, float x1, float y1, float z) {
        float[] p = {x0, y0, z, x1, y0, z, x0, y1, z, x1, y1, z};
        quad3dPos.clear(); quad3dPos.put(p).position(0);
        int aPos = GLES20.glGetAttribLocation(prog, "aPos");
        int aUv = GLES20.glGetAttribLocation(prog, "aUV");
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, quad3dPos);
        GLES20.glEnableVertexAttribArray(aUv);
        GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 0, quad3dUv);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(aUv);
    }

    private void recordIfNeeded(boolean camReady, int camRot, boolean singleEye,
                                float halfIpdM, float eyeTanX, float eyeTanY) {
        GlScreenRecorder rec = screenRecorder;
        if (rec == null || !rec.beginFrameOnGlThread()) return;
        try {
            int rw = GlScreenRecorder.REC_W, rh = GlScreenRecorder.REC_H;
            if (singleEye) {
                float rtY = 0.68f, rtX = rtY * (rw / (float) rh);
                renderEye(false, 0, 0, rw, rh, 0f, rtX, rtY, camReady, camRot);
            } else {
                int hw = rw / 2;
                float stY = Math.min(1.15f, eyeTanY), stX = stY * (hw / (float) rh);
                renderEye(false, 0, 0, hw, rh, -halfIpdM, stX, stY, camReady, camRot);
                renderEye(false, hw, 0, rw - hw, rh, +halfIpdM, stX, stY, camReady, camRot);
            }
        } finally {
            rec.endFrameOnGlThread();
        }
    }

    private void warpFboToEye(int vpX, int vpW, float eyeW, float eyeH,
                              float cx, float cy, float ptx, float pty, float eyeTanX, float eyeTanY) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glViewport(vpX, 0, vpW, vh);
        GLES20.glUseProgram(pWarp);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTex);
        GLES20.glUniform2f(GLES20.glGetUniformLocation(pWarp, "uEyeSize"), eyeW, eyeH);
        GLES20.glUniform2f(GLES20.glGetUniformLocation(pWarp, "uCenter"), cx, cy);
        GLES20.glUniform2f(GLES20.glGetUniformLocation(pWarp, "uPxToTan"), ptx, pty);
        GLES20.glUniform2f(GLES20.glGetUniformLocation(pWarp, "uEyeTan"), eyeTanX, eyeTanY);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pWarp, "uK1"), k1);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pWarp, "uK2"), k2);
        int aPos = GLES20.glGetAttribLocation(pWarp, "aPos");
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quad2d);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
    }

    private float[] computeOptics(float eyeW, float eyeH) {
        float ptx, pty, cy, cxL, cxR;
        if (qr == null) {
            ptx = pty = 2f / eyeH;
            cy = eyeH / 2f;
            cxL = eyeW * (0.5f - ipd);
            cxR = eyeW * (0.5f + ipd);
        } else {
            float mppX = 0.0254f / Math.max(100f, xdpi);
            float mppY = 0.0254f / Math.max(100f, ydpi);
            float s2l = qr[0] / fix;
            ptx = mppX / s2l; pty = mppY / s2l;
            float halfIpdPx = (qr[1] * 0.5f) / mppX;
            cxL = eyeW - halfIpdPx; cxR = halfIpdPx;
            int al = (int) qr[3];
            cy = al == 1 ? eyeH / 2f : (al == 2 ? eyeH - qr[2] / mppY : qr[2] / mppY);
        }
        float base = Math.max(0.4f, Math.min(2f, eyeH * 0.5f * pty));
        return new float[]{ptx, pty, cy, cxL, cxR, base};
    }

    private void ensureFbo(int w, int h) {
        w = Math.max(256, Math.min(1280, w));
        h = Math.max(256, Math.min(1280, h));
        if (fbo != 0 && fboW == w && fboH == h) return;
        releaseFbo();
        fboW = w; fboH = h;
        int[] ids = new int[1];
        GLES20.glGenFramebuffers(1, ids, 0); fbo = ids[0];
        GLES20.glGenTextures(1, ids, 0); fboTex = ids[0];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTex);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glGenRenderbuffers(1, ids, 0); fboDepth = ids[0];
        GLES20.glBindRenderbuffer(GLES20.GL_RENDERBUFFER, fboDepth);
        GLES20.glRenderbufferStorage(GLES20.GL_RENDERBUFFER, GLES20.GL_DEPTH_COMPONENT16, w, h);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, fboTex, 0);
        GLES20.glFramebufferRenderbuffer(GLES20.GL_FRAMEBUFFER, GLES20.GL_DEPTH_ATTACHMENT, GLES20.GL_RENDERBUFFER, fboDepth);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
    }

    private void buildBoxGeometry() {
        float h = 0.5f;
        float[] v = {
                // +Z
                -h,-h,h, 0,0,1,  h,-h,h, 0,0,1,  h,h,h, 0,0,1,  -h,-h,h, 0,0,1,  h,h,h, 0,0,1,  -h,h,h, 0,0,1,
                // -Z
                 h,-h,-h, 0,0,-1, -h,-h,-h, 0,0,-1, -h,h,-h, 0,0,-1,  h,-h,-h, 0,0,-1, -h,h,-h, 0,0,-1,  h,h,-h, 0,0,-1,
                // +X
                 h,-h,h, 1,0,0,  h,-h,-h, 1,0,0,  h,h,-h, 1,0,0,  h,-h,h, 1,0,0,  h,h,-h, 1,0,0,  h,h,h, 1,0,0,
                // -X
                -h,-h,-h, -1,0,0, -h,-h,h, -1,0,0, -h,h,h, -1,0,0, -h,-h,-h, -1,0,0, -h,h,h, -1,0,0, -h,h,-h, -1,0,0,
                // +Y
                -h,h,h, 0,1,0,  h,h,h, 0,1,0,  h,h,-h, 0,1,0,  -h,h,h, 0,1,0,  h,h,-h, 0,1,0,  -h,h,-h, 0,1,0,
                // -Y
                -h,-h,-h, 0,-1,0, h,-h,-h, 0,-1,0, h,-h,h, 0,-1,0, -h,-h,-h, 0,-1,0, h,-h,h, 0,-1,0, -h,-h,h, 0,-1,0
        };
        boxBuf = allocFloats(v);
    }

    private void buildPlaneGeometry() {
        float h = 0.5f;
        planeBuf = allocFloats(new float[]{
                -h,-h,0, 0,0,1,  h,-h,0, 0,0,1,  h,h,0, 0,0,1,
                -h,-h,0, 0,0,1,  h,h,0, 0,0,1,  -h,h,0, 0,0,1
        });
    }

    private void buildSphereGeometry(int rings, int sectors) {
        float[] v = new float[(rings + 1) * (sectors + 1) * 6];
        int p = 0;
        for (int r = 0; r <= rings; r++) {
            double phi = Math.PI * r / rings;
            float y = (float) Math.cos(phi);
            float sr = (float) Math.sin(phi);
            for (int s = 0; s <= sectors; s++) {
                double th = 2.0 * Math.PI * s / sectors;
                float x = sr * (float) Math.cos(th);
                float z = sr * (float) Math.sin(th);
                v[p++] = x; v[p++] = y; v[p++] = z;
                v[p++] = x; v[p++] = y; v[p++] = z;
            }
        }
        short[] idx = new short[rings * sectors * 6];
        int k = 0;
        for (int r = 0; r < rings; r++) {
            for (int s = 0; s < sectors; s++) {
                int a = r * (sectors + 1) + s;
                int b = a + sectors + 1;
                idx[k++] = (short) a; idx[k++] = (short) b; idx[k++] = (short) (a + 1);
                idx[k++] = (short) b; idx[k++] = (short) (b + 1); idx[k++] = (short) (a + 1);
            }
        }
        sphereBuf = allocFloats(v);
        sphereIdx = ByteBuffer.allocateDirect(idx.length * 2).order(ByteOrder.nativeOrder()).asShortBuffer();
        sphereIdx.put(idx).position(0);
        sphereIdxCount = idx.length;
    }

    private void releaseFbo() {
        if (fbo != 0) { GLES20.glDeleteFramebuffers(1, new int[]{fbo}, 0); fbo = 0; }
        if (fboTex != 0) { GLES20.glDeleteTextures(1, new int[]{fboTex}, 0); fboTex = 0; }
        if (fboDepth != 0) { GLES20.glDeleteRenderbuffers(1, new int[]{fboDepth}, 0); fboDepth = 0; }
        fboW = fboH = 0;
    }

    void release() {
        releaseFbo();
        grabber.release();
        if (gearvrMesh != null) { gearvrMesh.release(); gearvrMesh = null; }
        if (daydreamMesh != null) { daydreamMesh.release(); daydreamMesh = null; }
        if (joyconMesh != null) { joyconMesh.release(); joyconMesh = null; }
        if (camSurface != null) { try { camSurface.release(); } catch (Throwable ignored) { } camSurface = null; }
        if (camSt != null) { try { camSt.release(); } catch (Throwable ignored) { } camSt = null; }
    }

    private static FloatBuffer allocFloats(float[] a) {
        FloatBuffer fb = ByteBuffer.allocateDirect(a.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        fb.put(a).position(0);
        return fb;
    }

    private static int link(String vs, String fs) {
        int v = compile(GLES20.GL_VERTEX_SHADER, vs);
        int f = compile(GLES20.GL_FRAGMENT_SHADER, fs);
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, v);
        GLES20.glAttachShader(p, f);
        GLES20.glLinkProgram(p);
        return p;
    }

    private static int compile(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        return s;
    }
}
