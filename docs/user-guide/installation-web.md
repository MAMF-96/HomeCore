# Run the web version

`HomeCore-<version>-web.zip` is the Kotlin/Wasm build (a static site: `index.html`, `composeApp.js`, `.wasm`).

1. Unzip it and serve the folder over HTTP, for example:
   ```sh
   cd HomeCore-web && python3 -m http.server 8080
   ```
2. Open `http://<host>:8080` in a current Chromium, Firefox or Safari (WebAssembly GC is required).

| Limit | Detail |
|---|---|
| Hub | Use a HomeCore server or Home Assistant. Raw TCP integrations (V720, PV, MQTT over TCP) need a native platform |
| TLS | A page served over https cannot call plain http or ws servers (mixed content). Put the server behind TLS (`remote-access.md`) |
| Storage | Settings live in the browser's local storage |

Development run: `./gradlew :composeApp:wasmJsBrowserDevelopmentRun`.
