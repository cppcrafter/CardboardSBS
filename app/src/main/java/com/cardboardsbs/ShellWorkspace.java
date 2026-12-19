package com.cardboardsbs;

import android.content.Context;
import android.graphics.Bitmap;
import android.opengl.Matrix;
import android.os.SystemClock;
import android.view.MotionEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

final class ShellWorkspace {

    interface HostCallback {
        void onRequestCreateAppWindow(ShellWindow win);
        void onRequestCloseAppWindow(ShellWindow win);
        void onLaunchAndroidVr(String pkg, String label);
        void onLaunchSbsApp(SbsPackage pkg, boolean vrMode);
        void onDeleteShellApp(ShellAppLauncher.AppItem item);
        void onWindowTouch(ShellWindow win, int action, float normX, float normY, long downTime);
        void onWindowBack(ShellWindow win);
        void onToggleMrRoom();
        void onRecenter();
        void onTogglePadPointer();
        void onToggleTorch();
        void onToggleRecord();
        void onTakeScreenshot();
        void onRequestMediaPermission();
        void onRequestMediaVideoSurface();
        void onShellSettingsUpdated(boolean reloadTheme, boolean mrTarget, boolean applyMr);
        void onExitShell();
        void onToast(String msg);
    }

    static final class DockItem {
        static final int KIND_APPS = 0, KIND_MR = 1, KIND_CENTER = 2, KIND_REC = 3, KIND_LASER = 4;
        static final int KIND_CLOSE_ALL = 5, KIND_WINDOW = 6, KIND_PINNED = 7, KIND_TORCH = 8;
        static final int KIND_MEDIA = 9, KIND_SETTINGS = 10, KIND_PAUSE_MENU = 11, KIND_SHOT = 12;
        static final int KIND_SBS_FILTER = 13, KIND_MEDIA_MUSIC = 14, KIND_MEDIA_VIDEO = 15, KIND_MEDIA_PHOTO = 16;
        static final int KIND_UI_TOGGLE = 17, KIND_LANG_CYCLE = 18;

        final int kind; final String label; final String iconSym; final String pkg;
        final ShellWindow win; final Bitmap icon; final boolean active; final boolean minimized;

        DockItem(int kind, String label, String iconSym, String pkg, ShellWindow win, Bitmap icon, boolean active, boolean minimized) {
            this.kind = kind; this.label = label; this.iconSym = iconSym; this.pkg = pkg;
            this.win = win; this.icon = icon; this.active = active; this.minimized = minimized;
        }
    }

    static final int SLOT_PAD = 2;
    private static final int ACT_NONE = 0, ACT_CONTENT = 1, ACT_MOVE = 2, ACT_RESIZE = 3, ACT_CHROME_BTN = 4, ACT_DOCK = 5, ACT_MODAL = 6;
    static final int UTAB_NAV = 0, UTAB_MEDIA = 1, UTAB_SHARE = 2, UTAB_SETTINGS = 3;
    static final int MODAL_NONE = -1, MODAL_BTN_LEFT = 0, MODAL_BTN_RIGHT = 1, MODAL_BTN_CANCEL = 2, MODAL_BTN_DELETE = 3;

    static final float DOCK_W = 1.46f, DOCK_H_STD = 0.178f, DOCK_H_UNI = 0.340f, DOCK_GAP_RAD = 0.110f;
    static final float MODAL_W = 1.16f, MODAL_H = 0.62f;

    private final Context ctx;
    final ShellConfig config;
    final ShellAppLauncher launcher;
    final ShellMediaPlayer mediaPlayer;
    final ShellSettingsPanel settingsPanel;

    final ShellWindow launcherWin, mediaWin, settingsWin;
    final CopyOnWriteArrayList<ShellWindow> appWindows = new CopyOnWriteArrayList<>();
    private final HostCallback host;
    private final int winBufW, winBufH;

    volatile ShellWindow focusedWin;
    private int nextWinId = 1;
    volatile int uiStyle = Prefs.SHELL_UI_STANDARD;
    volatile int uniTab = UTAB_NAV;

    volatile boolean pauseMenuActive = false;
    volatile String pauseTitle = "";
    volatile ShellWindow pauseTargetWin = null;
    volatile boolean launchPromptActive = false;
    volatile boolean deleteConfirmActive = false;
    volatile ShellAppLauncher.AppItem promptItem = null;

    final float[] modalCenter = new float[3], modalAxisU = new float[3], modalAxisV = new float[3], modalAxisN = new float[3], modalModelMat = new float[16];
    int hoveredModalBtn = MODAL_NONE;

    float dockAnchorX, dockAnchorY, dockAnchorZ;
    float dockYaw = 0f, targetDockYaw = 0f, dockPitch = -0.44f, targetDockPitch = -0.44f, dockDist = 1.50f, targetDockDist = 1.50f;
    float baseWinPitch = 0.10f;
    final float[] dockCenter = new float[3], dockAxisU = new float[3], dockAxisV = new float[3], dockAxisN = new float[3], dockModelMat = new float[16];
    int hoveredDockIdx = -1, hoveredUniTab = -1;
    final List<DockItem> dockItems = new ArrayList<>();

    final boolean[] cursorHit = {false, false, false}, cursorHitDock = {false, false, false}, cursorHitModal = {false, false, false};
    final ShellWindow[] cursorHitWin = {null, null, null};
    final float[] cursorLocalX = {0f, 0f, 0f}, cursorLocalY = {0f, 0f, 0f}, cursorWorld = new float[9];
    final boolean[] cursorPinch = {false, false, false};
    final float[] cursorStrength = {0f, 0f, 0f};

    final float[] padRayOrigin = new float[3], ctrlMissEnd = new float[3], ctrlModelMat = new float[16];
    boolean padRayVisible = false, ctrlModelVisible = false, ctrlTouchingPad = false;
    int ctrlVisualType = SpatialWindowState.CTRL_VISUAL_NONE;
    float ctrlTouchX = 0f, ctrlTouchY = 0f;

    private volatile boolean padPointerMode = true, ctrlLeftHand = false, extHasImu = false, fingerPokeEnabled = true;
    private volatile int extVisualType = SpatialWindowState.CTRL_VISUAL_NONE;
    private volatile float extYaw = 0f, extPitch = 0f, extRoll = 0f;
    private volatile boolean extPinch = false, extTouchingPad = false;
    private volatile float extTouchX = 0f, extTouchY = 0f;
    private volatile boolean extHasCamPos = false;
    private volatile float extCamX = 0.16f, extCamY = -0.17f, extCamZ = -0.32f;
    private volatile float pendingScrollDy = 0f;

    private float padOffYaw = 0f, padOffPitch = 0f;
    private volatile float padStickX = 0f, padStickY = 0f;
    private volatile boolean padPinchKey = false, padPinchTrig = false, screenTouchPinch = false, padModL = false;

    private int activeAct = ACT_NONE, activeSlot = -1, activeChromeBtn = ShellWindow.CHROME_NONE, activeDockIdx = -1, activeUniTab = -1, activeModalBtn = MODAL_NONE;
    private ShellWindow activeWin = null;
    private long touchDownTime = 0L, lastUpdateMs = 0L, lastHandVisibleMs = 0L;
    private float tapAnchorX = 0f, tapAnchorY = 0f, lastTouchUx = 0.5f, lastTouchUy = 0.5f;
    private boolean touchDragging = false;
    private float grabStartYaw, grabStartPitch, grabStartHandYaw, grabStartHandPitch, grabStartDist, grabStartPalm, grabStartWidth, grabStartCornerDist;
    private final boolean[] prevPinch = {false, false, false};
    private final float[] tmpLocal = new float[2], tmpWorld = new float[3], bestLocal = new float[2], bestWorld = new float[3];

    ShellWorkspace(Context ctx, ShellConfig config, int winBufW, int winBufH, HostCallback host) {
        this.ctx = ctx.getApplicationContext(); this.config = config; this.host = host;
        this.uiStyle = Prefs.shellUiStyle(this.ctx);
        float asp = winBufW / (float) Math.max(1, winBufH);
        if (winBufW > 1080) { this.winBufW = 960; this.winBufH = Math.max(480, (Math.round(960f / asp) / 8) * 8); }
        else { this.winBufW = winBufW; this.winBufH = winBufH; }

        this.launcher = new ShellAppLauncher(ctx, config, this::openLaunchPrompt);
        this.mediaPlayer = new ShellMediaPlayer(ctx, config, new ShellMediaPlayer.Host() {
            @Override public void onRequestMediaPermission() { if (host != null) host.onRequestMediaPermission(); }
            @Override public void onRequestVideoSurface() { if (host != null) host.onRequestMediaVideoSurface(); }
        });
        this.settingsPanel = new ShellSettingsPanel(ctx, config, (reloadTheme, mrTarget, applyMr) -> {
            int nextStyle = Prefs.shellUiStyle(this.ctx);
            boolean viewChanged = (nextStyle != uiStyle);
            uiStyle = nextStyle;
            if (reloadTheme || viewChanged) {
                applyThemeAndViewRefresh(viewChanged);
            }
            if (host != null) host.onShellSettingsUpdated(reloadTheme || viewChanged, mrTarget, applyMr);
        });

        this.launcherWin = new ShellWindow(0, ShellWindow.KIND_LAUNCHER, "", T.t("Приложения"), null,
                ShellAppLauncher.TEX_W, ShellAppLauncher.TEX_H, config.defaultWindowWidth, config.defaultWindowDist, 0f, baseWinPitch);
        this.mediaWin = new ShellWindow(-2, ShellWindow.KIND_MEDIA, "", T.t("Медиаплеер"), null,
                ShellMediaPlayer.TEX_W, ShellMediaPlayer.TEX_H, 1.38f, config.defaultWindowDist - 0.04f, 0.42f, baseWinPitch);
        this.mediaWin.minimized = true;
        this.settingsWin = new ShellWindow(-3, ShellWindow.KIND_SETTINGS, "", T.t("Настройки"), null,
                ShellSettingsPanel.TEX_W, ShellSettingsPanel.TEX_H, 1.34f, config.defaultWindowDist - 0.04f, -0.42f, baseWinPitch);
        this.settingsWin.minimized = true;
        this.focusedWin = launcherWin;

        float initBottomAng = (float) Math.atan2(launcherWin.halfH() + 0.15f, launcherWin.dist);
        this.dockDist = this.targetDockDist = Math.max(1.38f, config.defaultWindowDist - 0.05f);
        this.dockPitch = this.targetDockPitch = clamp(baseWinPitch - initBottomAng - DOCK_GAP_RAD, -1.05f, -0.24f);
        Matrix.setIdentityM(ctrlModelMat, 0);
        rebuildDockBasis(); rebuildModalBasis();
    }

    float currentDockH() { return (uiStyle == Prefs.SHELL_UI_UNIVERSAL) ? DOCK_H_UNI : DOCK_H_STD; }
    synchronized void toggleUiStyle() {
        int next = (uiStyle == Prefs.SHELL_UI_STANDARD) ? Prefs.SHELL_UI_UNIVERSAL : Prefs.SHELL_UI_STANDARD;
        uiStyle = next;
        config.switchView(ctx, next);
        applyThemeAndViewRefresh(true);
        if (host != null) {
            host.onToast(next == Prefs.SHELL_UI_UNIVERSAL ? T.t("Универсальный") : T.t("Стандартный"));
        }
    }

    private void applyThemeAndViewRefresh(boolean viewChanged) {
        config.applyUserOverrides(ctx);
        launcher.markDirty();
        mediaPlayer.markDirty();
        settingsPanel.markDirty();
        launcherWin.lastChromeKey = "";
        mediaWin.lastChromeKey = "";
        settingsWin.lastChromeKey = "";
        for (ShellWindow w : appWindows) w.lastChromeKey = "";
        if (viewChanged) {
            // Плавно подстраиваем высоту дока под компактный или 2-этажный универсальный вид
            float initBottomAng = (float) Math.atan2(launcherWin.halfH() + 0.15f, launcherWin.dist);
            float extraH = (uiStyle == Prefs.SHELL_UI_UNIVERSAL) ? 0.06f : 0.0f;
            targetDockPitch = clamp(baseWinPitch - initBottomAng - DOCK_GAP_RAD - extraH, -1.12f, -0.24f);
        }
    }

    boolean isModalOpen() { return pauseMenuActive || launchPromptActive || deleteConfirmActive; }

    synchronized void openLaunchPrompt(ShellAppLauncher.AppItem item) {
        if (item == null) return;
        deleteConfirmActive = false;
        if (!config.askLaunchMode) {
            if (item.isSbs && item.sbsPkg != null) {
                if (host != null) host.onLaunchSbsApp(item.sbsPkg, !item.sbsPkg.isWindowMode());
            } else {
                openOrFocusApp(item.pkg, item.label, item.icon);
            }
            return;
        }
        pauseMenuActive = false; promptItem = item; launchPromptActive = true; hoveredModalBtn = MODAL_NONE;
        rebuildModalBasis();
    }

    synchronized void openPauseMenu(ShellWindow target) {
        launchPromptActive = false; promptItem = null;
        if (target == null) target = (focusedWin != null && focusedWin.kind == ShellWindow.KIND_APP && !focusedWin.closed) ? focusedWin : null;
        pauseTargetWin = target; pauseTitle = target != null ? target.title : "Cardboard SBS";
        pauseMenuActive = true; hoveredModalBtn = MODAL_NONE;
        rebuildModalBasis();
    }

    synchronized void dismissModals() {
        pauseMenuActive = false; launchPromptActive = false; deleteConfirmActive = false; promptItem = null; pauseTargetWin = null; hoveredModalBtn = MODAL_NONE;
    }

    synchronized void openMediaTab(int tab) {
        dismissModals(); mediaPlayer.openTab(tab); mediaWin.minimized = false;
        mediaWin.targetYaw = wrapAngle(dockYaw + (launcherWin.minimized ? 0f : 0.48f));
        mediaWin.targetPitch = baseWinPitch; focusedWin = mediaWin;
    }

    synchronized void toggleSettingsWindow() {
        dismissModals(); settingsWin.minimized = !settingsWin.minimized;
        if (!settingsWin.minimized) {
            settingsWin.targetYaw = wrapAngle(dockYaw + (launcherWin.minimized ? 0f : -0.48f));
            settingsWin.targetPitch = baseWinPitch; settingsPanel.markDirty(); focusedWin = settingsWin;
        }
    }

    void setFingerPokeEnabled(boolean on) { fingerPokeEnabled = on; }
    boolean isPadPointerMode() { return padPointerMode; }
    void setPadPointerMode(boolean on) {
        padPointerMode = on;
        if (!on) { padStickX = 0f; padStickY = 0f; padPinchKey = false; padPinchTrig = false; screenTouchPinch = false; extPinch = false; padModL = false; }
        else { padOffYaw = 0f; padOffPitch = 0f; }
    }
    void setControllerLeftHand(boolean left) { ctrlLeftHand = left; }
    synchronized void setExternalControllerPos(boolean hasCamPos, float cx, float cy, float cz) {
        extHasCamPos = hasCamPos; extCamX = cx; extCamY = cy; extCamZ = cz;
    }
    synchronized void setExternalControllerPose(int visualType, boolean hasLiveImu, float yaw, float pitch, float roll,
                                                boolean pinch, boolean touchingPad, float tx, float ty) {
        extVisualType = visualType; extHasImu = hasLiveImu; extYaw = yaw; extPitch = pitch; extRoll = roll;
        extPinch = pinch; extTouchingPad = touchingPad; extTouchX = tx; extTouchY = ty;
    }
    synchronized void queueTouchpadScroll(float dy) { pendingScrollDy = clamp(pendingScrollDy + dy, -0.8f, 0.8f); }
    synchronized void setPadStick(float x, float y) { padStickX = Math.abs(x) < 0.12f ? 0f : x; padStickY = Math.abs(y) < 0.12f ? 0f : y; }
    synchronized void setPadPinchButton(boolean down) { padPinchKey = down; }
    synchronized void setPadPinchTrigger(boolean down) { padPinchTrig = down; }
    synchronized void setScreenLaserTouch(boolean down) { screenTouchPinch = down; }
    synchronized void setPadModifier(boolean down) { padModL = down; }
    synchronized void cancelTransientInputs() {
        screenTouchPinch = false; padPinchKey = false; padPinchTrig = false; extPinch = false; padModL = false;
        padStickX = 0f; padStickY = 0f; pendingScrollDy = 0f; cancelActive();
        prevPinch[0] = prevPinch[1] = prevPinch[2] = false;
    }

    int getFocusedDisplayId() {
        ShellWindow fw = focusedWin;
        if (fw != null && fw.kind == ShellWindow.KIND_APP && !fw.closed && fw.displayId >= 0) return fw.displayId;
        for (int i = appWindows.size() - 1; i >= 0; i--) {
            ShellWindow w = appWindows.get(i);
            if (!w.closed && !w.minimized && w.displayId >= 0) return w.displayId;
        }
        return -1;
    }

    synchronized void openOrFocusApp(String pkg, String label, Bitmap icon) {
        if (pkg == null || pkg.isEmpty()) return;
        for (ShellWindow w : appWindows) {
            if (!w.closed && pkg.equals(w.pkg)) { w.minimized = false; focusedWin = w; if (host != null) host.onToast(label); return; }
        }
        if (appWindows.size() >= config.maxWindows) {
            if (host != null) host.onToast(T.t("Лимит окон (") + config.maxWindows + T.t("): закрой одно окно крестиком ×"));
            return;
        }
        float spawnYaw = dockYaw, spawnPitch = baseWinPitch, spawnDist = config.defaultWindowDist - 0.08f;
        int idx = appWindows.size();
        if (idx == 0) {
            if (!launcherWin.minimized && Math.abs(wrapAngle(launcherWin.targetYaw - dockYaw)) < 0.25f) {
                launcherWin.targetYaw = wrapAngle(dockYaw - 0.56f);
                launcherWin.targetDist = config.defaultWindowDist + 0.08f;
            }
        } else if (idx == 1) spawnYaw = wrapAngle(dockYaw + 0.56f);
        else if (idx == 2) { spawnYaw = wrapAngle(dockYaw - 0.56f); launcherWin.minimized = true; }
        else { spawnYaw = wrapAngle(dockYaw + 0.24f); spawnPitch = clamp(baseWinPitch + 0.22f, -0.35f, 0.48f); }

        ShellWindow nw = new ShellWindow(nextWinId++, ShellWindow.KIND_APP, pkg, label, icon, winBufW, winBufH,
                config.defaultWindowWidth, spawnDist, spawnYaw, spawnPitch);
        nw.anchorX = nw.targetAnchorX = dockAnchorX; nw.anchorY = nw.targetAnchorY = dockAnchorY; nw.anchorZ = nw.targetAnchorZ = dockAnchorZ;
        nw.rebuildBasis();
        appWindows.add(nw); focusedWin = nw; launcher.setOpenWindowCount(appWindows.size());
        if (host != null) { host.onRequestCreateAppWindow(nw); host.onToast(T.t("Открываю: ") + label); }
    }

    synchronized void closeWindow(ShellWindow win) {
        if (win == null) return;
        if (win.kind == ShellWindow.KIND_LAUNCHER) { win.minimized = true; return; }
        if (win.kind == ShellWindow.KIND_MEDIA) { win.minimized = true; mediaPlayer.stopPlayback(); return; }
        if (win.kind == ShellWindow.KIND_SETTINGS) { win.minimized = true; return; }
        if (win.closed) return;
        win.closed = true; if (activeWin == win) cancelActive();
        appWindows.remove(win); launcher.setOpenWindowCount(appWindows.size());
        if (focusedWin == win) focusedWin = appWindows.isEmpty() ? launcherWin : appWindows.get(appWindows.size() - 1);
        if (appWindows.isEmpty() && launcherWin.minimized) { launcherWin.minimized = false; launcherWin.targetYaw = dockYaw; focusedWin = launcherWin; }
        if (host != null) { host.onRequestCloseAppWindow(win); host.onToast(T.t("Закрыто: ") + win.title); }
    }

    synchronized void closeAllAppWindows() {
        List<ShellWindow> copy = new ArrayList<>(appWindows);
        for (ShellWindow w : copy) if (!w.closed) { w.closed = true; appWindows.remove(w); if (host != null) host.onRequestCloseAppWindow(w); }
        mediaWin.minimized = true; mediaPlayer.stopPlayback(); settingsWin.minimized = true;
        dismissModals(); cancelActive(); launcher.setOpenWindowCount(0);
        launcherWin.minimized = false; launcherWin.targetYaw = dockYaw; launcherWin.targetPitch = baseWinPitch; focusedWin = launcherWin;
        if (host != null && !copy.isEmpty()) host.onToast(T.t("Все окна закрыты — память освобождена"));
    }

    synchronized void recenterAll(float hx, float hy, float hz, float lookYaw, float lookPitch) {
        cancelActive(); dockAnchorX = hx; dockAnchorY = hy; dockAnchorZ = hz; targetDockYaw = lookYaw;
        baseWinPitch = clamp(lookPitch + 0.10f, -0.35f, 0.38f);
        List<ShellWindow> visible = getVisibleWindowsSorted();
        int n = visible.size();
        float[] slots = n <= 1 ? new float[]{0f} : (n == 2 ? new float[]{-0.40f, 0.40f} : (n == 3 ? new float[]{-0.56f, 0f, 0.56f} : new float[]{-0.68f, -0.22f, 0.22f, 0.68f}));
        float maxBottomAng = 0.37f;
        for (int i = 0; i < visible.size(); i++) {
            ShellWindow w = visible.get(i);
            w.targetAnchorX = hx; w.targetAnchorY = hy; w.targetAnchorZ = hz;
            w.targetYaw = wrapAngle(lookYaw + (i < slots.length ? slots[i] : 0f));
            w.targetPitch = baseWinPitch; w.targetDist = config.defaultWindowDist;
            if (w.targetWidth > 2.2f || w.targetWidth < 0.75f) w.targetWidth = config.defaultWindowWidth;
            float bAng = (float) Math.atan2(w.targetWidth / (2f * w.aspect) + 0.15f, w.targetDist);
            if (bAng > maxBottomAng) maxBottomAng = bAng;
        }
        for (ShellWindow sw : new ShellWindow[]{launcherWin, mediaWin, settingsWin}) { sw.targetAnchorX = hx; sw.targetAnchorY = hy; sw.targetAnchorZ = hz; }
        float extraH = (uiStyle == Prefs.SHELL_UI_UNIVERSAL) ? 0.06f : 0.0f;
        targetDockDist = Math.max(1.38f, config.defaultWindowDist - 0.06f);
        targetDockPitch = clamp(baseWinPitch - maxBottomAng - DOCK_GAP_RAD - extraH, -1.12f, -0.26f);
        padOffYaw = 0f; padOffPitch = 0f;
        rebuildModalBasis();
    }

    synchronized void stepFocusedSize(float delta) { ShellWindow fw = focusedWin != null ? focusedWin : launcherWin; if (fw != null) fw.stepSize(delta); }
    synchronized void stepFocusedDist(float delta) { ShellWindow fw = focusedWin != null ? focusedWin : launcherWin; if (fw != null) fw.stepDist(delta); }

    List<ShellWindow> getVisibleWindowsSorted() {
        List<ShellWindow> list = new ArrayList<>();
        if (!launcherWin.minimized) list.add(launcherWin);
        if (!mediaWin.minimized) list.add(mediaWin);
        if (!settingsWin.minimized) list.add(settingsWin);
        for (ShellWindow w : appWindows) if (!w.closed && !w.minimized) list.add(w);
        ShellWindow fw = focusedWin;
        list.sort((a, b) -> { if (a == fw && b != fw) return 1; if (b == fw && a != fw) return -1; return Float.compare(b.dist, a.dist); });
        return list;
    }

    synchronized void rebuildDockItems(boolean isMr, boolean isRec, boolean isTorch) {
        dockItems.clear();
        if (uiStyle == Prefs.SHELL_UI_UNIVERSAL) {
            if (uniTab == UTAB_NAV) {
                dockItems.add(new DockItem(DockItem.KIND_APPS, T.t("Приложения"), "⊞", "", launcherWin, null, !launcherWin.minimized, false));
                dockItems.add(new DockItem(DockItem.KIND_SBS_FILTER, ".sbs", "★", "", launcherWin, null, false, false));
                dockItems.add(new DockItem(DockItem.KIND_CENTER, T.t("Центр"), "⌖", "", null, null, false, false));
                dockItems.add(new DockItem(DockItem.KIND_PAUSE_MENU, T.t("Выход"), "⏻", "", null, null, pauseMenuActive, false));
                dockItems.add(new DockItem(DockItem.KIND_CLOSE_ALL, T.t("Закрыть все"), "✕", "", null, null, false, false));
            } else if (uniTab == UTAB_MEDIA) {
                dockItems.add(new DockItem(DockItem.KIND_MEDIA_MUSIC, T.t("Музыка"), "♪", "", mediaWin, null, !mediaWin.minimized, false));
                dockItems.add(new DockItem(DockItem.KIND_MEDIA_VIDEO, T.t("Видео"), "▶", "", mediaWin, null, false, false));
                dockItems.add(new DockItem(DockItem.KIND_MEDIA_PHOTO, T.t("Фото"), "🖼", "", mediaWin, null, false, false));
                dockItems.add(new DockItem(DockItem.KIND_MR, isMr ? "VR" : "MR", "◎", "", null, null, isMr, false));
            } else if (uniTab == UTAB_SHARE) {
                dockItems.add(new DockItem(DockItem.KIND_REC, isRec ? T.t("Стоп") : T.t("Запись"), isRec ? "■" : "●", "", null, null, isRec, false));
                dockItems.add(new DockItem(DockItem.KIND_SHOT, T.t("Сделать фото"), "📷", "", null, null, false, false));
                dockItems.add(new DockItem(DockItem.KIND_TORCH, T.t("Фонарик"), "🔦", "", null, null, isTorch, false));
                dockItems.add(new DockItem(DockItem.KIND_MR, isMr ? "VR" : "MR", "◎", "", null, null, isMr, false));
            } else {
                dockItems.add(new DockItem(DockItem.KIND_SETTINGS, T.t("Кастомизация"), "⚙", "", settingsWin, null, !settingsWin.minimized, false));
                dockItems.add(new DockItem(DockItem.KIND_UI_TOGGLE, T.t("Вид 1/2"), "◫", "", null, null, true, false));
                dockItems.add(new DockItem(DockItem.KIND_LASER, padPointerMode ? T.t("Луч") : T.t("Игра"), "⌖", "", null, null, padPointerMode, false));
                dockItems.add(new DockItem(DockItem.KIND_LANG_CYCLE, T.CODES[T.lang].toUpperCase(), "🌐", "", null, null, false, false));
            }
            return;
        }
        dockItems.add(new DockItem(DockItem.KIND_APPS, T.t("Приложения"), "⊞", "", launcherWin, null, !launcherWin.minimized, launcherWin.minimized));
        if (config.enableMediaPlayer) dockItems.add(new DockItem(DockItem.KIND_MEDIA, T.t("Медиа"), "♪", "", mediaWin, null, !mediaWin.minimized, mediaWin.minimized));
        if (config.enableSettings) dockItems.add(new DockItem(DockItem.KIND_SETTINGS, T.t("Настройки"), "⚙", "", settingsWin, null, !settingsWin.minimized, settingsWin.minimized));
        dockItems.add(new DockItem(DockItem.KIND_UI_TOGGLE, T.t("Вид 1/2"), "◫", "", null, null, false, false));
        dockItems.add(new DockItem(DockItem.KIND_MR, isMr ? "VR" : "MR", isMr ? "VR" : "MR", "", null, null, isMr, false));
        dockItems.add(new DockItem(DockItem.KIND_CENTER, "⌖", "⌖", "", null, null, false, false));
        dockItems.add(new DockItem(DockItem.KIND_TORCH, "🔦", "🔦", "", null, null, isTorch, false));
        dockItems.add(new DockItem(DockItem.KIND_REC, isRec ? "■" : "●", isRec ? "■" : "●", "", null, null, isRec, false));
        if (config.enablePauseMenu) dockItems.add(new DockItem(DockItem.KIND_PAUSE_MENU, "⏻", "⏻", "", null, null, pauseMenuActive, false));
        for (ShellWindow w : appWindows) if (!w.closed) dockItems.add(new DockItem(DockItem.KIND_WINDOW, w.title, "", w.pkg, w, w.icon, w == focusedWin && !w.minimized, w.minimized));
        for (String p : config.pinnedApps) {
            if (dockItems.size() >= 12) break;
            boolean alreadyOpen = false;
            for (ShellWindow w : appWindows) if (!w.closed && p.equals(w.pkg)) { alreadyOpen = true; break; }
            if (alreadyOpen) continue;
            ShellAppLauncher.AppItem ai = launcher.findByPackage(p);
            if (ai != null) dockItems.add(new DockItem(DockItem.KIND_PINNED, ai.label, "", ai.pkg, null, ai.icon, false, false));
        }
    }

    synchronized void update(float[] rCamToRoom, float[] headPos, HandTracker.Snapshot snap,
                             boolean handsEnabled, boolean hasGamepad, float visCamTanX, float visCamTanY,
                             boolean isMr, boolean isRec, boolean isTorch) {
        long now = SystemClock.uptimeMillis();
        float dt = lastUpdateMs == 0L ? 0.016f : Math.max(0.004f, Math.min(0.1f, (now - lastUpdateMs) * 0.001f));
        lastUpdateMs = now;
        float hx = headPos != null ? headPos[0] : 0f, hy = headPos != null ? headPos[1] : 0f, hz = headPos != null ? headPos[2] : 0f;
        settingsPanel.setCurrentMr(isMr);
        if (padPointerMode && padModL && (padStickX != 0f || padStickY != 0f)) {
            ShellWindow fw = focusedWin != null ? focusedWin : launcherWin;
            if (fw != null) { fw.targetYaw += padStickX * 1.35f * dt; fw.targetPitch = clamp(fw.targetPitch - padStickY * 1.10f * dt, -0.60f, 0.60f); }
        }
        launcherWin.updateTransform(dt); mediaWin.updateTransform(dt); settingsWin.updateTransform(dt);
        for (ShellWindow w : appWindows) if (!w.closed) w.updateTransform(dt);
        float kd = 1f - (float) Math.exp(-10.0 * dt);
        dockYaw += wrapAngle(targetDockYaw - dockYaw) * kd;
        dockPitch += (targetDockPitch - dockPitch) * kd;
        dockDist += (targetDockDist - dockDist) * kd;
        rebuildDockBasis(); rebuildModalBasis(); rebuildDockItems(isMr, isRec, isTorch);

        for (ShellWindow sw : new ShellWindow[]{launcherWin, mediaWin, settingsWin}) { sw.hovered = false; sw.moveBarHovered = false; sw.hoveredCorner = -1; sw.hoveredChromeBtn = ShellWindow.CHROME_NONE; }
        for (ShellWindow w : appWindows) { w.hovered = false; w.moveBarHovered = false; w.hoveredCorner = -1; w.hoveredChromeBtn = ShellWindow.CHROME_NONE; }
        hoveredDockIdx = -1; hoveredUniTab = -1; hoveredModalBtn = MODAL_NONE;
        for (int i = 0; i < 3; i++) { cursorHit[i] = false; cursorHitDock[i] = false; cursorHitModal[i] = false; cursorHitWin[i] = null; cursorPinch[i] = false; cursorStrength[i] = 0f; }
        padRayVisible = false; ctrlModelVisible = false; ctrlVisualType = SpatialWindowState.CTRL_VISUAL_NONE; ctrlTouchingPad = false;

        float[] pYaw = new float[3], pPitch = new float[3], pPalm = {0.18f, 0.18f, 0.18f};
        boolean[] pinch = {false, false, false}, hasRay = {false, false, false};
        float[] rOx = {hx, hx, hx}, rOy = {hy, hy, hy}, rOz = {hz, hz, hz}, rDx = new float[3], rDy = new float[3], rDz = new float[3];

        boolean anyHandVisible = false;
        if (handsEnabled && snap != null) {
            for (int i = 0; i < 2; i++) {
                HandTracker.HandData hd = snap.hands[i]; if (!hd.visible) continue;
                anyHandVisible = true; lastHandVisibleMs = now;
                boolean handAct = hd.pinching || (fingerPokeEnabled && hd.fingerPressed);
                pinch[i] = handAct; cursorPinch[i] = handAct; cursorStrength[i] = handAct ? 1f : hd.pinchStrength; pPalm[i] = hd.palmScale;
                float cx = (hd.aimX - 0.5f) * 2f * visCamTanX, cy = (0.5f - hd.aimY) * 2f * visCamTanY, cz = -1f;
                float inv = 1f / (float) Math.sqrt(cx * cx + cy * cy + cz * cz); cx *= inv; cy *= inv; cz *= inv;
                rDx[i] = rCamToRoom[0] * cx + rCamToRoom[1] * cy + rCamToRoom[2] * cz;
                rDy[i] = rCamToRoom[3] * cx + rCamToRoom[4] * cy + rCamToRoom[5] * cz;
                rDz[i] = rCamToRoom[6] * cx + rCamToRoom[7] * cy + rCamToRoom[8] * cz;
                pYaw[i] = (float) Math.atan2(rDx[i], -rDz[i]); pPitch[i] = (float) Math.asin(clamp(rDy[i], -0.98f, 0.98f));
                hasRay[i] = true;
            }
        }

        boolean hasExtCtrl = (extVisualType != SpatialWindowState.CTRL_VISUAL_NONE) || extHasImu;
        boolean handQuiet = !anyHandVisible && (now - lastHandVisibleMs > 1200L);
        if (padPointerMode && (hasExtCtrl || hasGamepad || handQuiet || screenTouchPinch || activeSlot == SLOT_PAD)) {
            boolean useImu = extHasImu;
            if (!useImu) {
                if (!padModL && hasGamepad) { padOffYaw = clamp(padOffYaw + padStickX * 1.15f * dt, -0.78f, 0.78f); padOffPitch = clamp(padOffPitch - padStickY * 0.95f * dt, -0.62f, 0.62f); }
                else if (!hasGamepad) { padOffYaw = 0f; padOffPitch = 0f; }
            }
            boolean padPinch = padPinchKey || padPinchTrig || extPinch || screenTouchPinch;
            pinch[SLOT_PAD] = padPinch; cursorPinch[SLOT_PAD] = padPinch; cursorStrength[SLOT_PAD] = padPinch ? 1f : 0.25f;
            float handSign = ctrlLeftHand ? -1f : 1f, px0, py0, pz0;
            Matrix.setIdentityM(ctrlModelMat, 0);
            if (useImu && extHasCamPos) {
                px0 = hx + rCamToRoom[0] * extCamX + rCamToRoom[1] * extCamY + rCamToRoom[2] * extCamZ;
                py0 = hy + rCamToRoom[3] * extCamX + rCamToRoom[4] * extCamY + rCamToRoom[5] * extCamZ;
                pz0 = hz + rCamToRoom[6] * extCamX + rCamToRoom[7] * extCamY + rCamToRoom[8] * extCamZ;
                Matrix.translateM(ctrlModelMat, 0, px0, py0, pz0);
                Matrix.rotateM(ctrlModelMat, 0, (float) Math.toDegrees(extYaw), 0f, 1f, 0f);
                Matrix.rotateM(ctrlModelMat, 0, (float) Math.toDegrees(extPitch), 1f, 0f, 0f);
                Matrix.rotateM(ctrlModelMat, 0, (float) Math.toDegrees(extRoll), 0f, 0f, 1f);
            } else if (useImu) {
                float headYaw = (float) Math.atan2(-rCamToRoom[2], rCamToRoom[8]);
                float cHy = (float) Math.cos(headYaw), sHy = (float) Math.sin(headYaw);
                float shX = hx + cHy * (0.17f * handSign), shY = hy - 0.14f, shZ = hz + sHy * (0.17f * handSign);
                float halfY = extYaw * 0.5f, cEy = (float) Math.cos(halfY), sEy = (float) Math.sin(halfY);
                float elX = shX + (0.01f * handSign * cEy + 0.04f * sEy), elY = shY - 0.11f, elZ = shZ + (0.01f * handSign * sEy - 0.04f * cEy);
                float fp = clamp(extPitch * 0.85f + 0.18f, -1.0f, 1.1f), cFp = (float) Math.cos(fp), sFp = (float) Math.sin(fp);
                float cCy = (float) Math.cos(extYaw), sCy = (float) Math.sin(extYaw);
                float wrX = elX + (-sCy * cFp) * 0.26f, wrY = elY + sFp * 0.26f, wrZ = elZ + (-cCy * cFp) * 0.26f;
                float cCp = (float) Math.cos(extPitch), sCp = (float) Math.sin(extPitch);
                px0 = wrX + (-sCy * cCp) * 0.06f; py0 = wrY + sCp * 0.06f; pz0 = wrZ + (-cCy * cCp) * 0.06f;
                Matrix.translateM(ctrlModelMat, 0, px0, py0, pz0);
                Matrix.rotateM(ctrlModelMat, 0, (float) Math.toDegrees(extYaw), 0f, 1f, 0f);
                Matrix.rotateM(ctrlModelMat, 0, (float) Math.toDegrees(extPitch), 1f, 0f, 0f);
                Matrix.rotateM(ctrlModelMat, 0, (float) Math.toDegrees(extRoll), 0f, 0f, 1f);
            } else {
                float ox = handSign * 0.16f, oy = -0.17f, oz = -0.25f;
                px0 = hx + rCamToRoom[0] * ox + rCamToRoom[1] * oy + rCamToRoom[2] * oz;
                py0 = hy + rCamToRoom[3] * ox + rCamToRoom[4] * oy + rCamToRoom[5] * oz;
                pz0 = hz + rCamToRoom[6] * ox + rCamToRoom[7] * oy + rCamToRoom[8] * oz;
                Matrix.translateM(ctrlModelMat, 0, px0, py0, pz0);
                float[] cam4 = {rCamToRoom[0],rCamToRoom[3],rCamToRoom[6],0, rCamToRoom[1],rCamToRoom[4],rCamToRoom[7],0, rCamToRoom[2],rCamToRoom[5],rCamToRoom[8],0, 0,0,0,1};
                float[] tmp = new float[16]; Matrix.multiplyMM(tmp, 0, ctrlModelMat, 0, cam4, 0); System.arraycopy(tmp, 0, ctrlModelMat, 0, 16);
                Matrix.rotateM(ctrlModelMat, 0, (float) Math.toDegrees(-padOffYaw), 0f, 1f, 0f);
                Matrix.rotateM(ctrlModelMat, 0, (float) Math.toDegrees(padOffPitch), 1f, 0f, 0f);
            }
            float rx = -ctrlModelMat[8], ry = -ctrlModelMat[9], rz = -ctrlModelMat[10];
            float inv = 1f / Math.max(1e-6f, (float) Math.sqrt(rx * rx + ry * ry + rz * rz)); rx *= inv; ry *= inv; rz *= inv;
            padRayOrigin[0] = px0 + rx * 0.073f; padRayOrigin[1] = py0 + ry * 0.073f; padRayOrigin[2] = pz0 + rz * 0.073f;
            ctrlMissEnd[0] = padRayOrigin[0] + rx * 0.90f; ctrlMissEnd[1] = padRayOrigin[1] + ry * 0.90f; ctrlMissEnd[2] = padRayOrigin[2] + rz * 0.90f;
            ctrlVisualType = extVisualType;
            ctrlModelVisible = (extVisualType == SpatialWindowState.CTRL_VISUAL_GEARVR || extVisualType == SpatialWindowState.CTRL_VISUAL_JOYCON || extVisualType == SpatialWindowState.CTRL_VISUAL_DAYDREAM);
            ctrlTouchingPad = extTouchingPad; ctrlTouchX = extTouchX; ctrlTouchY = extTouchY;
            if (useImu) { rOx[SLOT_PAD] = padRayOrigin[0]; rOy[SLOT_PAD] = padRayOrigin[1]; rOz[SLOT_PAD] = padRayOrigin[2]; rDx[SLOT_PAD] = rx; rDy[SLOT_PAD] = ry; rDz[SLOT_PAD] = rz; }
            else {
                float sy = (float) Math.sin(padOffYaw), cy = (float) Math.cos(padOffYaw), sp = (float) Math.sin(padOffPitch), cp = (float) Math.cos(padOffPitch);
                float lx = sy * cp, ly = sp, lz = -cy * cp;
                rDx[SLOT_PAD] = rCamToRoom[0] * lx + rCamToRoom[1] * ly + rCamToRoom[2] * lz;
                rDy[SLOT_PAD] = rCamToRoom[3] * lx + rCamToRoom[4] * ly + rCamToRoom[5] * lz;
                rDz[SLOT_PAD] = rCamToRoom[6] * lx + rCamToRoom[7] * ly + rCamToRoom[8] * lz;
            }
            pYaw[SLOT_PAD] = (float) Math.atan2(rDx[SLOT_PAD], -rDz[SLOT_PAD]); pPitch[SLOT_PAD] = (float) Math.asin(clamp(rDy[SLOT_PAD], -0.98f, 0.98f));
            hasRay[SLOT_PAD] = true;
        }

        List<ShellWindow> visWins = getVisibleWindowsSorted();
        boolean launcherHov = false, mediaHov = false, settingsHov = false;
        float lUx = 0, lUy = 0, mUx = 0, mUy = 0, sUx = 0, sUy = 0;

        for (int s = 0; s < 3; s++) {
            if (!hasRay[s]) continue;

            // Прямое физическое касание кончиком указательного пальца (окно, док или модальное окно)
            if (s < 2 && fingerPokeEnabled && snap != null && snap.hands[s].visible) {
                HandTracker.HandData hd = snap.hands[s];
                float avgTan = (visCamTanX + visCamTanY) * 0.5f;
                float handZ = clamp(0.052f / Math.max(0.045f, hd.palmScale * avgTan), 0.20f, 0.72f);
                float lx = (hd.lm[8 * 3] - 0.5f) * 2f * visCamTanX * handZ;
                float ly = (0.5f - hd.lm[8 * 3 + 1]) * 2f * visCamTanY * handZ;
                float lz = -handZ + hd.lm[8 * 3 + 2] * 0.18f;
                float fx = hx + rCamToRoom[0] * lx + rCamToRoom[1] * ly + rCamToRoom[2] * lz;
                float fy = hy + rCamToRoom[3] * lx + rCamToRoom[4] * ly + rCamToRoom[5] * lz;
                float fz = hz + rCamToRoom[6] * lx + rCamToRoom[7] * ly + rCamToRoom[8] * lz;
                if (tryDirectFingerTouch(s, fx, fy, fz, visWins)) {
                    pinch[s] = true;
                    cursorPinch[s] = true;
                    cursorStrength[s] = 1f;
                    if (cursorHitModal[s]) hoveredModalBtn = hitModalBtn(cursorLocalX[s], cursorLocalY[s]);
                    else if (cursorHitDock[s]) {
                        int tab = hitUniTab(cursorLocalX[s], cursorLocalY[s]);
                        if (tab >= 0) hoveredUniTab = tab; else hoveredDockIdx = hitDockIndex(cursorLocalX[s], cursorLocalY[s]);
                    } else if (cursorHitWin[s] != null) {
                        ShellWindow bw = cursorHitWin[s];
                        bw.hovered = true;
                        int cb = bw.hitChromeBtn(cursorLocalX[s], cursorLocalY[s]);
                        if (cb != ShellWindow.CHROME_NONE) bw.hoveredChromeBtn = cb;
                        if (Math.abs(cursorLocalX[s]) <= bw.halfW() && Math.abs(cursorLocalY[s]) <= bw.halfH()) {
                            float ux = clamp(cursorLocalX[s] / bw.width + 0.5f, 0f, 1f);
                            float uy = clamp(0.5f - cursorLocalY[s] / bw.height(), 0f, 1f);
                            if (bw.kind == ShellWindow.KIND_LAUNCHER) { launcherHov = true; lUx = ux; lUy = uy; }
                            else if (bw.kind == ShellWindow.KIND_MEDIA) { mediaHov = true; mUx = ux; mUy = uy; }
                            else if (bw.kind == ShellWindow.KIND_SETTINGS) { settingsHov = true; sUx = ux; sUy = uy; }
                        }
                    }
                    continue;
                }
            }
            if (activeAct != ACT_NONE && activeSlot == s && activeWin != null && !activeWin.closed) {
                if (activeWin.intersectPlane(rOx[s], rOy[s], rOz[s], rDx[s], rDy[s], rDz[s], bestLocal, bestWorld)) {
                    cursorHit[s] = true; cursorHitWin[s] = activeWin;
                    cursorLocalX[s] = bestLocal[0]; cursorLocalY[s] = bestLocal[1];
                    cursorWorld[s * 3] = bestWorld[0]; cursorWorld[s * 3 + 1] = bestWorld[1]; cursorWorld[s * 3 + 2] = bestWorld[2];
                }
                continue;
            }
            float bestT = Float.MAX_VALUE; ShellWindow bestWin = null; boolean bestIsDock = false, bestIsModal = false;
            if (isModalOpen()) {
                float tm = intersectModal(rOx[s], rOy[s], rOz[s], rDx[s], rDy[s], rDz[s], tmpLocal, tmpWorld);
                if (tm > 0f && tm < bestT) { bestT = tm; bestIsModal = true; bestLocal[0] = tmpLocal[0]; bestLocal[1] = tmpLocal[1]; bestWorld[0] = tmpWorld[0]; bestWorld[1] = tmpWorld[1]; bestWorld[2] = tmpWorld[2]; }
            }
            if (!isModalOpen()) {
                for (ShellWindow w : visWins) {
                    float t = w.intersectBounds(rOx[s], rOy[s], rOz[s], rDx[s], rDy[s], rDz[s], tmpLocal, tmpWorld);
                    if (t > 0f && t < bestT) { bestT = t; bestWin = w; bestIsDock = false; bestIsModal = false; bestLocal[0] = tmpLocal[0]; bestLocal[1] = tmpLocal[1]; bestWorld[0] = tmpWorld[0]; bestWorld[1] = tmpWorld[1]; bestWorld[2] = tmpWorld[2]; }
                }
            }
            float dtDock = intersectDock(rOx[s], rOy[s], rOz[s], rDx[s], rDy[s], rDz[s], tmpLocal, tmpWorld);
            if (dtDock > 0f && dtDock < bestT) { bestT = dtDock; bestWin = null; bestIsDock = true; bestIsModal = false; bestLocal[0] = tmpLocal[0]; bestLocal[1] = tmpLocal[1]; bestWorld[0] = tmpWorld[0]; bestWorld[1] = tmpWorld[1]; bestWorld[2] = tmpWorld[2]; }

            if (bestT < Float.MAX_VALUE) {
                cursorHit[s] = true; cursorHitDock[s] = bestIsDock; cursorHitModal[s] = bestIsModal; cursorHitWin[s] = bestWin;
                cursorLocalX[s] = bestLocal[0]; cursorLocalY[s] = bestLocal[1];
                cursorWorld[s * 3] = bestWorld[0]; cursorWorld[s * 3 + 1] = bestWorld[1]; cursorWorld[s * 3 + 2] = bestWorld[2];
                if (bestIsModal) hoveredModalBtn = hitModalBtn(bestLocal[0], bestLocal[1]);
                else if (bestIsDock) {
                    int tab = hitUniTab(bestLocal[0], bestLocal[1]);
                    if (tab >= 0) hoveredUniTab = tab; else hoveredDockIdx = hitDockIndex(bestLocal[0], bestLocal[1]);
                } else if (bestWin != null) {
                    bestWin.hovered = true;
                    int cb = bestWin.hitChromeBtn(bestLocal[0], bestLocal[1]);
                    if (cb != ShellWindow.CHROME_NONE) bestWin.hoveredChromeBtn = cb;
                    if (cb == ShellWindow.CHROME_MOVE || bestWin.hitTopRim(bestLocal[0], bestLocal[1])) bestWin.moveBarHovered = true;
                    int co = bestWin.hitCorner(bestLocal[0], bestLocal[1]); if (co >= 0) bestWin.hoveredCorner = co;
                    if (Math.abs(bestLocal[0]) <= bestWin.halfW() && Math.abs(bestLocal[1]) <= bestWin.halfH()) {
                        float ux = clamp(bestLocal[0] / bestWin.width + 0.5f, 0f, 1f), uy = clamp(0.5f - bestLocal[1] / bestWin.height(), 0f, 1f);
                        if (bestWin.kind == ShellWindow.KIND_LAUNCHER) { launcherHov = true; lUx = ux; lUy = uy; }
                        else if (bestWin.kind == ShellWindow.KIND_MEDIA) { mediaHov = true; mUx = ux; mUy = uy; }
                        else if (bestWin.kind == ShellWindow.KIND_SETTINGS) { settingsHov = true; sUx = ux; sUy = uy; }
                    }
                }
            }
        }
        launcher.onHover(lUx, lUy, launcherHov); mediaPlayer.onHover(mUx, mUy, mediaHov); settingsPanel.onHover(sUx, sUy, settingsHov);
        padRayVisible = (hasRay[SLOT_PAD] && (cursorHit[SLOT_PAD] || ctrlModelVisible));

        if (Math.abs(pendingScrollDy) > 0.01f && activeAct == ACT_NONE && cursorHit[SLOT_PAD]) {
            float dy = pendingScrollDy; pendingScrollDy = 0f; ShellWindow hw = cursorHitWin[SLOT_PAD];
            if (hw != null && hw.kind == ShellWindow.KIND_LAUNCHER) launcher.scrollBy(dy * 240f);
            else if (hw != null && hw.kind == ShellWindow.KIND_APP && host != null) {
                float ux = clamp(cursorLocalX[SLOT_PAD] / hw.width + 0.5f, 0.05f, 0.95f), uy = clamp(0.5f - cursorLocalY[SLOT_PAD] / hw.height(), 0.10f, 0.90f);
                float uy2 = clamp(uy - dy * 0.40f, 0.05f, 0.95f);
                host.onWindowTouch(hw, MotionEvent.ACTION_DOWN, ux, uy, now);
                host.onWindowTouch(hw, MotionEvent.ACTION_MOVE, ux, uy2, now);
                host.onWindowTouch(hw, MotionEvent.ACTION_UP, ux, uy2, now);
            }
        } else if (Math.abs(pendingScrollDy) > 0.01f) pendingScrollDy = 0f;

        if (activeAct != ACT_NONE && activeSlot >= 0) { if (!pinch[activeSlot]) finishActive(); else continueActive(activeSlot, pYaw[activeSlot], pPitch[activeSlot], pPalm[activeSlot], now); }
        if (activeAct == ACT_NONE) { for (int s = 0; s < 3; s++) if (pinch[s] && !prevPinch[s] && cursorHit[s]) { startGesture(s, pYaw[s], pPitch[s], pPalm[s], hx, hy, hz, now); break; } }
        for (int i = 0; i < 3; i++) prevPinch[i] = pinch[i];
    }

    private void startGesture(int s, float py, float pp, float palm, float hx, float hy, float hz, long now) {
        if (cursorHitModal[s]) { int mb = hitModalBtn(cursorLocalX[s], cursorLocalY[s]); if (mb != MODAL_NONE) { activeAct = ACT_MODAL; activeSlot = s; activeModalBtn = mb; } return; }
        if (cursorHitDock[s]) {
            int tab = hitUniTab(cursorLocalX[s], cursorLocalY[s]);
            if (tab >= 0) { activeAct = ACT_DOCK; activeSlot = s; activeUniTab = tab; activeDockIdx = -1; return; }
            int di = hitDockIndex(cursorLocalX[s], cursorLocalY[s]);
            if (di >= 0 && di < dockItems.size()) { activeAct = ACT_DOCK; activeSlot = s; activeDockIdx = di; activeUniTab = -1; }
            return;
        }
        ShellWindow w = cursorHitWin[s]; if (w == null || w.closed) return;
        focusedWin = w;
        float mx = cursorLocalX[s], my = cursorLocalY[s];
        int cb = w.hitChromeBtn(mx, my);
        if (cb == ShellWindow.CHROME_MOVE || (cb == ShellWindow.CHROME_NONE && w.hitTopRim(mx, my))) {
            w.reanchorAroundHead(hx, hy, hz); activeAct = ACT_MOVE; activeSlot = s; activeWin = w;
            grabStartYaw = w.targetYaw; grabStartPitch = w.targetPitch; grabStartHandYaw = py; grabStartHandPitch = pp;
            grabStartDist = w.targetDist; grabStartPalm = Math.max(0.06f, palm); return;
        }
        if (cb != ShellWindow.CHROME_NONE) { activeAct = ACT_CHROME_BTN; activeSlot = s; activeWin = w; activeChromeBtn = cb; return; }
        if (w.hitCorner(mx, my) >= 0) { activeAct = ACT_RESIZE; activeSlot = s; activeWin = w; grabStartWidth = w.targetWidth; grabStartCornerDist = Math.max(0.15f, (float) Math.hypot(mx, my)); return; }
        if (Math.abs(mx) <= w.halfW() && Math.abs(my) <= w.halfH()) {
            activeAct = ACT_CONTENT; activeSlot = s; activeWin = w; touchDownTime = now; tapAnchorX = mx; tapAnchorY = my; touchDragging = false;
            lastTouchUx = clamp(mx / w.width + 0.5f, 0f, 1f); lastTouchUy = clamp(0.5f - my / w.height(), 0f, 1f);
            dispatchWinTouch(w, MotionEvent.ACTION_DOWN, lastTouchUx, lastTouchUy, touchDownTime);
        }
    }

    private void dispatchWinTouch(ShellWindow w, int action, float ux, float uy, long downTime) {
        if (w.kind == ShellWindow.KIND_LAUNCHER) launcher.onTouch(action, ux, uy);
        else if (w.kind == ShellWindow.KIND_MEDIA) mediaPlayer.onTouch(action, ux, uy);
        else if (w.kind == ShellWindow.KIND_SETTINGS) settingsPanel.onTouch(action, ux, uy);
        else if (host != null) host.onWindowTouch(w, action, ux, uy, downTime);
    }

    private void continueActive(int s, float py, float pp, float palm, long now) {
        if (activeAct == ACT_MOVE && activeWin != null) {
            activeWin.targetYaw = grabStartYaw + wrapAngle(py - grabStartHandYaw);
            activeWin.targetPitch = clamp(grabStartPitch + (pp - grabStartHandPitch), -0.60f, 0.60f);
            if (s < SLOT_PAD) activeWin.targetDist = clamp(grabStartDist * (0.15f + 0.85f * (grabStartPalm / Math.max(0.06f, palm))), ShellWindow.MIN_DIST, ShellWindow.MAX_DIST);
        } else if (activeAct == ACT_RESIZE && activeWin != null && cursorHit[s]) {
            activeWin.targetWidth = clamp(grabStartWidth * (Math.max(0.15f, (float) Math.hypot(cursorLocalX[s], cursorLocalY[s])) / grabStartCornerDist), ShellWindow.MIN_WIDTH, ShellWindow.MAX_WIDTH);
        } else if (activeAct == ACT_CONTENT && activeWin != null && cursorHit[s]) {
            float mx = cursorLocalX[s], my = cursorLocalY[s], md = (float) Math.hypot(mx - tapAnchorX, my - tapAnchorY);
            if (!touchDragging) { if (md > 0.020f || (now - touchDownTime > 120L && md > 0.012f)) touchDragging = true; else return; }
            lastTouchUx = clamp(mx / activeWin.width + 0.5f, 0f, 1f); lastTouchUy = clamp(0.5f - my / activeWin.height(), 0f, 1f);
            dispatchWinTouch(activeWin, MotionEvent.ACTION_MOVE, lastTouchUx, lastTouchUy, touchDownTime);
        }
    }

    private void finishActive() {
        if (activeAct == ACT_CONTENT && activeWin != null) dispatchWinTouch(activeWin, MotionEvent.ACTION_UP, lastTouchUx, lastTouchUy, touchDownTime);
        else if (activeAct == ACT_CHROME_BTN && activeWin != null) {
            if (activeChromeBtn == ShellWindow.CHROME_BACK && activeWin.kind == ShellWindow.KIND_APP && host != null) host.onWindowBack(activeWin);
            else if (activeChromeBtn == ShellWindow.CHROME_SIZE) activeWin.toggleExpand();
            else if (activeChromeBtn == ShellWindow.CHROME_MIN) activeWin.minimized = true;
            else if (activeChromeBtn == ShellWindow.CHROME_CLOSE) closeWindow(activeWin);
        } else if (activeAct == ACT_MODAL) handleModalClick(activeModalBtn);
        else if (activeAct == ACT_DOCK) {
            if (activeUniTab >= 0) uniTab = activeUniTab;
            else if (activeDockIdx >= 0 && activeDockIdx < dockItems.size()) executeDockItem(dockItems.get(activeDockIdx));
        }
        activeAct = ACT_NONE; activeSlot = -1; activeWin = null; activeChromeBtn = ShellWindow.CHROME_NONE; activeDockIdx = -1; activeUniTab = -1; activeModalBtn = MODAL_NONE; touchDragging = false;
    }

    private void cancelActive() {
        if (activeAct == ACT_CONTENT && activeWin != null) dispatchWinTouch(activeWin, MotionEvent.ACTION_CANCEL, lastTouchUx, lastTouchUy, touchDownTime);
        activeAct = ACT_NONE; activeSlot = -1; activeWin = null; activeChromeBtn = ShellWindow.CHROME_NONE; activeDockIdx = -1; activeUniTab = -1; activeModalBtn = MODAL_NONE; touchDragging = false;
    }

    private void handleModalClick(int btn) {
        if (btn == MODAL_BTN_CANCEL) { dismissModals(); return; }
        if (pauseMenuActive) {
            ShellWindow target = pauseTargetWin; dismissModals();
            if (btn == MODAL_BTN_LEFT) {
                if (target != null && target.kind == ShellWindow.KIND_APP) closeWindow(target);
                else if (host != null) host.onExitShell();
            }
            return;
        }
        if (deleteConfirmActive && promptItem != null) {
            ShellAppLauncher.AppItem item = promptItem;
            if (btn == MODAL_BTN_LEFT) {
                dismissModals();
                if (host != null) host.onDeleteShellApp(item);
            } else {
                // Отмена -> вернуться к выбору режима
                deleteConfirmActive = false;
                launchPromptActive = true;
            }
            return;
        }
        if (launchPromptActive && promptItem != null) {
            if (btn == MODAL_BTN_DELETE) {
                launchPromptActive = false;
                deleteConfirmActive = true;
                hoveredModalBtn = MODAL_NONE;
                return;
            }
            ShellAppLauncher.AppItem item = promptItem; dismissModals();
            boolean wantVr = (btn == MODAL_BTN_RIGHT);
            if (item.isSbs && item.sbsPkg != null) { if (host != null) host.onLaunchSbsApp(item.sbsPkg, wantVr); }
            else if (wantVr) { if (host != null) host.onLaunchAndroidVr(item.pkg, item.label); }
            else openOrFocusApp(item.pkg, item.label, item.icon);
        }
    }

    private void executeDockItem(DockItem item) {
        if (item == null) return;
        switch (item.kind) {
            case DockItem.KIND_APPS: dismissModals(); launcherWin.minimized = !launcherWin.minimized; if (!launcherWin.minimized) { launcher.setFilter(ShellAppLauncher.FILTER_ALL); focusedWin = launcherWin; if (appWindows.isEmpty()) launcherWin.targetYaw = dockYaw; } break;
            case DockItem.KIND_SBS_FILTER: dismissModals(); launcherWin.minimized = false; launcher.setFilter(ShellAppLauncher.FILTER_SBS); focusedWin = launcherWin; break;
            case DockItem.KIND_MEDIA: case DockItem.KIND_MEDIA_MUSIC: openMediaTab(ShellMediaPlayer.TAB_MUSIC); break;
            case DockItem.KIND_MEDIA_VIDEO: openMediaTab(ShellMediaPlayer.TAB_VIDEO); break;
            case DockItem.KIND_MEDIA_PHOTO: openMediaTab(ShellMediaPlayer.TAB_PHOTO); break;
            case DockItem.KIND_SETTINGS: toggleSettingsWindow(); break;
            case DockItem.KIND_PAUSE_MENU: if (pauseMenuActive) dismissModals(); else openPauseMenu(null); break;
            case DockItem.KIND_MR: if (host != null) host.onToggleMrRoom(); break;
            case DockItem.KIND_CENTER: if (host != null) host.onRecenter(); break;
            case DockItem.KIND_TORCH: if (host != null) host.onToggleTorch(); break;
            case DockItem.KIND_REC: if (host != null) host.onToggleRecord(); break;
            case DockItem.KIND_SHOT: if (host != null) host.onTakeScreenshot(); break;
            case DockItem.KIND_LASER: if (host != null) host.onTogglePadPointer(); break;
            case DockItem.KIND_UI_TOGGLE: toggleUiStyle(); break;
            case DockItem.KIND_LANG_CYCLE: int nl = (T.lang == 1) ? 2 : (T.lang == 2 ? 0 : 1); T.set(ctx, nl); launcher.markDirty(); mediaPlayer.markDirty(); settingsPanel.markDirty(); if (host != null) host.onToast(T.NAMES[nl]); break;
            case DockItem.KIND_CLOSE_ALL: closeAllAppWindows(); break;
            case DockItem.KIND_WINDOW: if (item.win != null && !item.win.closed) { if (item.win.minimized) { item.win.minimized = false; focusedWin = item.win; } else if (focusedWin == item.win) item.win.minimized = true; else focusedWin = item.win; } break;
            case DockItem.KIND_PINNED: ShellAppLauncher.AppItem ai = launcher.findByPackage(item.pkg); if (ai != null) openLaunchPrompt(ai); else openOrFocusApp(item.pkg, item.label, item.icon); break;
        }
    }

    private void rebuildDockBasis() {
        float sy = (float) Math.sin(dockYaw), cy = (float) Math.cos(dockYaw), sp = (float) Math.sin(dockPitch), cp = (float) Math.cos(dockPitch);
        dockCenter[0] = dockAnchorX + sy * cp * dockDist; dockCenter[1] = dockAnchorY + sp * dockDist; dockCenter[2] = dockAnchorZ - cy * cp * dockDist;
        float tilt = dockPitch + 0.22f, st = (float) Math.sin(tilt), ct = (float) Math.cos(tilt);
        dockAxisN[0] = -sy * ct; dockAxisN[1] = -st; dockAxisN[2] = cy * ct; dockAxisU[0] = cy; dockAxisU[1] = 0f; dockAxisU[2] = sy; dockAxisV[0] = -st * sy; dockAxisV[1] = ct; dockAxisV[2] = st * cy;
        dockModelMat[0]=dockAxisU[0]; dockModelMat[1]=dockAxisU[1]; dockModelMat[2]=dockAxisU[2]; dockModelMat[3]=0;
        dockModelMat[4]=dockAxisV[0]; dockModelMat[5]=dockAxisV[1]; dockModelMat[6]=dockAxisV[2]; dockModelMat[7]=0;
        dockModelMat[8]=dockAxisN[0]; dockModelMat[9]=dockAxisN[1]; dockModelMat[10]=dockAxisN[2]; dockModelMat[11]=0;
        dockModelMat[12]=dockCenter[0]; dockModelMat[13]=dockCenter[1]; dockModelMat[14]=dockCenter[2]; dockModelMat[15]=1;
    }

    private void rebuildModalBasis() {
        float sy = (float) Math.sin(dockYaw), cy = (float) Math.cos(dockYaw), sp = (float) Math.sin(baseWinPitch), cp = (float) Math.cos(baseWinPitch);
        float dist = Math.max(1.15f, config.defaultWindowDist - 0.25f);
        float dx = sy * cp, dy = sp, dz = -cy * cp;
        modalCenter[0] = dockAnchorX + dx * dist; modalCenter[1] = dockAnchorY + dy * dist; modalCenter[2] = dockAnchorZ + dz * dist;
        modalAxisN[0] = -dx; modalAxisN[1] = -dy; modalAxisN[2] = -dz; modalAxisU[0] = cy; modalAxisU[1] = 0f; modalAxisU[2] = sy; modalAxisV[0] = -sp * sy; modalAxisV[1] = cp; modalAxisV[2] = sp * cy;
        modalModelMat[0]=modalAxisU[0]; modalModelMat[1]=modalAxisU[1]; modalModelMat[2]=modalAxisU[2]; modalModelMat[3]=0;
        modalModelMat[4]=modalAxisV[0]; modalModelMat[5]=modalAxisV[1]; modalModelMat[6]=modalAxisV[2]; modalModelMat[7]=0;
        modalModelMat[8]=modalAxisN[0]; modalModelMat[9]=modalAxisN[1]; modalModelMat[10]=modalAxisN[2]; modalModelMat[11]=0;
        modalModelMat[12]=modalCenter[0]; modalModelMat[13]=modalCenter[1]; modalModelMat[14]=modalCenter[2]; modalModelMat[15]=1;
    }

    private float intersectModal(float ox, float oy, float oz, float rx, float ry, float rz, float[] outL, float[] outW) {
        float denom = rx * modalAxisN[0] + ry * modalAxisN[1] + rz * modalAxisN[2]; if (denom >= -0.10f) return -1f;
        float t = ((modalCenter[0] - ox) * modalAxisN[0] + (modalCenter[1] - oy) * modalAxisN[1] + (modalCenter[2] - oz) * modalAxisN[2]) / denom;
        if (t <= 0.12f || t >= 6.0f) return -1f;
        float px = ox + rx * t, py = oy + ry * t, pz = oz + rz * t, dx = px - modalCenter[0], dy = py - modalCenter[1], dz = pz - modalCenter[2];
        float mx = dx * modalAxisU[0] + dy * modalAxisU[1] + dz * modalAxisU[2], my = dx * modalAxisV[0] + dy * modalAxisV[1] + dz * modalAxisV[2];
        if (Math.abs(mx) > MODAL_W * 0.5f + 0.02f || Math.abs(my) > MODAL_H * 0.5f + 0.02f) return -1f;
        outL[0] = mx; outL[1] = my; outW[0] = px; outW[1] = py; outW[2] = pz; return t;
    }

    private int hitModalBtn(float mx, float my) {
        float u = (mx + MODAL_W * 0.5f) / MODAL_W, v = 0.5f - my / MODAL_H;
        if (u > 0.86f && v < 0.22f) return MODAL_BTN_CANCEL;
        if (launchPromptActive && v > 0.80f && u >= 0.30f && u <= 0.70f) return MODAL_BTN_DELETE;
        float maxV = launchPromptActive ? 0.79f : 0.94f;
        if (v >= 0.42f && v <= maxV) {
            if (u >= 0.12f && u < 0.48f) return MODAL_BTN_LEFT;
            if (u > 0.52f && u <= 0.88f) return MODAL_BTN_RIGHT;
        }
        return MODAL_NONE;
    }

    private float intersectDock(float ox, float oy, float oz, float rx, float ry, float rz, float[] outL, float[] outW) {
        float denom = rx * dockAxisN[0] + ry * dockAxisN[1] + rz * dockAxisN[2]; if (denom >= -0.10f) return -1f;
        float t = ((dockCenter[0] - ox) * dockAxisN[0] + (dockCenter[1] - oy) * dockAxisN[1] + (dockCenter[2] - oz) * dockAxisN[2]) / denom;
        if (t <= 0.12f || t >= 6.0f) return -1f;
        float px = ox + rx * t, py = oy + ry * t, pz = oz + rz * t, dx = px - dockCenter[0], dy = py - dockCenter[1], dz = pz - dockCenter[2];
        float mx = dx * dockAxisU[0] + dy * dockAxisU[1] + dz * dockAxisU[2], my = dx * dockAxisV[0] + dy * dockAxisV[1] + dz * dockAxisV[2];
        if (Math.abs(mx) > DOCK_W * 0.5f + 0.03f || Math.abs(my) > currentDockH() * 0.5f + 0.03f) return -1f;
        outL[0] = mx; outL[1] = my; outW[0] = px; outW[1] = py; outW[2] = pz; return t;
    }

    private int hitUniTab(float mx, float my) {
        if (uiStyle != Prefs.SHELL_UI_UNIVERSAL) return -1;
        float v = 0.5f - my / currentDockH(); if (v < 0.22f || v > 0.48f) return -1;
        float u = (mx + DOCK_W * 0.5f) / DOCK_W; if (u < 0.03f || u > 0.97f) return -1;
        int tab = (int) Math.floor(((u - 0.03f) / 0.94f) * 4f);
        return (tab >= 0 && tab < 4) ? tab : -1;
    }

    private int hitDockIndex(float mx, float my) {
        int n = dockItems.size(); if (n <= 0) return -1;
        float u = (mx + DOCK_W * 0.5f) / DOCK_W;
        if (uiStyle == Prefs.SHELL_UI_UNIVERSAL) {
            if (0.5f - my / currentDockH() < 0.48f || u < 0.04f || u > 0.96f) return -1;
            int idx = (int) Math.floor(((u - 0.04f) / 0.92f) * n);
            return (idx >= 0 && idx < n) ? idx : -1;
        }
        if (u < 0.19f || u > 0.99f) return -1;
        int idx = (int) Math.floor(((u - 0.19f) / 0.80f) * n);
        return (idx >= 0 && idx < n) ? idx : -1;
    }

    private boolean tryDirectFingerTouch(int s, float fx, float fy, float fz, List<ShellWindow> visWins) {
        // 1. Модальное окно (Пауза / Выбор режима Window-VR)
        if (isModalOpen()) {
            float dx = fx - modalCenter[0], dy = fy - modalCenter[1], dz = fz - modalCenter[2];
            float dN = dx * modalAxisN[0] + dy * modalAxisN[1] + dz * modalAxisN[2];
            if (dN >= -0.14f && dN <= 0.065f) {
                float mx = dx * modalAxisU[0] + dy * modalAxisU[1] + dz * modalAxisU[2];
                float my = dx * modalAxisV[0] + dy * modalAxisV[1] + dz * modalAxisV[2];
                if (Math.abs(mx) <= MODAL_W * 0.5f + 0.02f && Math.abs(my) <= MODAL_H * 0.5f + 0.02f) {
                    cursorHit[s] = true; cursorHitModal[s] = true;
                    cursorLocalX[s] = mx; cursorLocalY[s] = my;
                    cursorWorld[s * 3] = modalCenter[0] + modalAxisU[0] * mx + modalAxisV[0] * my;
                    cursorWorld[s * 3 + 1] = modalCenter[1] + modalAxisU[1] * mx + modalAxisV[1] * my;
                    cursorWorld[s * 3 + 2] = modalCenter[2] + modalAxisU[2] * mx + modalAxisV[2] * my;
                    return true;
                }
            }
        }
        // 2. Нижний док / Универсальная панель
        {
            float dx = fx - dockCenter[0], dy = fy - dockCenter[1], dz = fz - dockCenter[2];
            float dN = dx * dockAxisN[0] + dy * dockAxisN[1] + dz * dockAxisN[2];
            if (dN >= -0.14f && dN <= 0.065f) {
                float mx = dx * dockAxisU[0] + dy * dockAxisU[1] + dz * dockAxisU[2];
                float my = dx * dockAxisV[0] + dy * dockAxisV[1] + dz * dockAxisV[2];
                if (Math.abs(mx) <= DOCK_W * 0.5f + 0.03f && Math.abs(my) <= currentDockH() * 0.5f + 0.03f) {
                    cursorHit[s] = true; cursorHitDock[s] = true;
                    cursorLocalX[s] = mx; cursorLocalY[s] = my;
                    cursorWorld[s * 3] = dockCenter[0] + dockAxisU[0] * mx + dockAxisV[0] * my;
                    cursorWorld[s * 3 + 1] = dockCenter[1] + dockAxisU[1] * mx + dockAxisV[1] * my;
                    cursorWorld[s * 3 + 2] = dockCenter[2] + dockAxisU[2] * mx + dockAxisV[2] * my;
                    return true;
                }
            }
        }
        // 3. Видимые окна (в обратном порядке — от ближнего к дальнему)
        if (!isModalOpen()) {
            for (int wi = visWins.size() - 1; wi >= 0; wi--) {
                ShellWindow w = visWins.get(wi);
                float dx = fx - w.center[0], dy = fy - w.center[1], dz = fz - w.center[2];
                float dN = dx * w.axisN[0] + dy * w.axisN[1] + dz * w.axisN[2];
                if (dN >= -0.14f && dN <= 0.065f) {
                    float mx = dx * w.axisU[0] + dy * w.axisU[1] + dz * w.axisU[2];
                    float my = dx * w.axisV[0] + dy * w.axisV[1] + dz * w.axisV[2];
                    if (Math.abs(mx) <= w.halfW() + ShellWindow.BEZEL + 0.05f
                            && my >= -w.halfH() + ShellWindow.CHROME_Y0 - 0.03f
                            && my <= w.halfH() + ShellWindow.BEZEL + 0.05f) {
                        cursorHit[s] = true; cursorHitWin[s] = w;
                        cursorLocalX[s] = mx; cursorLocalY[s] = my;
                        cursorWorld[s * 3] = w.center[0] + w.axisU[0] * mx + w.axisV[0] * my;
                        cursorWorld[s * 3 + 1] = w.center[1] + w.axisU[1] * mx + w.axisV[1] * my;
                        cursorWorld[s * 3 + 2] = w.center[2] + w.axisU[2] * mx + w.axisV[2] * my;
                        return true;
                    }
                }
            }
        }
        return false;
    }

    void release() { launcher.release(); mediaPlayer.release(); settingsPanel.release(); }
    private static float wrapAngle(float a) { while (a > Math.PI) a -= (float) (2.0 * Math.PI); while (a < -Math.PI) a += (float) (2.0 * Math.PI); return a; }
    private static float clamp(float v, float lo, float hi) { return v < lo ? lo : (v > hi ? hi : v); }
}
