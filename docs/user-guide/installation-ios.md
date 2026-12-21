# Install on iOS

Requirements: iOS 17.0 or newer (deployment target in `iosApp/project.yml`).

The release provides two **unsigned** artifacts:

| File | Use |
|---|---|
| `HomeCore-<version>-ios-unsigned.ipa` | A real iPhone or iPad, after you sign it (below) |
| `HomeCore-<version>-ios-simulator.app.zip` | The Xcode iOS Simulator on a Mac |

An unsigned IPA cannot be opened directly. It must be re-signed with a certificate, which sideloading tools do for you.

## Simulator (macOS with Xcode)

```sh
unzip HomeCore-<version>-ios-simulator.app.zip
xcrun simctl boot "iPhone 15"      # any installed device name; skip if already booted
xcrun simctl install booted HomeCore.app
xcrun simctl launch booted com.homecore.smarthome
```

## Sideload with xtool (Windows, Linux, macOS)

[xtool](https://github.com/xtool-org/xtool) signs and installs an IPA with a free Apple ID and needs no Xcode. Follow xtool's own README to install it, then:

1. `xtool setup` once. It signs in with your Apple ID and creates a development certificate.
2. Connect the iPhone by cable, trust the computer, and enable Developer Mode (Settings, Privacy and Security, Developer Mode; the phone restarts).
3. `xtool devices` shows the phone. Then:
   ```sh
   xtool install HomeCore-<version>-ios-unsigned.ipa
   ```
4. On the phone: Settings, General, VPN and Device Management, trust your Apple ID.

Free Apple ID limits: the certificate lasts **7 days** (run `xtool install` again to refresh), at most 3 sideloaded apps, and some entitlements (push, App Groups, Siri) may be stripped. HomeCore does not use APNs push; its notifications are delivered while the app is connected.

## Alternatives

| Tool | Platform | Notes |
|---|---|---|
| AltStore | Windows, macOS | Needs AltServer running on the computer; refreshes the 7-day certificate in the background on the same Wi-Fi |
| Sideloadly | Windows, macOS | Pick the IPA, enter your Apple ID, Start. Same 7-day limit |

Use each tool's own documentation for setup. Your Apple ID is sent to Apple only.

## Sign with your own Apple Developer account

With a paid account (certificates last a year, TestFlight is possible) re-sign the IPA with your distribution or development certificate and provisioning profile, or build from source: generate the project with XcodeGen, open `iosApp/iosApp.xcodeproj`, set your team and bundle id in Signing, and run (`../developer-guide/building.md`).

## Local network

iOS asks for local network permission when HomeCore first scans or connects. Allow it, or discovery and cameras will not work. mDNS browsing for HomeCore servers is desktop only; type the host on iOS.
