# Publishing YAPS to Google Play

| Item | Value |
|---|---|
| App name | `YAPS — Yet Another PDF Scanner` (30 chars max) |
| Package (`applicationId`) | `io.github.mathumaker.yaps` — permanent once uploaded |
| Version | `1.0.0` (`versionCode = 1`) |
| Source repository | https://github.com/mathumaker/yaps |
| Privacy policy | [`PRIVACY.md`](../PRIVACY.md) |
| Store listing copy | [`docs/STORE_LISTING.md`](STORE_LISTING.md) |

## Already configured in this repository

- `compileSdk` / `targetSdk` = **36** (`minSdk = 26`).
- **16 KB page-size alignment:** `libyaps_native.so` links with `-Wl,-z,max-page-size=16384`, `jniLibs.useLegacyPackaging = false`, OpenCV is `4.14.0`, and the parked ONNX Runtime model was removed. All 64-bit (`arm64-v8a`, `x86_64`) `.so` libraries align to `0x4000` (16 KB).
- **Minimal permissions:** only `CAMERA` and `VIBRATE`. No `INTERNET` permission and no foreground-service (`FOREGROUND_SERVICE_DATA_SYNC`) declaration needed (PC Link listens while YAPS is open).
- **Release build hardening:** R8 code shrinking (`isMinifyEnabled = true`), resource shrinking (`isShrinkResources = true`), English locale filter, native crash symbol upload (`debugSymbolLevel = "SYMBOL_TABLE"`), explicit `dataExtractionRules` / `backup_rules`, and `usesCleartextTraffic="false"`.
- **Release signing hook:** `app/build.gradle.kts` reads git-ignored `keystore.properties` (or `YAPS_UPLOAD_*` environment variables). Without them, `:app:bundleRelease` builds an unsigned bundle for local verification only — **Google Play rejects unsigned AABs**.
- **Adaptive icon & store graphics:** safe-zone-aligned adaptive icon with Android 13+ monochrome layer, full-bleed opaque `512×512` icon at [`docs/store/icon-512.png`](store/icon-512.png), `1024×500` feature graphic at [`docs/store/feature-graphic-1024x500.png`](store/feature-graphic-1024x500.png), and dark-mode screenshots in [`docs/screenshots/`](screenshots/).

## 1. Create the upload key (once)

Run from the repository root with JDK 21 on `PATH` or `JAVA_HOME`:

```powershell
powershell -ExecutionPolicy Bypass -File scripts\create-upload-key.ps1
```

This creates a 4096-bit RSA PKCS12 keystore at `%USERPROFILE%\.android-keys\yaps-upload.jks` (outside the repository) and writes the git-ignored `keystore.properties`. Back up both the `.jks` file and its password in a password manager and an offline copy.

With **Play App Signing** (mandatory for new apps), Google stores the actual app-signing key and your file is only the *upload* key.

## 2. Finalize the public contact email

Before submitting in Play Console, replace the placeholder line under **Contact** in [`PRIVACY.md`](../PRIVACY.md) with the exact public contact email you enter in Google Play Console, commit, and push to `main`.

## 3. Build the signed release AAB

Use **JDK 21** (do not pass `-PphoneAbi`, so all ABIs are included in the bundle):

```powershell
$env:JAVA_HOME = "C:\Program Files\Microsoft\jdk-21.0.13.102-hotspot"
.\gradlew.bat :app:bundleRelease --console=plain
```

Output: `app\build\outputs\bundle\release\app-release.aab`. Increment `versionCode` (and update `versionName`) in `app/build.gradle.kts` before every new upload.

## 4. Google Play Console setup

1. Create a personal developer account at https://play.google.com/console (one-time \$25 USD fee) and complete identity, email, and phone verification.
2. **Create app** → Name: `YAPS — Yet Another PDF Scanner` → Default language: English → **App** → **Free** *(cannot be changed to paid later)*.
3. Fill in **Dashboard → Set up your app**:

| Section | Entry |
|---|---|
| Privacy policy | `https://github.com/mathumaker/yaps/blob/main/PRIVACY.md` (repo must be public) |
| App access | All functionality is available without special access or login |
| Ads | No, my app does not contain ads |
| Content rating | Complete the IARC questionnaire (utility app, no UGC/sharing) — expect Everyone |
| Target audience | 13+ or 18+ (avoid under-13 unless complying with Families policy) |
| Data safety | **No data collected, no data shared.** Data is not transmitted off-device |
| Foreground services | Not applicable (no `FOREGROUND_SERVICE` permission declared) |
| Government / financial / health | No |
| Category | Productivity |
| Store contact | Your public contact email and `https://github.com/mathumaker/yaps` |

4. Paste the short/full descriptions from [`docs/STORE_LISTING.md`](STORE_LISTING.md) and upload `docs/store/icon-512.png`, `docs/store/feature-graphic-1024x500.png`, and the dark-mode phone screenshots from `docs/screenshots/`.

## 5. Closed testing and production

New personal Google Play accounts must run a **Closed testing** track with **at least 12 testers opted in continuously for 14 days** before applying for Production access:

1. Upload the signed `app-release.aab` to **Internal testing** first (optional, instant) to sanity-check camera capture, crop, finger removal, PDF export, and sharing on real devices.
2. Promote or upload to **Closed testing**, invite 12+ testers via email list or Google Group, and share the opt-in link.
3. After 14 continuous days, click **Apply for production access** on the Dashboard and answer the testing questions.

## 6. Before each release

- [ ] Bump `versionCode` (and `versionName`) in `app/build.gradle.kts`
- [ ] Run unit tests and `:app:bundleRelease` (signed)
- [ ] Verify merged release manifest has no `INTERNET`, no `debuggable`, and no `FOREGROUND_SERVICE*`
- [ ] Verify 64-bit `.so` files in `app-release.aab` remain 16 KB aligned (`0x4000`)
- [ ] Smoke-test a release install on a physical phone (camera, edit, export, share, USB pendrive)
