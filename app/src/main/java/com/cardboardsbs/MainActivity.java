package com.cardboardsbs;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;
import androidx.core.content.FileProvider;
import java.io.File;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import rikka.shizuku.Shizuku;

/**
 * Понятный современный интерфейс Cardboard SBS 3.4:
 * - 4 чёткие вкладки: Главная (быстрый запуск), Управление (руки/контроллеры/6DOF), Очки (линзы/камера/экран), Ещё.
 * - Крупная кнопка «▶ ЗАПУСТИТЬ» прямо на главном экране, визуальная сетка режимов и статус-плашки сверху.
 * - Второстепенные технические настройки убраны в отдельные карточки и вкладку «Ещё», чтобы ничего не мешало.
 */
public class MainActivity extends Activity {

    private static final int REQ = 77, REQ_PHOTO = 91, REQ_PICK = 92, REQ_SHELL_ZIP = 93, REQ_SBS_APP = 95;

    // Палитра тёмного современного интерфейса
    private static final int COL_BG        = 0xFF0D1117;
    private static final int COL_CARD      = 0xFF161E29;
    private static final int COL_CARD_BRD  = 0xFF263445;
    private static final int COL_BTN       = 0xFF212D3C;
    private static final int COL_BTN_BRD   = 0xFF33465E;
    private static final int COL_ACCENT    = 0xFF28DF99;
    private static final int COL_ACCENT_DK = 0xFF0B2B22;
    private static final int COL_BLUE      = 0xFF38B6FF;
    private static final int COL_WARN      = 0xFFFFB74D;
    private static final int COL_ERR       = 0xFFFF6B6B;
    private static final int COL_TXT       = 0xFFF2F6FA;
    private static final int COL_SUB       = 0xFF8FA3B8;

    private File photoFile;
    private static boolean crashHooked;

    // Статусы и интерактивные элементы
    private TextView statusPill, ctrlPill;
    private TextView appTitleTv, appPkgTv;
    private TextView shellSubTv, sbsSubTv, lensStatus, handModelStatus, ctrlStatus;
    private Button handModelBtn, torchBtn, winterIconBtn;
    private boolean mainTorchOn = false;

    // Вкладки и плитки режимов
    private int currentTab = 0;
    private final Button[] tabBtns = new Button[4];
    private final LinearLayout[] tabPages = new LinearLayout[4];
    private ScrollView mainScroll;
    private LinearLayout contentRoot;

    private final int[] modeValues = {
            Prefs.MODE_VR,
            Prefs.MODE_WINDOW_ROOM,
            Prefs.MODE_WINDOW_MR,
            Prefs.MODE_SHELL_ROOM,
            Prefs.MODE_SHELL_MR,
            Prefs.MODE_MONO
    };
    private final Button[] modeTileBtns = new Button[6];

    private FunOverlayView funOverlay;
    private WinterOverlayView winterOverlay;

    private final Shizuku.OnRequestPermissionResultListener permL =
            (code, res) -> runOnUiThread(this::refresh);
    private final Shizuku.OnBinderReceivedListener recvL =
            () -> runOnUiThread(this::refresh);
    private final Shizuku.OnBinderDeadListener deadL =
            () -> runOnUiThread(this::refresh);

    private interface Fmt { String fmt(int p); }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        T.load(this);
        if (!crashHooked) {
            crashHooked = true;
            final Context appCtx = getApplicationContext();
            final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
                try {
                    StringWriter sw = new StringWriter();
                    e.printStackTrace(new PrintWriter(sw));
                    Prefs.putsNow(appCtx, "crash", sw.toString());
                } catch (Throwable ignored) { }
                if (prev != null) prev.uncaughtException(t, e);
            });
        }

        if (Build.VERSION.SDK_INT >= 21) {
            getWindow().setStatusBarColor(COL_BG);
            getWindow().setNavigationBarColor(COL_BG);
        }

        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.VERTICAL);
        shell.setBackgroundColor(COL_BG);
        Compat.applySafeSystemInsets(shell, dp(12), dp(26), dp(12), dp(12));

        // 1. Компактная верхняя шапка: название + кнопки (Помощь, Зима, Фонарик, Язык)
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(4), dp(4), dp(4), dp(8));

        LinearLayout brandCol = new LinearLayout(this);
        brandCol.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText("Cardboard SBS");
        title.setTextColor(COL_TXT);
        title.setTextSize(20);
        title.setTypeface(null, Typeface.BOLD);
        brandCol.addView(title);
        TextView ver = new TextView(this);
        ver.setText("v3.4.3 · VR / MR");
        ver.setTextColor(COL_ACCENT);
        ver.setTextSize(11.5f);
        brandCol.addView(ver);

        Button aboutBtn = new Button(this);
        aboutBtn.setAllCaps(false);
        aboutBtn.setText("ℹ " + T.t("О приложении"));
        aboutBtn.setTextSize(11f);
        aboutBtn.setTextColor(COL_SUB);
        aboutBtn.setBackground(roundBg(COL_CARD, COL_CARD_BRD, 9, 1));
        aboutBtn.setPadding(dp(8), dp(2), dp(8), dp(2));
        aboutBtn.setMinimumWidth(0); aboutBtn.setMinWidth(0);
        aboutBtn.setMinimumHeight(0); aboutBtn.setMinHeight(0);
        aboutBtn.setOnClickListener(v -> showAboutDialog());
        LinearLayout.LayoutParams ablp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ablp.topMargin = dp(4);
        brandCol.addView(aboutBtn, ablp);

        topBar.addView(brandCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button helpBtn = makeIconChip("?", v -> showQuickHelp());
        topBar.addView(helpBtn, chipLp());

        winterIconBtn = makeIconChip("❄", v -> {
            boolean next = !Prefs.winterMode(this);
            Prefs.setWinterMode(this, next);
            updateWinterIcon();
            refreshWinterOverlay();
        });
        updateWinterIcon();
        topBar.addView(winterIconBtn, chipLp());

        torchBtn = makeIconChip("🔦", v -> toggleMainTorch());
        topBar.addView(torchBtn, chipLp());

        Button langBtn = makeIconChip(T.CODES[T.lang].toUpperCase(Locale.US), v -> {
            new AlertDialog.Builder(this)
                    .setTitle(T.t("Язык"))
                    .setItems(T.NAMES, (d, which) -> {
                        if (which != T.lang) {
                            T.set(MainActivity.this, which);
                            recreate();
                        }
                    })
                    .show();
        });
        topBar.addView(langBtn, chipLp());
        shell.addView(topBar);

        // 2. Панель 4 понятных вкладок
        LinearLayout tabBar = new LinearLayout(this);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setBackground(roundBg(COL_CARD, COL_CARD_BRD, 16, 1));
        tabBar.setPadding(dp(4), dp(4), dp(4), dp(4));
        String[] tabTitles = {
                "▶ " + T.t("Главная"),
                "🎮 " + T.t("Управление"),
                "👓 " + T.t("Очки"),
                "⚙ " + T.t("Ещё")
        };
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            Button tb = new Button(this);
            tb.setAllCaps(false);
            tb.setText(tabTitles[i]);
            tb.setTextSize(12.5f);
            tb.setSingleLine(true);
            tb.setEllipsize(TextUtils.TruncateAt.END);
            tb.setPadding(dp(4), dp(8), dp(4), dp(8));
            tb.setMinimumHeight(0);
            tb.setMinHeight(0);
            tb.setOnClickListener(v -> selectTab(idx));
            tabBtns[i] = tb;
            tabBar.addView(tb, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        LinearLayout.LayoutParams tblp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tblp.bottomMargin = dp(10);
        shell.addView(tabBar, tblp);

        // 3. Прокручиваемое содержимое активной вкладки
        mainScroll = new ScrollView(this);
        mainScroll.setVerticalScrollBarEnabled(false);
        contentRoot = new LinearLayout(this);
        contentRoot.setOrientation(LinearLayout.VERTICAL);
        contentRoot.setPadding(0, 0, 0, dp(24));
        mainScroll.addView(contentRoot);

        tabPages[0] = buildHomeTab();
        tabPages[1] = buildControlsTab();
        tabPages[2] = buildHeadsetTab();
        tabPages[3] = buildMoreTab();
        for (int i = 0; i < 4; i++) {
            contentRoot.addView(tabPages[i], new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        shell.addView(mainScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 4. Постоянная нижняя кнопка быстрого старта (всегда под рукой на любой вкладке!)
        Button launchBtn = new Button(this);
        launchBtn.setAllCaps(false);
        launchBtn.setText("▶  " + T.t("ЗАПУСТИТЬ VR / MR"));
        launchBtn.setTextSize(17);
        launchBtn.setTypeface(null, Typeface.BOLD);
        launchBtn.setTextColor(0xFF061B14);
        launchBtn.setBackground(roundBg(COL_ACCENT, 0xFF72FFCC, 18, 2));
        launchBtn.setPadding(dp(16), dp(14), dp(16), dp(14));
        launchBtn.setOnClickListener(v -> start());
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        llp.topMargin = dp(8);
        shell.addView(launchBtn, llp);

        FrameLayout outer = new FrameLayout(this);
        outer.addView(shell, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        funOverlay = new FunOverlayView(this);
        outer.addView(funOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        winterOverlay = new WinterOverlayView(this);
        winterOverlay.bindButtonRoot(shell);
        outer.addView(winterOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        selectTab(0);
        refreshFunOverlay();
        refreshWinterOverlay();
        setContentView(outer);

        Shizuku.addBinderReceivedListenerSticky(recvL);
        Shizuku.addBinderDeadListener(deadL);
        Shizuku.addRequestPermissionResultListener(permL);
        refresh();
        refreshCtrlStatus();
        refreshShellUi();
        refreshSbsAppsUi();
        refreshLens();
        refreshHandModelUi();
        updateAppBtn();
        updateModeTiles();

        showLastCrash();
    }

    // ==================== ВКЛАДКА 1: ГЛАВНАЯ ====================
    private LinearLayout buildHomeTab() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);

        // Компактная строка статусов (Shizuku + Контроллер)
        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusPill = makeStatusPill("Shizuku…", v -> openShizuku());
        statusRow.addView(statusPill, weightLp(1f, 0, 6));
        ctrlPill = makeStatusPill("🎮 —", v -> selectTab(1));
        statusRow.addView(ctrlPill, weightLp(1f, 0, 0));
        LinearLayout.LayoutParams srlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        srlp.bottomMargin = dp(8);
        page.addView(statusRow, srlp);

        // Карточка 1: Выбор игры или приложения
        LinearLayout gameCard = makeCard(page, T.t("1. Что запустить"));
        LinearLayout gameBtnBox = new LinearLayout(this);
        gameBtnBox.setOrientation(LinearLayout.HORIZONTAL);
        gameBtnBox.setGravity(Gravity.CENTER_VERTICAL);
        gameBtnBox.setBackground(roundBg(COL_BTN, COL_BTN_BRD, 14, 1));
        gameBtnBox.setPadding(dp(14), dp(12), dp(14), dp(12));
        gameBtnBox.setOnClickListener(v -> pickApp());

        LinearLayout gameTextCol = new LinearLayout(this);
        gameTextCol.setOrientation(LinearLayout.VERTICAL);
        appTitleTv = new TextView(this);
        appTitleTv.setTextColor(COL_TXT);
        appTitleTv.setTextSize(16);
        appTitleTv.setTypeface(null, Typeface.BOLD);
        gameTextCol.addView(appTitleTv);
        appPkgTv = new TextView(this);
        appPkgTv.setTextColor(COL_SUB);
        appPkgTv.setTextSize(12);
        appPkgTv.setSingleLine(true);
        appPkgTv.setEllipsize(TextUtils.TruncateAt.END);
        gameTextCol.addView(appPkgTv);
        gameBtnBox.addView(gameTextCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView chgLbl = new TextView(this);
        chgLbl.setText(T.t("Выбрать ›"));
        chgLbl.setTextColor(COL_ACCENT);
        chgLbl.setTextSize(14);
        chgLbl.setTypeface(null, Typeface.BOLD);
        gameBtnBox.addView(chgLbl);
        gameCard.addView(gameBtnBox);

        // Карточка 2: Визуальная сетка 2×3 режимов запуска (сразу понятно, что делает каждый!)
        LinearLayout modeCard = makeCard(page, T.t("2. Режим отображения"));
        String[] tileLabels = {
                "🥽 " + T.t("VR Игра"),
                "🪟 " + T.t("Окно VR"),
                "📷 " + T.t("Окно MR"),
                "🌌 " + T.t("Оболочка VR"),
                "🏠 " + T.t("Оболочка MR"),
                "📱 " + T.t("2D Экран")
        };
        for (int r = 0; r < 2; r++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            if (r > 0) row.setPadding(0, dp(6), 0, 0);
            for (int c = 0; c < 3; c++) {
                final int idx = r * 3 + c;
                Button tile = new Button(this);
                tile.setAllCaps(false);
                tile.setText(tileLabels[idx]);
                tile.setTextSize(12.5f);
                tile.setPadding(dp(6), dp(12), dp(6), dp(12));
                tile.setMinimumHeight(0);
                tile.setMinHeight(0);
                tile.setOnClickListener(v -> {
                    Prefs.setDisplayMode(MainActivity.this, modeValues[idx]);
                    updateModeTiles();
                });
                modeTileBtns[idx] = tile;
                row.addView(tile, weightLp(1f, 0, c < 2 ? 6 : 0));
            }
            modeCard.addView(row);
        }

        // Карточка 3: Быстрые плитки — Оболочка (.zip) и Приложения (.sbs)
        LinearLayout quickRow = new LinearLayout(this);
        quickRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams qrlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        qrlp.bottomMargin = dp(10);

        LinearLayout shTile = makeMiniTile("🗂 " + T.t("Оболочка"), v -> showShellDialog());
        shellSubTv = (TextView) shTile.getChildAt(1);
        quickRow.addView(shTile, weightLp(1f, 0, 8));

        LinearLayout sbsTile = makeMiniTile("📦 " + T.t("Игры (.sbs)"), v -> showSbsAppsDialog());
        sbsSubTv = (TextView) sbsTile.getChildAt(1);
        quickRow.addView(sbsTile, weightLp(1f, 0, 0));
        page.addView(quickRow, qrlp);

        return page;
    }

    // ==================== ВКЛАДКА 2: УПРАВЛЕНИЕ И ТРЕКИНГ ====================
    private LinearLayout buildControlsTab() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);

        // Карточка 1: Руки и способ управления
        LinearLayout handCard = makeCard(page, "✋ " + T.t("Руки и управление"));
        addSubLabel(handCard, T.t("Способ управления (руки / контроллер)"));
        Spinner inputModeSp = makeSpinner(new String[]{
                T.t("Только контроллер (без жестов рук, макс. FPS)"),
                T.t("Авто: контроллер отключает жесты рук"),
                T.t("Руки + контроллер одновременно")
        }, Math.max(0, Math.min(2, Prefs.inputMode(this))), pos -> Prefs.setInputMode(MainActivity.this, pos));
        handCard.addView(inputModeSp);

        check(handCard, T.t("Нажатие пальцами (касание и тычок указательным пальцем)"), "hand_finger_poke", 1);
        check(handCard, T.t("Жесты в VR-игре (ОК 5с — центр камеры, мизинец 5с — меню паузы)"), "vr_hand_gestures", 1);
        check(handCard, T.t("GPU-ускорение трекинга рук (быстрее в 3–5 раз)"), "hand_gpu", 1);
        check(handCard, T.t("Отслеживать 2 руки одновременно (медленнее на слабых CPU)"), "hand_two", 0);

        handModelStatus = makeMutedText("");
        handCard.addView(handModelStatus);
        handModelBtn = makeActionBtn(T.t("Скачать модель рук (MediaPipe ~7.5 МБ)"), false, v -> downloadHandModel());
        handCard.addView(handModelBtn);

        handCard.addView(makeActionBtn("📷 " + T.t("Тест камеры и трекинга рук (без очков)"), false, v -> {
            turnOffMainTorch();
            startActivity(new Intent(this, CameraTestActivity.class));
        }));

        // Карточка 2: 3D-Контроллеры (Gear VR / Daydream / Joy-Con)
        LinearLayout ctrlCard = makeCard(page, "🎮 " + T.t("Контроллеры (Gear VR / Daydream / Joy-Con)"));
        ctrlStatus = makeMutedText("");
        ctrlCard.addView(ctrlStatus);

        ctrlCard.addView(makeActionBtn("🔗 " + T.t("Подключение, проверка и калибровка (3D)"), true,
                v -> startActivity(new Intent(this, ControllerTestActivity.class))));

        addSubLabel(ctrlCard, T.t("3D-модель контроллера в VR"));
        ctrlCard.addView(makeSpinner(new String[]{
                T.t("Авто (определить)"), "Gear VR Controller", "Daydream Controller", "Joy-Con (Red)", T.t("Только луч")
        }, Math.max(0, Math.min(4, Prefs.ctrlModelPref(this))), pos -> Prefs.setCtrlModelPref(MainActivity.this, pos)));

        addSubLabel(ctrlCard, T.t("Трекинг позиции джойстика (6DOF)"));
        ctrlCard.addView(makeSpinner(new String[]{
                T.t("3DOF модель руки (только датчики пульта)"),
                T.t("Камера 6DOF: отслеживание джойстика по камере"),
                T.t("Рука с джойстиком: камера ведёт руку (без жестов)")
        }, Math.max(0, Math.min(2, Prefs.ctrlTrackMode(this))), pos -> Prefs.setCtrlTrackMode(MainActivity.this, pos)));

        addSubLabel(ctrlCard, T.t("Gear VR в полном VR-режиме (игры)"));
        ctrlCard.addView(makeSpinner(new String[]{
                T.t("Геймпад / Minecraft (тачпад=ходьба, курок=R2)"),
                T.t("Сенсор / Курсор (3DOF прицел + тап)"),
                T.t("Стрелочки D-pad (меню / эмуляторы)")
        }, Math.max(0, Math.min(2, Prefs.gvrGameMode(this))), pos -> Prefs.setGvrGameMode(MainActivity.this, pos)));

        addSubLabel(ctrlCard, T.t("Поворот камеры в играх VR"));
        ctrlCard.addView(makeSpinner(new String[]{
                T.t("Гироскоп телефона"), T.t("Только контроллер"), T.t("Телефон + контроллер")
        }, Math.max(0, Math.min(2, Prefs.gvrCamSrc(this))), pos -> Prefs.setGvrCamSrc(MainActivity.this, pos)));

        check(ctrlCard, T.t("Контроллер в левой руке"), "ctrl_left", 0);
        check(ctrlCard, T.t("Авто-подключение к Gear VR Controller (BLE)"), "ctrl_gear_auto", 1);
        check(ctrlCard, T.t("Авто-подключение к Daydream Controller (BLE)"), "ctrl_dd_auto", 1);
        check(ctrlCard, T.t("Геймпад: указка Quest в окне (L1+R1 — переключить на игру)"), "win_pad_ptr", 1);
        ctrlCard.addView(makeMutedText(T.t("В VR-игре: удержание Home / Select / R3 (1.5с) — возврат камеры; удержание Back / App / Start (2с) — меню паузы (Закрыть / Продолжить).")));

        // Карточка 3: Трекинг головы (3DOF / 6DOF)
        LinearLayout headCard = makeCard(page, "🧭 " + T.t("Трекинг головы (3DOF / 6DOF)"));
        check(headCard, T.t("Поворот головы в комнате (3DOF)"), "win_head", 1);
        check(headCard, T.t("6DOF — движение в пространстве (камера + акселерометр)"), "win_6dof", 1);
        seek(headCard, T.t("Чувствительность 6DOF"), "win_6dof_sens", 50,
                p -> String.format(Locale.US, "%.2fx", 0.4f + p / 100f * 1.4f));
        check(headCard, T.t("Покадровый трекинг рук IMAGE (стабильнее, без залипания)"), "hand_img_mode", 0);

        return page;
    }

    // ==================== ВКЛАДКА 3: ОЧКИ И ЭКРАН ====================
    private LinearLayout buildHeadsetTab() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);

        // Карточка 1: Линзы Cardboard
        LinearLayout lensCard = makeCard(page, "👓 " + T.t("Линзы"));
        lensStatus = makeMutedText("");
        lensCard.addView(lensStatus);

        lensCard.addView(makeActionBtn("🎯 " + T.t("Калибровка линз (в очках)"), true,
                v -> startActivity(new Intent(this, ViewerActivity.class).putExtra("calib", true))));

        LinearLayout qrRow1 = new LinearLayout(this);
        qrRow1.setOrientation(LinearLayout.HORIZONTAL);
        qrRow1.addView(makeActionBtn("📷 " + T.t("Сканировать QR"), false, v -> takeQrPhoto()), weightLp(1f, 0, 6));
        qrRow1.addView(makeActionBtn("🖼 " + T.t("Из галереи"), false, v -> pickQr()), weightLp(1f, 0, 0));
        lensCard.addView(qrRow1);

        LinearLayout qrRow2 = new LinearLayout(this);
        qrRow2.setOrientation(LinearLayout.HORIZONTAL);
        qrRow2.addView(makeActionBtn("Cardboard V1", false, v -> saveProfile(CardboardParams.defaultV1())), weightLp(1f, 0, 6));
        qrRow2.addView(makeActionBtn("Cardboard V2", false, v -> saveProfile(CardboardParams.defaultV2())), weightLp(1f, 0, 0));
        lensCard.addView(qrRow2);

        LinearLayout qrRow3 = new LinearLayout(this);
        qrRow3.setOrientation(LinearLayout.HORIZONTAL);
        qrRow3.addView(makeActionBtn("🔗 " + T.t("Ссылка QR"), false, v -> manualQr()), weightLp(1f, 0, 6));
        qrRow3.addView(makeActionBtn("↺ " + T.t("Сбросить"), false, v -> { Prefs.puti(this, "qr_on", 0); refreshLens(); }), weightLp(1f, 0, 0));
        lensCard.addView(qrRow3);

        // Сворачиваемая секция ручных ползунков линз (чтобы не пугать новичков!)
        final LinearLayout manualBox = new LinearLayout(this);
        manualBox.setOrientation(LinearLayout.VERTICAL);
        manualBox.setVisibility(View.GONE);
        seek(manualBox, T.t("Расстояние между центрами глаз (если двоится — крути)"), "ipd2", 64,
                p -> String.format(Locale.US, "%+.3f", (p - 50) / 200f));
        seek(manualBox, T.t("Искажение k1"), "k1", 25, p -> String.format(Locale.US, "%.2f", p / 100f));
        seek(manualBox, T.t("Искажение k2"), "k2", 15, p -> String.format(Locale.US, "%.2f", p / 100f * 0.6f));
        seek(manualBox, T.t("Поправка масштаба (если картинка не по размеру линз)"), "qrfix", 50,
                p -> String.format(Locale.US, "%.2f", 0.7f + p / 100f * 0.6f));

        final Button toggleManualBtn = makeActionBtn("▾ " + T.t("Ручная настройка линз (если нет QR)"), false, null);
        toggleManualBtn.setOnClickListener(v -> {
            boolean show = manualBox.getVisibility() != View.VISIBLE;
            manualBox.setVisibility(show ? View.VISIBLE : View.GONE);
            toggleManualBtn.setText((show ? "▴ " : "▾ ") + T.t("Ручная настройка линз (если нет QR)"));
        });
        lensCard.addView(toggleManualBtn);
        lensCard.addView(manualBox);

        // Карточка 2: Камера MR и окно
        LinearLayout camCard = makeCard(page, "📷 " + T.t("Камера MR и окно"));
        final List<CameraBridge.CameraOption> camOpts = CameraBridge.listCameraOptions(this);
        if (!camOpts.isEmpty()) {
            addSubLabel(camCard, T.t("Модуль камеры MR (основная 1x / сверхширик 0.6x)"));
            final String[] camNames = new String[camOpts.size() + 1];
            camNames[0] = T.t("Авто (основная 1x)");
            String savedCam = Prefs.camIdPref(this);
            int selCam = 0;
            for (int i = 0; i < camOpts.size(); i++) {
                camNames[i + 1] = camOpts.get(i).label;
                if (camOpts.get(i).spec.equals(savedCam)) selCam = i + 1;
            }
            camCard.addView(makeSpinner(camNames, selCam,
                    pos -> Prefs.setCamIdPref(MainActivity.this, pos == 0 ? "" : camOpts.get(pos - 1).spec)));
        }

        addSubLabel(camCard, T.t("Поворот камеры MR (если картинка перевёрнута)"));
        camCard.addView(makeSpinner(new String[]{T.t("Авто"), "0°", "90°", "180°", "270°"},
                Prefs.camRotOverride(this), pos -> Prefs.setCamRotOverride(MainActivity.this, pos)));

        seek(camCard, T.t("Масштаб камеры MR (1.0 = на весь обзор)"), "cam_zoom2", 30,
                p -> String.format(Locale.US, "%.2fx", 0.70f + p / 100f * 1.00f));
        seek(camCard, T.t("Начальная ширина окна"), "win_size", 32,
                p -> String.format(Locale.US, "%.2f м", 0.8f + p / 100f * 2.0f));
        seek(camCard, T.t("Дистанция до окна"), "win_dist", 42,
                p -> String.format(Locale.US, "%.2f м", 1.0f + p / 100f * 2.0f));

        // Карточка 3: Картинка и запись
        LinearLayout dispCard = makeCard(page, "🖥 " + T.t("Картинка"));
        addSubLabel(dispCard, T.t("Разрешение виртуального экрана"));
        dispCard.addView(makeSpinner(Prefs.RES_NAMES,
                Math.max(0, Math.min(Prefs.RES.length - 1, Prefs.geti(this, "res", 1))),
                pos -> Prefs.puti(MainActivity.this, "res", pos)));

        seek(dispCard, T.t("Размер картинки (правее = крупнее, но края обрезаются)"), "scale4", 40,
                p -> String.format(Locale.US, "%.2f", 0.6f + p / 100f * 0.8f));
        check(dispCard, T.t("Запись экрана: 1 глаз (чистое видео 16:9 без раздвоения)"), "rec_1eye", 1);
        check(dispCard, T.t("Предпросмотр окна на 1 экран (без очков)"), "win_mono_preview", 0);

        return page;
    }

    // ==================== ВКЛАДКА 4: ЕЩЁ ====================
    private LinearLayout buildMoreTab() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);

        // Карточка 1: Оформление и интерфейс оболочки
        LinearLayout styleCard = makeCard(page, "✨ " + T.t("Оформление"));
        addSubLabel(styleCard, T.t("Вид интерфейса оболочки"));
        styleCard.addView(makeSpinner(new String[]{
                T.t("Стандартный (нижний док)"),
                T.t("Универсальный (строка состояния + 4 вкладки)")
        }, Math.max(0, Math.min(1, Prefs.shellUiStyle(this))), pos -> Prefs.setShellUiStyle(MainActivity.this, pos)));

        CheckBox winterCb = new CheckBox(this);
        winterCb.setText(T.t("Новогодняя тема (снег, сугробы, гирлянда, ёлка)"));
        winterCb.setTextColor(COL_TXT);
        winterCb.setChecked(Prefs.winterMode(this));
        if (Build.VERSION.SDK_INT >= 21) winterCb.setButtonTintList(ColorStateList.valueOf(COL_ACCENT));
        winterCb.setOnCheckedChangeListener((v, on) -> {
            Prefs.setWinterMode(MainActivity.this, on);
            updateWinterIcon();
            refreshWinterOverlay();
        });
        styleCard.addView(winterCb);

        // Карточка 2: Дополнительно (гироскоп в играх, DPI, системные флаги)
        LinearLayout advCard = makeCard(page, "🛠 " + T.t("Дополнительно"));
        seek(advCard, T.t("DPI виртуального экрана"), "dpi3", 75, p -> String.valueOf(160 + Math.round(p * 3.2f)));
        check(advCard, T.t("Перезапускать игру при старте"), "restart", 1);
        check(advCard, T.t("Кнопки громкости переключают режим (Громкость− в окне = центр)"), "vol_toggle", 1);
        check(advCard, T.t("Экранная кнопка переключения режима"), "screen_btn", 1);

        addSubLabel(advCard, T.t("Поворот головой (гироскоп)"));
        check(advCard, T.t("Включить (нужен подключённый геймпад)"), "gyro", 1);
        seek(advCard, T.t("Чувствительность"), "gyro_gain", 30,
                p -> String.format(Locale.US, "%.2f", 0.1f + p / 100f * 0.9f));
        seek(advCard, T.t("Компенсация мёртвой зоны стика в игре"), "gyro_dz", 30,
                p -> String.format(Locale.US, "%d%%", Math.round(p / 100f * 40)));
        check(advCard, T.t("Инвертировать горизонталь"), "gyro_invh", 0);
        check(advCard, T.t("Инвертировать вертикаль"), "gyro_invv", 0);

        advCard.addView(makeActionBtn("🩺 " + T.t("Диагностика (гироскоп и ввод)"), false,
                v -> startActivity(new Intent(this, DiagActivity.class))));

        // Пасхалка / подпись
        Button footer = makeActionBtn(T.t("Сделано Mobile_mr с ❤️"), false,
                v -> FunDialog.show(this, this::refreshFunOverlay));
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        flp.gravity = Gravity.CENTER_HORIZONTAL;
        flp.topMargin = dp(8);
        page.addView(footer, flp);

        return page;
    }

    // ==================== ВСПОМОГАТЕЛЬНЫЕ ЭЛЕМЕНТЫ UI ====================

    private void selectTab(int idx) {
        currentTab = idx;
        for (int i = 0; i < 4; i++) {
            boolean sel = (i == idx);
            tabPages[i].setVisibility(sel ? View.VISIBLE : View.GONE);
            tabBtns[i].setBackground(roundBg(sel ? COL_ACCENT : Color.TRANSPARENT, Color.TRANSPARENT, 12, 0));
            tabBtns[i].setTextColor(sel ? 0xFF061B14 : COL_SUB);
            tabBtns[i].setTypeface(null, sel ? Typeface.BOLD : Typeface.NORMAL);
        }
        if (mainScroll != null) mainScroll.scrollTo(0, 0);
        if (winterOverlay != null) {
            winterOverlay.refreshButtonList();
            winterOverlay.postInvalidate();
        }
    }

    private void updateModeTiles() {
        int cur = Prefs.displayMode(this);
        for (int i = 0; i < modeTileBtns.length; i++) {
            Button b = modeTileBtns[i];
            if (b == null) continue;
            boolean sel = (modeValues[i] == cur);
            b.setBackground(roundBg(sel ? COL_ACCENT_DK : COL_BTN, sel ? COL_ACCENT : COL_BTN_BRD, 13, sel ? 2 : 1));
            b.setTextColor(sel ? COL_ACCENT : COL_TXT);
            b.setTypeface(null, sel ? Typeface.BOLD : Typeface.NORMAL);
        }
    }

    private void updateWinterIcon() {
        if (winterIconBtn == null) return;
        boolean on = Prefs.winterMode(this);
        winterIconBtn.setBackground(roundBg(on ? 0xFF15384B : COL_CARD, on ? COL_BLUE : COL_CARD_BRD, 12, 1));
        winterIconBtn.setTextColor(on ? 0xFF9BE7FF : COL_SUB);
    }

    private void showAboutDialog() {
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(COL_BG);
        box.setPadding(dp(18), dp(16), dp(18), dp(16));
        sv.addView(box);

        TextView head = new TextView(this);
        head.setText("Cardboard SBS v3.4.3");
        head.setTextColor(COL_ACCENT);
        head.setTextSize(19);
        head.setTypeface(null, Typeface.BOLD);
        box.addView(head);

        TextView sub = new TextView(this);
        sub.setText(T.t("Мобильный VR / MR лаунчер и платформа игр для Android"));
        sub.setTextColor(COL_SUB);
        sub.setTextSize(12.5f);
        sub.setPadding(0, dp(2), 0, dp(12));
        box.addView(sub);

        TextView desc = new TextView(this);
        desc.setText(T.t("Cardboard SBS превращает обычный смартфон и очки Cardboard в полноценную VR/MR-систему — без дорогих шлемов и без ARCore.\n\n• Режимы запуска: полный VR для Android-игр, парящие окна в VR-комнате и MR поверх камеры, а также многооконная оболочка (.zip).\n• Свои игры (.sbs): запуск VR/MR-приложений на Lua, WebGL, Godot и Unity без Shizuku.\n• Локальный 6DOF-трекинг: связка задней камеры и датчиков телефона (гироскоп + акселерометр) с предикцией и сглаживанием.\n• Управление: трекинг рук MediaPipe (21 точка, щипки, тычки и 5-секундные жесты в VR-играх), Samsung Gear VR Controller, Google Daydream, Nintendo Joy-Con и Bluetooth-геймпады.\n• Дополнительно: QR-профили и калибровка линз, запись экрана (1 глаз 16:9), фонарик и зимняя тема."));
        desc.setTextColor(COL_TXT);
        desc.setTextSize(13.5f);
        desc.setLineSpacing(dp(2), 1.08f);
        box.addView(desc);

        // Выделенный блок благодарности внизу
        LinearLayout thanksCard = new LinearLayout(this);
        thanksCard.setOrientation(LinearLayout.VERTICAL);
        thanksCard.setBackground(roundBg(COL_CARD, COL_ACCENT, 14, 1));
        thanksCard.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(16);

        TextView thTitle = new TextView(this);
        thTitle.setText(T.t("Благодарность"));
        thTitle.setTextColor(COL_ACCENT);
        thTitle.setTextSize(14.5f);
        thTitle.setTypeface(null, Typeface.BOLD);
        thanksCard.addView(thTitle);

        TextView thList = new TextView(this);
        thList.setText(T.t("• Денису (cppcrafter)\n• Gemini neon\n• И всему VR комьюнити\n\nСпасибо, что вы у нас есть ❤️"));
        thList.setTextColor(COL_TXT);
        thList.setTextSize(13.5f);
        thList.setPadding(0, dp(6), 0, 0);
        thList.setLineSpacing(dp(2), 1.12f);
        thanksCard.addView(thList);

        box.addView(thanksCard, tlp);

        new AlertDialog.Builder(this)
                .setTitle(T.t("О приложении"))
                .setView(sv)
                .setPositiveButton(T.t("Закрыть"), null)
                .show();
    }

    private void showQuickHelp() {
        String msg = T.t("1. Выбери игру или оболочку на вкладке «Главная».\n2. Нажми зелёную кнопку «ЗАПУСТИТЬ».\n\n• Игры (.sbs) работают сразу без Shizuku.\n• Обычные Android-игры требуют запущенный Shizuku.\n• Управление: наведи указательным пальцем (тычок/касание), щипок для перетаскивания, либо контроллеры Gear VR / Daydream / Joy-Con.\n• Кнопка «Назад» открывает меню паузы/выхода.");
        new AlertDialog.Builder(this)
                .setTitle(T.t("Как пользоваться"))
                .setMessage(msg)
                .setPositiveButton(T.t("Понятно"), null)
                .show();
    }

    private GradientDrawable roundBg(int fill, int stroke, int radDp, int strokeDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radDp));
        if (strokeDp > 0 && stroke != Color.TRANSPARENT) {
            d.setStroke(dp(strokeDp), stroke);
        }
        return d;
    }

    private LinearLayout.LayoutParams weightLp(float w, int topDp, int rightDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w);
        lp.topMargin = dp(topDp);
        lp.rightMargin = dp(rightDp);
        return lp;
    }

    private LinearLayout.LayoutParams chipLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(40), dp(38));
        lp.leftMargin = dp(6);
        return lp;
    }

    private Button makeIconChip(String text, View.OnClickListener onClick) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(text);
        b.setTextSize(13);
        b.setTextColor(COL_TXT);
        b.setPadding(0, 0, 0, 0);
        b.setMinimumWidth(0);
        b.setMinWidth(0);
        b.setMinimumHeight(0);
        b.setMinHeight(0);
        b.setBackground(roundBg(COL_CARD, COL_CARD_BRD, 12, 1));
        b.setOnClickListener(onClick);
        return b;
    }

    private TextView makeStatusPill(String text, View.OnClickListener onClick) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(12.5f);
        tv.setTextColor(COL_TXT);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setGravity(Gravity.CENTER_VERTICAL);
        tv.setPadding(dp(12), dp(9), dp(12), dp(9));
        tv.setBackground(roundBg(COL_CARD, COL_CARD_BRD, 13, 1));
        tv.setOnClickListener(onClick);
        return tv;
    }

    private LinearLayout makeMiniTile(String title, View.OnClickListener onClick) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(roundBg(COL_CARD, COL_CARD_BRD, 16, 1));
        box.setPadding(dp(14), dp(12), dp(14), dp(12));
        box.setOnClickListener(onClick);

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(COL_TXT);
        t.setTextSize(14.5f);
        t.setTypeface(null, Typeface.BOLD);
        box.addView(t);

        TextView sub = new TextView(this);
        sub.setTextColor(COL_SUB);
        sub.setTextSize(12);
        sub.setPadding(0, dp(3), 0, 0);
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.END);
        box.addView(sub);
        return box;
    }

    private LinearLayout makeCard(LinearLayout parent, String title) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundBg(COL_CARD, COL_CARD_BRD, 18, 1));
        card.setPadding(dp(14), dp(12), dp(14), dp(14));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.bottomMargin = dp(10);
        parent.addView(card, clp);

        TextView tv = new TextView(this);
        tv.setText(title);
        tv.setTextSize(15.5f);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setTextColor(COL_TXT);
        tv.setPadding(0, 0, 0, dp(8));
        card.addView(tv);
        return card;
    }

    private Button makeActionBtn(String text, boolean highlight, View.OnClickListener onClick) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(text);
        b.setTextSize(13.5f);
        b.setTypeface(null, highlight ? Typeface.BOLD : Typeface.NORMAL);
        b.setTextColor(highlight ? 0xFF061B14 : COL_TXT);
        b.setBackground(roundBg(highlight ? COL_BLUE : COL_BTN, highlight ? 0xFF8CD8FF : COL_BTN_BRD, 13, 1));
        b.setPadding(dp(12), dp(10), dp(12), dp(10));
        b.setMinimumHeight(0);
        b.setMinHeight(0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        b.setLayoutParams(lp);
        if (onClick != null) b.setOnClickListener(onClick);
        return b;
    }

    private TextView makeMutedText(String s) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextColor(COL_SUB);
        tv.setTextSize(12.5f);
        tv.setPadding(0, dp(2), 0, dp(6));
        return tv;
    }

    private void addSubLabel(LinearLayout parent, String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(COL_SUB);
        tv.setTextSize(12.5f);
        tv.setPadding(0, dp(8), 0, dp(3));
        parent.addView(tv);
    }

    private interface IntCb { void onPick(int pos); }

    private Spinner makeSpinner(String[] items, int sel, final IntCb cb) {
        Spinner sp = new Spinner(this);
        ArrayAdapter<String> ad = new ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, items) {
            @Override public View getView(int position, View convertView, ViewGroup parent) {
                TextView tv = (TextView) super.getView(position, convertView, parent);
                tv.setTextColor(COL_TXT);
                tv.setTextSize(14);
                tv.setPadding(dp(10), dp(8), dp(10), dp(8));
                return tv;
            }
            @Override public View getDropDownView(int position, View convertView, ViewGroup parent) {
                TextView tv = (TextView) super.getDropDownView(position, convertView, parent);
                tv.setTextColor(COL_TXT);
                tv.setBackgroundColor(COL_CARD);
                tv.setPadding(dp(14), dp(12), dp(14), dp(12));
                return tv;
            }
        };
        sp.setAdapter(ad);
        sp.setBackground(roundBg(COL_BTN, COL_BTN_BRD, 12, 1));
        sp.setSelection(Math.max(0, Math.min(items.length - 1, sel)));
        sp.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) { cb.onPick(pos); }
            @Override public void onNothingSelected(AdapterView<?> p) { }
        });
        return sp;
    }

    private void check(LinearLayout parent, String title, String key, int def) {
        CheckBox c = new CheckBox(this);
        c.setText(title);
        c.setTextColor(COL_TXT);
        c.setTextSize(13.5f);
        c.setChecked(Prefs.geti(this, key, def) == 1);
        if (Build.VERSION.SDK_INT >= 21) c.setButtonTintList(ColorStateList.valueOf(COL_ACCENT));
        c.setPadding(dp(4), dp(6), dp(4), dp(6));
        c.setOnCheckedChangeListener((v, on) -> Prefs.puti(this, key, on ? 1 : 0));
        parent.addView(c);
    }

    private void seek(LinearLayout parent, String title, String key, int def, Fmt f) {
        final TextView tv = new TextView(this);
        tv.setTextColor(COL_SUB);
        tv.setTextSize(12.5f);
        tv.setPadding(0, dp(10), 0, dp(2));
        parent.addView(tv);
        SeekBar sb = new SeekBar(this);
        sb.setMax(100);
        if (Build.VERSION.SDK_INT >= 21) {
            sb.setProgressTintList(ColorStateList.valueOf(COL_ACCENT));
            sb.setThumbTintList(ColorStateList.valueOf(COL_ACCENT));
        }
        int cur = Prefs.geti(this, key, def);
        sb.setProgress(cur);
        tv.setText(title + ": " + f.fmt(cur));
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean user) {
                tv.setText(title + ": " + f.fmt(p));
                Prefs.puti(MainActivity.this, key, p);
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        });
        parent.addView(sb);
    }

    // ==================== ЛОГИКА ОБОЛОЧКИ / .SBS / КОНТРОЛЛЕРОВ ====================

    private void refreshShellUi() {
        if (shellSubTv == null) return;
        ShellConfig c = ShellConfig.loadActive(this);
        if (c == null) {
            shellSubTv.setText(T.t("Не установлена"));
            shellSubTv.setTextColor(COL_SUB);
        } else {
            shellSubTv.setText(c.localizedName() + " ✓");
            shellSubTv.setTextColor(COL_ACCENT);
        }
    }

    private void pickShellZip() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "application/zip", "application/x-zip-compressed", "application/octet-stream"});
        try { startActivityForResult(i, REQ_SHELL_ZIP); }
        catch (Throwable t) { Toast.makeText(this, String.valueOf(t), Toast.LENGTH_LONG).show(); }
    }

    private void showShellDialog() {
        ShellConfig c = ShellConfig.loadActive(this);
        if (c == null) {
            new AlertDialog.Builder(this)
                    .setTitle(T.t("Оболочка (ZIP)"))
                    .setMessage(T.t("Оболочка не установлена. Выбери .zip-файл оболочки."))
                    .setPositiveButton(T.t("Выбрать (.zip)"), (d, w) -> pickShellZip())
                    .setNegativeButton(T.t("Закрыть"), null)
                    .show();
            return;
        }
        String[] actions = {
                T.t("Запустить в VR"),
                T.t("Запустить в MR"),
                T.t("Выбрать другую (.zip)"),
                T.t("Удалить оболочку")
        };
        new AlertDialog.Builder(this)
                .setTitle(c.localizedName())
                .setItems(actions, (d, which) -> {
                    if (which == 0) {
                        Prefs.setDisplayMode(this, Prefs.MODE_SHELL_ROOM);
                        updateModeTiles();
                        start();
                    } else if (which == 1) {
                        Prefs.setDisplayMode(this, Prefs.MODE_SHELL_MR);
                        updateModeTiles();
                        start();
                    } else if (which == 2) {
                        pickShellZip();
                    } else if (which == 3) {
                        ShellConfig.uninstall(this);
                        if (Prefs.isShellMode(Prefs.displayMode(this))) {
                            Prefs.setDisplayMode(this, Prefs.MODE_WINDOW_MR);
                            updateModeTiles();
                        }
                        refreshShellUi();
                        Toast.makeText(this, T.t("Оболочка удалена"), Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton(T.t("Закрыть"), null)
                .show();
    }

    private void refreshSbsAppsUi() {
        if (sbsSubTv == null) return;
        List<SbsPackage> list = SbsPackage.listInstalled(this);
        if (list.isEmpty()) {
            sbsSubTv.setText(T.t("Установить (.sbs)"));
            sbsSubTv.setTextColor(COL_SUB);
        } else {
            sbsSubTv.setText(T.t("Установлено: ") + list.size() + " ✓");
            sbsSubTv.setTextColor(COL_ACCENT);
        }
    }

    private void pickSbsPackage() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        try { startActivityForResult(i, REQ_SBS_APP); }
        catch (Throwable t) { Toast.makeText(this, String.valueOf(t), Toast.LENGTH_LONG).show(); }
    }

    private void confirmDeleteSbsApp(final SbsPackage p, final Runnable afterDelete) {
        if (p == null) return;
        new AlertDialog.Builder(this)
                .setTitle(T.t("Удалить игру?"))
                .setMessage(p.name + " [" + p.engineLabel() + "]")
                .setPositiveButton(T.t("Удалить"), (d, w) -> {
                    SbsPackage.uninstall(this, p.id);
                    if (("sbs:" + p.id).equals(Prefs.gets(this, "pkg", ""))) {
                        Prefs.puts(this, "pkg", "com.mojang.minecraftpe");
                        Prefs.puts(this, "pkgname", "Minecraft");
                        updateAppBtn();
                    }
                    refreshSbsAppsUi();
                    Toast.makeText(this, T.t("Удалено: ") + p.name, Toast.LENGTH_SHORT).show();
                    if (afterDelete != null) afterDelete.run();
                })
                .setNegativeButton(T.t("Отмена"), null)
                .show();
    }

    private void requestUninstallAndroidApp(final String pkgName) {
        if (pkgName == null || pkgName.isEmpty()) return;
        try {
            Intent i = new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + pkgName));
            startActivity(i);
        } catch (Throwable t) {
            Toast.makeText(this, String.valueOf(t), Toast.LENGTH_LONG).show();
        }
    }

    private void showSbsAppsDialog() {
        final List<SbsPackage> list = SbsPackage.listInstalled(this);
        if (list.isEmpty()) {
            new AlertDialog.Builder(this)
                    .setTitle(T.t("Приложения (.sbs)"))
                    .setMessage(T.t("Установленных .sbs приложений пока нет. Выбери файл .sbs (Lua, Godot или Unity WebGL)."))
                    .setPositiveButton(T.t("Установить (.sbs)"), (d, w) -> pickSbsPackage())
                    .setNegativeButton(T.t("Закрыть"), null)
                    .show();
            return;
        }
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(12), dp(8), dp(12), dp(8));
        sv.addView(box);

        final Dialog dlg = new AlertDialog.Builder(this)
                .setTitle(T.t("Приложения (.sbs)"))
                .setView(sv)
                .setPositiveButton("+ " + T.t("Установить (.sbs)"), (d, w) -> pickSbsPackage())
                .setNegativeButton(T.t("Закрыть"), null)
                .create();

        for (final SbsPackage p : list) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(10), dp(8), dp(8), dp(8));
            row.setBackground(roundBg(COL_CARD, COL_CARD_BRD, 12, 1));
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.bottomMargin = dp(6);

            ImageView iv = new ImageView(this);
            Bitmap ic = p.loadIconBitmap();
            if (ic != null) iv.setImageBitmap(ic);
            else iv.setImageResource(R.mipmap.ic_launcher);
            row.addView(iv, new LinearLayout.LayoutParams(dp(38), dp(38)));

            LinearLayout tcol = new LinearLayout(this);
            tcol.setOrientation(LinearLayout.VERTICAL);
            tcol.setPadding(dp(10), 0, dp(6), 0);
            TextView tn = new TextView(this);
            tn.setText(p.name);
            tn.setTextColor(COL_TXT);
            tn.setTextSize(14.5f);
            tn.setTypeface(null, Typeface.BOLD);
            tn.setSingleLine(true);
            tn.setEllipsize(TextUtils.TruncateAt.END);
            tcol.addView(tn);

            TextView ts = new TextView(this);
            ts.setText(p.engineLabel() + " · " + p.modeLabel() + " · v" + p.version);
            ts.setTextColor(COL_SUB);
            ts.setTextSize(11.5f);
            tcol.addView(ts);
            tcol.setOnClickListener(v -> { dlg.dismiss(); showSbsSingleAppDialog(p); });
            row.addView(tcol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            Button delBtn = new Button(this);
            delBtn.setAllCaps(false);
            delBtn.setText("🗑");
            delBtn.setTextSize(15);
            delBtn.setTextColor(COL_ERR);
            delBtn.setBackground(roundBg(0xFF2B181C, COL_ERR, 10, 1));
            delBtn.setPadding(0, 0, 0, 0);
            delBtn.setMinimumWidth(0); delBtn.setMinWidth(0);
            delBtn.setMinimumHeight(0); delBtn.setMinHeight(0);
            delBtn.setOnClickListener(v -> confirmDeleteSbsApp(p, () -> {
                dlg.dismiss();
                showSbsAppsDialog();
            }));
            row.addView(delBtn, new LinearLayout.LayoutParams(dp(40), dp(38)));

            box.addView(row, rlp);
        }
        dlg.show();
    }

    private void showSbsSingleAppDialog(final SbsPackage p) {
        String info = p.name + " v" + p.version
                + "\n" + T.t("Движок: ") + p.engineLabel() + " · " + T.t("Режим: ") + p.modeLabel()
                + (p.author.isEmpty() ? "" : ("\n" + T.t("Автор: ") + p.author))
                + (p.description.isEmpty() ? "" : ("\n\n" + p.description));
        new AlertDialog.Builder(this)
                .setTitle(p.name)
                .setMessage(info)
                .setPositiveButton(T.t("Запустить"), (d, w) -> launchSbsApp(p))
                .setNeutralButton(T.t("Удалить"), (d, w) -> confirmDeleteSbsApp(p, null))
                .setNegativeButton(T.t("Закрыть"), null)
                .show();
    }

    private void launchSbsApp(final SbsPackage p) {
        turnOffMainTorch();
        Intent i = new Intent(this, p.isLua() ? SbsAppActivity.class : SbsWebActivity.class);
        i.putExtra(SbsAppActivity.EXTRA_APP_ID, p.id);
        startActivity(i);
    }

    private void refreshCtrlStatus() {
        String connDesc = MotionControllerInput.describeConnected(this);
        String gAddr = Prefs.gearVrAddr(this);
        String dAddr = Prefs.daydreamAddr(this);
        if (ctrlStatus != null) {
            StringBuilder sb = new StringBuilder(connDesc);
            if (!gAddr.isEmpty()) sb.append("\nGear VR: ").append(gAddr);
            if (!dAddr.isEmpty()) sb.append("\nDaydream: ").append(dAddr);
            ctrlStatus.setText(sb.toString());
        }
        if (ctrlPill != null) {
            boolean hasAny = !gAddr.isEmpty() || !dAddr.isEmpty() || (connDesc != null && !connDesc.contains("не") && !connDesc.toLowerCase(Locale.US).contains("no "));
            String shortTxt = !gAddr.isEmpty() ? "🎮 Gear VR" : (!dAddr.isEmpty() ? "🎮 Daydream" : ("🎮 " + T.t("Пульт")));
            ctrlPill.setText(shortTxt);
            ctrlPill.setTextColor(hasAny ? COL_BLUE : COL_SUB);
            ctrlPill.setBackground(roundBg(COL_CARD, hasAny ? COL_BLUE : COL_CARD_BRD, 13, 1));
        }
    }

    private void toggleMainTorch() {
        boolean next = !mainTorchOn;
        if (!CameraBridge.setStandaloneTorch(this, next)) {
            Toast.makeText(this, T.t("Вспышка недоступна на этом устройстве"), Toast.LENGTH_SHORT).show();
            return;
        }
        mainTorchOn = next;
        if (torchBtn != null) {
            torchBtn.setBackground(roundBg(mainTorchOn ? 0xFF47370A : COL_CARD, mainTorchOn ? COL_WARN : COL_CARD_BRD, 12, 1));
        }
    }

    private void turnOffMainTorch() {
        if (!mainTorchOn) return;
        mainTorchOn = false;
        CameraBridge.setStandaloneTorch(this, false);
        if (torchBtn != null) torchBtn.setBackground(roundBg(COL_CARD, COL_CARD_BRD, 12, 1));
    }

    private void refreshHandModelUi() {
        if (handModelStatus == null || handModelBtn == null) return;
        if (HandTracker.isModelAvailable(this)) {
            handModelStatus.setText(T.t("Точный трекинг рук (MediaPipe 21 точка): готов ✓"));
            handModelStatus.setTextColor(COL_ACCENT);
            handModelBtn.setVisibility(View.GONE);
        } else {
            handModelStatus.setText(T.t("Трекинг рук: встроенный офлайн-режим. Можно скачать нейросеть MediaPipe (~7.5 МБ) для точного распознавания пальцев и щипка."));
            handModelStatus.setTextColor(COL_WARN);
            handModelBtn.setText(T.t("Скачать модель рук (MediaPipe ~7.5 МБ)"));
            handModelBtn.setEnabled(true);
            handModelBtn.setVisibility(View.VISIBLE);
        }
    }

    private void downloadHandModel() {
        handModelBtn.setEnabled(false);
        handModelBtn.setText(T.t("Скачивание… 0%"));
        HandTracker.downloadModelAsync(this,
                pct -> runOnUiThread(() -> handModelBtn.setText(T.t("Скачивание… ") + pct + "%")),
                ok -> runOnUiThread(() -> {
                    Toast.makeText(this, ok ? T.t("Модель рук скачана ✓")
                            : T.t("Не удалось скачать модель рук (проверь интернет)"), Toast.LENGTH_LONG).show();
                    refreshHandModelUi();
                }));
    }

    // ==================== ВЫБОР ПРИЛОЖЕНИЯ ====================

    private static final class AppItem {
        String label, pkg;
        ResolveInfo ri;
        SbsPackage sbsPkg;
        Bitmap sbsIcon;
    }

    private void updateAppBtn() {
        String p = Prefs.gets(this, "pkg", "com.mojang.minecraftpe");
        String n = Prefs.gets(this, "pkgname", "Minecraft");
        if (appTitleTv != null) appTitleTv.setText(n);
        if (appPkgTv != null) appPkgTv.setText(p);
    }

    private interface AppRowCb {
        void onPick(AppItem item);
        void onDelete(AppItem item);
    }

    private final class AppAdapter extends BaseAdapter {
        final List<AppItem> all;
        final AppRowCb cb;
        List<AppItem> shown;
        String lastQuery = "";
        AppAdapter(List<AppItem> a, AppRowCb cb) { all = a; this.cb = cb; shown = new ArrayList<>(a); }
        void filter(String q) {
            lastQuery = q == null ? "" : q.toLowerCase().trim();
            shown = new ArrayList<>();
            for (AppItem it : all) {
                if (lastQuery.isEmpty() || it.label.toLowerCase().contains(lastQuery) || it.pkg.toLowerCase().contains(lastQuery)) shown.add(it);
            }
            notifyDataSetChanged();
        }
        void removeItem(AppItem it) {
            all.remove(it);
            filter(lastQuery);
        }
        @Override public int getCount() { return shown.size(); }
        @Override public AppItem getItem(int i) { return shown.get(i); }
        @Override public long getItemId(int i) { return i; }
        @Override public View getView(int i, View v, ViewGroup parent) {
            if (v == null) {
                LinearLayout row = new LinearLayout(MainActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(12), dp(8), dp(10), dp(8));
                ImageView iv = new ImageView(MainActivity.this);
                iv.setId(1);
                row.addView(iv, new LinearLayout.LayoutParams(dp(40), dp(40)));
                TextView tv = new TextView(MainActivity.this);
                tv.setId(2);
                tv.setPadding(dp(12), 0, dp(6), 0);
                tv.setSingleLine(true);
                tv.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                Button del = new Button(MainActivity.this);
                del.setId(3);
                del.setAllCaps(false);
                del.setText("🗑");
                del.setTextSize(14);
                del.setFocusable(false);
                del.setFocusableInTouchMode(false);
                del.setPadding(0, 0, 0, 0);
                del.setMinimumWidth(0); del.setMinWidth(0);
                del.setMinimumHeight(0); del.setMinHeight(0);
                del.setBackground(roundBg(0xFF2B181C, COL_ERR, 10, 1));
                del.setTextColor(COL_ERR);
                row.addView(del, new LinearLayout.LayoutParams(dp(38), dp(36)));
                v = row;
            }
            final AppItem it = shown.get(i);
            ImageView iv = (ImageView) v.findViewById(1);
            if (it.sbsPkg != null) {
                if (it.sbsIcon != null) iv.setImageBitmap(it.sbsIcon);
                else iv.setImageResource(R.mipmap.ic_launcher);
            } else if (it.ri != null) {
                iv.setImageDrawable(it.ri.loadIcon(getPackageManager()));
            }
            TextView tv = (TextView) v.findViewById(2);
            tv.setText(it.label);
            v.setOnClickListener(view -> { if (cb != null) cb.onPick(it); });
            Button del = (Button) v.findViewById(3);
            del.setOnClickListener(view -> { if (cb != null) cb.onDelete(it); });
            return v;
        }
    }

    private void pickApp() {
        PackageManager pm = getPackageManager();
        Intent q = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> ris = pm.queryIntentActivities(q, 0);
        List<AppItem> items = new ArrayList<>();
        for (SbsPackage sp : SbsPackage.listInstalled(this)) {
            AppItem si = new AppItem();
            si.pkg = "sbs:" + sp.id;
            si.label = "[SBS · " + sp.engineLabel() + "] " + sp.name;
            si.sbsPkg = sp;
            si.sbsIcon = sp.loadIconBitmap();
            items.add(si);
        }
        Set<String> seen = new HashSet<>();
        for (ResolveInfo ri : ris) {
            String p = ri.activityInfo.packageName;
            if (p.equals(getPackageName()) || !seen.add(p)) continue;
            AppItem it = new AppItem();
            it.pkg = p;
            it.label = String.valueOf(ri.loadLabel(pm));
            it.ri = ri;
            items.add(it);
        }
        Collections.sort(items, new Comparator<AppItem>() {
            @Override public int compare(AppItem a, AppItem b) {
                boolean as = (a.sbsPkg != null), bs = (b.sbsPkg != null);
                if (as != bs) return as ? -1 : 1;
                return a.label.compareToIgnoreCase(b.label);
            }
        });

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        EditText search = new EditText(this);
        search.setHint(T.t("Поиск"));
        search.setSingleLine(true);
        box.addView(search);
        ListView lv = new ListView(this);
        box.addView(lv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(420)));
        final Dialog dlg = new AlertDialog.Builder(this)
                .setTitle(T.t("Выбери игру"))
                .setView(box)
                .setNegativeButton(T.t("Отмена"), null)
                .create();
        final AppAdapter[] adRef = new AppAdapter[1];
        final AppAdapter ad = new AppAdapter(items, new AppRowCb() {
            @Override public void onPick(AppItem it) {
                Prefs.puts(MainActivity.this, "pkg", it.pkg);
                Prefs.puts(MainActivity.this, "pkgname", it.label);
                updateAppBtn();
                dlg.dismiss();
            }
            @Override public void onDelete(AppItem it) {
                if (it.sbsPkg != null) {
                    confirmDeleteSbsApp(it.sbsPkg, () -> {
                        if (adRef[0] != null) adRef[0].removeItem(it);
                    });
                } else {
                    dlg.dismiss();
                    requestUninstallAndroidApp(it.pkg);
                }
            }
        });
        adRef[0] = ad;
        lv.setAdapter(ad);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable e) { ad.filter(e.toString()); }
        });
        dlg.show();
    }

    // ==================== QR ЛИНЗ И КРАШ-РЕПОРТ ====================

    private void refreshLens() {
        if (lensStatus == null) return;
        float[] qr = Prefs.qrProfile(this);
        if (qr == null) {
            lensStatus.setText(T.t("Профиль: ручная настройка"));
            lensStatus.setTextColor(COL_SUB);
        } else {
            lensStatus.setText(String.format(Locale.US, T.t("Профиль QR: %s\nэкран→линза %.0f мм, между линзами %.0f мм"),
                    Prefs.gets(this, "qr_name", "Cardboard"), qr[0] * 1000, qr[1] * 1000));
            lensStatus.setTextColor(COL_ACCENT);
        }
    }

    private void takeQrPhoto() {
        try {
            File dir = new File(getCacheDir(), "qr");
            dir.mkdirs();
            photoFile = new File(dir, "qr.jpg");
            Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".files", photoFile);
            Intent i = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
            i.putExtra(MediaStore.EXTRA_OUTPUT, uri);
            i.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivityForResult(i, REQ_PHOTO);
        } catch (Throwable t) {
            Toast.makeText(this, T.t("Камера недоступна: ") + t, Toast.LENGTH_LONG).show();
        }
    }

    private void pickQr() {
        Intent i = new Intent(Intent.ACTION_GET_CONTENT);
        i.setType("image/*");
        try { startActivityForResult(Intent.createChooser(i, T.t("Выбери фото с QR")), REQ_PICK); }
        catch (Throwable t) { Toast.makeText(this, String.valueOf(t), Toast.LENGTH_LONG).show(); }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK) return;
        if (req == REQ_SHELL_ZIP) {
            final Uri uri = data != null ? data.getData() : null;
            if (uri == null) return;
            Toast.makeText(this, T.t("Устанавливаю оболочку…"), Toast.LENGTH_SHORT).show();
            new Thread(() -> {
                try {
                    final String name = ShellConfig.installFromZipUri(this, uri);
                    runOnUiThread(() -> {
                        refreshShellUi();
                        Toast.makeText(this, T.t("Оболочка установлена: ") + name, Toast.LENGTH_LONG).show();
                        showShellDialog();
                    });
                } catch (Throwable t) {
                    final String err = t.getMessage() != null ? t.getMessage() : String.valueOf(t);
                    runOnUiThread(() -> Toast.makeText(this, T.t("Ошибка оболочки: ") + err, Toast.LENGTH_LONG).show());
                }
            }).start();
            return;
        }
        if (req == REQ_SBS_APP) {
            final Uri uri = data != null ? data.getData() : null;
            if (uri == null) return;
            Toast.makeText(this, T.t("Устанавливаю .sbs…"), Toast.LENGTH_SHORT).show();
            new Thread(() -> {
                try {
                    final SbsPackage pkg = SbsPackage.installFromUri(this, uri);
                    runOnUiThread(() -> {
                        refreshSbsAppsUi();
                        Toast.makeText(this, T.t("Установлено: ") + pkg.name, Toast.LENGTH_LONG).show();
                        showSbsSingleAppDialog(pkg);
                    });
                } catch (Throwable t) {
                    final String err = t.getMessage() != null ? t.getMessage() : String.valueOf(t);
                    runOnUiThread(() -> Toast.makeText(this, T.t("Ошибка установки .sbs: ") + err, Toast.LENGTH_LONG).show());
                }
            }).start();
            return;
        }
        if (req != REQ_PHOTO && req != REQ_PICK) return;
        final Uri uri = (req == REQ_PICK && data != null) ? data.getData()
                : (photoFile != null ? Uri.fromFile(photoFile) : null);
        if (uri == null) return;
        Toast.makeText(this, T.t("Распознаю QR…"), Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            final String text = QrDecoder.decode(this, uri);
            runOnUiThread(() -> {
                if (text == null) showScanError(T.t("QR-код на фото не найден.\n\nПопробуй сфотографировать ближе и чётче, либо отсканируй QR обычной камерой телефона, скопируй ссылку и вставь её кнопкой «Ссылка QR»."));
                else handleQr(text);
            });
        }).start();
    }

    private void showScanError(String msg) {
        new AlertDialog.Builder(this)
                .setTitle(T.t("Не распознан QR"))
                .setMessage(msg)
                .setPositiveButton(T.t("Ввести ссылку вручную"), (d, w) -> manualQr())
                .setNegativeButton("OK", null)
                .show();
    }

    private void manualQr() {
        final EditText et = new EditText(this);
        et.setHint("https://goo.gl/...  или  Cg...");
        new AlertDialog.Builder(this)
                .setTitle(T.t("Ссылка из QR очков"))
                .setMessage(T.t("Вставь ссылку, которую выдаёт обычная камера при наведении на QR-код очков Cardboard:"))
                .setView(et)
                .setPositiveButton(T.t("Применить"), (d, w) -> handleQr(et.getText().toString().trim()))
                .setNegativeButton(T.t("Отмена"), null)
                .show();
    }

    private boolean showLastCrash() {
        final String c = Prefs.gets(this, "crash", "");
        if (c.isEmpty()) return false;
        Prefs.puts(this, "crash", "");
        new AlertDialog.Builder(this)
                .setTitle(T.t("Последний сбой"))
                .setMessage(c.length() > 3500 ? c.substring(0, 3500) : c)
                .setPositiveButton(T.t("Копировать"), (d, w) -> {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(ClipData.newPlainText("crash", c));
                    Toast.makeText(this, T.t("Скопировано"), Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(T.t("Закрыть"), null)
                .show();
        return true;
    }

    private void saveProfile(CardboardParams p) {
        Prefs.puts(this, "qr_name", p.name);
        Prefs.putf(this, "qr_s2l", p.s2l);
        Prefs.putf(this, "qr_ipd", p.ipd);
        Prefs.putf(this, "qr_tray", p.tray);
        Prefs.puti(this, "qr_align", p.align);
        Prefs.putf(this, "qr_k1", p.k1);
        Prefs.putf(this, "qr_k2", p.k2);
        Prefs.puti(this, "qr_on", 1);
        refreshLens();
        Toast.makeText(this, T.t("Профиль линз: ") + p.name, Toast.LENGTH_LONG).show();
    }

    private void handleQr(final String text) {
        Toast.makeText(this, T.t("Читаю QR…"), Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            final CardboardParams p = CardboardParams.fromUrl(text);
            runOnUiThread(() -> {
                if (p == null) Toast.makeText(this, T.t("QR не распознан (нужен QR с очков Cardboard)"), Toast.LENGTH_LONG).show();
                else saveProfile(p);
            });
        }).start();
    }

    // ==================== SHIZUKU / ЗАПУСК ====================

    private void refresh() {
        if (statusPill == null) return;
        if (!Shizuku.pingBinder()) {
            statusPill.setText("● Shizuku: " + T.t("не запущен"));
            statusPill.setTextColor(COL_WARN);
            statusPill.setBackground(roundBg(COL_CARD, COL_WARN, 13, 1));
        } else if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            statusPill.setText("● Shizuku: " + T.t("нужен доступ"));
            statusPill.setTextColor(COL_WARN);
            statusPill.setBackground(roundBg(COL_CARD, COL_WARN, 13, 1));
        } else {
            statusPill.setText("● " + T.t("Shizuku готов ✓"));
            statusPill.setTextColor(COL_ACCENT);
            statusPill.setBackground(roundBg(COL_CARD, COL_ACCENT, 13, 1));
        }
    }

    private void openShizuku() {
        Intent i = getPackageManager().getLaunchIntentForPackage("moe.shizuku.privileged.api");
        if (i != null) startActivity(i);
        else Toast.makeText(this, T.t("Shizuku не установлен"), Toast.LENGTH_LONG).show();
    }

    private void start() {
        doStart();
    }

    private void doStart() {
        int dm = Prefs.displayMode(this);
        String chosenPkg = Prefs.gets(this, "pkg", "");
        if (!Prefs.isShellMode(dm) && chosenPkg.startsWith("sbs:")) {
            SbsPackage sp = SbsPackage.findById(this, chosenPkg.substring(4));
            if (sp != null) {
                turnOffMainTorch();
                Intent i = new Intent(this, sp.isLua() ? SbsAppActivity.class : SbsWebActivity.class);
                i.putExtra(SbsAppActivity.EXTRA_APP_ID, sp.id);
                if (dm == Prefs.MODE_VR) i.putExtra(SbsAppActivity.EXTRA_FORCE_MODE, SbsPackage.MODE_VR);
                else if (dm == Prefs.MODE_WINDOW_MR) i.putExtra(SbsAppActivity.EXTRA_FORCE_MODE, SbsPackage.MODE_MR);
                else if (dm == Prefs.MODE_WINDOW_ROOM) i.putExtra(SbsAppActivity.EXTRA_FORCE_MODE, SbsPackage.MODE_WINDOW);
                startActivity(i);
                return;
            }
        }
        if (!Shizuku.pingBinder()) {
            Toast.makeText(this, T.t("Сначала запусти Shizuku"), Toast.LENGTH_LONG).show();
            openShizuku();
            return;
        }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            if (Shizuku.shouldShowRequestPermissionRationale()) {
                Toast.makeText(this, T.t("Разрешение отклонено. Включи его в приложении Shizuku."), Toast.LENGTH_LONG).show();
            } else {
                Shizuku.requestPermission(REQ);
            }
            return;
        }
        if (Prefs.isShellMode(dm) && !ShellConfig.isInstalled(this)) {
            Toast.makeText(this, T.t("Сначала выбери оболочку (.zip)"), Toast.LENGTH_LONG).show();
            showShellDialog();
            return;
        }
        turnOffMainTorch();
        startActivity(new Intent(this, ViewerActivity.class));
    }

    private void refreshFunOverlay() {
        if (funOverlay != null) funOverlay.setActive(Prefs.geti(this, "fun_running_pixel", 0) == 1);
    }

    private void refreshWinterOverlay() {
        if (winterOverlay != null) winterOverlay.setActive(Prefs.winterMode(this));
    }

    @Override protected void onResume() {
        super.onResume();
        refresh();
        refreshCtrlStatus();
        refreshShellUi();
        refreshSbsAppsUi();
        refreshFunOverlay();
        refreshWinterOverlay();
        updateModeTiles();
    }

    @Override protected void onPause() {
        if (funOverlay != null) funOverlay.setActive(false);
        if (winterOverlay != null) winterOverlay.setActive(false);
        super.onPause();
    }

    @Override protected void onDestroy() {
        turnOffMainTorch();
        Shizuku.removeBinderReceivedListener(recvL);
        Shizuku.removeBinderDeadListener(deadL);
        Shizuku.removeRequestPermissionResultListener(permL);
        super.onDestroy();
    }
}
