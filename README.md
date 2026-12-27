<div align="center">
  <img src="docs/assets/meteorcam-icon.svg" alt="MeteorCam Logo" width="160" height="160" />
  <h1>MeteorCam</h1>
  <p><strong>Capture, calibrate, and stack night-sky photos & timelapses on Android.</strong></p>
</div>

---

MeteorCam is an Android app for capturing night-sky photos and timelapses using a phone camera.

It captures RAW frames, applies matching master-dark calibration, aligns stars, and produces a stacked JPEG image and an H.264 timelapse. Both outputs are copied to `DCIM/MeteorCam` so they appear in the phone's gallery. Each session also includes a report with capture settings and processing details.

**Requirements:** Android 10 or newer. Currently tested on a Google Pixel 6a and a Realme RMX2193 running Android 11.

## Phone requirements

MeteorCam needs:

- Android 10 or newer
- A rear camera that can save RAW photos
- Manual shutter speed and ISO
- Enough memory for the app to build the stacked image

Settings has a **Compatibility** screen. Green means ready, yellow means it can run with a limit, and red means Astro stays off.

### For a better image

These are not hard blocks, but they help:

- About **5 GB** of free storage
- **4 GB** of RAM. **6 GB or more** is more comfortable
- A stable tripod, so stars stay sharp
- A matching master dark for the same lens, ISO, and shutter speed
- Enough light for the shutter you choose. Some phones cannot keep the shutter open as long as others

A phone with less RAM or storage can still open the app. Long stacks and saved sessions are simply tighter.

### Shutter and ISO caution

A short shutter takes more pictures in the same time. The phone then has more work to do, uses more memory, and can get hot.

A very long shutter keeps the camera sensor working for a long time on each picture. That can be hard on the sensor. A very high ISO can make the picture noisier.

Try a balance. Do not always use the shortest shutter or the highest ISO. Pick a shutter and ISO that still show the sky, and that this phone can hold.

## Features

- Manual camera controls for lens, shutter speed, ISO, and focus.
- RAW frame capture.
- Master dark-frame calibration, with a quality score after each new dark.
- Star alignment and image stacking on the CPU.
- H.264 timelapse generation. The video uses a lighter crisp grade, on the GPU when the phone supports it.
- Optional RAW frame retention.
- Save the stacked RAW to `DCIM/MeteorCam/raw` as a DNG. Keep stacked RAW can be turned off so a finished session keeps only the preview JPEG.
- Fine-tune a saved photo, stacked RAW, or timelapse after capture. Soft clears cloud-like sky blotches, Balanced lifts the sky and clears more grain, and Strong makes the smoothest sky. Timelapse uses a lighter per-frame clean and overlapping decode so a long clip finishes sooner.
- Session reports with capture and processing information, including how many times the star lock broke.

## Build

Set the Android SDK path in `local.properties`:

```properties
sdk.dir=/path/to/android-sdk
```

Run the tests and build a debug APK:

```bash
./gradlew :core:session:test :app:assembleDebug
```

Build a release APK:

```bash
./gradlew :app:assembleRelease
```

The APK is named `MeteorCam_v`, then the app version and build type. For example:

```text
app/build/outputs/apk/debug/MeteorCam_v0.0.50-beta-debug.apk
app/build/outputs/apk/release/MeteorCam_v0.0.50-beta-release.apk
```

The current release build is minified and signed with the debug key for local installation. Configure a proper release keystore before publishing.

Install the debug build on a connected phone with USB debugging enabled:

```bash
./gradlew :app:installDebug
```

## How to use

### 1. Create a master dark frame

Before capturing the night sky, open the **Dark** tab.

- Cover the camera lens completely so no light enters.
- Select the lens, ISO, and shutter speed you plan to use.
- Capture the dark frames to create a master dark.

A dark frame records sensor noise and other unwanted patterns without the light from the sky. MeteorCam uses the matching master dark to calibrate light frames before further processing.

For the best match, use the same lens, ISO, and exposure time. Sensor temperature can also affect how closely the dark frame matches.

### 2. Configure the camera

Open the camera screen and choose:

- **Lens:** Select the camera you want to use.
- **Shutter:** Choose how long each frame is exposed.
- **ISO:** Adjust sensor sensitivity.
- **Focus:** Set focus manually, usually near infinity for stars.

For meteor watching, shorter exposures (around 0.5–2 seconds) allow more individual frames to be captured during a session. This gives you more opportunities to catch brief events. Short exposures also make the phone work harder.

For faint stars and deeper sky detail, longer exposures collect more light per frame. However, they also mean fewer frames during a fixed session and can increase sky brightness or star movement.

There is no single best exposure for every situation. Choose a balanced shutter and ISO for the sky, the phone, and what you want to capture.

The viewfinder meters automatically. Captured frames use the exposure and ISO selected when the session starts.

### 3. Start a capture session

Choose the session duration and enable the processing options you want:

- **Stacking:** Align and combine suitable frames to produce a final image.
- **Timelapse:** Generate an H.264 video from captured frames.
- **RAW retention:** Keep the original RAW files if you want to inspect or process them later.

RAW retention is disabled by default. In the normal workflow, frames are processed and temporary RAW data is released to avoid filling the phone's storage during long sessions.

Put the phone on a stable tripod, then start the session.

### 4. View the results

When processing finishes, MeteorCam saves the results to:

```text
DCIM/MeteorCam
DCIM/MeteorCam/raw
```

The session results include:

- **Stacked JPEG:** The final aligned and combined image.
- **Timelapse:** An H.264 video of the capture session.
- **Stacked RAW:** Optional, from Photos, saved under `DCIM/MeteorCam/raw` as a DNG.
- **Session report:** Capture settings and processing details, including frames excluded from stacking.

A frame can be excluded from stacking when its stars cannot be aligned reliably with the other frames. This does not necessarily mean that the frame is lost from the timelapse.

The Photos screen lists saved sessions and their reports. Open Fine-tune on a session to preview Soft, Balanced, or Strong, then export a new copy. A timelapse export shows an estimate first, then elapsed time and time left.

## Why this exists

I had been using Google Camera, both Astro mode and timelapse. They work well, but a meteor can still fall between frames when the shutter stays long.

A GCam port, with a few developer settings changed, could bring the shutter down, but the built-in Kepler path was fixed at about 10 fps into a 1-second clip. I wanted control over the shutter, the length of the run, and the timelapse playback.

Working through frames in [Siril](https://siril.org/) made the rest concrete: dark frames, registration, and what a stack is actually averaging. MeteorCam brings that workflow to the phone while keeping the camera controls visible.

## Development

MeteorCam has been developed with AI coding agents. The implementation has been generated with substantial AI assistance, and I am continuing to inspect, review, and test the code on real hardware.

The project is still evolving. Performance, camera compatibility, and processing behaviour need further testing across devices.

## Inspiration

- Google Camera, for Astro mode and timelapse.
- GCam ports collected by Celso Azevedo: https://www.celsoazevedo.com/files/android/google-camera/
- [Siril](https://siril.org/), for stacking, calibration, and a clear picture of the processing.

On a first launch the shutter starts at 0.5 s, ISO 400, and infinity focus. Timelapse is on, playback is 24, capture pace is Max, and the shutter sound is on. A phone that already has saved settings keeps those.

How capture, stacking, and the hybrid CPU stack / GPU timelapse path work is in [docs/PROCESSING.md](docs/PROCESSING.md). `ARCHITECTURE.md` is the older module note.

## License

MeteorCam is licensed under the **GNU General Public License v3.0 only (GPL-3.0-only)**.

See [LICENSE](LICENSE) for the full license text and [NOTICE](NOTICE) for project copyright and third-party dependency information.

Third-party libraries and dependencies retain their respective original licenses and copyright notices. Their licenses are not replaced by MeteorCam's license.
