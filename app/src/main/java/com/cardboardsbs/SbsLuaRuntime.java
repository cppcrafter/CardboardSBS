package com.cardboardsbs;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.SystemClock;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.luaj.vm2.Globals;
import org.luaj.vm2.LoadState;
import org.luaj.vm2.LuaTable;
import org.luaj.vm2.LuaValue;
import org.luaj.vm2.Varargs;
import org.luaj.vm2.compiler.LuaC;
import org.luaj.vm2.lib.Bit32Lib;
import org.luaj.vm2.lib.CoroutineLib;
import org.luaj.vm2.lib.OneArgFunction;
import org.luaj.vm2.lib.PackageLib;
import org.luaj.vm2.lib.ResourceFinder;
import org.luaj.vm2.lib.StringLib;
import org.luaj.vm2.lib.TableLib;
import org.luaj.vm2.lib.TwoArgFunction;
import org.luaj.vm2.lib.VarArgFunction;
import org.luaj.vm2.lib.ZeroArgFunction;
import org.luaj.vm2.lib.jse.JseBaseLib;
import org.luaj.vm2.lib.jse.JseMathLib;

/**
 * Нативный движок Lua 5.2 (LuaJ) для .sbs приложений CardboardSBS:
 * - Безопасная песочница без доступа к ОС и файлам вне папки .sbs приложения.
 * - API 2D-окна (gfx.*): clear, rect, rect_stroke, circle, line, text, image, width, height.
 * - API 3D VR/MR (gfx3d.*): sky, box, sphere, plane, line, hud.
 * - API датчиков и управления (sbs.*): head (6DOF), ray, ray_hit_sphere, ray_hit_box, hand,
 *   controller (Gear VR / Joy-Con), is_mr/set_mr, save/load, toast, vibrate, time, exit.
 */
final class SbsLuaRuntime {

    interface Host {
        boolean isMr();
        void setMr(boolean mr);
        void onToast(String msg);
        void onVibrate(int ms);
        void onExit();
    }

    static final int CMD_BOX = 1;
    static final int CMD_SPHERE = 2;
    static final int CMD_PLANE = 3;
    static final int CMD_LINE = 4;

    static final class DrawCmd3D {
        int type;
        float x, y, z;
        float sx, sy, sz;
        float rx, ry, rz; // для LINE: x2, y2, z2
        float r, g, b, a;
        float width;
    }

    /** Снимок всех датчиков и контроллеров, обновляемый каждый кадр перед on_update / on_draw3d. */
    static final class InputState {
        float headX, headY, headZ;
        float headYaw, headPitch, headRoll;

        float rayOx, rayOy, rayOz;
        float rayDx, rayDy, rayDz = -1f;
        boolean rayPressed, rayJustPressed;
        String raySource = "gaze";

        final boolean[] handVis = new boolean[2];
        final float[] handX = new float[2];
        final float[] handY = new float[2];
        final boolean[] handPinch = new boolean[2];
        final float[] handPalm = new float[2];

        boolean ctrlConnected;
        float ctrlYaw, ctrlPitch, ctrlRoll;
        boolean ctrlTrigger, ctrlTouchClick, ctrlTouching;
        float ctrlTx, ctrlTy;
        boolean ctrlBack, ctrlHome, ctrlVolUp, ctrlVolDn;
    }

    private final Context ctx;
    private final SbsPackage pkg;
    private final Host host;
    private final SharedPreferences prefs;

    private Globals globals;
    private LuaValue fnInit, fnUpdate, fnDraw, fnDraw3d, fnTouch, fnKey;

    private final Object lock = new Object();
    final InputState input = new InputState();

    // 2D Canvas для mode="window"
    private Bitmap canvasBmp;
    private Canvas canvas;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint imgPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final RectF tmpRect = new RectF();
    private final Map<String, Bitmap> imgCache = new HashMap<>();

    // 3D draw list для mode="vr" / "mr" (пул без аллокаций на 60 FPS)
    private static final int MAX_3D_CMDS = 384;
    final DrawCmd3D[] cmds3d = new DrawCmd3D[MAX_3D_CMDS];
    int cmd3dCount = 0;
    float skyR = 0.06f, skyG = 0.09f, skyB = 0.14f;
    String hudText = "";
    int hudColor = 0xFFFFFFFF;

    private long startMs;
    private volatile String lastError = "";
    private volatile boolean loaded = false;

    SbsLuaRuntime(Context ctx, SbsPackage pkg, Host host) {
        this.ctx = ctx.getApplicationContext();
        this.pkg = pkg;
        this.host = host;
        this.prefs = this.ctx.getSharedPreferences("sbs_data_" + pkg.id, Context.MODE_PRIVATE);
        this.startMs = SystemClock.uptimeMillis();
        for (int i = 0; i < MAX_3D_CMDS; i++) cmds3d[i] = new DrawCmd3D();

        canvasBmp = Bitmap.createBitmap(pkg.width, pkg.height, Bitmap.Config.ARGB_8888);
        canvas = new Canvas(canvasBmp);
        paint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
    }

    boolean isLoaded() { return loaded; }
    String getLastError() { return lastError; }
    Bitmap getCanvasBitmap() { return canvasBmp; }
    int getWidth() { return pkg.width; }
    int getHeight() { return pkg.height; }

    void loadAndInit() {
        synchronized (lock) {
            try {
                globals = new Globals();
                globals.load(new JseBaseLib());
                globals.load(new PackageLib());
                globals.load(new Bit32Lib());
                globals.load(new TableLib());
                globals.load(new StringLib());
                globals.load(new CoroutineLib());
                globals.load(new JseMathLib());
                LoadState.install(globals);
                LuaC.install(globals);

                // Безопасный поиск require/dofile строго внутри папки .sbs
                final String baseCanon = pkg.dir.getCanonicalPath() + File.separator;
                globals.finder = new ResourceFinder() {
                    @Override public InputStream findResource(String filename) {
                        try {
                            String rel = SbsPackage.cleanRelPath(filename);
                            if (rel.isEmpty()) return null;
                            File f = new File(pkg.dir, rel);
                            if (!f.exists() && !rel.endsWith(".lua")) f = new File(pkg.dir, rel + ".lua");
                            if (!f.exists() || !f.getCanonicalPath().startsWith(baseCanon)) return null;
                            return new FileInputStream(f);
                        } catch (Throwable ignored) {
                            return null;
                        }
                    }
                };

                registerApis();

                String script = SbsPackage.readTextFile(pkg.entryFile());
                LuaValue chunk = globals.load(script, pkg.entry);
                chunk.call();

                fnInit = globals.get("on_init");
                fnUpdate = globals.get("on_update");
                fnDraw = globals.get("on_draw");
                fnDraw3d = globals.get("on_draw3d");
                fnTouch = globals.get("on_touch");
                fnKey = globals.get("on_key");

                if (fnInit.isfunction()) fnInit.call();
                loaded = true;
                lastError = "";
            } catch (Throwable t) {
                loaded = false;
                lastError = formatLuaErr(t);
                renderErrorToCanvas(lastError);
            }
        }
    }

    void stepFrame(float dt) {
        synchronized (lock) {
            if (!loaded) return;
            try {
                if (fnUpdate.isfunction()) {
                    fnUpdate.call(LuaValue.valueOf(dt));
                }
                if (pkg.isWindowMode()) {
                    if (fnDraw.isfunction()) {
                        fnDraw.call();
                    }
                } else {
                    cmd3dCount = 0;
                    if (fnDraw3d.isfunction()) {
                        fnDraw3d.call();
                    }
                }
            } catch (Throwable t) {
                lastError = formatLuaErr(t);
                loaded = false;
                renderErrorToCanvas(lastError);
            }
        }
    }

    void dispatchTouch(String action, float px, float py) {
        synchronized (lock) {
            if (!loaded || !fnTouch.isfunction()) return;
            try {
                fnTouch.call(LuaValue.valueOf(action), LuaValue.valueOf(px), LuaValue.valueOf(py));
            } catch (Throwable t) {
                lastError = formatLuaErr(t);
                loaded = false;
                renderErrorToCanvas(lastError);
            }
        }
    }

    void dispatchKey(int keyCode, boolean down) {
        synchronized (lock) {
            if (!loaded || !fnKey.isfunction()) return;
            try {
                fnKey.call(LuaValue.valueOf(keyCode), LuaValue.valueOf(down));
            } catch (Throwable t) {
                lastError = formatLuaErr(t);
                loaded = false;
            }
        }
    }

    private void registerApis() {
        // ---- 1. gfx (2D Canvas API) ----
        LuaTable gfx = new LuaTable();
        gfx.set("width", new ZeroArgFunction() {
            @Override public LuaValue call() { return LuaValue.valueOf(pkg.width); }
        });
        gfx.set("height", new ZeroArgFunction() {
            @Override public LuaValue call() { return LuaValue.valueOf(pkg.height); }
        });
        gfx.set("clear", new OneArgFunction() {
            @Override public LuaValue call(LuaValue col) {
                canvas.drawColor(parseColorVal(col, 0xFF0A141E));
                return LuaValue.NIL;
            }
        });
        gfx.set("rect", new VarArgFunction() {
            @Override public Varargs invoke(Varargs a) {
                float x = (float) a.checkdouble(1), y = (float) a.checkdouble(2);
                float w = (float) a.checkdouble(3), h = (float) a.checkdouble(4);
                int c = parseColorVal(a.arg(5), Color.WHITE);
                float r = a.narg() >= 6 ? (float) a.optdouble(6, 0.0) : 0f;
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(c);
                tmpRect.set(x, y, x + w, y + h);
                if (r > 0.5f) canvas.drawRoundRect(tmpRect, r, r, paint);
                else canvas.drawRect(tmpRect, paint);
                return LuaValue.NIL;
            }
        });
        gfx.set("rect_stroke", new VarArgFunction() {
            @Override public Varargs invoke(Varargs a) {
                float x = (float) a.checkdouble(1), y = (float) a.checkdouble(2);
                float w = (float) a.checkdouble(3), h = (float) a.checkdouble(4);
                int c = parseColorVal(a.arg(5), Color.WHITE);
                float sw = (float) a.optdouble(6, 3.0);
                float r = (float) a.optdouble(7, 0.0);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(sw);
                paint.setColor(c);
                tmpRect.set(x, y, x + w, y + h);
                if (r > 0.5f) canvas.drawRoundRect(tmpRect, r, r, paint);
                else canvas.drawRect(tmpRect, paint);
                return LuaValue.NIL;
            }
        });
        gfx.set("circle", new VarArgFunction() {
            @Override public Varargs invoke(Varargs a) {
                float x = (float) a.checkdouble(1), y = (float) a.checkdouble(2);
                float r = (float) a.checkdouble(3);
                int c = parseColorVal(a.arg(4), Color.WHITE);
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(c);
                canvas.drawCircle(x, y, r, paint);
                return LuaValue.NIL;
            }
        });
        gfx.set("line", new VarArgFunction() {
            @Override public Varargs invoke(Varargs a) {
                float x1 = (float) a.checkdouble(1), y1 = (float) a.checkdouble(2);
                float x2 = (float) a.checkdouble(3), y2 = (float) a.checkdouble(4);
                int c = parseColorVal(a.arg(5), Color.WHITE);
                float sw = (float) a.optdouble(6, 3.0);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setStrokeWidth(sw);
                paint.setColor(c);
                canvas.drawLine(x1, y1, x2, y2, paint);
                return LuaValue.NIL;
            }
        });
        gfx.set("text", new VarArgFunction() {
            @Override public Varargs invoke(Varargs a) {
                String txt = a.checkjstring(1);
                float x = (float) a.checkdouble(2), y = (float) a.checkdouble(3);
                float sz = (float) a.optdouble(4, 28.0);
                int c = parseColorVal(a.arg(5), Color.WHITE);
                String al = a.optjstring(6, "left");
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(c);
                paint.setTextSize(sz);
                if ("center".equalsIgnoreCase(al)) paint.setTextAlign(Paint.Align.CENTER);
                else if ("right".equalsIgnoreCase(al)) paint.setTextAlign(Paint.Align.RIGHT);
                else paint.setTextAlign(Paint.Align.LEFT);
                canvas.drawText(txt, x, y, paint);
                return LuaValue.NIL;
            }
        });
        gfx.set("image", new VarArgFunction() {
            @Override public Varargs invoke(Varargs a) {
                String rel = SbsPackage.cleanRelPath(a.checkjstring(1));
                float x = (float) a.checkdouble(2), y = (float) a.checkdouble(3);
                float w = (float) a.checkdouble(4), h = (float) a.checkdouble(5);
                Bitmap bmp = loadCachedImage(rel);
                if (bmp != null && !bmp.isRecycled()) {
                    tmpRect.set(x, y, x + w, y + h);
                    canvas.drawBitmap(bmp, null, tmpRect, imgPaint);
                }
                return LuaValue.NIL;
            }
        });
        globals.set("gfx", gfx);

        // ---- 2. gfx3d (3D VR / MR OpenGL ES 2.0 API) ----
        LuaTable gfx3d = new LuaTable();
        gfx3d.set("sky", new VarArgFunction() {
            @Override public Varargs invoke(Varargs a) {
                if (a.narg() == 1) {
                    int c = parseColorVal(a.arg(1), 0xFF0E1622);
                    skyR = Color.red(c) / 255f; skyG = Color.green(c) / 255f; skyB = Color.blue(c) / 255f;
                } else {
                    skyR = (float) a.optdouble(1, 0.06);
                    skyG = (float) a.optdouble(2, 0.09);
                    skyB = (float) a.optdouble(3, 0.14);
                }
                return LuaValue.NIL;
            }
        });
        gfx3d.set("box", new VarArgFunction() {
            @Override public Varargs invoke(Varargs a) {
                DrawCmd3D c = allocCmd(CMD_BOX);
                if (c == null) return LuaValue.NIL;
                c.x = (float) a.checkdouble(1); c.y = (float) a.checkdouble(2); c.z = (float) a.checkdouble(3);
                c.sx = (float) a.optdouble(4, 0.3); c.sy = (float) a.optdouble(5, c.sx); c.sz = (float) a.optdouble(6, c.sx);
                c.rx = (float) a.optdouble(7, 0.0); c.ry = (float) a.optdouble(8, 0.0); c.rz = (float) a.optdouble(9, 0.0);
                setCmdColor(c, a.arg(10), 0xFF28DF99);
                return LuaValue.NIL;
            }
        });
        gfx3d.set("sphere", new VarArgFunction() {
            @Override public Varargs invoke(Varargs a) {
                DrawCmd3D c = allocCmd(CMD_SPHERE);
                if (c == null) return LuaValue.NIL;
                c.x = (float) a.checkdouble(1); c.y = (float) a.checkdouble(2); c.z = (float) a.checkdouble(3);
                float r = (float) a.optdouble(4, 0.2);
                c.sx = c.sy = c.sz = r;
                setCmdColor(c, a.arg(5), 0xFF38B6FF);
                return LuaValue.NIL;
            }
        });
        gfx3d.set("plane", new VarArgFunction() {
            @Override public Varargs invoke(Varargs a) {
                DrawCmd3D c = allocCmd(CMD_PLANE);
                if (c == null) return LuaValue.NIL;
                c.x = (float) a.checkdouble(1); c.y = (float) a.checkdouble(2); c.z = (float) a.checkdouble(3);
                c.sx = (float) a.optdouble(4, 1.0); c.sy = (float) a.optdouble(5, 1.0); c.sz = 1f;
                c.rx = (float) a.optdouble(6, 0.0); c.ry = (float) a.optdouble(7, 0.0); c.rz = (float) a.optdouble(8, 0.0);
                setCmdColor(c, a.arg(9), 0xCC1E2D3A);
                return LuaValue.NIL;
            }
        });
        gfx3d.set("line", new VarArgFunction() {
            @Override public Varargs invoke(Varargs a) {
                DrawCmd3D c = allocCmd(CMD_LINE);
                if (c == null) return LuaValue.NIL;
                c.x = (float) a.checkdouble(1); c.y = (float) a.checkdouble(2); c.z = (float) a.checkdouble(3);
                c.rx = (float) a.checkdouble(4); c.ry = (float) a.checkdouble(5); c.rz = (float) a.checkdouble(6);
                setCmdColor(c, a.arg(7), 0xFFFFFFFF);
                c.width = (float) a.optdouble(8, 3.0);
                return LuaValue.NIL;
            }
        });
        gfx3d.set("hud", new TwoArgFunction() {
            @Override public LuaValue call(LuaValue txt, LuaValue col) {
                hudText = txt.isnil() ? "" : txt.tojstring();
                hudColor = parseColorVal(col, 0xFFFFFFFF);
                return LuaValue.NIL;
            }
        });
        globals.set("gfx3d", gfx3d);

        // ---- 3. sbs (6DOF, руки, Gear VR / Joy-Con, рейкаст, MR, хранилище) ----
        LuaTable sbs = new LuaTable();
        sbs.set("time", new ZeroArgFunction() {
            @Override public LuaValue call() {
                return LuaValue.valueOf((SystemClock.uptimeMillis() - startMs) * 0.001);
            }
        });
        sbs.set("head", new VarArgFunction() {
            @Override public Varargs invoke(Varargs a) {
                return LuaValue.varargsOf(new LuaValue[]{
                        LuaValue.valueOf(input.headX), LuaValue.valueOf(input.headY), LuaValue.valueOf(input.headZ),
                        LuaValue.valueOf(input.headYaw), LuaValue.valueOf(input.headPitch), LuaValue.valueOf(input.headRoll)
                });
            }
        });
        sbs.set("ray", new VarArgFunction() {
            @Override public Varargs invoke(Varargs a) {
                return LuaValue.varargsOf(new LuaValue[]{
                        LuaValue.valueOf(input.rayOx), LuaValue.valueOf(input.rayOy), LuaValue.valueOf(input.rayOz),
                        LuaValue.valueOf(input.rayDx), LuaValue.valueOf(input.rayDy), LuaValue.valueOf(input.rayDz),
                        LuaValue.valueOf(input.rayPressed), LuaValue.valueOf(input.rayJustPressed),
                        LuaValue.valueOf(input.raySource)
                });
            }
        });
        sbs.set("ray_hit_sphere", new VarArgFunction() {
            @Override public Varargs invoke(Varargs a) {
                double ox = a.checkdouble(1), oy = a.checkdouble(2), oz = a.checkdouble(3);
                double dx = a.checkdouble(4), dy = a.checkdouble(5), dz = a.checkdouble(6);
                double cx = a.checkdouble(7), cy = a.checkdouble(8), cz = a.checkdouble(9);
                double r = a.checkdouble(10);
                double lx = ox - cx, ly = oy - cy, lz = oz - cz;
                double b = lx * dx + ly * dy + lz * dz;
                double c = lx * lx + ly * ly + lz * lz - r * r;
                double disc = b * b - c;
                if (disc < 0) return LuaValue.varargsOf(LuaValue.FALSE, LuaValue.valueOf(-1));
                double t = -b - Math.sqrt(disc);
                if (t < 0) t = -b + Math.sqrt(disc);
                if (t < 0) return LuaValue.varargsOf(LuaValue.FALSE, LuaValue.valueOf(-1));
                return LuaValue.varargsOf(LuaValue.TRUE, LuaValue.valueOf(t));
            }
        });
        sbs.set("ray_hit_box", new VarArgFunction() {
            @Override public Varargs invoke(Varargs a) {
                double ox = a.checkdouble(1), oy = a.checkdouble(2), oz = a.checkdouble(3);
                double dx = a.checkdouble(4), dy = a.checkdouble(5), dz = a.checkdouble(6);
                double cx = a.checkdouble(7), cy = a.checkdouble(8), cz = a.checkdouble(9);
                double hx = a.checkdouble(10) * 0.5, hy = a.checkdouble(11) * 0.5, hz = a.checkdouble(12) * 0.5;
                double tmin = 0.0, tmax = 100.0;
                double[] o = {ox, oy, oz}, d = {dx, dy, dz}, mn = {cx - hx, cy - hy, cz - hz}, mx = {cx + hx, cy + hy, cz + hz};
                for (int i = 0; i < 3; i++) {
                    if (Math.abs(d[i]) < 1e-6) {
                        if (o[i] < mn[i] || o[i] > mx[i]) return LuaValue.varargsOf(LuaValue.FALSE, LuaValue.valueOf(-1));
                    } else {
                        double inv = 1.0 / d[i];
                        double t1 = (mn[i] - o[i]) * inv;
                        double t2 = (mx[i] - o[i]) * inv;
                        if (t1 > t2) { double tmp = t1; t1 = t2; t2 = tmp; }
                        tmin = Math.max(tmin, t1);
                        tmax = Math.min(tmax, t2);
                        if (tmin > tmax) return LuaValue.varargsOf(LuaValue.FALSE, LuaValue.valueOf(-1));
                    }
                }
                return LuaValue.varargsOf(LuaValue.TRUE, LuaValue.valueOf(tmin));
            }
        });
        sbs.set("hand", new VarArgFunction() {
            @Override public Varargs invoke(Varargs a) {
                int idx = Math.max(0, Math.min(1, a.optint(1, 0)));
                return LuaValue.varargsOf(new LuaValue[]{
                        LuaValue.valueOf(input.handVis[idx]),
                        LuaValue.valueOf(input.handX[idx]),
                        LuaValue.valueOf(input.handY[idx]),
                        LuaValue.valueOf(input.handPinch[idx]),
                        LuaValue.valueOf(input.handPalm[idx])
                });
            }
        });
        sbs.set("controller", new VarArgFunction() {
            @Override public Varargs invoke(Varargs a) {
                return LuaValue.varargsOf(new LuaValue[]{
                        LuaValue.valueOf(input.ctrlConnected),
                        LuaValue.valueOf(input.ctrlYaw), LuaValue.valueOf(input.ctrlPitch), LuaValue.valueOf(input.ctrlRoll),
                        LuaValue.valueOf(input.ctrlTrigger), LuaValue.valueOf(input.ctrlTouchClick),
                        LuaValue.valueOf(input.ctrlTouching), LuaValue.valueOf(input.ctrlTx), LuaValue.valueOf(input.ctrlTy),
                        LuaValue.valueOf(input.ctrlBack), LuaValue.valueOf(input.ctrlHome),
                        LuaValue.valueOf(input.ctrlVolUp), LuaValue.valueOf(input.ctrlVolDn)
                });
            }
        });
        sbs.set("is_mr", new ZeroArgFunction() {
            @Override public LuaValue call() { return LuaValue.valueOf(host != null && host.isMr()); }
        });
        sbs.set("set_mr", new OneArgFunction() {
            @Override public LuaValue call(LuaValue v) {
                if (host != null) host.setMr(v.toboolean());
                return LuaValue.NIL;
            }
        });
        sbs.set("save", new TwoArgFunction() {
            @Override public LuaValue call(LuaValue k, LuaValue v) {
                prefs.edit().putString(k.checkjstring(), v.isnil() ? "" : v.tojstring()).apply();
                return LuaValue.NIL;
            }
        });
        sbs.set("load", new TwoArgFunction() {
            @Override public LuaValue call(LuaValue k, LuaValue def) {
                String d = def.isnil() ? "" : def.tojstring();
                return LuaValue.valueOf(prefs.getString(k.checkjstring(), d));
            }
        });
        sbs.set("toast", new OneArgFunction() {
            @Override public LuaValue call(LuaValue m) {
                if (host != null) host.onToast(m.tojstring());
                return LuaValue.NIL;
            }
        });
        sbs.set("vibrate", new OneArgFunction() {
            @Override public LuaValue call(LuaValue ms) {
                if (host != null) host.onVibrate(Math.max(5, Math.min(300, ms.optint(25))));
                return LuaValue.NIL;
            }
        });
        sbs.set("exit", new ZeroArgFunction() {
            @Override public LuaValue call() {
                if (host != null) host.onExit();
                return LuaValue.NIL;
            }
        });
        globals.set("sbs", sbs);
    }

    private DrawCmd3D allocCmd(int type) {
        if (cmd3dCount >= MAX_3D_CMDS) return null;
        DrawCmd3D c = cmds3d[cmd3dCount++];
        c.type = type;
        c.rx = c.ry = c.rz = 0f;
        c.width = 3f;
        return c;
    }

    private static void setCmdColor(DrawCmd3D cmd, LuaValue v, int def) {
        int col = parseColorVal(v, def);
        cmd.r = Color.red(col) / 255f;
        cmd.g = Color.green(col) / 255f;
        cmd.b = Color.blue(col) / 255f;
        cmd.a = Color.alpha(col) / 255f;
    }

    private static int parseColorVal(LuaValue v, int def) {
        if (v == null || v.isnil()) return def;
        if (v.isnumber()) return (int) v.tolong();
        String s = v.tojstring().trim();
        if (s.isEmpty()) return def;
        try { return Color.parseColor(s); } catch (Throwable ignored) { return def; }
    }

    private Bitmap loadCachedImage(String rel) {
        if (rel.isEmpty()) return null;
        if (imgCache.containsKey(rel)) return imgCache.get(rel);
        try {
            File f = new File(pkg.dir, rel);
            if (!f.exists()) return null;
            Bitmap b = BitmapFactory.decodeFile(f.getAbsolutePath());
            imgCache.put(rel, b);
            return b;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void renderErrorToCanvas(String err) {
        if (canvas == null) return;
        canvas.drawColor(0xFF1F0C12);
        paint.setStyle(Paint.Style.FILL);
        paint.setTextAlign(Paint.Align.LEFT);
        paint.setColor(0xFFFF6B81);
        paint.setTextSize(34f);
        canvas.drawText("Lua Error (" + pkg.name + ")", 32f, 64f, paint);
        paint.setColor(Color.WHITE);
        paint.setTextSize(22f);
        float y = 112f;
        for (String line : err.split("\\r?\\n")) {
            canvas.drawText(line.length() > 70 ? line.substring(0, 70) : line, 32f, y, paint);
            y += 30f;
            if (y > pkg.height - 24f) break;
        }
        hudText = "LUA ERR: " + (err.length() > 64 ? err.substring(0, 64) : err);
        hudColor = 0xFFFF6B81;
    }

    private static String formatLuaErr(Throwable t) {
        String m = t.getMessage();
        return (m == null || m.isEmpty()) ? t.getClass().getSimpleName() : m;
    }

    void release() {
        synchronized (lock) {
            loaded = false;
            for (Bitmap b : imgCache.values()) {
                if (b != null && !b.isRecycled()) {
                    try { b.recycle(); } catch (Throwable ignored) { }
                }
            }
            imgCache.clear();
            if (canvasBmp != null && !canvasBmp.isRecycled()) {
                try { canvasBmp.recycle(); } catch (Throwable ignored) { }
                canvasBmp = null;
            }
        }
    }
}
