# ZipStreamX

**Download what's inside an archive — not the archive.**

[![Download APK](https://img.shields.io/badge/Download-APK-blue?style=for-the-badge&logo=android)](https://github.com/Baldfrog231/ZipStreamX/raw/main/ZipStreamX-debug.apk)
**→ [Direct APK Download](https://github.com/Baldfrog231/ZipStreamX/raw/main/ZipStreamX-debug.apk)** (18 MB)

Paste a link to a ZIP or 7z file. ZipStreamX reads only the archive's index over the
network, then downloads and unpacks each file straight into
`Download/ZipStream/<name>/`. The archive itself never touches your storage.

## Features
- Streaming extraction of **ZIP / ZIP64** and **7z** (LZMA, LZMA2, BZip2, Deflate…)
- **RAR is not supported** — the engine only reads ZIP and 7z archives
- HTTP Range-based random access with parallel block prefetching and a disk cache
- Download queue with configurable simultaneous downloads, cancel and retry
- Built-in browser with a **basic ad blocker** and a **‹ back button** so redirects
  can't trap you away from the real download link
- "Let me choose which files to download" (ZIP archives: lists contents first)
- Filters: only files containing `.rpf, dlc, …`, custom HTTP headers
- Wi-Fi only, free-space check, skip already-downloaded files, avoid rate limits
- Material 3 UI with light/dark/system appearance

## How it works
1. A `Range: bytes=0-0` request probes the size; blocks are fetched lazily and
   cached in a sparse file.
2. ZIP is read through the central directory; 7z through its encoded header.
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