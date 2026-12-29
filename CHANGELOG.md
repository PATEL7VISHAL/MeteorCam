# Changelog

## 0.0.50-beta

- A short-shutter stack places each frame once in the first frame's orientation, so edge stars stay sharp on longer runs. The measured sky turn is steadied across recent frames.
- The resample for shutters of 1 s and longer, the video colour conversion, and the live star-wing pass run faster with the same result.
- Fainter streaks found by their shape are kept in their video frame, and the session report lists those frames.
- The video queue holds at most three frames, so a reused buffer is never overwritten while it is being encoded.
- The light path measures only the strongest star candidates, and the per-frame pixel loops for stacking and video run faster.
- The phone benchmark times overlapping stages together on a realistic noisy sky. Saved results are measured again.
- The video takes each RAW frame as soon as it is copied. A full stack queue no longer drops that frame from the timelapse. A sudden bright meteor is kept in its own frame instead of being averaged into the neighbours.
- The live grade reuses the star-wing buffers, star detection reuses its bin arrays, and the saved phone timing is used only for the same lens and RAW size.
- A 0.5 s stack rotates the mean when the sky turns, then stays on the fast shift, so fewer frames miss the queue.
- Safe compute is on by default. A shutter shorter than the phone can fully process uses a lighter path chosen once at capture start. The heap keeps a free slice instead of filling to the ceiling.
- The phone benchmark times a short synthetic session on startup and records the full-path and light-path shutter floors.
- Star wings are pulled toward the local sky, so a brighter patch no longer leaves a small dark ring around the star.
- The light path keeps a short star centroid, so a 0.5 s lock is less likely to break. The live queue stays at 3 frames when that still leaves the heap slice free. A dark noise pixel beside a star is lifted back to the local sky.
- The still preview fills only a clear dark pit beside a star, and it measures the local sky farther out, so a bright wing is not left as a glow. Star colour is taken through the phone daylight matrix and a lighter saturation, and the stacked RAW stays linear for a later edit.
- The still leaves a compact star at the same size, and pulls only a wider bright skirt, so a bloomed lens glow comes back toward the sky without shrinking a sharp star.
- The live queue stays at 3 frames on a 12 MP RAW, including 4096×3072, when that still leaves the heap slice free. The earlier extra reservation counted that slice twice.
- Photos can fine-tune a saved photo, stacked RAW, or timelapse at Soft, Balanced, or Strong. Soft clears cloud-like sky blotches and keeps compact stars sharp. Balanced lifts the sky a little and clears more grain. Strong makes the smoothest sky and drops small noise dots.
- Timelapse fine-tune uses a lighter per-frame clean, sequential decode, and a pause when the phone is already warm, so a long clip finishes in less time.
- Fine-tune of a timelapse shows an estimate before export, then elapsed time and a remaining time that updates once a second.
- A finished stack can be saved as RAW to the gallery raw folder. Save stacked RAW writes only the DNG.
- Stacked and dark DNG files include the white-balance tag Snapseed needs to open them. A dark-subtracted stack is written with black level 0, because the dark is already removed.
- Options can keep or drop the stacked RAW after capture. Off keeps only the preview JPEG, and Save stacked RAW stays off for that session.
- Star lock on a short exposure uses a quieter sky floor and can hold on three agreeing stars, so a faint 0.5 s frame is less likely to trail.
- A 0.5 s stack resamples the sky turn only when that turn would move a corner star, so most frames stay on the fast shift and fewer frames miss the queue.
- The still preview uses a spike limit that grows with local brightness, so dark sky stays cleaned and brighter sky is less likely to lose real detail.
- Detected star areas are left out of that spike cleanup.
- Empty-sky colour is smoothed from red-minus-green and blue-minus-green, while star colour stays sharp.
- During capture the master dark is held as 16-bit fixed point. The library file stays float. On a full Pixel 6a RAW this keeps about 24 MB less RAM.
- A long stack follows the sky turn on every frame after the first pixel of corner motion, so edge stars stay points. A shutter under 1 s uses the nearest same-colour sample so a 0.5 s run keeps up.
- The still pulls star wings back toward the sky, sharpens star cores, and blurs blotchy sky grain. Optical and video stabilisation stay off. The still stays the full sensor frame.
- A short timelapse plays at 10 frames a second, holds later frames on the first sky level, and writes BT.709 limited-range video.
- Star lock waits for the first frame with enough stars, skips hot pixels and lone bright dots, and matches each reference star only once. A dark with a light leak or a bright rim is not subtracted. Fine-tune marks stars before it removes noise dots.
- Star detection uses the darker sky as the candidate floor, then keeps a peak only when it stands out from the bins around it. A stuck pixel is dropped after the sky has moved. Star pairs must keep their distances. A meteor hold lasts about 10 seconds. The dark score shows the frame count. Stacked RAW carries the camera colour matrix when the phone provides one.
- The screen stays on for Camera and capture. Photos, Dark, and Settings can sleep. Capture counters update on their own, and run length sits behind More. Photos uses one 5-second clock. Fine-tune keeps the last preview until the next one is ready. Reports show a short summary above the full text. Longer notes sit behind an info mark.
- Architecture notes and the process map now match the current stacking, fine-tune, stacked RAW, and GPL-3.0-only license.
