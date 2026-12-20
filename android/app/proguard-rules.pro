-keep class com.yausername.youtubedl_android.** { *; }
-keep class com.yausername.ffmpeg.** { *; }
-keepattributes SourceFile,LineNumberTable,JavascriptInterface,*Annotation*,InnerClasses,Signature
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-dontwarn com.google.ar.core.**
