# BouncyCastle (Argon2id + ChaCha20-Poly1305)
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**

# Shizuku UserService & AIDL interface (instantiated reflectively by Shizuku server)
-keep class com.loez.cliprelay.GuardGrant { *; }
-keep class com.loez.cliprelay.IGuardGrant { *; }
-keep class com.loez.cliprelay.IGuardGrant$** { *; }
-keep class com.loez.cliprelay.ShizukuClipService { *; }
-keep class com.loez.cliprelay.IShizukuClipMonitor { *; }
-keep class com.loez.cliprelay.IShizukuClipMonitor$** { *; }
-keep class com.loez.cliprelay.IShizukuClipSink { *; }
-keep class com.loez.cliprelay.IShizukuClipSink$** { *; }
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-dontwarn rikka.shizuku.**
-dontwarn moe.shizuku.**

# zxing-cpp JNI bindings
-keep class zxingcpp.** { *; }
-dontwarn zxingcpp.**

# OkHttp optional platform integrations
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn org.bouncycastle.jsse.**
-keep class com.loez.cliprelay.NetworkProbe { public static void main(java.lang.String[]); }
