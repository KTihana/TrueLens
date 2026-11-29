# TrueLens R8 / ProGuard rules
-keepattributes *Annotation*, InnerClasses

# Preserve TrueLens C++17 ARM64 NEON JNI native bridge
-keep class com.truelens.camera.grading.NativeOpticalEngine { *; }

# Preserve ML Kit Pose, Translate, Language ID, Barcode, Text & Subject Segmentation JNI classes
-keep class com.google.mlkit.** { *; }
-keep class com.google.android.gms.internal.mlkit_** { *; }
-dontwarn com.google.mlkit.**
-dontwarn com.google.android.gms.**

# Preserve Room / WorkManager / Startup classes used via reflection (pulled in by ML Kit)
-keep class * extends androidx.room.RoomDatabase { *; }
-keep class androidx.work.** { *; }
-keep class androidx.startup.** { *; }
-keep class * implements androidx.startup.Initializer { *; }
-dontwarn androidx.work.**
-dontwarn androidx.room.**
