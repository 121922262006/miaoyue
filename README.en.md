# MiaoYue (喵阅)

[简体中文](README.md) | **English**

[![CI](https://github.com/121922262006/miaoyue/actions/workflows/gate.yml/badge.svg?branch=public)](https://github.com/121922262006/miaoyue/actions/workflows/gate.yml)
[![Release](https://img.shields.io/github/v/release/121922262006/miaoyue)](https://github.com/121922262006/miaoyue/releases)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue)](LICENSE)
![MinSdk](https://img.shields.io/badge/minSdk-24-green)

**MiaoYue** — a local-first Android manga reader. Import your own ZIP/CBZ/RAR/PDF/folder collections and read them your way: Japanese OCR translation, an organized shelf, offline enhancement, and bring-your-own sources. No built-in sources, no accounts, no telemetry.

**What it does not do**: it does not bundle or distribute any content sources or extensions — online sources and Mihon extensions are imported by you. MiaoYue is about "I already have the content, now what?" It also does not read other apps' private caches or download folders — import only accepts files or folders you choose yourself.

| Shelf | Reader | Reader toolbar | Settings |
|---|---|---|---|
| ![Shelf](docs/screenshots/shelf.jpg) | ![Reader](docs/screenshots/reader.jpg) | ![Reader toolbar](docs/screenshots/reader_toolbar.jpg) | ![Settings](docs/screenshots/settings.jpg) |

---

## Download & install

**Most phones — tap this** (Android 7.0+, arm64, ~27 MB):

[![Download arm64 APK](https://img.shields.io/badge/Download-Android%20arm64%20APK-2ea44f?style=for-the-badge)](https://github.com/121922262006/miaoyue/releases/latest/download/app-arm64-v8a-release.apk)

For Android emulators on PC (MuMu, etc.) use the [x86_64 APK](https://github.com/121922262006/miaoyue/releases/latest/download/app-x86_64-release.apk) (~28 MB). Both links always point to the latest release.

- Pick a version / browse history: [Releases](https://github.com/121922262006/miaoyue/releases) (per-version changes: [CHANGELOG.md](CHANGELOG.md))
- Requires **Android 7.0+** (minSdk 24); no Google services needed
- No extra downloads are required unless you want local translation or colorization — both are fetched on demand inside the app (see [Models](#models))

Quick start guide: [`docs/使用指南.en.md`](docs/使用指南.en.md) (also available in [Chinese](docs/使用指南.md)).

Bugs / feature requests: [Issues](https://github.com/121922262006/miaoyue/issues); general chat / show your shelf: [Discussions](https://github.com/121922262006/miaoyue/discussions).

> ⚠️ **Slow downloads in mainland China**: GitHub Releases can be very slow there. Try in order:
> 1. Switch networks (mobile data is often much faster than Wi-Fi)
> 2. Use the mirror (replace `github.com` with `ghfast.top`; still points to the latest release):
>    - arm64: <https://ghfast.top/https://github.com/121922262006/miaoyue/releases/latest/download/app-arm64-v8a-release.apk>
>    - x86_64: <https://ghfast.top/https://github.com/121922262006/miaoyue/releases/latest/download/app-x86_64-release.apk>
> 3. Otherwise use a GitHub-accelerating download tool

---

## Features

### Reading

- **Containers**: ZIP / CBZ / RAR / CBR / PDF / plain folders
- **Images**: jpg / jpeg / png / webp (including animated) / bmp / gif / avif / heic / jfif
- **Three reading modes**: paged (LTR / RTL), continuous scroll, vertical webtoon
- **Fit**: fit width / fit page / crop margins
- **Other**: pinch zoom, in-page bookmarks, volume-key paging, independent brightness and status-bar control
- **Offline pre-enhancement**: upscale / sharpen in the background while charging; reading then uses the enhanced pages directly

### Shelf

- Grid / waterfall, collection groups, pinning, 6 sort orders
- **Private library**: PIN lock (PBKDF2-HMAC-SHA1, 120,000 rounds). Hidden from shelf, search and stats while locked; re-locks automatically when the app goes to background
- Cache management, duplicate detection, reading stats

### Translation (main focus)

- **OCR**: on-device ML Kit Japanese recognition
- **Four-level fallback**: local llama.cpp (Qwen2.5 GGUF) → your OpenAI-compatible endpoint → Caiyun → Google
- Glossary, cross-page context, vertical typesetting (`CjkWrap`)
- Per-page translations are written to `manifest.json` (per-bubble `{l,t,r,b,ja,zh}` + `schemaVersion` + atomic writes); export to a PC for refinement and re-import (batch script: [`tools/manifest_refine.py`](tools/manifest_refine.py) / [`docs/译文精修工具.md`](docs/译文精修工具.md))

### Colorization

- **On-device ONNX**: experimental, off by default — see [Known limitations](#known-limitations)
- **PC server**: diffusion model running on a PC on your LAN, best quality (server script and setup guide: [`docs/云端上色自建指南.md`](docs/云端上色自建指南.md))
- **Book QC**: pages failing the paper-white / shadow / margin checks are not saved; reading falls back to the original

### Other

- Online sources: bring your own rules (CSS / JSONPath / JS), no presets; legado-style flat or nested JSON — format in [`docs/书源格式.md`](docs/书源格式.md)
- **Mihon extensions (experimental)**: import Mihon/Tachiyomi extension APKs — see [`docs/Mihon扩展.md`](docs/Mihon扩展.md)
- RSS subscriptions
- WebDAV cross-device progress sync
- Full library backup / restore (JSON)

---

## Build (short version)

Requirements: JDK 17, Android SDK (compileSdk / targetSdk 34, minSdk 24), NDK 26.3.11579264, CMake 3.22.1.

```bash
./scripts/fetch_llama.sh        # required: vendored llama.cpp (~100 MB, not in the repo)
./gradlew assembleDebug
```

Optional colorization model: `./scripts/fetch_colorize_model.sh` (61.6 MB). Release builds exclude the ONNX Runtime native libraries to save ~33 MB. See the [Chinese README](README.md) for full build details, including network notes for mainland China.

Pre-commit gate: `pwsh -File scripts/gate.ps1` (compile + full unit tests).

---

## Models

| Model | Size | Source |
|---|---|---|
| Colorization (ONNX) | 61.6 MB | not in repo, `fetch_colorize_model.sh`. **Not included in official releases** |
| Translation (llama.cpp GGUF) | 1–2 GB | downloaded on demand in-app via `hf-mirror.com` (Qwen2.5-1.5B / 3B, q4_k_m) |
| OCR | ML Kit | bundled with dependencies (already inside the APK) |

No extra model is needed if you don't use local translation or colorization.

---

## Permissions

| Permission | Purpose |
|---|---|
| `INTERNET` / `ACCESS_NETWORK_STATE` | RSS, online sources, cloud translation, WebDAV |
| `POST_NOTIFICATIONS` | new-chapter notifications |
| `FOREGROUND_SERVICE` + `DATA_SYNC` | keep chapter translation alive |
| `READ_EXTERNAL_STORAGE` (≤ API 32) | read local manga |
| **`MANAGE_EXTERNAL_STORAGE`** | see below |

### About "All files access"

Used for two things:

1. Scanning download folders (Xunlei / Quark / browsers) and SD cards by path (Android 11+ needs it for direct path access)
2. Accepting `file://` files sent via "Share / Open with"

**Why not SAF**: SAF would force users to grant each folder manually and cannot do "one-tap scan of download folders / SD card". Downgrading to SAF would remove that path, not just change the code.

**The trade-off**: this permission needs a separate exemption on Google Play and would likely be rejected. So **this project is not on Google Play** — it is distributed through GitHub Releases only. You can deny the permission in system settings; everything except the two paths above still works.

---

## Privacy

- **Local by default**: library, progress, translations and colorization results live in app-private storage; nothing goes through a server
- **Encrypted credentials**: WebDAV URL / user / password and Caiyun token are encrypted with a non-exportable AES key in Android Keystore (`SecretStore`). Device-bound — after switching phones you must re-enter them (intentional: credentials should not travel with backups)
- **System backup**: `allowBackup=true`, but `backup_rules.xml` / `data_extraction_rules.xml` exclude enhancement results, manga caches, models, translations, RSS caches and external storage
- **No analytics, no tracking, no accounts**
- **Update check**: at most one silent GET per day to GitHub Releases to compare version numbers (no device identifiers); toggle off in Settings → About → "Check for updates on launch". Nothing else is reported

---

## Known limitations

- **On-device AI colorization is not usable in practice.** The failure is structural (single base-hue fill ruins skin tones); the code is kept but off by default. Use the PC server backend for real colorization.
- **Translation is semi-automatic.** It is not at human-QC level — vertical text line-breaking and punctuation are still hard problems. The intended flow is: on-device draft → export manifest → refine on PC → re-import.
- **Limited PDF support.** Page-by-page rendering, no text-layer extraction.
- **The private library is not a vault.** It hides the shelf from casual eyes; it does not encrypt manga files and does not stop root / ADB / file managers, nor anyone who knows the PIN.
- **The app UI is in Chinese.** This README and the user guide are translated, but the in-app interface is not localized yet. Contributions to `strings.xml`-style i18n are welcome.

---

## License

**Apache-2.0** — see [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE). You may use, modify and redistribute, including closed-source commercial use, as long as you keep the copyright notice and `NOTICE`, and state changes to modified files. No warranty. The name "喵阅" is not covered by the license (Apache-2.0 §6 does not grant trademark rights) — derivatives should use a different name.

---

## Credits

- [llama.cpp](https://github.com/ggml-org/llama.cpp) — local inference
- [ONNX Runtime](https://onnxruntime.ai/) — on-device colorization
- [Anime4K](https://github.com/bloc97/Anime4K) — upscaling shaders
- [ML Kit](https://developers.google.com/ml-kit) — Japanese OCR
- [junrar](https://github.com/junrar/junrar) / [jsoup](https://jsoup.org/) / [Rhino](https://github.com/mozilla/rhino)
