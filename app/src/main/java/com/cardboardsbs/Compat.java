package com.cardboardsbs;

import android.app.Activity;
import android.content.Context;
import android.graphics.Insets;
import android.os.Build;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Surface;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import org.lsposed.hiddenapibypass.HiddenApiBypass;

/**
 * Единый слой совместимости Android 8.0 (API 26) — Android 17 (API 37):
 * - Безопасный обход hidden API (только API 28+, HiddenApiBypass 6.2).
 * - Современный полноэкранный режим и вырез камеры (WindowInsetsController на API 30+, fallback на API 26–29).
 * - Автоматические отступы под edge-to-edge на Android 15 / 16 / 17.
 * - Безопасное получение поворота, ID и реальных метрик дисплея.
 */
final class Compat {

    private static volatile boolean bypassed;

    /** Открывает доступ к скрытым системным методам на Android 9–17 (на Android 8 не требуется). */
    static void bypassHiddenApi() {
        if (bypassed || Build.VERSION.SDK_INT < 28) return;
        try {
            HiddenApiBypass.addHiddenApiExemptions("");
            bypassed = true;
        } catch (Throwable ignored) {
            try {
                HiddenApiBypass.addHiddenApiExemptions("L");
                bypassed = true;
            } catch (Throwable ignored2) { }
        }
    }

    /** Возвращает текущий поворот дисплея (Surface.ROTATION_*) на Android 8–17. */
    @SuppressWarnings("deprecation")
    static int displayRotation(Context ctx) {
        try {
            if (Build.VERSION.SDK_INT >= 30 && ctx instanceof Activity) {
                Display d = ctx.getDisplay();
                if (d != null) return d.getRotation();
            }
            WindowManager wm = (ctx instanceof Activity)
                    ? ((Activity) ctx).getWindowManager()
                    : (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) {
                Display d = wm.getDefaultDisplay();
                if (d != null) return d.getRotation();
            }
        } catch (Throwable ignored) { }
        return Surface.ROTATION_90;
    }

    /** Возвращает ID текущего дисплея Activity на Android 8–17. */
    @SuppressWarnings("deprecation")
    static int displayId(Activity act) {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                Display d = act.getDisplay();
                if (d != null) return d.getDisplayId();
            }
            Display d = act.getWindowManager().getDefaultDisplay();
            if (d != null) return d.getDisplayId();
        } catch (Throwable ignored) { }
        return Display.DEFAULT_DISPLAY;
    }

    /** Возвращает реальные DisplayMetrics (включая точные xdpi/ydpi) на Android 8–17. */
    @SuppressWarnings("deprecation")
    static DisplayMetrics realMetrics(Activity act) {
        DisplayMetrics dm = new DisplayMetrics();
        try {
            Display d = (Build.VERSION.SDK_INT >= 30) ? act.getDisplay() : null;
            if (d == null) d = act.getWindowManager().getDefaultDisplay();
            if (d != null) {
                d.getRealMetrics(dm);
                if (dm.xdpi > 10f && dm.ydpi > 10f) return dm;
            }
        } catch (Throwable ignored) { }
        dm.setTo(act.getResources().getDisplayMetrics());
        return dm;
    }

    /** Включает отрисовку поверх выреза камеры (Android 9–17; на Android 8 безопасно пропускается). */
    static void enableCutout(Activity act) {
        if (Build.VERSION.SDK_INT < 28) return;
        try {
            WindowManager.LayoutParams lp = act.getWindow().getAttributes();
            if (Build.VERSION.SDK_INT >= 30) {
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            } else {
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            }
            act.getWindow().setAttributes(lp);
        } catch (Throwable ignored) { }
    }

    /** Включает полноэкранный режим без системных панелей (API 30+ WindowInsetsController, API 26–29 legacy flags). */
    @SuppressWarnings("deprecation")
    static void enableImmersive(Activity act) {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                act.getWindow().setDecorFitsSystemWindows(false);
                WindowInsetsController ctrl = act.getWindow().getInsetsController();
                if (ctrl != null) {
                    ctrl.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                    ctrl.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    return;
                }
            }
            act.getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        } catch (Throwable ignored) { }
    }

    /**
     * Защищает контент обычных экранов (MainActivity / DiagActivity) от наложения статус-бара
     * и нижней полосы жестов при принудительном edge-to-edge на Android 15 / 16 / 17.
     */
    @SuppressWarnings("deprecation")
    static void applySafeSystemInsets(final View target, final int baseL, final int baseT,
                                      final int baseR, final int baseB) {
        target.setPadding(baseL, baseT, baseR, baseB);
        target.setOnApplyWindowInsetsListener((v, insets) -> {
            int l = 0, t = 0, r = 0, b = 0;
            if (Build.VERSION.SDK_INT >= 30) {
                Insets ins = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                l = ins.left; t = ins.top; r = ins.right; b = ins.bottom;
            } else {
                l = insets.getSystemWindowInsetLeft();
                t = insets.getSystemWindowInsetTop();
                r = insets.getSystemWindowInsetRight();
                b = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(baseL + l, baseT + t, baseR + r, baseB + b);
            return insets;
        });
        target.requestApplyInsets();
    }
}
