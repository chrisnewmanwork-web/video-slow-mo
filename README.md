# Showjumping Slow-Mo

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
   When a video opens the app asks whether to find jumps automatically or let you mark them by hand. **Tap to mark** is the manual alternative: switch the card to *Tap to mark*, play the video and tap
   **Slow down here** on the video each time the horse jumps. Each tap adds a slow-down starting just before
   the tap (to allow for reaction time); choose its length and speed in the card. Undo removes a mistaken tap.
4. Pick **Extra frames for slow sections** (Blend is the default):
   | Mode | What it does |
   |---|---|
   | Off | Repeats the nearest real frame (steppy slow-mo, fastest export) |
   | Blend | Cross-fades neighbouring frames; **Reduce ghosting** (on by default) lines the cross-fade up with the camera pan so the background doesn't double up |
   5. Choose the output frame rate (source / 30 / 60 — 60 gives smoother slow-mo from 30 fps footage) and
   **Export**. The result is saved to `Movies/SlowMo` as an H.264 MP4.

### How the export works

`MediaExtractor → MediaCodec decoder → OpenGL ES 3 → MediaCodec encoder → MediaMuxer`

For each output frame the speed curve is integrated (`output time = ∫ 1/speed`) and inverted to find
the exact source moment to show. The two source frames around that moment are decoded to GPU textures
and interpolated. Where the video is sped up (≥ ~1 source frame per output frame) the nearest real frame
is used instead, which keeps fast sections sharp.

**Blend with Reduce ghosting.** A plain cross-fade of two frames doubles anything that moved between them.
Footage panned with a subject moves in a few distinct ways (the subject is locked to the camera, the
background slides past, nearer objects slide past faster). For each pair of source frames the app finds a
coarse motion field on the GPU (a three-level coarse-to-fine block search, covering about ±10% of the frame so
fast pans are handled), reduces it to the two or three dominant whole-frame motions, and works out on a coarse
grid which of those motions (or none) best lines the frames up in each area. Each area is then cross-faded
along its own motion, so the content overlaps instead of doubling. Where no candidate motion fits it fades back
to a plain cross-fade, and because there are only a handful of whole-layer motions (not a vector per pixel) it
cannot tear or smear. The analysis runs once per frame pair and is shared by every in-between frame, so the
result is steady from frame to frame. Turn the switch off to get the plain cross-fade. (An earlier
per-pixel "Smart" interpolation mode was removed: it looked worse than a cross-fade on real footage.)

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

- Suggested jumps show a picture you can tap to play and check. Missed one? Scrub to it and tap **Slow down here**. **Undo** and **Redo** cover every curve edit.
- **Settings for this video**: tap Save settings to keep the curve, export options and jump suggestions for that video. Open it again later and the app offers to load them.
- Your export options and auto-detect settings are remembered between launches, and a short tips dialog shows on first run (reopen it with **Tips**).
- **Audio** is kept in exports and follows the speed curve like a tape machine: slow sections play lower in pitch, fast sections higher, and everything stays in sync. If the audio can't be processed the video is still exported without it. The preview plays audio at normal pitch.
- The preview shows timing only; interpolation happens on export.
- Export runs inside the app: keep it open (the screen is kept awake). Long 4K clips with Reduce ghosting on are slower.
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

## Tips

- **Reduce ghosting** works best on video shot outdoors.
- Use **0.5x** as the auto-detected slow-down speed for the most professional-looking result (it is the default).

## Google Play

Each release also attaches an Android App Bundle (`.aab`) for Play. See [docs/PLAY_STORE.md](docs/PLAY_STORE.md) for the checklist and the Data safety answers, and [PRIVACY.md](PRIVACY.md) for the privacy policy. The app targets API 36.

## Desktop version (Linux Mint and KDE)

A Linux desktop edition lives in [`desktop/`](desktop/README.md). It has the same features (speed curve, jump
suggestions, Blend with Reduce ghosting, re-timed audio, saved settings per video) and is released as an AppImage and
a tar.gz by its own GitHub Action (releases tagged `desktop-v...`).
