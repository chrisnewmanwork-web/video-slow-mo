# Video Slow-Mo

An Android app that loads a video from your phone and re-times it with a **speed curve** — slow down or
speed up any part of the clip — and generates **extra frames** in the slowed-down sections so they stay
smooth instead of stuttering.

## Using it

1. **Choose a video** from your gallery (no storage permission needed).
2. Edit the **speed curve**. The horizontal axis is time through the clip, the vertical axis is speed
   (0.1x – 8x, logarithmic, with the 1x line highlighted).
   - Tap empty space to add a point · drag a point to change its time and speed · long-press an inner
     point to delete it. Use the slider under the graph for fine control, or the presets
     (slow-mo, time-lapse, speed ramp, fast→slow, slow→fast).
   - **Pinch with two fingers to zoom the timeline** (and drag with two fingers to pan) to pinpoint exact
     moments in long clips; the graph shows finer time ticks as you zoom. The **+ / − / Fit** buttons do
     the same, and the graph scrolls to follow the playhead during playback while zoomed.
   - "Smooth curve" eases between points instead of ramping linearly.
   - **Play** previews the timing (the preview player follows the curve live).
3. **Auto slow-down for jumps** (optional): tap **Find jumps** and the app looks for the horse in the clip and
   suggests slow motion for the moments it is airborne. Shaded areas on the graph show the suggestions; switch
   individual jumps off, tap **Go to** to preview one, choose the slow-down speed and sensitivity, then
   **Apply to speed curve** (this replaces the current curve, which you can then fine-tune by hand).
   See "How jump detection works" below.
4. Pick **Extra frames for slow sections** (Blend is the default):
   | Mode | What it does |
   |---|---|
   | Off | Repeats the nearest real frame (steppy slow-mo, fastest export) |
   | Blend | Cross-fades neighbouring frames |
   | Smart | Estimates motion on the GPU (coarse-to-fine, handles fast camera pans) and synthesises motion-compensated in-between frames, falling back to a cross-fade wherever the motion can't be matched |
5. Choose the output frame rate (source / 30 / 60 — 60 gives smoother slow-mo from 30 fps footage) and
   **Export**. The result is saved to `Movies/SlowMo` as an H.264 MP4.

### How the export works

`MediaExtractor → MediaCodec decoder → OpenGL ES 3 → MediaCodec encoder → MediaMuxer`

For each output frame the speed curve is integrated (`output time = ∫ 1/speed`) and inverted to find
the exact source moment to show. The two source frames around that moment are decoded to GPU textures
and interpolated. Where the video is sped up (≥ ~1 source frame per output frame) the nearest real frame
is used instead, which keeps fast sections sharp.

**Smart** mode estimates a dense motion field between each pair of source frames on the GPU with a
four-level coarse-to-fine pyramid of symmetric block matching (the coarsest level searches about ±10% of the
frame, so the fast pans you get when following a horse are handled; each finer level refines the one above).
The field is computed once per source-frame pair and reused for every in-between frame. Each output pixel
then samples both frames along the motion. Where the two motion-warped samples still disagree (occlusions,
parallax, repeating textures such as fence slats) it fades back to a plain cross-fade, so the worst case is
the Blend look rather than torn or speckled frames. It is not a neural interpolator, so very complex motion
(for example a horse's legs mid-stride) can still distort slightly.

### How jump detection works

Everything runs on the phone. Frames are sampled at 8 per second and an on-device object detector
(MediaPipe + EfficientDet-Lite0, which recognises "horse") finds the horse in each one. The model is about
4.5 MB and is downloaded by Gradle at build time (`downloadDetectorModel`), not stored in the repo.

The footage is assumed to be filmed **panning with the horse**, so the horse stays roughly in the same place
in the frame. What changes is its height in the frame relative to where it normally sits: over a fence it
rises. The app subtracts a rolling baseline of the horse's vertical position, measures the rise in units of the
horse's own height (so distance from the camera doesn't matter), and treats a sustained rise as a jump, padded
to include take-off and landing. Sensitivity sets how big the rise must be. This is a heuristic, not a trained
jump classifier, so check the shaded suggestions: very low-key jumps may be missed, and an exaggerated stride or
a camera tilt can occasionally look like one. Tune sensitivity per clip.

### Limitations

- The exported video has **no audio** (re-timing audio needs separate handling). The preview plays audio.
- The preview shows timing only; interpolation happens on export.
- Export runs inside the app: keep it open (the screen is kept awake). Long 4K clips with Smart mode are slow.
- The APK is built for 64-bit ARM (arm64-v8a) phones only; it won't install on x86 emulators.
- HDR / 10-bit sources are exported as standard 8-bit SDR H.264.

## Building

Requires JDK 17 and the Android SDK (API 35).

```bash
./gradlew testDebugUnitTest      # unit tests (speed-curve maths)
./gradlew assembleDebug          # debug APK  -> app/build/outputs/apk/debug/
./gradlew assembleRelease        # release APK -> app/build/outputs/apk/release/
```

Or open the folder in Android Studio (Ladybug or newer).

## Release APKs (GitHub Actions)

`.github/workflows/release-apk.yml` runs on every push to `main` (and on demand from the **Actions** tab). It
runs the unit tests, builds a release APK and publishes it as a **GitHub Release** (`v1.0.<run number>`) with the
APK attached. Download it from the repository's **Releases** page and install it on your phone
(you may need to allow installing from your browser/files app).

### Signing

By default the release APK is signed with the **debug key**, so it installs fine — but the key differs
on every CI run, so a newer release can't be installed *over* an older one (uninstall first).
To get stable, update-able releases, add a release key as repository secrets
(**Settings → Secrets and variables → Actions**):

```bash
keytool -genkeypair -v -keystore release.keystore -alias slowmo \
        -keyalg RSA -keysize 2048 -validity 10000
base64 -w0 release.keystore      # paste the output into KEYSTORE_BASE64
```

| Secret | Value |
|---|---|
| `KEYSTORE_BASE64` | base64 of `release.keystore` |
| `KEYSTORE_PASSWORD` | keystore password |
| `KEY_ALIAS` | `slowmo` (or whatever you chose) |
| `KEY_PASSWORD` | key password |

Keep the keystore file somewhere safe — you need the same key for every future update.
