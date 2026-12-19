package com.cardboardsbs;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.opengl.Matrix;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;
import java.util.Locale;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/**
 * Экран подключения, проверки и калибровки контроллеров Nintendo Switch Joy-Con
 * и Samsung Gear VR Controller (без очков).
 */
public class ControllerTestActivity extends Activity implements GLSurfaceView.Renderer, GearVrController.Listener, DaydreamController.Listener {

    private static final int REQ_BLE = 98;

    private GLSurfaceView gl;
    private ControllerMesh joyconMesh;
    private ControllerMesh gearvrMesh;
    private ControllerMesh daydreamMesh;
    private GearVrController gearVr;
    private DaydreamController daydream;
    private MotionControllerInput motionInput;
    private final Handler uiH = new Handler(Looper.getMainLooper());

    private TextView infoView, gCheckView, checklistView, logView, calStatusView, sensValView;
    private Button modelBtn, connectBtn, ddConnectBtn, tabTestBtn, tabCalBtn, tpCalBtn, quickZeroBtn, gyroCalBtn;
    private LinearLayout testPanel, calPanel;
    private CheckBox cbInvYaw, cbInvPitch, cbInvRoll, cbTpInvX, cbTpInvY, cbTpSwap;
    private SeekBar sensSeek;

    private int previewMode = Prefs.CTRL_GEARVR;
    private final float[] projMat = new float[16];
    private final float[] viewMat = new float[16];
    private final float[] vpMat = new float[16];
    private final float[] modelMat = new float[16];
    private final float[] eyePos = {0f, 0.08f, 0.23f};
    private final float[] euler = new float[3];
    private final float[] rawGyro = new float[3];
    private final float[] bias = new float[3];

    private volatile float stickX = 0f, stickY = 0f;
    private volatile boolean triggerDown = false;
    private volatile String lastKeyStr = "—";
    private long startMs = 0L;

    private int gvrTestedBtns = 0;
    private boolean gvrTestedSwipe = false;
    private int jcTestedMask = 0;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            updateInfo();
            uiH.postDelayed(this, 100L);
        }
    };

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        T.load(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        startMs = System.currentTimeMillis();

        int saved = Prefs.ctrlModelPref(this);
        previewMode = (saved == Prefs.CTRL_JOYCON) ? Prefs.CTRL_JOYCON : (saved == Prefs.CTRL_DAYDREAM ? Prefs.CTRL_DAYDREAM : Prefs.CTRL_GEARVR);

        gearVr = new GearVrController(this);
        gearVr.setListener(this);
        daydream = new DaydreamController(this);
        daydream.setListener(this);
        motionInput = new MotionControllerInput(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF10141C);
        Compat.applySafeSystemInsets(root, dp(10), dp(10), dp(10), dp(10));

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        TextView title = new TextView(this);
        title.setText(T.t("Контроллеры 3D"));
        title.setTextColor(Color.WHITE);
        title.setTextSize(17);
        title.setTypeface(null, Typeface.BOLD);
        top.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        tabTestBtn = new Button(this);
        tabTestBtn.setAllCaps(false);
        tabTestBtn.setText(T.t("Проверка"));
        tabTestBtn.setOnClickListener(v -> showTab(false));
        top.addView(tabTestBtn);

        tabCalBtn = new Button(this);
        tabCalBtn.setAllCaps(false);
        tabCalBtn.setText(T.t("Калибровка"));
        tabCalBtn.setOnClickListener(v -> showTab(true));
        top.addView(tabCalBtn);
        root.addView(top);

        FrameLayout glWrap = new FrameLayout(this);
        gl = new GLSurfaceView(this);
        gl.setEGLContextClientVersion(2);
        gl.setPreserveEGLContextOnPause(true);
        gl.setRenderer(this);
        glWrap.addView(gl, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(170));
        glp.topMargin = dp(6);
        glp.bottomMargin = dp(6);
        root.addView(glWrap, glp);

        infoView = new TextView(this);
        infoView.setTextColor(0xFFE0ECFF);
        infoView.setTextSize(11.5f);
        infoView.setTypeface(Typeface.MONOSPACE);
        infoView.setPadding(dp(8), dp(6), dp(8), dp(6));
        infoView.setBackgroundColor(0xFF182030);
        root.addView(infoView);

        ScrollView sv = new ScrollView(this);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        sv.addView(body);
        root.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // ---- Вкладка «Проверка» ----
        testPanel = new LinearLayout(this);
        testPanel.setOrientation(LinearLayout.VERTICAL);
        testPanel.setPadding(0, dp(6), 0, dp(4));

        gCheckView = new TextView(this);
        gCheckView.setTextColor(0xFFB0BEC5);
        gCheckView.setTextSize(12);
        gCheckView.setPadding(dp(4), dp(2), dp(4), dp(6));
        testPanel.addView(gCheckView);

        checklistView = new TextView(this);
        checklistView.setTextColor(0xFFC8E6C9);
        checklistView.setTextSize(12.5f);
        checklistView.setTypeface(Typeface.MONOSPACE);
        checklistView.setPadding(dp(8), dp(6), dp(8), dp(6));
        checklistView.setBackgroundColor(0xFF141B26);
        testPanel.addView(checklistView);

        LinearLayout testBtns = new LinearLayout(this);
        testBtns.setOrientation(LinearLayout.HORIZONTAL);
        Button clearChkBtn = new Button(this);
        clearChkBtn.setAllCaps(false);
        clearChkBtn.setText(T.t("Сбросить чек-лист"));
        clearChkBtn.setOnClickListener(v -> {
            gvrTestedBtns = 0; gvrTestedSwipe = false; jcTestedMask = 0; lastKeyStr = "—";
            updateInfo();
        });
        testBtns.addView(clearChkBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button btSettingsBtn = new Button(this);
        btSettingsBtn.setAllCaps(false);
        btSettingsBtn.setText(T.t("Настройки BT"));
        btSettingsBtn.setOnClickListener(v -> {
            if (!gearVr.requestBond()) {
                try { startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)); }
                catch (Throwable ignored) { }
            } else {
                Toast.makeText(this, T.t("Запрос сопряжения Bluetooth отправлен"), Toast.LENGTH_SHORT).show();
            }
        });
        testBtns.addView(btSettingsBtn);
        testPanel.addView(testBtns);

        LinearLayout logHeader = new LinearLayout(this);
        logHeader.setOrientation(LinearLayout.HORIZONTAL);
        TextView logLbl = new TextView(this);
        logLbl.setText(T.t("Журнал связи BLE (Gear VR)"));
        logLbl.setTextColor(0xFF90CAF9);
        logLbl.setTextSize(12);
        logLbl.setPadding(dp(4), dp(8), dp(4), dp(2));
        logHeader.addView(logLbl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button copyLogBtn = new Button(this);
        copyLogBtn.setAllCaps(false);
        copyLogBtn.setText(T.t("Копировать лог"));
        copyLogBtn.setOnClickListener(v -> copyBleLog());
        logHeader.addView(copyLogBtn);
        testPanel.addView(logHeader);

        logView = new TextView(this);
        logView.setTextColor(0xFFB0BEC5);
        logView.setTextSize(11);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setPadding(dp(8), dp(6), dp(8), dp(6));
        logView.setBackgroundColor(0xFF141B26);
        testPanel.addView(logView);

        TextView pairHint = new TextView(this);
        pairHint.setTextColor(0xFFB0BEC5);
        pairHint.setTextSize(12);
        pairHint.setPadding(dp(4), dp(6), dp(4), dp(4));
        pairHint.setText(T.t("Важно для стабильной связи без обрывов: сначала спарь Gear VR Controller в системных настройках Bluetooth (кнопка «Настройки BT» выше, удерживая Home на контроллере), затем нажми «Подключить Gear VR (BLE)»."));
        testPanel.addView(pairHint);
        body.addView(testPanel);

        // ---- Вкладка «Калибровка» ----
        calPanel = new LinearLayout(this);
        calPanel.setOrientation(LinearLayout.VERTICAL);
        calPanel.setPadding(0, dp(6), 0, dp(4));
        calPanel.setVisibility(View.GONE);

        calStatusView = new TextView(this);
        calStatusView.setTextColor(0xFFFFE082);
        calStatusView.setTextSize(12.5f);
        calStatusView.setPadding(dp(6), dp(4), dp(6), dp(6));
        calStatusView.setText(T.t("Выбери шаг калибровки ниже (изменения сохраняются автоматически)."));
        calPanel.addView(calStatusView);

        quickZeroBtn = new Button(this);
        quickZeroBtn.setAllCaps(false);
        quickZeroBtn.setText(T.t("1. Быстрый ноль гироскопа (2 с, положить ровно)"));
        quickZeroBtn.setOnClickListener(v -> startCalibration(true));
        calPanel.addView(quickZeroBtn);

        gyroCalBtn = new Button(this);
        gyroCalBtn.setAllCaps(false);
        gyroCalBtn.setText(T.t("2. Автокалибровка осей (3 шага, ~8 с)"));
        gyroCalBtn.setOnClickListener(v -> startCalibration(false));
        calPanel.addView(gyroCalBtn);

        tpCalBtn = new Button(this);
        tpCalBtn.setAllCaps(false);
        tpCalBtn.setText(T.t("3. Калибровать тачпад Gear VR (края)"));
        tpCalBtn.setOnClickListener(v -> toggleTouchpadCal());
        calPanel.addView(tpCalBtn);

        TextView modeLbl = new TextView(this);
        modeLbl.setText(T.t("Режим BLE-связи Gear VR (для неподдерживаемых телефонов)"));
        modeLbl.setTextColor(Color.WHITE);
        modeLbl.setPadding(dp(4), dp(8), dp(4), dp(2));
        calPanel.addView(modeLbl);

        String[] connLabels = new String[GearVrController.VARS.length + 1];
        connLabels[0] = T.t("Авто: подбирает сам");
        for (int i = 0; i < GearVrController.VARS.length; i++) {
            connLabels[i + 1] = (i + 1) + ". " + GearVrController.VARS[i].name;
        }
        Spinner connSp = new Spinner(this);
        connSp.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, connLabels));
        int savedMode = Prefs.gvrConnMode(this);
        connSp.setSelection(savedMode < 0 ? 0 : Math.min(GearVrController.VARS.length, savedMode + 1));
        connSp.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                Prefs.setGvrConnMode(ControllerTestActivity.this, pos == 0 ? -1 : (pos - 1));
            }
            @Override public void onNothingSelected(AdapterView<?> p) { }
        });
        calPanel.addView(connSp);

        sensValView = new TextView(this);
        sensValView.setTextColor(Color.WHITE);
        sensValView.setPadding(dp(4), dp(8), dp(4), dp(2));
        calPanel.addView(sensValView);

        sensSeek = new SeekBar(this);
        sensSeek.setMax(150);
        int initSens = Math.round((Prefs.gvrSens(this) - 0.5f) * 100f);
        sensSeek.setProgress(Math.max(0, Math.min(150, initSens)));
        updateSensLabel(sensSeek.getProgress());
        sensSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                float s = 0.5f + p / 100f;
                Prefs.setGvrSens(ControllerTestActivity.this, s);
                gearVr.reloadCalibration();
                updateSensLabel(p);
            }
            @Override public void onStartTrackingTouch(SeekBar sb) { }
            @Override public void onStopTrackingTouch(SeekBar sb) { }
        });
        calPanel.addView(sensSeek);

        cbInvYaw = mkCheck(calPanel, T.t("Инверсия Yaw (влево ↔ вправо)"),
                isGvrActive() ? Prefs.gvrInvYaw(this) : Prefs.jcInvYaw(this), v -> applyAxisPrefs());
        cbInvPitch = mkCheck(calPanel, T.t("Инверсия Pitch (вверх ↔ вниз)"),
                isGvrActive() ? Prefs.gvrInvPitch(this) : Prefs.jcInvPitch(this), v -> applyAxisPrefs());
        cbInvRoll = mkCheck(calPanel, T.t("Инверсия Roll (крен)"),
                isGvrActive() ? Prefs.gvrInvRoll(this) : Prefs.jcInvRoll(this), v -> applyAxisPrefs());
        cbTpInvX = mkCheck(calPanel, T.t("Gear VR тачпад: инверсия X"), Prefs.gvrTpInvX(this), v -> applyAxisPrefs());
        cbTpInvY = mkCheck(calPanel, T.t("Gear VR тачпад: инверсия Y"), Prefs.gvrTpInvY(this), v -> applyAxisPrefs());
        cbTpSwap = mkCheck(calPanel, T.t("Gear VR тачпад: поменять X ↔ Y"), Prefs.gvrTpSwap(this), v -> applyAxisPrefs());

        Button resetCalBtn = new Button(this);
        resetCalBtn.setAllCaps(false);
        resetCalBtn.setText(T.t("Сбросить калибровку контроллеров"));
        resetCalBtn.setOnClickListener(v -> {
            gearVr.cancelWizard();
            Prefs.resetCtrlCalibration(this);
            gearVr.reloadCalibration();
            daydream.reloadCalibration();
            motionInput.reloadCalibration();
            sensSeek.setProgress(50);
            syncCheckboxesFromPrefs();
            updateCalButtons(false);
            calStatusView.setTextColor(0xFFA5D6A7);
            calStatusView.setText(T.t("Калибровка сброшена к значениям по умолчанию ✓"));
        });
        calPanel.addView(resetCalBtn);
        body.addView(calPanel);

        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        connectBtn = new Button(this);
        connectBtn.setAllCaps(false);
        connectBtn.setText(T.t("Подключить Gear VR (BLE)"));
        connectBtn.setOnClickListener(v -> toggleGearVr());
        row1.addView(connectBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        ddConnectBtn = new Button(this);
        ddConnectBtn.setAllCaps(false);
        ddConnectBtn.setText(T.t("Daydream (BLE)"));
        ddConnectBtn.setOnClickListener(v -> toggleDaydream());
        row1.addView(ddConnectBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button recenterBtn = new Button(this);
        recenterBtn.setAllCaps(false);
        recenterBtn.setText(T.t("Центр 3DOF"));
        recenterBtn.setOnClickListener(v -> {
            gearVr.recenter();
            daydream.recenter();
            motionInput.recenter();
            Toast.makeText(this, T.t("Ориентация обнулена"), Toast.LENGTH_SHORT).show();
        });
        row1.addView(recenterBtn);
        root.addView(row1);

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        modelBtn = new Button(this);
        modelBtn.setAllCaps(false);
        updateModelBtnText();
        modelBtn.setOnClickListener(v -> {
            previewMode = (previewMode == Prefs.CTRL_GEARVR) ? Prefs.CTRL_DAYDREAM : (previewMode == Prefs.CTRL_DAYDREAM ? Prefs.CTRL_JOYCON : Prefs.CTRL_GEARVR);
            updateModelBtnText();
            syncCheckboxesFromPrefs();
        });
        row2.addView(modelBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button closeBtn = new Button(this);
        closeBtn.setAllCaps(false);
        closeBtn.setText(T.t("Закрыть"));
        closeBtn.setOnClickListener(v -> finish());
        row2.addView(closeBtn);
        root.addView(row2);

        setContentView(root);
        showTab(false);
        updateInfo();
    }

    private void copyBleLog() {
        String txt = (infoView != null ? infoView.getText().toString() : "")
                + "\n---\n" + gearVr.getLogText();
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("gearvr_ble_log", txt));
            Toast.makeText(this, T.t("Журнал BLE скопирован"), Toast.LENGTH_SHORT).show();
        }
    }

    private boolean isGvrActive() { return previewMode == Prefs.CTRL_GEARVR; }

    private void showTab(boolean cal) {
        testPanel.setVisibility(cal ? View.GONE : View.VISIBLE);
        calPanel.setVisibility(cal ? View.VISIBLE : View.GONE);
        tabTestBtn.setAlpha(cal ? 0.65f : 1.0f);
        tabCalBtn.setAlpha(cal ? 1.0f : 0.65f);
        if (cal) syncCheckboxesFromPrefs();
    }

    private CheckBox mkCheck(LinearLayout parent, String label, boolean checked, View.OnClickListener onClick) {
        CheckBox cb = new CheckBox(this);
        cb.setText(label);
        cb.setTextColor(Color.WHITE);
        cb.setChecked(checked);
        cb.setOnClickListener(onClick);
        parent.addView(cb);
        return cb;
    }

    private void syncCheckboxesFromPrefs() {
        if (cbInvYaw == null) return;
        if (isGvrActive()) {
            cbInvYaw.setChecked(Prefs.gvrInvYaw(this));
            cbInvPitch.setChecked(Prefs.gvrInvPitch(this));
            cbInvRoll.setChecked(Prefs.gvrInvRoll(this));
        } else if (previewMode == Prefs.CTRL_DAYDREAM) {
            cbInvYaw.setChecked(Prefs.ddInvYaw(this));
            cbInvPitch.setChecked(Prefs.ddInvPitch(this));
            cbInvRoll.setChecked(Prefs.ddInvRoll(this));
        } else {
            cbInvYaw.setChecked(Prefs.jcInvYaw(this));
            cbInvPitch.setChecked(Prefs.jcInvPitch(this));
            cbInvRoll.setChecked(Prefs.jcInvRoll(this));
        }
        cbTpInvX.setChecked(Prefs.gvrTpInvX(this));
        cbTpInvY.setChecked(Prefs.gvrTpInvY(this));
        cbTpSwap.setChecked(Prefs.gvrTpSwap(this));
    }

    private void applyAxisPrefs() {
        if (isGvrActive()) {
            Prefs.setGvrInvYaw(this, cbInvYaw.isChecked());
            Prefs.setGvrInvPitch(this, cbInvPitch.isChecked());
            Prefs.setGvrInvRoll(this, cbInvRoll.isChecked());
        } else if (previewMode == Prefs.CTRL_DAYDREAM) {
            Prefs.setDdInvYaw(this, cbInvYaw.isChecked());
            Prefs.setDdInvPitch(this, cbInvPitch.isChecked());
            Prefs.setDdInvRoll(this, cbInvRoll.isChecked());
        } else {
            Prefs.setJcInvYaw(this, cbInvYaw.isChecked());
            Prefs.setJcInvPitch(this, cbInvPitch.isChecked());
            Prefs.setJcInvRoll(this, cbInvRoll.isChecked());
        }
        Prefs.setGvrTpInvX(this, cbTpInvX.isChecked());
        Prefs.setGvrTpInvY(this, cbTpInvY.isChecked());
        Prefs.setGvrTpSwap(this, cbTpSwap.isChecked());
        gearVr.reloadCalibration();
        motionInput.reloadCalibration();
    }

    private void updateSensLabel(int p) {
        sensValView.setText(String.format(Locale.US, T.t("Чувствительность поворота: %.2fx"), 0.5f + p / 100f));
    }

    private void updateCalButtons(boolean running) {
        quickZeroBtn.setText(running
                ? T.t("Отменить калибровку")
                : T.t("1. Быстрый ноль гироскопа (2 с, положить ровно)"));
        gyroCalBtn.setText(running
                ? T.t("Отменить калибровку")
                : T.t("2. Автокалибровка осей (3 шага, ~8 с)"));
    }

    private void startCalibration(boolean quickZeroOnly) {
        if (gearVr.isWizardActive()) {
            gearVr.cancelWizard();
            updateCalButtons(false);
            calStatusView.setTextColor(0xFFB0BEC5);
            calStatusView.setText(T.t("Калибровка отменена."));
            return;
        }
        if (isGvrActive() && gearVr.isConnected()) {
            updateCalButtons(true);
            calStatusView.setTextColor(0xFFFFE082);
            GearVrController.WizardCallback cb = (msg, isErr, finished) -> {
                calStatusView.setTextColor(isErr ? 0xFFFFAB91 : (finished ? 0xFFA5D6A7 : 0xFFFFE082));
                calStatusView.setText(msg);
                if (finished) updateCalButtons(false);
            };
            if (quickZeroOnly) gearVr.startQuickZeroCalibration(cb);
            else gearVr.startWizard(cb);
        } else if (!isGvrActive() && motionInput.hasLiveImu()) {
            calStatusView.setTextColor(0xFFFFE082);
            calStatusView.setText(T.t("Положи Joy-Con на стол и не двигай… 0%"));
            motionInput.startGyroCalibration(new MotionControllerInput.GyroCalCallback() {
                @Override public void onProgress(int pct) {
                    calStatusView.setText(T.t("Положи Joy-Con на стол и не двигай… ") + pct + "%");
                }
                @Override public void onDone(float bx, float by, float bz) {
                    motionInput.recenter();
                    calStatusView.setTextColor(0xFFA5D6A7);
                    calStatusView.setText(String.format(Locale.US,
                            T.t("Гироскоп Joy-Con откалиброван ✓ (смещение: %.3f, %.3f, %.3f рад/с)"), bx, by, bz));
                }
            });
        } else {
            calStatusView.setTextColor(0xFFFFAB91);
            calStatusView.setText(T.t("Сначала подключи контроллер с гироскопом (Gear VR или Joy-Con IMU)"));
        }
    }

    private void toggleTouchpadCal() {
        if (!gearVr.isConnected()) {
            calStatusView.setTextColor(0xFFFFAB91);
            calStatusView.setText(T.t("Сначала подключи Gear VR Controller по BLE"));
            return;
        }
        if (!gearVr.isCalibratingTouchpad()) {
            gearVr.startTouchpadCalibration();
            tpCalBtn.setText(T.t("Сохранить границы тачпада"));
            calStatusView.setTextColor(0xFFFFE082);
            calStatusView.setText(T.t("Води пальцем по краям и кругу тачпада Gear VR, затем нажми «Сохранить»…"));
        } else {
            boolean ok = gearVr.finishTouchpadCalibration();
            tpCalBtn.setText(T.t("3. Калибровать тачпад Gear VR (края)"));
            calStatusView.setTextColor(ok ? 0xFFA5D6A7 : 0xFFFFAB91);
            calStatusView.setText(ok
                    ? (T.t("Тачпад откалиброван ✓ ") + gearVr.getTouchpadCalPreview())
                    : T.t("Мало данных — проведи пальцем по всему кругу тачпада и попробуй снова"));
        }
    }

    private void updateModelBtnText() {
        modelBtn.setText(previewMode == Prefs.CTRL_GEARVR ? T.t("3D: Gear VR Controller")
                : (previewMode == Prefs.CTRL_DAYDREAM ? T.t("3D: Daydream Controller") : T.t("3D: Joy-Con (Red)")));
    }

    private void toggleDaydream() {
        if (daydream.isGattConnected() || daydream.getState() == DaydreamController.STATE_CONNECTING
                || daydream.getState() == DaydreamController.STATE_SCANNING) {
            daydream.disconnect();
            ddConnectBtn.setText(T.t("Daydream (BLE)"));
            return;
        }
        if (!GearVrController.hasPermissions(this)) {
            requestPermissions(GearVrController.requiredPermissions(), REQ_BLE);
            return;
        }
        previewMode = Prefs.CTRL_DAYDREAM;
        updateModelBtnText();
        syncCheckboxesFromPrefs();
        daydream.startConnect(true);
    }

    @Override public void onDaydreamStateChanged(int state, String message) {
        boolean busy = (state == DaydreamController.STATE_CONNECTED
                || state == DaydreamController.STATE_CONNECTING
                || state == DaydreamController.STATE_SCANNING);
        ddConnectBtn.setText(busy ? T.t("Откл. Daydream") : T.t("Daydream (BLE)"));
        updateInfo();
    }

    @Override public void onDaydreamButton(int btnMask, boolean down) {
        if (down) lastKeyStr = "Daydream:0x" + Integer.toHexString(btnMask);
    }

    @Override public void onDaydreamScroll(float deltaY, float deltaX) { }

    private void toggleGearVr() {
        if (gearVr.isGattConnected() || gearVr.getState() == GearVrController.STATE_CONNECTING
                || gearVr.getState() == GearVrController.STATE_SCANNING) {
            gearVr.disconnect();
            connectBtn.setText(T.t("Подключить Gear VR (BLE)"));
            return;
        }
        if (!GearVrController.hasPermissions(this)) {
            requestPermissions(GearVrController.requiredPermissions(), REQ_BLE);
            return;
        }
        previewMode = Prefs.CTRL_GEARVR;
        updateModelBtnText();
        gearVr.startConnect(true);
    }

    @Override public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req == REQ_BLE) {
            boolean allOk = res.length > 0;
            for (int r : res) if (r != PackageManager.PERMISSION_GRANTED) allOk = false;
            if (allOk) toggleGearVr();
            else Toast.makeText(this, T.t("Нужно разрешение Bluetooth для Gear VR"), Toast.LENGTH_LONG).show();
        }
    }

    @Override public void onStateChanged(int state, String message) {
        boolean busy = (state == GearVrController.STATE_CONNECTED
                || state == GearVrController.STATE_CONNECTING
                || state == GearVrController.STATE_SCANNING);
        connectBtn.setText(busy ? T.t("Отключить Gear VR") : T.t("Подключить Gear VR (BLE)"));
        if (!gearVr.isWizardActive()) updateCalButtons(false);
        updateInfo();
    }

    @Override public void onButtonEvent(int btnMask, boolean down) {
        if (down) {
            gvrTestedBtns |= btnMask;
            lastKeyStr = "GearVR:0x" + Integer.toHexString(btnMask);
        }
    }

    @Override public void onTouchScroll(float deltaY, float deltaX) {
        if (Math.hypot(deltaX, deltaY) > 0.05f) gvrTestedSwipe = true;
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        if (k == KeyEvent.KEYCODE_BACK && (e.getSource() & InputDevice.SOURCE_GAMEPAD) != InputDevice.SOURCE_GAMEPAD) {
            return super.dispatchKeyEvent(e);
        }
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        if (down) {
            lastKeyStr = KeyEvent.keyCodeToString(k);
            if (k == KeyEvent.KEYCODE_BUTTON_A || k == KeyEvent.KEYCODE_BUTTON_R2) jcTestedMask |= 1;
            else if (k == KeyEvent.KEYCODE_BUTTON_B) jcTestedMask |= 2;
            else if (k == KeyEvent.KEYCODE_BUTTON_X) jcTestedMask |= 4;
            else if (k == KeyEvent.KEYCODE_BUTTON_Y) jcTestedMask |= 8;
            else if (k == KeyEvent.KEYCODE_BUTTON_L1) jcTestedMask |= 16;
            else if (k == KeyEvent.KEYCODE_BUTTON_R1) jcTestedMask |= 32;
            if (motionInput.isJoyConConnected()) {
                previewMode = Prefs.CTRL_JOYCON;
                updateModelBtnText();
            }
        }
        if (k == KeyEvent.KEYCODE_BUTTON_A || k == KeyEvent.KEYCODE_BUTTON_R2 || k == KeyEvent.KEYCODE_BUTTON_R1) {
            triggerDown = down;
            return true;
        }
        if (k == KeyEvent.KEYCODE_BUTTON_Y && down) {
            motionInput.recenter();
            return true;
        }
        return true;
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent e) {
        if ((e.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) {
            float rx = e.getAxisValue(MotionEvent.AXIS_Z);
            float ry = e.getAxisValue(MotionEvent.AXIS_RZ);
            if (Math.abs(rx) < 0.12f && Math.abs(ry) < 0.12f) {
                rx = e.getAxisValue(MotionEvent.AXIS_X);
                ry = e.getAxisValue(MotionEvent.AXIS_Y);
            }
            stickX = Math.abs(rx) < 0.12f ? 0f : rx;
            stickY = Math.abs(ry) < 0.12f ? 0f : ry;
            if (Math.abs(stickX) > 0.25f || Math.abs(stickY) > 0.25f) jcTestedMask |= 64;
            triggerDown = Math.max(e.getAxisValue(MotionEvent.AXIS_RTRIGGER),
                    e.getAxisValue(MotionEvent.AXIS_GAS)) > 0.45f || triggerDown;
            return true;
        }
        return super.dispatchGenericMotionEvent(e);
    }

    private void updateInfo() {
        if (infoView == null) return;
        if (motionInput.hasLiveImu()) jcTestedMask |= 128;

        StringBuilder sb = new StringBuilder();
        String gvSt = gearVr.getStatusText();
        sb.append("GearVR: ").append(gvSt.isEmpty() ? "idle" : gvSt);
        if (gearVr.isGattConnected()) {
            gearVr.getEuler(euler);
            gearVr.getRawGyro(rawGyro);
            gearVr.getBias(bias);
            sb.append(String.format(Locale.US, " | %dHz len=%d mtu=%d %s",
                    gearVr.getPacketHz(), gearVr.getLastPacketLen(), gearVr.getNegotiatedMtu(),
                    gearVr.isBonded() ? "Bond✓" : "NoBond"));
            sb.append(String.format(Locale.US, "\nYPR: %.0f° %.0f° %.0f° | axes:%s | drift=%.1f°/s",
                    Math.toDegrees(euler[0]), Math.toDegrees(euler[1]), Math.toDegrees(euler[2]),
                    gearVr.getAxisMapStr(),
                    Math.toDegrees(Math.hypot(rawGyro[0] - bias[0], Math.hypot(rawGyro[1] - bias[1], rawGyro[2] - bias[2])))));
            sb.append(String.format(Locale.US, "\nTP raw(%d,%d) cal(%.2f,%.2f) hex[%s]",
                    gearVr.getRawTouchX(), gearVr.getRawTouchY(),
                    gearVr.getTouchX(), gearVr.getTouchY(), gearVr.getTailHex()));
            if (gearVr.isCalibratingTouchpad()) {
                calStatusView.setText(T.t("Сбор границ тачпада: ") + gearVr.getTouchpadCalPreview()
                        + " (" + gearVr.getTouchpadCalSamples() + ")");
            }
        }
        String ddSt = daydream.getStatusText();
        if (daydream.isGattConnected() || !ddSt.isEmpty()) {
            sb.append("\nDaydream: ").append(ddSt.isEmpty() ? "idle" : ddSt);
            if (daydream.isGattConnected()) {
                daydream.getEuler(euler);
                sb.append(String.format(Locale.US, " | %dHz YPR:%.0f° %.0f° %.0f° TP(%d,%d)",
                        daydream.getPacketHz(), Math.toDegrees(euler[0]), Math.toDegrees(euler[1]), Math.toDegrees(euler[2]),
                        daydream.getRawTouchX(), daydream.getRawTouchY()));
            }
        }
        sb.append('\n');
        if (motionInput.isAnyGamepadConnected()) {
            sb.append(motionInput.isJoyConConnected() ? "JoyCon: " : "Pad: ")
                    .append(motionInput.getActiveName())
                    .append(" [").append(motionInput.getActiveVidPid()).append("]")
                    .append(motionInput.hasLiveImu() ? " IMU✓" : " Stick");
        } else {
            sb.append("JoyCon/Pad: ").append(T.t("не подключён"));
        }
        sb.append(" | ").append(lastKeyStr);
        infoView.setText(sb.toString());

        if (gCheckView != null) {
            if (gearVr.isConnected()) {
                float an = gearVr.getAccNorm();
                boolean ok = Math.abs(an - 9.81f) < 1.2f;
                gCheckView.setTextColor(ok ? 0xFF81C784 : 0xFFFFB74D);
                gCheckView.setText(String.format(Locale.US,
                        T.t("Акселерометр Gear VR: %.2f м/с² (в покое ~9.8)"), an));
            } else {
                gCheckView.setTextColor(0xFFB0BEC5);
                gCheckView.setText(T.t("Проверка акселерометра: ждём пакеты Gear VR…"));
            }
        }

        if (checklistView != null) {
            StringBuilder ck = new StringBuilder();
            ck.append("Gear VR: ")
                    .append(mark((gvrTestedBtns & GearVrController.BTN_TRIGGER) != 0, "Trig"))
                    .append(mark((gvrTestedBtns & GearVrController.BTN_TOUCH) != 0, "Tap"))
                    .append(mark((gvrTestedBtns & GearVrController.BTN_HOME) != 0, "Home"))
                    .append(mark((gvrTestedBtns & GearVrController.BTN_BACK) != 0, "Back"))
                    .append(mark((gvrTestedBtns & GearVrController.BTN_VOL_UP) != 0, "V+"))
                    .append(mark((gvrTestedBtns & GearVrController.BTN_VOL_DN) != 0, "V-"))
                    .append(mark(gvrTestedSwipe, "Swipe"));
            ck.append("\nJoy-Con: ")
                    .append(mark((jcTestedMask & 1) != 0, "A/ZR"))
                    .append(mark((jcTestedMask & 2) != 0, "B"))
                    .append(mark((jcTestedMask & 4) != 0, "X"))
                    .append(mark((jcTestedMask & 8) != 0, "Y"))
                    .append(mark((jcTestedMask & 16) != 0, "L1"))
                    .append(mark((jcTestedMask & 32) != 0, "R1"))
                    .append(mark((jcTestedMask & 64) != 0, "Stk"))
                    .append(mark((jcTestedMask & 128) != 0, "IMU"));
            checklistView.setText(ck.toString());
        }

        if (logView != null) {
            String l = gearVr.getLogText();
            logView.setText(l.isEmpty() ? T.t("Пока пусто.") : l);
        }
    }

    private static String mark(boolean ok, String label) {
        return (ok ? "[✓" : "[·") + label + "] ";
    }

    @Override public void onSurfaceCreated(GL10 unused, EGLConfig config) {
        ControllerMesh.initProgram();
        gearvrMesh = ControllerMesh.load(this, "gearvr.c3m", "gearvr.jpg");
        daydreamMesh = ControllerMesh.load(this, "daydream.c3m", "daydream.jpg");
        joyconMesh = ControllerMesh.load(this, "joycon.c3m", "joycon.jpg");
    }

    @Override public void onSurfaceChanged(GL10 unused, int width, int height) {
        GLES20.glViewport(0, 0, Math.max(1, width), Math.max(1, height));
        float aspect = Math.max(0.4f, width / (float) Math.max(1, height));
        Matrix.perspectiveM(projMat, 0, 40f, aspect, 0.02f, 5f);
        Matrix.setLookAtM(viewMat, 0, eyePos[0], eyePos[1], eyePos[2], 0f, 0f, -0.01f, 0f, 1f, 0f);
        Matrix.multiplyMM(vpMat, 0, projMat, 0, viewMat, 0);
    }

    @Override public void onDrawFrame(GL10 unused) {
        GLES20.glClearColor(0.08f, 0.10f, 0.15f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
        GLES20.glEnable(GLES20.GL_DEPTH_TEST);

        Matrix.setIdentityM(modelMat, 0);
        float glow = 0f;
        float gr = 0.28f, gg = 0.85f, gb = 1.0f;

        if (previewMode == Prefs.CTRL_GEARVR && gearVr.isConnected()) {
            gearVr.getEuler(euler);
            Matrix.rotateM(modelMat, 0, (float) Math.toDegrees(euler[0]), 0f, 1f, 0f);
            Matrix.rotateM(modelMat, 0, (float) Math.toDegrees(euler[1]), 1f, 0f, 0f);
            Matrix.rotateM(modelMat, 0, (float) Math.toDegrees(euler[2]), 0f, 0f, 1f);
            if ((gearVr.getButtons() & (GearVrController.BTN_TRIGGER | GearVrController.BTN_TOUCH)) != 0) {
                glow = 1f; gr = 0.15f; gg = 0.98f; gb = 0.50f;
            }
        } else if (previewMode == Prefs.CTRL_DAYDREAM && daydream.isConnected()) {
            daydream.getEuler(euler);
            Matrix.rotateM(modelMat, 0, (float) Math.toDegrees(euler[0]), 0f, 1f, 0f);
            Matrix.rotateM(modelMat, 0, (float) Math.toDegrees(euler[1]), 1f, 0f, 0f);
            Matrix.rotateM(modelMat, 0, (float) Math.toDegrees(euler[2]), 0f, 0f, 1f);
            if ((daydream.getButtons() & DaydreamController.BTN_CLICK) != 0) { glow = 1f; gr = 0.15f; gg = 0.98f; gb = 0.50f; }
        } else if (previewMode == Prefs.CTRL_JOYCON && motionInput.hasLiveImu()) {
            motionInput.getEuler(euler);
            Matrix.rotateM(modelMat, 0, (float) Math.toDegrees(euler[0]), 0f, 1f, 0f);
            Matrix.rotateM(modelMat, 0, (float) Math.toDegrees(euler[1]), 1f, 0f, 0f);
            Matrix.rotateM(modelMat, 0, (float) Math.toDegrees(euler[2]), 0f, 0f, 1f);
            if (triggerDown) { glow = 1f; gr = 0.15f; gg = 0.98f; gb = 0.50f; }
        } else if (Math.abs(stickX) > 0.05f || Math.abs(stickY) > 0.05f) {
            Matrix.rotateM(modelMat, 0, -stickX * 32f, 0f, 1f, 0f);
            Matrix.rotateM(modelMat, 0, -stickY * 26f, 1f, 0f, 0f);
            if (triggerDown) { glow = 1f; gr = 0.15f; gg = 0.98f; gb = 0.50f; }
        } else {
            float t = (System.currentTimeMillis() - startMs) * 0.001f;
            Matrix.rotateM(modelMat, 0, (t * 28f) % 360f, 0f, 1f, 0f);
            Matrix.rotateM(modelMat, 0, -14f, 1f, 0f, 0f);
        }

        ControllerMesh m = (previewMode == Prefs.CTRL_JOYCON) ? joyconMesh : (previewMode == Prefs.CTRL_DAYDREAM ? daydreamMesh : gearvrMesh);
        if (m != null && m.isReady()) {
            m.draw(vpMat, modelMat, eyePos, gr, gg, gb, glow);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        gearVr.reloadCalibration();
        motionInput.reloadCalibration();
        if (gl != null) gl.onResume();
        motionInput.start();
        uiH.removeCallbacks(tick);
        uiH.postDelayed(tick, 100L);
    }

    @Override protected void onPause() {
        uiH.removeCallbacks(tick);
        gearVr.cancelWizard();
        updateCalButtons(false);
        motionInput.stop();
        if (gl != null) gl.onPause();
        super.onPause();
    }

    @Override protected void onDestroy() {
        gearVr.release();
        daydream.release();
        if (joyconMesh != null) joyconMesh.release();
        if (gearvrMesh != null) gearvrMesh.release();
        if (daydreamMesh != null) daydreamMesh.release();
        super.onDestroy();
    }
}
