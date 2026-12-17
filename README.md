# YAPS — Yet Another PDF Scanner

<p align="center">
  <img src="docs/store/feature-graphic-1024x500.png" alt="YAPS — Offline, local-first PDF scanner" width="760" />
</p>

An open-source, strictly offline, local-first document scanner for **Android** with an optional **Windows PC companion** (PC Link + direct USB pendrive editing) in the same repository.

The Android app requests **only `CAMERA` and `VIBRATE`**. No `INTERNET` permission, no accounts, no cloud, no ads, no analytics, no watermarks, and no background foreground services.

> **A note on how this was built:** I am not a developer. This entire project was constructed and maintained by **Claude** and **Gemini** (with **Google StitchAI** used for initial UI design prototyping). It is the culmination of everything I ever wanted from a PDF scanner — built out of frustration with a market saturated with apps that only kind of work, break down past a few dozen pages, or lock your files behind a cloud subscription.

---

## Screenshots

### Android (Dark Mode & Studio Editor)

| Scans & Storage | Crop & Edge Detection | Filters & Deshadow | Export & Size Estimator |
| :---: | :---: | :---: | :---: |
| ![Android Scans Home](docs/screenshots/android_home_dark.png) | ![Android Crop Tab](docs/screenshots/android_crop_dark.png) | ![Android Filters Tab](docs/screenshots/android_filters_dark.png) | ![Android Export Tab](docs/screenshots/android_export_dark.png) |

| Project Detail | Settings |
| :---: | :---: |
| ![Android Project Detail](docs/screenshots/android_detail_dark.png) | ![Android Settings](docs/screenshots/android_settings_dark.png) |

### Windows Desktop Companion (PC Link & USB Pendrive)

![Windows Desktop Scans Home](docs/screenshots/desktop_home_dark.png)

---

## Why a single repository for Android and Windows PC Link?

PC Link (`:desktop` and `:desktop:engine`) lives in this repository on purpose rather than as a separate project. The Windows app compiles `:core:model`, `:core:link`, `:core:native-cv` (including the exact same C++20 engines, built into `yaps_native.dll`), `:core:pipeline`, `:core:pdf`, `app`'s domain package, and the phone's 5-tab Compose editor UI (`syncPhoneUi`) directly from source. Keeping both targets together guarantees pixel-level parity between phone and PC without code duplication or version drift.

---

## Capabilities

Ordered from the everyday essentials down to the details built after scanning thousands of book pages.

### Everyday scanning & file management
- **Plain-folder, non-destructive storage.** Pick a Master Folder on internal storage or an SD card via Android's Storage Access Framework (SAF). Every scan is a plain folder (`project.json`, `source/`, `processed/`, `processed/masks/`, `output/`). Original photos stay untouched until you clear them, and uninstalling YAPS leaves SAF folders intact.
- **Full 4:3 sensor viewfinder.** `FIT_CENTER` preview matches the actual captured sensor frame instead of silently cropping to 16:9 or 9:16, framed by a high-contrast white outline and inward corner anchors.
- **Continuous or single-page capture.** Switch preview taps between **Tap to Capture** (default; taps inside the white sensor frame shoot, margins/HUD are ignored) and **Tap to Focus** (tap anywhere inside the frame for AF/AE focus & metering with a focus reticle) in Settings or right from the scanner HUD pill. Toggle **Continuous** vs **Single**, or import existing images (`jpg`, `jpeg`, `png`, `webp`, `heic`, `heif`, `bmp`).
- **4-mode flash & torch (`Auto` / `Flash` / `Off` / `Torch`).** On Android 13+, `Torch` automatically queries and engages the camera's maximum supported torch strength level (`FLASH_INFO_STRENGTH_MAXIMUM_LEVEL`).
- **Unified 5-tab editor.** `Crop`, `Refine`, `Filters`, `Arrange`, and `Export` — with `Crop` through `Arrange` locked to a Deep Graphite Studio canvas (`#111315`) while Library, Setup, Settings, and `Export` follow your `System` / `Light` / `Dark` theme.
- **8 filters + composable `Deshadow` toggle.** `Original`, `Auto Clean`, `Magic Color` (default), `Soft Gray`, `Smooth B&W`, `1-Bit B&W`, `Whiteboard`, `Blackboard`, an `Intensity` slider (`0–100%`), an `All` button, and a separate `Deshadow` toggle.
- **Granular `Clear Storage` screen.** Delete only soft-deleted originals, delete all originals while keeping processed renders and PDFs, clear cached renders (preserving hand-painted masks), or delete individual exported PDFs.
- **Export profiles & sharing.** `Original` (Native DPI, Q96), `Large` (300 DPI, Q88), `Medium` (200 DPI, Q78, Smart MRC 3-Layer), `Small` (150 DPI, Q58, Smart MRC 3-Layer), or `Custom` (`72 / 150 / 200 / 300 / Native` DPI, `10–100%` quality, `Auto-Fit / A4 / US Letter`), with overwrite protection (`Save as Copy` / `Overwrite` / `Cancel`) and direct open/share.

### Capture ergonomics (preventing double shots & 100+ page lag)
- **Non-blocking batch capture queue (`CaptureCommitQueue`).** Photos save to local pending storage first and unlock the shutter immediately, while a single serialized background worker batches up to 16 captures into one compact `project.json` write — eliminating the >5 s/photo SAF slowdown that hits past 100+ pages on SD cards.
- **SAF directory-ID & atomic-write caching.** Uses O(1) `DocumentsContract.createDocument` with cached folder IDs, single-write atomic manifest replacement, and screen-visibility gating so back-stack screens do not trigger SAF listings mid-scan.
- **180 ms anti-shake stabilization cue.** At `t = 0` you get a tactile `KEYBOARD_TAP` haptic and an animated cyan progress ring while your finger lifts off the screen to prevent blur.
- **Unmistakable shutter feedback (`Iris` or `Flash`).** Defaults to an 8-blade rotating mechanical iris animation clipped to the viewfinder (`95 ms` close / `25 ms` hold / `135 ms` open). Prefer a flash? Switch to `Flash` in Settings for a high-contrast `0.88` alpha white flash with a bright inner border glow.
- **Live quad smoothing with target-switch consensus.** The live camera outline runs through a One-Euro filter (`minCutoff = 1.2 Hz`, `beta = 10.0`, `25%` jump reset) plus 2-frame consensus so it doesn't jitter or violently flicker between nested rectangles.

### Precision cropping & book dewarping
- **Multi-candidate `PageQuadDetector`.** Uses text-suppressed CIELAB-L morphological closing, Canny + `HoughLinesP` orthogonal line families, directional spine-valley detection (with a fallback-only wide perpendicular closing when gutters are weak), bright-paper convex-hull proposals, and rail-aware fusion — offering up to 4 deduplicated colored candidate dots (`Cyan`, `Amber`, `Rose`, `Emerald`).
- **Text-free magnetic edge snapping.** Dragging an edge pulls against a dual-layer snap field (EDLines-inspired segments with text lines suppressed + continuous Scharr gradient fallback), with dp-normalized asymmetric hysteresis (`11 dp` capture / `22 dp` release, halved above `750 dp/s`, `90 ms` re-lock cooldown, `0.12×` elastic breakaway), adjacent-rail homogeneous intersection, and tiered Android haptics (`SEGMENT_TICK` / `PRIMITIVE_TICK` / `EFFECT_TICK`).
- **Fixed-reticle `3.0×` Corner Pinner (optional).** Grabbing a corner immediately disables edge snap, zooms the whole canvas to `3.0×`, and pans the page smoothly *under* a stationary hollow-center `+` reticle (`10 dp` gap, dual-contrast dark/white arms) so your thumb never hides the corner you are placing. Prefer plain direct corner dragging with no zoom or center pinning? Turn off **Corner Auto-Zoom** in Settings.
- **Left/right-page-aware adaptive crop nudging.** Operates in raw sensor coordinates (immune to 180° accelerometer flips). After you make 2+ consistent inward manual crop edits on the same page parity (`pageIndex % 2`, e.g., trimming a stubborn binding gutter on all odd pages), YAPS subtly updates remaining unedited pages of that same parity — preferring clean existing candidate re-selection first, or a damped rail nudge (`0.80×`, capped at `0.14`) when a box is glued to the frame edge — and shows a 4.5 s snackbar with one-tap **Undo** that also silences that parity.
- **Curved-page `Dewarp` built for OCR safety.** Tap `Dewarp` (or long-press for **Dewarp All**) to fit a glyph-safe curved mesh (Huber IRLS, Gaussian-sphere RANSAC, Jacobian check) and resample at full resolution with an exact C++20 separable **C¹ Catmull-Rom (`A = -0.5`)** warp — *not* OpenCV's `INTER_CUBIC` (`A = -0.75`), which fails linear ramp reproduction and injects periodic wobble into letter stems and Devanagari shirorekha strokes. Supports outward C¹ tangent extrapolation (`[-0.35, 1.35]`) and manual **Curve** Coons-patch bend handles.
- **Projective aspect ratio preservation.** Captures Camera2 focal length / sensor physical size (and EXIF 35 mm focal length on imports) and applies Zhang & He / Criminisi metric aspect estimation instead of stretching skewed book pages.

### Finger removal, content isolation & masking
- **Skin-tone-agnostic `Finger Remove` with outside-crop context.** Detects border intrusions in CIELAB and passes a **padded crop region** (`detectFingersWithContext`) so pixel data *outside* the crop boundary anchors tiny fingertips near the edge. Uses inner-aligned downsampling, RGBA validity masking, and global outside desk-color subtraction (65th percentile) so tan wooden desks are ignored instead of masked as fingers.
- **Text-stop-zone protection.** A black-hat text-stop-zone prevents finger expansion from eating adjacent printed characters, and warns `"Mask touches text"` whenever a mask overlaps ink.
- **`Isolate Content` mode.** Grows outward from page content using van Herk/Gil-Werman morphological filters to keep text, tables, photos, colored boxes, and drawings while masking out fingers, binding shadows, desk margins, facing-page rims, and punch holes.
- **Pinch-to-zoom mask workspace (`4.5×`) & 3 inpainting modes.** `Brush +`, `Eraser -`, `6–48 px` brush size, 25-step undo/redo byte snapshots, and **`Paper Fill`** (quadratic surface + micro-grain + Telea polish), **`Ruled/Texture`** (text-excluded CIELAB Criminisi exemplar synthesis), or **`Smart AI`** (multi-scale illumination-decomposed hybrid).
- **Safe single-to-multi-page review.** Swiping away during a single-page mask edit prompts to stay or switch to **Multi-Page Edit** without discarding draft strokes. Long-press `Finger Remove` or `Isolate Content` to batch-detect across all pages (`Keep Manual` / `Overwrite All` / `Detect All`), review with `NONE` swipe mode, and hit `Apply All`.

### Filters, scheduling & power-user editor flow
- **Color-box, photo & cover protection under `Deshadow`.** Uses Jung et al. local water-filling shadow estimation paired with printed-region protection so colored callout boxes, photographs, and book covers stay intact while uneven lighting is flattened.
- **Frame-0 zero-flash preview cache.** Filtered previews are cached in RAM (`LruCache`) and ephemeral disk storage keyed by an exact FNV-1a pipeline hash, so swiping between pages or toggling filters renders immediately without flashing the raw camera photo. Tap or pinch to inspect at full `Size.ORIGINAL`.
- **Strict current-page priority scheduler.** `ACTIVE_PAGE` > `ADJACENT_PAGE` > `BACKGROUND_BATCH` with automatic demotion on swipe and a live top-right per-stage dropdown (`Crop`, `Straighten`, `Fingers`, `Content`, `Erase`, `Filters`, `PDF`).
- **4-option Back dialog & session-scoped Discard.** Leaving the editor offers `Save & Back to Scanner`, `Save & Back to Home`, `Discard` (reverts only the current session's unsaved edits), or `Cancel`.
- **In-place `Re-scan` & quick `Delete`.** Long-press any page card in `Crop`, `Refine`, or `Filters` to re-shoot that single page in place (keeping its exact page position while clearing stale crop/mask/processed state) or delete it, and tap the `Delete` button directly from the `Crop`, `Refine`, or `Filters` bottom dock.
- **Fast `Arrange` reordering, jump-to-page & insertion points.** `1 | 2 | 3` columns on phone (`Ctrl` + wheel up to `10` on PC), tap-and-slide contiguous multi-select with numbered badges (`1, 2, 3…`), edge auto-scroll, long-press drag-to-reorder single pages or entire selected stacks with a live vertical insertion bar, double-tap any page to set it active and jump straight to its filtered view in `Filters` (synced across `Crop` and `Refine`), and tap the empty space between or around pages to set an insertion point that saves and opens the Scanner to shoot additional pages directly into that slot.
- **Long-press Apply-to-All.** Works on `Dewarp`, `Deshadow`, and every filter card (with confirmation dialogs), plus `1.5 s` non-blocking popups.

### Streaming PDF export & compression
- **Zero-dependency streaming PDF 1.7 writer (`O(1)` RAM).** Writes objects sequentially so multi-hundred-page books export without running out of memory.
- **5 codecs:** `Standard JPEG`, `High-Eff JPEG`, `Smart MRC 3-Layer` (photo mask protects illustrations/banners from the 1-bit text mask, text-erased background JPEG, Voronoi-dilated foreground JPEG or `/ImageMask true` stencil), `1-Bit B&W G4` (exact ITU-T T.6 CCITT Group 4 using changing-element lists), and `Lossless Flate` (PNG Paeth `/Predictor 15`).
- **Real `Source images` size & 2-stage live estimator.** Shows actual `sourceDiskBytes` alongside an instant `<5 ms` fingerprint estimate (`Calibrating...`) that refines after `200 ms` into an `Exact` estimate by encoding up to 3 stratified pages into reusable `.pgstream` files.
- **Pipelined & crash-resumable.** Encodes pages concurrently ahead of slow pages and checkpoints `.export_cache/` so an interrupted export resumes where it stopped.

### USB pendrive transfer (Android & Windows)
- **Automatic detection & source switching.** On Android, plugging in a USB OTG pendrive shows a storage pill next to your Master Folder on the Home screen (1-tap SAF grant remembered by volume UUID). Tap it to browse, scan, edit, and export directly on the pendrive like another SD card.
- **Three explicit transfer modes.** Long-press any project → **Send to Pendrive** (or **Send to Phone**):
  - **`Update`** — matches by project ID/name, transfers only added or modified files (size + manifest hints + SHA-256 verification, avoiding FAT32/exFAT 2-second mtime pitfalls), and falls back to `Copy` if not found.
  - **`Copy`** — stages atomically into `.yaps_xfer` / `.yaps_copy_in_progress`, verifies SHA-256, and leaves the source intact.
  - **`Transfer`** — cut and paste; deletes the source folder **only after** verified staging and commit.
- **Windows direct USB editing.** Plug a pendrive into Windows and YAPS detects both removable drives and USB-bus fixed drives (`BusTypeUsb` via Win32 `IOCTL_STORAGE_QUERY_PROPERTY`), tracking roots by **volume serial** (survives `E:\` → `F:\` drive-letter changes). The pendrive is the source of truth — temporary PC working files are deleted when you finish or close the app.

### Windows PC Link (USB over ADB, zero cloud)
- **Local abstract socket over USB.** Connects via `adb forward tcp:0 localabstract:yaps-link` on loopback (`127.0.0.1`). The phone validates `socket.peerCredentials.uid` (`0` or `2000` only) and listens whenever YAPS is open — no `INTERNET` permission and no background foreground service.
- **Smart checkout & unplug safety.** Pulls only `project.json`, `source/`, `processed/masks/*`, and `output/` (skipping already-rendered `processed/*.jpg` files). Places a `HostLease` so the phone displays `"Editing on <PC>"` with a **Take back on phone** override. Check-in stages into `.yaps_incoming/<token>/`, verifies SHA-256, swaps `project.json` last, and forks as `"<name> (PC)"` if the phone copy changed while disconnected.
- **Zero lasting PC copy.** Checked-out scans live temporarily under `%LOCALAPPDATA%\YAPS\work\` and are removed on Send back, Discard, or close-out. Also supports cross-source **Phone ↔ Pendrive** transfers directly from the PC app.
- **Full desktop speed with phone parity.** Compiles the C++20 engines with AVX2 (`-mno-fma -ffp-contract=off -fno-fast-math`), FreeBSD `msun`-based `cbrtf`/`powf` matching ARM/Bionic math, optional static `libjpeg-turbo 3.1.2` (NASM SIMD), and **18 runtime-loaded OpenCL GPU kernels** (`buildLabLut`, `tone`, `blurH`, `blurV`, `meshWarp`, `mrcNorm`, `mrcColSum`, `mrcMask`, `qGaussH`, `qGaussV`, `qWarp`, `mrcPhotoSample`, `morph1D`, `boxRun`, `mrcPhotoCombine`, `mrcPack`, `mrcCells`, `waterFill`; disable with `YAPS_GPU=0`).
- **Desktop keyboard, mouse & CLI.** `Left`/`Right`/`PageUp`/`PageDown`/`Home`/`End` to page (including multi-page finger review), `Esc` for the Back/Save dialog, mouse wheel to zoom toward cursor, `Ctrl` + wheel for `1–10` Arrange columns, plus a `cli` entrypoint (`devices`, `list`, `checkout`, `checkin`, `release`, `process [--straighten] [--fingers] [--no-pdf]`).

---

## Project layout

| Module | Type | Purpose |
|---|---|---|
| `:app` | Android app | Compose UI, navigation, Hilt, CameraX scanner, unified 5-tab editor, settings, `PagePipelineOrchestrator`, `LinkServer` |
| `:core:model` | Pure JVM | `@Serializable` data models (`ProjectManifest`, `PageEntry`, `CropData`, `DewarpMeshData`, `FilterConfig`, `ExportSettings`, `HostLease`, `AppSettings`), FNV-1a pipeline hash |
| `:core:designsystem` | Android library | `YapsTheme`, Porcelain White / Deep Graphite / Studio `#111315` tokens, typography, shared badges |
| `:core:storage` | Android library | `MasterFolderBridge` (File + SAF), `ProjectRepository`, `SettingsRepository` (DataStore), `UsbStorageMonitor`, `ActiveStorageSourceManager` |
| `:core:native-cv` | Android library + C++20 | `libyaps_native.so` (6 C++20 engines), OpenCV `4.14.0`, quad detector, magnetic snapper, One-Euro smoother, warp/dewarp, finger removal, content isolation, filters, CCITT/MRC, adaptive nudger |
| `:core:pdf` | Android library | Streaming PDF 1.7 writer, 2-stage size estimator, resumable pipelined exporter |
| `:core:pipeline` | Android library | Prioritized asynchronous per-page scheduler |
| `:core:link` | Pure JVM | PC Link JSON-lines protocol, checkout/check-in sync, `ScanSyncEngine` (Copy/Transfer/Update) |
| `:desktop` | JVM + Compose Desktop | Windows companion app (`YAPS.exe`), `ScansHome`, `DesktopEditor` (reuses `:app` editor UI), ADB transport, USB drive detector, CLI |
| `:desktop:engine` | JVM + MinGW C++20 DLL | Compiles `:core:native-cv`, `:core:pipeline`, `:core:pdf`, and `app/domain` for JVM + `yaps_native.dll` (AVX2, OpenCL, static `libjpeg-turbo`, Win32 USB enumeration) |

---

## Building & installing

### Android

Requirements: **JDK 21** (required by the Java 21 toolchain; JDK 17 is not enough), Android SDK **36**, NDK **26.1.10909125**, CMake **3.22.1**.

```powershell
$env:JAVA_HOME = "C:\Program Files\Microsoft\jdk-21.0.13.102-hotspot"

.\gradlew.bat :app:testDebugUnitTest :core:link:test   # unit tests
.\gradlew.bat :app:assembleDebug                       # multi-ABI debug APK
.\gradlew.bat :app:assembleDebug "-PphoneAbi=arm64-v8a" # lean arm64-v8a debug APK
.\gradlew.bat :app:bundleRelease                       # release AAB (signed when keystore.properties exists)
```

For Google Play upload key creation, signing, and store-listing steps, see [`docs/PUBLISHING.md`](docs/PUBLISHING.md) and [`docs/STORE_LISTING.md`](docs/STORE_LISTING.md).

### Windows desktop companion

Requirements (build): **JDK 21**, **MinGW-w64** (`C:\msys64\mingw64\bin` or `YAPS_MINGW_BIN`; Visual Studio is not required), Android SDK **CMake 3.22.1** (or `YAPS_CMAKE`), and optionally **WiX Toolset v3** if building an `.msi` installer.

Requirements (runtime): Windows x64 with an **AVX2-capable CPU** (default `YAPS_AVX2=ON` in `desktop/engine/native/CMakeLists.txt`). For **PC Link over USB**, install Android SDK Platform Tools (`adb.exe` on `PATH`, in `ANDROID_HOME`, or pointed to by `YAPS_ADB`) and keep YAPS open on your unlocked phone with USB debugging enabled. **USB pendrive mode works without `adb`.**

Optional ~3× faster SIMD JPEG codec (`libjpeg-turbo 3.1.2` + `NASM 2.16.03`, SHA-256 verified):

```powershell
powershell -ExecutionPolicy Bypass -File desktop\engine\native\build-libjpeg-turbo.ps1
```

Build and install the standalone `YAPS.exe` (with bundled Java runtime and `yaps_native.dll`) to `%LOCALAPPDATA%\Programs\YAPS` with Desktop and Start Menu shortcuts:

```powershell
powershell -ExecutionPolicy Bypass -File desktop\packaging\install-yaps.ps1
```

*(Pass `-Jdk <path>` if `JAVA_HOME` is not set to JDK 21. Binaries are currently unsigned, so Windows SmartScreen may show a warning on first run.)*

---

## Credits, open-source projects & models

### AI models & bundled ML models
- **Built and maintained by:** **Claude** (Anthropic; including Claude Opus 5.5) and **Gemini** (Google), with **Google StitchAI** used for initial UI design-system prototyping.
- **Bundled ML models in `1.0.0`: none.** Every computer-vision and compression stage in YAPS `1.0.0` is deterministic classical C++20 and OpenCV — keeping the app compact, fast offline, free of hallucinated letter shapes, and bit-exact between phone and PC. *(An earlier experiment with **PaddleOCR UVDoc** / **ONNX Runtime** was retired prior to `1.0.0` because classical spline dewarp with C¹ Catmull-Rom preserved cleaner glyph fidelity without adding ~48 MB to the Android package.)*

### Libraries, codecs & build tools

| Project | Version | License | Role |
|---|---|---|---|
| [OpenCV](https://opencv.org) (`org.opencv:opencv`) | `4.14.0` | Apache-2.0 | Android CV & image ops (16 KB aligned) |
| [OpenPnP OpenCV](https://github.com/openpnp/opencv) (`org.openpnp:opencv`) | `4.9.0-0` | Apache-2.0 / BSD-3-Clause | Desktop JVM OpenCV bindings |
| [libjpeg-turbo](https://libjpeg-turbo.org) | `3.1.2` | IJG / BSD-3-Clause / zlib | Optional static SIMD JPEG codec on Windows |
| [NASM](https://www.nasm.us) | `2.16.03` | BSD-2-Clause | Build-time assembler for `libjpeg-turbo` |
| [FreeBSD `msun`](https://cgit.freebsd.org/src/tree/lib/msun) (`s_cbrtf.c`) | — | BSD-2-Clause | Cube-root math parity on Windows MinGW |
| [OpenCL](https://www.khronos.org/opencl) | Runtime DLL | Khronos / Driver | Optional GPU acceleration on Windows (18 kernels) |
| [AndroidX / Jetpack](https://source.android.com) (`core-ktx`, `activity`, `lifecycle`, `navigation`, `datastore`, `documentfile`, `exifinterface`) | `1.16.0` / `2.9.0` / `1.1.7` / `1.1.0` / `1.4.1` | Apache-2.0 | Core Android framework libraries |
| [Jetpack Compose](https://developer.android.com/compose) & Material Icons Extended | BOM `2025.05.01` / `1.7.8` | Apache-2.0 | Android Material 3 UI |
| [CameraX](https://developer.android.com/training/camerax) (`core`, `camera2`, `lifecycle`, `view`) | `1.4.2` | Apache-2.0 | Preview, capture, analysis, Camera2 interop |
| [Compose Multiplatform](https://github.com/JetBrains/compose-multiplatform) (incl. Skiko & JB Lifecycle) | `1.8.2` / `2.9.1` | Apache-2.0 | Windows desktop UI |
| [Kotlin](https://kotlinlang.org), `kotlinx.coroutines`, `kotlinx.serialization`, [KSP](https://github.com/google/ksp) | `2.1.21` / `1.10.2` / `1.8.1` / `2.1.21-2.0.1` | Apache-2.0 | Language, concurrency, JSON, annotation processing |
| [Dagger / Hilt](https://dagger.dev) (`hilt-navigation-compose`, `javax.inject`) | `2.56.2` / `1.2.0` / `1` | Apache-2.0 | Dependency injection |
| [Coil](https://coil-kt.github.io/coil) (`coil-compose`) | `3.1.0` | Apache-2.0 | Async & full-resolution image loading |
| [Android Platform Tools (`adb`)](https://developer.android.com/tools/releases/platform-tools) | External | Apache-2.0 | Optional USB transport for PC Link |
| [Apache PDFBox](https://pdfbox.apache.org) & [PdfBox-Android](https://github.com/TomRoush/PdfBox-Android) | `3.0.4` / `2.0.27.0` | Apache-2.0 | PDF output validation (tests only) |
| [JUnit 4](https://junit.org/junit4), [Google Truth](https://truth.dev), [Robolectric](https://robolectric.org), Espresso | `4.13.2` / `1.4.4` / `4.14.1` / `3.6.1` | EPL-1.0 / Apache-2.0 / MIT / Apache-2.0 | Automated tests |
| Gradle, AGP, Android NDK, CMake, MinGW-w64 | `8.14.3` / `8.10.1` / `26.1.10909125` / `3.22.1` | Apache-2.0 / BSD-3 / GPL+Runtime | Build toolchain |

### Referenced open-source projects
YAPS uses clean-room implementations informed by concepts from these permissively licensed projects (no GPL/AGPL code is included):
- **[makeacopy](https://github.com/egdels/makeacopy)** by Christian Kierdorf (Apache-2.0) — One-Euro corner smoothing, streaming PDF 1.7 writer concepts, Zhang & He aspect estimation, edge-snap gradient normal refinement, sliding-column-sum Sauvola thresholding, curved dewarp mesh concepts.
- **[ImageToolbox](https://github.com/T8RIN/ImageToolbox)** by T8RIN (Apache-2.0) — SAF `DocumentFile` persistence and recovery patterns, multi-channel contour concepts.
- **[OSS-DocumentScanner](https://github.com/ossappscollective/OSS-DocumentScanner)** C++ OpenCV core (MIT) — C++ OpenCV document transform concepts.

### Papers & standards
- Casiez, Roussel & Vogel (CHI 2012) — One-Euro Filter
- Zhang & He (2006) — Planar rectangle aspect ratio estimation
- Criminisi, Reid & Zisserman (1999) — Metric vanishing-line geometry
- Criminisi, Pérez & Toyama (2004) — Exemplar-based inpainting
- Jung et al. (ACCV 2018) — Local water-filling shadow removal
- Sauvola & Pietikäinen (2000); Khurshid et al. (NICK, 2009); Otsu (1979) — Adaptive thresholding
- Catmull & Rom (1974); Keys (1981) — C¹ Catmull-Rom (`A = -0.5`) cubic interpolation
- Coons (1967) — Coons surface patches
- Telea (2004) — Fast Marching Method inpainting
- van Herk (1992); Gil & Werman (1993) — O(1) 1D sliding morphological filters
- Akinlar & Topal (2011) — EDLines-inspired line segment extraction
- Sutherland & Hodgman (1974) — Convex polygon clipping
- **ITU-T Rec. T.4 / T.6** (CCITT Group 4) and **ISO 32000-1** (PDF 1.7)

Full license notices are collected in [`NOTICE`](NOTICE).

---

## Privacy & License

- **Privacy:** YAPS collects no data. Read [`PRIVACY.md`](PRIVACY.md).
- **License:** [Apache License 2.0](LICENSE) (`Copyright 2026 YAPS Contributors`).
