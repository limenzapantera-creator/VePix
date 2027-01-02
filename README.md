# PixAni

PixAni is a native Android frame-by-frame animation editor written in Kotlin.

## Editing
- Transparent canvas with configurable even width and height from 64 to 1024 pixels.
- Digital brush, eraser, line, rectangle, oval, filled shapes, flood fill and eyedropper.
- RGB and HEX color controls, brush size, symmetry, ruler and grid.
- Multitouch zoom and pan, rectangular selection, move, duplicate, delete, flip, rotate and scale.
- Per-frame timeline with thumbnails, frame duration and playback FPS controls.
- Onion-skin previews for the previous and next frames, each with independent opacity.

## Layers
- Up to 12 independent layers per frame.
- Add, duplicate, rename, show/hide, opacity, reorder, merge down and delete.
- Layer stacks are rendered independently and included in project files and autosaves.
- Active-layer selection, visibility and opacity are persisted.

## Import and export
- Import still images as frames.
- Import video into editable frames. Extraction is limited according to Android version and available heap.
- Save and open PixAni archives. New archives preserve layers and canvas dimensions; older frame-only archives remain readable.
- Export flattened frame sequences as ZIP, sprite sheets as PNG, and silent H.264 video as MP4.

## Resource limits
- Maximum 120 frames per project.
- Maximum 12 layers per frame.
- Canvas dimensions: 64–1024 pixels per side, even dimensions required.
- Export and layer operations check available heap before allocating large bitmap sets.

## Build
The Android module uses Kotlin/JVM 17, compile SDK 35, target SDK 35 and minimum SDK 23.

The source has not yet been compiled or runtime-tested in this development pass. A successful Android build and device validation are still required before release.