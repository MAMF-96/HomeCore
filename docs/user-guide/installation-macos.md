# Install on macOS

The release provides `HomeCore-<version>-macos-<arch>.dmg` (arch is the build machine's CPU, for example `arm64`) and an uber jar.

1. Open the DMG and drag HomeCore to Applications.
2. The app is **not signed or notarized**. On first start, Gatekeeper blocks it. Either:
   - Right-click (or Control-click) HomeCore in Applications, choose **Open**, then **Open** again; or
   - System Settings, Privacy and Security, scroll to the blocked app message, **Open Anyway**.
3. If macOS still refuses ("is damaged"), clear the quarantine flag:
   ```sh
   xattr -dr com.apple.quarantine /Applications/HomeCore.app
   ```
4. Allow local network access when asked.

Verify the checksum with `shasum -a 256 <file>` against `SHA256SUMS.txt`.

## Uber jar

```sh
java -jar HomeCore-<version>-macos-<arch>-uber.jar     # needs JDK 21
```
