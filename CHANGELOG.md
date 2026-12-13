# Changelog

## 20.5.6 — 13 December 2026

### Improved
- Applied consistent subtle elevation to Material 3 cards throughout the main screens.
- Increased vertical spacing between page sections to make grouped settings and content easier to scan.
- Corrected outdated import-limit messaging and generalized the home-page description to cover all imported file types.
- Clarified that clearing app storage deletes imported files and cache while preserving saved game links and the local account.

### Verified behavior in source
- Game session has a visible Exit button with a confirmation dialog.
- Android Back navigates backward in the current game first; when no page remains, it asks before closing the game session.

### Validation
- CI validation for 20.5.6 is pending. The preceding 20.5.5 build passed unit tests, lint, debug APK creation, and APK signature verification.
- Device testing on Android 13 is still required.

## 20.5.5 — 13 December 2026

### Added
- Added optional on-screen D-pad + A/B controls for an individual game profile. Controls emit Arrow keys, Z, and X while pressed.
- General file picker now accepts files beyond APK and ZIP. Other formats are retained privately and receive basic name/size/SHA-256 reporting without execution.
- Completed Download Manager items of any file type can be imported into the private file library; the fixed 30-item cap is removed.
- Bundle-launched game links now receive the same per-URL adaptation settings as links opened from the main game library.
- Removed inactive control presets from the editor and migrated old Virtual Joystick profiles to the working on-screen D-pad; dialog/strategy/click presets now use the website's native touch controls.

### Changed
- Removed the fixed 30-file import count and fixed 50/200 MB size caps. Import size now follows available app-private storage while reserving 128 MB for the system.
- Improved GitHub preview publishing with retry and existing-release asset-upload handling after transient server errors.

### Limitations
- Keyboard-based controls work only when the target web game supports the emitted keys. SafeGame Guard cannot rewrite a third-party game's internal UI or guarantee automatic genre detection.
- General file import is not universal installation: APK installation still requires Android's installer and user approval. Other file types are stored and hashed only; APK/ZIP are the only formats with dedicated inspection.
- Imports remain bounded by available storage. No Android app can guarantee unlimited file size or unlimited storage.

### Validation
- CI validation for this version is pending. Physical Android 13 testing is still required for the on-screen controls, game-specific settings, and general file picker.

## 20.5.4 — 12 December 2026

### Changed
- Replaced the unintended tinted card surfaces with a clean neutral Material 3 palette.
- Standardized rounded card shapes and vertical spacing throughout the app.
- Constrained and centered content on wider screens to preserve readable line lengths.
- Turned the top-bar Safety icon into a working shortcut to the Safety section.

### Added
- Added an in-game **Keluar / Exit** control that remains available in immersive mode.
- Added an exit confirmation dialog so a tap does not immediately close the session.
- Android Back still navigates backward through the game's web history; it asks for confirmation when there is no page to return to.
- Passed the selected app language into the game screen so the exit control and dialog are localized.

### Validation
- CI build and lint results are pending for this commit. Physical-device verification is still required, especially for the floating exit control over different game layouts and orientations.

## 20.5.3 — 11 December 2026

### Changed
- Added a dedicated Profile page opened from the top-bar profile icon.
- Removed the duplicated local-account panel from Settings so account controls live in Profile.
- After account creation, the form closes and does not reappear on normal app launches.
- Profile editing now supports display name, username, and password changes; current password verification is required before saving account changes.
- Clarified that the local account is device-only and has no email-based password recovery.

### Validation
- Android lint, unit tests, APK build, and APK signature verification are run by the GitHub Actions workflow. Physical-device testing is still required for this update.



## 20.5.0 — 9 December 2026

### Added
- Optional per-game physical controller mapping to DOM keyboard events for supported WebView games.
- Device profile reports declared OpenGL ES version capability, explicitly not the GPU model.
- Controller mapping can be selected in each saved game adaptation profile.

### Limitations
- Websites must handle keyboard events; controller mapping is not universal and cannot inject controls into every game.
- OpenGL ES version is a capability report, not a GPU benchmark or model identification.
- Physical device compatibility still requires on-device testing.

## 20.4.0 — 9 December 2026

This is a major version milestone for the Android 13-focused preview.

### Included capabilities
- Improved public APK download fallback in the project portal; direct GitHub Release assets are used instead of authenticated Actions artifact endpoints.
- Added explicit gamepad/joystick event forwarding to the active WebView where Android WebView and the game site support those input events.
- Clarified per-game adaptation limits and release-signing setup; no claim of system-wide FPS optimization.
- Manage HTTPS web-game links and launch compatible games in Android WebView.
- Scan visible launcher apps and hand off to their Play Store listing when available.
- Import APK and ZIP files through Android's document picker with per-file size limits.
- Inspect APK package metadata and requested permissions for manual review.
- Inspect ZIP structure with limits for entry count, expanded size, duplicate paths, traversal paths, and suspicious compression ratios.
- Calculate SHA-256 checksums for imported files.
- View basic device information, storage, memory, battery level, and reported battery temperature.
- Use optional data-saver cache behavior and keep-screen-awake setting.
- Keep imported files in app-private storage and avoid executing imported files.

### Important limitations
- The launcher scan finds launchable apps, not only games; it does not discover every installed package.
- The Play Store handoff opens a store listing. It does not independently determine whether an update exists or install it.
- APK/ZIP inspection is basic file review, not antivirus, malware analysis, or a safety guarantee.
- Web-game support depends on Android WebView compatibility and each site's embedding policy.
- Optimization settings do not force system-wide RAM cleanup, increase FPS, or cool the device.
- This CI APK is debug-signed, is not a Google Play release, and is not certified by Google Play Protect.
- A debug signing certificate may change between CI builds, so installing over a previous debug build may require uninstalling the older build first (which can erase its local data).

### Validation
The GitHub Actions pipeline runs unit tests, Android lint, APK assembly, and APK signature verification. A successful CI run does not replace testing on a physical Android device.
