package com.cardboardsbs;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Build;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;

/**
 * Стерео-оверлей жестов рук, удержаний контроллера и 2-кнопочного меню паузы для VR-игр
 * (работает в Android-играх MODE_VR, Lua и WebGL/Godot/Unity .sbs):
 *
 * 1) Возврат камеры в исходное положение (зелёное кольцо прогресса):
 *    - Руки: жест «ОК» (👌) 5 сек.
 *    - Gear VR / Daydream: удержание кнопки Home 1.5 сек (безопасно, не сбрасывает в Bluetooth-сопряжение!).
 *    - Геймпад / Joy-Con: удержание Select / «−» или R3 1.5 сек.
 *
 * 2) Меню паузы с 2 круглыми кнопками [✕ Закрыть] и [▶ Продолжить] (красное кольцо прогресса):
 *    - Руки: касание большого пальца и мизинца 5 сек.
 *    - Gear VR / Daydream: удержание Back / App 2.0 сек.
 *    - Геймпад / Joy-Con: удержание Start / «+» 2.0 сек.
 *
 * 3) Внутри меню паузы кнопки выбираются 3DOF-наведением контроллера, тачпадом/D-pad/Vol±,
 *    рукой (щипок, тычок или удержание 1с) либо тапом по экрану.
 */
final class VrGestureOverlayView extends View {

    interface Listener {
        void onGestureRecenterCamera();
        void onGestureCloseGame();
        void onGesturePauseStateChanged(boolean paused);
    }

    private static final long HAND_HOLD_MS = 5000L;
    private static final long CTRL_RECENTER_HOLD_MS = 1500L;
    private static final long CTRL_PAUSE_HOLD_MS = 2000L;
    private static final long DROP_GRACE_MS = 420L;
    private static final long COOLDOWN_MS = 1600L;
    private static final long DWELL_CLICK_MS = 1000L;

    private static final int TRIGGER_NONE = 0;
    private static final int TRIGGER_HAND_OK = 1;
    private static final int TRIGGER_HAND_PINKY = 2;
    private static final int TRIGGER_CTRL_RECENTER = 3;
    private static final int TRIGGER_CTRL_PAUSE = 4;

    private static final int BTN_NONE = -1;
    private static final int BTN_CLOSE = 0;
    private static final int BTN_CONTINUE = 1;

    private final Listener listener;
    private String gameTitle = "VR";
    private boolean stereo = true;
    private boolean handGesturesEnabled = true;
    private boolean ctrlHoldsEnabled = true;
    private boolean winterMode = false;

    // Состояние удержания (рука или контроллер)
    private int activeTrigger = TRIGGER_NONE;
    private long activeHoldTargetMs = HAND_HOLD_MS;
    private long holdStartMs = 0L;
    private long lastSeenTriggerMs = 0L;
    private long cooldownUntilMs = 0L;
    private float holdProgress = 0f;

    // Короткое уведомление после сброса камеры
    private String feedbackText = "";
    private long feedbackUntilMs = 0L;

    // Меню паузы (2 круглые кнопки: Закрыть / Продолжить)
    private boolean menuOpen = false;
    private int selectedBtn = BTN_CONTINUE;
    private int hoveredBtn = BTN_NONE;
    private boolean pointerVis = false;
    private boolean pointerIsCtrl = false;
    private float pointerX = 0.5f, pointerY = 0.5f;

    // 3DOF-прицел контроллера в меню
    private boolean ctrlAimActive = false;
    private float ctrlAimYaw = 0f, ctrlAimPitch = 0f;
    private float ctrlAimRefYaw = 0f, ctrlAimRefPitch = 0f;
    private boolean ctrlAimRefSet = false;

    private boolean prevHandClick = false;
    private boolean prevCtrlClick = false;
    private boolean prevCtrlBack = false;
    private int dwellBtn = BTN_NONE;
    private long dwellStartMs = 0L;
    private float dwellProgress = 0f;

    // Краски (без аллокаций в onDraw)
    private final Paint pFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF tmpRect = new RectF();

    VrGestureOverlayView(Context c, Listener l) {
        super(c);
        this.listener = l;
        this.winterMode = Prefs.winterMode(c);
        pStroke.setStyle(Paint.Style.STROKE);
        pStroke.setStrokeCap(Paint.Cap.ROUND);
        pText.setTextAlign(Paint.Align.CENTER);
        pText.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
    }

    void setGameTitle(String title) {
        this.gameTitle = (title != null && !title.trim().isEmpty()) ? title.trim() : "VR";
    }

    void setStereo(boolean stereo) {
        if (this.stereo != stereo) {
            this.stereo = stereo;
            postInvalidate();
        }
    }

    void setEnabledGestures(boolean on) {
        this.handGesturesEnabled = on;
        if (!on && !ctrlHoldsEnabled && !menuOpen) {
            activeTrigger = TRIGGER_NONE;
            holdProgress = 0f;
            postInvalidate();
        }
    }

    void setControllerHoldsEnabled(boolean on) {
        this.ctrlHoldsEnabled = on;
        if (!on && (activeTrigger == TRIGGER_CTRL_RECENTER || activeTrigger == TRIGGER_CTRL_PAUSE)) {
            activeTrigger = TRIGGER_NONE;
            holdProgress = 0f;
            postInvalidate();
        }
    }

    void setControllerAim(boolean active, float yawRad, float pitchRad) {
        this.ctrlAimActive = active;
        this.ctrlAimYaw = yawRad;
        this.ctrlAimPitch = pitchRad;
    }

    void setWinterMode(boolean on) { this.winterMode = on; }
    boolean isMenuOpen() { return menuOpen; }

    void openPauseMenu() {
        if (menuOpen) return;
        menuOpen = true;
        selectedBtn = BTN_CONTINUE;
        hoveredBtn = BTN_NONE;
        dwellBtn = BTN_NONE;
        dwellProgress = 0f;
        activeTrigger = TRIGGER_NONE;
        holdProgress = 0f;
        ctrlAimRefSet = false;
        prevCtrlBack = true; // защита от мгновенного закрытия, пока кнопка ещё зажата
        prevCtrlClick = true;
        cooldownUntilMs = SystemClock.uptimeMillis() + COOLDOWN_MS;
        vibrate(45);
        if (listener != null) listener.onGesturePauseStateChanged(true);
        postInvalidate();
    }

    void closePauseMenu() {
        if (!menuOpen) return;
        menuOpen = false;
        hoveredBtn = BTN_NONE;
        dwellBtn = BTN_NONE;
        dwellProgress = 0f;
        ctrlAimRefSet = false;
        cooldownUntilMs = SystemClock.uptimeMillis() + 900L;
        if (listener != null) listener.onGesturePauseStateChanged(false);
        postInvalidate();
    }

    /** Совместимая перегрузка (без удержаний контроллера). */
    void update(HandTracker.Snapshot snap, boolean ctrlClick, boolean ctrlLeft, boolean ctrlRight, boolean ctrlBack) {
        update(snap, false, false, ctrlClick, ctrlLeft, ctrlRight, ctrlBack);
    }

    /** Обновляется каждые ~16–20 мс с UI-потока: обрабатывает жесты рук И удержания кнопок контроллера/геймпада. */
    void update(HandTracker.Snapshot snap,
                boolean ctrlRecenterHold, boolean ctrlPauseHold,
                boolean ctrlClick, boolean ctrlLeft, boolean ctrlRight, boolean ctrlBack) {
        long now = SystemClock.uptimeMillis();
        boolean needRedraw = (feedbackUntilMs > now);

        HandTracker.HandData hd = null;
        if (snap != null) {
            if (snap.hands[0].visible) hd = snap.hands[0];
            else if (snap.hands[1].visible) hd = snap.hands[1];
        }

        if (menuOpen) {
            // 1. Закрыть меню кнопкой Back (только на новом нажатии, не пока зажата после открытия!)
            if (ctrlBack && !prevCtrlBack) {
                prevCtrlBack = true;
                closePauseMenu();
                return;
            }
            prevCtrlBack = ctrlBack;

            // 2. Переключение кнопок влево/вправо (тачпад / D-pad / стик / Vol±)
            if (ctrlLeft) { selectedBtn = BTN_CLOSE; needRedraw = true; }
            if (ctrlRight) { selectedBtn = BTN_CONTINUE; needRedraw = true; }

            // 3. 3DOF-наведение контроллером (Gear VR / Daydream / Joy-Con IMU) прямо по карточкам меню!
            if (ctrlAimActive) {
                if (!ctrlAimRefSet) {
                    ctrlAimRefYaw = ctrlAimYaw;
                    ctrlAimRefPitch = ctrlAimPitch;
                    ctrlAimRefSet = true;
                }
                float dyaw = wrapAngle(ctrlAimYaw - ctrlAimRefYaw);
                float dpitch = ctrlAimPitch - ctrlAimRefPitch;
                pointerVis = true;
                pointerIsCtrl = true;
                pointerX = clamp(0.5f - dyaw * 0.95f, 0.08f, 0.92f);
                pointerY = clamp(0.54f - dpitch * 0.95f, 0.14f, 0.88f);
                int hit = hitMenuButton(pointerX, pointerY);
                if (hit != hoveredBtn) {
                    hoveredBtn = hit;
                    if (hit != BTN_NONE) selectedBtn = hit;
                }
                needRedraw = true;
            } else if (hd != null) {
                // 4. Наведение рукой (курсор + щипок/тычок или 1с удержание)
                pointerVis = true;
                pointerIsCtrl = false;
                pointerX = hd.aimX;
                pointerY = hd.aimY;
                int hit = hitMenuButton(pointerX, pointerY);
                if (hit != hoveredBtn) {
                    hoveredBtn = hit;
                    if (hit != BTN_NONE) selectedBtn = hit;
                }
                boolean hClick = hd.pinching || hd.fingerPressed;
                if (hClick && !prevHandClick && hit != BTN_NONE) {
                    prevHandClick = true;
                    executeMenuAction(hit);
                    return;
                }
                prevHandClick = hClick;

                if (hit != BTN_NONE) {
                    if (dwellBtn != hit) {
                        dwellBtn = hit;
                        dwellStartMs = now;
                        dwellProgress = 0f;
                    } else {
                        dwellProgress = Math.min(1f, (now - dwellStartMs) / (float) DWELL_CLICK_MS);
                        if (dwellProgress >= 1f) {
                            dwellBtn = BTN_NONE;
                            dwellProgress = 0f;
                            executeMenuAction(hit);
                            return;
                        }
                    }
                } else {
                    dwellBtn = BTN_NONE;
                    dwellProgress = 0f;
                }
                needRedraw = true;
            } else {
                if (pointerVis || dwellBtn != BTN_NONE) needRedraw = true;
                pointerVis = false;
                hoveredBtn = BTN_NONE;
                dwellBtn = BTN_NONE;
                dwellProgress = 0f;
                prevHandClick = false;
            }

            // 5. Подтверждение контроллером / геймпадом (Курок / Тап тачпада / A / R2)
            if (ctrlClick && !prevCtrlClick) {
                int target = (hoveredBtn != BTN_NONE) ? hoveredBtn : selectedBtn;
                prevCtrlClick = true;
                executeMenuAction(target);
                return;
            }
            prevCtrlClick = ctrlClick;

            if (needRedraw) postInvalidate();
            return;
        }

        prevCtrlClick = ctrlClick;
        prevCtrlBack = ctrlBack;
        prevHandClick = false;
        pointerVis = false;

        // Определяем активный триггер (контроллер имеет приоритет и работает даже без камеры/жестов рук!)
        int detected = TRIGGER_NONE;
        long targetMs = HAND_HOLD_MS;

        if (now >= cooldownUntilMs) {
            if (ctrlHoldsEnabled) {
                if (ctrlPauseHold) {
                    detected = TRIGGER_CTRL_PAUSE;
                    targetMs = CTRL_PAUSE_HOLD_MS;
                } else if (ctrlRecenterHold) {
                    detected = TRIGGER_CTRL_RECENTER;
                    targetMs = CTRL_RECENTER_HOLD_MS;
                }
            }
            if (detected == TRIGGER_NONE && handGesturesEnabled && snap != null) {
                for (int i = 0; i < 2; i++) {
                    HandTracker.HandData h = snap.hands[i];
                    if (!h.visible) continue;
                    if (h.thumbPinky) { detected = TRIGGER_HAND_PINKY; targetMs = HAND_HOLD_MS; break; }
                }
                if (detected == TRIGGER_NONE) {
                    for (int i = 0; i < 2; i++) {
                        HandTracker.HandData h = snap.hands[i];
                        if (!h.visible) continue;
                        if (h.okGesture) { detected = TRIGGER_HAND_OK; targetMs = HAND_HOLD_MS; break; }
                    }
                }
            }
        }

        if (detected != TRIGGER_NONE) {
            if (detected == activeTrigger) {
                lastSeenTriggerMs = now;
                long elapsed = now - holdStartMs;
                holdProgress = Math.min(1f, elapsed / (float) activeHoldTargetMs);
                needRedraw = true;
                if (elapsed >= activeHoldTargetMs) {
                    int fired = activeTrigger;
                    activeTrigger = TRIGGER_NONE;
                    holdProgress = 0f;
                    cooldownUntilMs = now + COOLDOWN_MS;
                    if (fired == TRIGGER_HAND_OK || fired == TRIGGER_CTRL_RECENTER) {
                        vibrate(40);
                        feedbackText = "✓ " + T.t("Камера возвращена");
                        feedbackUntilMs = now + 1700L;
                        if (listener != null) listener.onGestureRecenterCamera();
                    } else if (fired == TRIGGER_HAND_PINKY || fired == TRIGGER_CTRL_PAUSE) {
                        openPauseMenu();
                    }
                    postInvalidate();
                    return;
                }
            } else {
                activeTrigger = detected;
                activeHoldTargetMs = targetMs;
                holdStartMs = now;
                lastSeenTriggerMs = now;
                holdProgress = 0f;
                needRedraw = true;
            }
        } else if (activeTrigger != TRIGGER_NONE) {
            long grace = (activeTrigger == TRIGGER_CTRL_RECENTER || activeTrigger == TRIGGER_CTRL_PAUSE) ? 100L : DROP_GRACE_MS;
            if (now - lastSeenTriggerMs > grace) {
                activeTrigger = TRIGGER_NONE;
                holdProgress = 0f;
                needRedraw = true;
            } else {
                needRedraw = true;
            }
        }

        if (needRedraw) postInvalidate();
    }

    /** Обрабатывает нажатия геймпада / клавиатуры, когда открыто меню паузы. */
    boolean handleKeyEvent(int keyCode, boolean down, int repeatCount) {
        if (!menuOpen) return false;
        if (!down || repeatCount > 0) return true;
        if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            selectedBtn = BTN_CLOSE;
            hoveredBtn = BTN_NONE;
            postInvalidate();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            selectedBtn = BTN_CONTINUE;
            hoveredBtn = BTN_NONE;
            postInvalidate();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_BUTTON_B || keyCode == KeyEvent.KEYCODE_BACK
                || keyCode == KeyEvent.KEYCODE_BUTTON_START) {
            closePauseMenu();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_BUTTON_A || keyCode == KeyEvent.KEYCODE_BUTTON_R2
                || keyCode == KeyEvent.KEYCODE_BUTTON_R1 || keyCode == KeyEvent.KEYCODE_DPAD_CENTER
                || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_BUTTON_1) {
            int target = (hoveredBtn != BTN_NONE) ? hoveredBtn : selectedBtn;
            executeMenuAction(target);
            return true;
        }
        return true;
    }

    /** Переключение выбора левым стиком геймпада, пока открыто меню паузы. */
    void handleStickAxis(float stickX) {
        if (!menuOpen) return;
        if (stickX < -0.55f && selectedBtn != BTN_CLOSE) {
            selectedBtn = BTN_CLOSE;
            hoveredBtn = BTN_NONE;
            postInvalidate();
        } else if (stickX > 0.55f && selectedBtn != BTN_CONTINUE) {
            selectedBtn = BTN_CONTINUE;
            hoveredBtn = BTN_NONE;
            postInvalidate();
        }
    }

    private void executeMenuAction(int btn) {
        vibrate(30);
        if (btn == BTN_CLOSE) {
            closePauseMenu();
            if (listener != null) listener.onGestureCloseGame();
        } else {
            closePauseMenu();
        }
    }

    private int hitMenuButton(float nx, float ny) {
        float dClose = (float) Math.hypot((nx - 0.34f) * 1.15f, ny - 0.57f);
        float dCont  = (float) Math.hypot((nx - 0.66f) * 1.15f, ny - 0.57f);
        if (dClose < 0.16f) return BTN_CLOSE;
        if (dCont < 0.16f) return BTN_CONTINUE;
        return BTN_NONE;
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        if (!menuOpen) return false;
        if (e.getActionMasked() == MotionEvent.ACTION_UP) {
            int vw = Math.max(1, getWidth());
            int vh = Math.max(1, getHeight());
            float eyeW = stereo ? (vw * 0.5f) : vw;
            float localX = stereo ? (e.getX() % eyeW) : e.getX();
            float nx = localX / eyeW;
            float ny = e.getY() / vh;
            int hit = hitMenuButton(nx, ny);
            if (hit != BTN_NONE) executeMenuAction(hit);
            else executeMenuAction(nx < 0.5f ? BTN_CLOSE : BTN_CONTINUE);
        }
        return true;
    }

    @Override protected void onDraw(Canvas c) {
        long now = SystemClock.uptimeMillis();
        long showDelay = (activeTrigger == TRIGGER_CTRL_RECENTER || activeTrigger == TRIGGER_CTRL_PAUSE) ? 320L : 280L;
        boolean showHold = !menuOpen && activeTrigger != TRIGGER_NONE && (now - holdStartMs) >= showDelay;
        boolean showFeedback = !menuOpen && !showHold && feedbackUntilMs > now && !feedbackText.isEmpty();
        if (!menuOpen && !showHold && !showFeedback) return;

        int vw = getWidth(), vh = getHeight();
        if (vw <= 0 || vh <= 0) return;

        int eyes = stereo ? 2 : 1;
        float eyeW = stereo ? (vw * 0.5f) : vw;

        for (int e = 0; e < eyes; e++) {
            float ox = e * eyeW;
            c.save();
            c.clipRect(ox, 0f, ox + eyeW, vh);
            if (menuOpen) {
                drawPauseMenuEye(c, ox, eyeW, vh);
            } else if (showHold) {
                drawHoldRingEye(c, ox, eyeW, vh, now);
            } else if (showFeedback) {
                drawFeedbackEye(c, ox, eyeW, vh);
            }
            c.restore();
        }
    }

    private void drawHoldRingEye(Canvas c, float ox, float eyeW, float vh, long now) {
        float cx = ox + eyeW * 0.5f;
        float cy = vh * 0.50f;
        float base = Math.min(eyeW, vh);
        float r = base * 0.135f;

        boolean isRecenter = (activeTrigger == TRIGGER_HAND_OK || activeTrigger == TRIGGER_CTRL_RECENTER);
        boolean isCtrl = (activeTrigger == TRIGGER_CTRL_RECENTER || activeTrigger == TRIGGER_CTRL_PAUSE);
        int accent = isRecenter ? 0xFF28DF99 : 0xFFFF6B6B;

        pFill.setColor(0xC80C121C);
        c.drawCircle(cx, cy, r * 1.24f, pFill);

        pStroke.setStrokeWidth(Math.max(4f, r * 0.16f));
        pStroke.setColor(0x38FFFFFF);
        tmpRect.set(cx - r, cy - r, cx + r, cy + r);
        c.drawArc(tmpRect, -90f, 360f, false, pStroke);

        pStroke.setColor(accent);
        c.drawArc(tmpRect, -90f, 360f * holdProgress, false, pStroke);

        long remMs = Math.max(0L, activeHoldTargetMs - (now - holdStartMs));
        int secLeft = Math.max(1, (int) Math.ceil(remMs / 1000.0));
        String icon = isRecenter ? (isCtrl ? "⌖ " : "👌 ") : "⏸ ";
        pText.setColor(Color.WHITE);
        pText.setTextSize(r * 0.62f);
        c.drawText(icon + secLeft + "с", cx, cy + r * 0.22f, pText);

        String sub = isRecenter ? T.t("Возврат камеры") : T.t("Меню паузы");
        pText.setTextSize(Math.max(12f, base * 0.036f));
        float tw = pText.measureText(sub) + base * 0.06f;
        float py = cy + r * 1.56f;
        float bh = base * 0.068f;
        pFill.setColor(0xCC0C121C);
        tmpRect.set(cx - tw * 0.5f, py - bh * 0.65f, cx + tw * 0.5f, py + bh * 0.45f);
        c.drawRoundRect(tmpRect, bh * 0.45f, bh * 0.45f, pFill);
        pText.setColor(accent);
        c.drawText(sub, cx, py + base * 0.008f, pText);
    }

    private void drawFeedbackEye(Canvas c, float ox, float eyeW, float vh) {
        float cx = ox + eyeW * 0.5f;
        float cy = vh * 0.24f;
        float base = Math.min(eyeW, vh);
        pText.setTextSize(Math.max(13f, base * 0.042f));
        float tw = pText.measureText(feedbackText) + base * 0.09f;
        float bh = base * 0.088f;

        pFill.setColor(0xDE0A1C16);
        tmpRect.set(cx - tw * 0.5f, cy - bh * 0.5f, cx + tw * 0.5f, cy + bh * 0.5f);
        c.drawRoundRect(tmpRect, bh * 0.48f, bh * 0.48f, pFill);
        pStroke.setStrokeWidth(Math.max(2f, base * 0.006f));
        pStroke.setColor(0xFF28DF99);
        c.drawRoundRect(tmpRect, bh * 0.48f, bh * 0.48f, pStroke);

        pText.setColor(0xFFF0FFF9);
        c.drawText(feedbackText, cx, cy + base * 0.015f, pText);
    }

    private void drawPauseMenuEye(Canvas c, float ox, float eyeW, float vh) {
        pFill.setColor(0x8804070C);
        c.drawRect(ox, 0f, ox + eyeW, vh, pFill);

        float cx = ox + eyeW * 0.5f;
        float cy = vh * 0.50f;
        float base = Math.min(eyeW, vh);
        float cardW = Math.min(eyeW * 0.78f, base * 0.96f);
        float cardH = cardW * 0.56f;

        tmpRect.set(cx - cardW * 0.5f, cy - cardH * 0.5f, cx + cardW * 0.5f, cy + cardH * 0.5f);
        pFill.setColor(0xEC121822);
        c.drawRoundRect(tmpRect, cardH * 0.11f, cardH * 0.11f, pFill);
        pStroke.setStrokeWidth(Math.max(2.5f, base * 0.006f));
        pStroke.setColor(0x6640C4FF);
        c.drawRoundRect(tmpRect, cardH * 0.11f, cardH * 0.11f, pStroke);

        if (winterMode) {
            WinterScene3D.drawMiniGarland(c, tmpRect.left + cardW * 0.06f, tmpRect.right - cardW * 0.06f,
                    tmpRect.top + cardH * 0.04f, cardH * 0.04f, 9);
        }

        pText.setColor(Color.WHITE);
        pText.setTextSize(cardH * 0.125f);
        String t = gameTitle.length() > 24 ? gameTitle.substring(0, 23) + "…" : gameTitle;
        c.drawText(t, cx, tmpRect.top + cardH * 0.24f, pText);

        pText.setColor(0xFFA8BACD);
        pText.setTextSize(cardH * 0.075f);
        c.drawText(T.t("Приостановлено"), cx, tmpRect.top + cardH * 0.36f, pText);

        float btnR = cardH * 0.175f;
        float btnY = tmpRect.top + cardH * 0.62f;
        float closeX = ox + eyeW * 0.34f;
        float contX  = ox + eyeW * 0.66f;
        closeX = Math.max(tmpRect.left + cardW * 0.28f, Math.min(cx - btnR * 1.45f, closeX));
        contX  = Math.min(tmpRect.right - cardW * 0.28f, Math.max(cx + btnR * 1.45f, contX));

        boolean closeHi = (hoveredBtn == BTN_CLOSE) || (hoveredBtn == BTN_NONE && selectedBtn == BTN_CLOSE);
        boolean contHi  = (hoveredBtn == BTN_CONTINUE) || (hoveredBtn == BTN_NONE && selectedBtn == BTN_CONTINUE);

        drawCircleButton(c, closeX, btnY, btnR, "✕", T.t("Закрыть"), closeHi, 0xFFE54B5C,
                dwellBtn == BTN_CLOSE ? dwellProgress : 0f, cardH);
        drawCircleButton(c, contX, btnY, btnR, "▶", T.t("Продолжить"), contHi, 0xFF28DF99,
                dwellBtn == BTN_CONTINUE ? dwellProgress : 0f, cardH);

        if (pointerVis) {
            float hx = ox + pointerX * eyeW;
            float hy = pointerY * vh;
            float cr = Math.max(6f, base * 0.018f);
            pFill.setColor(pointerIsCtrl ? 0xEE28DF99 : 0xEE38E8FF);
            c.drawCircle(hx, hy, cr, pFill);
            pStroke.setStrokeWidth(Math.max(2f, cr * 0.28f));
            pStroke.setColor(Color.WHITE);
            c.drawCircle(hx, hy, cr, pStroke);
        }
    }

    private void drawCircleButton(Canvas c, float cx, float cy, float r, String sym, String label,
                                  boolean highlighted, int accentCol, float dwell, float cardH) {
        pFill.setColor(highlighted ? accentCol : 0xFF1F2B3B);
        c.drawCircle(cx, cy, r, pFill);

        pStroke.setStrokeWidth(highlighted ? Math.max(3.5f, r * 0.09f) : Math.max(2f, r * 0.05f));
        pStroke.setColor(highlighted ? Color.WHITE : 0x66FFFFFF);
        c.drawCircle(cx, cy, r, pStroke);

        if (dwell > 0.02f) {
            pStroke.setStrokeWidth(Math.max(4f, r * 0.12f));
            pStroke.setColor(Color.WHITE);
            tmpRect.set(cx - r * 1.12f, cy - r * 1.12f, cx + r * 1.12f, cy + r * 1.12f);
            c.drawArc(tmpRect, -90f, 360f * dwell, false, pStroke);
        }

        if (winterMode) {
            WinterScene3D.drawSnowCapOnCircle(c, cx, cy, r, r * 0.24f);
        }

        pText.setColor(highlighted ? 0xFF071510 : Color.WHITE);
        pText.setTextSize(r * 0.88f);
        c.drawText(sym, cx, cy + r * 0.31f, pText);

        pText.setColor(highlighted ? Color.WHITE : 0xFFC5D4E4);
        pText.setTextSize(cardH * 0.082f);
        c.drawText(label, cx, cy + r + cardH * 0.125f, pText);
    }

    private void vibrate(int ms) {
        try {
            Vibrator v = (Vibrator) getContext().getSystemService(Context.VIBRATOR_SERVICE);
            if (v == null || !v.hasVibrator()) return;
            if (Build.VERSION.SDK_INT >= 26) {
                v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE));
            } else {
                v.vibrate(ms);
            }
        } catch (Throwable ignored) { }
    }

    private static float clamp(float v, float lo, float hi) { return v < lo ? lo : (v > hi ? hi : v); }
    private static float wrapAngle(float a) {
        while (a > Math.PI) a -= (float) (2.0 * Math.PI);
        while (a < -Math.PI) a += (float) (2.0 * Math.PI);
        return a;
    }
}
