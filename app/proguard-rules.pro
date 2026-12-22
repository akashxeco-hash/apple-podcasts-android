# Keep JavascriptInterface methods from being stripped or obfuscated in release builds
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes JavascriptInterface
-keepattributes *Annotation*

# Keep WebView inner classes and listeners
-keepclassmembers class android.webkit.WebViewClient {
    public *;
}
-keepclassmembers class android.webkit.WebChromeClient {
    public *;
}

# Keep MediaSessionCompat and AudioManager callbacks
-keep class androidx.media.** { *; }
-keep class android.support.v4.media.** { *; }

# Keep app package JS bridge class
-keep class com.applepodcasts.web.MainActivity$PodcastJsBridge { *; }
