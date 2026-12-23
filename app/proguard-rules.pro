# The JS bridge calls into Kotlin by name; keep the interface members.
-keepclassmembers class app.recordly.android.NativeBridge {
    public *;
}
# @JavascriptInterface members are looked up reflectively by the WebView.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
# Preserve whisper-android JNI bridge classes and native methods.
-keep class dev.ffmpegkit.whisper.** { *; }

# Keep crash stack traces actionable in release builds without disabling shrinking.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
-keepnames class app.recordly.android.**

