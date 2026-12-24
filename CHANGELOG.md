# Changelog

## 0.0.42-beta

- Star lock on a short exposure uses a quieter sky floor and can hold on three agreeing stars, so a faint 0.5 s frame is less likely to trail.
- A 0.5 s stack resamples the sky turn only when that turn would move a corner star, so most frames stay on the fast shift and fewer frames miss the queue.
- The still preview uses a spike limit that grows with local brightness, so dark sky stays cleaned and brighter sky is less likely to lose real detail.
- Detected star areas are left out of that spike cleanup.
- Empty-sky colour is smoothed from red-minus-green and blue-minus-green, while star colour stays sharp.
- During capture the master dark is held as 16-bit fixed point. The library file stays float. On a full Pixel 6a RAW this keeps about 24 MB less RAM.
