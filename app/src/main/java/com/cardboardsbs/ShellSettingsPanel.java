package com.cardboardsbs;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.MotionEvent;

final class ShellSettingsPanel {

    interface Callback {
        void onSettingsChanged(boolean reloadShellTheme, boolean toggleMrTo, boolean applyMr);
    }

    static final int TEX_W = 1024;
    static final int TEX_H = 740;
    private static final int ROWS = 8;
    private static final float ROW_TOP = 94f;
    private static final float ROW_H = 77f;

    private final Context ctx;
    private final ShellConfig cfg;
    private final Callback cb;

    private Bitmap bmp;
    private Canvas canvas;
    private volatile boolean dirty = true;
    private int hoveredRow = -1, hoveredBtn = -1;
    private boolean currentMr = false;

    private final Paint bgP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint brdP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint titleP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint lblP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint btnTxtP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF tmp = new RectF();

    ShellSettingsPanel(Context ctx, ShellConfig cfg, Callback cb) {
        this.ctx = ctx.getApplicationContext();
        this.cfg = cfg;
        this.cb = cb;
        brdP.setStyle(Paint.Style.STROKE);
        brdP.setStrokeWidth(3f);
        titleP.setTextSize(38f);
        titleP.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        lblP.setTextSize(24f);
        lblP.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        btnTxtP.setTextSize(21f);
        btnTxtP.setTextAlign(Paint.Align.CENTER);
        btnTxtP.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
    }

    void markDirty() { dirty = true; }
    void setCurrentMr(boolean mr) { if (currentMr != mr) { currentMr = mr; dirty = true; } }

    void onHover(float nx, float ny, boolean inside) {
        int r = -1, b = -1;
        if (inside) { int[] h = hitTest(nx * TEX_W, ny * TEX_H); r = h[0]; b = h[1]; }
        if (r != hoveredRow || b != hoveredBtn) { hoveredRow = r; hoveredBtn = b; dirty = true; }
    }

    void onTouch(int action, float nx, float ny) {
        if (action != MotionEvent.ACTION_UP) return;
        int[] h = hitTest(nx * TEX_W, ny * TEX_H);
        int row = h[0], col = h[1];
        if (row < 0 || col < 0) return;
        boolean reloadTheme = false, applyMr = false, mrTarget = currentMr;
        switch (row) {
            case 0: Prefs.setShellUiStyle(ctx, col == 0 ? Prefs.SHELL_UI_STANDARD : Prefs.SHELL_UI_UNIVERSAL); reloadTheme = true; break;
            case 1: Prefs.setShellThemePreset(ctx, col); reloadTheme = true; break;
            case 2: Prefs.setShellColsOverride(ctx, 4 + col); cfg.columns = 4 + col; reloadTheme = true; break;
            case 3: applyMr = true; mrTarget = (col == 1); currentMr = mrTarget; break;
            case 4: Prefs.setInputMode(ctx, col); break;
            case 5: Prefs.setCtrlTrackMode(ctx, col); break;
            case 6: Prefs.setHandFingerPoke(ctx, col == 0); break;
            case 7: int lc = (col == 0) ? 1 : (col == 1 ? 2 : 0); T.set(ctx, lc); reloadTheme = true; break;
        }
        dirty = true;
        if (cb != null) cb.onSettingsChanged(reloadTheme, mrTarget, applyMr);
    }

    private int[] hitTest(float px, float py) {
        if (py < ROW_TOP || py > ROW_TOP + ROWS * ROW_H) return new int[]{-1, -1};
        int row = (int) ((py - ROW_TOP) / ROW_H);
        if (row < 0 || row >= ROWS) return new int[]{-1, -1};
        float bx0 = 330f, bx1 = TEX_W - 28f;
        if (px < bx0 || px > bx1) return new int[]{-1, -1};
        int count = (row == 0 || row == 3 || row == 6) ? 2 : (row == 1 ? ShellConfig.THEME_NAMES.length : (row == 2 ? 4 : 3));
        int col = (int) ((px - bx0) / ((bx1 - bx0) / count));
        return (col >= 0 && col < count) ? new int[]{row, col} : new int[]{-1, -1};
    }

    Bitmap renderIfDirty() {
        if (!dirty && bmp != null) return null;
        dirty = false;
        if (bmp == null) { bmp = Bitmap.createBitmap(TEX_W, TEX_H, Bitmap.Config.ARGB_8888); canvas = new Canvas(bmp); }
        Canvas c = canvas;
        c.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR);
        tmp.set(3, 3, TEX_W - 3, TEX_H - 3);
        bgP.setColor(cfg.panelBg); c.drawRoundRect(tmp, 32f, 32f, bgP);
        brdP.setColor(cfg.panelBorder); c.drawRoundRect(tmp, 32f, 32f, brdP);
        titleP.setColor(cfg.textPrimary); c.drawText(T.t("Настройки оболочки"), 34f, 62f, titleP);
        bgP.setColor(0x33FFFFFF); c.drawRect(34f, 84f, TEX_W - 34f, 86f, bgP);

        String[] rowTitles = {
                T.t("Вид интерфейса"), T.t("Тема оболочки"), T.t("Колонки сетки"),
                T.t("Фон среды"), T.t("Управление"), T.t("Трекинг джойстика"), T.t("Нажатие пальцами"), T.t("Язык")
        };
        String[][] opts = {
                {T.t("Стандартный"), T.t("Универсальный")},
                {"ZIP", T.t("Изумруд"), T.t("Графит"), T.t("Светлая"), T.t("Неон"), T.t("Океан")},
                {"4", "5", "6", "7"},
                {"VR", "MR"},
                {T.t("Контроллер"), T.t("Авто"), T.t("Руки+Контр")},
                {"3DOF", T.t("Камера 6DOF"), T.t("Рука+Джой")},
                {T.t("ВКЛ"), T.t("ВЫКЛ")},
                {"English", "Português", "Русский"}
        };
        int[] selected = {
                Prefs.shellUiStyle(ctx), Prefs.shellThemePreset(ctx),
                Math.max(4, Math.min(7, cfg.columns)) - 4, currentMr ? 1 : 0,
                Prefs.inputMode(ctx), Prefs.ctrlTrackMode(ctx),
                Prefs.handFingerPoke(ctx) ? 0 : 1,
                (T.lang == 1) ? 0 : (T.lang == 2 ? 1 : 2)
        };
        lblP.setColor(cfg.textPrimary);
        for (int r = 0; r < ROWS; r++) {
            float y0 = ROW_TOP + r * ROW_H, cy = y0 + ROW_H * 0.5f;
            c.drawText(rowTitles[r], 34f, cy + 8f, lblP);
            float bx0 = 330f, bx1 = TEX_W - 28f;
            int cnt = opts[r].length;
            float slotW = (bx1 - bx0) / cnt;
            for (int k = 0; k < cnt; k++) {
                tmp.set(bx0 + k * slotW + 5f, y0 + 12f, bx0 + (k + 1) * slotW - 5f, y0 + ROW_H - 12f);
                boolean sel = (k == selected[r]), hov = (r == hoveredRow && k == hoveredBtn);
                bgP.setColor(sel ? cfg.accent : (hov ? 0x55FFFFFF : 0x28FFFFFF));
                c.drawRoundRect(tmp, 18f, 18f, bgP);
                if (hov) { brdP.setColor(Color.WHITE); c.drawRoundRect(tmp, 18f, 18f, brdP); }
                btnTxtP.setColor(sel ? 0xFF0A1418 : cfg.textPrimary);
                btnTxtP.setTextSize(opts[r][k].length() > 9 ? 17.5f : 20.5f);
                c.drawText(opts[r][k], tmp.centerX(), tmp.centerY() + 7f, btnTxtP);
            }
        }
        return bmp;
    }

    void release() {
        if (bmp != null && !bmp.isRecycled()) { try { bmp.recycle(); } catch (Throwable ignored) { } bmp = null; }
    }
}
