package com.cardboardsbs;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Typeface;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.BatteryManager;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.opengl.Matrix;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * 3D OpenGL ES 2.0 сцена CardboardSBS 2.3 (Quest Edition + 6DOF):
 * - Белая минималистичная комната с панорамными окнами справа, светлым полом, бликом и тенью под окном.
 * - Смешанная реальность (MR): 3D-плоскость камеры с точным cover-заполнением всего глаза без чёрных полей и искажения пропорций.
 * - Парящее окно с 4 угловыми ручками Quest, белой полосой переноса, 6-кнопочной панелью и крупной строкой телеметрии.
 * - 6DOF-визуализация рук, совпадающая пиксель-в-пиксель с реальными руками в MR-камере, + 3D-лазер геймпада.
 */
final class SpatialSceneRenderer {

    private static final String ROOM_VS =
            "attribute vec3 aPos;\n" +
            "attribute vec3 aNorm;\n" +
            "uniform mat4 uMVP;\n" +
            "varying vec3 vWorldPos;\n" +
            "varying vec3 vNormal;\n" +
            "void main(){\n" +
            "  vWorldPos = aPos;\n" +
            "  vNormal = aNorm;\n" +
            "  gl_Position = uMVP * vec4(aPos, 1.0);\n" +
            "}\n";

    private static final String ROOM_FS =
            "precision highp float;\n" +
            "varying vec3 vWorldPos;\n" +
            "varying vec3 vNormal;\n" +
            "uniform vec3 uWinCenter;\n" +
            "uniform vec2 uWinSize;\n" +
            "void main(){\n" +
            "  vec3 p = vWorldPos;\n" +
            "  vec3 n = normalize(vNormal);\n" +
            "  vec3 halfExt = vec3(3.6, 1.75, 4.5);\n" +
            "  vec3 center  = vec3(0.0, 0.30, -0.9);\n" +
            "  vec3 d = halfExt - abs(p - center);\n" +
            "  float ao = 1.0;\n" +
            "  if (abs(n.y) > 0.5) {\n" +
            "    ao *= smoothstep(0.0, 0.85, d.x) * 0.14 + 0.86;\n" +
            "    ao *= smoothstep(0.0, 0.85, d.z) * 0.14 + 0.86;\n" +
            "  } else if (abs(n.x) > 0.5) {\n" +
            "    ao *= smoothstep(0.0, 0.75, d.y) * 0.16 + 0.84;\n" +
            "    ao *= smoothstep(0.0, 0.85, d.z) * 0.14 + 0.86;\n" +
            "  } else {\n" +
            "    ao *= smoothstep(0.0, 0.75, d.y) * 0.16 + 0.84;\n" +
            "    ao *= smoothstep(0.0, 0.85, d.x) * 0.14 + 0.86;\n" +
            "  }\n" +
            "  float dayGrad = smoothstep(-3.6, 3.6, p.x);\n" +
            "  if (p.x > 3.52) {\n" +
            "    if (p.z > -4.85 && p.z < 2.55 && p.y > -1.38 && p.y < 1.55) {\n" +
            "      float u = (p.z + 4.85) / 7.40;\n" +
            "      float v = (p.y + 1.38) / 2.93;\n" +
            "      float frameV = min(abs(fract(u * 4.0) - 0.5), min(u, 1.0 - u) * 4.0);\n" +
            "      float barH   = abs(v - 0.74);\n" +
            "      float outerH = min(v, 1.0 - v);\n" +
            "      float mullion = step(frameV, 0.032) + step(barH, 0.022) + step(outerH, 0.024);\n" +
            "      vec3 glass = mix(vec3(0.985, 0.992, 1.0), vec3(1.0, 1.0, 0.995), smoothstep(0.0, 1.0, v));\n" +
            "      vec3 frame = vec3(0.79, 0.81, 0.83) * ao;\n" +
            "      gl_FragColor = vec4(mullion > 0.5 ? frame : glass, 1.0);\n" +
            "      return;\n" +
            "    }\n" +
            "    gl_FragColor = vec4(vec3(0.84, 0.855, 0.875) * ao, 1.0);\n" +
            "    return;\n" +
            "  }\n" +
            "  if (p.y < -1.40) {\n" +
            "    vec3 baseFloor = mix(vec3(0.79, 0.805, 0.825), vec3(0.89, 0.90, 0.91), dayGrad);\n" +
            "    float winRefl = smoothstep(-0.8, 3.4, p.x) * smoothstep(-5.0, -3.5, p.z) * smoothstep(3.0, 1.8, p.z);\n" +
            "    float panes = 0.85 + 0.15 * smoothstep(0.03, 0.10, abs(fract((p.z + 4.85) / 7.40 * 4.0) - 0.5));\n" +
            "    baseFloor += vec3(0.11, 0.11, 0.10) * winRefl * panes;\n" +
            "    vec2 sd = (p.xz - uWinCenter.xz) / vec2(uWinSize.x * 0.72 + 0.35, 0.95);\n" +
            "    float winShadow = 1.0 - 0.16 * exp(-dot(sd, sd) * 1.8);\n" +
            "    gl_FragColor = vec4(baseFloor * ao * winShadow, 1.0);\n" +
            "    return;\n" +
            "  }\n" +
            "  vec3 col;\n" +
            "  if (p.y > 2.00) {\n" +
            "    col = mix(vec3(0.86, 0.87, 0.89), vec3(0.95, 0.955, 0.965), dayGrad);\n" +
            "  } else if (p.z < -5.32) {\n" +
            "    col = mix(vec3(0.86, 0.87, 0.89), vec3(0.95, 0.955, 0.96), dayGrad);\n" +
            "  } else {\n" +
            "    col = mix(vec3(0.87, 0.88, 0.90), vec3(0.93, 0.935, 0.945), smoothstep(-5.4, 2.0, p.z) * 0.4 + 0.4);\n" +
            "  }\n" +
            "  gl_FragColor = vec4(col * ao, 1.0);\n" +
            "}\n";

    private static final String SHELL_ROOM_FS =
            "precision highp float;\n" +
            "varying vec3 vWorldPos;\n" +
            "varying vec3 vNormal;\n" +
            "uniform vec3 uTopCol;\n" +
            "uniform vec3 uMidCol;\n" +
            "uniform vec3 uBotCol;\n" +
            "void main(){\n" +
            "  vec3 p = vWorldPos;\n" +
            "  float h = clamp((p.y + 1.45) / 3.50, 0.0, 1.0);\n" +
            "  vec3 col;\n" +
            "  if (h < 0.35) {\n" +
            "    col = mix(uBotCol, uMidCol, smoothstep(0.0, 0.35, h));\n" +
            "  } else {\n" +
            "    col = mix(uMidCol, uTopCol, smoothstep(0.35, 1.0, h));\n" +
            "  }\n" +
            "  float radial = smoothstep(5.5, 0.5, length(p.xz));\n" +
            "  col *= (0.86 + 0.14 * radial);\n" +
            "  gl_FragColor = vec4(col, 1.0);\n" +
            "}\n";

    private static final String OES_VS =
            "attribute vec3 aPos;\n" +
            "attribute vec2 aUV;\n" +
            "uniform mat4 uMVP;\n" +
            "varying vec2 vUV;\n" +
            "void main(){\n" +
            "  vUV = aUV;\n" +
            "  gl_Position = uMVP * vec4(aPos, 1.0);\n" +
            "}\n";

    private static final String OES_FS =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision highp float;\n" +
            "varying vec2 vUV;\n" +
            "uniform samplerExternalOES uTex;\n" +
            "uniform mat4 uTexMat;\n" +
            "uniform float uCornerRadius;\n" +
            "uniform float uAspect;\n" +
            "void main(){\n" +
            "  if (uCornerRadius > 0.001) {\n" +
            "    vec2 p = (vUV - 0.5) * vec2(uAspect, 1.0);\n" +
            "    vec2 b = vec2(0.5 * uAspect, 0.5) - vec2(uCornerRadius);\n" +
            "    float d = length(max(abs(p) - b, 0.0)) - uCornerRadius;\n" +
            "    if (d > 0.0) discard;\n" +
            "  }\n" +
            "  vec2 uv = (uTexMat * vec4(vUV, 0.0, 1.0)).xy;\n" +
            "  gl_FragColor = texture2D(uTex, uv);\n" +
            "}\n";

    private static final String CAM3D_FS =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision highp float;\n" +
            "varying vec2 vUV;\n" +
            "uniform samplerExternalOES uTex;\n" +
            "uniform mat4 uTexMat;\n" +
            "uniform int uRot;\n" +
            "void main(){\n" +
            "  vec2 u = vUV;\n" +
            "  vec2 r;\n" +
            "  if (uRot == 180) r = vec2(1.0 - u.x, 1.0 - u.y);\n" +
            "  else if (uRot == 90) r = vec2(1.0 - u.y, u.x);\n" +
            "  else if (uRot == 270) r = vec2(u.y, 1.0 - u.x);\n" +
            "  else r = u;\n" +
            "  vec2 t = (uTexMat * vec4(r, 0.0, 1.0)).xy;\n" +
            "  gl_FragColor = texture2D(uTex, t);\n" +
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
            "void main(){\n" +
            "  gl_Position = uMVP * vec4(aPos, 1.0);\n" +
            "  gl_PointSize = uPointSize;\n" +
            "}\n";

    private static final String FLAT_FS =
            "precision highp float;\n" +
            "uniform vec4 uColor;\n" +
            "uniform float uRoundPoint;\n" +
            "void main(){\n" +
            "  if (uRoundPoint > 0.5) {\n" +
            "    vec2 d = gl_PointCoord - 0.5;\n" +
            "    float r = length(d);\n" +
            "    if (r > 0.5) discard;\n" +
            "    float a = smoothstep(0.5, 0.25, r);\n" +
            "    gl_FragColor = vec4(uColor.rgb, uColor.a * a);\n" +
            "    return;\n" +
            "  }\n" +
            "  gl_FragColor = uColor;\n" +
            "}\n";

    private static final String ROUND_FS =
            "precision highp float;\n" +
            "varying vec2 vUV;\n" +
            "uniform vec4 uColor;\n" +
            "uniform vec4 uBorderColor;\n" +
            "uniform float uAspect;\n" +
            "uniform float uRadius;\n" +
            "uniform float uBorder;\n" +
            "void main(){\n" +
            "  vec2 p = (vUV - 0.5) * vec2(uAspect, 1.0);\n" +
            "  vec2 b = vec2(0.5 * uAspect, 0.5) - vec2(uRadius);\n" +
            "  float d = length(max(abs(p) - b, 0.0)) - uRadius;\n" +
            "  if (d > 0.0) discard;\n" +
            "  float edge = smoothstep(0.0, -0.008, d);\n" +
            "  float isBorder = smoothstep(-uBorder - 0.005, -uBorder + 0.005, d);\n" +
            "  vec4 col = mix(uColor, uBorderColor, isBorder);\n" +
            "  gl_FragColor = vec4(col.rgb, col.a * edge);\n" +
            "}\n";

    // Программы
    private int pRoom, pShellRoom, pOes, pCam3d, pTex2d, pFlat, pRound;

    private int fbo = 0, fboTex = 0, fboDepth = 0;
    private int fboW = 0, fboH = 0;

    private int toolbarTex = 0;
    private String lastTbKey = "";
    private int shellLauncherTex = 0;
    private int shellMediaTex = 0;
    private int shellSettingsTex = 0;
    private int shellModalTex = 0;
    private int shellDockTex = 0;
    private String lastDockKey = "";
    private String lastModalKey = "";
    private int shellWallpaperTex = 0;
    private String loadedWallpaperKey = "__INIT__";

    private FloatBuffer roomBuf;
    private int roomVertCount;
    private FloatBuffer dynQuadPos;
    private FloatBuffer dynQuadUv;
    private FloatBuffer dynLines;
    private final float[] lineScratch = new float[256 * 3];

    private final float[] viewMat = new float[16];
    private final float[] projMat = new float[16];
    private final float[] vpMat = new float[16];
    private final float[] mvpMat = new float[16];
    private final float[] camToRoom = new float[9];
    private final float[] headPos = new float[3];

    private Context appCtx;
    private ControllerMesh gearvrMesh;
    private ControllerMesh daydreamMesh;
    private ControllerMesh joyconMesh;
    private final WinterScene3D winter3d = new WinterScene3D();
    private volatile boolean winterMode = true;
    private final float[] touchDotLocal = new float[4];
    private final float[] touchDotWorld = new float[4];
    private HandTracker.Snapshot frameHandSnap;
    float visCamTanX = 1.25f;
    float visCamTanY = 0.94f;

    void setContext(Context c) {
        appCtx = c != null ? c.getApplicationContext() : null;
        if (appCtx != null) winterMode = Prefs.winterMode(appCtx);
    }
    void setWinterMode(boolean on) {
        if (winterMode != on) { winterMode = on; lastDockKey = ""; lastTbKey = ""; lastModalKey = ""; }
    }

    void initGl() {
        pRoom  = link(ROOM_VS, ROOM_FS);
        pShellRoom = link(ROOM_VS, SHELL_ROOM_FS);
        pOes   = link(OES_VS, OES_FS);
        pCam3d = link(OES_VS, CAM3D_FS);
        pTex2d = link(OES_VS, TEX2D_FS);
        pFlat  = link(FLAT_VS, FLAT_FS);
        pRound = link(OES_VS, ROUND_FS);

        buildRoomGeometry();

        dynQuadPos = ByteBuffer.allocateDirect(4 * 3 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        dynQuadUv = allocFloats(new float[]{0, 0, 1, 0, 0, 1, 1, 1});
        dynLines = ByteBuffer.allocateDirect(lineScratch.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();

        int[] t = new int[6];
        GLES20.glGenTextures(6, t, 0);
        toolbarTex = t[0];
        shellLauncherTex = t[1];
        shellMediaTex = t[2];
        shellSettingsTex = t[3];
        shellModalTex = t[4];
        shellDockTex = t[5];
        for (int tid : t) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tid);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        }

        winter3d.initGl();
        ControllerMesh.initProgram();
        if (appCtx != null) {
            gearvrMesh = ControllerMesh.load(appCtx, "gearvr.c3m", "gearvr.jpg");
            daydreamMesh = ControllerMesh.load(appCtx, "daydream.c3m", "daydream.jpg");
            joyconMesh = ControllerMesh.load(appCtx, "joycon.c3m", "joycon.jpg");
        }
    }

    int getFboTexture() { return fboTex; }

    void ensureFbo(int w, int h) {
        w = Math.max(256, Math.min(1280, w));
        h = Math.max(256, Math.min(1280, h));
        if (fbo != 0 && fboW == w && fboH == h) return;
        releaseFbo();
        fboW = w; fboH = h;

        int[] ids = new int[1];
        GLES20.glGenFramebuffers(1, ids, 0);
        fbo = ids[0];
        GLES20.glGenTextures(1, ids, 0);
        fboTex = ids[0];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTex);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        GLES20.glGenRenderbuffers(1, ids, 0);
        fboDepth = ids[0];
        GLES20.glBindRenderbuffer(GLES20.GL_RENDERBUFFER, fboDepth);
        GLES20.glRenderbufferStorage(GLES20.GL_RENDERBUFFER, GLES20.GL_DEPTH_COMPONENT16, w, h);

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, fboTex, 0);
        GLES20.glFramebufferRenderbuffer(GLES20.GL_FRAMEBUFFER, GLES20.GL_DEPTH_ATTACHMENT,
                GLES20.GL_RENDERBUFFER, fboDepth);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
    }

    /**
     * Вычисляет cover-масштаб камеры (100% заполнение обзора глаза без чёрных рамок и без искажения пропорций)
     * и обновляет логику окна и рук 1 раз за кадр.
     */
    void beginFrame(SpatialHeadTracker head, HandTracker handTracker, SpatialWindowState win,
                    boolean handsEnabled, boolean hasGamepad,
                    float eyeTanX, float eyeTanY, float camAspect, float camZoom, int camRotDeg) {
        if (head != null) {
            head.getCameraToRoom(camToRoom);
            head.getHeadPos(headPos);
        } else {
            camToRoom[0]=1; camToRoom[1]=0; camToRoom[2]=0;
            camToRoom[3]=0; camToRoom[4]=1; camToRoom[5]=0;
            camToRoom[6]=0; camToRoom[7]=0; camToRoom[8]=1;
            headPos[0] = headPos[1] = headPos[2] = 0f;
        }

        boolean swap = (camRotDeg == 90 || camRotDeg == 270);
        float cAsp = Math.max(0.45f, Math.min(2.4f, camAspect));
        float effAsp = swap ? (1f / cAsp) : cAsp;

        // Cover-заполнение: плоскость камеры полностью закрывает глаз и сохраняет точные пропорции effAsp!
        float coverHy = Math.max(eyeTanY, eyeTanX / effAsp) * Math.max(1f, camZoom) * 1.02f;
        float coverHx = coverHy * effAsp;
        visCamTanX = coverHx;
        visCamTanY = coverHy;

        if (winterMode) winter3d.updateFrame();
        frameHandSnap = (handTracker != null && handsEnabled) ? handTracker.sampleInterpolated() : null;
        if (win != null) {
            win.update(camToRoom, headPos, frameHandSnap, handsEnabled, hasGamepad, visCamTanX, visCamTanY);
        }
    }

    void renderEye(boolean toFbo, int vpX, int vpY, int vpW, int vpH,
                   float eyeOffsetX, float eyeTanX, float eyeTanY,
                   boolean isMr, boolean camReady, int camTex, float[] camTexMat, int camRotDeg,
                   int appTex, float[] appTexMat,
                   SpatialHeadTracker head, HandTracker handTracker, SpatialWindowState win,
                   boolean handsEnabled, String statusBadge, boolean isRec, String recLabel, boolean isTorch) {
        if (toFbo) {
            ensureFbo(vpW, vpH);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
            GLES20.glViewport(0, 0, fboW, fboH);
        } else {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            GLES20.glViewport(vpX, vpY, vpW, vpH);
        }

        if (isMr) {
            GLES20.glClearColor(0.05f, 0.06f, 0.08f, 1f);
        } else {
            GLES20.glClearColor(0.90f, 0.91f, 0.93f, 1f);
        }
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);

        float near = 0.08f, far = 30f;
        Matrix.frustumM(projMat, 0, -eyeTanX * near, eyeTanX * near, -eyeTanY * near, eyeTanY * near, near, far);
        if (head != null) head.getViewMatrix(viewMat, eyeOffsetX);
        else {
            Matrix.setIdentityM(viewMat, 0);
            viewMat[12] = -eyeOffsetX;
        }
        Matrix.multiplyMM(vpMat, 0, projMat, 0, viewMat, 0);

        if (isMr && camReady) {
            GLES20.glDisable(GLES20.GL_DEPTH_TEST);
            drawCamera3DPlane(camTex, camTexMat, camRotDeg, eyeOffsetX);
        } else {
            GLES20.glEnable(GLES20.GL_DEPTH_TEST);
            drawWhiteRoom(win);
        }

        GLES20.glEnable(GLES20.GL_DEPTH_TEST);
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        if (winterMode) {
            winter3d.draw(vpMat, isMr);
        }
        if (win != null) {
            drawFloatingWindow(win, appTex, appTexMat, isMr, statusBadge, isRec, recLabel, isTorch);
        }

        if (win != null) {
            if (win.ctrlModelVisible) {
                GLES20.glEnable(GLES20.GL_DEPTH_TEST);
                drawController3D(win);
            }
            GLES20.glDisable(GLES20.GL_DEPTH_TEST);
            if (handsEnabled && frameHandSnap != null) {
                drawHandsAndRays(frameHandSnap, win, isMr);
            }
            if (win.padRayVisible) {
                drawGamepadLaser(win);
            }
        }

        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        if (toFbo) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        }
    }

    void beginShellFrame(SpatialHeadTracker head, HandTracker handTracker, ShellWorkspace ws,
                         boolean handsEnabled, boolean hasGamepad,
                         float eyeTanX, float eyeTanY, float camAspect, float camZoom, int camRotDeg,
                         boolean isMr, boolean isRec, boolean isTorch) {
        if (head != null) {
            head.getCameraToRoom(camToRoom);
            head.getHeadPos(headPos);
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

        if (winterMode) winter3d.updateFrame();
        frameHandSnap = (handTracker != null && handsEnabled) ? handTracker.sampleInterpolated() : null;
        if (ws != null) {
            ws.update(camToRoom, headPos, frameHandSnap, handsEnabled, hasGamepad, visCamTanX, visCamTanY, isMr, isRec, isTorch);
            Bitmap lb = ws.launcher.renderIfDirty();
            if (lb != null && shellLauncherTex != 0) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, shellLauncherTex);
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, lb, 0);
            }
            if (!ws.mediaWin.minimized) {
                Bitmap mb = ws.mediaPlayer.renderIfDirty();
                if (mb != null && shellMediaTex != 0) {
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, shellMediaTex);
                    GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, mb, 0);
                }
            }
            if (!ws.settingsWin.minimized) {
                Bitmap sb = ws.settingsPanel.renderIfDirty();
                if (sb != null && shellSettingsTex != 0) {
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, shellSettingsTex);
                    GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, sb, 0);
                }
            }
            ensureShellWallpaperLoaded(ws.config);
        }
    }

    private void ensureShellWallpaperLoaded(ShellConfig cfg) {
        String key = cfg != null ? cfg.currentWallpaperKey() : "";
        if (key.equals(loadedWallpaperKey)) return;
        loadedWallpaperKey = key;
        if (key.isEmpty() || cfg == null) {
            if (shellWallpaperTex != 0) {
                GLES20.glDeleteTextures(1, new int[]{shellWallpaperTex}, 0);
                shellWallpaperTex = 0;
            }
            return;
        }
        Bitmap wp = cfg.loadWallpaperBitmap();
        if (wp == null) return;
        if (shellWallpaperTex == 0) {
            int[] id = new int[1];
            GLES20.glGenTextures(1, id, 0);
            shellWallpaperTex = id[0];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, shellWallpaperTex);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        } else {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, shellWallpaperTex);
        }
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, wp, 0);
        wp.recycle();
    }

    void renderShellEye(boolean toFbo, int vpX, int vpY, int vpW, int vpH,
                        float eyeOffsetX, float eyeTanX, float eyeTanY,
                        boolean isMr, boolean camReady, int camTex, float[] camTexMat, int camRotDeg,
                        int mediaVideoTex, float[] mediaVideoMat,
                        SpatialHeadTracker head, ShellWorkspace ws,
                        boolean handsEnabled, String ctrlBadge, boolean isRec, String recLabel) {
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
        } else {
            int rt = ws != null ? ws.config.roomMid : 0xFFD8AA84;
            GLES20.glClearColor(Color.red(rt) / 255f, Color.green(rt) / 255f, Color.blue(rt) / 255f, 1f);
        }
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);

        float near = 0.08f, far = 30f;
        Matrix.frustumM(projMat, 0, -eyeTanX * near, eyeTanX * near, -eyeTanY * near, eyeTanY * near, near, far);
        if (head != null) head.getViewMatrix(viewMat, eyeOffsetX);
        else {
            Matrix.setIdentityM(viewMat, 0);
            viewMat[12] = -eyeOffsetX;
        }
        Matrix.multiplyMM(vpMat, 0, projMat, 0, viewMat, 0);

        if (isMr && camReady) {
            GLES20.glDisable(GLES20.GL_DEPTH_TEST);
            drawCamera3DPlane(camTex, camTexMat, camRotDeg, eyeOffsetX);
        } else {
            GLES20.glEnable(GLES20.GL_DEPTH_TEST);
            drawShellRoom(ws != null ? ws.config : null);
        }

        if (ws != null) {
            GLES20.glEnable(GLES20.GL_DEPTH_TEST);
            GLES20.glEnable(GLES20.GL_BLEND);
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);

            if (winterMode) {
                winter3d.draw(vpMat, isMr);
            }
            List<ShellWindow> wins = ws.getVisibleWindowsSorted();
            for (ShellWindow w : wins) {
                drawShellWindow(ws, w, mediaVideoTex, mediaVideoMat);
            }
            drawShellDock(ws, isMr, isRec, recLabel, ctrlBadge);
            if (ws.isModalOpen()) {
                drawShellModal(ws);
            }

            if (ws.ctrlModelVisible) {
                GLES20.glEnable(GLES20.GL_DEPTH_TEST);
                drawShellController3D(ws);
            }
            GLES20.glDisable(GLES20.GL_DEPTH_TEST);
            if (handsEnabled && frameHandSnap != null) {
                drawShellHandsAndRays(frameHandSnap, ws, isMr);
            }
            if (ws.padRayVisible) {
                drawShellLaser(ws);
            }
        }

        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        if (toFbo) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        }
    }

    private void drawShellRoom(ShellConfig cfg) {
        int cTop = cfg != null ? cfg.roomTop : 0xFFE8C098;
        int cMid = cfg != null ? cfg.roomMid : 0xFFD8AA84;
        int cBot = cfg != null ? cfg.roomBottom : 0xFF251C2C;
        GLES20.glUseProgram(pShellRoom);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pShellRoom, "uMVP"), 1, false, vpMat, 0);
        GLES20.glUniform3f(GLES20.glGetUniformLocation(pShellRoom, "uTopCol"),
                Color.red(cTop) / 255f, Color.green(cTop) / 255f, Color.blue(cTop) / 255f);
        GLES20.glUniform3f(GLES20.glGetUniformLocation(pShellRoom, "uMidCol"),
                Color.red(cMid) / 255f, Color.green(cMid) / 255f, Color.blue(cMid) / 255f);
        GLES20.glUniform3f(GLES20.glGetUniformLocation(pShellRoom, "uBotCol"),
                Color.red(cBot) / 255f, Color.green(cBot) / 255f, Color.blue(cBot) / 255f);

        int aPos = GLES20.glGetAttribLocation(pShellRoom, "aPos");
        int aNorm = GLES20.glGetAttribLocation(pShellRoom, "aNorm");
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glEnableVertexAttribArray(aNorm);
        roomBuf.position(0);
        GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 6 * 4, roomBuf);
        roomBuf.position(3);
        GLES20.glVertexAttribPointer(aNorm, 3, GLES20.GL_FLOAT, false, 6 * 4, roomBuf);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, roomVertCount);
        GLES20.glDisableVertexAttribArray(aNorm);

        // Если в .zip оболочке заданы обои (wallpaper.jpg), мягко проецируем их на заднюю стену комнаты
        if (shellWallpaperTex != 0) {
            GLES20.glEnable(GLES20.GL_BLEND);
            GLES20.glUseProgram(pTex2d);
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pTex2d, "uMVP"), 1, false, vpMat, 0);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, shellWallpaperTex);
            drawLocalQuad(pTex2d, -3.55f, -1.42f, 3.55f, 2.02f, -5.35f);
        }
    }

    private void drawShellWindow(ShellWorkspace ws, ShellWindow w, int mediaVideoTex, float[] mediaVideoMat) {
        Matrix.multiplyMM(mvpMat, 0, vpMat, 0, w.modelMat, 0);
        float hw = w.halfW(), hh = w.halfH(), bz = ShellWindow.BEZEL;
        boolean isFoc = (w == ws.focusedWin);
        int ac = ws.config.accent;
        float ar = Color.red(ac) / 255f, ag = Color.green(ac) / 255f, ab = Color.blue(ac) / 255f;

        if (w.kind == ShellWindow.KIND_APP) {
            float br = isFoc ? ar : (w.hovered ? 0.85f : 0.45f);
            float bg = isFoc ? ag : (w.hovered ? 0.92f : 0.55f);
            float bb = isFoc ? ab : (w.hovered ? 0.96f : 0.62f);
            drawRoundCard(mvpMat, -(hw + bz), -(hh + bz), hw + bz, hh + bz, -0.004f,
                    0.03f, 0.08f, 0.08f, 0.92f,
                    br, bg, bb, isFoc ? 0.90f : 0.48f, 0.042f, 0.011f);
        }

        if (w.kind == ShellWindow.KIND_LAUNCHER) {
            GLES20.glUseProgram(pTex2d);
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pTex2d, "uMVP"), 1, false, mvpMat, 0);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, shellLauncherTex);
            drawLocalQuad(pTex2d, -hw, -hh, hw, hh, 0.0f);
        } else if (w.kind == ShellWindow.KIND_MEDIA) {
            if (ws.mediaPlayer.isVideoSurfaceActive() && mediaVideoTex != 0 && mediaVideoMat != null) {
                GLES20.glUseProgram(pOes);
                GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pOes, "uMVP"), 1, false, mvpMat, 0);
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, mediaVideoTex);
                GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pOes, "uTexMat"), 1, false, mediaVideoMat, 0);
                GLES20.glUniform1f(GLES20.glGetUniformLocation(pOes, "uCornerRadius"), 0.025f);
                GLES20.glUniform1f(GLES20.glGetUniformLocation(pOes, "uAspect"), w.width / Math.max(0.1f, w.height()));
                drawLocalQuad(pOes, -hw, -hh, hw, hh, -0.002f);
            }
            GLES20.glUseProgram(pTex2d);
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pTex2d, "uMVP"), 1, false, mvpMat, 0);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, shellMediaTex);
            drawLocalQuad(pTex2d, -hw, -hh, hw, hh, 0.001f);
        } else if (w.kind == ShellWindow.KIND_SETTINGS) {
            GLES20.glUseProgram(pTex2d);
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pTex2d, "uMVP"), 1, false, mvpMat, 0);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, shellSettingsTex);
            drawLocalQuad(pTex2d, -hw, -hh, hw, hh, 0.0f);
        } else if (w.oesTexId != 0) {
            GLES20.glUseProgram(pOes);
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pOes, "uMVP"), 1, false, mvpMat, 0);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, w.oesTexId);
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pOes, "uTexMat"), 1, false, w.texMat, 0);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(pOes, "uCornerRadius"), 0.025f);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(pOes, "uAspect"), w.width / Math.max(0.1f, w.height()));
            drawLocalQuad(pOes, -hw, -hh, hw, hh, 0.0f);
        }

        // 4 угловые ручки изменения размера
        drawShellCornerBrackets(w, hw + bz + 0.022f, hh + bz + 0.022f, ar, ag, ab);

        // Нижняя плашка окна (как на фото: название слева + ◁ / ··· / [ ] / — / × справа)
        updateWindowChromeTexture(ws.config, w, isFoc);
        if (w.chromeTexId != 0) {
            float cw = w.chromeHalfW();
            GLES20.glUseProgram(pTex2d);
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pTex2d, "uMVP"), 1, false, mvpMat, 0);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, w.chromeTexId);
            drawLocalQuad(pTex2d, -cw, -hh + ShellWindow.CHROME_Y0, +cw, -hh + ShellWindow.CHROME_Y1, 0.002f);
        }

        // Курсоры, попавшие именно в это окно
        for (int i = 0; i < 3; i++) {
            if (!ws.cursorHit[i] || ws.cursorHitWin[i] != w) continue;
            drawShellCursor(mvpMat, ws.cursorLocalX[i], ws.cursorLocalY[i],
                    i == ShellWorkspace.SLOT_PAD, ws.cursorPinch[i], ws.cursorStrength[i], ar, ag, ab);
        }
    }

    private void drawShellCornerBrackets(ShellWindow w, float cx, float cy, float ar, float ag, float ab) {
        GLES20.glUseProgram(pFlat);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pFlat, "uMVP"), 1, false, mvpMat, 0);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pFlat, "uRoundPoint"), 0f);
        int uCol = GLES20.glGetUniformLocation(pFlat, "uColor");
        int aPos = GLES20.glGetAttribLocation(pFlat, "aPos");
        GLES20.glEnableVertexAttribArray(aPos);
        float len = 0.068f;
        float[][] corners = {{-cx, +cy, +1, -1}, {+cx, +cy, -1, -1}, {-cx, -cy, +1, +1}, {+cx, -cy, -1, +1}};
        for (int i = 0; i < 4; i++) {
            float x = corners[i][0], y = corners[i][1], dx = corners[i][2], dy = corners[i][3];
            boolean hi = (w.hoveredCorner == i);
            float[] segs = {x, y, 0.003f, x + dx * len, y, 0.003f, x, y, 0.003f, x, y + dy * len, 0.003f};
            dynLines.clear();
            dynLines.put(segs).position(0);
            GLES20.glLineWidth(hi ? 9f : 4.5f);
            GLES20.glUniform4f(uCol, hi ? ar : 0.90f, hi ? ag : 0.96f, hi ? ab : 0.95f, hi ? 0.98f : 0.62f);
            GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, dynLines);
            GLES20.glDrawArrays(GLES20.GL_LINES, 0, 4);
        }
    }

    private void updateWindowChromeTexture(ShellConfig cfg, ShellWindow w, boolean isFoc) {
        String key = w.title + "|" + w.hoveredChromeBtn + "|" + isFoc + "|" + w.isLauncher + "|" + w.expanded;
        if (w.chromeTexId != 0 && key.equals(w.lastChromeKey)) return;
        w.lastChromeKey = key;

        if (w.chromeTexId == 0) {
            int[] id = new int[1];
            GLES20.glGenTextures(1, id, 0);
            w.chromeTexId = id[0];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, w.chromeTexId);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        }

        int tw = 768, th = 84;
        Bitmap bmp = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        c.drawColor(Color.TRANSPARENT);

        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        Paint brd = new Paint(Paint.ANTI_ALIAS_FLAG);
        brd.setStyle(Paint.Style.STROKE);
        brd.setStrokeWidth(2.8f);
        Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
        txt.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));

        RectF bar = new RectF(4, 6, tw - 4, th - 6);
        bg.setColor(cfg.chromeBg);
        c.drawRoundRect(bar, 36, 36, bg);
        brd.setColor(isFoc ? cfg.panelBorder : 0x44FFFFFF);
        c.drawRoundRect(bar, 36, 36, brd);

        // Название окна слева (как "Android-приложения" на фото)
        txt.setColor(cfg.chromeText);
        txt.setTextAlign(Paint.Align.LEFT);
        txt.setTextSize(26f);
        String tName = w.title;
        if (tName.length() > 20) tName = tName.substring(0, 19) + "…";
        c.drawText(tName, 30f, th * 0.5f + 9f, txt);

        // 5 кнопок справа (доли u: [0.44..0.56]=Back, [0.56..0.67]=Move, [0.67..0.78]=Size, [0.78..0.89]=Min, [0.89..1.0]=Close)
        float[] u0 = {0.44f, 0.56f, 0.67f, 0.78f, 0.89f};
        float[] u1 = {0.56f, 0.67f, 0.78f, 0.89f, 0.99f};
        String[] syms = {w.isLauncher ? "•••" : "◁", "━", w.expanded ? "▫" : "⛶", "—", "✕"};
        int[] ids = {ShellWindow.CHROME_BACK, ShellWindow.CHROME_MOVE, ShellWindow.CHROME_SIZE,
                ShellWindow.CHROME_MIN, ShellWindow.CHROME_CLOSE};

        txt.setTextAlign(Paint.Align.CENTER);
        txt.setTextSize(28f);
        for (int i = 0; i < 5; i++) {
            RectF r = new RectF(u0[i] * tw + 4f, 14f, u1[i] * tw - 4f, th - 14f);
            boolean hi = (w.hoveredChromeBtn == ids[i]) || (i == 1 && w.moveBarHovered && w.hoveredChromeBtn == ShellWindow.CHROME_MOVE);
            if (hi) {
                bg.setColor(ids[i] == ShellWindow.CHROME_CLOSE ? cfg.closeBtn : cfg.accent);
                c.drawRoundRect(r, 24f, 24f, bg);
                txt.setColor(0xFF061614);
            } else if (ids[i] == ShellWindow.CHROME_CLOSE) {
                bg.setColor(0x33E54B5C);
                c.drawRoundRect(r, 24f, 24f, bg);
                txt.setColor(0xFFFFB4BC);
            } else {
                txt.setColor(cfg.chromeText);
            }
            c.drawText(syms[i], r.centerX(), r.centerY() + 10f, txt);
        }

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, w.chromeTexId);
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0);
        bmp.recycle();
    }

    private void drawShellDock(ShellWorkspace ws, boolean isMr, boolean isRec, String recLabel, String ctrlBadge) {
        updateShellDockTexture(ws, isMr, isRec, recLabel, ctrlBadge);
        Matrix.multiplyMM(mvpMat, 0, vpMat, 0, ws.dockModelMat, 0);
        float hw = ShellWorkspace.DOCK_W * 0.5f;
        float hh = ws.currentDockH() * 0.5f;

        GLES20.glUseProgram(pTex2d);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pTex2d, "uMVP"), 1, false, mvpMat, 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, shellDockTex);
        drawLocalQuad(pTex2d, -hw, -hh, +hw, +hh, 0.0f);

        int ac = ws.config.accent;
        float ar = Color.red(ac) / 255f, ag = Color.green(ac) / 255f, ab = Color.blue(ac) / 255f;
        for (int i = 0; i < 3; i++) {
            if (!ws.cursorHit[i] || !ws.cursorHitDock[i]) continue;
            drawShellCursor(mvpMat, ws.cursorLocalX[i], ws.cursorLocalY[i],
                    i == ShellWorkspace.SLOT_PAD, ws.cursorPinch[i], ws.cursorStrength[i], ar, ag, ab);
        }
    }

    private void drawShellModal(ShellWorkspace ws) {
        updateShellModalTexture(ws);
        if (shellModalTex == 0) return;
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        Matrix.multiplyMM(mvpMat, 0, vpMat, 0, ws.modalModelMat, 0);
        float hw = ShellWorkspace.MODAL_W * 0.5f, hh = ShellWorkspace.MODAL_H * 0.5f;

        GLES20.glUseProgram(pTex2d);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pTex2d, "uMVP"), 1, false, mvpMat, 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, shellModalTex);
        drawLocalQuad(pTex2d, -hw, -hh, +hw, +hh, 0.0f);

        int ac = ws.config.accent;
        float ar = Color.red(ac) / 255f, ag = Color.green(ac) / 255f, ab = Color.blue(ac) / 255f;
        for (int i = 0; i < 3; i++) {
            if (!ws.cursorHit[i] || !ws.cursorHitModal[i]) continue;
            drawShellCursor(mvpMat, ws.cursorLocalX[i], ws.cursorLocalY[i],
                    i == ShellWorkspace.SLOT_PAD, ws.cursorPinch[i], ws.cursorStrength[i], ar, ag, ab);
        }
        GLES20.glEnable(GLES20.GL_DEPTH_TEST);
    }

    private void updateShellModalTexture(ShellWorkspace ws) {
        String title = ws.pauseMenuActive ? ws.pauseTitle
                : (ws.promptItem != null ? ws.promptItem.label : "");
        String key = ws.pauseMenuActive + "|" + ws.launchPromptActive + "|" + ws.deleteConfirmActive + "|" + title + "|"
                + ws.hoveredModalBtn + "|" + T.lang + "|" + ws.config.accent + "|" + winterMode;
        if (key.equals(lastModalKey)) return;
        lastModalKey = key;

        ShellConfig cfg = ws.config;
        int tw = 960, th = 512;
        Bitmap bmp = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        c.drawColor(Color.TRANSPARENT);

        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        Paint brd = new Paint(Paint.ANTI_ALIAS_FLAG);
        brd.setStyle(Paint.Style.STROKE);
        brd.setStrokeWidth(3.5f);
        Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
        txt.setTextAlign(Paint.Align.CENTER);
        txt.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));

        // Матовая тёмная карточка в стиле Oculus Go / Gear VR (как на видео!)
        bg.setColor(cfg.modalBg);
        c.drawRoundRect(new RectF(6, 6, tw - 6, th - 6), 44, 44, bg);
        brd.setColor(cfg.modalBorder);
        c.drawRoundRect(new RectF(6, 6, tw - 6, th - 6), 44, 44, brd);

        // Кнопка ✕ закрыть диалог в правом верхнем углу
        RectF closeR = new RectF(tw - 92f, 24f, tw - 24f, 92f);
        bg.setColor(ws.hoveredModalBtn == ShellWorkspace.MODAL_BTN_CANCEL ? cfg.closeBtn : 0x30FFFFFF);
        c.drawRoundRect(closeR, 34f, 34f, bg);
        txt.setColor(cfg.textPrimary);
        txt.setTextSize(30f);
        c.drawText("✕", closeR.centerX(), closeR.centerY() + 10f, txt);

        if (ws.pauseMenuActive) {
            txt.setColor(cfg.textPrimary);
            txt.setTextSize(42f);
            String t = title.length() > 26 ? title.substring(0, 25) + "…" : title;
            c.drawText(t, tw * 0.5f, 108f, txt);

            txt.setColor(cfg.textSecondary);
            txt.setTextSize(26f);
            c.drawText(T.t("Приостановлено"), tw * 0.5f, 156f, txt);

            drawCircularModalBtn(c, tw * 0.30f, 316f, 76f, "✕", T.t("Выйти"),
                    ws.hoveredModalBtn == ShellWorkspace.MODAL_BTN_LEFT, cfg.closeBtn, cfg.modalBtnBg, cfg.textPrimary);
            drawCircularModalBtn(c, tw * 0.70f, 316f, 76f, "▶", T.t("Продолжить"),
                    ws.hoveredModalBtn == ShellWorkspace.MODAL_BTN_RIGHT, cfg.accent, cfg.modalBtnBg, cfg.textPrimary);
        } else if (ws.deleteConfirmActive) {
            txt.setColor(cfg.closeBtn);
            txt.setTextSize(38f);
            c.drawText(T.t("Удалить игру?"), tw * 0.5f, 106f, txt);

            txt.setColor(cfg.textPrimary);
            txt.setTextSize(30f);
            String t = title.length() > 28 ? title.substring(0, 27) + "…" : title;
            c.drawText(t, tw * 0.5f, 160f, txt);

            drawCircularModalBtn(c, tw * 0.30f, 316f, 76f, "🗑", T.t("Удалить"),
                    ws.hoveredModalBtn == ShellWorkspace.MODAL_BTN_LEFT, cfg.closeBtn, cfg.modalBtnBg, cfg.textPrimary);
            drawCircularModalBtn(c, tw * 0.70f, 316f, 76f, "↩", T.t("Отмена"),
                    ws.hoveredModalBtn == ShellWorkspace.MODAL_BTN_RIGHT, cfg.accent, cfg.modalBtnBg, cfg.textPrimary);
        } else if (ws.launchPromptActive) {
            txt.setColor(cfg.textPrimary);
            txt.setTextSize(32f);
            c.drawText(T.t("В каком режиме вы хотите открыть приложение?"), tw * 0.5f, 96f, txt);

            txt.setColor(cfg.accent);
            txt.setTextSize(28f);
            String t = title.length() > 30 ? title.substring(0, 29) + "…" : title;
            c.drawText(t, tw * 0.5f, 144f, txt);

            drawPillModalBtn(c, 118f, 212f, 456f, 386f, "⊞", T.t("Window"),
                    ws.hoveredModalBtn == ShellWorkspace.MODAL_BTN_LEFT, cfg.accent, cfg.modalBtnBg, cfg.textPrimary);
            drawPillModalBtn(c, 504f, 212f, 842f, 386f, "◎", "VR",
                    ws.hoveredModalBtn == ShellWorkspace.MODAL_BTN_RIGHT, cfg.accentSecondary, cfg.modalBtnBg, cfg.textPrimary);

            // Кнопка удаления игры внизу карточки
            RectF delR = new RectF(tw * 0.30f, 412f, tw * 0.70f, 484f);
            boolean delHov = (ws.hoveredModalBtn == ShellWorkspace.MODAL_BTN_DELETE);
            bg.setColor(delHov ? cfg.closeBtn : 0x55E54B5C);
            c.drawRoundRect(delR, 24f, 24f, bg);
            brd.setColor(delHov ? Color.WHITE : cfg.closeBtn);
            c.drawRoundRect(delR, 24f, 24f, brd);
            txt.setColor(Color.WHITE);
            txt.setTextSize(26f);
            c.drawText("🗑 " + T.t("Удалить"), delR.centerX(), delR.centerY() + 9f, txt);
        }

        if (winterMode) {
            WinterScene3D.drawMiniGarland(c, 36f, tw - 110f, 18f, 18f, 11);
            if (ws.pauseMenuActive) {
                WinterScene3D.drawSnowCapOnCircle(c, tw * 0.30f, 316f, 76f, 18f);
                WinterScene3D.drawSnowCapOnCircle(c, tw * 0.70f, 316f, 76f, 18f);
            } else if (ws.launchPromptActive) {
                WinterScene3D.drawSnowCapOnRect(c, new RectF(118f, 212f, 456f, 386f), 18f, 1);
                WinterScene3D.drawSnowCapOnRect(c, new RectF(504f, 212f, 842f, 386f), 18f, 2);
            }
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, shellModalTex);
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0);
        bmp.recycle();
    }

    private void drawCircularModalBtn(Canvas c, float cx, float cy, float r, String sym, String label,
                                      boolean hov, int hiColor, int btnBg, int txtCol) {
        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        Paint brd = new Paint(Paint.ANTI_ALIAS_FLAG);
        brd.setStyle(Paint.Style.STROKE);
        brd.setStrokeWidth(hov ? 6f : 3f);
        Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
        txt.setTextAlign(Paint.Align.CENTER);
        txt.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));

        bg.setColor(hov ? hiColor : btnBg);
        c.drawCircle(cx, cy, r, bg);
        brd.setColor(hov ? Color.WHITE : 0x66FFFFFF);
        c.drawCircle(cx, cy, r, brd);

        txt.setColor(Color.WHITE);
        txt.setTextSize(54f);
        c.drawText(sym, cx, cy + 19f, txt);

        txt.setColor(txtCol);
        txt.setTextSize(28f);
        c.drawText(label, cx, cy + r + 48f, txt);
    }

    private void drawPillModalBtn(Canvas c, float l, float t, float r, float b, String sym, String label,
                                  boolean hov, int accent, int btnBg, int txtCol) {
        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        Paint brd = new Paint(Paint.ANTI_ALIAS_FLAG);
        brd.setStyle(Paint.Style.STROKE);
        brd.setStrokeWidth(hov ? 6f : 3f);
        Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
        txt.setTextAlign(Paint.Align.CENTER);
        txt.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));

        RectF rect = new RectF(l, t, r, b);
        bg.setColor(hov ? accent : btnBg);
        c.drawRoundRect(rect, 34f, 34f, bg);
        brd.setColor(hov ? Color.WHITE : accent);
        c.drawRoundRect(rect, 34f, 34f, brd);

        txt.setColor(hov ? 0xFF0A1418 : txtCol);
        txt.setTextSize(52f);
        c.drawText(sym, rect.centerX(), rect.centerY() - 6f, txt);
        txt.setTextSize(34f);
        c.drawText(label, rect.centerX(), rect.centerY() + 50f, txt);
    }

    private void updateShellDockTexture(ShellWorkspace ws, boolean isMr, boolean isRec, String recLabel, String ctrlBadge) {
        String clock = new SimpleDateFormat("HH:mm", Locale.US).format(new Date());
        int batt = readBatteryPct();
        boolean wifi = readWifiConnected();
        String pad = ctrlBadge == null ? "" : ctrlBadge;

        StringBuilder kb = new StringBuilder();
        kb.append(ws.uiStyle).append('|').append(ws.uniTab).append('|').append(ws.hoveredUniTab)
                .append('|').append(clock).append('|').append(batt).append('|').append(wifi).append('|').append(pad)
                .append('|').append(ws.hoveredDockIdx).append('|').append(isMr).append('|').append(isRec)
                .append('|').append(recLabel).append('|').append(T.lang).append('|').append(ws.config.dockBg).append('|').append(winterMode)
                .append('|').append(ws.dockItems.size());
        for (ShellWorkspace.DockItem it : ws.dockItems) {
            kb.append(';').append(it.kind).append(':').append(it.pkg).append(':').append(it.active).append(':').append(it.minimized);
        }
        String key = kb.toString();
        if (key.equals(lastDockKey)) return;
        lastDockKey = key;

        if (ws.uiStyle == Prefs.SHELL_UI_UNIVERSAL) {
            renderUniversalBarTexture(ws, clock, batt, wifi, pad, recLabel);
            return;
        }

        // ---- 1-й вид интерфейса: Стандартный док со строкой состояния (время, Wi-Fi, геймпад, батарея) ----
        ShellConfig cfg = ws.config;
        int tw = 1320, th = 160;
        Bitmap bmp = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        c.drawColor(Color.TRANSPARENT);

        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        Paint brd = new Paint(Paint.ANTI_ALIAS_FLAG);
        brd.setStyle(Paint.Style.STROKE);
        brd.setStrokeWidth(3f);
        Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
        txt.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        Paint bmpP = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);

        bg.setColor(cfg.dockBg);
        c.drawRoundRect(new RectF(4, 10, tw - 4, th - 10), 50, 50, bg);
        brd.setColor(cfg.dockBorder);
        c.drawRoundRect(new RectF(4, 10, tw - 4, th - 10), 50, 50, brd);

        // Левый блок: строка состояния (Время + Wi-Fi + Геймпад + Батарея)
        txt.setTextAlign(Paint.Align.LEFT);
        txt.setColor(cfg.statusBarText);
        txt.setTextSize(34f);
        if (cfg.statusShowTime) c.drawText(clock, 30f, 64f, txt);
        if (cfg.statusShowWifi) {
            txt.setColor(wifi ? cfg.accent : 0xFFFF8A80);
            txt.setTextSize(21f);
            c.drawText(wifi ? "Wi-Fi" : T.t("Офлайн"), 134f, 62f, txt);
        }
        txt.setColor(cfg.textSecondary);
        txt.setTextSize(21f);
        StringBuilder l2 = new StringBuilder();
        if (cfg.statusShowBattery) l2.append(batt).append("%");
        if (cfg.statusShowGamepad && !pad.isEmpty()) {
            if (l2.length() > 0) l2.append(" · ");
            l2.append("🎮").append(pad);
        } else {
            if (l2.length() > 0) l2.append(" · ");
            l2.append(ws.appWindows.size()).append("/").append(cfg.maxWindows);
        }
        c.drawText(l2.toString(), 30f, 110f, txt);

        bg.setColor(0x33FFFFFF);
        c.drawRect(242f, 32f, 245f, th - 32f, bg);

        int n = ws.dockItems.size();
        if (n > 0) {
            float areaX0 = tw * 0.19f;
            float areaW = tw * 0.80f;
            float slotW = areaW / n;
            float boxSz = Math.min(92f, slotW - 8f);
            txt.setTextAlign(Paint.Align.CENTER);
            for (int i = 0; i < n; i++) {
                ShellWorkspace.DockItem it = ws.dockItems.get(i);
                float cx = areaX0 + (i + 0.5f) * slotW, cy = th * 0.5f;
                RectF box = new RectF(cx - boxSz * 0.5f, cy - boxSz * 0.5f, cx + boxSz * 0.5f, cy + boxSz * 0.5f);
                boolean hov = (i == ws.hoveredDockIdx);

                if (it.kind == ShellWorkspace.DockItem.KIND_REC && it.active) bg.setColor(0xFFD92B2B);
                else if (it.kind == ShellWorkspace.DockItem.KIND_TORCH && it.active) bg.setColor(0xFFD99A18);
                else if (it.kind == ShellWorkspace.DockItem.KIND_PAUSE_MENU && it.active) bg.setColor(cfg.closeBtn);
                else bg.setColor(hov ? 0x5528DF99 : cfg.dockIconBg);
                c.drawRoundRect(box, 24f, 24f, bg);

                int bc = hov ? 0xFFFFFFFF
                        : (it.kind == ShellWorkspace.DockItem.KIND_TORCH && it.active ? 0xFFFFE082
                        : (it.active ? cfg.dockIconBorder : (it.minimized ? 0xFFFFC107 : 0x6628DF99)));
                brd.setColor(bc);
                brd.setStrokeWidth(hov || it.active ? 4f : 2.4f);
                c.drawRoundRect(box, 24f, 24f, brd);
                if (winterMode) WinterScene3D.drawSnowCapOnRect(c, box, 12f, i);

                if (it.icon != null && !it.icon.isRecycled()) {
                    c.drawBitmap(it.icon, null, new RectF(box.left + 11, box.top + 11, box.right - 11, box.bottom - 11), bmpP);
                    if (it.kind == ShellWorkspace.DockItem.KIND_WINDOW) {
                        bg.setColor(it.minimized ? 0xFFFFC107 : cfg.accent);
                        c.drawCircle(cx, box.bottom - 7f, 5.5f, bg);
                    }
                } else {
                    txt.setColor(Color.WHITE);
                    String sym = (it.kind == ShellWorkspace.DockItem.KIND_REC && it.active) ? recLabel
                            : (!it.iconSym.isEmpty() ? it.iconSym : it.label);
                    txt.setTextSize(sym.length() <= 2 ? 36f : 20f);
                    c.drawText(sym, cx, cy + 10f, txt);
                }
            }
        }

        if (winterMode) WinterScene3D.drawMiniGarland(c, 32f, tw - 32f, 12f, 10f, 14);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, shellDockTex);
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0);
        bmp.recycle();
    }

    /** 2-й вид интерфейса: Универсальное меню Oculus / Gear VR (строка состояния + 4 вкладки + круглые кнопки с подписями). */
    private void renderUniversalBarTexture(ShellWorkspace ws, String clock, int batt, boolean wifi, String pad, String recLabel) {
        ShellConfig cfg = ws.config;
        int tw = 1320, th = 308;
        Bitmap bmp = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        c.drawColor(Color.TRANSPARENT);

        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        Paint brd = new Paint(Paint.ANTI_ALIAS_FLAG);
        brd.setStyle(Paint.Style.STROKE);
        brd.setStrokeWidth(3f);
        Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
        txt.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));

        // 1. Верхняя строка состояния (цвета и флаги из shell.json!)
        bg.setColor(cfg.statusBarBg);
        c.drawRoundRect(new RectF(10, 6, tw - 10, 66), 28, 28, bg);
        brd.setColor(cfg.statusBarBorder);
        c.drawRoundRect(new RectF(10, 6, tw - 10, 66), 28, 28, brd);

        txt.setTextAlign(Paint.Align.LEFT);
        txt.setColor(cfg.statusBarText);
        txt.setTextSize(28f);
        if (cfg.statusShowTime) c.drawText(clock, 42f, 46f, txt);

        StringBuilder rightStat = new StringBuilder();
        if (cfg.statusShowGamepad && !pad.isEmpty()) rightStat.append("🎮 ").append(pad);
        if (cfg.statusShowWifi) {
            if (rightStat.length() > 0) rightStat.append("   ·   ");
            rightStat.append(wifi ? "Wi-Fi ✓" : ("Wi-Fi " + T.t("нет")));
        }
        if (cfg.statusShowBattery) {
            if (rightStat.length() > 0) rightStat.append("   ·   ");
            rightStat.append("🔋 ").append(batt).append("%");
        }
        txt.setTextAlign(Paint.Align.RIGHT);
        txt.setColor(cfg.statusBarText);
        txt.setTextSize(25f);
        c.drawText(rightStat.toString(), tw - 42f, 45f, txt);

        // 2. Нижняя основная панель (4 вкладки + ряд круглых кнопок)
        bg.setColor(cfg.dockBg);
        c.drawRoundRect(new RectF(10, 74, tw - 10, th - 6), 34, 34, bg);
        brd.setColor(cfg.dockBorder);
        c.drawRoundRect(new RectF(10, 74, tw - 10, th - 6), 34, 34, brd);

        // 4 вкладки (v = 0.24..0.46 -> y = 80..142)
        String[] tabNames = {
                T.t("Навигация"),
                T.t("Медиа"),
                T.t("Поделиться"),
                T.t("Настройки")
        };
        float tabAreaX = tw * 0.03f, tabW = (tw * 0.94f) / 4f;
        txt.setTextAlign(Paint.Align.CENTER);
        txt.setTextSize(25f);
        for (int i = 0; i < 4; i++) {
            RectF tr = new RectF(tabAreaX + i * tabW + 8f, 84f, tabAreaX + (i + 1) * tabW - 8f, 138f);
            boolean sel = (i == ws.uniTab);
            boolean hov = (i == ws.hoveredUniTab);
            if (sel) bg.setColor(cfg.accent);
            else if (hov) bg.setColor(0x44FFFFFF);
            else bg.setColor(0x1EFFFFFF);
            c.drawRoundRect(tr, 22f, 22f, bg);
            txt.setColor(sel ? 0xFF0A1418 : cfg.textPrimary);
            c.drawText(tabNames[i], tr.centerX(), tr.centerY() + 9f, txt);
            if (winterMode) WinterScene3D.drawSnowCapOnRect(c, tr, 10f, i);
        }

        // Ряд круглых кнопок с подписями (как на видео: Запись видео / Сделать фото / Прямая трансляция)
        int n = ws.dockItems.size();
        if (n > 0) {
            float areaX0 = tw * 0.04f, areaW = tw * 0.92f;
            float slotW = areaW / n;
            for (int i = 0; i < n; i++) {
                ShellWorkspace.DockItem it = ws.dockItems.get(i);
                float cx = areaX0 + (i + 0.5f) * slotW;
                float cy = 204f;
                float rad = 42f;
                boolean hov = (i == ws.hoveredDockIdx);

                if (it.kind == ShellWorkspace.DockItem.KIND_REC && it.active) bg.setColor(0xFFD92B2B);
                else if (it.kind == ShellWorkspace.DockItem.KIND_TORCH && it.active) bg.setColor(0xFFD99A18);
                else if (hov) bg.setColor(cfg.accent);
                else if (it.active) bg.setColor(0xFF3A4454);
                else bg.setColor(cfg.dockIconBg);
                c.drawCircle(cx, cy, rad, bg);

                brd.setColor(hov ? Color.WHITE : (it.active ? cfg.accent : 0x55FFFFFF));
                brd.setStrokeWidth(hov || it.active ? 4f : 2.2f);
                c.drawCircle(cx, cy, rad, brd);
                if (winterMode) WinterScene3D.drawSnowCapOnCircle(c, cx, cy, rad, 11f);

                txt.setColor(hov ? 0xFF0A1418 : cfg.textPrimary);
                String sym = (it.kind == ShellWorkspace.DockItem.KIND_REC && it.active) ? recLabel : it.iconSym;
                txt.setTextSize(sym.length() <= 2 ? 36f : 20f);
                c.drawText(sym, cx, cy + 12f, txt);

                txt.setColor(cfg.textPrimary);
                txt.setTextSize(21f);
                c.drawText(it.label, cx, 282f, txt);
            }
        }

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, shellDockTex);
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0);
        bmp.recycle();
    }

    private boolean readWifiConnected() {
        if (appCtx == null) return false;
        try {
            ConnectivityManager cm = (ConnectivityManager) appCtx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            Network net = cm.getActiveNetwork();
            if (net == null) return false;
            NetworkCapabilities caps = cm.getNetworkCapabilities(net);
            return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private int readBatteryPct() {
        if (appCtx == null) return 100;
        try {
            Intent bi = appCtx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (bi != null) {
                int lv = bi.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int sc = bi.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                if (lv >= 0 && sc > 0) return Math.round(lv * 100f / sc);
            }
        } catch (Throwable ignored) { }
        return 100;
    }

    private void drawShellCursor(float[] mvp, float cx, float cy, boolean isPad, boolean pinched,
                                 float str, float ar, float ag, float ab) {
        float r = pinched ? 0.020f : (0.034f - 0.012f * str);
        drawRoundCard(mvp, cx - r, cy - r, cx + r, cy + r, 0.009f,
                pinched ? ar : 0.96f, pinched ? ag : 0.98f, pinched ? ab : 1.0f, 0.96f,
                isPad ? ar : 0.15f, isPad ? ag : 0.90f, isPad ? ab : 1.0f, 0.98f,
                0.48f, pinched ? 0.36f : 0.22f);
    }

    private void drawShellController3D(ShellWorkspace ws) {
        ControllerMesh mesh = (ws.ctrlVisualType == SpatialWindowState.CTRL_VISUAL_JOYCON) ? joyconMesh
                : (ws.ctrlVisualType == SpatialWindowState.CTRL_VISUAL_DAYDREAM ? daydreamMesh : gearvrMesh);
        if (mesh == null || !mesh.isReady()) return;
        boolean p = ws.cursorPinch[ShellWorkspace.SLOT_PAD];
        float gr = p ? 0.14f : (ws.ctrlVisualType == SpatialWindowState.CTRL_VISUAL_JOYCON ? 1.00f : 0.18f);
        float gg = p ? 0.98f : (ws.ctrlVisualType == SpatialWindowState.CTRL_VISUAL_JOYCON ? 0.35f : 0.88f);
        float gb = p ? 0.55f : (ws.ctrlVisualType == SpatialWindowState.CTRL_VISUAL_JOYCON ? 0.35f : 0.72f);
        mesh.draw(vpMat, ws.ctrlModelMat, headPos, gr, gg, gb, p ? 1.0f : 0.25f);

        if ((ws.ctrlVisualType == SpatialWindowState.CTRL_VISUAL_GEARVR || ws.ctrlVisualType == SpatialWindowState.CTRL_VISUAL_DAYDREAM) && ws.ctrlTouchingPad) {
            touchDotLocal[0] = ws.ctrlTouchX * 0.015f;
            touchDotLocal[1] = 0.0165f;
            touchDotLocal[2] = -0.044f - ws.ctrlTouchY * 0.015f;
            touchDotLocal[3] = 1f;
            Matrix.multiplyMV(touchDotWorld, 0, ws.ctrlModelMat, 0, touchDotLocal, 0);
            GLES20.glUseProgram(pFlat);
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pFlat, "uMVP"), 1, false, vpMat, 0);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(pFlat, "uRoundPoint"), 1f);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(pFlat, "uPointSize"), p ? 24f : 18f);
            GLES20.glUniform4f(GLES20.glGetUniformLocation(pFlat, "uColor"), 0.16f, 0.96f, 0.65f, 0.95f);
            int aPos = GLES20.glGetAttribLocation(pFlat, "aPos");
            GLES20.glEnableVertexAttribArray(aPos);
            dynLines.clear();
            dynLines.put(touchDotWorld, 0, 3).position(0);
            GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, dynLines);
            GLES20.glDrawArrays(GLES20.GL_POINTS, 0, 1);
        }
    }

    private void drawShellLaser(ShellWorkspace ws) {
        GLES20.glUseProgram(pFlat);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pFlat, "uMVP"), 1, false, vpMat, 0);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pFlat, "uRoundPoint"), 0f);
        int uCol = GLES20.glGetUniformLocation(pFlat, "uColor");
        int aPos = GLES20.glGetAttribLocation(pFlat, "aPos");
        GLES20.glEnableVertexAttribArray(aPos);

        int s = ShellWorkspace.SLOT_PAD;
        boolean p = ws.cursorPinch[s];
        boolean hit = ws.cursorHit[s];
        float ex = hit ? ws.cursorWorld[s * 3] : ws.ctrlMissEnd[0];
        float ey = hit ? ws.cursorWorld[s * 3 + 1] : ws.ctrlMissEnd[1];
        float ez = hit ? ws.cursorWorld[s * 3 + 2] : ws.ctrlMissEnd[2];
        float[] ray = {ws.padRayOrigin[0], ws.padRayOrigin[1], ws.padRayOrigin[2], ex, ey, ez};
        dynLines.clear();
        dynLines.put(ray).position(0);
        GLES20.glLineWidth(p ? 6.0f : (hit ? 4.0f : 2.5f));
        if (p) GLES20.glUniform4f(uCol, 0.16f, 0.96f, 0.55f, 0.96f);
        else if (ws.ctrlVisualType == SpatialWindowState.CTRL_VISUAL_JOYCON)
            GLES20.glUniform4f(uCol, 1.00f, 0.36f, 0.38f, hit ? 0.85f : 0.45f);
        else GLES20.glUniform4f(uCol, 0.25f, 0.92f, 0.70f, hit ? 0.85f : 0.45f);
        GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, dynLines);
        GLES20.glDrawArrays(GLES20.GL_LINES, 0, 2);
    }

    private void drawShellHandsAndRays(HandTracker.Snapshot snap, ShellWorkspace ws, boolean isMr) {
        if (snap == null) return;
        GLES20.glUseProgram(pFlat);
        int uMvp = GLES20.glGetUniformLocation(pFlat, "uMVP");
        int uCol = GLES20.glGetUniformLocation(pFlat, "uColor");
        int uPs  = GLES20.glGetUniformLocation(pFlat, "uPointSize");
        int uRp  = GLES20.glGetUniformLocation(pFlat, "uRoundPoint");
        int aPos = GLES20.glGetAttribLocation(pFlat, "aPos");
        GLES20.glUniformMatrix4fv(uMvp, 1, false, vpMat, 0);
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
            dynLines.clear();
            dynLines.put(lineScratch, 0, idx).position(0);
            GLES20.glLineWidth(isMr ? 4.5f : 5.5f);
            GLES20.glUniform1f(uRp, 0f);
            GLES20.glUniform4f(uCol, hd.pinching ? 0.16f : 0.20f, hd.pinching ? 0.96f : 0.84f,
                    hd.pinching ? 0.60f : 0.96f, isMr ? 0.72f : 0.92f);
            GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, dynLines);
            GLES20.glDrawArrays(GLES20.GL_LINES, 0, idx / 3);

            dynLines.clear();
            dynLines.put(pts3, 0, 21 * 3).position(0);
            GLES20.glUniform1f(uRp, 1f);
            GLES20.glUniform1f(uPs, isMr ? 11f : 14f);
            GLES20.glUniform4f(uCol, 1f, 1f, 1f, isMr ? 0.80f : 0.95f);
            GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, dynLines);
            GLES20.glDrawArrays(GLES20.GL_POINTS, 0, 21);

            if (ws.cursorHit[h]) {
                float alx = (hd.aimX - 0.5f) * 2f * visCamTanX * handZ;
                float aly = (0.5f - hd.aimY) * 2f * visCamTanY * handZ;
                float alz = -handZ;
                float sx = headPos[0] + camToRoom[0] * alx + camToRoom[1] * aly + camToRoom[2] * alz;
                float sy = headPos[1] + camToRoom[3] * alx + camToRoom[4] * aly + camToRoom[5] * alz;
                float sz = headPos[2] + camToRoom[6] * alx + camToRoom[7] * aly + camToRoom[8] * alz;
                float[] ray = {sx, sy, sz, ws.cursorWorld[h * 3], ws.cursorWorld[h * 3 + 1], ws.cursorWorld[h * 3 + 2]};
                dynLines.clear();
                dynLines.put(ray).position(0);
                GLES20.glLineWidth(hd.pinching ? 5.5f : 3.2f);
                GLES20.glUniform1f(uRp, 0f);
                GLES20.glUniform4f(uCol, hd.pinching ? 0.16f : 0.25f, hd.pinching ? 0.98f : 0.90f,
                        hd.pinching ? 0.60f : 0.95f, hd.pinching ? 0.95f : 0.68f);
                GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, dynLines);
                GLES20.glDrawArrays(GLES20.GL_LINES, 0, 2);
            }
        }
    }

    private void drawCamera3DPlane(int camTex, float[] camTexMat, int camRotDeg, float eyeOffsetX) {
        GLES20.glUseProgram(pCam3d);
        float d = 4.0f;
        float hx = visCamTanX * d;
        float hy = visCamTanY * d;
        float shiftX = -eyeOffsetX * 0.25f;

        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pCam3d, "uMVP"), 1, false, projMat, 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pCam3d, "uTexMat"), 1, false, camTexMat, 0);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(pCam3d, "uRot"), camRotDeg);

        drawLocalQuad(pCam3d, -hx + shiftX, -hy, hx + shiftX, hy, -d);
    }

    private void drawWhiteRoom(SpatialWindowState win) {
        GLES20.glUseProgram(pRoom);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pRoom, "uMVP"), 1, false, vpMat, 0);
        float wx = win != null ? win.center[0] : 0f;
        float wy = win != null ? win.center[1] : 0f;
        float wz = win != null ? win.center[2] : -1.8f;
        float ww = win != null ? win.width : 1.7f;
        float wh = win != null ? win.height() : 1.0f;
        GLES20.glUniform3f(GLES20.glGetUniformLocation(pRoom, "uWinCenter"), wx, wy, wz);
        GLES20.glUniform2f(GLES20.glGetUniformLocation(pRoom, "uWinSize"), ww, wh);

        int aPos = GLES20.glGetAttribLocation(pRoom, "aPos");
        int aNorm = GLES20.glGetAttribLocation(pRoom, "aNorm");
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glEnableVertexAttribArray(aNorm);
        roomBuf.position(0);
        GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 6 * 4, roomBuf);
        roomBuf.position(3);
        GLES20.glVertexAttribPointer(aNorm, 3, GLES20.GL_FLOAT, false, 6 * 4, roomBuf);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, roomVertCount);
        GLES20.glDisableVertexAttribArray(aNorm);
    }

    private void drawFloatingWindow(SpatialWindowState win, int appTex, float[] appTexMat,
                                    boolean isMr, String statusBadge, boolean isRec, String recLabel, boolean isTorch) {
        Matrix.multiplyMM(mvpMat, 0, vpMat, 0, win.modelMat, 0);
        float hw = win.halfW();
        float hh = win.halfH();
        float bz = SpatialWindowState.BEZEL;

        boolean activeFrame = (win.activeMode == SpatialWindowState.INTERACT_MOVE
                || win.activeMode == SpatialWindowState.INTERACT_TWO_HAND
                || win.activeMode == SpatialWindowState.INTERACT_RESIZE_CORNER);
        float br = activeFrame ? 0.20f : (win.windowHovered ? 0.86f : 0.76f);
        float bg = activeFrame ? 0.78f : (win.windowHovered ? 0.94f : 0.80f);
        float bb = activeFrame ? 1.00f : (win.windowHovered ? 1.00f : 0.86f);
        drawRoundCard(mvpMat, -(hw + bz), -(hh + bz), hw + bz, hh + bz, -0.004f,
                0.08f, 0.09f, 0.12f, 0.90f,
                br, bg, bb, activeFrame ? 0.96f : 0.58f, 0.045f, 0.012f);

        GLES20.glUseProgram(pOes);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pOes, "uMVP"), 1, false, mvpMat, 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, appTex);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pOes, "uTexMat"), 1, false, appTexMat, 0);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pOes, "uCornerRadius"), 0.025f);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pOes, "uAspect"), win.width / Math.max(0.1f, win.height()));
        drawLocalQuad(pOes, -hw, -hh, hw, hh, 0.0f);

        drawQuestCornerBrackets(win, hw + bz + 0.028f, hh + bz + 0.028f);

        float barW = win.moveBarHalfW();
        boolean mvHi = win.moveBarHovered || win.activeMode == SpatialWindowState.INTERACT_MOVE;
        float barPad = mvHi ? 0.006f : 0f;
        drawRoundCard(mvpMat,
                -barW - barPad, -hh + SpatialWindowState.MOVE_BAR_Y0 - barPad,
                +barW + barPad, -hh + SpatialWindowState.MOVE_BAR_Y1 + barPad,
                0.002f,
                mvHi ? 0.20f : 0.94f, mvHi ? 0.80f : 0.96f, mvHi ? 1.00f : 0.98f, mvHi ? 0.96f : 0.84f,
                1f, 1f, 1f, 0.90f, 0.48f, 0.06f);

        updateToolbarTextureIfNeeded(win.hoveredBtn, isMr, win.isPadPointerMode(), statusBadge, isRec, recLabel, isTorch);
        GLES20.glUseProgram(pTex2d);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pTex2d, "uMVP"), 1, false, mvpMat, 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, toolbarTex);
        drawLocalQuad(pTex2d,
                -SpatialWindowState.TOOLBAR_HALF_W, -hh + SpatialWindowState.TOOLBAR_Y0 - 0.068f,
                +SpatialWindowState.TOOLBAR_HALF_W, -hh + SpatialWindowState.TOOLBAR_Y1,
                0.002f);

        for (int i = 0; i < 3; i++) {
            if (!win.cursorHit[i]) continue;
            float cx = win.cursorLocalX[i], cy = win.cursorLocalY[i];
            boolean isPad = (i == SpatialWindowState.SLOT_PAD);
            boolean pinched = win.cursorPinch[i];
            float str = win.cursorStrength[i];
            float r = pinched ? 0.022f : (0.038f - 0.014f * str);
            if (isPad) {
                drawRoundCard(mvpMat, cx - r, cy - r, cx + r, cy + r, 0.009f,
                        pinched ? 0.16f : 0.96f,
                        pinched ? 0.96f : 0.92f,
                        pinched ? 0.52f : 1.00f, 0.98f,
                        pinched ? 0.10f : 0.55f, pinched ? 0.95f : 0.25f, pinched ? 0.45f : 1.00f, 0.98f,
                        0.48f, pinched ? 0.35f : 0.22f);
            } else {
                drawRoundCard(mvpMat, cx - r, cy - r, cx + r, cy + r, 0.009f,
                        pinched ? 0.16f : (1.0f - 0.5f * str),
                        pinched ? 0.96f : 0.98f,
                        pinched ? 0.52f : 1.00f,
                        pinched ? 0.98f : (0.48f + 0.45f * str),
                        pinched ? 0.10f : 0.08f, pinched ? 0.95f : 0.65f, pinched ? 0.45f : 1.00f, 0.98f,
                        0.48f, pinched ? 0.40f : 0.22f);
            }
        }
    }

    private void drawQuestCornerBrackets(SpatialWindowState win, float cx, float cy) {
        GLES20.glUseProgram(pFlat);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pFlat, "uMVP"), 1, false, mvpMat, 0);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pFlat, "uRoundPoint"), 0f);
        int uCol = GLES20.glGetUniformLocation(pFlat, "uColor");
        int aPos = GLES20.glGetAttribLocation(pFlat, "aPos");
        GLES20.glEnableVertexAttribArray(aPos);

        float arm = 0.095f;
        float[][] signs = {{-1, 1}, {1, 1}, {-1, -1}, {1, -1}};
        for (int c = 0; c < 4; c++) {
            float sx = signs[c][0], sy = signs[c][1];
            boolean hi = (win.hoveredCorner == c || win.activeMode == SpatialWindowState.INTERACT_RESIZE_CORNER);
            float x = sx * cx, y = sy * cy;
            float[] segs = {
                    x - sx * arm, y, 0.004f,
                    x, y, 0.004f,
                    x, y, 0.004f,
                    x, y - sy * arm, 0.004f
            };
            dynLines.clear();
            dynLines.put(segs).position(0);
            GLES20.glLineWidth(hi ? 9.5f : 5.5f);
            GLES20.glUniform4f(uCol,
                    hi ? 0.18f : 0.95f,
                    hi ? 0.84f : 0.97f,
                    1.0f,
                    hi ? 0.98f : 0.72f);
            GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, dynLines);
            GLES20.glDrawArrays(GLES20.GL_LINES, 0, 4);
        }
    }

    private void drawController3D(SpatialWindowState win) {
        ControllerMesh mesh = (win.ctrlVisualType == SpatialWindowState.CTRL_VISUAL_JOYCON) ? joyconMesh
                : (win.ctrlVisualType == SpatialWindowState.CTRL_VISUAL_DAYDREAM ? daydreamMesh : gearvrMesh);
        if (mesh == null || !mesh.isReady()) return;

        boolean p = win.cursorPinch[SpatialWindowState.SLOT_PAD];
        float gr, gg, gb;
        if (p) {
            gr = 0.14f; gg = 0.98f; gb = 0.50f;
        } else if (win.ctrlVisualType == SpatialWindowState.CTRL_VISUAL_JOYCON) {
            gr = 1.00f; gg = 0.35f; gb = 0.35f;
        } else {
            gr = 0.45f; gg = 0.75f; gb = 1.00f;
        }
        mesh.draw(vpMat, win.ctrlModelMat, headPos, gr, gg, gb, p ? 1.0f : 0.25f);

        if ((win.ctrlVisualType == SpatialWindowState.CTRL_VISUAL_GEARVR || win.ctrlVisualType == SpatialWindowState.CTRL_VISUAL_DAYDREAM) && win.ctrlTouchingPad) {
            touchDotLocal[0] = win.ctrlTouchX * 0.015f;
            touchDotLocal[1] = 0.0165f;
            touchDotLocal[2] = -0.044f - win.ctrlTouchY * 0.015f;
            touchDotLocal[3] = 1f;
            Matrix.multiplyMV(touchDotWorld, 0, win.ctrlModelMat, 0, touchDotLocal, 0);

            GLES20.glUseProgram(pFlat);
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pFlat, "uMVP"), 1, false, vpMat, 0);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(pFlat, "uRoundPoint"), 1f);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(pFlat, "uPointSize"), p ? 24f : 18f);
            GLES20.glUniform4f(GLES20.glGetUniformLocation(pFlat, "uColor"),
                    p ? 0.15f : 0.30f, 0.95f, 1.0f, 0.95f);
            int aPos = GLES20.glGetAttribLocation(pFlat, "aPos");
            GLES20.glEnableVertexAttribArray(aPos);
            dynLines.clear();
            dynLines.put(touchDotWorld, 0, 3).position(0);
            GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, dynLines);
            GLES20.glDrawArrays(GLES20.GL_POINTS, 0, 1);
        }
    }

    private void drawGamepadLaser(SpatialWindowState win) {
        GLES20.glUseProgram(pFlat);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pFlat, "uMVP"), 1, false, vpMat, 0);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pFlat, "uRoundPoint"), 0f);
        int uCol = GLES20.glGetUniformLocation(pFlat, "uColor");
        int aPos = GLES20.glGetAttribLocation(pFlat, "aPos");
        GLES20.glEnableVertexAttribArray(aPos);

        int s = SpatialWindowState.SLOT_PAD;
        boolean p = win.cursorPinch[s];
        boolean hit = win.cursorHit[s];
        float ex = hit ? win.cursorWorld[s * 3] : win.ctrlMissEnd[0];
        float ey = hit ? win.cursorWorld[s * 3 + 1] : win.ctrlMissEnd[1];
        float ez = hit ? win.cursorWorld[s * 3 + 2] : win.ctrlMissEnd[2];
        float[] ray = {
                win.padRayOrigin[0], win.padRayOrigin[1], win.padRayOrigin[2],
                ex, ey, ez
        };
        dynLines.clear();
        dynLines.put(ray).position(0);
        GLES20.glLineWidth(p ? 6.0f : (hit ? 4.0f : 2.5f));
        if (p) {
            GLES20.glUniform4f(uCol, 0.16f, 0.96f, 0.55f, 0.96f);
        } else if (win.ctrlVisualType == SpatialWindowState.CTRL_VISUAL_JOYCON) {
            GLES20.glUniform4f(uCol, 1.00f, 0.36f, 0.38f, hit ? 0.85f : 0.45f);
        } else {
            GLES20.glUniform4f(uCol, 0.45f, 0.78f, 1.00f, hit ? 0.82f : 0.42f);
        }
        GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, dynLines);
        GLES20.glDrawArrays(GLES20.GL_LINES, 0, 2);
    }

    private void drawHandsAndRays(HandTracker.Snapshot snap, SpatialWindowState win, boolean isMr) {
        if (snap == null) return;
        GLES20.glUseProgram(pFlat);
        int uMvp = GLES20.glGetUniformLocation(pFlat, "uMVP");
        int uCol = GLES20.glGetUniformLocation(pFlat, "uColor");
        int uPs  = GLES20.glGetUniformLocation(pFlat, "uPointSize");
        int uRp  = GLES20.glGetUniformLocation(pFlat, "uRoundPoint");
        int aPos = GLES20.glGetAttribLocation(pFlat, "aPos");
        GLES20.glUniformMatrix4fv(uMvp, 1, false, vpMat, 0);
        GLES20.glEnableVertexAttribArray(aPos);

        float[] pts3 = new float[21 * 3];

        for (int h = 0; h < 2; h++) {
            HandTracker.HandData hd = snap.hands[h];
            if (!hd.visible) continue;

            float avgTan = (visCamTanX + visCamTanY) * 0.5f;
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
                lineScratch[idx++] = pts3[a];     lineScratch[idx++] = pts3[a + 1]; lineScratch[idx++] = pts3[a + 2];
                lineScratch[idx++] = pts3[b];     lineScratch[idx++] = pts3[b + 1]; lineScratch[idx++] = pts3[b + 2];
            }
            dynLines.clear();
            dynLines.put(lineScratch, 0, idx).position(0);
            GLES20.glLineWidth(isMr ? 4.5f : 6.0f);
            GLES20.glUniform1f(uRp, 0f);
            GLES20.glUniform4f(uCol,
                    hd.pinching ? 0.12f : 0.20f,
                    hd.pinching ? 0.95f : 0.78f,
                    1.00f,
                    isMr ? 0.72f : 0.92f);
            GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, dynLines);
            GLES20.glDrawArrays(GLES20.GL_LINES, 0, idx / 3);

            dynLines.clear();
            dynLines.put(pts3, 0, 21 * 3).position(0);
            GLES20.glUniform1f(uRp, 1f);
            GLES20.glUniform1f(uPs, isMr ? 12f : 15f);
            GLES20.glUniform4f(uCol, 1.0f, 1.0f, 1.0f, isMr ? 0.80f : 0.95f);
            GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, dynLines);
            GLES20.glDrawArrays(GLES20.GL_POINTS, 0, 21);

            float[] tips = {
                    pts3[4 * 3], pts3[4 * 3 + 1], pts3[4 * 3 + 2],
                    pts3[8 * 3], pts3[8 * 3 + 1], pts3[8 * 3 + 2]
            };
            dynLines.clear();
            dynLines.put(tips).position(0);
            GLES20.glUniform1f(uPs, (hd.pinching || hd.fingerPressed) ? 30f : (hd.indexPointing ? 26f : 22f));
            GLES20.glUniform4f(uCol,
                    (hd.pinching || hd.fingerPressed) ? 0.15f : (hd.indexPointing ? 1.00f : 0.25f),
                    (hd.pinching || hd.fingerPressed) ? 1.00f : (hd.indexPointing ? 0.86f : 0.88f),
                    (hd.pinching || hd.fingerPressed) ? 0.55f : (hd.indexPointing ? 0.22f : 1.00f),
                    0.98f);
            GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, dynLines);
            GLES20.glDrawArrays(GLES20.GL_POINTS, 0, 2);

            if (win.cursorHit[h]) {
                float alx = (hd.aimX - 0.5f) * 2f * visCamTanX * handZ;
                float aly = (0.5f - hd.aimY) * 2f * visCamTanY * handZ;
                float alz = -handZ;
                float sx = headPos[0] + camToRoom[0] * alx + camToRoom[1] * aly + camToRoom[2] * alz;
                float sy = headPos[1] + camToRoom[3] * alx + camToRoom[4] * aly + camToRoom[5] * alz;
                float sz = headPos[2] + camToRoom[6] * alx + camToRoom[7] * aly + camToRoom[8] * alz;
                float[] ray = {
                        sx, sy, sz,
                        win.cursorWorld[h * 3], win.cursorWorld[h * 3 + 1], win.cursorWorld[h * 3 + 2]
                };
                dynLines.clear();
                dynLines.put(ray).position(0);
                GLES20.glLineWidth(hd.pinching ? 5.5f : 3.2f);
                GLES20.glUniform1f(uRp, 0f);
                GLES20.glUniform4f(uCol,
                        hd.pinching ? 0.15f : 0.35f,
                        hd.pinching ? 1.00f : 0.86f,
                        1.0f,
                        hd.pinching ? 0.92f : 0.62f);
                GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, dynLines);
                GLES20.glDrawArrays(GLES20.GL_LINES, 0, 2);
            }
        }
    }

    private void updateToolbarTextureIfNeeded(int hovered, boolean isMr, boolean padPtr,
                                              String statusBadge, boolean isRec, String recLabel, boolean isTorch) {
        String badge = statusBadge == null ? "" : statusBadge;
        String rl = recLabel == null ? "REC" : recLabel;
        String key = hovered + "|" + isMr + "|" + padPtr + "|" + isRec + "|" + rl + "|" + isTorch + "|" + winterMode + "|" + T.lang + "|" + badge;
        if (key.equals(lastTbKey)) return;
        lastTbKey = key;

        int w = 1520, h = 232;
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        c.drawColor(Color.TRANSPARENT);

        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
        border.setStyle(Paint.Style.STROKE);
        border.setStrokeWidth(3.5f);

        Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
        txt.setTextAlign(Paint.Align.CENTER);
        txt.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));

        int bh = 138;
        bg.setColor(0xE4141822);
        c.drawRoundRect(new RectF(6, 6, w - 6, bh), 42, 42, bg);
        border.setColor(0x70FFFFFF);
        c.drawRoundRect(new RectF(6, 6, w - 6, bh), 42, 42, border);

        String[] labels = {
                isMr ? T.t("КОМН") : "MR",
                T.t("ЦЕНТР"),
                T.t("БЛИЖЕ"),
                T.t("ДАЛЬШЕ"),
                "−",
                "+",
                padPtr ? T.t("ЛАЗЕР") : T.t("ИГРА"),
                "🔦",
                isRec ? ("■ " + rl) : "● REC",
                "◁"
        };
        float slotW = (w - 28f) / 10f;
        for (int i = 0; i < 10; i++) {
            float x0 = 14f + i * slotW + 4f;
            float x1 = 14f + (i + 1) * slotW - 4f;
            RectF r = new RectF(x0, 18f, x1, bh - 14f);
            boolean hi = (i == hovered);
            if (hi) bg.setColor(0xFF2B9BFF);
            else if (i == 8 && isRec) bg.setColor(0xFFD92B2B);
            else if (i == 7 && isTorch) bg.setColor(0xFFD99A18);
            else if (i == 0 && isMr) bg.setColor(0xFF284664);
            else if (i == 6 && padPtr) bg.setColor(0xFF4B3278);
            else bg.setColor(0x40FFFFFF);
            c.drawRoundRect(r, 28, 28, bg);
            if (winterMode) WinterScene3D.drawSnowCapOnRect(c, r, 13f, i);

            txt.setColor(Color.WHITE);
            txt.setTextSize(labels[i].length() <= 2 ? 44f : 22f);
            Paint.FontMetrics fm = txt.getFontMetrics();
            float cy = r.centerY() - (fm.ascent + fm.descent) * 0.5f;
            c.drawText(labels[i], r.centerX(), cy, txt);
        }

        // Чёткая крупная строка статуса (хорошо читается в линзах!)
        if (!badge.isEmpty()) {
            bg.setColor(0xD80D1119);
            RectF sr = new RectF(80, bh + 12, w - 80, h - 6);
            c.drawRoundRect(sr, 26, 26, bg);
            border.setColor(0x558BE4FF);
            c.drawRoundRect(sr, 26, 26, border);
            txt.setColor(0xFFA6ECFF);
            txt.setTextSize(34f);
            Paint.FontMetrics fm = txt.getFontMetrics();
            float cy = sr.centerY() - (fm.ascent + fm.descent) * 0.5f;
            c.drawText(badge, sr.centerX(), cy, txt);
        }

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, toolbarTex);
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0);
        bmp.recycle();
    }

    private void drawRoundCard(float[] mvp, float x0, float y0, float x1, float y1, float z,
                               float r, float g, float b, float a,
                               float br, float bg, float bb, float ba,
                               float radius, float border) {
        GLES20.glUseProgram(pRound);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pRound, "uMVP"), 1, false, mvp, 0);
        GLES20.glUniform4f(GLES20.glGetUniformLocation(pRound, "uColor"), r, g, b, a);
        GLES20.glUniform4f(GLES20.glGetUniformLocation(pRound, "uBorderColor"), br, bg, bb, ba);
        float asp = Math.abs(x1 - x0) / Math.max(0.001f, Math.abs(y1 - y0));
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pRound, "uAspect"), asp);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pRound, "uRadius"), radius);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pRound, "uBorder"), border);
        drawLocalQuad(pRound, x0, y0, x1, y1, z);
    }

    private void drawLocalQuad(int prog, float x0, float y0, float x1, float y1, float z) {
        dynQuadPos.clear();
        dynQuadPos.put(x0).put(y0).put(z);
        dynQuadPos.put(x1).put(y0).put(z);
        dynQuadPos.put(x0).put(y1).put(z);
        dynQuadPos.put(x1).put(y1).put(z);
        dynQuadPos.position(0);

        int aPos = GLES20.glGetAttribLocation(prog, "aPos");
        int aUV  = GLES20.glGetAttribLocation(prog, "aUV");
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, dynQuadPos);
        if (aUV >= 0) {
            GLES20.glEnableVertexAttribArray(aUV);
            GLES20.glVertexAttribPointer(aUV, 2, GLES20.GL_FLOAT, false, 0, dynQuadUv);
        }
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        if (aUV >= 0) GLES20.glDisableVertexAttribArray(aUV);
    }

    private void buildRoomGeometry() {
        float x0 = -3.6f, x1 = 3.6f;
        float y0 = -1.45f, y1 = 2.05f;
        float z0 = -5.4f, z1 = 3.6f;

        float[] v = new float[6 * 6 * 6];
        int[] p = {0};
        addFace(v, p, x0, y0, z1,  x1, y0, z1,  x1, y0, z0,  x0, y0, z0,  0, 1, 0);
        addFace(v, p, x0, y1, z0,  x1, y1, z0,  x1, y1, z1,  x0, y1, z1,  0, -1, 0);
        addFace(v, p, x0, y0, z0,  x1, y0, z0,  x1, y1, z0,  x0, y1, z0,  0, 0, 1);
        addFace(v, p, x1, y0, z1,  x0, y0, z1,  x0, y1, z1,  x1, y1, z1,  0, 0, -1);
        addFace(v, p, x0, y0, z1,  x0, y0, z0,  x0, y1, z0,  x0, y1, z1,  1, 0, 0);
        addFace(v, p, x1, y0, z0,  x1, y0, z1,  x1, y1, z1,  x1, y1, z0,  -1, 0, 0);

        roomVertCount = p[0] / 6;
        roomBuf = allocFloats(v);
    }

    private static void addFace(float[] v, int[] p,
                                float ax, float ay, float az,
                                float bx, float by, float bz,
                                float cx, float cy, float cz,
                                float dx, float dy, float dz,
                                float nx, float ny, float nz) {
        putV(v, p, ax, ay, az, nx, ny, nz);
        putV(v, p, bx, by, bz, nx, ny, nz);
        putV(v, p, cx, cy, cz, nx, ny, nz);
        putV(v, p, ax, ay, az, nx, ny, nz);
        putV(v, p, cx, cy, cz, nx, ny, nz);
        putV(v, p, dx, dy, dz, nx, ny, nz);
    }

    private static void putV(float[] v, int[] p, float x, float y, float z, float nx, float ny, float nz) {
        int i = p[0];
        v[i] = x; v[i + 1] = y; v[i + 2] = z;
        v[i + 3] = nx; v[i + 4] = ny; v[i + 5] = nz;
        p[0] = i + 6;
    }

    private static FloatBuffer allocFloats(float[] a) {
        FloatBuffer fb = ByteBuffer.allocateDirect(a.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        fb.put(a).position(0);
        return fb;
    }

    private void releaseFbo() {
        if (fbo != 0) { GLES20.glDeleteFramebuffers(1, new int[]{fbo}, 0); fbo = 0; }
        if (fboTex != 0) { GLES20.glDeleteTextures(1, new int[]{fboTex}, 0); fboTex = 0; }
        if (fboDepth != 0) { GLES20.glDeleteRenderbuffers(1, new int[]{fboDepth}, 0); fboDepth = 0; }
        fboW = fboH = 0;
    }

    void release() {
        releaseFbo();
        if (toolbarTex != 0) { GLES20.glDeleteTextures(1, new int[]{toolbarTex}, 0); toolbarTex = 0; }
        if (shellLauncherTex != 0) { GLES20.glDeleteTextures(1, new int[]{shellLauncherTex}, 0); shellLauncherTex = 0; }
        if (shellMediaTex != 0) { GLES20.glDeleteTextures(1, new int[]{shellMediaTex}, 0); shellMediaTex = 0; }
        if (shellSettingsTex != 0) { GLES20.glDeleteTextures(1, new int[]{shellSettingsTex}, 0); shellSettingsTex = 0; }
        if (shellModalTex != 0) { GLES20.glDeleteTextures(1, new int[]{shellModalTex}, 0); shellModalTex = 0; }
        if (shellDockTex != 0) { GLES20.glDeleteTextures(1, new int[]{shellDockTex}, 0); shellDockTex = 0; }
        if (shellWallpaperTex != 0) { GLES20.glDeleteTextures(1, new int[]{shellWallpaperTex}, 0); shellWallpaperTex = 0; }
        if (gearvrMesh != null) { gearvrMesh.release(); gearvrMesh = null; }
        if (daydreamMesh != null) { daydreamMesh.release(); daydreamMesh = null; }
        if (joyconMesh != null) { joyconMesh.release(); joyconMesh = null; }
        winter3d.release();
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
