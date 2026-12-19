package com.cardboardsbs;

import android.graphics.Bitmap;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Снимает выровненный кадр с SurfaceTexture камеры прямо на GPU:
 * - Принудительно выставляет alpha = 1.0 (исправляет нулевую альфу OES на MediaTek/Mali GPU!).
 * - Снимает в чётком разрешении 448px по длинной стороне (448x336 для 4:3 — в 3 раза больше пикселей,
 *   что критично для MediaPipe на расстоянии вытянутой руки и на сверхширике 0.6x).
 * - Применяет мягкое высветление теней (gamma 0.84) только для кадра трекинга.
 */
final class GlCameraGrabber {

    interface FrameSink { void onUprightFrame(Bitmap bmp); }

    private static final String VS =
            "attribute vec2 aPos;\n" +
            "attribute vec2 aUV;\n" +
            "varying vec2 vUV;\n" +
            "void main(){\n" +
            "  vUV = aUV;\n" +
            "  gl_Position = vec4(aPos, 0.0, 1.0);\n" +
            "}\n";

    private static final String FS =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision highp float;\n" +
            "varying vec2 vUV;\n" +
            "uniform samplerExternalOES uTex;\n" +
            "uniform mat4 uTexMat;\n" +
            "uniform int uRot;\n" +
            "uniform float uBoost;\n" +
            "void main(){\n" +
            "  vec2 u = vUV;\n" +
            "  vec2 r;\n" +
            "  if (uRot == 180) r = vec2(1.0 - u.x, 1.0 - u.y);\n" +
            "  else if (uRot == 90) r = vec2(1.0 - u.y, u.x);\n" +
            "  else if (uRot == 270) r = vec2(u.y, 1.0 - u.x);\n" +
            "  else r = u;\n" +
            "  vec2 t = (uTexMat * vec4(r, 0.0, 1.0)).xy;\n" +
            "  vec3 col = clamp(texture2D(uTex, t).rgb, 0.0, 1.0);\n" +
            "  if (uBoost > 0.5) {\n" +
            "    col = pow(col, vec3(0.84));\n" +
            "  }\n" +
            "  gl_FragColor = vec4(col, 1.0);\n" +
            "}\n";

    private final HandlerThread trackThread;
    private final Handler trackH;
    private final AtomicBoolean busy = new AtomicBoolean(false);

    private int prog = 0;
    private int aPos, aUV, uTexMat, uRot, uBoost;
    private FloatBuffer quadPos;
    private FloatBuffer uvNormal;
    private FloatBuffer uvFlipY;

    private int fbo = 0, fboTex = 0;
    private int gw = 0, gh = 0;
    private ByteBuffer readBuf;
    private final Bitmap[] bmpPool = new Bitmap[2];
    private int bmpSlot = 0;

    private volatile Bitmap lastPreviewBmp;
    private volatile int frameCount = 0;
    private volatile int fps = 0;
    private volatile int lastGrabW = 0, lastGrabH = 0;
    private volatile String lastError = "";
    private long fpsWindowStart = 0L;
    private int fpsWindowFrames = 0;
    private long lastGrabMs = 0L;

    GlCameraGrabber() {
        trackThread = new HandlerThread("gl_cam_track");
        trackThread.start();
        trackH = new Handler(trackThread.getLooper());
    }

    int getFrameCount() { return frameCount; }
    int getFps() { return fps; }
    int getLastWidth() { return lastGrabW; }
    int getLastHeight() { return lastGrabH; }
    Bitmap getLastBitmap() { return lastPreviewBmp; }
    String getLastError() { return lastError; }

    void initGl() {
        prog = link(VS, FS);
        aPos = GLES20.glGetAttribLocation(prog, "aPos");
        aUV = GLES20.glGetAttribLocation(prog, "aUV");
        uTexMat = GLES20.glGetUniformLocation(prog, "uTexMat");
        uRot = GLES20.glGetUniformLocation(prog, "uRot");
        uBoost = GLES20.glGetUniformLocation(prog, "uBoost");

        quadPos  = allocFloats(new float[]{-1, -1,  1, -1, -1, 1,  1, 1});
        uvNormal = allocFloats(new float[]{ 0,  0,  1,  0,  0, 1,  1, 1});
        uvFlipY  = allocFloats(new float[]{ 0,  1,  1,  1,  0, 0,  1, 0});
    }

    /** Рисует живое превью камеры на экран (без искажения яркости). */
    void drawPreview(int camTex, float[] camTexMat, int camRotDeg, int x, int y, int w, int h) {
        if (prog == 0 || w <= 0 || h <= 0) return;
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glViewport(x, y, w, h);
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        GLES20.glDisable(GLES20.GL_BLEND);

        GLES20.glUseProgram(prog);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex);
        GLES20.glUniformMatrix4fv(uTexMat, 1, false, camTexMat, 0);
        GLES20.glUniform1i(uRot, camRotDeg);
        GLES20.glUniform1f(uBoost, 0f);

        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quadPos);
        GLES20.glEnableVertexAttribArray(aUV);
        GLES20.glVertexAttribPointer(aUV, 2, GLES20.GL_FLOAT, false, 0, uvNormal);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(aUV);
    }

    /** Читает выровненный кадр 448px на GPU (alpha=1.0 + мягкий lift теней) и отправляет в MediaPipe/6DOF. */
    void grabIfReady(int camTex, float[] camTexMat, int camRotDeg, float camAspect, final FrameSink sink) {
        if (prog == 0 || sink == null) return;
        long now = SystemClock.uptimeMillis();
        if (now - lastGrabMs < 20L) return;
        if (!busy.compareAndSet(false, true)) return;
        lastGrabMs = now;

        try {
            boolean swap = (camRotDeg == 90 || camRotDeg == 270);
            float cAsp = Math.max(0.45f, Math.min(2.2f, camAspect));
            float effAsp = swap ? (1f / cAsp) : cAsp;
            int longSide = 224;
            int tw, th;
            if (effAsp >= 1f) {
                tw = longSide;
                th = Math.max(128, (Math.round(longSide / effAsp) / 4) * 4);
            } else {
                th = longSide;
                tw = Math.max(128, (Math.round(longSide * effAsp) / 4) * 4);
            }
            ensureGrabFbo(tw, th);
            if (fbo == 0) {
                busy.set(false);
                return;
            }

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
            GLES20.glViewport(0, 0, gw, gh);
            GLES20.glDisable(GLES20.GL_DEPTH_TEST);
            GLES20.glDisable(GLES20.GL_BLEND);
            GLES20.glClearColor(0f, 0f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

            GLES20.glUseProgram(prog);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex);
            GLES20.glUniformMatrix4fv(uTexMat, 1, false, camTexMat, 0);
            GLES20.glUniform1i(uRot, camRotDeg);
            GLES20.glUniform1f(uBoost, 1f);

            GLES20.glEnableVertexAttribArray(aPos);
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quadPos);
            GLES20.glEnableVertexAttribArray(aUV);
            GLES20.glVertexAttribPointer(aUV, 2, GLES20.GL_FLOAT, false, 0, uvFlipY);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            GLES20.glDisableVertexAttribArray(aUV);

            GLES20.glPixelStorei(GLES20.GL_PACK_ALIGNMENT, 4);
            readBuf.rewind();
            GLES20.glReadPixels(0, 0, gw, gh, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, readBuf);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);

            bmpSlot = 1 - bmpSlot;
            Bitmap dst = bmpPool[bmpSlot];
            if (dst == null || dst.isRecycled() || dst.getWidth() != gw || dst.getHeight() != gh) {
                dst = Bitmap.createBitmap(gw, gh, Bitmap.Config.ARGB_8888);
                bmpPool[bmpSlot] = dst;
            }
            readBuf.rewind();
            dst.copyPixelsFromBuffer(readBuf);
            lastGrabW = gw;
            lastGrabH = gh;
            lastPreviewBmp = dst;

            frameCount++;
            if (fpsWindowStart == 0L) fpsWindowStart = now;
            fpsWindowFrames++;
            if (now - fpsWindowStart >= 1000L) {
                fps = Math.round(fpsWindowFrames * 1000f / (now - fpsWindowStart));
                fpsWindowStart = now;
                fpsWindowFrames = 0;
            }
            lastError = "";

            final Bitmap sendBmp = dst;
            trackH.post(() -> {
                try {
                    sink.onUprightFrame(sendBmp);
                } catch (Throwable t) {
                    lastError = "trk:" + t.getClass().getSimpleName();
                } finally {
                    busy.set(false);
                }
            });
        } catch (Throwable t) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            lastError = "gl:" + t.getClass().getSimpleName();
            busy.set(false);
        }
    }

    private void ensureGrabFbo(int w, int h) {
        if (fbo != 0 && gw == w && gh == h) return;
        releaseGl();
        gw = w; gh = h;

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

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, fboTex, 0);
        int st = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        if (st != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            lastError = "fbo:" + st;
            releaseGl();
            return;
        }

        readBuf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder());
    }

    private void releaseGl() {
        if (fbo != 0) { GLES20.glDeleteFramebuffers(1, new int[]{fbo}, 0); fbo = 0; }
        if (fboTex != 0) { GLES20.glDeleteTextures(1, new int[]{fboTex}, 0); fboTex = 0; }
        gw = gh = 0;
    }

    void release() {
        releaseGl();
        trackH.removeCallbacksAndMessages(null);
        trackThread.quitSafely();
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
