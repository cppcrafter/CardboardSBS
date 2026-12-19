package com.cardboardsbs;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.provider.MediaStore;
import android.view.MotionEvent;
import android.view.Surface;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class ShellMediaPlayer {

    static final int TAB_MUSIC = 0, TAB_VIDEO = 1, TAB_PHOTO = 2;
    static final int TEX_W = 1080, TEX_H = 740;

    static final class MediaItem {
        final Uri uri; final String title; final String subtitle; final long durationMs;
        MediaItem(Uri uri, String title, String subtitle, long durationMs) {
            this.uri = uri; this.title = title; this.subtitle = subtitle; this.durationMs = durationMs;
        }
    }

    interface Host {
        void onRequestMediaPermission();
        void onRequestVideoSurface();
    }

    private final Context ctx;
    private final ShellConfig cfg;
    private final Host host;
    private final Object lock = new Object();
    private final List<MediaItem> musicList = new ArrayList<>();
    private final List<MediaItem> videoList = new ArrayList<>();
    private final List<MediaItem> photoList = new ArrayList<>();
    private volatile boolean scanned = false, needsPermission = false;
    private volatile int activeTab = TAB_MUSIC, playingTab = -1, currentIdx = -1;
    private volatile boolean viewingFull = false;

    private MediaPlayer mp;
    private Surface videoSurface;
    private volatile boolean isPlaying = false, videoActive = false;
    private volatile int durationMs = 0, positionMs = 0;
    private volatile Bitmap currentPhotoBmp;

    private float scrollY = 0f, maxScrollY = 0f;
    private boolean dragging = false, moved = false;
    private float downY = 0f, downScrollY = 0f;
    private int hoveredItem = -1;
    private Bitmap canvasBmp;
    private Canvas canvas;
    private volatile boolean dirty = true;
    private long lastTickMs = 0L;

    private final Paint bgP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint brdP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint txtP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint subP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bmpP = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final RectF tmp = new RectF();

    ShellMediaPlayer(Context ctx, ShellConfig cfg, Host host) {
        this.ctx = ctx.getApplicationContext(); this.cfg = cfg; this.host = host;
        brdP.setStyle(Paint.Style.STROKE); brdP.setStrokeWidth(3f);
        txtP.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        subP.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL));
        rescanAsync();
    }

    void markDirty() { dirty = true; }
    boolean isVideoSurfaceActive() { return videoActive && viewingFull && activeTab == TAB_VIDEO; }

    void setVideoSurface(Surface s) {
        videoSurface = s;
        MediaPlayer p = mp;
        if (p != null && videoActive && s != null && s.isValid()) {
            try { p.setSurface(s); } catch (Throwable ignored) { }
        }
    }

    void openTab(int tab) {
        activeTab = tab;
        if (tab != TAB_VIDEO && videoActive) stopPlayback();
        viewingFull = (tab == playingTab && currentIdx >= 0);
        scrollY = 0f;
        synchronized (lock) { recomputeScroll(); }
        dirty = true;
        if (!scanned || needsPermission) rescanAsync();
    }

    void rescanAsync() {
        new Thread(() -> {
            try {
                List<MediaItem> m = queryAudio(), v = queryVideo(), ph = queryImages();
                synchronized (lock) {
                    musicList.clear(); musicList.addAll(m);
                    videoList.clear(); videoList.addAll(v);
                    photoList.clear(); photoList.addAll(ph);
                    scanned = true;
                    needsPermission = (m.isEmpty() && v.isEmpty() && ph.isEmpty() && !hasMediaPermission());
                    recomputeScroll();
                }
                dirty = true;
            } catch (SecurityException se) {
                needsPermission = true; scanned = true; dirty = true;
            } catch (Throwable ignored) {
                scanned = true; dirty = true;
            }
        }, "shell-media-scan").start();
    }

    private boolean hasMediaPermission() {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            return ctx.checkSelfPermission(android.Manifest.permission.READ_MEDIA_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
                    || ctx.checkSelfPermission(android.Manifest.permission.READ_MEDIA_VIDEO) == android.content.pm.PackageManager.PERMISSION_GRANTED
                    || ctx.checkSelfPermission(android.Manifest.permission.READ_MEDIA_IMAGES) == android.content.pm.PackageManager.PERMISSION_GRANTED;
        }
        return ctx.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    private List<MediaItem> queryAudio() {
        List<MediaItem> out = new ArrayList<>();
        ContentResolver cr = ctx.getContentResolver();
        try (Cursor c = cr.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                new String[]{MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.DURATION},
                null, null, MediaStore.Audio.Media.DATE_ADDED + " DESC")) {
            if (c != null) while (c.moveToNext() && out.size() < 120) {
                long dur = c.getLong(3); if (dur < 2000) continue;
                out.add(new MediaItem(ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, c.getLong(0)),
                        c.getString(1) == null ? "Audio" : c.getString(1), c.getString(2) == null ? "" : c.getString(2), dur));
            }
        } catch (Throwable ignored) { }
        return out;
    }

    private List<MediaItem> queryVideo() {
        List<MediaItem> out = new ArrayList<>();
        ContentResolver cr = ctx.getContentResolver();
        try (Cursor c = cr.query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                new String[]{MediaStore.Video.Media._ID, MediaStore.Video.Media.TITLE, MediaStore.Video.Media.DURATION},
                null, null, MediaStore.Video.Media.DATE_ADDED + " DESC")) {
            if (c != null) while (c.moveToNext() && out.size() < 80) {
                long dur = c.getLong(2);
                out.add(new MediaItem(ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, c.getLong(0)),
                        c.getString(1) == null ? "Video" : c.getString(1), formatTime(dur), dur));
            }
        } catch (Throwable ignored) { }
        return out;
    }

    private List<MediaItem> queryImages() {
        List<MediaItem> out = new ArrayList<>();
        ContentResolver cr = ctx.getContentResolver();
        try (Cursor c = cr.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                new String[]{MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME},
                null, null, MediaStore.Images.Media.DATE_ADDED + " DESC")) {
            if (c != null) while (c.moveToNext() && out.size() < 100) {
                out.add(new MediaItem(ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(0)),
                        c.getString(1) == null ? "Photo" : c.getString(1), "", 0L));
            }
        } catch (Throwable ignored) { }
        return out;
    }

    private List<MediaItem> activeListLocked() {
        return activeTab == TAB_VIDEO ? videoList : (activeTab == TAB_PHOTO ? photoList : musicList);
    }

    private void recomputeScroll() {
        maxScrollY = Math.max(0f, activeListLocked().size() * 86f + 24f - (TEX_H - 110f));
        if (scrollY > maxScrollY) scrollY = maxScrollY;
    }

    void onHover(float nx, float ny, boolean inside) {
        int hi = (inside && !viewingFull && ny * TEX_H > 106f) ? (int) ((ny * TEX_H - 106f + scrollY) / 86f) : -1;
        if (hi != hoveredItem) { hoveredItem = hi; dirty = true; }
    }

    void onTouch(int action, float nx, float ny) {
        float px = nx * TEX_W, py = ny * TEX_H;
        if (action == MotionEvent.ACTION_DOWN) { dragging = true; moved = false; downY = py; downScrollY = scrollY; return; }
        if (action == MotionEvent.ACTION_MOVE && dragging && !viewingFull) {
            if (Math.abs(py - downY) > 18f) moved = true;
            if (moved) { scrollY = Math.max(0f, Math.min(maxScrollY, downScrollY - (py - downY))); dirty = true; }
            return;
        }
        if (action != MotionEvent.ACTION_UP) { dragging = false; return; }
        boolean wasTap = dragging && !moved; dragging = false; moved = false;
        if (!wasTap) return;

        if (py < 96f) {
            if (px < 230f) openTab(TAB_MUSIC);
            else if (px < 450f) openTab(TAB_VIDEO);
            else if (px < 670f) openTab(TAB_PHOTO);
            else if (px < 860f) { viewingFull = false; if (activeTab == TAB_VIDEO) stopPlayback(); dirty = true; }
            else { if (needsPermission && host != null) host.onRequestMediaPermission(); rescanAsync(); }
            return;
        }
        if (needsPermission) { if (host != null) host.onRequestMediaPermission(); return; }
        if (viewingFull) { handlePlayerTap(px, py); return; }
        int idx = (int) ((py - 106f + scrollY) / 86f);
        synchronized (lock) { if (idx >= 0 && idx < activeListLocked().size()) openItemLocked(idx); }
    }

    private void handlePlayerTap(float px, float py) {
        if (activeTab != TAB_PHOTO && py >= 530f && py <= 595f && px >= 80f && px <= TEX_W - 80f) {
            MediaPlayer p = mp;
            if (p != null && durationMs > 0) {
                try { int t = (int) (((px - 80f) / (TEX_W - 160f)) * durationMs); p.seekTo(t); positionMs = t; dirty = true; }
                catch (Throwable ignored) { }
            }
            return;
        }
        if (py >= 595f) {
            if (px < 220f) { viewingFull = false; if (activeTab == TAB_VIDEO) stopPlayback(); dirty = true; }
            else if (px < 400f) stepTrack(-1);
            else if (px < 680f) { if (activeTab != TAB_PHOTO) togglePlayPause(); }
            else if (px < 860f) stepTrack(+1);
            else adjustVolume(px > 970f ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER);
        }
    }

    private void adjustVolume(int dir) {
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, 0);
        } catch (Throwable ignored) { }
    }

    private void stepTrack(int delta) {
        synchronized (lock) {
            List<MediaItem> list = activeListLocked();
            if (list.isEmpty()) return;
            openItemLocked((currentIdx + delta + list.size()) % list.size());
        }
    }

    private void openItemLocked(int idx) {
        List<MediaItem> list = activeListLocked();
        if (idx < 0 || idx >= list.size()) return;
        currentIdx = idx; playingTab = activeTab; viewingFull = true;
        MediaItem item = list.get(idx);
        if (activeTab == TAB_PHOTO) { stopPlayback(); loadPhotoAsync(item.uri); }
        else startMediaPlayback(item.uri, activeTab == TAB_VIDEO);
        dirty = true;
    }

    private void loadPhotoAsync(final Uri uri) {
        new Thread(() -> {
            try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
                if (in == null) return;
                BitmapFactory.Options o = new BitmapFactory.Options(); o.inSampleSize = 2;
                Bitmap b = BitmapFactory.decodeStream(in, null, o);
                if (b != null) {
                    Bitmap old = currentPhotoBmp; currentPhotoBmp = b;
                    if (old != null && !old.isRecycled()) { try { old.recycle(); } catch (Throwable ignored) { } }
                    dirty = true;
                }
            } catch (Throwable ignored) { }
        }, "shell-photo").start();
    }

    private void startMediaPlayback(Uri uri, boolean isVideo) {
        stopPlayback();
        try {
            MediaPlayer p = new MediaPlayer();
            p.setDataSource(ctx, uri);
            if (isVideo) {
                videoActive = true;
                if (videoSurface != null && videoSurface.isValid()) p.setSurface(videoSurface);
                else if (host != null) host.onRequestVideoSurface();
            }
            p.setOnPreparedListener(pl -> {
                durationMs = Math.max(1, pl.getDuration()); positionMs = 0; pl.start(); isPlaying = true; dirty = true;
            });
            p.setOnCompletionListener(pl -> { isPlaying = false; stepTrack(+1); });
            p.prepareAsync();
            mp = p;
        } catch (Throwable ignored) { videoActive = false; isPlaying = false; }
    }

    private void togglePlayPause() {
        MediaPlayer p = mp; if (p == null) return;
        try { if (p.isPlaying()) { p.pause(); isPlaying = false; } else { p.start(); isPlaying = true; } dirty = true; }
        catch (Throwable ignored) { }
    }

    void stopPlayback() {
        MediaPlayer p = mp; mp = null; isPlaying = false; videoActive = false;
        if (p != null) { try { p.stop(); } catch (Throwable ignored) { } try { p.release(); } catch (Throwable ignored) { } }
    }

    Bitmap renderIfDirty() {
        MediaPlayer p = mp;
        if (p != null && isPlaying) {
            long now = android.os.SystemClock.uptimeMillis();
            if (now - lastTickMs > 400L) {
                lastTickMs = now;
                try { positionMs = p.getCurrentPosition(); durationMs = Math.max(1, p.getDuration()); if (viewingFull) dirty = true; }
                catch (Throwable ignored) { }
            }
        }
        if (!dirty && canvasBmp != null) return null;
        dirty = false;
        if (canvasBmp == null) { canvasBmp = Bitmap.createBitmap(TEX_W, TEX_H, Bitmap.Config.ARGB_8888); canvas = new Canvas(canvasBmp); }
        Canvas c = canvas;
        c.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR);
        boolean videoOverlay = isVideoSurfaceActive();
        if (!videoOverlay) {
            tmp.set(3, 3, TEX_W - 3, TEX_H - 3);
            bgP.setColor(cfg.panelBg); c.drawRoundRect(tmp, 32f, 32f, bgP);
            brdP.setColor(cfg.panelBorder); c.drawRoundRect(tmp, 32f, 32f, brdP);
        } else {
            bgP.setColor(0xC810141C);
            c.drawRoundRect(new RectF(6, 6, TEX_W - 6, 94), 22, 22, bgP);
            c.drawRoundRect(new RectF(6, 526, TEX_W - 6, TEX_H - 6), 22, 22, bgP);
        }
        String[] tabs = {"♪ " + T.t("Музыка"), "▶ " + T.t("Видео"), "🖼 " + T.t("Фото")};
        txtP.setTextAlign(Paint.Align.CENTER); txtP.setTextSize(24f);
        for (int i = 0; i < 3; i++) {
            tmp.set(22f + i * 214f, 18f, 222f + i * 214f, 78f);
            bgP.setColor(activeTab == i ? cfg.accent : 0x28FFFFFF); c.drawRoundRect(tmp, 20f, 20f, bgP);
            txtP.setColor(activeTab == i ? 0xFF0A1418 : cfg.textPrimary);
            c.drawText(tabs[i], tmp.centerX(), tmp.centerY() + 8f, txtP);
        }
        tmp.set(674f, 18f, 856f, 78f); bgP.setColor(0x28FFFFFF); c.drawRoundRect(tmp, 20f, 20f, bgP);
        txtP.setColor(cfg.textPrimary); c.drawText(T.t("Список"), tmp.centerX(), tmp.centerY() + 8f, txtP);
        tmp.set(870f, 18f, TEX_W - 22f, 78f); c.drawRoundRect(tmp, 20f, 20f, bgP);
        c.drawText("↻", tmp.centerX(), tmp.centerY() + 9f, txtP);

        if (needsPermission) {
            txtP.setColor(cfg.textPrimary); txtP.setTextSize(30f);
            c.drawText(T.t("Нужен доступ к медиафайлам (нажми здесь)"), TEX_W * 0.5f, TEX_H * 0.5f, txtP);
            return canvasBmp;
        }
        if (viewingFull) drawFullPlayer(c, videoOverlay);
        else drawFileList(c);
        return canvasBmp;
    }

    private void drawFileList(Canvas c) {
        c.save(); c.clipRect(16f, 98f, TEX_W - 16f, TEX_H - 16f);
        synchronized (lock) {
            List<MediaItem> list = activeListLocked();
            if (list.isEmpty()) {
                txtP.setTextAlign(Paint.Align.CENTER); txtP.setColor(cfg.textSecondary); txtP.setTextSize(28f);
                c.drawText(scanned ? T.t("Файлы не найдены") : T.t("Поиск медиафайлов…"), TEX_W * 0.5f, TEX_H * 0.5f, txtP);
            } else {
                txtP.setTextAlign(Paint.Align.LEFT); subP.setTextAlign(Paint.Align.LEFT);
                for (int i = 0; i < list.size(); i++) {
                    float y0 = 106f + i * 86f - scrollY;
                    if (y0 + 80f < 96f || y0 > TEX_H) continue;
                    MediaItem it = list.get(i);
                    boolean active = (activeTab == playingTab && i == currentIdx);
                    tmp.set(24f, y0, TEX_W - 28f, y0 + 76f);
                    bgP.setColor(active ? 0x4428DF99 : (i == hoveredItem ? 0x33FFFFFF : 0x1AFFFFFF));
                    c.drawRoundRect(tmp, 18f, 18f, bgP);
                    txtP.setColor(active ? cfg.accent : cfg.textPrimary); txtP.setTextSize(24f);
                    String t = it.title.length() > 46 ? it.title.substring(0, 45) + "…" : it.title;
                    c.drawText((active ? "▶ " : "") + t, 46f, y0 + 36f, txtP);
                    subP.setColor(cfg.textSecondary); subP.setTextSize(19f);
                    String sub = it.subtitle;
                    if (it.durationMs > 0 && activeTab == TAB_MUSIC) sub = (sub.isEmpty() ? "" : (sub + " · ")) + formatTime(it.durationMs);
                    c.drawText(sub, 46f, y0 + 64f, subP);
                }
            }
        }
        c.restore();
    }

    private void drawFullPlayer(Canvas c, boolean videoOverlay) {
        MediaItem cur = null;
        synchronized (lock) { List<MediaItem> l = activeListLocked(); if (currentIdx >= 0 && currentIdx < l.size()) cur = l.get(currentIdx); }
        if (activeTab == TAB_PHOTO) {
            Bitmap ph = currentPhotoBmp;
            if (ph != null && !ph.isRecycled()) {
                float sc = Math.min((TEX_W - 48f) / ph.getWidth(), 480f / ph.getHeight());
                float dw = ph.getWidth() * sc, dh = ph.getHeight() * sc;
                c.drawBitmap(ph, null, new RectF((TEX_W - dw) * 0.5f, 104f + (480f - dh) * 0.5f, (TEX_W + dw) * 0.5f, 104f + (480f + dh) * 0.5f), bmpP);
            }
        } else if (!videoOverlay) {
            tmp.set(TEX_W * 0.5f - 150f, 118f, TEX_W * 0.5f + 150f, 418f);
            bgP.setColor(0xFF182A38); c.drawRoundRect(tmp, 36f, 36f, bgP);
            brdP.setColor(cfg.accent); c.drawRoundRect(tmp, 36f, 36f, brdP);
            txtP.setTextAlign(Paint.Align.CENTER); txtP.setColor(cfg.accent); txtP.setTextSize(112f);
            c.drawText("♪", tmp.centerX(), tmp.centerY() + 38f, txtP);
            if (cur != null) {
                txtP.setColor(cfg.textPrimary); txtP.setTextSize(32f);
                c.drawText(cur.title.length() > 40 ? cur.title.substring(0, 39) + "…" : cur.title, TEX_W * 0.5f, 466f, txtP);
                subP.setTextAlign(Paint.Align.CENTER); subP.setColor(cfg.textSecondary); subP.setTextSize(22f);
                c.drawText(cur.subtitle, TEX_W * 0.5f, 500f, subP);
            }
        }
        if (activeTab != TAB_PHOTO) {
            float barL = 80f, barR = TEX_W - 80f, barY = 562f;
            bgP.setColor(0x44FFFFFF); c.drawRoundRect(new RectF(barL, barY - 6f, barR, barY + 6f), 6f, 6f, bgP);
            float frac = durationMs > 0 ? Math.max(0f, Math.min(1f, positionMs / (float) durationMs)) : 0f;
            bgP.setColor(cfg.accent); c.drawRoundRect(new RectF(barL, barY - 6f, barL + (barR - barL) * frac, barY + 6f), 6f, 6f, bgP);
            c.drawCircle(barL + (barR - barL) * frac, barY, 13f, bgP);
            subP.setColor(cfg.textSecondary); subP.setTextSize(20f);
            subP.setTextAlign(Paint.Align.LEFT); c.drawText(formatTime(positionMs), barL, barY - 16f, subP);
            subP.setTextAlign(Paint.Align.RIGHT); c.drawText(formatTime(durationMs), barR, barY - 16f, subP);
        }
        txtP.setTextAlign(Paint.Align.CENTER);
        drawCtrlBtn(c, 36f, 610f, 200f, 706f, "☰ " + T.t("Список"), false);
        drawCtrlBtn(c, 224f, 610f, 384f, 706f, "⏮", false);
        if (activeTab != TAB_PHOTO) drawCtrlBtn(c, 408f, 610f, 672f, 706f, isPlaying ? "❚❚" : "▶", true);
        else if (cur != null) {
            txtP.setColor(cfg.textPrimary); txtP.setTextSize(22f);
            c.drawText(cur.title.length() > 22 ? cur.title.substring(0, 21) + "…" : cur.title, 540f, 666f, txtP);
        }
        drawCtrlBtn(c, 696f, 610f, 856f, 706f, "⏭", false);
        drawCtrlBtn(c, 880f, 610f, 958f, 706f, "🔉", false);
        drawCtrlBtn(c, 968f, 610f, 1046f, 706f, "🔊", false);
    }

    private void drawCtrlBtn(Canvas c, float l, float t, float r, float b, String label, boolean accent) {
        tmp.set(l, t, r, b); bgP.setColor(accent ? cfg.accent : 0x33FFFFFF); c.drawRoundRect(tmp, 24f, 24f, bgP);
        txtP.setColor(accent ? 0xFF0A1418 : Color.WHITE); txtP.setTextSize(label.length() <= 2 ? 34f : 23f);
        c.drawText(label, tmp.centerX(), tmp.centerY() + 10f, txtP);
    }

    private static String formatTime(long ms) {
        long s = Math.max(0L, ms / 1000L);
        return String.format(Locale.US, "%d:%02d", s / 60L, s % 60L);
    }

    void release() {
        stopPlayback();
        if (currentPhotoBmp != null && !currentPhotoBmp.isRecycled()) { try { currentPhotoBmp.recycle(); } catch (Throwable ignored) { } currentPhotoBmp = null; }
        if (canvasBmp != null && !canvasBmp.isRecycled()) { try { canvasBmp.recycle(); } catch (Throwable ignored) { } canvasBmp = null; }
    }
}
