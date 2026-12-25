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

# Firebase ComponentDiscovery instantiates each ComponentRegistrar reflectively
# through its public no-arg constructor. The library's consumer rule keeps the
# class name but R8 dropped CrashlyticsRegistrar's and
# FirebaseInstallationsKtxRegistrar's constructors in release builds, which
# silently disabled Crashlytics (and installations KTX) registration.
-keep class * implements com.google.firebase.components.ComponentRegistrar {
    public <init>();
}

# Keep crash stack traces actionable in release builds without disabling shrinking.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
-keepnames class app.recordly.android.**

