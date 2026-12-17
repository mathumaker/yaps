# YAPS Privacy Policy

_Last updated: 2026-12-17_

YAPS ("Yet Another PDF Scanner", Android package `io.github.mathumaker.yaps`) is a free, open-source document scanner. This policy describes what the Android app and its optional Windows desktop companion do with your information.

## Summary

**YAPS does not collect, transmit, sell, or share any personal or usage data.** The Android app requests **no `INTERNET` permission**, has no user accounts, no cloud storage, no ads, no analytics, and no crash-reporting SDKs. Every scan, crop, mask, filter, and PDF export runs locally on your own hardware.

## Permissions

YAPS requests only two Android permissions:

- **Camera (`CAMERA`)** — Used solely to photograph documents you choose to scan. Photos are processed strictly on your device and are never uploaded anywhere.
- **Vibrate (`VIBRATE`)** — Used for tactile haptic feedback on shutter capture and magnetic crop-edge snapping.

No background foreground-service permissions, storage-all-files permissions, location permissions, or network permissions are requested.

## Your documents and files

- **Master Folder:** Scanned photos (`source/`), edit metadata (`project.json`), masks and processed renders (`processed/`), and exported PDFs (`output/`) are stored inside the folder you pick (internal storage or SD card) using Android's Storage Access Framework (SAF).
- **App-local fallback folder:** If you choose *Use App Local Folder* instead of picking a folder via SAF, Android stores those files inside the app's private external storage directory, which **Android deletes when you uninstall the app**. If you choose a normal SAF folder (internal storage or SD card), uninstalling YAPS leaves your files intact.
- **Imports and sharing:** YAPS reads only the images you explicitly pick to import, and writes only inside your chosen folder. Files leave your device only when you choose to share them (via Android's share sheet) or copy them over USB.
- **Backups:** YAPS disables Android cloud backup and device-to-device data transfer (`allowBackup="false"` and `dataExtractionRules`) for internal app settings so persisted folder grants and local identifiers are not copied automatically.
- **Deletion:** You can delete originals, cached renders, exported PDFs, or entire projects at any time from the project list or the per-project **Clear** screen.

## Optional USB transfers (Pendrive & PC Link)

Both transfer features are initiated strictly by you and operate only over a physical USB connection:

- **USB pendrive / OTG:** YAPS detects attached removable storage volumes using Android's `StorageManager` / `UsbManager` (and Win32 volume APIs on Windows). When you grant access to a pendrive folder, YAPS saves the SAF tree URI, volume UUID, and volume label locally in app preferences so you do not have to re-pick it each time. Files are copied, moved, or updated only when you run those actions. On Windows, the pendrive is treated as the source of truth; temporary working files are removed once you finish or close the app.
- **PC Link (Android ↔ Windows over USB):** When you plug your phone into a computer with USB debugging (`adb`) enabled and keep YAPS open, the desktop companion communicates over Android's local abstract socket (`localabstract:yaps-link`) using `adb forward` on loopback (`127.0.0.1`). The phone verifies the peer UID and accepts only `adbd` (shell/root), rejecting all other apps on the phone. YAPS generates one random per-install UUID stored locally (`link_device_id`) to distinguish phones during checkout/check-in — no IMEI, serial number, or advertising ID is transmitted. On Windows, checked-out scans live in a temporary working folder (`%LOCALAPPDATA%\YAPS\work\`) and are deleted when sent back, discarded, or closed out.

## Children's privacy

YAPS does not knowingly collect personal information from anyone, including children under 13.

## Changes to this policy

Updates to this policy are published in this file with a revised date above.

## Contact

- **GitHub Issues:** https://github.com/mathumaker/yaps/issues
- **Support email:** Set the same public contact email listed in your Google Play Console listing before submitting (replace this line once your Play Console contact address is finalized).
