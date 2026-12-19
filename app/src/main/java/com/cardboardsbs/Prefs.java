package com.cardboardsbs;

import android.content.Context;
import android.content.SharedPreferences;

final class Prefs {
    static final String[] RES_NAMES = {"1280x720 (16:9)", "1440x1080 (4:3)", "1080x1080 (1:1)", "1600x900 (16:9)", "720x1280 (9:16)"};
    static final int[][] RES = {{1280, 720}, {1440, 1080}, {1080, 1080}, {1600, 900}, {720, 1280}};

    static final int MODE_MONO = 0;         // обычный 2D экран
    static final int MODE_VR = 1;           // полный VR SBS на весь обзор
    static final int MODE_WINDOW_ROOM = 2;  // парящее окно в белой комнате
    static final int MODE_WINDOW_MR = 3;    // парящее окно в смешанной реальности (камера)
    static final int MODE_SHELL_ROOM = 4;   // многооконная оболочка (ZIP) в VR-комнате
    static final int MODE_SHELL_MR = 5;     // многооконная оболочка (ZIP) в MR (камера)

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences("cfg", Context.MODE_PRIVATE);
    }

    static int geti(Context c, String k, int d) { return sp(c).getInt(k, d); }
    static void puti(Context c, String k, int v) { sp(c).edit().putInt(k, v).apply(); }
    static long getl(Context c, String k, long d) { return sp(c).getLong(k, d); }
    static void putl(Context c, String k, long v) { sp(c).edit().putLong(k, v).apply(); }
    static float getf(Context c, String k, float d) { return sp(c).getFloat(k, d); }
    static void putf(Context c, String k, float v) { sp(c).edit().putFloat(k, v).apply(); }
    static void putsNow(Context c, String k, String v) { sp(c).edit().putString(k, v).commit(); }
    static String gets(Context c, String k, String d) { return sp(c).getString(k, d); }
    static void puts(Context c, String k, String v) { sp(c).edit().putString(k, v).apply(); }

    static float scale(Context c) { return 0.6f + geti(c, "scale4", 40) / 100f * 0.8f; }
    static float ipd(Context c)   { return (geti(c, "ipd2", 64) - 50) / 200f; }
    static float k1(Context c)    { return geti(c, "k1", 25) / 100f; }
    static float k2(Context c)    { return geti(c, "k2", 15) / 100f * 0.6f; }
    static int dpi(Context c)     { return 160 + Math.round(geti(c, "dpi3", 75) * 3.2f); }
    static float gx(Context c)    { return (geti(c, "gx", 50) - 50) * 0.003f; }
    static float gy(Context c)    { return (geti(c, "gy", 50) - 50) * 0.003f; }
    static float qrFix(Context c) { return 0.7f + geti(c, "qrfix", 50) / 100f * 0.6f; }

    static float gyroGain(Context c) { return 0.1f + geti(c, "gyro_gain", 30) / 100f * 0.9f; }
    static float gyroDz(Context c)   { return geti(c, "gyro_dz", 30) / 100f * 0.4f; }

    static int displayMode(Context c) {
        if (sp(c).contains("disp_mode")) return geti(c, "disp_mode", MODE_VR);
        return geti(c, "vr_on", 1) == 1 ? MODE_VR : MODE_MONO;
    }

    static void setDisplayMode(Context c, int m) {
        puti(c, "disp_mode", m);
        puti(c, "vr_on", m == MODE_MONO ? 0 : 1);
    }

    static boolean isShellMode(int m) {
        return m == MODE_SHELL_ROOM || m == MODE_SHELL_MR;
    }

    static boolean isWindowMode(int m) {
        return m == MODE_WINDOW_ROOM || m == MODE_WINDOW_MR || m == MODE_SHELL_ROOM || m == MODE_SHELL_MR;
    }

    static boolean isMrMode(int m) {
        return m == MODE_WINDOW_MR || m == MODE_SHELL_MR;
    }

    static float winSize(Context c) { return 0.8f + geti(c, "win_size", 32) / 100f * 2.0f; }
    static float winDist(Context c) { return 1.0f + geti(c, "win_dist", 42) / 100f * 2.0f; }
    // Способ управления: 0 = Только контроллер (без рук, макс. FPS), 1 = Авто (контроллер отключает руки), 2 = Руки + контроллер
    static final int INPUT_CTRL_ONLY = 0, INPUT_AUTO = 1, INPUT_BOTH = 2;
    static int inputMode(Context c) {
        if (sp(c).contains("input_mode")) return geti(c, "input_mode", INPUT_AUTO);
        return INPUT_AUTO;
    }
    static boolean handFingerPoke(Context c) { return geti(c, "hand_finger_poke", 1) == 1; }
    static void setHandFingerPoke(Context c, boolean on) { puti(c, "hand_finger_poke", on ? 1 : 0); }
    static boolean vrHandGestures(Context c) { return geti(c, "vr_hand_gestures", 1) == 1; }
    static void setVrHandGestures(Context c, boolean on) { puti(c, "vr_hand_gestures", on ? 1 : 0); }
    static boolean winterMode(Context c) { return geti(c, "winter_mode", 1) == 1; }
    static void setWinterMode(Context c, boolean on) { puti(c, "winter_mode", on ? 1 : 0); }
    static void setInputMode(Context c, int m) {
        puti(c, "input_mode", m);
        puti(c, "win_hands", m == INPUT_CTRL_ONLY ? 0 : 1);
    }
    static boolean winHands(Context c) { return inputMode(c) != INPUT_CTRL_ONLY; }
    static boolean winHead(Context c)  { return geti(c, "win_head", 1) == 1; }
    static boolean win6Dof(Context c)  { return geti(c, "win_6dof", 1) == 1; }
    static float win6DofSens(Context c) { return 0.4f + geti(c, "win_6dof_sens", 50) / 100f * 1.4f; }
    static boolean winPadPointer(Context c) { return geti(c, "win_pad_ptr", 1) == 1; }
    static void setWinPadPointer(Context c, boolean on) { puti(c, "win_pad_ptr", on ? 1 : 0); }
    static boolean recSingleEye(Context c) { return geti(c, "rec_1eye", 1) == 1; }
    // 3D-контроллеры: 0=Авто, 1=Gear VR, 2=Joy-Con, 3=Только луч
    static final int CTRL_AUTO = 0, CTRL_GEARVR = 1, CTRL_DAYDREAM = 2, CTRL_JOYCON = 3, CTRL_NONE = 4;
    static final int CTRL_TRACK_ARM = 0, CTRL_TRACK_CAM_OBJ = 1, CTRL_TRACK_HAND_HOLD = 2;
    static final int SHELL_UI_STANDARD = 0, SHELL_UI_UNIVERSAL = 1;
    // Режим Gear VR в полном VR (MODE_VR) в играх
    static final int GVR_GAME_GAMEPAD = 0, GVR_GAME_TOUCH = 1, GVR_GAME_DPAD = 2;
    // Источник поворота камеры в MODE_VR
    static final int GVR_CAM_PHONE = 0, GVR_CAM_CTRL = 1, GVR_CAM_BOTH = 2;

    static int ctrlModelPref(Context c) { return geti(c, "ctrl_model", CTRL_AUTO); }
    static void setCtrlModelPref(Context c, int v) { puti(c, "ctrl_model", v); }
    static boolean ctrlLeftHand(Context c) { return geti(c, "ctrl_left", 0) == 1; }
    static boolean ctrlAutoGearVr(Context c) { return geti(c, "ctrl_gear_auto", 1) == 1; }
    static String gearVrAddr(Context c) { return gets(c, "gearvr_addr", ""); }
    static void setGearVrAddr(Context c, String a) { puts(c, "gearvr_addr", a == null ? "" : a); }
    static String daydreamAddr(Context c) { return gets(c, "daydream_addr", ""); }
    static void setDaydreamAddr(Context c, String a) { puts(c, "daydream_addr", a == null ? "" : a); }
    static boolean ctrlAutoDaydream(Context c) { return geti(c, "ctrl_dd_auto", 1) == 1; }
    static int ctrlTrackMode(Context c) { return geti(c, "ctrl_track_mode", CTRL_TRACK_ARM); }
    static void setCtrlTrackMode(Context c, int m) { puti(c, "ctrl_track_mode", m); }
    static int shellUiStyle(Context c) { return geti(c, "shell_ui_style", SHELL_UI_STANDARD); }
    static void setShellUiStyle(Context c, int s) { puti(c, "shell_ui_style", s); }
    static int shellThemePreset(Context c) { return geti(c, "shell_theme_preset", 0); }
    static void setShellThemePreset(Context c, int p) { puti(c, "shell_theme_preset", p); }
    static int shellColsOverride(Context c) { return geti(c, "shell_cols_ov", 0); }
    static void setShellColsOverride(Context c, int cols) { puti(c, "shell_cols_ov", cols); }
    static boolean ddInvYaw(Context c) { return geti(c, "dd_inv_yaw", 0) == 1; }
    static void setDdInvYaw(Context c, boolean on) { puti(c, "dd_inv_yaw", on ? 1 : 0); }
    static boolean ddInvPitch(Context c) { return geti(c, "dd_inv_pitch", 0) == 1; }
    static void setDdInvPitch(Context c, boolean on) { puti(c, "dd_inv_pitch", on ? 1 : 0); }
    static boolean ddInvRoll(Context c) { return geti(c, "dd_inv_roll", 0) == 1; }
    static void setDdInvRoll(Context c, boolean on) { puti(c, "dd_inv_roll", on ? 1 : 0); }

    static int gvrGameMode(Context c) { return geti(c, "gvr_game_mode", GVR_GAME_GAMEPAD); }
    static void setGvrGameMode(Context c, int v) { puti(c, "gvr_game_mode", v); }
    static int gvrCamSrc(Context c) { return geti(c, "gvr_cam_src", GVR_CAM_BOTH); }
    static void setGvrCamSrc(Context c, int v) { puti(c, "gvr_cam_src", v); }

    // Калибровка Gear VR Controller (гироскоп + оси + тачпад)
    static String gvrAxisMap(Context c) { return gets(c, "gvr_axis_map", "+x,+y,+z"); }
    static void setGvrAxisMap(Context c, String m) { puts(c, "gvr_axis_map", m == null ? "+x,+y,+z" : m); }
    static float gvrALsb(Context c) { return getf(c, "gvr_alsb", 2048f); }
    static void setGvrALsb(Context c, float v) { putf(c, "gvr_alsb", v); }
    static int gvrConnMode(Context c) { return geti(c, "gvr_conn_mode", -1); } // -1 = Авто, 0..5 = фикс. режим
    static void setGvrConnMode(Context c, int m) { puti(c, "gvr_conn_mode", m); }
    static int gvrWinner(Context c) { return geti(c, "gvr_winner_v2", -1); }
    static void setGvrWinner(Context c, int w) { puti(c, "gvr_winner_v2", w); }

    static float gvrBiasX(Context c) { return getf(c, "gvr_bx", 0f); }
    static float gvrBiasY(Context c) { return getf(c, "gvr_by", 0f); }
    static float gvrBiasZ(Context c) { return getf(c, "gvr_bz", 0f); }
    static void setGvrBias(Context c, float x, float y, float z) {
        sp(c).edit().putFloat("gvr_bx", x).putFloat("gvr_by", y).putFloat("gvr_bz", z).apply();
    }
    static boolean gvrInvYaw(Context c) { return geti(c, "gvr_inv_yaw", 0) == 1; }
    static void setGvrInvYaw(Context c, boolean on) { puti(c, "gvr_inv_yaw", on ? 1 : 0); }
    static boolean gvrInvPitch(Context c) { return geti(c, "gvr_inv_pitch", 0) == 1; }
    static void setGvrInvPitch(Context c, boolean on) { puti(c, "gvr_inv_pitch", on ? 1 : 0); }
    static boolean gvrInvRoll(Context c) { return geti(c, "gvr_inv_roll", 0) == 1; }
    static void setGvrInvRoll(Context c, boolean on) { puti(c, "gvr_inv_roll", on ? 1 : 0); }
    static float gvrSens(Context c) { return getf(c, "gvr_sens", 1.0f); }
    static void setGvrSens(Context c, float v) { putf(c, "gvr_sens", v); }

    static boolean gvrTpInvX(Context c) { return geti(c, "gvr_tp_ix", 0) == 1; }
    static void setGvrTpInvX(Context c, boolean on) { puti(c, "gvr_tp_ix", on ? 1 : 0); }
    static boolean gvrTpInvY(Context c) { return geti(c, "gvr_tp_iy", 0) == 1; }
    static void setGvrTpInvY(Context c, boolean on) { puti(c, "gvr_tp_iy", on ? 1 : 0); }
    static boolean gvrTpSwap(Context c) { return geti(c, "gvr_tp_swap", 0) == 1; }
    static void setGvrTpSwap(Context c, boolean on) { puti(c, "gvr_tp_swap", on ? 1 : 0); }
    static float gvrTpMinX(Context c) { return getf(c, "gvr_tp_minx", 0f); }
    static float gvrTpMaxX(Context c) { return getf(c, "gvr_tp_maxx", 315f); }
    static float gvrTpMinY(Context c) { return getf(c, "gvr_tp_miny", 0f); }
    static float gvrTpMaxY(Context c) { return getf(c, "gvr_tp_maxy", 315f); }
    static void setGvrTpRange(Context c, float minX, float maxX, float minY, float maxY) {
        sp(c).edit()
                .putFloat("gvr_tp_minx", minX)
                .putFloat("gvr_tp_maxx", maxX)
                .putFloat("gvr_tp_miny", minY)
                .putFloat("gvr_tp_maxy", maxY)
                .apply();
    }

    // Калибровка Joy-Con IMU (Android 12+)
    static float jcBiasX(Context c) { return getf(c, "jc_bx", 0f); }
    static float jcBiasY(Context c) { return getf(c, "jc_by", 0f); }
    static float jcBiasZ(Context c) { return getf(c, "jc_bz", 0f); }
    static void setJcBias(Context c, float x, float y, float z) {
        sp(c).edit().putFloat("jc_bx", x).putFloat("jc_by", y).putFloat("jc_bz", z).apply();
    }
    static boolean jcInvYaw(Context c) { return geti(c, "jc_inv_yaw", 0) == 1; }
    static void setJcInvYaw(Context c, boolean on) { puti(c, "jc_inv_yaw", on ? 1 : 0); }
    static boolean jcInvPitch(Context c) { return geti(c, "jc_inv_pitch", 0) == 1; }
    static void setJcInvPitch(Context c, boolean on) { puti(c, "jc_inv_pitch", on ? 1 : 0); }
    static boolean jcInvRoll(Context c) { return geti(c, "jc_inv_roll", 0) == 1; }
    static void setJcInvRoll(Context c, boolean on) { puti(c, "jc_inv_roll", on ? 1 : 0); }

    static void resetCtrlCalibration(Context c) {
        sp(c).edit()
                .remove("gvr_axis_map").remove("gvr_alsb").remove("gvr_winner").remove("gvr_bx").remove("gvr_by").remove("gvr_bz")
                .remove("gvr_inv_yaw").remove("gvr_inv_pitch").remove("gvr_inv_roll")
                .remove("gvr_sens")
                .remove("gvr_tp_ix").remove("gvr_tp_iy").remove("gvr_tp_swap")
                .remove("gvr_tp_minx").remove("gvr_tp_maxx").remove("gvr_tp_miny").remove("gvr_tp_maxy")
                .remove("jc_bx").remove("jc_by").remove("jc_bz")
                .remove("jc_inv_yaw").remove("jc_inv_pitch").remove("jc_inv_roll").remove("dd_inv_yaw").remove("dd_inv_pitch").remove("dd_inv_roll")
                .apply();
    }
    static boolean winMonoPreview(Context c) { return geti(c, "win_mono_preview", 0) == 1; }

    // MR-камера: выбор модуля ("" = основная задняя "0"), поворот и масштаб (1.00 = заполнить глаз целиком)
    static String camIdPref(Context c) { return gets(c, "cam_id", ""); }
    static void setCamIdPref(Context c, String id) { puts(c, "cam_id", id == null ? "" : id); }
    static int camRotOverride(Context c) { return geti(c, "cam_rot3", 0); }
    static void setCamRotOverride(Context c, int v) { puti(c, "cam_rot3", v); }
    static boolean handImageMode(Context c) { return geti(c, "hand_img_mode", 0) == 1; }
    static void setHandImageMode(Context c, boolean on) { puti(c, "hand_img_mode", on ? 1 : 0); }
    static boolean handTwoHands(Context c) { return geti(c, "hand_two", 0) == 1; }
    static void setHandTwoHands(Context c, boolean on) { puti(c, "hand_two", on ? 1 : 0); }
    static boolean handGpu(Context c) { return geti(c, "hand_gpu", 1) == 1; }
    static void setHandGpu(Context c, boolean on) { puti(c, "hand_gpu", on ? 1 : 0); }
    static float camZoom(Context c) { return 0.70f + geti(c, "cam_zoom2", 30) / 100f * 1.00f; } // 0.70..1.70, по ум. 1.00

    static float[] qrProfile(Context c) {
        if (geti(c, "qr_on", 1) != 1) return null;
        return new float[]{
                getf(c, "qr_s2l", 0.042f), getf(c, "qr_ipd", 0.060f), getf(c, "qr_tray", 0.035f),
                geti(c, "qr_align", 0), getf(c, "qr_k1", 0.441f), getf(c, "qr_k2", 0.156f)};
    }
}
