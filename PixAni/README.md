# PixAni

PixAni is a native Android frame-by-frame 2D animation editor.

## Current prototype
- Native Android/Kotlin project (no WebView).
- Transparent drawing canvas with a digital round brush.
- Frame creation, duplication, deletion and frame selection.
- Onion-skin preview of the previous frame.
- Playback preview with adjustable FPS (1–30).
- Video import through Android's document picker, extracting editable frames.
- PNG frame-sequence export as a ZIP archive.
- GitHub Actions workflow builds a debug APK.

## Build
The GitHub Actions workflow runs `gradle assembleDebug` with JDK 17 and Android SDK.
The APK is uploaded as the `PixAni-debug` workflow artifact.

## Planned next work
MP4 export, persistent editable project files, zoom/pan, ruler and guides, selection tools, improved timeline thumbnails and memory-efficient video frame storage.
