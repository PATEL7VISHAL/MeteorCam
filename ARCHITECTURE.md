# MeteorCam architecture

This note describes the modules and the capture path. Stacking, dark frames, the hybrid CPU stack / GPU timelapse, stacked RAW, and after-session fine-tune are implemented. `docs/PROCESSING.md` is the process map. Where this file disagrees with that map, follow the process map. A separate meteor detector is not in this build. After a session, Photos shows how many times the star lock broke, using the alignment already done for the stack.

The project license is GNU GPL v3 only. See `LICENSE` and `NOTICE`.

## Modules

```
:app              Jetpack Compose UI. No Camera2 calls.
:core:camera      Camera2 inspection, preview, RAW/DNG capture, foreground service, fine-tune export.
:core:session     Models, storage, estimates, stacking math, fine-tune math, and report text. No Android imports.
```

`:app` depends on `:core:camera` and `:core:session`. `:core:camera` depends on `:core:session`. The session module is a plain Kotlin library so storage, budget, interval, stacking, fine-tune, and report behavior can be unit tested without a device.

Stacking math, dark matching, stacked Bayer DNG writing, and fine-tune of RGB, Bayer, and video frames live in `:core:session`. Camera capture, the GPU crisp grade, the video encoder, gallery copies, and the fine-tune file path live in `:core:camera`.

## What runs where

- `CapabilityInspector` reads `CameraCharacteristics`, stream maps, `SENSOR_COLOR_TRANSFORM1` for stacked DNG ColorMatrix1, and, on API 35+, `CameraDeviceSetup.isSessionConfigurationSupported`. It does not fill in sizes, exposure limits, or ISO limits that the device did not return.
- `CameraEngine` owns the camera thread, the capture session, and DNG writing. The UI thread never waits on the camera.
- `CaptureCoordinator` lives on the application object and is the only object the UI calls. Fine-tune preview, fine-tune export, and Save stacked RAW also go through it, on an IO dispatcher.
- `CaptureService` is a camera foreground service with a partial wake lock. It does not own the capture loop. The loop keeps running if the activity's preview surface is destroyed; the engine then uses an off-screen `SurfaceTexture` and records that the session was recreated.
- `MeteorStore` writes session files by writing a temporary file, syncing it, and renaming it. A failed write deletes the temporary file. A finished DNG is not deleted.
- `FineTuneEngine` runs after a session is saved. It does not change capture.

## Session directory

```
MeteorCam/Sessions/Session_YYYY_MM_DD_NNN/
  session.json
  master_stack/          stack.f32 when Keep stacked RAW is on, plus stack.json and preview.jpg
  timelapse/             the session video, when a timelapse was requested
  meteors/candidates/    reserved. No detector writes here yet
  raw/original_0001.dng
  metadata/frames.json
  metadata/benchmark.json
  metadata/benchmark.txt
```

Device-level reports are `MeteorCam/reports/capability.json` and `capability.txt`. The root is app-specific external storage.

`session.json` is written as `RUNNING` before the first frame and updated after every frame. On the next launch, a session still marked `RUNNING` becomes `INTERRUPTED`. Incomplete `*.tmp` files are removed and named in the session notes. DNG files stay.

Keep stacked RAW is on by default. The float mean is written first so the preview can fall back to it. If the option is off and the preview JPEG exists, `stack.f32` is deleted after the preview is written. Photos can then no longer save or fine-tune that session’s stacked RAW.

## Capture behavior that is easy to misread

- Manual exposure sets AE off and sends both exposure and ISO. Automatic leaves both to AE. Hybrid sends exposure-time priority only when `CONTROL_AE_PRIORITY_MODE` advertises it (API 36). It is not simulated by guessing an ISO.
- AWB off is listed in the capability report when the camera has it, and it is not offered as a live capture control. The still JPEG is graded on the CPU. A stacked RAW DNG stores ColorMatrix1 from the daylight sensor colour transform when the phone reports it, and the identity matrix if that key is missing. AsShotNeutral stays 1,1,1 so editors such as Snapseed can open the file.
- The viewfinder uses auto exposure and reports the exposure and ISO the camera actually applied. Set from view, and Automatic at the start of a capture, copy that meter into the manual capture controls. During a run the viewfinder is a target of the still request, so it updates once per frame.
- With Keep every RAW on, the next still waits for the DNG write. With Keep every RAW off, the RAW samples are copied and queued, and the camera keeps exposing.
- A frame counts as dropped when capture fails, times out, loses a buffer, or the DNG write fails. A full processing queue leaves that frame out of the stack and the video. That is counted separately from a camera drop.
- High-resolution and maximum-resolution RAW sizes are reported and are not selected. This build uses the largest standard RAW size.
- Sensor temperature is read only from a capture-result key whose name contains "temperature" and not "color". PowerManager thermal status is labeled as device thermal, not sensor temperature.
- Before a run starts, disk use is estimated for the process that will actually run. With Keep every RAW off, that is one float stack (width × height × 4) plus the disk reserve. The storage budget does not block that run. With Keep every RAW on, the estimate is every DNG plus the stack, and a timed run is refused when the DNG space exceeds the budget or free disk. Capture does not wait on the stacker: a configurable queue (default 3, range 1–8) holds frames. If the queue is full, capture waits briefly for a free slot, then leaves that frame out of the stack and the video. A matching master dark is subtracted in sensor coordinates before alignment. A dark is used only when the sampled median, a high percentile, and the rim all look covered. A leaked or bright-rim master stays in the library and is not subtracted. Nothing is deleted to make room.

## Star lock, in short

`docs/PROCESSING.md` has the full lock rules. The current code does this:

- Stars are local peaks on a 4×4 binned copy. The candidate floor comes from the darker bins. Each peak must also stand out from the bins around it. Up to 48 spread stars are kept.
- After the sky has moved 1.5 px since the last star snapshot, a point that stayed on the same sensor pixel is treated as a stuck pixel.
- Frames before the first lock may be stacked unaligned. The first frame with at least 3 stars becomes the reference. A later lock drops those earlier unaligned frames.
- Each reference star matches only one current star. A match needs 4 agreeing stars within 2.5 px, or 3 if only 3 are present. Matched pairs must also keep their distances.
- A meteor hold lasts about 10 seconds at the predicted shift and turn. At 0.5 s that is 20 frames. After that, unmatched frames leave the mean and still go to the timelapse.

## Tests

`:core:session` unit tests cover session names, camera selection, budget limits, interval measurement, plan rejection, report wording, RAW retention, star lock, dark quality, and fine-tune.

`:core:camera` has an instrumented test that compares the capability report with `CameraCharacteristics` on a connected device. Recent Pixel 6a debug runs checked Camera, Photos, Dark, Settings, reports, fine-tune, and stacked DNG export in daytime. Night-sky lock still needs a dark sky.

## Lenses

The capability report lists one `CameraCapability` per selectable lens. The key in `cameraId` is `"<camera>"` for the main lens, `"<camera>#<physical id>"` for another physical lens of a logical multi-camera (ultrawide, telephoto), and `"<camera>#x2"` for a 2x center crop of the main lens. `openCameraId(key)` gives the real camera to open. Physical lenses set `OutputConfiguration.setPhysicalCameraId`, and the DNG uses the physical characteristics and result. The 2x crop uses the viewfinder zoom ratio and a centered, Bayer-aligned crop of the full RAW (`cropRectFor`) for stacking and timelapse. DNGs stay full-frame.

Darks are stored with the lens key, size, ISO, and exposure. `resolveDark` takes an exact match first. A crop lens with no exact dark falls back to the base lens's full-frame dark, cropped to the same center.

## Presets, dark flow and release build

- Quick presets (`QuickPresets.kt`) are generated from the camera limits into `presets.json`; user presets are kept on regeneration.
- The camera screen checks for a matching dark when the shutter is pressed, before any countdown. Choosing a dark locks shutter and ISO. The Dark tab copies the camera lens, shutter, and ISO once when it opens, then keeps its own lens and exposure. Changing those Dark controls does not change the camera screen. The Dark tab uses the last light capture's values when shutter or ISO is automatic.
- When a dark is saved, the master is scored from 0 to 100. The score uses the sampled median, a high percentile, and whether the rim is brighter than the middle. The note also shows how many frames went into the master.
- `assembleRelease` is minified and signed with the debug key for local installs. Use a real keystore to publish. The APK file name is `MeteorCam_v`, then the version and build type.
- The app installs on Android 10 and newer. After the camera report is ready, Settings shows a compatibility check. If RAW, manual exposure, or stack memory is missing, Astro stays off. Low phone RAM or low free storage is shown as a yellow limit.

## Post-processing threads

Capture copies each RAW frame once, offers that copy to `TimelapsePipeline` without waiting, then offers it to the stack queue. A full stack queue leaves the frame out of the stack and can still keep it in the video. `StackWorker` takes stack frames from `RawFrameBuffer` in order and accumulates them on the CPU. The video path is a grade thread and an encode thread joined by bounded FIFO queues, so order is kept and the stages overlap. A frame is left out of the video only when the video queue has no room. `finish` drains both stages before the encoder is finalized. The first kept frame primes the grade and is also encoded.

## Grading and adaptive UI

- `astroGrade` (`AstroToner.kt`) renders the stack preview from demosaiced linear RGB. It measures sky and vignetting on a coarse low-percentile grid and removes it, so the whole frame sits on one level. On the still, that grid continues its slope out to the frame edge and the vignetting gain turns about the sky level, which keeps the rim and the centre even. The sky is lifted to a dark-blue pedestal instead of being clipped to black, noise below it is compressed softly, empty-sky colour differences are blurred more than brightness, and a moderate saturation boost keeps stars coloured. `StarLook.kt` holds the still and video tone curves, the limited star colour, and the faint glow given only to the brightest compact stars. The tone curve is a lookup table; row loops run in parallel. `AstroSmoothing` carries noise and white-balance estimates between timelapse frames to avoid flicker. The stack preview is graded at the sensor size. Isolated Bayer spikes are replaced before demosaic, and compact star cores are tightened. The mean and the colour planes are released as soon as the next stage no longer needs them, and the still falls back to half resolution only if that full-size grade still does not fit in the heap.
- Timelapse frames use the lighter crisp grade. Stacking stays on the CPU. The crisp flatten, sky blur, and tone run on the GPU through `GpuCrispGrade` when GLES compute is available, and fall back to the CPU otherwise. `docs/PROCESSING.md` is the process map.
- `AdaptiveDensity` (`ui/AdaptiveDensity.kt`) scales all dp and sp when the screen has fewer dp than the Pixel 6a, which leaves its layout unchanged.
- The screen stays on for Camera and while a capture is running. Photos, Dark, and Settings can sleep.
- Run length and the longer capture options sit behind More. Live capture counters update in their own chip. Photos uses one 5-second clock for recent cards. Reports show a short summary above the full text. Longer notes sit behind `InfoHint`.

### Sky smoothing

`astroGrade` blurs the luma (4× block average) and chroma (2× block average) planes on a downscaled copy and mixes it in only where no star signal is present (`skyMix`). A star has to stay bright after the 3×3 blur, so a one-pixel colour spike is treated as sky. Chroma in the sky is damped to 12%. Stars keep their sharp pixels and colour. Faint stars below about 3σ are softened as a trade-off. The still preview also replaces isolated Bayer spikes before demosaic. The saved float stack is unchanged.

## After the session

Photos can save the stacked RAW as a Bayer DNG under `DCIM/MeteorCam/raw`. Save stacked RAW writes only that DNG. A dark-subtracted stack uses black level 0 when every sample is already at or above zero. If noise left some samples below zero, the DNG adds a black pedestal and stores that pedestal as the black level, so those samples are not clipped. The colour matrix is the daylight matrix when the phone reports one.

Fine-tune can clean the photo, the stacked RAW, or the timelapse at Soft, Balanced, or Strong. Soft reduces mid-scale sky blotches, then applies a night-sky curve. Balanced lifts the sky a little and can drop isolated noise dots. Strong flattens the sky further. Star cores are marked on the original picture before those dots are removed. The preview is a small copy, and the last preview stays until the next one is ready. A timelapse preview uses only the first frame. Timelapse export uses a lighter per-frame clean, sequential decode, and a pause if the phone is already warm. Export writes a new gallery file and leaves the original session files in place.
