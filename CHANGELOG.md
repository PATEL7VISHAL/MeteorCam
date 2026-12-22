# Changelog

## 0.0.42-beta

- The still preview uses a spike limit that grows with local brightness, so dark sky stays cleaned and brighter sky is less likely to lose real detail.
- Detected star areas are left out of that spike cleanup.
- Empty-sky colour is smoothed from red-minus-green and blue-minus-green, while star colour stays sharp.
- During capture the master dark is held as 16-bit fixed point. The library file stays float. On a full Pixel 6a RAW this keeps about 24 MB less RAM.
