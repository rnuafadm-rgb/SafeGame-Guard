# SafeGame Guard

SafeGame Guard is a lightweight Android companion for organizing web-game links, reviewing downloaded game files, and monitoring basic device status. Current development version: **20.5.4 (Android 13 compatibility target)**.

## Official download portal

Portal source: `docs/`. After GitHub Pages is enabled, the site will be available at:

`https://rnuafadm-rgb.github.io/SafeGame-Guard/`

The portal reads published GitHub Releases and displays APK assets, release notes, file size, and SHA-256 assets.

## Releases and packages

- Android APK installers are distributed as **GitHub Release assets**.
- Version tags matching `v*` trigger a debug build and publish a clearly labelled **Preview** release with a SHA-256 checksum.
- GitHub Packages is not used for raw APK files; it is designed for supported package registries such as Maven, npm, NuGet, and container images.
- Debug APKs are for testing only. They are not production or Play Store builds.

## Features
- Save multiple HTTPS game links and open supported browser games in Android WebView.
- Import ZIP/APK files for basic local inspection.
- Calculate SHA-256 and inspect ZIP structure with entry-count, per-entry size, expanded-size, duplicate-path, and compression-ratio limits.
- Reject WebView TLS certificate errors instead of bypassing them.
- Display device storage, available RAM, battery level, battery temperature when reported, Android version, device model, and screen refresh-rate capabilities.
- Offer optional WebView data-cache preference and keep-screen-awake mode; these settings do not promise higher FPS or system-wide RAM cleanup.
- Use a minimal Android permission surface: internet access only. Android's system picker is used for user-selected imports.
- Inspect APK package metadata and requested permissions, highlighting a limited set of sensitive permissions for manual review.
- Keep imported files inside app-private storage; imports are size-limited and are not executed by the app.

## Compatibility limits
This is a browser-game launcher, not a universal emulator. It can play only web games compatible with Android WebView. Some sites block embedded browsers.

## Security notes
ZIP/APK checks are basic inspection, not full antivirus protection or a guarantee that a file is safe. The portal does not certify the app or override Google Play Protect. Verify release checksums and install only software from sources you trust.

## Privacy and vulnerability reporting
- Read [PRIVACY.md](PRIVACY.md) for local data handling and third-party website limitations.
- Read [SECURITY.md](SECURITY.md) for known security limits and responsible vulnerability reporting.


## Persistent release signing (required for updateable release APKs)

The workflow is prepared to use one persistent Android keystore. The repository owner must add these four values under **Settings → Secrets and variables → Actions → New repository secret**:

- `ANDROID_KEYSTORE_BASE64`: Base64-encoded contents of the persistent `.jks` or `.keystore` file.
- `ANDROID_KEYSTORE_PASSWORD`: keystore password.
- `ANDROID_KEY_ALIAS`: alias stored in that keystore.
- `ANDROID_KEY_PASSWORD`: key password.

Never commit the keystore or put passwords in source code, issues, or chat. Keep an offline backup of the keystore and its passwords. If the keystore is lost, Android will not accept a future update signed with a different key as an in-place update. The workflow validates the keystore and alias before building the release APK. If the secrets are missing, it intentionally publishes only a debug preview; a successful debug build does **not** mean release signing is configured.

For downloading a public preview APK, use the **Releases** page and tap the `.apk` asset itself. Do not use the Actions artifact API ZIP endpoint as a public download URL: it can return HTTP 401 because it requires an authenticated GitHub session. The project portal now falls back to a direct public Release asset if the GitHub Releases API cannot be reached. The fallback points to a specific preview and is refreshed when a new preview is published. Version 20.5.0 adds an optional per-game gamepad-to-keyboard mapping (D-pad arrows, A=Z, B=X, X=Space, Y=Enter, Start=Escape) and reports the device's declared OpenGL ES capability, not the physical GPU model.

## Build
Open Actions and select **Build and publish SafeGame Guard**. A successful run creates an Actions artifact. Pushing a version tag such as `v10.00.00` creates a GitHub Preview release with the APK and checksum. Build verification runs unit tests, Android lint, and APK signature verification.


## 20.5.4 interface and game-session update

- Unified the app's Material 3 surface palette so cards use a clean white surface rather than the unintended purple-gray default container tint.
- Standardized card corner shapes and spacing across Home, Games, Downloads, Safety, Profile, and Settings.
- Centered and constrained the main scroll content on wide windows while keeping the phone layout full-width and touch-friendly.
- Made the top-bar Safety icon an actual shortcut to the Safety section.
- Added a persistent in-session **Exit** control on the game screen. It asks for confirmation before closing the current game.
- Android Back continues through the web page history first; when no earlier page exists, it asks before leaving the game.
- The game Exit control follows the app's Indonesian/English language preference.

The interface keeps Profile and Settings as distinct destinations, but they now share the same visual system instead of looking like unrelated screens. UI structure follows Android's settings guidance: use clear groups, concise labels, consistent containment, and contextual actions. References: [Android settings design](https://developer.android.com/design/ui/mobile/guides/patterns/settings) and [adaptive layouts](https://developer.android.com/design/ui/mobile/guides/layout-and-content/adapt-layout).

## 20.5.3 profile update
- The top-bar profile button opens a dedicated Profile page; account management is no longer duplicated in Settings.
- After local account creation, the creation form closes and the account remains stored locally across app restarts.
- Profile editing is available from the Profile page and supports changing display name, username, and password after verifying the current password.
- Passwords remain stored as salted hashes in app-private preferences. There is no email-based password recovery for local accounts.
