-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,Exceptions

# App reflection / entry helpers
-keep class com.cardboardsbs.App { *; }
-keep class com.cardboardsbs.Compat { *; }
-keep class com.cardboardsbs.Shell { *; }
-keep class com.cardboardsbs.Injector { *; }
-keep class com.cardboardsbs.VirtualDisplayHelper { *; }
-keep class com.cardboardsbs.GlScreenRecorder { *; }
-keep class com.cardboardsbs.GlScreenRecorder$RecordableConfigChooser { *; }
-keep class com.cardboardsbs.ControllerMesh { *; }
-keep class com.cardboardsbs.GearVrController { *; }
-keep class com.cardboardsbs.DaydreamController { *; }
-keep class com.cardboardsbs.ControllerCameraTracker { *; }
-keep class com.cardboardsbs.ShellSettingsPanel { *; }
-keep class com.cardboardsbs.ShellMediaPlayer { *; }
-keep class com.cardboardsbs.WinterOverlayView { *; }
-keep class com.cardboardsbs.WinterScene3D { *; }
-keep class com.cardboardsbs.VrGestureOverlayView { *; }
-keep class com.cardboardsbs.GearVrGameBridge { *; }
-keep class com.cardboardsbs.MotionControllerInput { *; }
-keep class com.cardboardsbs.ControllerTestActivity { *; }
-keep class com.cardboardsbs.ShellConfig { *; }
-keep class com.cardboardsbs.ShellAppLauncher { *; }
-keep class com.cardboardsbs.ShellWindow { *; }
-keep class com.cardboardsbs.ShellWorkspace { *; }
-keep class com.cardboardsbs.SbsPackage { *; }
-keep class com.cardboardsbs.SbsLocalServer { *; }
-keep class com.cardboardsbs.SbsLuaRuntime { *; }
-keep class com.cardboardsbs.SbsLuaRuntime$** { *; }
-keep class com.cardboardsbs.SbsLuaRenderer { *; }
-keep class com.cardboardsbs.SbsAppActivity { *; }
-keep class com.cardboardsbs.SbsWebActivity { *; }
-keep class com.cardboardsbs.SbsWebActivity$JsBridge { *; }
-keep class org.luaj.** { *; }

# Shizuku (использует рефлексию newProcess и Binder)
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }

# HiddenApiBypass
-keep class org.lsposed.hiddenapibypass.** { *; }

# MediaPipe JNI callbacks & Protobuf
-keep class com.google.mediapipe.** { *; }
-keep class com.google.protobuf.** { *; }

# Kotlin 2.2 runtime + coroutines + Android MainDispatcherFactory
-keep class kotlin.Metadata { *; }
-keep class kotlin.Unit { *; }
-keep class kotlin.Result { *; }
-keep class kotlin.ResultKt { *; }
-keep class kotlin.jvm.** { *; }
-keep class kotlin.coroutines.** { *; }
-keep class kotlinx.coroutines.** { *; }
-keep class * implements kotlinx.coroutines.internal.MainDispatcherFactory { *; }

# Подавляем предупреждения R8 на скрытые/опциональные классы зависимостей
-dontwarn java.lang.invoke.**
-dontwarn sun.misc.Unsafe
-dontwarn dalvik.system.**
-dontwarn android.hardware.input.**
-dontwarn org.lsposed.hiddenapibypass.**
-dontwarn rikka.shizuku.**
-dontwarn com.google.mediapipe.**
-dontwarn com.google.auto.value.**
-dontwarn com.google.errorprone.annotations.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
-dontwarn org.slf4j.**
-dontwarn javax.annotation.**
-dontwarn com.sun.jna.**
-dontwarn kotlin.**
-dontwarn kotlinx.coroutines.**

# MediaPipe: без этого R8 ломает логгер Flogger и HandLandmarker не создаётся
-keep class com.google.common.flogger.** { *; }
-keep class com.google.common.base.** { *; }
-keep class com.google.common.collect.** { *; }
-keep class com.google.auto.value.** { *; }
-dontwarn com.google.common.**
-dontwarn android.hardware.display.**
-dontwarn android.bluetooth.**
-dontwarn org.luaj.**
-dontwarn org.apache.bcel.**
