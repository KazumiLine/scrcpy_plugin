# 保留 libxposed API 101 入口类，防止 META-INF/xposed/java_init.list 反射加载失败
-keep class io.mo.scrcpy_plugin.xposed.ScrcpyPluginXposedModule { *; }
-keep class io.mo.scrcpy_plugin.xposed.AudioRecordHook { *; }
-keep class io.mo.scrcpy_plugin.xposed.XBridge { *; }
-keep class io.mo.scrcpy_plugin.xposed.XposedPcmReader { *; }
-dontwarn io.github.libxposed.api.**
# 保留 legacy API 82 入口类，防止 assets/xposed_init 反射加载失败
-keep class io.mo.scrcpy_plugin.xposed.LegacyXposedEntry { *; }
-keep class io.mo.scrcpy_plugin.xposed.LegacyAudioRecordHook { *; }
-keep class io.mo.scrcpy_plugin.xposed.XposedHookGate { *; }
-dontwarn de.robv.android.xposed.**
