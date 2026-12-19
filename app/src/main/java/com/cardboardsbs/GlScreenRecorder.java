package com.cardboardsbs;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLSurfaceView;
import android.os.Build;
import android.os.Environment;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.view.Surface;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import javax.microedition.khronos.egl.EGL10;

/**
 * Встроенная запись экрана в MP4 (H.264 1280x720 30 FPS) для Android 8–17:
 * 1) Основной движок — аппаратный MediaCodec + MediaMuxer напрямую из OpenGL ES (без системных диалогов
 *    MediaProjection, без ограничений по времени, умеет писать чистый 1 глаз 16:9 или полный SBS).
 * 2) Резервный движок — Shizuku `screenrecord`, если GPU-драйвер не поддерживает EGL_RECORDABLE_ANDROID.
 * 3) Готовый MP4 сохраняется прямо в Галерею (Movies/CardboardSBS/).
 */
final class GlScreenRecorder {

    interface SaveCallback {
        void onSaved(boolean ok, String info);
    }

    static final int REC_W = 1280;
    static final int REC_H = 720;
    private static final int BITRATE = 6_000_000;
    private static final int FPS = 30;
    private static final long MIN_FRAME_INTERVAL_MS = 32L; // ~30 fps
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;

    /**
     * EGLConfigChooser для GLSurfaceView: запрашивает RGBA8888 + Depth16 с флагом EGL_RECORDABLE_ANDROID,
     * чтобы MediaCodec input Surface работал напрямую в общем EGLContext на 99% смартфонов.
     */
    static final class RecordableConfigChooser implements GLSurfaceView.EGLConfigChooser {
        @Override
        public javax.microedition.khronos.egl.EGLConfig chooseConfig(
                EGL10 egl, javax.microedition.khronos.egl.EGLDisplay display) {
            int[][] candidates = {
                    {
                            EGL10.EGL_RED_SIZE, 8,
                            EGL10.EGL_GREEN_SIZE, 8,
                            EGL10.EGL_BLUE_SIZE, 8,
                            EGL10.EGL_ALPHA_SIZE, 8,
                            EGL10.EGL_DEPTH_SIZE, 16,
                            EGL10.EGL_RENDERABLE_TYPE, 4,
                            EGL_RECORDABLE_ANDROID, 1,
                            EGL10.EGL_NONE
                    },
                    {
                            EGL10.EGL_RED_SIZE, 8,
                            EGL10.EGL_GREEN_SIZE, 8,
                            EGL10.EGL_BLUE_SIZE, 8,
                            EGL10.EGL_ALPHA_SIZE, 8,
                            EGL10.EGL_DEPTH_SIZE, 16,
                            EGL10.EGL_RENDERABLE_TYPE, 4,
                            EGL10.EGL_NONE
                    },
                    {
                            EGL10.EGL_RED_SIZE, 8,
                            EGL10.EGL_GREEN_SIZE, 8,
                            EGL10.EGL_BLUE_SIZE, 8,
                            EGL10.EGL_DEPTH_SIZE, 16,
                            EGL10.EGL_RENDERABLE_TYPE, 4,
                            EGL10.EGL_NONE
                    }
            };
            javax.microedition.khronos.egl.EGLConfig[] cfg = new javax.microedition.khronos.egl.EGLConfig[1];
            int[] num = new int[1];
            for (int[] spec : candidates) {
                if (egl.eglChooseConfig(display, spec, cfg, 1, num) && num[0] > 0 && cfg[0] != null) {
                    return cfg[0];
                }
            }
            throw new IllegalStateException("No matching EGLConfig found");
        }
    }

    private final Context appCtx;
    private final Object lock = new Object();

    private volatile boolean recording = false;
    private volatile boolean stopRequested = false;
    private volatile boolean shellFallbackActive = false;
    private volatile long startWallMs = 0L;
    private SaveCallback pendingSaveCb;

    // GL / MediaCodec state (accessed only on GL thread under lock)
    private File tempFile;
    private MediaCodec codec;
    private MediaMuxer muxer;
    private int videoTrack = -1;
    private boolean muxerStarted = false;
    private Surface inputSurface;
    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface recEglSurface = EGL14.EGL_NO_SURFACE;
    private EGLSurface prevDrawSurface = EGL14.EGL_NO_SURFACE;
    private EGLSurface prevReadSurface = EGL14.EGL_NO_SURFACE;
    private final MediaCodec.BufferInfo bufInfo = new MediaCodec.BufferInfo();
    private long startPtsNs = 0L;
    private long lastFrameMs = 0L;
    private int encodedFrames = 0;

    // Shell fallback state
    private String shellTempPath;
    private Thread shellThread;

    GlScreenRecorder(Context ctx) {
        this.appCtx = ctx.getApplicationContext();
    }

    boolean isRecording() { return recording; }

    long elapsedSeconds() {
        if (!recording || startWallMs == 0L) return 0L;
        return Math.max(0L, (SystemClock.uptimeMillis() - startWallMs) / 1000L);
    }

    String formatElapsed() {
        long s = elapsedSeconds();
        return String.format(Locale.US, "%d:%02d", s / 60L, s % 60L);
    }

    /** Запускает запись экрана (можно вызывать из UI-потока или GL-потока). */
    void start() {
        synchronized (lock) {
            if (recording) return;
            recording = true;
            stopRequested = false;
            shellFallbackActive = false;
            pendingSaveCb = null;
            startWallMs = SystemClock.uptimeMillis();
            startPtsNs = 0L;
            lastFrameMs = 0L;
            encodedFrames = 0;
        }
    }

    /** Останавливает запись и сохраняет MP4 в Галерею (Movies/CardboardSBS/). */
    void stop(final SaveCallback cb) {
        boolean wasShell;
        synchronized (lock) {
            if (!recording) return;
            wasShell = shellFallbackActive;
            pendingSaveCb = cb;
            stopRequested = true;
            if (wasShell) {
                recording = false;
                shellFallbackActive = false;
            }
        }
        if (wasShell) {
            stopShellFallback(cb);
        }
    }

    /** Экстренная остановка при закрытии Activity (без ожидания следующего GL-кадра). */
    void releaseSync() {
        boolean wasRec;
        boolean wasShell;
        synchronized (lock) {
            wasRec = recording;
            wasShell = shellFallbackActive;
            recording = false;
            stopRequested = false;
            shellFallbackActive = false;
        }
        if (!wasRec) return;
        if (wasShell) {
            stopShellFallback(null);
        } else {
            finalizeGlEncoder(null, false);
        }
    }

    /**
     * Вызывается из GL-потока каждый кадр в StereoRenderer.onDrawFrame().
     * Если возвращает true, текущий EGL-контекст переключён на поверхность записи (REC_W x REC_H) —
     * нужно отрисовать сцену и вызвать endFrameOnGlThread().
     */
    boolean beginFrameOnGlThread() {
        synchronized (lock) {
            if (stopRequested && !shellFallbackActive) {
                SaveCallback cb = pendingSaveCb;
                pendingSaveCb = null;
                stopRequested = false;
                recording = false;
                finalizeGlEncoder(cb, true);
                return false;
            }
            if (!recording || shellFallbackActive) return false;

            long now = SystemClock.uptimeMillis();
            if (lastFrameMs != 0L && now - lastFrameMs < MIN_FRAME_INTERVAL_MS) {
                return false;
            }

            if (codec == null) {
                if (!initGlEncoder()) {
                    // Автоматический откат на Shizuku screenrecord, если GPU не поддерживает EGL-запись
                    cleanupGlObjects();
                    startShellFallback();
                    return false;
                }
            }

            EGLDisplay dpy = EGL14.eglGetCurrentDisplay();
            EGLContext ctx = EGL14.eglGetCurrentContext();
            if (dpy == EGL14.EGL_NO_DISPLAY || ctx == EGL14.EGL_NO_CONTEXT || recEglSurface == EGL14.EGL_NO_SURFACE) {
                return false;
            }
            prevDrawSurface = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW);
            prevReadSurface = EGL14.eglGetCurrentSurface(EGL14.EGL_READ);
            if (!EGL14.eglMakeCurrent(dpy, recEglSurface, recEglSurface, ctx)) {
                return false;
            }
            lastFrameMs = now;
            return true;
        }
    }

    /** Завершает запись текущего кадра, возвращает экранный EGLSurface и сливает H.264 пакеты в MediaMuxer. */
    void endFrameOnGlThread() {
        synchronized (lock) {
            try {
                long nowNs = System.nanoTime();
                if (startPtsNs == 0L) startPtsNs = nowNs;
                long ptsNs = Math.max(0L, nowNs - startPtsNs);
                EGLExt.eglPresentationTimeANDROID(eglDisplay, recEglSurface, ptsNs);
                EGL14.eglSwapBuffers(eglDisplay, recEglSurface);
                encodedFrames++;
            } catch (Throwable ignored) {
            } finally {
                if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglContext != EGL14.EGL_NO_CONTEXT
                        && prevDrawSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglMakeCurrent(eglDisplay, prevDrawSurface, prevReadSurface, eglContext);
                }
            }
            drainEncoder(false);
        }
    }

    private boolean initGlEncoder() {
        try {
            eglDisplay = EGL14.eglGetCurrentDisplay();
            eglContext = EGL14.eglGetCurrentContext();
            if (eglDisplay == EGL14.EGL_NO_DISPLAY || eglContext == EGL14.EGL_NO_CONTEXT) return false;

            // Находим ТОЧНО тот же EGLConfig, с которым создан текущий EGLContext
            int[] cfgId = new int[1];
            EGLConfig matchedCfg = null;
            if (EGL14.eglQueryContext(eglDisplay, eglContext, EGL14.EGL_CONFIG_ID, cfgId, 0)) {
                int[] qAttr = {EGL14.EGL_CONFIG_ID, cfgId[0], EGL14.EGL_NONE};
                EGLConfig[] cfgs = new EGLConfig[1];
                int[] num = new int[1];
                if (EGL14.eglChooseConfig(eglDisplay, qAttr, 0, cfgs, 0, 1, num, 0) && num[0] > 0) {
                    matchedCfg = cfgs[0];
                }
            }
            if (matchedCfg == null) {
                int[] attr = {
                        EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                        EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                        EGL14.EGL_DEPTH_SIZE, 16,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL_RECORDABLE_ANDROID, 1,
                        EGL14.EGL_NONE
                };
                EGLConfig[] cfgs = new EGLConfig[1];
                int[] num = new int[1];
                if (EGL14.eglChooseConfig(eglDisplay, attr, 0, cfgs, 0, 1, num, 0) && num[0] > 0) {
                    matchedCfg = cfgs[0];
                }
            }
            if (matchedCfg == null) return false;

            File dir = new File(appCtx.getCacheDir(), "rec");
            dir.mkdirs();
            tempFile = new File(dir, "rec_" + System.currentTimeMillis() + ".mp4");

            MediaFormat fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, REC_W, REC_H);
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, BITRATE);
            fmt.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
            fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            inputSurface = codec.createInputSurface();
            codec.start();

            int[] surfAttribs = {EGL14.EGL_NONE};
            recEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, matchedCfg, inputSurface, surfAttribs, 0);
            if (recEglSurface == null || recEglSurface == EGL14.EGL_NO_SURFACE) return false;

            muxer = new MediaMuxer(tempFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            videoTrack = -1;
            muxerStarted = false;
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void drainEncoder(boolean eos) {
        if (codec == null) return;
        try {
            if (eos) codec.signalEndOfInputStream();
            int loops = 0;
            while (loops++ < (eos ? 80 : 12)) {
                int outIdx = codec.dequeueOutputBuffer(bufInfo, eos ? 10_000L : 0L);
                if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (!eos) break;
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (!muxerStarted && muxer != null) {
                        videoTrack = muxer.addTrack(codec.getOutputFormat());
                        muxer.start();
                        muxerStarted = true;
                    }
                } else if (outIdx >= 0) {
                    ByteBuffer data = codec.getOutputBuffer(outIdx);
                    if (data != null && (bufInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                            && bufInfo.size > 0 && muxerStarted && muxer != null && videoTrack >= 0) {
                        data.position(bufInfo.offset);
                        data.limit(bufInfo.offset + bufInfo.size);
                        muxer.writeSampleData(videoTrack, data, bufInfo);
                    }
                    codec.releaseOutputBuffer(outIdx, false);
                    if ((bufInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                }
            }
        } catch (Throwable ignored) { }
    }

    private void finalizeGlEncoder(final SaveCallback cb, boolean sendEos) {
        final File finished;
        final boolean hasData;
        synchronized (lock) {
            if (sendEos && codec != null) {
                drainEncoder(true);
            }
            hasData = muxerStarted && encodedFrames > 2 && tempFile != null && tempFile.exists();
            finished = tempFile;
            cleanupGlObjects();
        }
        if (hasData && finished != null) {
            new Thread(() -> {
                String saved = exportToGallery(appCtx, finished);
                try { finished.delete(); } catch (Throwable ignored) { }
                if (cb != null) cb.onSaved(saved != null, saved != null ? saved : "save failed");
            }, "rec-save").start();
        } else {
            if (finished != null) {
                try { finished.delete(); } catch (Throwable ignored) { }
            }
            if (cb != null) cb.onSaved(false, "no frames");
        }
    }

    private void cleanupGlObjects() {
        try {
            if (recEglSurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglDestroySurface(eglDisplay, recEglSurface);
            }
        } catch (Throwable ignored) { }
        recEglSurface = EGL14.EGL_NO_SURFACE;
        try { if (codec != null) { codec.stop(); codec.release(); } } catch (Throwable ignored) { }
        codec = null;
        try { if (inputSurface != null) inputSurface.release(); } catch (Throwable ignored) { }
        inputSurface = null;
        try {
            if (muxer != null) {
                if (muxerStarted) muxer.stop();
                muxer.release();
            }
        } catch (Throwable ignored) { }
        muxer = null;
        muxerStarted = false;
        videoTrack = -1;
        tempFile = null;
    }

    // ---------------- Резервная запись через Shizuku screenrecord ----------------

    private void startShellFallback() {
        shellFallbackActive = true;
        final String path = "/data/local/tmp/csbs_rec_" + System.currentTimeMillis() + ".mp4";
        shellTempPath = path;
        shellThread = new Thread(() -> Shell.run("screenrecord --bit-rate 6000000 " + path), "rec-shell");
        shellThread.start();
    }

    private void stopShellFallback(final SaveCallback cb) {
        final String path = shellTempPath;
        shellTempPath = null;
        new Thread(() -> {
            Shell.run("pkill -2 screenrecord || killall -2 screenrecord || true");
            try { Thread.sleep(850); } catch (InterruptedException ignored) { }
            String saved = null;
            if (path != null) {
                File local = new File(appCtx.getCacheDir(), "rec_shell_" + System.currentTimeMillis() + ".mp4");
                Shell.run("cp " + path + " " + local.getAbsolutePath() + " && chmod 644 " + local.getAbsolutePath());
                Shell.run("rm -f " + path);
                if (local.exists() && local.length() > 8000L) {
                    saved = exportToGallery(appCtx, local);
                }
                try { local.delete(); } catch (Throwable ignored) { }
            }
            if (cb != null) cb.onSaved(saved != null, saved != null ? saved : "screenrecord failed");
        }, "rec-shell-stop").start();
    }

    /** Публикует MP4 в Movies/CardboardSBS/ через MediaStore (Android 10+) или Movies + MediaScanner (Android 8–9). */
    private static String exportToGallery(Context ctx, File src) {
        String name = "CardboardSBS_"
                + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".mp4";
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentResolver cr = ctx.getContentResolver();
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                cv.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
                cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/CardboardSBS");
                cv.put(MediaStore.MediaColumns.IS_PENDING, 1);
                Uri uri = cr.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) return null;
                try (InputStream in = new FileInputStream(src);
                     OutputStream out = cr.openOutputStream(uri)) {
                    if (out == null) return null;
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                cv.clear();
                cv.put(MediaStore.MediaColumns.IS_PENDING, 0);
                cr.update(uri, cv, null, null);
                return "Movies/CardboardSBS/" + name;
            } else {
                File outDir = ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES);
                if (outDir == null) outDir = ctx.getFilesDir();
                File dir = new File(outDir, "CardboardSBS");
                dir.mkdirs();
                File dst = new File(dir, name);
                try (InputStream in = new FileInputStream(src);
                     OutputStream out = new FileOutputStream(dst)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                MediaScannerConnection.scanFile(ctx, new String[]{dst.getAbsolutePath()}, new String[]{"video/mp4"}, null);
                return dst.getAbsolutePath();
            }
        } catch (Throwable ignored) {
            return null;
        }
    }
}
