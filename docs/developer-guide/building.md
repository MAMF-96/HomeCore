# Building

Requirements: JDK 21, Android SDK (for any build that configures the Android target, including `:server`), Xcode and XcodeGen for iOS.

## Version

Pass `-PhomecoreVersion=1.2.3` (a leading `v` is removed). Default `1.0.0`. Native installers need plain `MAJOR.MINOR.PATCH`; a suffix is cut for installers. The Android `versionCode` is derived from the version.

## Tasks

| Platform | Task | Output |
|---|---|---|
| Android | `./gradlew :composeApp:assembleDebug` | `composeApp/build/outputs/apk/debug/HomeCore-<version>-debug.apk` |
| Desktop run | `./gradlew :composeApp:run` | |
| Windows | `:composeApp:packageMsi`, `:composeApp:packageExe` | `composeApp/build/compose/binaries/main/{msi,exe}/` |
| macOS | `:composeApp:packageDmg`, `:composeApp:packagePkg` | `.../dmg/` (build on macOS) |
| Linux | `:composeApp:packageDeb`, `:composeApp:packageRpm`, `:composeApp:packageAppImage` | `.../deb/`, `.../rpm/`, `.../app/HomeCore` (rpm needs `rpm` and `fakeroot`) |
| Any desktop | `:composeApp:packageUberJarForCurrentOS` | `composeApp/build/compose/jars/*.jar` |
| Web | `:composeApp:wasmJsBrowserDistribution` | `composeApp/build/dist/wasmJs/productionExecutable` |
| Web dev | `:composeApp:wasmJsBrowserDevelopmentRun` | local dev server |
| Server | `:server:installDist`, `:server:distZip`, `:server:distTar` | `server/build/install/server`, `server/build/distributions` |
| iOS framework | `:composeApp:embedAndSignAppleFrameworkForXcode` | called by the Xcode pre-build script |

Each native packaging task must run on its own OS (jpackage), which is why CI uses three runners.

## iOS

```sh
brew install xcodegen
cd iosApp && xcodegen                       # creates iosApp.xcodeproj from project.yml
cd ..
COMMON="-project iosApp/iosApp.xcodeproj -scheme iosApp -configuration Debug CODE_SIGNING_ALLOWED=NO CODE_SIGNING_REQUIRED=NO CODE_SIGN_IDENTITY="
# Simulator
xcodebuild $COMMON -sdk iphonesimulator -destination 'generic/platform=iOS Simulator' -derivedDataPath build/ios-sim build
xcrun simctl install booted build/ios-sim/Build/Products/Debug-iphonesimulator/HomeCore.app
# Unsigned device archive
xcodebuild $COMMON -sdk iphoneos -destination 'generic/platform=iOS' -archivePath build/ios-device/HomeCore.xcarchive archive
mkdir -p build/ipa/Payload && cp -R build/ios-device/HomeCore.xcarchive/Products/Applications/HomeCore.app build/ipa/Payload/
(cd build/ipa && zip -qry ../HomeCore-unsigned.ipa Payload)
```

Bundle id `com.homecore.smarthome`, product name HomeCore, deployment target 17.0. See `../../packaging/ios/README.md`.

## Release workflow

`.github/workflows/release.yml` runs on tags `v*` and on manual dispatch (input `version`, draft release `v<version>`). Jobs:

| Job | Runner | Produces |
|---|---|---|
| linux | ubuntu-latest | APK, `.deb`, `.rpm`, portable tar.gz, uber jar, server zip and tar, web zip |
| windows | windows-latest | `.msi`, `.exe`, uber jar |
| macos | macos-latest | `.dmg`, uber jar, iOS simulator `.app.zip`, unsigned `.ipa` |
| release | ubuntu-latest | `SHA256SUMS.txt`, release notes from `docs/RELEASE_NOTES.md`, publishes all assets |

To release: `git tag v1.0.0 && git push origin v1.0.0`, or run the workflow manually for a draft.

## Docker

`docker build -f server/Dockerfile -t homecore-server .` from the repository root.
