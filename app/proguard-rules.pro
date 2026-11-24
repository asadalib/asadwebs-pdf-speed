# PDF Speed — R8 rules (added 2026-11-25 with the shrink build)
# OpenCV + the document scanner load native libraries and call back
# into Java by name, so their classes must keep their names.
-keep class org.opencv.** { *; }
-keep class com.quickbirdstudios.** { *; }
-keep class com.mayuce.** { *; }
-keep class com.labters.** { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
# CameraX / Compose / Lifecycle ship their own consumer rules.
-dontwarn org.opencv.**
