# 声墨 ShengMo ProGuard/R8 规则（当前 release 未开启 minify，保留规则以便后续开启）

# sherpa-onnx Kotlin API：类名/方法名/字段参与 JNI 反射与 native 绑定，整体保留
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keep interface com.k2fsa.sherpa.onnx.** { *; }

# JNI 声明的 native 方法
-keepclasseswithmembernames class * {
    native <methods>;
}

# Room 生成的实现与实体
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class *
-dontwarn androidx.room.paging.**

# Kotlin 协程 / 序列化元数据
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*
-dontwarn kotlinx.coroutines.**

# 保留行号信息，方便线上堆栈排查（与运行日志的 CRASH 记录配合）
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
