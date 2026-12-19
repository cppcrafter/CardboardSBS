package com.cardboardsbs;

import android.app.Application;
import android.content.Context;
import java.io.PrintWriter;
import java.io.StringWriter;

/** Перехватывает необработанные исключения с самого старта процесса (до запуска Activity). */
public final class App extends Application {

    private static volatile boolean hooked;

    @Override protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        installCrashHook(base);
    }

    @Override public void onCreate() {
        super.onCreate();
        installCrashHook(this);
    }

    static void installCrashHook(final Context ctx) {
        if (hooked || ctx == null) return;
        hooked = true;
        final Context appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                StringWriter sw = new StringWriter();
                sw.append("Thread: ").append(t != null ? t.getName() : "?").append('\n');
                e.printStackTrace(new PrintWriter(sw));
                Prefs.putsNow(appCtx, "crash", sw.toString());
            } catch (Throwable ignored) { }
            if (prev != null) prev.uncaughtException(t, e);
        });
    }
}
