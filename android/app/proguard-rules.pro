# Keep JNI bridge classes & native method signatures intact under R8
-keep class dev.nexime.ime.NativeEngineBridge {
    native <methods>;
}
-keep class dev.nexime.ime.NativePredictResponse { *; }

# Keep WebView @JavascriptInterface callbacks for @nexime/sdk plugin host
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
