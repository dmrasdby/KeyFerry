# KeyFerry R8 规则（release 启用 isMinifyEnabled 后生效）
#
# ⚠️ 改这个文件请整份看一遍再改，不要用「匹配某段文字替换」的方式 ——
#    之前就是这么改的，锚点没匹配上却打印了成功，规则根本没写进去，
#    白白多跑了几轮构建和真机验证。

# ============================================================
# 一、开关
# ============================================================

# 混淆：保留（防逆向的目的在这里）
# 删代码（shrink）：打开 —— 这是省体积的大头，15.0 MB → 3.4 MB
# 资源收缩：见 build.gradle.kts 的 isShrinkResources
#
# 优化：打开（默认）。实测优化本身没问题 —— 之前误判成「优化导致
#   IncompatibleClassChangeError」，实际是下面那条 Modifier.all 的
#   覆盖实现被删了。加了 keep 之后优化可以正常开，体积 5.23 → 3.59 MB。

# ============================================================
# 二、库的「按名加载」实现（R8 看不见这些引用）
# ============================================================

# 🔴 Compose 的 ViewRootForTest 伴生对象（2026-12-11 真机实测崩溃根因）
#
# AndroidComposeView 构造器里有（Compose 1.7.6 源码第 788 行）：
#     ViewRootForTest.onViewCreatedCallback?.invoke(this)
# 字节码是：
#     getstatic     ViewRootForTest.Companion
#     invokevirtual getOnViewCreatedCallback()
#
# R8 认为这个「测试专用」API 没人用，把 Companion 字段和
# ViewRootForTest$Companion 的 $$INSTANCE 都删了。
# 但 AndroidComposeView 的 getstatic 还在 → 拿到 null → 构造器 NPE → 闪退。
#
# 崩溃栈（混淆后）：
#     java.lang.NullPointerException
#         at p0.s.<init>(SourceFile:824)   ← p0.s = AndroidComposeView
#         at p0.x1.a(SourceFile:170)       ← Wrapper_androidKt
#         at p0.a.onAttachedToWindow(SourceFile:16)
#
# missing_rules.txt 里看不到，因为 R8 不认为这是「反射」。
-keep class androidx.compose.ui.platform.ViewRootForTest { *; }
-keep class androidx.compose.ui.platform.ViewRootForTest$Companion { *; }
-keepclassmembers class androidx.compose.ui.platform.ViewRootForTest {
    public static ** Companion;
}

# 🔴 Modifier.all 的覆盖实现不能被删（2026-12-11 真机实测）
#
# androidx.compose.ui.Modifier 和 androidx.compose.ui.Modifier$Element
# **两个接口都声明了默认方法 all(Function1)**。
# 实现类靠自己的覆盖来消歧义；R8 收缩认为「没人直接调用 all」就删了它，
# 于是两个默认实现撞车：
#     java.lang.IncompatibleClassChangeError:
#       Conflicting default method implementations boolean p0.h.all(T1.l)
#     （p0.h = androidx.compose.ui.modifier.ModifierLocalProvider）
# 按签名保住所有 all 实现，代价可以忽略。
-keepclassmembers class * {
    boolean all(kotlin.jvm.functions.Function1);
}

# 🔴 SPI（ServiceLoader）：靠 META-INF/services 里的类名字符串加载
#
# 实测：kotlinx-coroutines-android 提供这两个实现，
# 删掉 AndroidDispatcherFactory 后 Dispatchers.Main 初始化失败 → 闪退。
-keep class kotlinx.coroutines.android.AndroidDispatcherFactory { *; }
-keep class kotlinx.coroutines.android.AndroidExceptionPreHandler { *; }
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler

# androidx.startup 的 Initializer 也是按类名从 manifest 加载的
-keep class * implements androidx.startup.Initializer { *; }

# ============================================================
# 三、调试信息（崩溃栈要靠它才可读）
# ============================================================
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
-keepattributes *Annotation*,InnerClasses,Signature,EnclosingMethod

# ============================================================
# 四、Room / 序列化 / 枚举
# ============================================================

# Room 用 Class.forName("<数据库类名>_Impl") 找实现类，名字不能改
-keep class * extends androidx.room.RoomDatabase { <init>(); }
-keep class * extends androidx.room.RoomDatabase_Impl { *; }
-keep @androidx.room.Entity class * { *; }

# 协议字段名就是 JSON 字段名，不能被改
-keepclassmembers class com.keyferry.app.data.** {
    <fields>;
}
-keepclassmembers class com.keyferry.app.transport.** {
    <fields>;
}

-keep class com.keyferry.app.BuildConfig { *; }

-keepclassmembers @kotlinx.serialization.Serializable class * {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclasseswithmembers class * {
    kotlinx.serialization.KSerializer serializer(...);
}

-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

-keepclassmembers interface * {
    <methods>;
}

-keep class kotlin.Metadata { *; }
