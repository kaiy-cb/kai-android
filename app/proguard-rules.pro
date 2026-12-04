# MobileAgent 混淆规则（release 开启 minify + shrinkResources 后必须够用）。
# 目标：Hilt / Room / kotlinx.serialization / OkHttp / Vosk(JNA) 都不能被裁掉。

# ---- 通用 ----
-keepattributes *Annotation*, InnerClasses, Signature, Exceptions, EnclosingMethod
-dontnote kotlinx.serialization.**, dagger.hilt.**, androidx.room.**
-dontwarn org.jetbrains.annotations.**, javax.annotation.**, kotlinx.serialization.**

# ---- 正式包日志收紧 ----
# 去掉 verbose/debug 日志（debug 包里照常输出；release 保留 warn/error 便于线上排障）。
# 注意：只关 Log.v/Log.d，不动 e/w，否则真机上出事就完全看不到线索。
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}

# ---- kotlinx.serialization（@Serializable 数据类 + 生成的 $$serializer）----
-keepclassmembers class **$$serializer { *; }
-keepclasseswithmembers class * {
    public static **$Companion Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclasseswithmembers class * {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.mobileagent.**$$serializer { *; }
-keepclassmembers class com.mobileagent.** {
    *** Companion;
}
-keepclasseswithmembers class com.mobileagent.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# ---- Hilt / Dagger 生成代码 ----
-keep class dagger.hilt.** { *; }
-keep class javax.inject.** { *; }
-keep class * extends dagger.hilt.android.internal.managers.ViewComponentManager$FragmentContextWrapper
-keepclassmembers class * {
    @javax.inject.Inject <init>(...);
    @javax.inject.Inject <fields>;
    @javax.inject.Inject <methods>;
}

# ---- Room 生成的实现 ----
-keep class * extends androidx.room.RoomDatabase { <init>(); }
-keep @androidx.room.Entity class * { *; }
-keep class androidx.room.** { *; }

# ---- OkHttp / Okio ----
-dontwarn okhttp3.**, okio.**, org.conscrypt.**, org.bouncycastle.**, org.openjsse.**

# ---- Vosk 离线语音（JNA 走反射调 native）----
-keep class com.sun.jna.** { *; }
-keep class org.vosk.** { *; }
-dontwarn com.sun.jna.**, org.vosk.**

# ---- Compose ----
-dontwarn androidx.compose.**

# ---- 本 App 的入口与反射入口 ----
-keep class com.mobileagent.App { *; }
-keep class com.mobileagent.MainActivity { *; }
-keep class com.mobileagent.service.AgentAccessibilityService { *; }

# ---- 正式包进一步扁平化 ----
# R8 只重命名，不加密字符串常量；尽量把未 keep 的类压到短包名，增加静态阅读成本。
-allowaccessmodification
-repackageclasses 'o'

# ---- 正式包：隐藏源码文件名（保留行号用于 mapping 还原崩溃栈）----
# 反编译后栈帧只显示 SourceFile，不暴露真实文件名（如 AgentLoop.kt / CloudRunTool.kt）。
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# H9: JNI 入口/方法名必须保留
-keep class com.mobileagent.security.KaiNative { *; }
-keepclasseswithmembernames class * { native <methods>; }
