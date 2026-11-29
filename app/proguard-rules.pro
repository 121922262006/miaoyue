# ============================================================================
#  R8 规则 —— 0.13.35 首次打开 minifyEnabled / shrinkResources
#
#  写这份文件的前提：**本机没有可连的真机**（`adb devices` 为空），
#  release 包的运行期正确性没法当场验证。所以这里的原则是
#  「宁可多留一点，也不让能跑的功能在 release 里静默失效」，
#  每条 keep 都写清「不留会怎样」，方便以后拿到设备再收窄。
#
#  查过的、**不需要**写规则的地方（别重复评估）：
#   · 全项目 0 处 `Class.forName` / `getDeclaredMethod` / `getIdentifier`
#   · JSON 是手写解析（source/Json.kt 走 org.json 的 JSONObject/JSONArray），
#     不靠字段名反射，**没有** Gson/Moshi/Jackson 那种 model keep 需求
#   · 布局里 0 处 `android:onClick`（R8 改方法名不会影响点击回调）
#   · WorkManager 的 Worker 子类：work-runtime-2.9.0.aar 自带
#     `-keep class * extends androidx.work.Worker` 与
#     `-keep public class * extends androidx.work.ListenableWorker { public <init>(...); }`
#   · androidx.startup 的 Initializer：startup-runtime-1.1.1.aar 自带
#     `-keepnames class * extends androidx.startup.Initializer`
#   · ML Kit 的 ComponentRegistrar：firebase-components-16.1.0.aar 自带
#     `-keep class * implements com.google.firebase.components.ComponentRegistrar`
#     （清单里那三条 `com.google.firebase.components:<类名>` 元数据靠它兜住）
#   · jsoup / junrar 是纯 Java 无反射（已扫过 jar 里的 class 常量池），
#     可以放心被 shrink
# ============================================================================


# ---------------------------------------------------------------------------
# 0. 让崩溃栈还能看
# ---------------------------------------------------------------------------
# release 包一旦崩，用户只会给一张截图。没有 LineNumberTable 的栈全是
# `at a.a.a(Unknown Source)`，mapping.txt 也救不回来。
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
-keepattributes Signature,InnerClasses,EnclosingMethod
-keepattributes *Annotation*


# ---------------------------------------------------------------------------
# 1. JNI：按**符号名**绑定的，类名/方法名一个都不能改
# ---------------------------------------------------------------------------

# app 自己的桥：app/src/main/cpp/llama_jni.cpp 里导出的是
#   Java_com_dsh_comic_llm_LlamaCppNative_load / _complete / _free / _lastStats
# 用的是"名字绑定"而不是 RegisterNatives，所以类名和方法名被改任一个
# 就是 UnsatisfiedLinkError（本地翻译整条链路废掉，且只在真机上才暴露）。
-keep class com.dsh.comic.llm.LlamaCppNative { *; }

# ONNX Runtime：libonnxruntime4j_jni.so 里同样是名字绑定
#   Java_ai_onnxruntime_OnnxRuntime_initialiseAPIBase 等，
# 并且 native 侧用 FindClass("ai/onnxruntime/OnnxTensor") 反查类。
# ★ 它自己的 proguard.txt **只 keep 了 TelemetryInitializer / telemetry.HttpClient**
#   这几个类，OrtSession/OrtEnvironment/OnnxTensor 一个都没管 ——
#   不补这条，release 包第一次 OrtEnvironment.getEnvironment() 就崩，
#   表现是"AI 上色突然不能用了"，而且 debug 包永远复现不了。
-keep class ai.onnxruntime.** { *; }

# 兜底：任何 native 方法名都不许改（ML Kit 的 .so 也吃这条；
# 它自带的 proguard.txt 里有一模一样的规则，这里再写一遍是为了
# 以后换掉某个库时不至于连兜底一起丢）
-keepclasseswithmembernames class * {
    native <methods>;
}


# ---------------------------------------------------------------------------
# 2. Rhino（规则 JS 引擎，org.mozilla:rhino:1.7.15）
# ---------------------------------------------------------------------------
# Rhino **没有**自带 consumer 规则，而它内部确实有反射：
#   JavaAdapter / Kit / NativeJavaObject 里都有 Class.forName + getMethod。
# 我们跑的是 optimizationLevel = -1（解释执行，不生成字节码），
# 且 ClassShutter 一律返回 false（JS 拿不到任何 Java 类），理论上踩不到那些路径。
# 但 Rhino 是第三方大库，一旦某条路径真踩到，症状是"某个源静默返回 null"——
# 没有设备时这种 bug 排查成本远高于 1.2 MB dex。
# → 先整体保留；等真机把 493 条源跑过一轮再考虑收窄（见 docs 里的待办）。
-keep class org.mozilla.javascript.** { *; }
-dontwarn org.mozilla.javascript.**


# ---------------------------------------------------------------------------
# 3. 落盘的枚举名
# ---------------------------------------------------------------------------
# ShelfSnapshot / ComicCache / 私密书架等把 Comic.Kind 的 name() 写进 JSON，
# 读回时 valueOf(...)。R8 改的是**字段名**，name() 返回的是编译期字符串常量，
# 本来不受影响；proguard-android-optimize.txt 也已经带了这条规则。
# 这里显式写一遍是当"别删"的记号 —— 以后有人换掉默认规则文件时不会漏。
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}


# ---------------------------------------------------------------------------
# 4. Parcelable / Serializable 的入口字段
# ---------------------------------------------------------------------------
# 同 §3：默认规则已含，显式留一份当记号。项目里没有 java.io.Serializable 落盘
# （TranslateTask 里明确写了不用），所以只保留 Parcelable 的 CREATOR。
-keepclassmembers class * implements android.os.Parcelable {
    public static final android.os.Parcelable$Creator *;
}


# ---------------------------------------------------------------------------
# 5. Mihon/Tachiyomi 扩展兼容层
# ---------------------------------------------------------------------------
# 扩展 APK 是运行期加载的第三方代码，按**类名/方法签名**链接宿主的这些包。
# R8 一旦改名或裁掉任何一个，扩展就会在 NoClassDefFoundError / NoSuchMethodError
# 处静默失败，且只在真机上才看得到。这里整体保留：
-keep class eu.kanade.tachiyomi.** { *; }
-keep interface eu.kanade.tachiyomi.** { *; }
-keep class com.dsh.comic.mihon.** { *; }
-keep class uy.kohesive.injekt.** { *; }
-keep class rx.** { *; }
-keep class okhttp3.** { *; }
-keep class okio.** { *; }
-keep class kotlin.** { *; }
-keep class kotlinx.** { *; }
-keep class com.squareup.zstd.** { *; }
-keep class org.jsoup.** { *; }
-keep class org.json.** { *; }
-keep class androidx.preference.** { *; }
-keep class org.brotli.** { *; }
-keep class com.github.luben.zstd.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.brotli.**
-dontwarn org.jspecify.**
-dontwarn org.jsoup.**
-dontwarn org.brotli.**
