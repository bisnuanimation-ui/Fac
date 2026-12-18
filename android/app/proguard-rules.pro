-keep class com.yausername.youtubedl_android.** { *; }
-keep class com.yausername.ffmpeg.** { *; }

# Unity Ads SDK (safe R8 / ProGuard rules)
-keepattributes SourceFile,LineNumberTable,JavascriptInterface,*Annotation*,InnerClasses,Signature
-keep class com.unity3d.ads.** { *; }
-keep class com.unity3d.services.** { *; }
-keep interface com.unity3d.ads.** { *; }
-keep interface com.unity3d.services.** { *; }
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-dontwarn com.unity3d.**
-dontwarn com.google.ar.core.**
