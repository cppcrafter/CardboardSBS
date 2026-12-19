package com.cardboardsbs;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.view.MotionEvent;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

final class ShellAppLauncher {

    interface LaunchListener { void onAppSelected(AppItem item); }

    static final class AppItem {
        final boolean isSbs;
        final String pkg;
        final String label;
        final String sbsEngine;
        final SbsPackage sbsPkg;
        volatile Bitmap icon;
        AppItem(String pkg, String label) { this.isSbs = false; this.pkg = pkg; this.label = label; this.sbsEngine = ""; this.sbsPkg = null; }
        AppItem(SbsPackage p) { this.isSbs = true; this.pkg = p.id; this.label = p.name; this.sbsEngine = p.engineLabel(); this.sbsPkg = p; }
    }

    static final int FILTER_ALL = 0, FILTER_ANDROID = 1, FILTER_SBS = 2;
    static final int TEX_W = 1080, TEX_H = 740;
    private static final float HEADER_H = 118f, PAD_X = 34f, PAD_TOP = 16f, ROW_H = 154f;

    private final Context ctx;
    private final ShellConfig cfg;
    private final LaunchListener listener;
    private final Object dataLock = new Object();
    private final List<AppItem> allApps = new ArrayList<>();
    private final List<AppItem> visibleApps = new ArrayList<>();
    private volatile boolean loaded = false;
    private volatile int openWinCount = 0, filter = FILTER_ALL;
    private float scrollY = 0f, maxScrollY = 0f;
    private int hoveredIdx = -1;
    private boolean dragging = false, movedEnough = false;
    private float downX = 0f, downY = 0f, downScrollY = 0f;
    private Bitmap canvasBmp;
    private Canvas canvas;
    private volatile boolean dirty = true;

    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint titlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint subPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint badgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint hoverPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF tmpRect = new RectF();

    ShellAppLauncher(Context ctx, ShellConfig cfg, LaunchListener listener) {
        this.ctx = ctx.getApplicationContext(); this.cfg = cfg; this.listener = listener;
        bgPaint.setStyle(Paint.Style.FILL);
        borderPaint.setStyle(Paint.Style.STROKE); borderPaint.setStrokeWidth(3.5f);
        titlePaint.setTextSize(38f); titlePaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        subPaint.setTextSize(20f);
        labelPaint.setTextSize(21f); labelPaint.setTextAlign(Paint.Align.CENTER);
        badgePaint.setTextSize(15f); badgePaint.setTextAlign(Paint.Align.CENTER); badgePaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        hoverPaint.setStyle(Paint.Style.STROKE); hoverPaint.setStrokeWidth(4.5f);
        loadAppsAsync();
    }

    void markDirty() { dirty = true; }

    void setFilter(int f) {
        if (filter == f) return;
        filter = f;
        synchronized (dataLock) { rebuildVisibleLocked(); scrollY = 0f; recomputeMaxScrollLocked(); }
        dirty = true;
    }

    void setOpenWindowCount(int count) { if (openWinCount != count) { openWinCount = count; dirty = true; } }

    AppItem findByPackage(String pkg) {
        if (pkg == null) return null;
        synchronized (dataLock) { for (AppItem a : allApps) if (pkg.equals(a.pkg)) return a; }
        return null;
    }

    void loadAppsAsync() {
        new Thread(() -> {
            try {
                List<SbsPackage> sbsList = cfg.showSbsApps ? SbsPackage.listInstalled(ctx) : new ArrayList<>();
                List<AppItem> freshSbs = new ArrayList<>();
                for (SbsPackage sp : sbsList) {
                    AppItem ai = new AppItem(sp);
                    Bitmap ic = sp.loadIconBitmap();
                    ai.icon = ic != null ? scaleRounded(ic, 96) : makeSbsBadgeIcon(sp.engineLabel(), sp.name, 96);
                    freshSbs.add(ai);
                }
                PackageManager pm = ctx.getPackageManager();
                List<ResolveInfo> list = pm.queryIntentActivities(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0);
                Set<String> seen = new HashSet<>();
                String selfPkg = ctx.getPackageName();
                List<AppItem> freshAnd = new ArrayList<>();
                List<ResolveInfo> keptRi = new ArrayList<>();
                for (ResolveInfo ri : list) {
                    String p = ri.activityInfo != null ? ri.activityInfo.packageName : null;
                    if (p == null || p.equals(selfPkg) || !seen.add(p)) continue;
                    CharSequence cs = ri.loadLabel(pm);
                    String lbl = cs != null ? cs.toString().trim() : p;
                    freshAnd.add(new AppItem(p, lbl.isEmpty() ? p : lbl));
                    keptRi.add(ri);
                }
                List<Integer> order = new ArrayList<>();
                for (int i = 0; i < freshAnd.size(); i++) order.add(i);
                Collections.sort(order, Comparator.comparing(i -> freshAnd.get(i).label.toLowerCase()));
                List<AppItem> sortedAnd = new ArrayList<>(freshAnd.size());
                List<ResolveInfo> sortedRi = new ArrayList<>(freshAnd.size());
                for (int idx : order) { sortedAnd.add(freshAnd.get(idx)); sortedRi.add(keptRi.get(idx)); }

                synchronized (dataLock) {
                    allApps.clear(); allApps.addAll(freshSbs); allApps.addAll(sortedAnd);
                    loaded = true; rebuildVisibleLocked(); recomputeMaxScrollLocked();
                }
                dirty = true;
                for (int i = 0; i < sortedAnd.size(); i++) {
                    try { sortedAnd.get(i).icon = renderRoundedIcon(sortedRi.get(i).loadIcon(pm), 96); } catch (Throwable ignored) { }
                    if (i % 12 == 11 || i == sortedAnd.size() - 1) dirty = true;
                }
            } catch (Throwable ignored) { loaded = true; dirty = true; }
        }, "shell-apps").start();
    }

    private void rebuildVisibleLocked() {
        visibleApps.clear();
        for (AppItem a : allApps) {
            if (filter == FILTER_ANDROID && a.isSbs) continue;
            if (filter == FILTER_SBS && !a.isSbs) continue;
            visibleApps.add(a);
        }
    }

    private static Bitmap renderRoundedIcon(Drawable d, int size) {
        Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out); Path clip = new Path();
        clip.addRoundRect(new RectF(0, 0, size, size), size * 0.24f, size * 0.24f, Path.Direction.CW);
        c.clipPath(clip); d.setBounds(0, 0, size, size); d.draw(c);
        return out;
    }

    private static Bitmap scaleRounded(Bitmap src, int size) {
        Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out); Path clip = new Path();
        clip.addRoundRect(new RectF(0, 0, size, size), size * 0.24f, size * 0.24f, Path.Direction.CW);
        c.clipPath(clip); c.drawBitmap(src, null, new RectF(0, 0, size, size), new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG));
        return out;
    }

    private static Bitmap makeSbsBadgeIcon(String engine, String name, int size) {
        Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out); Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        int bg = "Godot".equals(engine) ? 0xFF1F5D99 : ("Unity".equals(engine) ? 0xFF2B2E38 : ("Web".equals(engine) ? 0xFF0E6B6B : 0xFF124D3A));
        p.setColor(bg); c.drawRoundRect(new RectF(0, 0, size, size), size * 0.24f, size * 0.24f, p);
        p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(4f); p.setColor(0xFF38E8A8);
        c.drawRoundRect(new RectF(2, 2, size - 2, size - 2), size * 0.24f, size * 0.24f, p);
        p.setStyle(Paint.Style.FILL); p.setColor(Color.WHITE); p.setTextAlign(Paint.Align.CENTER);
        p.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)); p.setTextSize(38f);
        c.drawText((name != null && !name.isEmpty()) ? name.substring(0, 1).toUpperCase() : "S", size * 0.5f, size * 0.54f, p);
        p.setColor(0xFF72FFCC); p.setTextSize(17f); c.drawText(engine.toUpperCase(), size * 0.5f, size * 0.84f, p);
        return out;
    }

    private void recomputeMaxScrollLocked() {
        int cols = Math.max(4, cfg.columns);
        int rows = (visibleApps.size() + cols - 1) / cols;
        maxScrollY = Math.max(0f, rows * ROW_H + PAD_TOP + 24f - (TEX_H - HEADER_H));
        if (scrollY > maxScrollY) scrollY = maxScrollY;
    }

    void scrollBy(float deltaPx) {
        synchronized (dataLock) {
            float prev = scrollY;
            scrollY = Math.max(0f, Math.min(maxScrollY, scrollY + deltaPx));
            if (Math.abs(scrollY - prev) > 0.5f) dirty = true;
        }
    }

    void onHover(float nx, float ny, boolean inside) {
        int nh = inside ? hitIndexAt(nx * TEX_W, ny * TEX_H) : -1;
        if (nh != hoveredIdx) { hoveredIdx = nh; dirty = true; }
    }

    void onTouch(int action, float nx, float ny) {
        float px = nx * TEX_W, py = ny * TEX_H;
        if (action == MotionEvent.ACTION_DOWN) {
            dragging = true; movedEnough = false; downX = px; downY = py; downScrollY = scrollY;
            int hi = hitIndexAt(px, py); if (hi != hoveredIdx) { hoveredIdx = hi; dirty = true; }
        } else if (action == MotionEvent.ACTION_MOVE && dragging) {
            if (!movedEnough && Math.hypot(px - downX, py - downY) > 22f) movedEnough = true;
            if (movedEnough) { synchronized (dataLock) { scrollY = Math.max(0f, Math.min(maxScrollY, downScrollY - (py - downY))); } dirty = true; }
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            boolean wasTap = dragging && !movedEnough && action == MotionEvent.ACTION_UP;
            dragging = false; movedEnough = false;
            if (wasTap) {
                if (py < HEADER_H) {
                    if (px >= 470f && px < 576f) { setFilter(FILTER_ALL); return; }
                    if (px >= 584f && px < 726f) { setFilter(FILTER_ANDROID); return; }
                    if (px >= 734f && px < 840f) { setFilter(FILTER_SBS); return; }
                    if (px >= TEX_W - 150f && px < TEX_W - 85f) { scrollBy(-ROW_H * 2f); return; }
                    if (px >= TEX_W - 85f) { scrollBy(+ROW_H * 2f); return; }
                    return;
                }
                int idx = hitIndexAt(px, py);
                AppItem chosen = null;
                synchronized (dataLock) { if (idx >= 0 && idx < visibleApps.size()) chosen = visibleApps.get(idx); }
                if (chosen != null && listener != null) listener.onAppSelected(chosen);
            }
        }
    }

    private int hitIndexAt(float px, float py) {
        if (py < HEADER_H || px < PAD_X || px > TEX_W - PAD_X - 14f) return -1;
        int cols = Math.max(4, cfg.columns);
        float cellW = (TEX_W - PAD_X * 2f - 14f) / cols;
        int col = (int) ((px - PAD_X) / cellW);
        if (col < 0 || col >= cols) return -1;
        float relY = (py - HEADER_H - PAD_TOP) + scrollY;
        if (relY < 0f) return -1;
        int idx = ((int) (relY / ROW_H)) * cols + col;
        synchronized (dataLock) { return (idx >= 0 && idx < visibleApps.size()) ? idx : -1; }
    }

    Bitmap renderIfDirty() {
        if (!dirty && canvasBmp != null) return null;
        dirty = false;
        if (canvasBmp == null) { canvasBmp = Bitmap.createBitmap(TEX_W, TEX_H, Bitmap.Config.ARGB_8888); canvas = new Canvas(canvasBmp); }
        Canvas c = canvas;
        c.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR);
        tmpRect.set(3f, 3f, TEX_W - 3f, TEX_H - 3f);
        bgPaint.setColor(cfg.panelBg); c.drawRoundRect(tmpRect, 34f, 34f, bgPaint);
        borderPaint.setColor(cfg.panelBorder); c.drawRoundRect(tmpRect, 34f, 34f, borderPaint);
        titlePaint.setColor(cfg.textPrimary); subPaint.setColor(cfg.textSecondary); labelPaint.setColor(cfg.textPrimary);

        int count; synchronized (dataLock) { count = visibleApps.size(); }
        c.drawText(cfg.localizedTitle(), PAD_X, 54f, titlePaint);
        c.drawText(loaded ? (count + " · " + openWinCount + "/" + cfg.maxWindows) : T.t("Загружаю список приложений…"), PAD_X, 88f, subPaint);

        drawFilterPill(c, 470f, 32f, 576f, 82f, T.t("Все"), filter == FILTER_ALL);
        drawFilterPill(c, 584f, 32f, 726f, 82f, "Android", filter == FILTER_ANDROID);
        drawFilterPill(c, 734f, 32f, 840f, 82f, ".sbs", filter == FILTER_SBS);
        drawHeaderScrollBtn(c, TEX_W - 146f, 32f, TEX_W - 92f, 82f, "▲");
        drawHeaderScrollBtn(c, TEX_W - 84f, 32f, TEX_W - 30f, 82f, "▼");

        barPaint.setColor(0x33FFFFFF); c.drawRect(PAD_X, HEADER_H - 2f, TEX_W - PAD_X, HEADER_H, barPaint);
        c.save(); c.clipRect(0f, HEADER_H, TEX_W, TEX_H - 12f);
        int cols = Math.max(4, cfg.columns);
        float cellW = (TEX_W - PAD_X * 2f - 14f) / cols;
        float iconSz = Math.min(94f, cellW * 0.62f);

        synchronized (dataLock) {
            if (visibleApps.isEmpty() && loaded) {
                labelPaint.setTextSize(26f); labelPaint.setColor(cfg.textSecondary);
                c.drawText(filter == FILTER_SBS ? T.t("Нет установленных .sbs приложений") : T.t("Пусто"), TEX_W * 0.5f, TEX_H * 0.56f, labelPaint);
                labelPaint.setTextSize(21f); labelPaint.setColor(cfg.textPrimary);
            } else {
                int firstRow = Math.max(0, (int) ((scrollY - ROW_H) / ROW_H));
                int lastRow = Math.min((visibleApps.size() + cols - 1) / cols, firstRow + (int) ((TEX_H - HEADER_H) / ROW_H) + 3);
                for (int row = firstRow; row < lastRow; row++) {
                    float y0 = HEADER_H + PAD_TOP + row * ROW_H - scrollY;
                    for (int col = 0; col < cols; col++) {
                        int idx = row * cols + col; if (idx >= visibleApps.size()) break;
                        AppItem item = visibleApps.get(idx);
                        float cx = PAD_X + (col + 0.5f) * cellW, iy = y0 + 10f;
                        if (idx == hoveredIdx) {
                            tmpRect.set(cx - cellW * 0.46f, y0, cx + cellW * 0.46f, y0 + ROW_H - 8f);
                            bgPaint.setColor(0x3028DF99); c.drawRoundRect(tmpRect, 22f, 22f, bgPaint);
                            hoverPaint.setColor(cfg.accent); c.drawRoundRect(tmpRect, 22f, 22f, hoverPaint);
                        }
                        tmpRect.set(cx - iconSz * 0.5f, iy, cx + iconSz * 0.5f, iy + iconSz);
                        if (item.icon != null && !item.icon.isRecycled()) c.drawBitmap(item.icon, null, tmpRect, iconPaint);
                        else { bgPaint.setColor(cfg.dockIconBg); c.drawRoundRect(tmpRect, 22f, 22f, bgPaint); }
                        if (item.isSbs) {
                            RectF tag = new RectF(tmpRect.right - 46f, tmpRect.top - 4f, tmpRect.right + 4f, tmpRect.top + 20f);
                            bgPaint.setColor(cfg.accent); c.drawRoundRect(tag, 8f, 8f, bgPaint);
                            badgePaint.setColor(0xFF061614); c.drawText("SBS", tag.centerX(), tag.centerY() + 5f, badgePaint);
                        }
                        c.drawText(ellipsize(item.label, labelPaint, cellW - 14f), cx, iy + iconSz + 28f, labelPaint);
                    }
                }
            }
        }
        c.restore();
        if (maxScrollY > 1f) {
            float trackTop = HEADER_H + 14f, trackBot = TEX_H - 22f, trackH = trackBot - trackTop;
            float thumbH = Math.max(44f, trackH * ((TEX_H - HEADER_H) / (TEX_H - HEADER_H + maxScrollY)));
            float thumbY = trackTop + (trackH - thumbH) * (scrollY / maxScrollY);
            barPaint.setColor(0x28FFFFFF); c.drawRoundRect(new RectF(TEX_W - 18f, trackTop, TEX_W - 10f, trackBot), 4f, 4f, barPaint);
            barPaint.setColor(cfg.accent); c.drawRoundRect(new RectF(TEX_W - 18f, thumbY, TEX_W - 10f, thumbY + thumbH), 4f, 4f, barPaint);
        }
        return canvasBmp;
    }

    private void drawFilterPill(Canvas c, float l, float t, float r, float b, String text, boolean active) {
        tmpRect.set(l, t, r, b); bgPaint.setColor(active ? cfg.accent : 0x26FFFFFF); c.drawRoundRect(tmpRect, 18f, 18f, bgPaint);
        labelPaint.setColor(active ? 0xFF061614 : cfg.textPrimary); c.drawText(text, tmpRect.centerX(), tmpRect.centerY() + 7f, labelPaint);
        labelPaint.setColor(cfg.textPrimary);
    }

    private void drawHeaderScrollBtn(Canvas c, float l, float t, float r, float b, String sym) {
        tmpRect.set(l, t, r, b); bgPaint.setColor(0x2CFFFFFF); c.drawRoundRect(tmpRect, 14f, 14f, bgPaint);
        c.drawText(sym, tmpRect.centerX(), tmpRect.centerY() + 8f, labelPaint);
    }

    private static String ellipsize(String s, Paint p, float maxW) {
        if (p.measureText(s) <= maxW) return s;
        int len = s.length(); while (len > 2 && p.measureText(s, 0, len) + 14f > maxW) len--;
        return s.substring(0, len) + "…";
    }

    void release() {
        synchronized (dataLock) {
            for (AppItem a : allApps) { if (a.icon != null && !a.icon.isRecycled()) { try { a.icon.recycle(); } catch (Throwable ignored) { } a.icon = null; } }
            allApps.clear(); visibleApps.clear();
        }
        if (canvasBmp != null && !canvasBmp.isRecycled()) { try { canvasBmp.recycle(); } catch (Throwable ignored) { } canvasBmp = null; }
    }
}
