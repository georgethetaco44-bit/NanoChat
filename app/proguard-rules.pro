# ML Kit GenAI (beta) discovers components and reads metadata reflectively; R8 breaks its
# internal logger init (NPE in mlkit_genai_prompt) without these.
-keep class com.google.mlkit.** { *; }
-keep class com.google.android.gms.internal.mlkit_genai_** { *; }
-keep class com.google.android.gms.internal.mlkit_common.** { *; }
-keep class com.google.firebase.components.** { *; }
-dontwarn com.google.mlkit.**

-keep class com.chaquo.python.** { *; }
-keepclassmembers class com.chaquo.python.** { *; }
-dontwarn com.chaquo.python.**

-keep class androidx.appfunctions.** { *; }
-keep class dev.nanochat.appfunctions.** { *; }
-dontwarn androidx.appfunctions.**
-dontwarn com.android.extensions.appfunctions.**
