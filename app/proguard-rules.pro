# ClawLink WA ProGuard rules
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class app.waweb.local.AppBridge { *; }
-keep class app.waweb.local.WhatsAppEngine$* { *; }
-keepattributes JavascriptInterface
-dontwarn org.json.**
-keep class app.waweb.local.AvatarStore { *; }
-keep class app.waweb.local.AppEvents { *; }
