# The Rust library reaches these classes by name over JNI; R8 must not rename them.
-keep class rs.ytm.android.** { *; }
-keepclassmembers class rs.ytm.android.** { *; }
# GameActivity's native glue looks its Java side up by name too.
-keep class com.google.androidgamesdk.** { *; }
-dontwarn com.google.androidgamesdk.**
