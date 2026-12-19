package com.cardboardsbs;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.opengl.Matrix;
import android.util.Size;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.ConcurrentLinkedQueue;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/**
 * Рендерер CardboardSBS 2.5 (Quest Edition + 6DOF + GPU Camera Grabber).
 */
final class StereoRenderer implements GLSurfaceView.Renderer, SurfaceTexture.OnFrameAvailableListener {

    interface Callback {
        void onSurfaceReady(Surface s);
        void onCameraSurfaceReady(Surface s);
        void onShellWindowSurfaceReady(ShellWindow win);
        void onMediaVideoSurfaceReady(Surface s);
    }

    interface ShotCallback {
        void onShotCaptured(Bitmap bmp);
    }

    private static final String VS =
            "attribute vec2 aPos;\n" +
            "varying vec2 vUV;\n" +
            "void main(){ vUV = aPos*0.5+0.5; gl_Position = vec4(aPos,0.0,1.0); }\n";

    private static final String FS =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision highp float;\n" +
            "varying vec2 vUV;\n" +
            "uniform samplerExternalOES uTex;\n" +
            "uniform mat4 uTexMat;\n" +
            "uniform vec2 uEyeSize, uCenter, uPxToTan, uFit;\n" +
            "uniform float uMono;\n" +
            "uniform float uTexAspect, uScale, uK1, uK2, uCalib, uMode;\n" +
            "uniform vec3 uVrCur;\n" +
            "void main(){\n" +
            "  if (uMono > 0.5) {\n" +
            "    vec2 m = (vUV - 0.5) * uFit + 0.5;\n" +
            "    if (m.x<0.0 || m.x>1.0 || m.y<0.0 || m.y>1.0) { gl_FragColor = vec4(0.0,0.0,0.0,1.0); return; }\n" +
            "    gl_FragColor = texture2D(uTex, (uTexMat*vec4(m,0.0,1.0)).xy); return;\n" +
            "  }\n" +
            "  vec2 p = (vUV*uEyeSize - uCenter) * uPxToTan;\n" +
            "  float r2 = dot(p,p);\n" +
            "  float f = 1.0 + uK1*r2 + uK2*r2*r2;\n" +
            "  vec2 q = p * f;\n" +
            "  if (uCalib > 0.5) {\n" +
            "    float c = 0.0;\n" +
            "    float r = length(q);\n" +
            "    vec2 g = abs(fract(q*2.0+0.5)-0.5);\n" +
            "    if (min(g.x,g.y) < 0.012) c = 0.35;\n" +
            "    if (abs(q.x) < 0.012 || abs(q.y) < 0.012) c = 1.0;\n" +
            "    if (abs(r-0.5) < 0.012 || abs(r-1.0) < 0.012) c = 1.0;\n" +
            "    float ind = 0.0;\n" +
            "    if (vUV.y > 0.70 && vUV.y < 0.75) {\n" +
            "      for (int i = 0; i < 3; i++) {\n" +
            "        if (abs(vUV.x - (0.42 + 0.08 * float(i))) < 0.025) ind = (float(i) <= uMode + 0.5) ? 1.0 : 0.25;\n" +
            "      }\n" +
            "    }\n" +
            "    vec3 col = vec3(c);\n" +
            "    if (ind > 0.5) col = vec3(1.0, 0.85, 0.1);\n" +
            "    else if (ind > 0.0) col = vec3(0.3);\n" +
            "    gl_FragColor = vec4(col, 1.0); return;\n" +
            "  }\n" +
            "  vec2 uv = vec2(q.x/(uTexAspect*uScale), q.y/uScale)*0.5 + 0.5;\n" +
            "  if (uv.x<0.0 || uv.x>1.0 || uv.y<0.0 || uv.y>1.0) { gl_FragColor = vec4(0.0,0.0,0.0,1.0); return; }\n" +
            "  vec4 col = texture2D(uTex, (uTexMat*vec4(uv,0.0,1.0)).xy);\n" +
            "  if (uVrCur.z > 0.5) {\n" +
            "    vec2 cd = vec2((uv.x - uVrCur.x) * uTexAspect, uv.y - (1.0 - uVrCur.y));\n" +
            "    float dl = length(cd);\n" +
            "    if (dl < 0.024 && dl > 0.012) col = mix(col, uVrCur.z > 1.5 ? vec4(0.15,1.0,0.5,1.0) : vec4(0.25,0.88,1.0,1.0), 0.92);\n" +
            "    else if (dl <= 0.008) col = mix(col, vec4(1.0,1.0,1.0,1.0), 0.95);\n" +
            "  }\n" +
            "  gl_FragColor = col;\n" +
            "}\n";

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
            "  if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) {\n" +
            "    gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);\n" +
            "    return;\n" +
            "  }\n" +
            "  gl_FragColor = texture2D(uTex, uv);\n" +
            "}\n";

    private final int texW, texH;
    private final float scale, k1, k2, xdpi, ydpi, fix;
    private volatile float ipd;
    private volatile float gx, gy, calibMode;
    private volatile int displayMode = Prefs.MODE_VR;
    private volatile boolean winHands = true;
    private volatile boolean needCamGrab = false;
    private volatile boolean vrGesturesEnabled = true;
    private volatile ShotCallback pendingShotCb = null;
    private volatile boolean winMonoPreview = false;
    private volatile boolean hasGamepad = false;
    private volatile String ctrlBadge = "";
    private volatile float vrCurX = 0.5f, vrCurY = 0.5f, vrCurState = 0f;
    private volatile float camZoom = 1.0f;
    private volatile boolean recSingleEye = true;
    private final boolean calib;
    private final float[] qr;
    private final Callback cb;

    private final SpatialSceneRenderer spatial = new SpatialSceneRenderer();
    private final GlCameraGrabber grabber = new GlCameraGrabber();
    private volatile GlCameraGrabber.FrameSink frameSink;
    private volatile SpatialHeadTracker headTracker;
    private volatile HandTracker handTracker;
    private volatile SpatialWindowState windowState;
    private volatile ShellWorkspace shellWorkspace;
    private final ConcurrentLinkedQueue<ShellWindow> pendingCreateWins = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<ShellWindow> pendingDestroyWins = new ConcurrentLinkedQueue<>();
    private volatile CameraBridge cameraBridge;
    private volatile GlScreenRecorder screenRecorder;

    private int prog, tex, aPos, uTexMat, uEyeSize, uCenter, uPxToTan, uTexAspect, uScale, uK1, uK2, uCalib, uMode, uMono, uFit, uVrCur;
    private int prog2d, aPos2d, uEyeSize2d, uCenter2d, uPxToTan2d, uEyeTan2d, uK1_2d, uK2_2d;

    private SurfaceTexture st;
    private Surface surface;
    private final float[] texMat = new float[16];
    private final Object lock = new Object();
    private boolean newFrame;

    private int camTex;
    private SurfaceTexture camSt;
    private Surface camSurface;
    private final float[] camTexMat = new float[16];
    private int mediaVideoTex = 0;
    private SurfaceTexture mediaVideoSt;
    private Surface mediaVideoSurface;
    private final float[] mediaVideoMat = new float[16];
    private volatile boolean newMediaVideoFrame = false;
    private final Object camLock = new Object();
    private boolean newCamFrame;
    private volatile boolean camHasFrame;

    private int vw = 1, vh = 1;
    private FloatBuffer quad;

    StereoRenderer(int texW, int texH, float scale, float ipd, float k1, float k2,
                   float[] qr, float xdpi, float ydpi, float fix, boolean calib, Callback cb) {
        this.texW = texW; this.texH = texH;
        this.scale = scale; this.ipd = ipd; this.k1 = k1; this.k2 = k2;
        this.qr = qr; this.xdpi = xdpi; this.ydpi = ydpi; this.fix = fix;
        this.calib = calib;
        this.cb = cb;
        Matrix.setIdentityM(texMat, 0);
        Matrix.setIdentityM(camTexMat, 0);
        Matrix.setIdentityM(mediaVideoMat, 0);
    }

    void setContext(Context c) { spatial.setContext(c); }
    void bindShell(ShellWorkspace ws) { shellWorkspace = ws; }
    void requestCreateShellWindow(ShellWindow w) { if (w != null) pendingCreateWins.add(w); }
    void requestDestroyShellWindow(ShellWindow w) { if (w != null) pendingDestroyWins.add(w); }

    void bindSpatial(SpatialHeadTracker head, HandTracker hands, SpatialWindowState win,
                     CameraBridge cam, GlCameraGrabber.FrameSink sink) {
        this.headTracker = head;
        this.handTracker = hands;
        this.windowState = win;
        this.cameraBridge = cam;
        this.frameSink = sink;
    }

    @Override public void onFrameAvailable(SurfaceTexture s) {
        if (s == camSt) {
            synchronized (camLock) { newCamFrame = true; }
        } else if (s == mediaVideoSt) {
            newMediaVideoFrame = true;
        } else if (s == st) {
            synchronized (lock) { newFrame = true; }
        } else {
            if (newMediaVideoFrame && mediaVideoSt != null) {
            newMediaVideoFrame = false;
            try { mediaVideoSt.updateTexImage(); mediaVideoSt.getTransformMatrix(mediaVideoMat); } catch (Throwable ignored) { }
        }
        ShellWorkspace ws = shellWorkspace;
            if (ws != null) {
                for (ShellWindow w : ws.appWindows) {
                    if (w.st == s) { w.newFrame = true; break; }
                }
            }
        }
    }

    @Override public void onSurfaceCreated(GL10 gl, EGLConfig config) {
        prog = link(VS, FS);
        aPos = GLES20.glGetAttribLocation(prog, "aPos");
        uTexMat = GLES20.glGetUniformLocation(prog, "uTexMat");
        uEyeSize = GLES20.glGetUniformLocation(prog, "uEyeSize");
        uCenter = GLES20.glGetUniformLocation(prog, "uCenter");
        uPxToTan = GLES20.glGetUniformLocation(prog, "uPxToTan");
        uTexAspect = GLES20.glGetUniformLocation(prog, "uTexAspect");
        uScale = GLES20.glGetUniformLocation(prog, "uScale");
        uK1 = GLES20.glGetUniformLocation(prog, "uK1");
        uK2 = GLES20.glGetUniformLocation(prog, "uK2");
        uCalib = GLES20.glGetUniformLocation(prog, "uCalib");
        uMode = GLES20.glGetUniformLocation(prog, "uMode");
        uMono = GLES20.glGetUniformLocation(prog, "uMono");
        uFit = GLES20.glGetUniformLocation(prog, "uFit");
        uVrCur = GLES20.glGetUniformLocation(prog, "uVrCur");

        prog2d = link(VS, FS_WARP_2D);
        aPos2d = GLES20.glGetAttribLocation(prog2d, "aPos");
        uEyeSize2d = GLES20.glGetUniformLocation(prog2d, "uEyeSize");
        uCenter2d = GLES20.glGetUniformLocation(prog2d, "uCenter");
        uPxToTan2d = GLES20.glGetUniformLocation(prog2d, "uPxToTan");
        uEyeTan2d = GLES20.glGetUniformLocation(prog2d, "uEyeTan");
        uK1_2d = GLES20.glGetUniformLocation(prog2d, "uK1");
        uK2_2d = GLES20.glGetUniformLocation(prog2d, "uK2");

        int[] t = new int[3];
        GLES20.glGenTextures(3, t, 0);
        tex = t[0];
        camTex = t[1];
        mediaVideoTex = t[2];

        setupOesTexture(tex);
        setupOesTexture(camTex);
        setupOesTexture(mediaVideoTex);

        st = new SurfaceTexture(tex);
        st.setDefaultBufferSize(texW, texH);
        st.setOnFrameAvailableListener(this);
        surface = new Surface(st);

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

        float[] v = {-1, -1, 1, -1, -1, 1, 1, 1};
        quad = ByteBuffer.allocateDirect(v.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        quad.put(v).position(0);

        spatial.initGl();
        grabber.initGl();

        cb.onSurfaceReady(surface);
        mediaVideoSt = new SurfaceTexture(mediaVideoTex);
        mediaVideoSt.setOnFrameAvailableListener(this);
        mediaVideoSurface = new Surface(mediaVideoSt);
        cb.onCameraSurfaceReady(camSurface);
        cb.onMediaVideoSurfaceReady(mediaVideoSurface);
    }

    private static void setupOesTexture(int id) {
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
    }

    @Override public void onSurfaceChanged(GL10 gl, int width, int height) {
        vw = width; vh = height;
    }

    @Override public void onDrawFrame(GL10 gl) {
        synchronized (lock) {
            if (newFrame && st != null) {
                st.updateTexImage();
                st.getTransformMatrix(texMat);
                newFrame = false;
            }
        }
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

        processShellWindowGlQueue();
        int curMode = displayMode;
        if (!calib && Prefs.isShellMode(curMode) && shellWorkspace != null) {
            drawShellMode(curMode == Prefs.MODE_SHELL_MR, gotNewCam);
            return;
        }
        if (!calib && Prefs.isWindowMode(curMode)) {
            drawSpatialMode(curMode == Prefs.MODE_WINDOW_MR, gotNewCam);
            return;
        }

        // В режиме VR-игры захватываем кадр камеры для жестов рук (ОК 5с — сброс камеры, мизинец 5с — пауза)
        if (!calib && curMode == Prefs.MODE_VR && vrGesturesEnabled && gotNewCam && frameSink != null) {
            CameraBridge cam = cameraBridge;
            if (camHasFrame && cam != null && cam.hasCamera()) {
                grabber.grabIfReady(camTex, camTexMat, cam.getRotationDeg(), cam.getCameraAspect(), frameSink);
            }
        }

        GLES20.glViewport(0, 0, vw, vh);
        GLES20.glClearColor(0, 0, 0, 1);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

        GLES20.glUseProgram(prog);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex);
        GLES20.glUniformMatrix4fv(uTexMat, 1, false, texMat, 0);
        GLES20.glUniform1f(uTexAspect, texW / (float) texH);
        GLES20.glUniform1f(uK1, k1);
        GLES20.glUniform1f(uK2, k2);
        GLES20.glUniform1f(uCalib, calib ? 1f : 0f);
        GLES20.glUniform1f(uMode, calibMode);
        GLES20.glUniform3f(uVrCur, vrCurX, vrCurY, calib ? 0f : vrCurState);
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quad);

        boolean mono = (curMode == Prefs.MODE_MONO) && !calib;
        GLES20.glUniform1f(uMono, mono ? 1f : 0f);
        if (mono) {
            float sa = vw / (float) vh, ta = texW / (float) texH;
            GLES20.glUniform2f(uFit, sa > ta ? sa / ta : 1f, sa > ta ? 1f : ta / sa);
            GLES20.glViewport(0, 0, vw, vh);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            recordStandardFrameIfNeeded(true);
            return;
        }

        float eyeW = vw / 2f, eyeH = vh;
        float[] opt = computeOptics(eyeW, eyeH);
        float ptx = opt[0], pty = opt[1], cy = opt[2], cxL = opt[3], cxR = opt[4], base = opt[5];

        GLES20.glUniform2f(uEyeSize, eyeW, eyeH);
        GLES20.glUniform2f(uPxToTan, ptx, pty);
        GLES20.glUniform1f(uScale, base * scale);

        eye(0, (int) eyeW, cxL, cy);
        eye(vw - (int) eyeW, (int) eyeW, cxR, cy);

        recordStandardFrameIfNeeded(recSingleEye);
    }

    private void recordStandardFrameIfNeeded(boolean asSingleEye) {
        GlScreenRecorder rec = screenRecorder;
        if (rec == null || calib || !rec.beginFrameOnGlThread()) return;
        try {
            int rw = GlScreenRecorder.REC_W, rh = GlScreenRecorder.REC_H;
            GLES20.glViewport(0, 0, rw, rh);
            GLES20.glClearColor(0, 0, 0, 1);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            GLES20.glUseProgram(prog);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex);
            GLES20.glUniformMatrix4fv(uTexMat, 1, false, texMat, 0);
            GLES20.glUniform1f(uTexAspect, texW / (float) texH);
            GLES20.glUniform1f(uK1, k1);
            GLES20.glUniform1f(uK2, k2);
            GLES20.glUniform1f(uCalib, 0f);
            GLES20.glUniform3f(uVrCur, vrCurX, vrCurY, vrCurState);
            GLES20.glEnableVertexAttribArray(aPos);
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quad);
            if (asSingleEye) {
                GLES20.glUniform1f(uMono, 1f);
                float sa = rw / (float) rh, ta = texW / (float) texH;
                GLES20.glUniform2f(uFit, sa > ta ? sa / ta : 1f, sa > ta ? 1f : ta / sa);
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            } else {
                GLES20.glUniform1f(uMono, 0f);
                float reW = rw / 2f, reH = rh;
                float[] opt = computeOptics(reW, reH);
                GLES20.glUniform2f(uEyeSize, reW, reH);
                GLES20.glUniform2f(uPxToTan, opt[0], opt[1]);
                GLES20.glUniform1f(uScale, opt[5] * scale);
                GLES20.glViewport(0, 0, (int) reW, rh);
                GLES20.glUniform2f(uCenter, opt[3], opt[2]);
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
                GLES20.glViewport(rw - (int) reW, 0, (int) reW, rh);
                GLES20.glUniform2f(uCenter, opt[4], opt[2]);
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            }
        } finally {
            rec.endFrameOnGlThread();
        }
    }

    private String buildStatusBadge(CameraBridge cam, int camRot) {
        String dof = (headTracker != null && headTracker.isSixDofEnabled()) ? "6DOF" : "3DOF";
        String cb = (ctrlBadge != null && !ctrlBadge.isEmpty()) ? (" • " + ctrlBadge) : "";
        String cid = cam != null ? cam.getCamId() : "NO CAM";
        if (!winHands) return cid + cb + " • " + dof + " • " + camRot + "°";
        if (cam == null || !cam.hasCamera()) return "NO CAM • " + dof;
        String camErr = cam.getLastError();
        if (camErr != null && !camErr.isEmpty()) return cid + " ERR:" + camErr;
        String grabErr = grabber.getLastError();
        if (grabErr != null && !grabErr.isEmpty()) return cid + " " + grabErr;
        if (grabber.getFrameCount() == 0) return cid + " WAIT • " + camRot + "°";
        HandTracker ht = handTracker;
        HandTracker.Snapshot s = ht != null ? ht.getLatest() : null;
        if (s == null) return cid + " • " + dof;
        String eng = s.engineStatus == HandTracker.STATUS_MEDIAPIPE ? (s.usingGpu ? "MP-GPU" : "MP-CPU")
                : (s.engineStatus == HandTracker.STATUS_DOWNLOADING ? ("DL " + s.downloadPercent + "%") : "CV");
        String hErr = (s.lastError != null && !s.lastError.isEmpty()) ? (" " + s.lastError) : "";
        return eng + " H:" + s.count + cb + " • " + cid + " " + grabber.getFps() + "fps • " + dof + " • " + camRot + "°" + hErr;
    }

    private void processShellWindowGlQueue() {
        ShellWindow cw;
        while ((cw = pendingCreateWins.poll()) != null) {
            if (cw.closed) continue;
            int[] t = new int[1];
            GLES20.glGenTextures(1, t, 0);
            cw.oesTexId = t[0];
            setupOesTexture(cw.oesTexId);
            cw.st = new SurfaceTexture(cw.oesTexId);
            cw.st.setDefaultBufferSize(cw.bufW, cw.bufH);
            cw.st.setOnFrameAvailableListener(this);
            cw.surface = new Surface(cw.st);
            cb.onShellWindowSurfaceReady(cw);
        }
        ShellWindow dw;
        while ((dw = pendingDestroyWins.poll()) != null) {
            if (dw.surface != null) { try { dw.surface.release(); } catch (Throwable ignored) { } dw.surface = null; }
            if (dw.st != null) { try { dw.st.release(); } catch (Throwable ignored) { } dw.st = null; }
            if (dw.oesTexId != 0) { GLES20.glDeleteTextures(1, new int[]{dw.oesTexId}, 0); dw.oesTexId = 0; }
            if (dw.chromeTexId != 0) { GLES20.glDeleteTextures(1, new int[]{dw.chromeTexId}, 0); dw.chromeTexId = 0; }
        }
        if (newMediaVideoFrame && mediaVideoSt != null) {
            newMediaVideoFrame = false;
            try { mediaVideoSt.updateTexImage(); mediaVideoSt.getTransformMatrix(mediaVideoMat); } catch (Throwable ignored) { }
        }
        ShellWorkspace ws = shellWorkspace;
        if (ws != null) {
            for (ShellWindow w : ws.appWindows) {
                if (!w.closed && !w.minimized && w.newFrame && w.st != null) {
                    w.newFrame = false;
                    try {
                        w.st.updateTexImage();
                        w.st.getTransformMatrix(w.texMat);
                    } catch (Throwable ignored) { }
                }
            }
        }
    }

    private void drawShellMode(boolean isMr, boolean gotNewCam) {
        if (headTracker != null) headTracker.ensureAlive();
        CameraBridge cam = cameraBridge;
        int camRot = cam != null ? cam.getRotationDeg() : 0;
        float camAspect = cam != null ? cam.getCameraAspect() : (4f / 3f);
        boolean camReady = camHasFrame && cam != null && cam.hasCamera();

        boolean needReadback = winHands || needCamGrab || (headTracker != null && headTracker.isSixDofEnabled());
        if (needReadback && gotNewCam && camReady && frameSink != null) {
            grabber.grabIfReady(camTex, camTexMat, camRot, camAspect, frameSink);
        }

        GlScreenRecorder rec = screenRecorder;
        boolean isRec = rec != null && rec.isRecording();
        boolean isTorch = cam != null && cam.isTorchOn();
        String recLabel = isRec ? rec.formatElapsed() : "REC";
        String badge = buildStatusBadge(cam, camRot);
        if (newMediaVideoFrame && mediaVideoSt != null) {
            newMediaVideoFrame = false;
            try { mediaVideoSt.updateTexImage(); mediaVideoSt.getTransformMatrix(mediaVideoMat); } catch (Throwable ignored) { }
        }
        ShellWorkspace ws = shellWorkspace;

        if (winMonoPreview) {
            float monoTanY = 0.62f;
            float monoTanX = monoTanY * (vw / (float) Math.max(1, vh));
            spatial.beginShellFrame(headTracker, handTracker, ws, winHands, hasGamepad,
                    monoTanX, monoTanY, camAspect, camZoom, camRot, isMr, isRec, isTorch);
            spatial.renderShellEye(false, 0, 0, vw, vh, 0f, monoTanX, monoTanY,
                    isMr, camReady, camTex, camTexMat, camRot,
                    mediaVideoTex, mediaVideoMat,
                    headTracker, ws, winHands, ctrlBadge, isRec, recLabel);
            recordShellFrameIfNeeded(isMr, camReady, camRot, badge, isRec, recLabel, true, 0f, monoTanX, monoTanY);
            return;
        }

        float eyeW = vw / 2f, eyeH = vh;
        float[] opt = computeOptics(eyeW, eyeH);
        float ptx = opt[0], pty = opt[1], cy = opt[2], cxL = opt[3], cxR = opt[4], base = opt[5];
        float eyeTanY = Math.max(0.75f, Math.min(1.65f, base * 1.15f));
        float eyeTanX = eyeTanY * (eyeW / Math.max(1f, eyeH));
        float halfIpdM = (qr != null ? qr[1] : 0.062f) * 0.5f;

        spatial.beginShellFrame(headTracker, handTracker, ws, winHands, hasGamepad,
                eyeTanX, eyeTanY, camAspect, camZoom, camRot, isMr, isRec, isTorch);

        GLES20.glViewport(0, 0, vw, vh);
        GLES20.glClearColor(0, 0, 0, 1);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

        int fboW = Math.min(960, Math.max(360, (int) eyeW));
        int fboH = Math.min(960, Math.max(360, (int) eyeH));

        spatial.renderShellEye(true, 0, 0, fboW, fboH, -halfIpdM, eyeTanX, eyeTanY,
                isMr, camReady, camTex, camTexMat, camRot,
                mediaVideoTex, mediaVideoMat,
                headTracker, ws, winHands, ctrlBadge, isRec, recLabel);
        warpFboToEye(0, (int) eyeW, eyeW, eyeH, cxL, cy, ptx, pty, eyeTanX, eyeTanY);

        spatial.renderShellEye(true, 0, 0, fboW, fboH, +halfIpdM, eyeTanX, eyeTanY,
                isMr, camReady, camTex, camTexMat, camRot,
                mediaVideoTex, mediaVideoMat,
                headTracker, ws, winHands, ctrlBadge, isRec, recLabel);
        warpFboToEye(vw - (int) eyeW, (int) eyeW, eyeW, eyeH, cxR, cy, ptx, pty, eyeTanX, eyeTanY);

        recordShellFrameIfNeeded(isMr, camReady, camRot, badge, isRec, recLabel, recSingleEye, halfIpdM, eyeTanX, eyeTanY);
        captureShotIfRequested();
    }

    private void captureShotIfRequested() {
        ShotCallback scb = pendingShotCb;
        if (scb == null || vw <= 0 || vh <= 0) return;
        pendingShotCb = null;
        try {
            int sw = vw, sh = vh;
            ByteBuffer bb = ByteBuffer.allocateDirect(sw * sh * 4).order(ByteOrder.nativeOrder());
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            GLES20.glReadPixels(0, 0, sw, sh, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, bb);
            bb.rewind();
            int[] src = new int[sw * sh];
            bb.asIntBuffer().get(src);
            int[] dst = new int[sw * sh];
            for (int y = 0; y < sh; y++) {
                int sRow = (sh - 1 - y) * sw;
                int dRow = y * sw;
                for (int x = 0; x < sw; x++) {
                    int p = src[sRow + x];
                    dst[dRow + x] = (p & 0xFF00FF00) | ((p & 0x00FF0000) >>> 16) | ((p & 0x000000FF) << 16);
                }
            }
            Bitmap shot = Bitmap.createBitmap(dst, sw, sh, Bitmap.Config.ARGB_8888);
            scb.onShotCaptured(shot);
        } catch (Throwable ignored) { }
    }

    private void recordShellFrameIfNeeded(boolean isMr, boolean camReady, int camRot, String badge,
                                          boolean isRec, String recLabel, boolean asSingleEye,
                                          float halfIpdM, float eyeTanX, float eyeTanY) {
        GlScreenRecorder rec = screenRecorder;
        if (newMediaVideoFrame && mediaVideoSt != null) {
            newMediaVideoFrame = false;
            try { mediaVideoSt.updateTexImage(); mediaVideoSt.getTransformMatrix(mediaVideoMat); } catch (Throwable ignored) { }
        }
        ShellWorkspace ws = shellWorkspace;
        if (rec == null || ws == null || !rec.beginFrameOnGlThread()) return;
        try {
            int rw = GlScreenRecorder.REC_W, rh = GlScreenRecorder.REC_H;
            if (asSingleEye) {
                float rTanY = 0.68f;
                float rTanX = rTanY * (rw / (float) rh);
                spatial.renderShellEye(false, 0, 0, rw, rh, 0f, rTanX, rTanY,
                        isMr, camReady, camTex, camTexMat, camRot,
                        mediaVideoTex, mediaVideoMat,
                        headTracker, ws, winHands, ctrlBadge, isRec, recLabel);
            } else {
                int halfW = rw / 2;
                float sTanY = Math.min(1.15f, eyeTanY);
                float sTanX = sTanY * (halfW / (float) rh);
                spatial.renderShellEye(false, 0, 0, halfW, rh, -halfIpdM, sTanX, sTanY,
                        isMr, camReady, camTex, camTexMat, camRot,
                        mediaVideoTex, mediaVideoMat,
                        headTracker, ws, winHands, ctrlBadge, isRec, recLabel);
                spatial.renderShellEye(false, halfW, 0, rw - halfW, rh, +halfIpdM, sTanX, sTanY,
                        isMr, camReady, camTex, camTexMat, camRot,
                        mediaVideoTex, mediaVideoMat,
                        headTracker, ws, winHands, ctrlBadge, isRec, recLabel);
            }
        } finally {
            rec.endFrameOnGlThread();
        }
    }

    private void drawSpatialMode(boolean isMr, boolean gotNewCam) {
        if (headTracker != null) headTracker.ensureAlive();
        CameraBridge cam = cameraBridge;
        int camRot = cam != null ? cam.getRotationDeg() : 0;
        float camAspect = cam != null ? cam.getCameraAspect() : (4f / 3f);
        boolean camReady = camHasFrame && cam != null && cam.hasCamera();

        boolean needReadback = winHands || needCamGrab || (headTracker != null && headTracker.isSixDofEnabled());
        if (needReadback && gotNewCam && camReady && frameSink != null) {
            grabber.grabIfReady(camTex, camTexMat, camRot, camAspect, frameSink);
        }

        GlScreenRecorder rec = screenRecorder;
        boolean isRec = rec != null && rec.isRecording();
        boolean isTorch = cam != null && cam.isTorchOn();
        String recLabel = isRec ? rec.formatElapsed() : "REC";
        String badge = buildStatusBadge(cam, camRot);

        if (winMonoPreview) {
            float monoTanY = 0.62f;
            float monoTanX = monoTanY * (vw / (float) Math.max(1, vh));
            spatial.beginFrame(headTracker, handTracker, windowState, winHands, hasGamepad,
                    monoTanX, monoTanY, camAspect, camZoom, camRot);
            spatial.renderEye(false, 0, 0, vw, vh, 0f, monoTanX, monoTanY,
                    isMr, camReady, camTex, camTexMat, camRot,
                    tex, texMat, headTracker, handTracker, windowState, winHands, badge, isRec, recLabel, isTorch);
            recordSpatialFrameIfNeeded(isMr, camReady, camRot, badge, isRec, recLabel, isTorch, true, 0f, monoTanX, monoTanY);
            return;
        }

        float eyeW = vw / 2f, eyeH = vh;
        float[] opt = computeOptics(eyeW, eyeH);
        float ptx = opt[0], pty = opt[1], cy = opt[2], cxL = opt[3], cxR = opt[4], base = opt[5];

        float eyeTanY = Math.max(0.75f, Math.min(1.65f, base * 1.15f));
        float eyeTanX = eyeTanY * (eyeW / Math.max(1f, eyeH));
        float halfIpdM = (qr != null ? qr[1] : 0.062f) * 0.5f;

        spatial.beginFrame(headTracker, handTracker, windowState, winHands, hasGamepad,
                eyeTanX, eyeTanY, camAspect, camZoom, camRot);

        GLES20.glViewport(0, 0, vw, vh);
        GLES20.glClearColor(0, 0, 0, 1);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

        int fboW = Math.min(960, Math.max(360, (int) eyeW));
        int fboH = Math.min(960, Math.max(360, (int) eyeH));

        spatial.renderEye(true, 0, 0, fboW, fboH, -halfIpdM, eyeTanX, eyeTanY,
                isMr, camReady, camTex, camTexMat, camRot,
                tex, texMat, headTracker, handTracker, windowState, winHands, badge, isRec, recLabel, isTorch);
        warpFboToEye(0, (int) eyeW, eyeW, eyeH, cxL, cy, ptx, pty, eyeTanX, eyeTanY);

        spatial.renderEye(true, 0, 0, fboW, fboH, +halfIpdM, eyeTanX, eyeTanY,
                isMr, camReady, camTex, camTexMat, camRot,
                tex, texMat, headTracker, handTracker, windowState, winHands, badge, isRec, recLabel, isTorch);
        warpFboToEye(vw - (int) eyeW, (int) eyeW, eyeW, eyeH, cxR, cy, ptx, pty, eyeTanX, eyeTanY);

        recordSpatialFrameIfNeeded(isMr, camReady, camRot, badge, isRec, recLabel, isTorch, recSingleEye, halfIpdM, eyeTanX, eyeTanY);
    }

    private void recordSpatialFrameIfNeeded(boolean isMr, boolean camReady, int camRot, String badge,
                                            boolean isRec, String recLabel, boolean isTorch, boolean asSingleEye,
                                            float halfIpdM, float eyeTanX, float eyeTanY) {
        GlScreenRecorder rec = screenRecorder;
        if (rec == null || !rec.beginFrameOnGlThread()) return;
        try {
            int rw = GlScreenRecorder.REC_W, rh = GlScreenRecorder.REC_H;
            if (asSingleEye) {
                float rTanY = 0.68f;
                float rTanX = rTanY * (rw / (float) rh);
                spatial.renderEye(false, 0, 0, rw, rh, 0f, rTanX, rTanY,
                        isMr, camReady, camTex, camTexMat, camRot,
                        tex, texMat, headTracker, handTracker, windowState, winHands, badge, isRec, recLabel, isTorch);
            } else {
                int halfW = rw / 2;
                float sTanY = Math.min(1.15f, eyeTanY);
                float sTanX = sTanY * (halfW / (float) rh);
                spatial.renderEye(false, 0, 0, halfW, rh, -halfIpdM, sTanX, sTanY,
                        isMr, camReady, camTex, camTexMat, camRot,
                        tex, texMat, headTracker, handTracker, windowState, winHands, badge, isRec, recLabel, isTorch);
                spatial.renderEye(false, halfW, 0, rw - halfW, rh, +halfIpdM, sTanX, sTanY,
                        isMr, camReady, camTex, camTexMat, camRot,
                        tex, texMat, headTracker, handTracker, windowState, winHands, badge, isRec, recLabel, isTorch);
            }
        } finally {
            rec.endFrameOnGlThread();
        }
    }

    private void warpFboToEye(int vpX, int vpW, float eyeW, float eyeH,
                              float cx, float cy, float ptx, float pty, float eyeTanX, float eyeTanY) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glViewport(vpX, 0, vpW, vh);
        GLES20.glUseProgram(prog2d);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, spatial.getFboTexture());
        GLES20.glUniform2f(uEyeSize2d, eyeW, eyeH);
        GLES20.glUniform2f(uCenter2d, cx, cy);
        GLES20.glUniform2f(uPxToTan2d, ptx, pty);
        GLES20.glUniform2f(uEyeTan2d, eyeTanX, eyeTanY);
        GLES20.glUniform1f(uK1_2d, k1);
        GLES20.glUniform1f(uK2_2d, k2);
        GLES20.glEnableVertexAttribArray(aPos2d);
        GLES20.glVertexAttribPointer(aPos2d, 2, GLES20.GL_FLOAT, false, 0, quad);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
    }

    private float[] computeOptics(float eyeW, float eyeH) {
        float ptx, pty, cy, cxL, cxR;
        if (qr == null) {
            ptx = pty = 2f / eyeH;
            cy = eyeH / 2f;
            cxL = eyeW * (0.5f + ipd);
            cxR = eyeW * (0.5f - ipd);
        } else {
            float mppx = 0.0254f / xdpi, mppy = 0.0254f / ydpi;
            ptx = mppx / qr[0] * fix;
            pty = mppy / qr[0] * fix;
            float ipdPx = qr[1] / mppx;
            cxL = eyeW - ipdPx / 2f;
            cxR = ipdPx / 2f;
            float trayPx = qr[2] / mppy;
            int align = (int) qr[3];
            cy = align == 0 ? trayPx : (align == 2 ? eyeH - trayPx : eyeH / 2f);
        }
        cxL += gx * eyeW;
        cxR += gx * eyeW;
        cy += gy * eyeH;
        float r0 = Math.min(eyeW * ptx, eyeH * pty) / 2f;
        float base = r0 * (1f + k1 * r0 * r0 + k2 * r0 * r0 * r0 * r0);
        return new float[]{ptx, pty, cy, cxL, cxR, base};
    }

    private void eye(int x, int w, float cx, float cy) {
        GLES20.glViewport(x, 0, w, vh);
        GLES20.glUniform2f(uCenter, cx, cy);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
    }

    void setIpd(float v) { ipd = v; }
    void setOffset(float x, float y) { gx = x; gy = y; }
    void setMode(int m) { calibMode = m; }
    void setDisplayMode(int m) { displayMode = m; }
    void setWinHands(boolean on) { winHands = on; }
    void setWinterMode(boolean on) { spatial.setWinterMode(on); }
    void setNeedCamGrab(boolean on) { needCamGrab = on; }
    void setVrGesturesEnabled(boolean on) { vrGesturesEnabled = on; }
    void requestScreenshot(ShotCallback scb) { pendingShotCb = scb; }
    void setWinMonoPreview(boolean on) { winMonoPreview = on; }
    void setHasGamepad(boolean on) { hasGamepad = on; }
    void setCtrlBadge(String b) { ctrlBadge = b == null ? "" : b; }
    void setVrCursor(boolean visible, float nx, float ny, boolean pressed) {
        vrCurX = nx; vrCurY = ny; vrCurState = visible ? (pressed ? 2f : 1f) : 0f;
    }
    void setCamZoom(float z) { camZoom = z; }
    void setScreenRecorder(GlScreenRecorder r, boolean singleEye) { screenRecorder = r; recSingleEye = singleEye; }

    void release() {
        grabber.release();
        spatial.release();
        if (surface != null) surface.release();
        if (st != null) st.release();
        if (camSurface != null) camSurface.release();
        if (camSt != null) camSt.release();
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
