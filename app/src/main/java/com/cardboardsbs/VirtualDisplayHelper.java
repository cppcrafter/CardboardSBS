package com.cardboardsbs;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.view.Surface;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import rikka.shizuku.ShizukuBinderWrapper;
import rikka.shizuku.SystemServiceHelper;

/**
 * Создаёт виртуальный дисплей для запуска приложений (Telegram, Minecraft, Roblox и др.):
 * 1) На Android 11–17 сначала пытается создать доверенный сенсорный дисплей через Shizuku (IDisplayManager)
 *    с флагами TRUSTED | SUPPORTS_TOUCH | OWN_DISPLAY_GROUP | OWN_FOCUS — это не даёт Android/HyperOS
 *    выбрасывать приложения на главный экран и разрешает полноценный ввод касаниями (лазером и руками).
 * 2) Если системный вызов недоступен на конкретной прошивке — прозрачно откатывается на стандартный DisplayManager.
 */
final class VirtualDisplayHelper {

    private static final int FLAG_PUBLIC = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC;
    private static final int FLAG_OWN_CONTENT_ONLY = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY;
    private static final int FLAG_SUPPORTS_TOUCH = 1 << 6;
    private static final int FLAG_ROTATES_WITH_CONTENT = 1 << 7;
    private static final int FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 << 8;
    private static final int FLAG_TRUSTED = 1 << 10;
    private static final int FLAG_OWN_DISPLAY_GROUP = 1 << 11;
    private static final int FLAG_ALWAYS_UNLOCKED = 1 << 12;
    private static final int FLAG_OWN_FOCUS = 1 << 14;

    final int displayId;
    final boolean trusted;
    private final VirtualDisplay standardVd;
    private final Object idm;
    private final Object callbackProxy;
    private final Method setSurfaceMethod;
    private final Method releaseMethod;

    private VirtualDisplayHelper(int displayId, boolean trusted, VirtualDisplay standardVd,
                                 Object idm, Object callbackProxy,
                                 Method setSurfaceMethod, Method releaseMethod) {
        this.displayId = displayId;
        this.trusted = trusted;
        this.standardVd = standardVd;
        this.idm = idm;
        this.callbackProxy = callbackProxy;
        this.setSurfaceMethod = setSurfaceMethod;
        this.releaseMethod = releaseMethod;
    }

    static VirtualDisplayHelper create(Context ctx, String name, int w, int h, int dpi, Surface surface) {
        // Попытка 1: доверенный сенсорный виртуальный дисплей через Shizuku (Android 11+)
        if (Build.VERSION.SDK_INT >= 30) {
            // БЕЗ FLAG_ROTATES_WITH_CONTENT — иначе портретные приложения (лобби Roblox и т.п.) ложатся набок 90°!
            int fullFlags = FLAG_PUBLIC | FLAG_OWN_CONTENT_ONLY | FLAG_SUPPORTS_TOUCH
                    | FLAG_DESTROY_CONTENT_ON_REMOVAL
                    | FLAG_TRUSTED | FLAG_OWN_DISPLAY_GROUP | FLAG_ALWAYS_UNLOCKED | FLAG_OWN_FOCUS;
            VirtualDisplayHelper h1 = tryCreateTrusted(name, w, h, dpi, surface, fullFlags);
            if (h1 != null) return h1;

            int basicTrusted = FLAG_PUBLIC | FLAG_OWN_CONTENT_ONLY | FLAG_SUPPORTS_TOUCH
                    | FLAG_DESTROY_CONTENT_ON_REMOVAL | FLAG_TRUSTED;
            VirtualDisplayHelper h2 = tryCreateTrusted(name, w, h, dpi, surface, basicTrusted);
            if (h2 != null) return h2;
        }

        // Попытка 2: стандартный DisplayManager (работает на всех Android 8–17)
        DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        VirtualDisplay vd = dm.createVirtualDisplay(name, w, h, dpi, surface,
                FLAG_PUBLIC | FLAG_OWN_CONTENT_ONLY);
        int id = vd.getDisplay().getDisplayId();
        return new VirtualDisplayHelper(id, false, vd, null, null, null, null);
    }

    private static VirtualDisplayHelper tryCreateTrusted(String name, int w, int h, int dpi,
                                                         Surface surface, int flags) {
        try {
            Compat.bypassHiddenApi();
            IBinder raw = SystemServiceHelper.getSystemService("display");
            if (raw == null) return null;
            Class<?> stubCls = Class.forName("android.hardware.display.IDisplayManager$Stub");
            Object idm = stubCls.getMethod("asInterface", IBinder.class)
                    .invoke(null, new ShizukuBinderWrapper(raw));
            Class<?> idmCls = Class.forName("android.hardware.display.IDisplayManager");
            Class<?> cbCls = Class.forName("android.hardware.display.IVirtualDisplayCallback");
            Class<?> cfgCls = Class.forName("android.hardware.display.VirtualDisplayConfig");
            Class<?> bldCls = Class.forName("android.hardware.display.VirtualDisplayConfig$Builder");

            Object bld = bldCls.getConstructor(String.class, int.class, int.class, int.class)
                    .newInstance(name, w, h, dpi);
            bldCls.getMethod("setSurface", Surface.class).invoke(bld, surface);
            bldCls.getMethod("setFlags", int.class).invoke(bld, flags);
            Object cfg = bldCls.getMethod("build").invoke(bld);

            final Binder token = new Binder();
            Object cbProxy = Proxy.newProxyInstance(
                    cbCls.getClassLoader(),
                    new Class<?>[]{cbCls},
                    (proxy, method, args) -> {
                        if ("asBinder".equals(method.getName())) return token;
                        return null;
                    });

            Method createM = null;
            for (Method m : idmCls.getDeclaredMethods()) {
                if (!"createVirtualDisplay".equals(m.getName())) continue;
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length == 4 && pt[0] == cfgCls && pt[1] == cbCls && pt[3] == String.class) {
                    createM = m;
                    break;
                }
            }
            if (createM == null) return null;
            createM.setAccessible(true);
            Object res = createM.invoke(idm, cfg, cbProxy, null, "com.android.shell");
            if (!(res instanceof Integer)) return null;
            int id = (Integer) res;
            if (id <= 0) return null;

            Method setSurf = null;
            Method relM = null;
            try {
                setSurf = idmCls.getMethod("setVirtualDisplaySurface", cbCls, Surface.class);
                setSurf.setAccessible(true);
            } catch (Throwable ignored) { }
            try {
                relM = idmCls.getMethod("releaseVirtualDisplay", cbCls);
                relM.setAccessible(true);
            } catch (Throwable ignored) { }
            return new VirtualDisplayHelper(id, true, null, idm, cbProxy, setSurf, relM);
        } catch (Throwable ignored) {
            return null;
        }
    }

    void setSurface(Surface s) {
        try {
            if (standardVd != null) {
                standardVd.setSurface(s);
            } else if (idm != null && setSurfaceMethod != null && callbackProxy != null) {
                setSurfaceMethod.invoke(idm, callbackProxy, s);
            }
        } catch (Throwable ignored) { }
    }

    void release() {
        try {
            if (standardVd != null) {
                standardVd.release();
            } else if (idm != null && releaseMethod != null && callbackProxy != null) {
                releaseMethod.invoke(idm, callbackProxy);
            }
        } catch (Throwable ignored) { }
    }
}
