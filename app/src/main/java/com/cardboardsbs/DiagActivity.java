package com.cardboardsbs;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.Locale;
import org.lsposed.hiddenapibypass.HiddenApiBypass;
import rikka.shizuku.Shizuku;

/** Экран диагностики: гироскоп, геймпад, проходит ли ввод через Shizuku. */
public class DiagActivity extends Activity implements SensorEventListener {

    private TextView tv;
    private SensorManager sm;
    private Sensor gyro;
    private volatile float wx, wy, wz;
    private int realCount;
    private String lastReal = "—";
    private volatile boolean expecting;
    private int loopCount;
    private String loopInfo = T.t("не запускался");
    private final Handler ui = new Handler(Looper.getMainLooper());

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            tv.setText(render());
            ui.postDelayed(this, 250);
        }
    };

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        T.load(this);
        Compat.bypassHiddenApi();
        ScrollView sv = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        Compat.applySafeSystemInsets(root, dp(16), dp(16), dp(16), dp(16));
        sv.addView(root);

        Button test = new Button(this);
        test.setText(T.t("Тест ввода (отправить событие самому себе)"));
        test.setOnClickListener(v -> test());
        root.addView(test);

        Button copy = new Button(this);
        copy.setText(T.t("Копировать отчёт"));
        copy.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("diag", render()));
            Toast.makeText(this, T.t("Скопировано"), Toast.LENGTH_SHORT).show();
        });
        root.addView(copy);

        tv = new TextView(this);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextSize(12);
        tv.setTextIsSelectable(true);
        tv.setPadding(0, dp(12), 0, 0);
        root.addView(tv);
        setContentView(sv);

        sm = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
        gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
    }

    @Override protected void onResume() {
        super.onResume();
        if (gyro != null) sm.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME);
        ui.post(refresh);
    }

    @Override protected void onPause() {
        sm.unregisterListener(this);
        ui.removeCallbacks(refresh);
        super.onPause();
    }

    @Override public void onSensorChanged(SensorEvent e) { wx = e.values[0]; wy = e.values[1]; wz = e.values[2]; }
    @Override public void onAccuracyChanged(Sensor s, int a) { }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent e) {
        if ((e.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) {
            if (expecting && Math.abs(e.getAxisValue(MotionEvent.AXIS_Z) - 0.5f) < 0.01f) {
                loopCount++;
            } else {
                realCount++;
                lastReal = String.format(Locale.US, "dev=%d X=%.2f Y=%.2f Z=%.2f RZ=%.2f RX=%.2f RY=%.2f",
                        e.getDeviceId(), e.getAxisValue(MotionEvent.AXIS_X), e.getAxisValue(MotionEvent.AXIS_Y),
                        e.getAxisValue(MotionEvent.AXIS_Z), e.getAxisValue(MotionEvent.AXIS_RZ),
                        e.getAxisValue(MotionEvent.AXIS_RX), e.getAxisValue(MotionEvent.AXIS_RY));
            }
            return true;
        }
        return super.dispatchGenericMotionEvent(e);
    }

    private int padId() {
        for (int id : InputDevice.getDeviceIds()) {
            InputDevice d = InputDevice.getDevice(id);
            if (d != null && !d.isVirtual()
                    && (d.getSources() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) return id;
        }
        return -1;
    }

    private void test() {
        loopCount = 0;
        loopInfo = T.t("ждём…");
        try {
            Injector inj = new Injector();
            MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
            pp.id = 0;
            pp.toolType = MotionEvent.TOOL_TYPE_UNKNOWN;
            MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
            pc.setAxisValue(MotionEvent.AXIS_Z, 0.5f);
            pc.setAxisValue(MotionEvent.AXIS_RZ, -0.5f);
            long t = SystemClock.uptimeMillis();
            MotionEvent ev = MotionEvent.obtain(t, t, MotionEvent.ACTION_MOVE, 1,
                    new MotionEvent.PointerProperties[]{pp}, new MotionEvent.PointerCoords[]{pc},
                    0, 0, 1f, 1f, padId(), 0, InputDevice.SOURCE_JOYSTICK, 0);
            expecting = true;
            inj.raw(ev, Compat.displayId(this));
            ev.recycle();
            ui.postDelayed(() -> {
                expecting = false;
                loopInfo = loopCount > 0 ? T.t("ДОШЛО (") + loopCount + ")" : T.t("НЕ дошло. Ошибка: ") + Debug.lastError;
            }, 700);
        } catch (Throwable t) {
            expecting = false;
            loopInfo = T.t("ошибка создания: ") + t;
        }
    }

    private String render() {
        StringBuilder s = new StringBuilder();
        boolean ping = false, perm = false;
        try {
            ping = Shizuku.pingBinder();
            perm = ping && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignored) { }
        s.append("Android ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        s.append("Shizuku: ").append(ping ? T.t("запущен") : T.t("НЕ запущен"))
                .append(T.t(", разрешение: ")).append(perm ? T.t("есть") : T.t("НЕТ")).append('\n');
        s.append(T.t("Гироскоп: ")).append(gyro == null ? T.t("НЕТ в телефоне") : gyro.getName()).append('\n');
        s.append(String.format(Locale.US, T.t("  сейчас (рад/с): x=%.2f y=%.2f z=%.2f\n"), wx, wy, wz));
        int id = padId();
        InputDevice d = id == -1 ? null : InputDevice.getDevice(id);
        s.append(T.t("Геймпад: ")).append(d == null ? T.t("НЕ найден") : d.getName() + " (id " + id + ")").append('\n');
        s.append(T.t("  событий стика в этом окне: ")).append(realCount).append('\n');
        s.append(T.t("  последнее: ")).append(lastReal).append('\n');
        s.append(T.t("Тест ввода: ")).append(loopInfo).append('\n');
        s.append(T.t("\n--- последний сеанс с игрой ---\n"));
        s.append("Injector: ").append(Debug.injectorOk ? T.t("создан") : T.t("ошибка: ") + Debug.injectorErr).append('\n');
        s.append(T.t("дисплей игры: ")).append(Debug.displayId).append('\n');
        s.append(T.t("геймпад в сеансе: ")).append(Debug.pad).append(" / ").append(Debug.axes).append('\n');
        s.append(T.t("события гироскопа: ")).append(Debug.gyroEvents).append('\n');
        s.append(String.format(Locale.US, T.t("последний вклад в стик: x=%.2f y=%.2f (рад/с yaw=%.2f pitch=%.2f)\n"),
                Debug.lastGx, Debug.lastGy, Debug.lastYaw, Debug.lastPitch));
        s.append(T.t("события геймпада, дошедшие до приложения: ")).append(Debug.realMotion).append('\n');
        s.append(T.t("отправлено в игру: ")).append(Debug.sent).append(T.t(", ошибок: ")).append(Debug.failed).append('\n');
        s.append(T.t("последняя ошибка: ")).append(Debug.lastError).append('\n');
        return s.toString();
    }
}
