# Keep JavascriptInterface bridge methods intact
-keepclassmembers class com.urbanica.sunhome.MainActivity$AndroidBridge {
    @android.webkit.JavascriptInterface <methods>;
}
