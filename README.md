# ZipStreamX

**Download what's inside an archive — not the archive.**

[![Download APK](https://img.shields.io/badge/Download-APK-blue?style=for-the-badge&logo=android)](https://github.com/Baldfrog231/ZipStreamX/raw/main/ZipStreamX-debug.apk)
**→ [Direct APK Download](https://github.com/Baldfrog231/ZipStreamX/raw/main/ZipStreamX-debug.apk)** (18 MB)

Paste a link to a ZIP, 7z or RAR file. ZipStreamX reads only the archive's index over the
network, then downloads and unpacks each file straight into
`Download/ZipStream/<name>/`. The archive itself never touches your storage.

## Features
- Streaming extraction of **ZIP / ZIP64**, **7z** and **RAR** over HTTP Range requests
- **Multi-part archives**: paste several links at once (one per line or
  space-separated, mirrors on different hosts welcome) — `*.part1.rar`,
  `*.zip.001`, `*.z01` + `*.zip` and `*.rar` + `*.r00` sets are detected and
  queued as one archive, parts are read as a single concatenated stream
- **Native LZMA decoding for 7z** (liblzma via JNI: LZMA1/LZMA2 + BCJ + Delta),
  with the pure-Java decoder as automatic fallback — extraction is no longer
  bottlenecked at ~2 MiB/s by Java LZMA
- Parallel block prefetching with a disk cache; sparse header seeks fetch small
  segments so multi-GB archives start extracting almost immediately, and a
  reading-progress card shows the header/probe scan before extraction begins
- Browser downloads ask first: a confirmation dialog (file, source, size —
  long names truncated) with **Download** / **Return**; Return refuses the
  download and stays on the current page
- Built-in browser with a **basic ad blocker**, a stronger **pop-under redirect
  blocker** (settled-page cross-host redirects are refused), and a **‹ back
  button** that returns to the exact page *and scroll point* you left
- Download queue with live speed/size/ETA, configurable simultaneous downloads,
  cancel and retry; finished cards can be removed from the list, or removed
  **together with their downloaded files**
- "Let me choose which files to download" (lists archive contents first)
- Filters: only files containing `.rpf, dlc, …`, custom HTTP headers
- Wi-Fi only, free-space check, skip already-downloaded files, avoid rate limits
- Background-safe downloading: wake/Wi-Fi locks while workers run, plus a
  one-tap battery-optimization exemption in Settings
- Material 3 UI with light/dark/system appearance

## How it works
1. A `Range: bytes=0-0` request probes the size; blocks are fetched lazily and
   cached in a sparse file (4 MiB blocks for sequential reads, 1 MiB segments
   for sparse header seeks).
2. ZIP is read through the central directory; 7z through its encoded header
   (folders then decoded natively with liblzma); RAR headers are scanned by
   seeking over packed data.
3. Each entry is inflated and written to MediaStore under `Download/ZipStream/`.

## Requirements
- Android 10+ (API 29)
- Servers that support HTTP `Range` requests

## Build
```bash
./gradlew assembleDebug
```
or open the project in Android Studio.

## License
MIT — see [LICENSE](LICENSE).
