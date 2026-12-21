# Install on Linux

All desktop artifacts target x86-64 and bundle a Java runtime except the uber jar.

| File | Install |
|---|---|
| `HomeCore-<version>-linux-amd64.deb` | `sudo apt install ./HomeCore-<version>-linux-amd64.deb` (Debian, Ubuntu) |
| `HomeCore-<version>-linux-x86_64.rpm` | `sudo dnf install ./HomeCore-<version>-linux-x86_64.rpm` (Fedora, RHEL, openSUSE: `zypper install`) |
| `HomeCore-<version>-linux-x64-portable.tar.gz` | `tar xzf ...; ./HomeCore/bin/HomeCore` |
| `HomeCore-<version>-linux-x64-uber.jar` | `java -jar HomeCore-<version>-linux-x64-uber.jar` |

The package name is `homecore`; it adds a menu entry in the Utility group. An AppImage can be built with `:composeApp:packageAppImage` (`../developer-guide/building.md`).

## Uber jar requirements

JDK 21 (Temurin recommended) on `PATH`. Check with `java -version`. A desktop session (X11 or Wayland) is required; for headless use run the server instead (`../admin-guide/server-install.md`).

## Notes

- Verify checksums: `sha256sum -c SHA256SUMS.txt --ignore-missing`.
- For the server and Docker, see the admin guide.
