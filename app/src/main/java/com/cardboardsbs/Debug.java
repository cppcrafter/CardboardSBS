package com.cardboardsbs;

/** Счётчики для экрана диагностики (живут, пока жив процесс приложения). */
final class Debug {
    static volatile int gyroEvents, sent, failed, realMotion, displayId = -1;
    static volatile float lastGx, lastGy, lastYaw, lastPitch;
    static volatile String lastError = T.t("нет"), pad = T.t("не найден"), axes = "—";
    static volatile boolean injectorOk;
    static volatile String injectorErr = T.t("ещё не создавался");

    static void reset() {
        gyroEvents = 0; sent = 0; failed = 0; realMotion = 0; displayId = -1;
        lastGx = lastGy = lastYaw = lastPitch = 0f;
        lastError = T.t("нет"); pad = T.t("не найден"); axes = "—";
        injectorOk = false; injectorErr = T.t("ещё не создавался");
    }
}
