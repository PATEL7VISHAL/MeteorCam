# How MeteorCam processes a night

This is the map of this project: what a frame becomes, where stacking and timelapse differ, and which files own each decision. It assumes you can read a backend service. It does not explain the Kotlin language or Android UI toolkit.

The phone app is a camera plus two consumers of the same RAW frames:

- a **stack**, one still image that is the mean of many aligned exposures
- a **timelapse**, a video where each exposure becomes one video frame

Both can run together. That is the normal session.

## The pieces

```text
app/                  screens only. Camera, Photos, Dark, Settings.
core/camera/          talks to the phone camera, writes the video file, copies pixels
core/session/         the rules: settings, star alignment, the running mean, reports
```

`core/session` has no Android imports. The stacking math, dark matching, and “what is a dropped frame” live there. If you change how a meteor is kept, or how a dark is chosen, start in `core/session`. If you change how fast frames are pulled off the camera, or how the video is encoded, start in `core/camera`.

`ARCHITECTURE.md` is an earlier note about modules. Where it disagrees with this file, follow this file.

## One session, end to end

```mermaid
flowchart TD
    shutter[Shutter pressed] --> plan[Build a plan from the current settings]
    plan --> dark{Stacking on and a matching dark exists?}
    dark -->|No, and the user has not agreed to continue| ask[Ask before the run]
    dark -->|Yes, or stacking is off| run[Repeating RAW capture]
    ask --> run
    run --> copy[Copy the RAW samples out of the camera buffer]
    copy --> queue{Processing queue has room?}
    queue -->|No| drop[That frame is left out of the stack and the video. Capture continues.]
    queue -->|Yes| both[Same samples go to the video path and the stack]
    both --> video[Grade, then encode one video frame]
    both --> stack[Subtract dark, align stars, add to the mean]
    run --> stop[Duration, frame count, disk, or the user stops it]
    stop --> files[Write the mean, the preview JPEG, the video, and the report]
    files --> gallery[Copy JPEG and video to DCIM/MeteorCam]
```

A run does not wait for the stack to finish before asking the camera for the next frame. The camera keeps exposing. A small queue (default 3 frames) holds copies for processing. If that queue is full, the new frame is not processed and capture continues. That is a performance drop, counted separately from a camera failure.

With **Keep every RAW** off, which is the normal mode, the RAW file is never written. The samples live in memory until the stack and the video have taken them, then they are released. The session folder’s `raw/` directory stays empty. Turn Keep every RAW on only when you want the DNG files afterwards. That mode can also refuse a long run when the disk budget cannot hold every DNG.

## What “one frame” is

The camera is asked for a manual exposure and ISO, locked when the run starts. The viewfinder’s automatic meter is not what gets saved.

Each delivered frame is a 16-bit RAW image at the largest standard sensor size (on the Pixel 6a sessions so far, 4032×3016). A digital-zoom lens uses a centered crop of that RAW for the stack and the video. The crop stays on an even pixel so the colour filter does not change phase.

The phone’s clock interval between frames is about the shutter time when capture pace is Max. A 0.5 s shutter produces about two frames a second. A 1 s shutter produces about one.

## Stacking

The stack is a running mean of calibrated samples. It does not keep every frame in memory. Each accepted frame updates the mean in place (Welford’s update), so a 30 minute run does not grow a second full-size buffer.

```mermaid
flowchart TD
    raw[RAW samples] --> hot[Skip hot pixels marked on the dark]
    hot --> sub[Subtract the master dark, in sensor coordinates]
    sub --> stars[Find star peaks]
    stars --> lock{Do they share one shift with the last good frame?}
    lock -->|Yes| place[Shift this frame onto the mean and remember the new star positions]
    lock -->|No, and the gap is still short| hold[Add it at the predicted sky shift. Do not move the star lock.]
    lock -->|No, and the gap is already too long| skip[Leave it out of the mean. It is still offered to the video.]
```

### Dark subtraction

A master dark is the mean of frames taken with the lens covered, at the same lens, size, ISO, and exposure. It is subtracted **before** the frame is shifted. Hot pixels (sites that stand out from their same-colour neighbours on the dark) are left out of the mean, because a shifted hot pixel would draw a streak.

A dark is used only when it matches:

- same lens key and output size
- ISO within 1 (this sensor has returned 399 for a request of 400)
- exposure within 1 percent, or 0.1 ms when that is larger

The dark is not scaled to a different exposure. A scaled dark would also scale the bias, and bias does not follow exposure. If nothing matches, the stack is still built, without dark subtraction, and the report says so. A 2× crop lens can fall back to the full-frame dark of its base lens, cropped to the same center.

Dark frames themselves are averaged with alignment off. There are no stars to match.

### Star lock

Stars are local peaks on a 4×4 binned copy of the frame, after the dark is removed. Each peak is then refined to a centroid on the full-resolution samples, because a 4-pixel grid rounds away the 1 or 2 pixel drift of a short exposure. Extended blobs are dropped so a cloud knot does not become a star. The brightest 30 remaining peaks are kept.

The first frame that has at least four of those peaks becomes the reference, placed at shift 0. Each later frame is matched against the **last frame that matched**, not against the first frame of the night. The shift found is only the motion since that frame. It is added to the shift already applied, and the new peaks become the reference. The running total stays in fractions of a pixel; each frame is placed at the nearest whole pixel. Rounding every small step would throw the drift away.

That matters on a tripod. The sky rotates. A lock taken on the first frame and never updated eventually disagrees across the picture, and a long tail of real frames would be rejected. Updating the lock each time a frame matches follows that rotation in small steps.

A match is accepted when at least four peaks agree on one shift within 2.5 pixels, and that shift is within 600 pixels of the reference. The search looks near zero first (a small step), then out to 400 pixels (a bump or a longer gap). On a phone lens this frame-to-frame shift is enough to follow the sky. A full rotation solve is not used.

### Meteors, and what is left out

A meteor is a bright streak. It can dominate the peak list, so the frame no longer shares one shift with the stars. At 0.5 s the same meteor often covers several frames.

Those frames are still added to the mean for about 15 seconds, placed where the recent star motion says the sky should be:

| Shutter | Frames kept after the lock breaks |
| --- | --- |
| 0.5 s | 30 |
| 1 s | 15 |
| 0.25 s or shorter | 60, which is still about 15 s |

The star lock is not moved by those frames. The next clean frame can match the pre-meteor stars and the lock continues. The streak is in the mean. The stars are not dragged toward the streak.

If the unmatched run lasts longer than that 15 seconds (cloud, a covered lens, dawn), further frames are left out of the mean until a frame matches again. Leaving them in would smear the stars by the whole gap. Those frames are still sent to the timelapse. The session report counts only the ones actually left out of the stack.

This does not lower the quality of frames that match. They are aligned the same way as before. The 15 second hold is the only place a frame enters the mean without a fresh star match, and it follows the last measured star motion so the held frames do not smear the stars.

### The still you see

At the end of the run the mean is saved as `master_stack/stack.f32` (one 32-bit float per pixel). A colour JPEG preview is rendered from it with the same grader used for the video, then copied to `DCIM/MeteorCam`. The float file is the stack. The JPEG is a view of it.

## Timelapse

The video is not the stack played back. Every queued RAW frame is offered to the video, including frames the stack refuses. Order is kept.

```mermaid
flowchart LR
    raw[RAW frame] --> grade[Grade thread]
    grade --> enc[Encode thread]
    enc --> mp4[H.264 file]
```

Two threads, each with a short queue. Grading and encoding overlap. If the grade queue cannot take a frame within 100 ms, that frame is missing from the video only. The stack and the camera continue. The report counts those misses. On the half-hour runs checked so far, that count was zero.

### Capture pace and playback

These are different clocks.

- **Capture pace** is how fast the camera is asked to shoot. **Max** (`timelapseFps = 0`) means “as fast as the shutter allows”, with no extra wait. 1, 2, or 4 means “try not to exceed that many frames in one second”. If the shutter is already longer than that period, the camera simply cannot go faster, and the report interval shows the shutter time.
- **Playback** is how the finished file is played. 24 means 24 captured frames are packed into one second of video. It does not change the exposures and it does not drop frames. A 30 minute run at 0.5 s is about 3600 frames, which at 24 playback is about 2.5 minutes of video.

While stacking is on, capture pace does not slow the camera in order to suit the video. Every frame helps the stack. Pacing is applied only for a timelapse that is not stacking.

### What the video frame looks like

Before encoding, each RAW frame is turned into an upright colour image:

1. One pixel per 2×2 Bayer group, so the video is about half the sensor width and height.
2. The master dark, if any, is removed, and the sensor black level is removed.
3. A short rolling average mixes this frame with the last few, to cut noise. At 1 s or shorter the window is 6 frames. At 2 s it is 4, at 4 s it is 3, otherwise 2. Stars barely move across that window. A meteor that exists in only one exposure is dimmer in the video than in the stack, because the video is averaging neighbours and the stack is not.
4. The grader lifts the sky to a dark blue, flattens vignetting, and keeps star cores sharp. Noise and colour estimates are carried from frame to frame so the clip does not flicker.
5. The first frame is graded and then discarded. It only primes those estimates. It is not in the file.

The encoder is H.264. A failure to encode leaves the file unfinished and does not stop the capture. The file is written under the session, then copied to `DCIM/MeteorCam`. If a file of that name already exists, the gallery copy gets a ` (1)` suffix.

## What is stored

App-private files, under the app’s external directory `MeteorCam/`:

```text
settings.json                          the controls, written in full
Sessions/Session_YYYY_MM_DD_NNN/
  session.json                         plan, counts, notes
  metadata/frames.json                 one record per capture, including sensor time
  metadata/benchmark.txt               the human report
  master_stack/stack.f32               the mean
  master_stack/stack.json              width, frames integrated, skips
  master_stack/preview.jpg
DarkLibrary/Dark_YYYY_MM_DD_NNN/
  master.f32
  dark.json
```

Shared storage, visible in the phone gallery:

```text
DCIM/MeteorCam/Session_YYYY_MM_DD_NNN.jpg
DCIM/MeteorCam/Session_YYYY_MM_DD_NNN.mp4
```

`frames.json` is the place to decide whether the camera skipped an exposure. Compare sensor timestamps and camera frame numbers. A doubled gap on the first interval alone has shown up at startup and is not a run of lost frames. “Left out of the stack” in the report is the star-match count, not a camera drop.

A session left marked `RUNNING` becomes `INTERRUPTED` on the next launch. Finished DNGs are not deleted. Incomplete temporary files are removed and named in the notes.

## Defaults on a first launch

Used only when `settings.json` is absent. If that file already exists, the phone keeps what was saved. Installing a new build does not reset it.

| Control | First launch |
| --- | --- |
| Shutter | 0.5 s |
| ISO | 400 |
| Focus | infinity, manual (`0` diopters, autofocus off) |
| Stacking | on |
| Timelapse | on |
| Capture pace | Max |
| Playback | 24 |
| Shutter sound | on |
| Keep every RAW | off |
| Run length | 8 frames, until you pick a longer one |

The values live as the defaults of `UserSettings` in `core/session/src/main/kotlin/com/meteorcam/session/model/Models.kt`.

## Where to change a behaviour

| You want to change | Look at |
| --- | --- |
| How long a meteor is kept, or how a shift is accepted | `core/session/.../stack/StackMath.kt` (`RunningStack`, `translation`, `unalignedKeepFrames`) |
| Which dark is selected | `selectDark` / `resolveDark` in the same file |
| Sky colour, noise smoothing, the look of the JPEG and the video | `core/session/.../stack/AstroToner.kt` (`astroGrade`, `TemporalMean`) |
| How many frames the queue holds, and the text of the report | `CameraEngine.kt` in `core/camera`, and `processBufferFrames` on `UserSettings` |
| Video queues, and when a frame is missing from the file only | `core/camera/.../stack/TimelapsePipeline.kt` |
| H.264 encoding | `TimelapseEncoder.kt` |
| Capture pace versus shutter | `timelapseGapMs` in `core/session/.../analysis/Analysis.kt` |
| First-launch controls | `UserSettings` in `Models.kt` |
| Tests that do not need a phone | `core/session/src/test` |

`meteors/candidates/` in a session folder is reserved. Nothing writes meteor detections there yet. A meteor is kept by being inside the frames, not by a separate detector.

## Libraries

The app’s own source is MIT. See the repository `LICENSE`.

It is built against AndroidX, Jetpack Compose, Kotlin coroutines, and kotlinx.serialization. Those are shipped under the Apache License 2.0 and stay under that license. This repository does not vendor their source. Google Camera, GCam ports, and Siril are credited in the README as the reason the app exists. None of their code is included.
