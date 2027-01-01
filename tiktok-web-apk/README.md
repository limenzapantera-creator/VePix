# TikTok Web for Android

Independent Android wrapper for the official TikTok website.

## Build
From this directory, run:

```bash
gradle --no-daemon assembleDebug
```

APK output: `app/build/outputs/apk/debug/app-debug.apk`.

The app uses Android WebView, persistent cookies, DOM storage, media playback, fullscreen video and normal back navigation. It loads only `https://www.tiktok.com/`.

This is an unofficial web wrapper, not a TikTok client or a copy of TikTok. Server-controlled app prompts and redirects cannot be guaranteed to disappear.
