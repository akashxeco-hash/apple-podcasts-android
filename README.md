<p align="center">
  <img src="assets/app_icon.png" width="96" height="96" alt="Apple Podcasts Icon" />
</p>

# Apple Podcasts for Android

A fast, native-feeling Android app wrapping **Apple Podcasts on the Web** (`https://podcasts.apple.com/us/new`), built in Kotlin with edge-to-edge layout, permanent US storefront lock, persistent Apple Account sign-in, and native background audio with lock-screen controls.

## Download & Install

1. Open the [**Releases**](../../releases/latest) page.
2. Download the latest **`ApplePodcasts-v1.0.1.apk`** file to your Android phone.
3. Open the downloaded APK and allow **"Install unknown apps"** if prompted.
4. Launch **Apple Podcasts** from your app drawer.

> **Requirements:** Android 8.0 (API 26) or higher.

## Features

- **Edge-to-Edge Safe (Android 15+):** Respects system bars, display cutouts, and IME insets so status bars and navigation bars never overlap the top header or mini-player.
- **Permanent US Storefront Lock:** Always launches at `https://podcasts.apple.com/us/new` with `Accept-Language: en-US,en;q=0.9` and rewrites any region redirects (e.g., `/in/`, `/gb/`, `/ca/`) back to `/us/`.
- **Persistent Apple Account Sign-In:** Keeps all Apple/iCloud auth domains in-app, supports OAuth popup dialogs with shared cookies, and flushes `CookieManager` to disk on every page finish, auth transition, `onPause()`, and `onStop()` so you stay logged in across app restarts.
- **Background Playback & Lock-Screen Controls:** Dedicated `PodcastPlaybackService` (`mediaPlayback` foreground service) with `MediaSessionCompat`, notification shade & lock-screen **Rewind 15s**, **Play/Pause**, and **Forward 30s** controls, Audio Focus management (pauses on calls), and headphone unplug detection (`ACTION_AUDIO_BECOMING_NOISY`).
- **Native Polish:**
  - Modern Android Chrome User-Agent (WebView `; wv` token stripped)
  - Light (`#FFFFFF`) & Dark (`#1C1C1E`) system theme support with Apple Podcasts purple (`#872EC4` / `#9933FF`)
  - Adaptive launcher icon + Android 12+ splash screen
  - Smart pull-to-refresh (`SwipeRefreshLayout` active only at `scrollY == 0`)
  - Top purple loading progress bar & native offline fallback screen with **Retry**
  - Chrome Custom Tabs for external third-party links

## Build from Source

### Android Studio
1. Open this folder in Android Studio.
2. Let Gradle sync, then choose **Build → Build Bundle(s) / APK(s) → Build APK(s)**.

### Command Line (Gradle)
```bash
gradle wrapper --gradle-version 8.9
./gradlew assembleDebug
```
The APK will be generated at `app/build/outputs/apk/debug/app-debug.apk`.

## Disclaimer

This is an unofficial open-source wrapper around the public Apple Podcasts web player (`https://podcasts.apple.com/us/new`). It is not affiliated with, endorsed by, or sponsored by Apple Inc.
