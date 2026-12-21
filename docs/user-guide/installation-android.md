# Install on Android

Requirements: Android 8.0 or newer (minSdk 26).

The release provides a **debug-signed** APK: `HomeCore-<version>-debug.apk`.

1. Download the APK on the phone (or copy it from a computer).
2. Open it. Android asks to allow installs from this source (browser or file manager). Allow it for this install only.
3. Confirm the install. If Play Protect warns about an unknown app, choose to install anyway.
4. Open HomeCore and follow `getting-started.md`.

Install with adb:

```sh
adb install -r HomeCore-<version>-debug.apk
```

| Note | Detail |
|---|---|
| Updates | A new debug APK from the same build key installs over the old one. A different signing key needs an uninstall first, which deletes app data |
| Permissions | Microphone is requested for voice input and V720 talk-back; local network access is used for discovery and cameras |
| Build yourself | `./gradlew :composeApp:assembleDebug` (needs the Android SDK; see `../developer-guide/building.md`) |
