package com.cardboardsbs;

import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;

/**
 * Мост управления играми в полном VR-режиме (MODE_VR) с помощью Samsung Gear VR Controller:
 * - Режим 0 (Геймпад / Minecraft): тачпад — ходьба (WASD / левый стик), клик тачпада — Прыжок (BUTTON_A),
 *   двойной клик — Спринт (BUTTON_THUMBL), курок — R2 (удар/ломать/стрельба), Vol+/Vol− — L1/R1 (слоты),
 *   Back — BUTTON_B (удержание > 600 мс — системный Назад), гироскоп телефона/контроллера — обзор (правый стик).
 * - Режим 1 (Сенсор / Курсор): 3DOF-наведение двигает видимый курсор прямо по экрану игры в VR,
 *   курок/клик тачпада — нажатие и перетаскивание пальцем, Vol+/Vol− — скролл вверх/вниз.
 * - Режим 2 (D-pad / Стрелочки): края тачпада — DPAD UP/DOWN/LEFT/RIGHT, курок — A, клик тачпада — B, Vol+/Vol− — L1/R1.
 */
final class GearVrGameBridge {

    private final Injector inj;
    private final PadMixer mixer;
    private final int width, height;
    private volatile int displayId = -1;
    private volatile int mode = Prefs.GVR_GAME_GAMEPAD;
    private volatile int camSrc = Prefs.GVR_CAM_BOTH;

    // Виртуальный курсор для режима MODE_TOUCH (0..1)
    private volatile float cursorX = 0.5f, cursorY = 0.5f;
    private volatile boolean cursorActive = false;
    private volatile boolean cursorPressed = false;
    private long touchDownTime = 0L;

    // Отслеживание состояний кнопок
    private boolean prevTrig = false;
    private boolean prevTpClick = false;
    private boolean prevVolUp = false;
    private boolean prevVolDn = false;
    private boolean prevBack = false;
    private long backDownMs = 0L;
    private boolean backLongSent = false;

    // Двойной клик тачпада = спринт (L3)
    private long lastTpClickUpMs = 0L;
    private boolean sprintOn = false;

    // Состояния D-pad
    private boolean dUp, dDn, dLeft, dRight;
    private final float[] euler = new float[3];
    private final float[] rate = new float[3];

    GearVrGameBridge(Injector inj, PadMixer mixer, int w, int h) {
        this.inj = inj;
        this.mixer = mixer;
        this.width = Math.max(1, w);
        this.height = Math.max(1, h);
    }

    void setDisplayId(int id) { displayId = id; }
    void setMode(int m) {
        if (mode == m) return;
        releaseAll();
        mode = m;
    }
    int getMode() { return mode; }
    void setCamSrc(int src) {
        camSrc = src;
        if (mixer != null) mixer.setUsePhoneGyro(src != Prefs.GVR_CAM_CTRL);
    }

    void recenterCursor() { cursorX = 0.5f; cursorY = 0.5f; }
    boolean isTouchCursorVisible() { return cursorActive && mode == Prefs.GVR_GAME_TOUCH; }
    float getCursorX() { return cursorX; }
    float getCursorY() { return cursorY; }
    boolean isCursorPressed() { return cursorPressed; }

    String modeShortName() {
        if (mode == Prefs.GVR_GAME_TOUCH) return T.t("СЕНС");
        if (mode == Prefs.GVR_GAME_DPAD) return "DPAD";
        return T.t("ПАД");
    }

    String modeFullName() {
        if (mode == Prefs.GVR_GAME_TOUCH) return T.t("Gear VR в VR: Сенсор / Курсор");
        if (mode == Prefs.GVR_GAME_DPAD) return T.t("Gear VR в VR: Стрелочки (D-pad)");
        return T.t("Gear VR в VR: Геймпад / Minecraft");
    }

    void update(GearVrController gv) {
        if (gv == null || !gv.isConnected() || displayId < 0) { cursorActive = false; return; }
        gv.getEuler(euler); gv.getAngularRate(rate);
        updateInternal(gv.getButtons(), gv.isTouching(), gv.getTouchX(), gv.getTouchY());
    }
    void updateDaydream(DaydreamController dd) {
        if (dd == null || !dd.isConnected() || displayId < 0) { cursorActive = false; return; }
        dd.getEuler(euler); dd.getAngularRate(rate);
        updateInternal(dd.getGearVrMappedButtons(), dd.isTouching(), dd.getTouchX(), dd.getTouchY());
    }
    private void updateInternal(int btns, boolean touching, float tx, float ty) {
        boolean trig = (btns & GearVrController.BTN_TRIGGER) != 0;
        boolean tpClick = (btns & GearVrController.BTN_TOUCH) != 0;
        boolean volUp = (btns & GearVrController.BTN_VOL_UP) != 0;
        boolean volDn = (btns & GearVrController.BTN_VOL_DN) != 0;
        boolean back = (btns & GearVrController.BTN_BACK) != 0;

        // Кнопка Back: короткое нажатие (< 450 мс) — B/Отмена в игру; удержание 2с открывает 2-кнопочное меню паузы!
        long now = SystemClock.uptimeMillis();
        if (back && !prevBack) {
            backDownMs = now;
            backLongSent = false;
        } else if (!back && prevBack && (now - backDownMs) < 450L) {
            if (mode == Prefs.GVR_GAME_GAMEPAD) sendKeyPulse(KeyEvent.KEYCODE_BUTTON_B);
            else sendKeyPulse(KeyEvent.KEYCODE_BACK);
        }
        prevBack = back;

        if (mode == Prefs.GVR_GAME_TOUCH) {
            cursorActive = true;
            handleTouchMode(trig, tpClick, volUp, volDn, euler[0], euler[1], now);
        } else if (mode == Prefs.GVR_GAME_DPAD) {
            cursorActive = false;
            handleDpadMode(touching, tx, ty, trig, tpClick, volUp, volDn);
        } else {
            cursorActive = false;
            handleGamepadMode(touching, tx, ty, trig, tpClick, volUp, volDn, rate[0], rate[1], now);
        }

        prevTrig = trig;
        prevTpClick = tpClick;
        prevVolUp = volUp;
        prevVolDn = volDn;
    }

    private void handleGamepadMode(boolean touching, float tx, float ty,
                                   boolean trig, boolean tpClick, boolean volUp, boolean volDn,
                                   float rYaw, float rPitch, long now) {
        // Тачпад -> левый стик (движение вперёд/назад/влево/вправо)
        float lx = 0f, ly = 0f;
        if (touching) {
            lx = Math.abs(tx) < 0.14f ? 0f : tx;
            ly = Math.abs(ty) < 0.14f ? 0f : ty;
        }
        // Камера от контроллера (если выбран источник Контроллер или Оба)
        float rx = 0f, ry = 0f;
        if (mixer != null && camSrc != Prefs.GVR_CAM_PHONE) {
            rx = mixer.shapeRate(-rYaw);
            ry = mixer.shapeRate(-rPitch);
        }
        float rTrig = trig ? 1f : 0f;
        if (mixer != null) {
            mixer.setExternalInput(lx, ly, rx, ry, rTrig, 0f, true);
        }

        // Клик по тачпаду -> BUTTON_A (Прыжок), двойной клик -> переключатель спринта L3
        if (tpClick != prevTpClick) {
            sendKey(KeyEvent.KEYCODE_BUTTON_A, tpClick);
            if (!tpClick) {
                if (now - lastTpClickUpMs < 350L) {
                    sprintOn = !sprintOn;
                    sendKeyPulse(KeyEvent.KEYCODE_BUTTON_THUMBL);
                }
                lastTpClickUpMs = now;
            }
        }
        if (trig != prevTrig) {
            sendKey(KeyEvent.KEYCODE_BUTTON_R2, trig);
        }
        if (volUp != prevVolUp) sendKey(KeyEvent.KEYCODE_BUTTON_L1, volUp);
        if (volDn != prevVolDn) sendKey(KeyEvent.KEYCODE_BUTTON_R1, volDn);
    }

    private void handleTouchMode(boolean trig, boolean tpClick, boolean volUp, boolean volDn,
                                 float yaw, float pitch, long now) {
        if (mixer != null) mixer.setExternalInput(0f, 0f, 0f, 0f, 0f, 0f, false);

        // Переводим 3DOF углы контроллера (±38° / ±26°) в координаты экрана (0..1)
        cursorX = clamp01(0.5f - yaw / 1.32f);
        cursorY = clamp01(0.5f - pitch / 0.90f);

        boolean press = trig || tpClick;
        if (press && !cursorPressed) {
            cursorPressed = true;
            touchDownTime = now;
            sendTouch(MotionEvent.ACTION_DOWN, cursorX, cursorY, touchDownTime);
        } else if (press && cursorPressed) {
            sendTouch(MotionEvent.ACTION_MOVE, cursorX, cursorY, touchDownTime);
        } else if (!press && cursorPressed) {
            cursorPressed = false;
            sendTouch(MotionEvent.ACTION_UP, cursorX, cursorY, touchDownTime);
        }

        // Vol+ / Vol− -> быстрый вертикальный скролл-свайп
        if (volUp && !prevVolUp && inj != null) {
            inj.shellTouchFallback(displayId, width * 0.5f, height * 0.35f, width * 0.5f, height * 0.72f, 180L);
        }
        if (volDn && !prevVolDn && inj != null) {
            inj.shellTouchFallback(displayId, width * 0.5f, height * 0.70f, width * 0.5f, height * 0.30f, 180L);
        }
    }

    private void handleDpadMode(boolean touching, float tx, float ty,
                                boolean trig, boolean tpClick, boolean volUp, boolean volDn) {
        if (mixer != null) mixer.setExternalInput(0f, 0f, 0f, 0f, 0f, 0f, false);

        boolean nu = touching && ty < -0.35f;
        boolean nd = touching && ty > 0.35f;
        boolean nl = touching && tx < -0.35f;
        boolean nr = touching && tx > 0.35f;
        if (nu != dUp)    { sendKey(KeyEvent.KEYCODE_DPAD_UP, nu); dUp = nu; }
        if (nd != dDn)    { sendKey(KeyEvent.KEYCODE_DPAD_DOWN, nd); dDn = nd; }
        if (nl != dLeft)  { sendKey(KeyEvent.KEYCODE_DPAD_LEFT, nl); dLeft = nl; }
        if (nr != dRight) { sendKey(KeyEvent.KEYCODE_DPAD_RIGHT, nr); dRight = nr; }

        if (trig != prevTrig) sendKey(KeyEvent.KEYCODE_BUTTON_A, trig);
        if (tpClick != prevTpClick) sendKey(KeyEvent.KEYCODE_BUTTON_B, tpClick);
        if (volUp != prevVolUp) sendKey(KeyEvent.KEYCODE_BUTTON_L1, volUp);
        if (volDn != prevVolDn) sendKey(KeyEvent.KEYCODE_BUTTON_R1, volDn);
    }

    void releaseAll() {
        if (mixer != null) mixer.setExternalInput(0f, 0f, 0f, 0f, 0f, 0f, false);
        if (cursorPressed) {
            cursorPressed = false;
            sendTouch(MotionEvent.ACTION_CANCEL, cursorX, cursorY, touchDownTime);
        }
        if (dUp)    { sendKey(KeyEvent.KEYCODE_DPAD_UP, false); dUp = false; }
        if (dDn)    { sendKey(KeyEvent.KEYCODE_DPAD_DOWN, false); dDn = false; }
        if (dLeft)  { sendKey(KeyEvent.KEYCODE_DPAD_LEFT, false); dLeft = false; }
        if (dRight) { sendKey(KeyEvent.KEYCODE_DPAD_RIGHT, false); dRight = false; }
        if (prevTrig) { sendKey(KeyEvent.KEYCODE_BUTTON_R2, false); prevTrig = false; }
        if (prevTpClick) { sendKey(KeyEvent.KEYCODE_BUTTON_A, false); prevTpClick = false; }
        if (prevVolUp) { sendKey(KeyEvent.KEYCODE_BUTTON_L1, false); prevVolUp = false; }
        if (prevVolDn) { sendKey(KeyEvent.KEYCODE_BUTTON_R1, false); prevVolDn = false; }
        cursorActive = false;
    }

    private void sendKey(int keyCode, boolean down) {
        if (inj == null || displayId < 0) return;
        long now = SystemClock.uptimeMillis();
        KeyEvent ev = new KeyEvent(now, now,
                down ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP,
                keyCode, 0, 0, 0, 0, 0, InputDevice.SOURCE_GAMEPAD);
        inj.sendOwned(ev, displayId);
    }

    private void sendKeyPulse(int keyCode) {
        sendKey(keyCode, true);
        sendKey(keyCode, false);
    }

    private void sendTouch(int action, float nx, float ny, long downTime) {
        if (inj == null || displayId < 0) return;
        float px = Math.max(0f, Math.min(width - 1f, nx * width));
        float py = Math.max(0f, Math.min(height - 1f, ny * height));
        long now = Math.max(downTime, SystemClock.uptimeMillis());
        MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
        pp.id = 0; pp.toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
        pc.x = px; pc.y = py;
        pc.pressure = (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) ? 0f : 1f;
        pc.size = 0.1f;
        MotionEvent ev = MotionEvent.obtain(downTime, now, action, 1,
                new MotionEvent.PointerProperties[]{pp}, new MotionEvent.PointerCoords[]{pc},
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        inj.sendOwned(ev, displayId);
        if (action == MotionEvent.ACTION_UP && inj.didTouchBinderFail()) {
            inj.shellTouchFallback(displayId, px, py, px, py, now - downTime);
        }
    }

    private static float clamp01(float v) { return v < 0f ? 0f : (v > 1f ? 1f : v); }
}
