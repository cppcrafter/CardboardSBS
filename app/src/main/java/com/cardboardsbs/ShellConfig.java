package com.cardboardsbs;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.net.Uri;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Загрузчик пользовательских VR/MR-оболочек из .zip (cardboardsbs-shell-v1 и v2 Dual-View):
 * - В ОДНОМ .zip файле могут быть сразу 2 вида интерфейса: "views.standard" (вид 1) и "views.universal" (вид 2),
 *   каждый со своей цветовой палитрой и своими обоями!
 * - При переключении вида (кнопкой ◫ в доке или в Настройках) мгновенно меняются и макет, и цвета, и обои.
 * - Полностью обратно совместим с одно-видовыми shell.json (v1 и v2).
 */
final class ShellConfig {

    private static final String SHELL_DIR = "active_shell";
    private static final long MAX_ENTRY_BYTES = 8L * 1024L * 1024L;

    static final class ViewTheme {
        int roomTop, roomMid, roomBottom;
        int panelBg, panelBorder, accent, accentSecondary;
        int textPrimary, textSecondary, chromeBg, chromeText;
        int dockBg, dockBorder, dockIconBg, dockIconBorder, closeBtn;
        int statusBarBg, statusBarBorder, statusBarText;
        int modalBg, modalBorder, modalBtnBg;
        String wallpaperName = "";
        File wallpaperFile = null;

        ViewTheme copy() {
            ViewTheme t = new ViewTheme();
            t.roomTop = roomTop; t.roomMid = roomMid; t.roomBottom = roomBottom;
            t.panelBg = panelBg; t.panelBorder = panelBorder; t.accent = accent; t.accentSecondary = accentSecondary;
            t.textPrimary = textPrimary; t.textSecondary = textSecondary; t.chromeBg = chromeBg; t.chromeText = chromeText;
            t.dockBg = dockBg; t.dockBorder = dockBorder; t.dockIconBg = dockIconBg; t.dockIconBorder = dockIconBorder; t.closeBtn = closeBtn;
            t.statusBarBg = statusBarBg; t.statusBarBorder = statusBarBorder; t.statusBarText = statusBarText;
            t.modalBg = modalBg; t.modalBorder = modalBorder; t.modalBtnBg = modalBtnBg;
            t.wallpaperName = wallpaperName; t.wallpaperFile = wallpaperFile;
            return t;
        }

        static ViewTheme defaultStandard() {
            ViewTheme t = new ViewTheme();
            t.roomTop = 0xFFE8C098; t.roomMid = 0xFFD8AA84; t.roomBottom = 0xFF251C2C;
            t.panelBg = 0xF0051A19; t.panelBorder = 0xAA26C892; t.accent = 0xFF28DF99; t.accentSecondary = 0xFF38B6FF;
            t.textPrimary = 0xFFF0FFF9; t.textSecondary = 0xFF78C2AC; t.chromeBg = 0xE6221B2B; t.chromeText = 0xFFEAF4F2;
            t.dockBg = 0xEC10181E; t.dockBorder = 0x77355852; t.dockIconBg = 0xFF0A241E; t.dockIconBorder = 0xFF28DF99; t.closeBtn = 0xFFE54B5C;
            t.statusBarBg = 0xEA0C1619; t.statusBarBorder = 0x7726C892; t.statusBarText = 0xFFF0FFF9;
            t.modalBg = 0xF00A1B1D; t.modalBorder = 0x9928DF99; t.modalBtnBg = 0xFF143133;
            return t;
        }

        static ViewTheme defaultUniversal() {
            ViewTheme t = new ViewTheme();
            t.roomTop = 0xFF242830; t.roomMid = 0xFF1A1E26; t.roomBottom = 0xFF0E1015;
            t.panelBg = 0xEE22252C; t.panelBorder = 0x778A95A8; t.accent = 0xFF4CA8FF; t.accentSecondary = 0xFF28DF99;
            t.textPrimary = 0xFFF4F7FB; t.textSecondary = 0xFF9EA8B8; t.chromeBg = 0xEB23262E; t.chromeText = 0xFFF2F5FA;
            t.dockBg = 0xEE22262F; t.dockBorder = 0x668A96AA; t.dockIconBg = 0xFF2D323D; t.dockIconBorder = 0xFF4CA8FF; t.closeBtn = 0xFFE54B5C;
            t.statusBarBg = 0xE81C2028; t.statusBarBorder = 0x558A96AA; t.statusBarText = 0xFFE8F0FA;
            t.modalBg = 0xEE1F232B; t.modalBorder = 0x70A8B4C8; t.modalBtnBg = 0xFF343A46;
            return t;
        }
    }

    String format = "cardboardsbs-shell-v2";
    String name = "Shell";
    String nameEn = "", namePt = "", nameRu = "";
    String author = "";
    String version = "2.1";
    String title = "Apps";
    String titleEn = "", titlePt = "", titleRu = "";
    String subtitle = "{count}";

    int zipUiStyle = -1; // -1 = не задан, 0 = standard, 1 = universal
    int columns = 6;
    int maxWindows = 4;
    boolean killOnClose = true;
    float defaultWindowWidth = 1.46f;
    float defaultWindowDist = 1.65f;

    boolean showSbsApps = true;
    boolean askLaunchMode = true;
    boolean enablePauseMenu = true;
    boolean enableMediaPlayer = true;
    boolean enableSettings = true;

    boolean statusShowTime = true;
    boolean statusShowBattery = true;
    boolean statusShowWifi = true;
    boolean statusShowGamepad = true;

    // Обе темы из одного .zip файла
    ViewTheme standardTheme = ViewTheme.defaultStandard();
    ViewTheme universalTheme = ViewTheme.defaultUniversal();
    boolean hasDualViews = false;

    // Активные поля текущей темы (читаются рендерером)
    int roomTop, roomMid, roomBottom;
    int panelBg, panelBorder, accent, accentSecondary;
    int textPrimary, textSecondary, chromeBg, chromeText;
    int dockBg, dockBorder, dockIconBg, dockIconBorder, closeBtn;
    int statusBarBg, statusBarBorder, statusBarText;
    int modalBg, modalBorder, modalBtnBg;

    String wallpaperName = "";
    File wallpaperFile = null;
    final List<String> pinnedApps = new ArrayList<>();

    static final String[] THEME_NAMES = {
            "ZIP", "Изумруд", "Графит", "Светлая", "Неон", "Океан"
    };

    ShellConfig() {
        applyViewTheme(standardTheme);
    }

    String localizedName() {
        if (T.lang == 1 && !nameEn.isEmpty()) return nameEn;
        if (T.lang == 2 && !namePt.isEmpty()) return namePt;
        if (T.lang == 0 && !nameRu.isEmpty()) return nameRu;
        return name;
    }

    String localizedTitle() {
        if (T.lang == 1 && !titleEn.isEmpty()) return titleEn;
        if (T.lang == 2 && !titlePt.isEmpty()) return titlePt;
        if (T.lang == 0 && !titleRu.isEmpty()) return titleRu;
        return T.t("Приложения");
    }

    static boolean isInstalled(Context ctx) {
        File jf = new File(new File(ctx.getApplicationContext().getFilesDir(), SHELL_DIR), "shell.json");
        return jf.exists() && jf.length() > 2;
    }

    private void applyViewTheme(ViewTheme t) {
        if (t == null) return;
        roomTop = t.roomTop; roomMid = t.roomMid; roomBottom = t.roomBottom;
        panelBg = t.panelBg; panelBorder = t.panelBorder; accent = t.accent; accentSecondary = t.accentSecondary;
        textPrimary = t.textPrimary; textSecondary = t.textSecondary; chromeBg = t.chromeBg; chromeText = t.chromeText;
        dockBg = t.dockBg; dockBorder = t.dockBorder; dockIconBg = t.dockIconBg; dockIconBorder = t.dockIconBorder; closeBtn = t.closeBtn;
        statusBarBg = t.statusBarBg; statusBarBorder = t.statusBarBorder; statusBarText = t.statusBarText;
        modalBg = t.modalBg; modalBorder = t.modalBorder; modalBtnBg = t.modalBtnBg;
        wallpaperName = t.wallpaperName; wallpaperFile = t.wallpaperFile;
    }

    /** Переключает активный вид внутри оболочки (Стандартный <-> Универсальный) вместе с его цветами и обоями из ZIP. */
    void switchView(Context ctx, int uiStyle) {
        Prefs.setShellUiStyle(ctx, uiStyle);
        applyUserOverrides(ctx);
    }

    void applyUserOverrides(Context ctx) {
        int uiStyle = Prefs.shellUiStyle(ctx);
        applyViewTheme(uiStyle == Prefs.SHELL_UI_UNIVERSAL ? universalTheme : standardTheme);
        int colsOv = Prefs.shellColsOverride(ctx);
        if (colsOv >= 4 && colsOv <= 7) columns = colsOv;
        int preset = Prefs.shellThemePreset(ctx);
        if (preset > 0) applyThemePreset(preset);
    }

    void applyThemePreset(int preset) {
        switch (preset) {
            case 1:
                applyViewTheme(ViewTheme.defaultStandard());
                break;
            case 2:
                applyViewTheme(ViewTheme.defaultUniversal());
                break;
            case 3:
                roomTop = 0xFFEAF2FA; roomMid = 0xFFDCE6F2; roomBottom = 0xFFB8C7D9;
                panelBg = 0xE6EEF4FA; panelBorder = 0xBBFFFFFF; accent = 0xFF1B88FF; accentSecondary = 0xFF28DF99;
                textPrimary = 0xFF121A24; textSecondary = 0xFF4E6075;
                chromeBg = 0xE6DCE6F0; chromeText = 0xFF141D28;
                dockBg = 0xEAE6EEF6; dockBorder = 0xAAFFFFFF; dockIconBg = 0xFFD0DCE8; dockIconBorder = 0xFF1B88FF;
                statusBarBg = 0xE6E0E8F2; statusBarBorder = 0xAAFFFFFF; statusBarText = 0xFF121A24;
                modalBg = 0xF0EBF2FA; modalBorder = 0xCCFFFFFF; modalBtnBg = 0xFFD0DCE8;
                wallpaperFile = null; wallpaperName = "";
                break;
            case 4:
                roomTop = 0xFF1C0C2E; roomMid = 0xFF120824; roomBottom = 0xFF090412;
                panelBg = 0xF0120922; panelBorder = 0xBBFF3CAC; accent = 0xFFFF3CAC; accentSecondary = 0xFF66E8FF;
                textPrimary = 0xFFFFF0FA; textSecondary = 0xFF66E8FF;
                chromeBg = 0xEB1B0D33; chromeText = 0xFFFFF0FA;
                dockBg = 0xEE140926; dockBorder = 0x9966E8FF; dockIconBg = 0xFF220E3F; dockIconBorder = 0xFFFF3CAC;
                statusBarBg = 0xEC160A2B; statusBarBorder = 0x8866E8FF; statusBarText = 0xFFFFF0FA;
                modalBg = 0xF0170B2D; modalBorder = 0xAAFF3CAC; modalBtnBg = 0xFF2B134C;
                wallpaperFile = null; wallpaperName = "";
                break;
            case 5:
                roomTop = 0xFF0E2A47; roomMid = 0xFF0A1D33; roomBottom = 0xFF050F1D;
                panelBg = 0xF0081A2E; panelBorder = 0xAA38B6FF; accent = 0xFF38B6FF; accentSecondary = 0xFF28DF99;
                textPrimary = 0xFFEBF7FF; textSecondary = 0xFF7EC8F2;
                chromeBg = 0xEB0E233A; chromeText = 0xFFEBF7FF;
                dockBg = 0xEE091B2E; dockBorder = 0x8838B6FF; dockIconBg = 0xFF102A45; dockIconBorder = 0xFF38B6FF;
                statusBarBg = 0xEC081828; statusBarBorder = 0x7738B6FF; statusBarText = 0xFFEBF7FF;
                modalBg = 0xF00B2038; modalBorder = 0x9938B6FF; modalBtnBg = 0xFF143354;
                wallpaperFile = null; wallpaperName = "";
                break;
            default:
                break;
        }
    }

    static ShellConfig loadActive(Context ctx) {
        File dir = new File(ctx.getApplicationContext().getFilesDir(), SHELL_DIR);
        File jf = new File(dir, "shell.json");
        if (!jf.exists() || jf.length() <= 2) return null;
        try {
            String raw = readTextFile(jf);
            if (raw == null || raw.trim().isEmpty()) return null;
            ShellConfig c = new ShellConfig();
            applyJson(c, new JSONObject(raw), dir);
            c.applyUserOverrides(ctx);
            return c;
        } catch (Throwable ignored) {
            return null;
        }
    }

    static String installFromZipUri(Context ctx, Uri uri) throws Exception {
        Context app = ctx.getApplicationContext();
        File tmpDir = new File(app.getFilesDir(), SHELL_DIR + "_tmp");
        deleteRec(tmpDir);
        tmpDir.mkdirs();

        boolean foundJson = false;
        try (InputStream rawIn = app.getContentResolver().openInputStream(uri)) {
            if (rawIn == null) throw new IllegalArgumentException("Cannot open file");
            try (ZipInputStream zis = new ZipInputStream(rawIn)) {
                ZipEntry ze;
                byte[] buf = new byte[16384];
                while ((ze = zis.getNextEntry()) != null) {
                    if (ze.isDirectory()) { zis.closeEntry(); continue; }
                    String entryName = ze.getName().replace('\\', '/');
                    int slash = entryName.lastIndexOf('/');
                    String base = slash >= 0 ? entryName.substring(slash + 1) : entryName;
                    if (base.isEmpty() || base.contains("..") || base.startsWith(".")) { zis.closeEntry(); continue; }
                    String low = base.toLowerCase(Locale.US);
                    if (!low.equals("shell.json") && !low.endsWith(".jpg") && !low.endsWith(".jpeg") && !low.endsWith(".png")) {
                        zis.closeEntry(); continue;
                    }
                    File out = new File(tmpDir, base);
                    long written = 0L;
                    try (FileOutputStream fos = new FileOutputStream(out)) {
                        int n;
                        while ((n = zis.read(buf)) > 0) {
                            written += n;
                            if (written > MAX_ENTRY_BYTES) {
                                throw new IllegalArgumentException("File inside ZIP too large (>8 MB): " + base);
                            }
                            fos.write(buf, 0, n);
                        }
                    }
                    if (low.equals("shell.json")) foundJson = true;
                    zis.closeEntry();
                }
            }
        }

        if (!foundJson) {
            deleteRec(tmpDir);
            throw new IllegalArgumentException("shell.json not found inside ZIP");
        }

        ShellConfig test = new ShellConfig();
        applyJson(test, new JSONObject(readTextFile(new File(tmpDir, "shell.json"))), tmpDir);

        File activeDir = new File(app.getFilesDir(), SHELL_DIR);
        deleteRec(activeDir);
        if (!tmpDir.renameTo(activeDir)) {
            copyDir(tmpDir, activeDir);
            deleteRec(tmpDir);
        }

        Prefs.setShellThemePreset(app, 0);
        Prefs.setShellColsOverride(app, 0);
        if (test.zipUiStyle == Prefs.SHELL_UI_STANDARD || test.zipUiStyle == Prefs.SHELL_UI_UNIVERSAL) {
            Prefs.setShellUiStyle(app, test.zipUiStyle);
        }
        Prefs.puts(app, "shell_name", test.localizedName());
        return test.localizedName();
    }

    static void uninstall(Context ctx) {
        Context app = ctx.getApplicationContext();
        deleteRec(new File(app.getFilesDir(), SHELL_DIR));
        Prefs.puts(app, "shell_name", "");
        Prefs.setShellThemePreset(app, 0);
        Prefs.setShellColsOverride(app, 0);
    }

    String currentWallpaperKey() {
        return (wallpaperFile != null && wallpaperFile.exists()) ? wallpaperFile.getAbsolutePath() : "";
    }

    Bitmap loadWallpaperBitmap() {
        if (wallpaperFile == null || !wallpaperFile.exists()) return null;
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeFile(wallpaperFile.getAbsolutePath(), opts);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void parseColorsInto(ViewTheme t, JSONObject col) {
        if (col == null) return;
        t.roomTop = parseColor(col.optString("roomTop", ""), t.roomTop);
        t.roomMid = parseColor(col.optString("roomMid", ""), t.roomMid);
        t.roomBottom = parseColor(col.optString("roomBottom", ""), t.roomBottom);
        t.panelBg = parseColor(col.optString("panelBg", ""), t.panelBg);
        t.panelBorder = parseColor(col.optString("panelBorder", ""), t.panelBorder);
        t.accent = parseColor(col.optString("accent", ""), t.accent);
        t.accentSecondary = parseColor(col.optString("accentSecondary", ""), t.accentSecondary);
        t.textPrimary = parseColor(col.optString("textPrimary", ""), t.textPrimary);
        t.textSecondary = parseColor(col.optString("textSecondary", ""), t.textSecondary);
        t.chromeBg = parseColor(col.optString("chromeBg", ""), t.chromeBg);
        t.chromeText = parseColor(col.optString("chromeText", ""), t.chromeText);
        t.dockBg = parseColor(col.optString("dockBg", ""), t.dockBg);
        t.dockBorder = parseColor(col.optString("dockBorder", ""), t.dockBorder);
        t.dockIconBg = parseColor(col.optString("dockIconBg", ""), t.dockIconBg);
        t.dockIconBorder = parseColor(col.optString("dockIconBorder", ""), t.dockIconBorder);
        t.closeBtn = parseColor(col.optString("closeBtn", ""), t.closeBtn);
        t.statusBarBg = parseColor(col.optString("statusBarBg", ""), t.dockBg);
        t.statusBarBorder = parseColor(col.optString("statusBarBorder", ""), t.dockBorder);
        t.statusBarText = parseColor(col.optString("statusBarText", ""), t.textPrimary);
        t.modalBg = parseColor(col.optString("modalBg", ""), t.panelBg);
        t.modalBorder = parseColor(col.optString("modalBorder", ""), t.panelBorder);
        t.modalBtnBg = parseColor(col.optString("modalBtnBg", ""), t.dockIconBg);
    }

    private static void resolveWallpaperInto(ViewTheme t, String wpName, File dir, String fallbackName) {
        if (wpName != null && !wpName.isEmpty() && !wpName.contains("..")) {
            File wf = new File(dir, wpName);
            if (wf.exists()) { t.wallpaperName = wpName; t.wallpaperFile = wf; return; }
        }
        if (fallbackName != null && !fallbackName.isEmpty()) {
            File f = new File(dir, fallbackName);
            if (f.exists()) { t.wallpaperName = fallbackName; t.wallpaperFile = f; return; }
        }
        File defJpg = new File(dir, "wallpaper.jpg");
        File defPng = new File(dir, "wallpaper.png");
        if (defJpg.exists()) { t.wallpaperName = "wallpaper.jpg"; t.wallpaperFile = defJpg; }
        else if (defPng.exists()) { t.wallpaperName = "wallpaper.png"; t.wallpaperFile = defPng; }
    }

    private static void applyJson(ShellConfig c, JSONObject o, File dir) {
        c.format = o.optString("format", c.format);
        c.name = o.optString("name", c.name);
        c.author = o.optString("author", c.author);
        c.version = o.optString("version", c.version);
        c.title = o.optString("title", c.title);
        c.subtitle = o.optString("subtitle", c.subtitle);

        JSONObject i18n = o.optJSONObject("i18n");
        if (i18n != null) {
            JSONObject en = i18n.optJSONObject("en");
            if (en != null) { c.nameEn = en.optString("name", ""); c.titleEn = en.optString("title", ""); }
            JSONObject pt = i18n.optJSONObject("pt");
            if (pt != null) { c.namePt = pt.optString("name", ""); c.titlePt = pt.optString("title", ""); }
            JSONObject ru = i18n.optJSONObject("ru");
            if (ru != null) { c.nameRu = ru.optString("name", ""); c.titleRu = ru.optString("title", ""); }
        }

        String uiStr = o.optString("defaultView", o.optString("uiStyle", "")).trim().toLowerCase(Locale.US);
        if ("universal".equals(uiStr)) c.zipUiStyle = Prefs.SHELL_UI_UNIVERSAL;
        else if ("standard".equals(uiStr)) c.zipUiStyle = Prefs.SHELL_UI_STANDARD;

        c.columns = Math.max(4, Math.min(8, o.optInt("columns", c.columns)));
        c.maxWindows = Math.max(1, Math.min(4, o.optInt("maxWindows", c.maxWindows)));
        c.killOnClose = o.optBoolean("killOnClose", c.killOnClose);
        c.defaultWindowWidth = (float) Math.max(0.85, Math.min(2.4, o.optDouble("defaultWindowWidth", c.defaultWindowWidth)));
        c.defaultWindowDist = (float) Math.max(0.95, Math.min(2.6, o.optDouble("defaultWindowDist", c.defaultWindowDist)));

        JSONObject feat = o.optJSONObject("features");
        if (feat != null) {
            c.showSbsApps = feat.optBoolean("showSbsApps", c.showSbsApps);
            c.askLaunchMode = feat.optBoolean("askLaunchMode", c.askLaunchMode);
            c.enablePauseMenu = feat.optBoolean("pauseMenu", c.enablePauseMenu);
            c.enableMediaPlayer = feat.optBoolean("mediaPlayer", c.enableMediaPlayer);
            c.enableSettings = feat.optBoolean("settingsPanel", c.enableSettings);
        }

        JSONObject sb = o.optJSONObject("statusBar");
        if (sb != null) {
            c.statusShowTime = sb.optBoolean("showTime", c.statusShowTime);
            c.statusShowBattery = sb.optBoolean("showBattery", c.statusShowBattery);
            c.statusShowWifi = sb.optBoolean("showWifi", c.statusShowWifi);
            c.statusShowGamepad = sb.optBoolean("showGamepad", c.statusShowGamepad);
        }

        // Базовые корневые цвета (для совместимости с v1 и как база для обоих видов)
        ViewTheme baseTheme = ViewTheme.defaultStandard();
        JSONObject rootCol = o.optJSONObject("colors");
        if (rootCol != null) {
            parseColorsInto(baseTheme, rootCol);
            resolveWallpaperInto(baseTheme, o.optString("wallpaper", ""), dir, null);
            c.standardTheme = baseTheme.copy();
            c.universalTheme = baseTheme.copy();
        } else {
            c.standardTheme = ViewTheme.defaultStandard();
            c.universalTheme = ViewTheme.defaultUniversal();
            resolveWallpaperInto(c.standardTheme, o.optString("wallpaper", ""), dir, "wallpaper_standard.jpg");
            resolveWallpaperInto(c.universalTheme, o.optString("wallpaper", ""), dir, "wallpaper_universal.jpg");
        }

        // Индивидуальные настройки для обоих видов внутри ОДНОГО .zip ("views": { "standard": {...}, "universal": {...} })
        JSONObject views = o.optJSONObject("views");
        if (views != null) {
            JSONObject vStd = views.optJSONObject("standard");
            if (vStd != null) {
                parseColorsInto(c.standardTheme, vStd.optJSONObject("colors"));
                resolveWallpaperInto(c.standardTheme, vStd.optString("wallpaper", ""), dir, "wallpaper_standard.jpg");
            }
            JSONObject vUni = views.optJSONObject("universal");
            if (vUni != null) {
                if (rootCol == null) c.universalTheme = ViewTheme.defaultUniversal();
                parseColorsInto(c.universalTheme, vUni.optJSONObject("colors"));
                resolveWallpaperInto(c.universalTheme, vUni.optString("wallpaper", ""), dir, "wallpaper_universal.jpg");
            }
            c.hasDualViews = (vStd != null && vUni != null);
        }

        c.applyViewTheme(c.zipUiStyle == Prefs.SHELL_UI_UNIVERSAL ? c.universalTheme : c.standardTheme);

        JSONArray pin = o.optJSONArray("pinnedApps");
        if (pin != null) {
            c.pinnedApps.clear();
            for (int i = 0; i < pin.length() && i < 6; i++) {
                String p = pin.optString(i, "").trim();
                if (!p.isEmpty()) c.pinnedApps.add(p);
            }
        }
    }

    private static int parseColor(String s, int def) {
        if (s == null || s.isEmpty()) return def;
        try { return Color.parseColor(s.trim()); } catch (Throwable ignored) { return def; }
    }

    private static String readTextFile(File f) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) > 0) bo.write(buf, 0, n);
        }
        return new String(bo.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRec(k);
        }
        try { f.delete(); } catch (Throwable ignored) { }
    }

    private static void copyDir(File src, File dst) throws Exception {
        dst.mkdirs();
        File[] kids = src.listFiles();
        if (kids == null) return;
        byte[] buf = new byte[16384];
        for (File k : kids) {
            if (!k.isFile()) continue;
            try (FileInputStream in = new FileInputStream(k);
                 FileOutputStream out = new FileOutputStream(new File(dst, k.getName()))) {
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
        }
    }
}
