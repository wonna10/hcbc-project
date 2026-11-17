# GreyOut: health-campaign demo

The longer you scroll TikTok (or Instagram or YouTube), the more the colour drains from
your phone screen. Leave the app and the colour comes back.

| 75% colour left | 48% | Fully grey | Colour returning |
|---|---|---|---|
| ![75%](docs/fade-1-75pct.png) | ![48%](docs/fade-2-48pct.png) | ![grey](docs/fade-3-grey.png) | ![returning](docs/fade-4-returning.png) |

## Effects

All three effects build up together over the same time, and each has its own on/off switch
in the app.

| Effect | What happens | How | Needs |
|---|---|---|---|
| 🎨 Colour fades | The screen drains to black and white | See "The fade" below | Any phone (root for a true smooth fade) |
| 🔇 Sound fades | Audio gets muffled, then quiet | `SoundEffects.kt`: a `DynamicsProcessing` effect on the global audio mix cuts the high frequencies, then lowers the gain. Falls back to turning the media volume down if the device refuses | Android 9+ |
| 🐢 Feed slows down | The app looks choppy (about 3 frames a second, slowing to 1) and slowly blurs | `FeedSlowdown.kt`: takes a picture of the app's window a few times a second and shows that still, blurred, over the live app. Touches pass through, so scrolling works but looks laggy | Android 14+ |

| About 50% | 100% |
|---|---|
| ![50%](docs/effects-50pct.png) | ![100%](docs/effects-100pct.png) |

Android limits window screenshots to about 3 a second, so that is the fastest "choppy" rate
(not 5 fps). Apps that block screenshots (banking apps, DRM video) can't be slowed this way.

## How it works

| Piece | File | What it does |
|---|---|---|
| App detection | `GreyOutService.kt` | An accessibility service that hears every "window changed" event and knows which app is in front. Every 250 ms it adds time while a target app is open (and the screen is on). The time drains back at 5× speed when you leave. |
| Fade effect | `ScreenEffects.kt` | Turns the 0 to 100% level into something visible (see below). |
| Control panel | `MainActivity.kt` | Setup status, a switch for each effect, the duration, the target apps, a reset button and a presenter preview slider. |

**The fade, in three steps:**
1. **0–99%:** a grey "wash" overlay above every app (`TYPE_ACCESSIBILITY_OVERLAY`, which doesn't block touches) gets steadily stronger, so colours look faded and drained.
2. **100%:** it switches on Android's real **Grayscale** colour correction, the same one Digital Wellbeing's Bedtime mode uses, and the wash fades out, leaving a crisp black-and-white screen. A badge says *"Your screen is grey. Time for a break? 🌿"*.
3. **With root (best):** a true, smooth fade from colour to grey with no wash. See "Rooted emulator" below.

## Build & install

You need Android Studio's SDK and JDK 17.

```bash
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## One-time setup on the demo phone

1. **Allow full black & white** (from a computer, with USB debugging on):
   ```bash
   adb shell pm grant com.hcbc.greyout android.permission.WRITE_SECURE_SETTINGS
   ```
2. **Turn on the service.** Go to Settings → Accessibility → *GreyOut screen-time fade* → On.
   Or from adb:
   ```bash
   adb shell settings put secure enabled_accessibility_services com.hcbc.greyout/com.hcbc.greyout.GreyOutService
   ```
   On Android 13+, if you installed the APK by tapping the file (not with adb) and the toggle is
   greyed out, open App info → ⋮ → *Allow restricted settings* first.

## Rooted emulator (true, smooth fade)

A standard emulator can't show the grey effect: its virtual display driver ignores Android's
colour matrices, so system Grayscale switches on but the picture stays in colour. With root
there's a way around it.

1. Create an emulator with a **"Google APIs"** system image (not "Google Play"), so `adb root`
   works. In Android Studio's Device Manager pick a "Google APIs" image, or from the command line
   (use `x86_64` instead of `arm64-v8a` on an Intel machine):
   ```bash
   sdkmanager "system-images;android-35;google_apis;arm64-v8a"
   avdmanager create avd -n GreyOut_Rooted_API35 -k "system-images;android-35;google_apis;arm64-v8a" -d pixel_9_pro_xl
   ```
   Then start it:
   ```bash
   emulator -avd GreyOut_Rooted_API35
   ```
2. Once it has booted, run this. It installs the app, grants the permission, turns on the
   service and starts the root helper:
   ```bash
   ./scripts/start-root-helper.sh --install
   ```
   **Run it again after every emulator reboot** (without `--install` is fine).
3. Open GreyOut. Setup should show *"✅ Root helper connected"*.

How it works: `RootHelper.kt` ships inside the APK and runs as root through `app_process`.
The app sends it the saturation over a localhost socket (`RootBridge.kt`).

- **On the emulator** it uses Android's per-app layer saturation
  (`cmd color_display set-layer-saturation`, the mechanism Digital Wellbeing uses) on the app in
  front plus the system bars, and forces GPU composition so the change is really drawn.
  The wallpaper stays in colour.
- **On a real rooted phone** it uses whole-display saturation (`SurfaceFlinger` 1022). A phone
  with Magisk-style `su` doesn't need the helper at all: the app calls `su` itself.

To capture what the emulator really shows (plain `adb screencap` works here too, because the
grey is drawn into the app's own layers):
```bash
adb emu screenrecord screenshot ~/Desktop/
```

## Running the demo

- Set **"Time in app until fully grey"** to 15–60 s for a live demo (it goes up to 60 min for real use).
- Open TikTok and scroll. The badge counts down "Colour left: X%".
- Go back home and the colour returns at 5× speed.
- **Presenter preview slider:** drag it to show any greyness level instantly, without opening TikTok.
- **On an emulator** with no TikTok: tick *Chrome* as a target app.

## Gotchas

- **Don't force-stop the app.** Android then removes it from the enabled accessibility services, and you'll need to turn it back on.
- Without root, screenshots and screen recordings are taken *before* colour correction, so the 100%
  black-and-white step won't show up in them. Film the phone with another camera if you want it in a video.
- On a standard (non-rooted) emulator the 100% black-and-white step doesn't show at all. Use the rooted
  emulator above, or a real phone.
- If the user already had colour correction turned on, GreyOut leaves it alone.
- Turning the service off (or uninstalling) removes the overlay and restores colour.
