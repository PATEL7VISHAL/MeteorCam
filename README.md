# MeteorCam

Android astrophotography capture for a phone's real camera, starting with capability inspection and measured RAW/DNG sessions. This build does not stack, calibrate, or detect meteors.

## Build

Use the Gradle wrapper. The SDK path belongs in `local.properties`:

```
sdk.dir=/path/to/android-sdk
```

```
./gradlew :core:session:test :app:assembleDebug
```

On a phone with USB debugging:

```
./gradlew :core:camera:connectedDebugAndroidTest
./gradlew :app:installDebug
```

The instrumented test checks that the capability report matches Camera2. It does not invent a Pixel 6a result. No phone was attached when this build was assembled, so capture latency, DNG size, and sustained 30- or 60-minute behavior are not claimed.

## What you can do on a device

1. Open Camera and allow camera access. The app writes a capability report from that phone.
2. Choose exposure, ISO, focus, white balance, run length, and a storage budget.
3. Start capture. Frames are saved as DNG under the app's MeteorCam directory. The capture report records actual exposure, ISO, interval, failures, write time, disk, battery, and device thermal status.
4. Sessions lists what was kept. RAW files stay after a finished or interrupted run.

Open the capability report from the Camera screen. A short run says that 30- and 60-minute captures were not measured.

See `ARCHITECTURE.md` for the module split and the capture rules.
