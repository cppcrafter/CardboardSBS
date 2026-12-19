package com.cardboardsbs;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.json.JSONObject;

/**
 * Установщик и менеджер VR/MR-приложений формата .sbs (ZIP-архив с manifest.json):
 * - Поддерживаемые движки: "lua" (нативный Lua 5.2 + OpenGL ES 2.0 / 2D-окно),
 *   "godot" (WebGL/HTML5 экспорт Godot 4/3), "unity" (WebGL экспорт Unity), "web" (HTML5/WebGL).
 * - Поддерживаемые режимы: "window" (плавающее 3D-окно), "vr" (полное 3D VR), "mr" (3D MR поверх камеры).
 */
final class SbsPackage {

    static final String APPS_DIR = "sbs_apps";
    static final String ENGINE_LUA = "lua";
    static final String ENGINE_GODOT = "godot";
    static final String ENGINE_UNITY = "unity";
    static final String ENGINE_WEB = "web";

    static final String MODE_WINDOW = "window";
    static final String MODE_VR = "vr";
    static final String MODE_MR = "mr";

    private static final long MAX_SINGLE_FILE = 64L * 1024L * 1024L;
    private static final long MAX_TOTAL_BYTES = 140L * 1024L * 1024L;

    String id = "";
    String name = "SBS App";
    String version = "1.0";
    String author = "";
    String description = "";
    String engine = ENGINE_LUA;
    String mode = MODE_WINDOW;
    String entry = "main.lua";
    int width = 960;
    int height = 640;
    float winWidth = 1.45f;
    float winDist = 1.60f;
    boolean transparent = false;
    String iconPath = "";
    File dir;

    boolean isLua() { return ENGINE_LUA.equals(engine); }
    boolean isWebBased() { return !isLua(); }
    boolean isMrMode() { return MODE_MR.equals(mode); }
    boolean isWindowMode() { return MODE_WINDOW.equals(mode); }

    String engineLabel() {
        if (ENGINE_LUA.equals(engine)) return "Lua";
        if (ENGINE_GODOT.equals(engine)) return "Godot";
        if (ENGINE_UNITY.equals(engine)) return "Unity";
        return "Web";
    }

    String modeLabel() {
        if (MODE_MR.equals(mode)) return "MR";
        if (MODE_VR.equals(mode)) return "VR";
        return T.t("Окно");
    }

    File entryFile() {
        return new File(dir, entry);
    }

    Bitmap loadIconBitmap() {
        if (iconPath == null || iconPath.isEmpty() || dir == null) return null;
        File f = new File(dir, iconPath);
        if (!f.exists()) return null;
        try { return BitmapFactory.decodeFile(f.getAbsolutePath()); }
        catch (Throwable ignored) { return null; }
    }

    static File rootDir(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), APPS_DIR);
    }

    static List<SbsPackage> listInstalled(Context ctx) {
        List<SbsPackage> out = new ArrayList<>();
        File root = rootDir(ctx);
        if (!root.exists() || !root.isDirectory()) return out;
        File[] kids = root.listFiles();
        if (kids == null) return out;
        for (File d : kids) {
            if (!d.isDirectory()) continue;
            SbsPackage p = loadFromDir(d);
            if (p != null) out.add(p);
        }
        Collections.sort(out, Comparator.comparing(a -> a.name.toLowerCase(Locale.ROOT)));
        return out;
    }

    static SbsPackage findById(Context ctx, String id) {
        if (id == null || id.isEmpty()) return null;
        String safe = sanitizeId(id);
        File d = new File(rootDir(ctx), safe);
        return d.isDirectory() ? loadFromDir(d) : null;
    }

    static SbsPackage loadFromDir(File dir) {
        File mf = new File(dir, "manifest.json");
        if (!mf.exists() || mf.length() < 4) return null;
        try {
            String raw = readTextFile(mf);
            JSONObject o = new JSONObject(raw);
            SbsPackage p = new SbsPackage();
            p.dir = dir;
            p.name = o.optString("name", dir.getName()).trim();
            if (p.name.isEmpty()) p.name = dir.getName();
            p.id = sanitizeId(o.optString("id", p.name));
            p.version = o.optString("version", "1.0");
            p.author = o.optString("author", "");
            p.description = o.optString("description", "");

            String eng = o.optString("engine", ENGINE_LUA).trim().toLowerCase(Locale.ROOT);
            if (ENGINE_GODOT.equals(eng) || ENGINE_UNITY.equals(eng) || ENGINE_WEB.equals(eng)) {
                p.engine = eng;
            } else {
                p.engine = ENGINE_LUA;
            }

            String md = o.optString("mode", MODE_WINDOW).trim().toLowerCase(Locale.ROOT);
            if (MODE_VR.equals(md) || MODE_MR.equals(md) || MODE_WINDOW.equals(md)) {
                p.mode = md;
            } else {
                p.mode = MODE_WINDOW;
            }

            String defEntry = p.isLua() ? "main.lua" : "index.html";
            p.entry = cleanRelPath(o.optString("entry", defEntry));
            if (p.entry.isEmpty()) p.entry = defEntry;

            p.width = Math.max(320, Math.min(1920, o.optInt("width", 960)));
            p.height = Math.max(240, Math.min(1280, o.optInt("height", 640)));
            p.winWidth = (float) Math.max(0.65, Math.min(2.6, o.optDouble("winWidth", 1.45)));
            p.winDist = (float) Math.max(0.65, Math.min(2.8, o.optDouble("winDist", 1.60)));
            p.transparent = o.optBoolean("transparent", p.isMrMode());
            p.iconPath = cleanRelPath(o.optString("icon", ""));

            if (!p.entryFile().exists()) return null;
            return p;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Устанавливает .sbs (или .zip) приложение в библиотеку CardboardSBS. */
    static SbsPackage installFromUri(Context ctx, Uri uri) throws Exception {
        Context app = ctx.getApplicationContext();
        File root = rootDir(app);
        root.mkdirs();
        File tmpDir = new File(app.getCacheDir(), "sbs_install_" + System.currentTimeMillis());
        deleteRec(tmpDir);
        tmpDir.mkdirs();

        long totalBytes = 0L;
        int fileCount = 0;
        String baseCanon = tmpDir.getCanonicalPath() + File.separator;

        try (InputStream rawIn = app.getContentResolver().openInputStream(uri)) {
            if (rawIn == null) throw new IllegalArgumentException("Не удалось открыть .sbs файл");
            try (ZipInputStream zis = new ZipInputStream(rawIn)) {
                ZipEntry ze;
                byte[] buf = new byte[32768];
                while ((ze = zis.getNextEntry()) != null) {
                    if (ze.isDirectory()) { zis.closeEntry(); continue; }
                    String rel = cleanRelPath(ze.getName());
                    if (rel.isEmpty() || rel.startsWith("__MACOSX/")) {
                        zis.closeEntry();
                        continue;
                    }
                    File out = new File(tmpDir, rel);
                    if (!out.getCanonicalPath().startsWith(baseCanon)) {
                        throw new SecurityException("Недопустимый путь в архиве: " + rel);
                    }
                    File parent = out.getParentFile();
                    if (parent != null) parent.mkdirs();
                    long written = 0L;
                    try (FileOutputStream fos = new FileOutputStream(out)) {
                        int n;
                        while ((n = zis.read(buf)) > 0) {
                            written += n;
                            totalBytes += n;
                            if (written > MAX_SINGLE_FILE || totalBytes > MAX_TOTAL_BYTES) {
                                throw new IllegalArgumentException("Архив .sbs превышает лимит размера");
                            }
                            fos.write(buf, 0, n);
                        }
                    }
                    fileCount++;
                    zis.closeEntry();
                }
            }
        } catch (Exception ex) {
            deleteRec(tmpDir);
            throw ex;
        }

        // Если все файлы лежат внутри одной корневой папки (например MyApp/manifest.json) — поднимаем на уровень выше
        File contentDir = tmpDir;
        if (!new File(contentDir, "manifest.json").exists()) {
            File[] kids = contentDir.listFiles();
            if (kids != null && kids.length == 1 && kids[0].isDirectory()
                    && new File(kids[0], "manifest.json").exists()) {
                contentDir = kids[0];
            }
        }

        File mf = new File(contentDir, "manifest.json");
        if (!mf.exists()) {
            deleteRec(tmpDir);
            throw new IllegalArgumentException("Внутри .sbs нет файла manifest.json");
        }

        SbsPackage parsed = loadFromDir(contentDir);
        if (parsed == null) {
            deleteRec(tmpDir);
            throw new IllegalArgumentException("Ошибка в manifest.json или отсутствует точка входа (entry)");
        }

        File dstDir = new File(root, parsed.id);
        deleteRec(dstDir);
        if (!contentDir.renameTo(dstDir)) {
            copyDirRec(contentDir, dstDir);
        }
        deleteRec(tmpDir);
        SbsPackage installed = loadFromDir(dstDir);
        if (installed == null) throw new IllegalStateException("Не удалось прочитать установленный пакет");
        return installed;
    }

    static void uninstall(Context ctx, String id) {
        if (id == null || id.isEmpty()) return;
        String safe = sanitizeId(id);
        deleteRec(new File(rootDir(ctx), safe));
        ctx.getApplicationContext().getSharedPreferences("sbs_data_" + safe, Context.MODE_PRIVATE)
                .edit().clear().apply();
    }

    static String sanitizeId(String raw) {
        String s = raw == null ? "" : raw.trim().replaceAll("[^A-Za-z0-9._-]", "_");
        while (s.startsWith(".")) s = s.substring(1);
        if (s.isEmpty()) s = "app_" + System.currentTimeMillis();
        if (s.length() > 64) s = s.substring(0, 64);
        return s;
    }

    static String cleanRelPath(String raw) {
        if (raw == null) return "";
        String s = raw.replace('\\', '/').trim();
        while (s.startsWith("/")) s = s.substring(1);
        if (s.contains("..")) return "";
        return s;
    }

    static String readTextFile(File f) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[16384];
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

    private static void copyDirRec(File src, File dst) throws Exception {
        dst.mkdirs();
        File[] kids = src.listFiles();
        if (kids == null) return;
        byte[] buf = new byte[32768];
        for (File k : kids) {
            File target = new File(dst, k.getName());
            if (k.isDirectory()) {
                copyDirRec(k, target);
            } else {
                try (FileInputStream in = new FileInputStream(k);
                     FileOutputStream out = new FileOutputStream(target)) {
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
            }
        }
    }
}
