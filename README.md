# MyServer Android (Rust / Tauri v2)

Native Android client for **MyServer Backend** built with **Rust (Tauri v2)**, featuring:

- **100% MyServer Backend UI Parity**: Exact Light & Dark design system (`#F5F7F4` / `#324E14` / `#65A30D` light; `#0B0E09` / `#11150D` / `#7BC504` dark), adaptive desktop sidebar (`>= 861px` for tablets, foldables, and Samsung DeX) and mobile drawer/bottom-sheets (`<= 860px` for phones).
- **Setup Wizard**: Guided 3-step onboarding to enter a server IP address or domain, run a live `/api/v1/health` latency probe, and optionally enable native Syncthing.
- **Multi-Server Support**: Manage multiple MyServer instances (LAN IP, WAN domain, port, HTTPS) with a local Rust Axum reverse proxy (`127.0.0.1:<port>`) for zero-CORS switching and per-server session isolation.
- **Native Syncthing on Android**: Bundles official `libsyncthing.so` per ABI (`arm64-v8a`, `armeabi-v7a`, `x86_64`) via Android `nativeLibraryDir` (W^X compliant), supervised by `SyncthingService` (Android Foreground Service) and controlled via Rust REST API (`syncthing.rs`).

## Build APK Automatically with GitHub Actions

Push to `main` or trigger **Actions -> Build MyServer Android APK -> Run workflow**:

1. Runner installs JDK 17, Node 20, Rust stable + Android targets, Android NDK, and Tauri CLI v2.
2. Runs `cargo tauri android init --ci`, applies `android-overlay/` (`AndroidManifest.xml`, `MainActivity.kt`, `SyncthingService.kt`), and downloads official Syncthing binaries via `android-overlay/scripts/fetch-syncthing-android.sh`.
3. Builds the APK and uploads it to **Actions -> Artifacts** (`myserver-android-apk`).
4. Pushing a version tag (e.g. `git tag v2.5.1 && git push origin v2.5.1`) automatically creates a **GitHub Release** with the APK attached.

## Build Locally (Optional)

```bash
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
cargo install tauri-cli --version "^2" --locked
npm run tauri:android:init
npm run android:overlay
npm run fetch:syncthing
npm run tauri:android:build
```

## Local UI Preview (No Android SDK Required)

```bash
npm run dev
```

Open `http://127.0.0.1:4173` in a browser to test the Setup Wizard, Multi-Server Switcher, Native Syncthing view, Light/Dark themes, ID/EN languages, and responsive breakpoints (`360px`, `390px`, `820px`, `1440px`).
