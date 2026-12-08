# Preserve annotations, JavascriptInterface, generic signatures, inner classes & crash line numbers
-keepattributes *Annotation*,JavascriptInterface,Signature,InnerClasses,EnclosingMethod,SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Honor @androidx.annotation.Keep on classes and members
-keep class androidx.annotation.Keep
-keep @androidx.annotation.Keep class * { *; }
-keepclasseswithmembers class * {
    @androidx.annotation.Keep <methods>;
}
-keepclasseswithmembers class * {
    @androidx.annotation.Keep <fields>;
}
-keepclasseswithmembers class * {
    @androidx.annotation.Keep <init>(...);
}

# Keep JNI bridge classes & native method signatures intact under R8
-keep class dev.nexime.ime.NativeEngineBridge {
    native <methods>;
}
-keepclasseswithmembernames,includedescriptorclasses class dev.nexime.ime.** {
    native <methods>;
}
-keep class dev.nexime.ime.NativePredictResponse {
    *;
}

# Keep WebView @JavascriptInterface host bridge public & intact for @nexime/sdk plugins
-keep public class dev.nexime.ime.HeadlessWebViewJsEvaluator {
    *;
}
-keep public class dev.nexime.ime.HeadlessWebViewJsEvaluator$HostJsBridge {
    @android.webkit.JavascriptInterface public <methods>;
    *;
}
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Keep reflective QuickJS runtime (`QuickJsReflectiveEvaluator`) when bundled on classpath
-dontwarn app.cash.quickjs.**
-keep class app.cash.quickjs.QuickJs {
    public static app.cash.quickjs.QuickJs create();
    public java.lang.Object evaluate(java.lang.String);
    public java.lang.Object evaluate(java.lang.String, java.lang.String);
    public void close();
    native <methods>;
}
-keep class app.cash.quickjs.** {
    *;
}

# Keep enum lookup methods (`CandidateActionType`, `SchemaType`, etc.) for JSON/plugin mapping
-keepclassmembers enum dev.nexime.ime.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Keep Android 11+ Inline Autofill UI style builders & EmojiCompat bundled metadata
-keep class androidx.autofill.inline.** { *; }
-keep class androidx.emoji2.** { *; }
-dontwarn androidx.autofill.inline.**
