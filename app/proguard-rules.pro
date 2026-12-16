# Production rows execute in C++; Kotlin retains Android lifecycle and I/O.
# QuickJS JNI and provider proxies are test-only.

# JNI entry points are looked up by the native loader in release builds.
-keep class box.dicts.app.data.NativePinyinNative { *; }
-keep class box.dicts.app.data.NativePinyinBridge { *; }

# Body-session JNI symbols must retain their exact release class/method names.
-keep class box.dicts.app.data.NativeDictionaryNative { *; }

# Shizuku instantiates this class by name in the shell process.
-keep class box.dicts.app.data.IslandGateService { *; }
-keep class org.lsposed.hiddenapibypass.** { *; }
