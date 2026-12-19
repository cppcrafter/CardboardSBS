package com.cardboardsbs;

import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;
import java.lang.reflect.Method;
import java.util.Locale;
import org.lsposed.hiddenapibypass.HiddenApiBypass;
import rikka.shizuku.ShizukuBinderWrapper;
import rikka.shizuku.SystemServiceHelper;

/**
 * Отправляет события геймпада/клавиатуры/касаний на виртуальный дисплей через InputManager (права Shizuku).
 * Совместим с Android 8.0 (API 26) — Android 17 (API 37).
 * Если Binder-инъекция касаний отклонена прошивкой, автоматически дублирует клик/свайп через shell `input -d`.
 */
final class Injector {
    private final Object im;
    private final Method injectMethod;
    private final int injectArgCount;
    private final Method setDisplayId; // null на Android 8–9
    private final HandlerThread ht;
    private final Handler h;

    private volatile boolean touchBinderFailed = false;
    private volatile int touchOkCount = 0;

    Injector() throws Exception {
        Compat.bypassHiddenApi();
        IBinder b = SystemServiceHelper.getSystemService("input");
        Class<?> stub = Class.forName("android.hardware.input.IInputManager$Stub");
        im = stub.getMethod("asInterface", IBinder.class).invoke(null, new ShizukuBinderWrapper(b));
        Class<?> iface = Class.forName("android.hardware.input.IInputManager");

        Method found = findInjectMethod(iface);
        if (found == null) {
            throw new NoSuchMethodException("IInputManager.injectInputEvent not found (API " + Build.VERSION.SDK_INT + ")");
        }
        found.setAccessible(true);
        injectMethod = found;
        injectArgCount = found.getParameterTypes().length;

        Method sdi = null;
        try {
            sdi = InputEvent.class.getMethod("setDisplayId", int.class);
        } catch (Throwable ignored) {
            if (Build.VERSION.SDK_INT >= 28) {
                try {
                    sdi = HiddenApiBypass.getDeclaredMethod(InputEvent.class, "setDisplayId", int.class);
                } catch (Throwable ignored2) { }
            }
        }
        if (sdi != null) {
            try { sdi.setAccessible(true); } catch (Throwable ignored) { }
        }
        setDisplayId = sdi;

        ht = new HandlerThread("inject");
        ht.start();
        h = new Handler(ht.getLooper());
    }

    private static Method findInjectMethod(Class<?> iface) {
        try { return iface.getMethod("injectInputEvent", InputEvent.class, int.class); }
        catch (Throwable ignored) { }
        try { return iface.getMethod("injectInputEvent", InputEvent.class, int.class, int.class); }
        catch (Throwable ignored) { }
        try { return iface.getMethod("injectInputEventToTarget", InputEvent.class, int.class, int.class); }
        catch (Throwable ignored) { }
        for (Method m : iface.getDeclaredMethods()) {
            String n = m.getName();
            if (!n.startsWith("injectInputEvent")) continue;
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length == 2 && pt[0] == InputEvent.class && pt[1] == int.class) return m;
            if (pt.length == 3 && pt[0] == InputEvent.class && pt[1] == int.class && pt[2] == int.class) return m;
        }
        return null;
    }

    boolean didTouchBinderFail() { return touchBinderFailed; }
    int getTouchOkCount() { return touchOkCount; }

    String describeMode() {
        return injectMethod.getName() + "(" + injectArgCount + " args)"
                + (setDisplayId != null ? " + setDisplayId" : " (Android 8-9 mode)");
    }

    /** Синхронная отправка в вызывающем потоке. Событие не освобождается. */
    boolean sendNow(InputEvent ev, int displayId) {
        try {
            if (setDisplayId != null && displayId >= 0) {
                setDisplayId.invoke(ev, displayId);
            }
            Object r = (injectArgCount == 2)
                    ? injectMethod.invoke(im, ev, 0)
                    : injectMethod.invoke(im, ev, 0, -1);
            if (r instanceof Boolean && !((Boolean) r)) {
                Debug.failed++;
                Debug.lastError = T.t("injectInputEvent вернул false");
                return false;
            }
            Debug.sent++;
            return true;
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            Debug.failed++;
            Debug.lastError = c.toString();
            return false;
        }
    }

    void raw(InputEvent ev, int displayId) {
        sendNow(ev, displayId);
    }

    void sendOwned(final InputEvent ev, final int displayId) {
        h.post(() -> {
            boolean ok = sendNow(ev, displayId);
            if (ev instanceof MotionEvent) {
                MotionEvent me = (MotionEvent) ev;
                if ((me.getSource() & android.view.InputDevice.SOURCE_TOUCHSCREEN) == android.view.InputDevice.SOURCE_TOUCHSCREEN) {
                    if (ok) touchOkCount++;
                    else touchBinderFailed = true;
                }
                me.recycle();
            }
        });
    }

    /** Резервная отправка клика/свайпа через shell `input -d` на случай блокировки Binder-касаний прошивкой. */
    void shellTouchFallback(final int displayId, final float x0, final float y0,
                            final float x1, final float y1, final long durationMs) {
        h.post(() -> {
            int ix0 = Math.round(x0), iy0 = Math.round(y0);
            int ix1 = Math.round(x1), iy1 = Math.round(y1);
            float dist = (float) Math.hypot(ix1 - ix0, iy1 - iy0);
            String cmd;
            if (dist < 18f && durationMs < 400L) {
                cmd = String.format(Locale.US, "input -d %d tap %d %d", displayId, ix0, iy0);
            } else {
                int dur = (int) Math.max(80L, Math.min(800L, durationMs));
                cmd = String.format(Locale.US, "input -d %d swipe %d %d %d %d %d",
                        displayId, ix0, iy0, ix1, iy1, dur);
            }
            Shell.run(cmd);
            touchOkCount++;
        });
    }

    void key(KeyEvent e, int displayId) {
        sendOwned(new KeyEvent(e), displayId);
    }

    void motion(MotionEvent e, int displayId) {
        sendOwned(MotionEvent.obtain(e), displayId);
    }

    void close() {
        h.removeCallbacksAndMessages(null);
        ht.quitSafely();
    }
}
