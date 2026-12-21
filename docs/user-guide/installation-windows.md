# Install on Windows

Requirements: 64-bit Windows 10 or newer. The installers bundle their own Java runtime.

| File | Use |
|---|---|
| `HomeCore-<version>-windows-x64.msi` | Standard installer. Per-user install, Start menu group "HomeCore", desktop shortcut, in-place upgrades |
| `HomeCore-<version>-windows-x64.exe` | Installer executable (same app) |
| `HomeCore-<version>-windows-x64-uber.jar` | Run with JDK 21: `java -jar <file>` |

1. Download from the GitHub release and verify the checksum against `SHA256SUMS.txt`:
   ```powershell
   Get-FileHash .\HomeCore-<version>-windows-x64.msi -Algorithm SHA256
   ```
2. Run the installer. You can choose the install folder.
3. Start HomeCore from the Start menu.

## SmartScreen and unsigned builds

The installers are not code-signed. Windows SmartScreen shows "Windows protected your PC". Choose **More info**, then **Run anyway**. Only do this for files you downloaded from the official release and checked against the checksum.

## Firewall

The first connection to a local device may trigger a Windows Defender Firewall prompt. Allow private networks.

## Uninstall

Settings, Apps, HomeCore, Uninstall. The upgrade identity is fixed, so a newer MSI upgrades an older install in place.
