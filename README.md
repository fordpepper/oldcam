# OldCam

Android photo app that takes pictures the way an early-90s VHS camcorder looked. Every effect is
fixed math (shader formulas) applied live. There's no AI and no after-processing, and the viewfinder
shows exactly what gets saved.

## Install
Download `OldCam.apk` from the latest release, open it on the phone and allow "install unknown apps"
once. Or `adb install -r OldCam.apk`.

## Phones
Android 6.0 (2015) or newer, any phone with a camera.
- Android 11+: ultrawide and tele through the phone's own zoom switching (best quality)
- Android 9–10: ultrawide / tele as physical cameras or separate camera ids, where the phone exposes them
- older phones, or phones that hide their extra lenses: the tele button becomes a digital crop,
  the ultrawide button only shows up if the phone has one apps can reach
- phones without manual sensor control use normal auto exposure (no extra-short shutter)
- tablets / Chromebooks with only a front camera use that camera
- Android 6–9 asks for storage permission once (needed there to save into DCIM)

## Use
- The screen shows only the picture, the three lens buttons, the shutter and a small settings button
- **Lenses**: .6 / 1× / 3.5 (labels come from the phone's real lens data). Pinch = zoom,
  tap the active lens to reset the zoom
- Shutter button or either volume key takes a photo
- Photos go to `DCIM/OldCam`. There is deliberately no in-app gallery: look at them in the Photos app
- **VHS / NORMAL** (under the lenses):
  - VHS: the camcorder look below, with its short-shutter exposure
  - NORMAL: a plain full-resolution photo straight from the phone's own still pipeline: the phone's
    auto exposure / focus / white balance, no effect, no stamp. One still request on the running
    camera, no focus or exposure sequence first, zero-shutter-lag where the phone supports it.
    Works with every lens (pinch zoom is done by the camera so the photo matches the screen)
- **Settings** (slider button left of the shutter): choose which lines are burned into the VHS picture:
  time, date, coordinates (coordinates are off by default)
- Where the photo was taken is always written into the JPEG's metadata (GPS EXIF) when location
  access is allowed; the app uses the phone's GPS / network location, no Google services needed

Look: VHS '92, 1600×1200 JPEG: soft luma, smeared colour, tape noise, head-switch band, date stamp.

## Short shutter
The phone's auto exposure only provides the first frames. As soon as the app's own meter (a 32×24
sample of the camera image every 2nd frame) has a reading, it switches to manual exposure. Each
reading is paired with the exposure of the exact frame it measured (by sensor timestamp), so a
correction is based on what the sensor really did, not on requests still in the pipeline. That's
what stops it from pumping up and down. Once on target it holds still until the scene changes by
about half a stop; if more than 4% of the picture is blown out it exposes for the highlights.
The brightness is split as:
1. the shortest shutter the sensor's top ISO allows, but not shorter than 1/4000 s
   (hand motion is already under a pixel there, shorter only adds noise),
2. ISO for the rest,
3. if the shutter would need to be longer than 1/60 s, it stays at 1/60 s and the shader adds up to 4× gain.

Phones without the manual-sensor capability fall back to normal auto exposure.

## How the lenses are reached
For each lens the app tries several routes in order and falls back if the phone refuses one or the
route gives no frames within 3 s:
1. the official Android 11+ zoom ratio on the main camera (the phone switches the physical module itself),
2. the ultrawide / tele opened as its own camera id,
3. a physical-camera stream inside the main logical camera,
4. a digital crop as a last resort (only for tele, and only if 1 to 3 all fail).

Phone-side sharpening is turned off and noise reduction is set to FAST, so the old-camera look
comes from this app's own processing.

## Build
```
JAVA_HOME=~/.local/opt/jdk-17.0.21.1+2 ./gradlew assembleRelease
cp app/build/outputs/apk/release/app-release.apk OldCam.apk
```
Pure Android framework, no libraries: Camera2 → SurfaceTexture → GLES2 shader → screen / JPEG.

Code: `Looks.kt` (the VHS numbers), `Shaders.kt` (the image effect + meter), `Renderer.kt` (GL thread,
orientation, meter, photo readback), `CameraController.kt` (lens discovery, fallbacks, exposure loop),
`MainActivity.kt` (UI).
