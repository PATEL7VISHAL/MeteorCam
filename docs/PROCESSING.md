# How MeteorCam processes a night

This is the map of this project: what a frame becomes, where stacking and timelapse differ, and which files own each decision. It assumes you can read a backend service. It does not explain the Kotlin language or Android UI toolkit.

The phone app is a camera plus two consumers of the same RAW frames:

- a **stack**, one still image that is the mean of many aligned exposures
- a **timelapse**, a video where each exposure becomes one video frame

Both can run together. That is the normal session.

## The pieces

```text
app/                  screens only. Camera, Photos, Dark, Settings.
core/camera/          talks to the phone camera, writes the video file, copies pixels, fine-tunes a saved session
core/session/         the rules: settings, star alignment, the running mean, stacked DNG, fine-tune math, reports
```

`core/session` has no Android imports. The stacking math, dark matching, stacked DNG writing, fine-tune math, and “what is a dropped frame” live there. If you change how a meteor is kept, or how a dark is chosen, start in `core/session`. If you change how fast frames are pulled off the camera, or how the video is encoded, start in `core/camera`. After a session is saved, Photos can fine-tune the photo, stacked RAW, or timelapse. That path is `SkyFineTune.kt` and `core/camera/.../finetune/`.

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
    copy --> videoQ[Offer the same copy to the video queue]
    copy --> stackQ{Stack queue has room?}
    stackQ -->|No| skipStack[Leave that frame out of the stack. The video can still keep it.]
    stackQ -->|Yes| stack[CPU: subtract dark, align stars, add to the mean]
    videoQ --> video[Bin, GPU crisp grade, then encode one video frame]
    run --> stop[Duration, frame count, disk, or the user stops it]
    stop --> files[Write the mean, the preview JPEG, the video, and the report]
    files --> gallery[Copy JPEG and video to DCIM/MeteorCam]
```

A run does not wait for the stack to finish before asking the camera for the next frame. The camera keeps exposing. The RAW copy is offered to the video first, then to the stack queue. A small stack queue (default 3 frames) holds copies for stacking. If that queue is full, capture waits briefly for a free slot. If it is still full, the frame is left out of the stack and capture continues. The video keeps its own short queue, so a slow stack does not hold the meteor frame back. That is a performance drop, counted separately from a camera failure. On a full-size RAW the stack queue is shortened only when the requested length would not fit in the heap beside the stack, the dark, and the video buffers, while still leaving a free slice. A 12 MP frame, including 4096×3072, keeps the default 3 frames on a 512 MB heap. A shorter queue can drop a late stack frame. That is preferred to running out of memory and losing the rest of the stack and the video.

With **Keep every RAW** off, which is the normal mode, the RAW file is never written. The samples live in memory until the stack and the video have taken them, then they are released. The session folder’s `raw/` directory stays empty. Turn Keep every RAW on only when you want the DNG files afterwards. Those DNGs are also copied to `DCIM/MeteorCam/raw`, including when Astro is off. That mode can also refuse a long run when the disk budget cannot hold every DNG.

## What “one frame” is

The camera is asked for a manual exposure and ISO, locked when the run starts. The viewfinder’s automatic meter is not what gets saved.

Each delivered frame is a 16-bit RAW image at the largest standard sensor size the camera reports. A digital-zoom lens uses a centered crop of that RAW for the stack and the video. The crop stays on an even pixel so the colour filter does not change phase.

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

A covered dark sits near the sensor black level. If the master is brighter than that, the lens still saw light. A leak can also lift only part of the frame, so the high percentile and the rim are checked as well as the median. Subtracting a bad dark drives the sky negative and leaves only the brightest stars. That dark is kept in the library, but a later session does not subtract it, and the report says to capture the dark again with the lens covered.

When a dark is saved, the master is scored from 0 to 100. The score uses the sampled median, a high percentile, and whether the rim is brighter than the middle, so a light leak or light entering from the edge lowers it. The Dark tab shows that score as a dot: red for a bad dark, then orange, yellow, and green for a very good covered dark. The note also shows how many frames went into the master. A short dark is still scored; 32 frames are not required. Masters saved before this rating stay gray.

Dark frames themselves are averaged with alignment off. There are no stars to match.

### Star lock

Stars are local peaks on a 4×4 binned copy of the frame, after the dark is removed. Hot pixels marked on that dark are left out of detection, the same way they are left out of the mean. Each peak is then refined to a centroid on the full-resolution samples, because a 4-pixel grid rounds away the 1 or 2 pixel drift of a short exposure. A lone bright pixel with no lifted neighbour is dropped. A faint star that still lifts a neighbour is kept. Extended blobs are dropped so a cloud knot, a lamp, or a bright disk does not become a star. A spread of those peaks is kept, including fainter edge stars, so the sky turn can be measured across the frame.

The candidate floor is measured from the darker bins, so a bright side of the sky does not hide a faint star on the dark side. Each peak must also stand out from the bins around it. After the sky has moved, a point that stayed on the same sensor pixel is left out of the lock. Frames before the first lock may be stacked unaligned, so a run that never finds stars still has a picture. The first frame that has at least three of those peaks becomes the reference, placed at shift 0, and any earlier unaligned frames leave the mean. Each later frame is matched against that reference until the sky has moved by about a pixel. Each reference star can match only one current star. The matched pairs must also keep the distances between stars. A 0.5 s step is often a fraction of a pixel, and matching every frame against the previous one can drop that drift and draw a trail across a long session. Once the measured shift is large enough, the new peaks become the reference, as long as that frame still has a solid lock. The running total stays in fractions of a pixel; each frame is placed at the nearest whole pixel. Rounding every small step would throw the drift away.

That matters on a tripod. The sky both drifts and turns. A lock taken on the first frame and never updated eventually disagrees across the picture, and a long tail of real frames would be rejected. Updating the lock after a measured pixel of motion follows that drift without throwing away the short steps.

A match is accepted when at least four peaks agree on one shift within 2.5 pixels, or when only three peaks are present and all three agree. That shift must be within 600 pixels of the reference. The search looks near zero first (a small step), then out to 400 pixels (a bump or a longer gap). Star detection itself does not need a rotation model: each peak is a local centroid.

After the shift is known, the stack also measures the small turn since the last lock. Three spread stars are enough for that turn; a tight clump is not. If one faint frame locks the shift and misses the turn, the stack keeps the last measured turn rate so a long tripod run does not freeze the angle. The turn used for stacking is then measured again against the first lock, so a long 0.5 s run does not pile up small angle errors. The mean stays in the first frame's orientation. A shutter under 1 s still uses the fast whole-pixel shift while the total turn would move a corner star by less than about 1 pixel. A shutter of 1 s or longer places each later frame with a sub-pixel shift on the same Bayer colour, so a short stack does not trail from rounding. After the turn would move a corner star by about 1 pixel, every later frame is resampled with the current turn so edge stars stay points. A shift without that turn would stack the sky at the new angle and draw a trail. The resample stays on the same Bayer colour, so the colour filter is not mixed. A shutter under 1 s takes the nearest same-colour pixel, which keeps a 0.5 s run inside the frame interval; hundreds of frames average out the rounding. Runs of pixels that share one offset are added together, so this costs about the same as a plain shift. On those short shutters the turn used for placement is steadied over recent frames: a median rate and the median of the last nine measurements. A bump is followed within a few frames, and star matching still uses the raw measurement. A longer shutter blends the four same-colour neighbours, because a short stack cannot hide that jump. A meteor hold follows the predicted shift and the predicted turn.

A shutter shorter than 2 s, including 0.5 s, still subtracts the dark and still locks the stars. A shutter under 1 s usually stays on the fast whole-pixel shift. A shutter of 1 s or longer resamples each frame with its sub-pixel shift, and again with the sky turn once that turn would move a corner star. A 2 s shutter does not remove that turn: the phone is on an alt-az tripod, so a long stack still rotates even when one frame is too short to trail.

### Meteors, and what is left out

A meteor is a bright streak. It can dominate the peak list, so the frame no longer shares one shift with the stars. At 0.5 s the same meteor often covers several frames.

Those frames are still added to the mean for about 10 seconds, placed where the recent star motion says the sky should be:

| Shutter | Frames kept after the lock breaks |
| --- | --- |
| 0.5 s | 20 |
| 1 s | 10 |
| 0.25 s | 40 |
| shorter than 0.25 s | 60, the frame cap |

The star lock is not moved by those frames. The next clean frame can match the pre-meteor stars and the lock continues. The streak is in the mean. The stars are not dragged toward the streak.

If the unmatched run lasts longer than that 10 seconds (cloud, a covered lens, dawn), further frames are left out of the mean until a frame matches again. Leaving them in would smear the stars by the whole gap. Those frames are still sent to the timelapse. The session report counts only the ones actually left out of the stack. After the session, Photos shows how many times the star lock broke. That count comes from the alignment already done for the stack. It is not a second meteor detector.

This does not lower the quality of frames that match. They are aligned the same way as before. The 10 second hold is the only place a frame enters the mean without a fresh star match, and it follows the last measured star motion so the held frames do not smear the stars.

### The still you see

At the end of the run the mean is saved as `master_stack/stack.f32` (one 32-bit float per pixel). A colour JPEG preview is rendered from it with the stronger still grade on the CPU, then copied to `DCIM/MeteorCam`. The float file is the stack. The JPEG is a view of it. **Keep stacked RAW** is on by default, so that float file stays in the session. Turn it off to drop `stack.f32` after the preview is written. The gallery still gets the JPEG, and Photos can no longer save or fine-tune that session’s stacked RAW. Save stacked RAW writes a Bayer DNG. When the phone reports a daylight colour matrix, that matrix is stored in the file so an editor can turn the Bayer samples toward the JPEG colour. If the matrix is missing, the file keeps the identity matrix so Snapseed can still open it. White balance in the file stays neutral. A dark-subtracted stack can sit a little below zero from noise. Those samples are lifted by a black pedestal written into the file, so the DNG does not clip them to zero. The file also stores the same orientation as the preview. Before demosaic, isolated Bayer spikes are replaced with the same-colour neighbour median so a one-pixel leftover does not become a red or green dot. The spike limit grows with local brightness, and detected star areas are left alone. A star core has bright same-colour neighbours, so it is left alone. The colour step follows the smaller Bayer gradient, then compact star cores are tightened, so a star stays closer to a point. The night curve would otherwise lift the faint skirt of that point, so those wings are pulled back toward the sky before the grade. A nearby faint star keeps its own core. The still measures that local sky farther from the star, so a bright wing is not treated as sky and left as a glow. A compact star keeps that same size. The still pulls a bright skirt only when the star is still wide a few pixels out, so a bloomed lens glow comes back toward the sky and a sharp star is not made smaller. The live 0.5 s grade still leaves the brighter inner wing, so that path stays cheap. A clear dark pit beside the skirt is lifted back to that sky. Ordinary sky noise beside the star is left alone, so the lift does not paint a bright disk. The live video grade skips that lift so a 0.5 s run keeps up. After demosaic, the still turns camera RGB into linear sRGB with daylight white balance, the phone forward matrix, and the XYZ conversion. That pass runs once on the finished stack. The live 0.5 s grade skips it so the queue keeps up. A per-star colour measurement is not used: the stack already spends its time on alignment, and one matrix pass is enough to put the preview on a natural colour. The preview is graded at the sensor size so stars stay sharp. In empty sky the grade blurs red-minus-green and blue-minus-green, then rebuilds colour on the original brightness. Star colour stays sharp, with a light saturation so a later edit can still raise it. The stacked RAW stays linear. A one-pixel colour spike is treated as sky, because a star still stands up after the 3×3 blur. Noisy stacks take a wider sky-brightness blur, with stars kept out of that copy. A mild unsharp then lifts star cores and leaves the sky as it is. The sky stays a little blue, and part of the natural gradient is left in. The blue sky tint is applied on sky pixels, not on star wings. Optical and video stabilisation stay off, so the lens does not shift a star during the exposure. The mean is released after demosaic, and the colour planes are dropped before the bitmap is built, so that full-size grade can stay inside the heap. If it still does not fit, the mean is binned 2×2 and scaled back. The preview does not use the GPU path. The still stays the full sensor frame.

## Timelapse

The video is not the stack played back. Every queued RAW frame is offered to the video, including frames the stack refuses. Order is kept.

The live split is hybrid: stacking stays on the CPU, and the timelapse crisp grade runs on the GPU when the phone can open a GLES 3.1 compute context. If that context fails, the same crisp grade falls back to the CPU. The two paths share the RAW copy and then run at the same time, so a frame is kept up when the slower of the two finishes before the next exposure.

```mermaid
flowchart LR
    raw[RAW frame] --> stack[CPU stack thread]
    raw --> grade[Grade thread: bin on CPU, crisp grade on GPU]
    grade --> enc[Encode thread]
    enc --> mp4[H.264 file]
```

Two video threads, each with a short queue. Grading and encoding overlap. Capture offers the RAW copy to the video as soon as it is copied, and the stack takes its own reference. The grader cannot recycle the RAW copy while the stack is still reading it. If the video queue is full, that frame is left out of the clip and the stack can still take it. The camera continues. The report counts those misses. The first kept frame primes the colour estimate and is also encoded, so a meteor on that frame stays in the clip. Later frames are held on that first encoded sky level, so the clip does not creep brighter. Video chroma is the average of each 2×2 block, matching YUV 4:2:0. The file is tagged BT.709 limited range.

### Capture pace and playback

These are different clocks.

- **Capture pace** is how fast the camera is asked to shoot. **Max** (`timelapseFps = 0`) means “as fast as the shutter allows”, with no extra wait. 1, 2, or 4 means “try not to exceed that many frames in one second”. If the shutter is already longer than that period, the camera simply cannot go faster, and the report interval shows the shutter time.
- **Playback** is how the finished file is played. 24 means 24 captured frames are packed into one second of video. It does not change the exposures and it does not drop frames. A 30 minute run at 0.5 s is about 3600 frames, which at 24 playback is about 2.5 minutes of video. A short run that would last under 2 seconds at the chosen playback is packed at 10 frames a second, so a handful of exposures is still watchable.

While stacking is on, capture pace does not slow the camera in order to suit the video. Every frame helps the stack. Pacing is applied only for a timelapse that is not stacking.

### What the video frame looks like

Before encoding, each RAW frame is turned into an upright colour image:

1. One pixel per 2×2 Bayer group, so the video is about half the sensor width and height, then rotated upright for the file.
2. The master dark, if any, is removed, and the sensor black level is removed.
3. A short rolling average mixes this frame with the last few, to cut sky noise. At 1 s or shorter the window is 6 frames. At 2 s it is 4, at 4 s it is 3, otherwise 2. Stars barely move across that window. A pixel that jumps well above that average and its noise is left as the current frame, so a one-frame meteor stays bright and does not fade across the frames that follow. If the same pixel is still bright on the next frame, the average starts to follow it. A coarse grid of 8×8 cells also looks for long, thin brightenings, so a fainter streak is kept the same way. The session report lists the video frames where one was found.
4. The grader lifts the sky to a dark blue, flattens vignetting, and keeps star cores sharp. Noise and colour estimates are carried from frame to frame so the clip does not flicker. The stack preview uses the stronger still grade on the CPU, including the wide sky blur and the colour blur. A compact star cluster is left out of the sky background, so the light between those stars stays. Stars and their faint outer light are kept out of that wide blur so they leave no glow, and the contrast of the blurred sky is reduced to calm mottling. The faintest points are eased toward the sky, and small mottling in the blurred sky is reduced while larger structure is kept. Above the sky, the still's tone curve follows the stars in the frame, so a middle-ranked star stays below white and the brighter stars rise toward it. After that curve, the faint skirt of each clear star is pulled back toward the sky beside that star, so the star stays closer to the tight point already in the stack. Light shared by a cluster stays with the cluster. Each clear star keeps one warm or cool colour measured over its whole core, held under a limit. The colour balance is the median over many stars, which removes the cyan cast and colour fringes that single-pixel sampling left. Only the brightest compact stars then get a faint, close glow in their own tint, starting just outside the core; extended light and streaks get none. Star skirts are pulled toward the light measured beside each star, including the light between the stars of a cluster. The video keeps the background flatten, its own tone curve with a darker sky and a flatter grain, including the upper tail of the noise, and one sky blur, and leaves the extra wide and colour blurs to the still. Grid measure, noise, and star balance stay on the CPU. Flatten, the sky blur, and the tone curve run as GLES compute on the GPU. If the GPU path cannot start, the same crisp math runs on the CPU.

The stack and the video share one copy of each RAW frame and one master dark. Each path subtracts that dark while it reads the pixels. A separate subtracted copy is not built: it would add another full-size float frame for every queued exposure, and both paths still have to read every pixel. When stacking is on, the same dark is removed from the video. A timelapse with stacking off still uses a matching dark when one exists. The library file stays float. During capture the dark is held as 16-bit fixed point with 4 fraction bits, which is 1/16 of a count and below sensor noise. The stack mean stays float, because a long run needs that precision as the frame count grows.

The video grader reuses one set of working buffers for the whole run, including the GPU context and a three-slot pixel ring. At most one graded frame waits for the encoder, so no more than three are in use. Allocating those planes again for every 0.5 s frame filled the heap, and then both the stack and the video lost frames. The GPU path writes flattened colour back into those same RGB planes, so it does not keep a second copy. Finished RAW copies are reused the same way, and only one spare copy is kept. The stack count is one unsigned short per pixel. The hot-pixel mask is packed to one bit per pixel and measured from the dark without a second full-size scratch frame. The queue length is shortened when the stack, the dark, the spare RAW, and the video buffers would not leave that free slice. After the last frame, the GPU context, the video encoder, the video buffers, the master dark, and the stack’s working counts are released before the preview is graded. The preview workspace does not keep a pixel ring.

The first RAW after the sensor leaves the viewfinder is a settle frame. It is left out of the stack and the video. The next frame primes the noise and colour estimates and is also written to the video. Later frames are encoded.

The phone benchmark times a short synthetic session on a noisy night sky with a packed dark. Star find, stack, grade, and encode run on separate threads at the same time, as in a live capture, so the slowest stage sets the time per frame. Each path gets its own runs, in swapped order. The timed frames include the sky-turn placement used under 1 s. The per-frame resample used from 1 s up is timed separately and used for the pace warning. The benchmark runs on startup when no current measurement exists, and it is meant to finish in about 20 seconds. The result is the shortest shutter that can keep the full path, and the shortest shutter that can keep the light path. Safe compute is on by default. At capture start, a shutter shorter than the full-path floor freezes the light route for that run. Its star finder ranks peaks by how far they rise above the nearby sky and measures a short centroid only for the strongest few in each part of the frame. Below 0.4 s the sky turn is skipped as well. Safe compute off keeps the full path even if frames miss the queue. An older stored benchmark is measured again on the next launch.

The encoder is H.264. A failure to encode leaves the file unfinished and does not stop the capture. The file is written under the session, then copied to `DCIM/MeteorCam`. If a file of that name already exists, the gallery copy gets a ` (1)` suffix.

## What is stored

App-private files, under the app’s external directory `MeteorCam/`:

```text
settings.json                          the controls, written in full
Sessions/Session_YYYY_MM_DD_NNN/
  session.json                         plan, counts, notes
  metadata/frames.json                 one record per capture, including sensor time
  metadata/benchmark.txt               the human report
  master_stack/stack.f32               the mean, kept when Keep stacked RAW is on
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
DCIM/MeteorCam/raw/Session_YYYY_MM_DD_NNN_original_0001.dng
DCIM/MeteorCam/raw/Session_YYYY_MM_DD_NNN.dng
DCIM/MeteorCam/raw/Dark_YYYY_MM_DD_NNN.dng
```

After a session is saved, Photos can fine-tune the photo, the stacked RAW, or the timelapse. Soft reduces mid-scale sky blotches, then applies a night-sky curve that darkens the background and restores compact star cores so they stay sharp. Faint stars that still lift their neighbours are kept through that curve, and each kept star also keeps a soft fade around its core, sized from the star itself. Balanced lifts the sky a little, flattens more grain, and can drop isolated noise dots and faint stars. Strong flattens the sky further and drops more of those small dots. Star cores are marked on the original picture before those dots are removed, so a marked star is left in place. The preview is a small copy. A timelapse preview uses only the first frame. Timelapse export uses a lighter per-frame clean than a still: Soft is a short structure pass and the night-sky curve, and Balanced and Strong flatten more sky while leaving bright stars sharp. Frames are decoded in order, the next frame is read while the current frame is cleaned, and the previous cleaned frame is encoded at the same time. The Fine-tune dialog shows about how long a timelapse export will take, then elapsed time and a remaining time that updates once a second. Export pauses briefly if the phone is already warm. Export writes a new gallery file and leaves the original session files in place. A second export of the same strength replaces that tuned copy. The stacked RAW is the float mean written as a Bayer DNG. Save stacked RAW writes only that DNG. The file includes AsShotNeutral so editors such as Snapseed can open it. A dark-subtracted stack uses black level 0, because the master dark is already removed. Fine-tune of that RAW stays linear, then a JPEG preview is saved beside the tuned DNG.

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
| Keep stacked RAW | on |
| Keep every RAW | off |
| Run length | 8 frames, until you pick a longer one |

The values live as the defaults of `UserSettings` in `core/session/src/main/kotlin/com/meteorcam/session/model/Models.kt`.

## Where to change a behaviour

| You want to change | Look at |
| --- | --- |
| How long a meteor is kept, or how a shift or sky turn is accepted | `core/session/.../stack/StackMath.kt` (`RunningStack`, `translation`, `rotationStep`, `unalignedKeepFrames`, `applyFieldRotation`) |
| Which dark is selected | `selectDark` / `resolveDark` in the same file |
| Sky colour, noise smoothing, the look of the JPEG and the video | `core/session/.../stack/AstroToner.kt` (`astroGrade`, `TemporalMean`) and `StarLook.kt` (tone curves, star colour, star glow) |
| Fine-tune of a saved photo, stacked RAW, or timelapse | `core/session/.../stack/SkyFineTune.kt`, and `core/camera/.../finetune/` |
| GPU crisp grade for the timelapse, and the CPU fallback | `core/camera/.../stack/GpuCrispGrade.kt`, called from `binnedFramePixels` |
| How many frames the queue holds, and the text of the report | `CameraEngine.kt` in `core/camera`, and `processBufferFrames` on `UserSettings` |
| Video queues, and when a frame is missing from the file only | `core/camera/.../stack/TimelapsePipeline.kt` |
| Phone benchmark used by the shutter warning | `core/camera/.../benchmark/PhoneProbe.kt` |
| H.264 encoding | `TimelapseEncoder.kt` |
| Capture pace versus shutter | `timelapseGapMs` in `core/session/.../analysis/Analysis.kt` |
| First-launch controls | `UserSettings` in `Models.kt` |
| Tests that do not need a phone | `core/session/src/test` |

`meteors/candidates/` in a session folder is reserved. Nothing writes meteor detections there yet. A meteor is kept by being inside the frames. The streak check in the video average only notes possible streaks in the session report. The moving count on Photos is the number of star-lock breaks already measured while stacking.

## Libraries

The app’s own source is GNU GPL v3 only. See the repository `LICENSE` and `NOTICE`.

It is built against AndroidX, Jetpack Compose, Kotlin coroutines, and kotlinx.serialization. Those are shipped under the Apache License 2.0 and stay under that license. This repository does not vendor their source. Google Camera, GCam ports, and Siril are credited in the README as the reason the app exists. None of their code is included.
