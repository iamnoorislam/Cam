# CineCam: a natural, cinematic camera for the Oppo Find X9 Pro

A Camera2-based camera app (Kotlin, Android 12 to Android 17) that bypasses Oppo's camera-app
processing and renders images with its own tone curve, aiming for a dedicated-camera look:
gentle contrast, soft highlight roll-off, real texture, no waxy smoothing, no over-sharpening.

## Features

**Photo**
- 50 MP by default (uses Android's ultra-high-resolution sensor mode when needed), 12.5 MP binned option
- Optional RAW (DNG) alongside the JPEG
- JPEG quality 92 / 97 / 100
- Tap to focus and meter, pinch zoom, lens buttons (0.6× / 1× / 3× / 6× … based on what the phone exposes)
- Flash off / auto / on / torch, 3 s and 10 s self-timer, volume-key shutter

**Portrait** (people): on-device person detection (ML Kit, works offline), then a background effect
added after the shot. Styles: Smooth, Creamy (lens-like, round highlight bokeh), Bubble, Spin, Zoom,
Color point (background black & white) and Studio (dark backdrop). The slider sets the blur strength (f/8 to f/1.0).

**Pro mode** (also available in Video): manual ISO, shutter speed (1/8000 to 30 s), manual focus,
white-balance presets (2800 K to 7500 K), exposure compensation, and an "ALL AUTO" reset.

**Video**
- Asks for 8K 30 fps by default and falls back automatically to the best mode the phone actually offers
- 24 / 25 / 30 / 60 fps, HEVC or H.264, bitrate up to 200 Mbps, 48 kHz stereo AAC audio
- Uses the phone's high-quality real-time noise reduction and sharpening (at up to 30 fps)
- Stabilisation: OIS only (full frame, the default) or OIS + EIS

**Looks** (tap the look name in the top bar to switch, applied live to the preview, photos and video).
All looks except Flat expose about 1/3 stop darker to protect highlights, then brighten shadows and mid-tones
with a filmic shoulder, so pictures are brighter without blown skies.
- **Vivid** (default): bright, punchy contrast
- **Natural**: true-to-life tones, very gentle contrast
- **Cinematic**: soft film-like toe and shoulder, slightly lifted blacks, faint warm-highlight / cool-shadow split
- **Flat**: log-style curve for colour grading

**Processing controls** (Settings): sharpening Off / Balanced / High, noise reduction Minimal / Light / Strong / Off.
The defaults (Balanced sharpening, Minimal NR) give the "not too harsh, not too soft" result.

**Interface**: rule-of-thirds grid, horizon level, live ISO and shutter readout, recording timer,
last-shot thumbnail (tap to open). Files are saved to `DCIM/CineCam`.

**Camera capability report** (Settings → Advanced): shows exactly what your phone lets apps use
(50 MP, 8K, RAW, manual controls, custom tone curve). Run it first on your phone.

## Building the APK

### Option A: Android Studio (easiest)
1. Install Android Studio (Narwhal or newer) from developer.android.com/studio.
2. File → Open → pick this `CineCam` folder. Let Gradle sync (it downloads the SDK the first time).
3. On the phone: Settings → About device → tap *Version* 7 times to unlock Developer options, then turn on **USB debugging**.
4. Plug the phone in, pick it in the device menu, and press ▶ Run.

### Option B: GitHub builds it for you (no Android Studio needed)
1. Create a new GitHub repository and upload the contents of this folder.
2. The included workflow (`.github/workflows/build.yml`) builds automatically. Open the **Actions** tab,
   open the latest run, and download **CineCam-apk**.
3. Copy the APK to the phone and open it (allow "install unknown apps" when asked).

### Command line
```
./gradlew assembleRelease     # APK in app/build/outputs/apk/release/
```
(Needs JDK 17 and the Android SDK, with `ANDROID_HOME` set or a `local.properties` file.)

## Honest limitations

- **8K on the Find X9 Pro:** Oppo's official specs list 4K 120 fps as the Find X9 Pro's top rear
  video mode. 8K 30 fps is a Find X9 **Ultra** feature. The app requests 8K and will record it on any phone
  that offers it, but on the X9 Pro expect it to fall back to 4K 30 and show a message saying so.
- **50 MP:** the Find X9 Pro's main sensor is 50 MP. Whether *third-party* apps get the full 50 MP
  depends on Oppo's camera driver. The app tries the normal path, then the Android ultra-high-resolution
  mode, then falls back and tells you. Full 50 MP is used at 1× only; zoomed shots use the binned mode.
- **Telephoto / ultrawide:** reached through the zoom ratio the phone exposes. If Oppo hides a lens
  from third-party apps, no app can use it. The *Rear camera ID* setting lets you try individual lens IDs.
- **Processing:** CineCam replaces Oppo's tone curve and sets its own sharpening and noise-reduction
  levels through standard Android controls. Oppo's multi-frame HDR, AI scene and portrait effects live
  in Oppo's own camera app and are not applied here. Some low-level sensor processing (demosaicing,
  lens shading) always happens in hardware. For completely untouched data, enable RAW (DNG).
- Photo aspect ratio is the sensor's native 4:3.

## Project layout
```
app/src/main/java/com/cinecam/app/
  MainActivity.kt          UI, gestures, pro controls, modes
  SettingsActivity.kt      settings + capability report
  camera/CameraController  Camera2 session, 50MP capture, RAW, video recording, 3A
  camera/CameraCaps        what the phone supports; picks photo / video modes
  camera/Looks             tone/colour curves (Natural, Cinematic, Flat)
  camera/MediaSaver        saving to DCIM/CineCam
  ui/                      viewfinder and overlay (grid, level, focus ring)
```
