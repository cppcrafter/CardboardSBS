package com.cardboardsbs;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.InputStream;

/**
 * Окно «Смешнявки» (открывается по нажатию на «Сделано Mobile_mr с ❤️»):
 * - «Бегающие пиксели» (включает/выключает 3 бегающих Пикселей поверх экрана).
 * - «Жирный пиксель» (показывает фото Пикселя с режимом «ещё жирнее»).
 */
final class FunDialog {

    private static final int BG_DARK = 0xFF141A19;
    private static final int CARD_BG = 0xFF222B29;
    private static final int CARD_ON = 0xFF283A37;
    private static final int ACCENT  = 0xFF7AD7CC;
    private static final int TEXT_HI = 0xFFEAF3F1;

    static void show(final Activity act, final Runnable onRunningChanged) {
        final float d = act.getResources().getDisplayMetrics().density;
        final Dialog dlg = new Dialog(act);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(d, 18), dp(d, 18), dp(d, 18), dp(d, 16));
        root.setBackground(roundRect(BG_DARK, dp(d, 24), 0x337AD7CC, dp(d, 1)));

        TextView title = new TextView(act);
        title.setText(T.t("Смешнявки"));
        title.setTextColor(TEXT_HI);
        title.setTextSize(20);
        title.setTypeface(null, Typeface.BOLD);
        title.setPadding(dp(d, 4), 0, dp(d, 4), dp(d, 14));
        root.addView(title);

        // --- Карточка 1: «Бегающие пиксели» ---
        final boolean[] runOn = {Prefs.geti(act, "fun_running_pixel", 0) == 1};
        final ToggleDot dot = new ToggleDot(act);
        dot.setChecked(runOn[0]);

        final FrameLayout runCard = makeCard(act, d, true, T.t("Бегающие пиксели"), dot, runOn[0]);
        runCard.setOnClickListener(v -> {
            runOn[0] = !runOn[0];
            Prefs.puti(act, "fun_running_pixel", runOn[0] ? 1 : 0);
            dot.setChecked(runOn[0]);
            runCard.setBackground(roundRect(runOn[0] ? CARD_ON : CARD_BG, dp(d, 20),
                    runOn[0] ? ACCENT : 0x22FFFFFF, dp(d, runOn[0] ? 2 : 1)));
            if (onRunningChanged != null) onRunningChanged.run();
        });
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp1.bottomMargin = dp(d, 12);
        root.addView(runCard, lp1);

        // --- Карточка 2: «Жирный пиксель» ---
        FrameLayout fatCard = makeCard(act, d, false, T.t("Жирный пиксель"), null, false);
        fatCard.setOnClickListener(v -> showFatPixelDialog(act));
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp2.bottomMargin = dp(d, 16);
        root.addView(fatCard, lp2);

        // Кнопка «Закрыть»
        Button close = new Button(act);
        close.setAllCaps(false);
        close.setText(T.t("Закрыть"));
        close.setTextColor(TEXT_HI);
        close.setBackground(roundRect(0xFF2B3533, dp(d, 14), 0x33FFFFFF, dp(d, 1)));
        close.setOnClickListener(v -> dlg.dismiss());
        root.addView(close, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(d, 44)));

        dlg.setContentView(root);
        if (dlg.getWindow() != null) {
            dlg.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int sw = act.getResources().getDisplayMetrics().widthPixels;
            dlg.getWindow().setLayout(Math.min(dp(d, 380), Math.round(sw * 0.92f)),
                    ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        dlg.show();
    }

    private static FrameLayout makeCard(Context c, float d, boolean motionIcon, String label,
                                        ToggleDot dot, boolean active) {
        FrameLayout card = new FrameLayout(c);
        card.setBackground(roundRect(active ? CARD_ON : CARD_BG, dp(d, 20),
                active ? ACCENT : 0x22FFFFFF, dp(d, active ? 2 : 1)));
        card.setPadding(dp(d, 18), dp(d, 18), dp(d, 18), dp(d, 18));

        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        CardIcon icon = new CardIcon(c, motionIcon);
        row.addView(icon, new LinearLayout.LayoutParams(dp(d, 32), dp(d, 32)));

        TextView tv = new TextView(c);
        tv.setText(label);
        tv.setTextColor(TEXT_HI);
        tv.setTextSize(18);
        tv.setPadding(dp(d, 16), 0, dp(d, 28), 0);
        row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        card.addView(row, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL));

        if (dot != null) {
            FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(dp(d, 22), dp(d, 22),
                    Gravity.END | Gravity.CENTER_VERTICAL);
            card.addView(dot, dlp);
        }
        return card;
    }

    private static void showFatPixelDialog(final Activity act) {
        final float d = act.getResources().getDisplayMetrics().density;
        Bitmap bmp = null;
        try (InputStream in = act.getAssets().open("pixel_photo.jpg")) {
            bmp = BitmapFactory.decodeStream(in);
        } catch (Throwable ignored) { }

        final Dialog dlg = new Dialog(act);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(d, 16), dp(d, 16), dp(d, 16), dp(d, 14));
        box.setBackground(roundRect(BG_DARK, dp(d, 22), 0x447AD7CC, dp(d, 1)));

        TextView tv = new TextView(act);
        tv.setText(T.t("Жирный пиксель"));
        tv.setTextColor(TEXT_HI);
        tv.setTextSize(19);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(0, 0, 0, dp(d, 10));
        box.addView(tv);

        final ImageView iv = new ImageView(act);
        iv.setAdjustViewBounds(true);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        if (bmp != null) iv.setImageBitmap(bmp);
        final Bitmap finalBmp = bmp;
        final boolean[] wide = {false};

        final LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(d, 260));
        ivLp.bottomMargin = dp(d, 12);
        box.addView(iv, ivLp);

        LinearLayout btns = new LinearLayout(act);
        btns.setOrientation(LinearLayout.HORIZONTAL);

        final Button stretchBtn = new Button(act);
        stretchBtn.setAllCaps(false);
        stretchBtn.setText(T.t("Сделать жирнее"));
        stretchBtn.setTextColor(0xFF10201E);
        stretchBtn.setBackground(roundRect(ACCENT, dp(d, 14), 0, 0));
        stretchBtn.setOnClickListener(v -> {
            wide[0] = !wide[0];
            if (wide[0]) {
                iv.setScaleType(ImageView.ScaleType.FIT_XY);
                ivLp.height = dp(d, 175);
                stretchBtn.setText(T.t("Обычный"));
            } else {
                iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                ivLp.height = dp(d, 260);
                stretchBtn.setText(T.t("Сделать жирнее"));
            }
            iv.setLayoutParams(ivLp);
        });
        LinearLayout.LayoutParams b1 = new LinearLayout.LayoutParams(0, dp(d, 44), 1f);
        b1.rightMargin = dp(d, 8);
        btns.addView(stretchBtn, b1);

        Button close = new Button(act);
        close.setAllCaps(false);
        close.setText(T.t("Закрыть"));
        close.setTextColor(TEXT_HI);
        close.setBackground(roundRect(CARD_BG, dp(d, 14), 0x33FFFFFF, dp(d, 1)));
        close.setOnClickListener(v -> dlg.dismiss());
        btns.addView(close, new LinearLayout.LayoutParams(0, dp(d, 44), 1f));

        box.addView(btns);

        dlg.setOnDismissListener(di -> {
            if (finalBmp != null && !finalBmp.isRecycled()) finalBmp.recycle();
        });
        dlg.setContentView(box);
        if (dlg.getWindow() != null) {
            dlg.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int sw = act.getResources().getDisplayMetrics().widthPixels;
            dlg.getWindow().setLayout(Math.min(dp(d, 400), Math.round(sw * 0.94f)),
                    ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        dlg.show();
    }

    private static GradientDrawable roundRect(int fill, int radius, int strokeColor, int strokePx) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(radius);
        if (strokePx > 0 && strokeColor != 0) g.setStroke(strokePx, strokeColor);
        return g;
    }

    private static int dp(float d, int v) { return Math.round(v * d); }

    /** Иконка карточки (как на макете): либо кружки движения, либо иконка фото. */
    private static final class CardIcon extends View {
        private final boolean motion;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        CardIcon(Context c, boolean motion) { super(c); this.motion = motion; }
        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            float d = getResources().getDisplayMetrics().density;
            if (motion) {
                float r = w * 0.28f;
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(2.2f * d);
                p.setColor(ACCENT);
                c.drawCircle(w * 0.36f, h * 0.64f, r, p);
                c.drawCircle(w * 0.47f, h * 0.52f, r, p);
                p.setStyle(Paint.Style.FILL);
                c.drawCircle(w * 0.59f, h * 0.39f, r, p);
            } else {
                p.setStyle(Paint.Style.FILL);
                p.setColor(ACCENT);
                RectF box = new RectF(w * 0.12f, h * 0.16f, w * 0.88f, h * 0.84f);
                c.drawRoundRect(box, 5f * d, 5f * d, p);
                p.setColor(CARD_BG);
                Path m = new Path();
                m.moveTo(w * 0.22f, h * 0.74f);
                m.lineTo(w * 0.42f, h * 0.48f);
                m.lineTo(w * 0.56f, h * 0.64f);
                m.lineTo(w * 0.68f, h * 0.52f);
                m.lineTo(w * 0.80f, h * 0.74f);
                m.close();
                c.drawPath(m, p);
            }
        }
    }

    /** Круглый индикатор включения/выключения в стиле макета. */
    private static final class ToggleDot extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean checked;
        ToggleDot(Context c) { super(c); }
        void setChecked(boolean on) { checked = on; invalidate(); }
        @Override protected void onDraw(Canvas c) {
            float cx = getWidth() * 0.5f, cy = getHeight() * 0.5f;
            float r = Math.min(cx, cy) - 2f;
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(2f, r * 0.22f));
            p.setColor(checked ? ACCENT : 0x88CCCCCC);
            c.drawCircle(cx, cy, r * 0.88f, p);
            if (checked) {
                p.setStyle(Paint.Style.FILL);
                p.setColor(ACCENT);
                c.drawCircle(cx, cy, r * 0.48f, p);
            }
        }
    }
}
