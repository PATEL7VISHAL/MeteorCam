# MeteorCam

Android app for night-sky stills and timelapse on a phone camera. It captures RAW frames, subtracts a matching master dark, aligns on stars, and writes a stacked JPEG plus an H.264 timelapse. Copies of both go to `DCIM/MeteorCam` so they show up in the gallery. A session report records the exposure, interval, and anything the stack left out.

Requires Android 12 (API 31). It has been used on a Pixel 6a.

## Build

The SDK path belongs in `local.properties`:

```
sdk.dir=/path/to/android-sdk
```

```
./gradlew :core:session:test :app:assembleDebug
./gradlew :app:assembleRelease
```

The APK is named from the version and the build type, for example `app/build/outputs/apk/debug/0.1.0-beta-debug.apk` and `app/build/outputs/apk/release/0.1.0-beta-release.apk`. The release build is minified and signed with the debug key so it can be installed locally. Use a real keystore before publishing.

On a phone with USB debugging:

```
./gradlew :app:installDebug
```

## Use

1. Put the phone on a tripod, open Camera, and allow camera access.
2. Pick a lens, then shutter, ISO, and focus. Infinity focus and a short shutter (about 0.5–2 s) suit meteors. Presets such as Meteor watch are a starting point. The viewfinder meters automatically; the saved frames use the exposure and ISO chosen when the run starts.
3. On the Dark tab, cover the lens and capture a master dark at that same shutter, ISO, and lens. A later light run subtracts it before alignment.
4. Set the run length, turn the stack and timelapse on, and start. Keep every RAW off is the normal mode: each frame is stacked and encoded, then released, so a long run does not fill the disk with DNGs.
5. When the run ends, the stacked JPEG and the timelapse are copied to `DCIM/MeteorCam`. Photos lists the session and its report.

The timelapse keeps every captured frame. The stack can leave a frame out when star positions no longer share one shift. That count is in the session report, and those frames are still in the video.

## Why this exists

I had been using Google Camera, both Astro mode and timelapse. They work well, and a meteor can still fall between frames when the shutter stays long. A GCam port, with a few developer settings changed, could bring the shutter down, but the built-in Kepler path was fixed at about 10 fps into a 1 second clip. I wanted the shutter, the length of the run, and the timelapse playback in my own hands.

Working through frames in [Siril](https://siril.org/) made the rest concrete: darks, registration, and what a stack is actually averaging. MeteorCam is that workflow on the phone, with the controls left visible.

It was written with a coding agent, in the usual way of vibe coding, and then tried at night on a real phone. The ideas and the testing are mine. The agent did a great deal of the typing, and the nights decided what stayed.

## Inspiration

- Google Camera, for Astro mode and timelapse.
- GCam ports collected by Celso Azevedo: [celsoazevedo.com/files/android/google-camera](https://www.celsoazevedo.com/files/android/google-camera/)
- [Siril](https://siril.org/), for stacking, calibration, and a clear picture of the processing.

See `ARCHITECTURE.md` for the module split and the capture rules.
