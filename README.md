# SafeGame Guard

SafeGame Guard is an Android app for organizing browser-game links and checking game files.

## Features
- Save multiple HTTPS game links; each entry has its own Play button.
- Open supported browser games inside the app using Android WebView.
- Remove saved links from the library.
- Import multiple ZIP/APK files through Android's document picker.
- Calculate SHA-256 and inspect basic ZIP structure without extracting or executing contents.
- Display device storage and available RAM information.
- Build a debug APK automatically with GitHub Actions after pushes to `main`.

## Compatibility limits
This is a browser-game launcher, **not a universal emulator**. It can play only games built for the web that are compatible with Android WebView. A link alone cannot turn a PC, console, or native Android game into a playable browser game; those need their own compatible emulator/runtime or the official app. Some sites also block embedded browsers.

## Security notes
The ZIP/APK checks are basic inspection, not full antivirus protection or a guarantee that a file is safe. APKs are not installed or executed by this app. Use links and files only from sources you trust.

## Build
Open the **Actions** tab and select **Build SafeGame Guard APK**. After a successful run, download the `SafeGame-Guard-debug` artifact. It contains a debug APK for testing, not a Play Store release.
