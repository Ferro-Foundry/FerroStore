# FerroStore TV

High-efficiency, Rust-powered Android TV app store for Jio Set-Top Boxes (JHSB-series).

## Architecture (`Ferro-Foundry` Hybrid)
- **Native Rust Core (`ferrocore` → `libferrocore.so`):**
  - Pure-Rust loopback ADB engine (`127.0.0.1:5555`) with persistent RSA-2048 auth, zero-copy `exec:pm install-write` streaming, atomic multi-APK split installs (`.apks` / `.xapk` / `.apkm`), silent uninstall, and force-stop.
  - Constant-memory streaming F-Droid `index-v2.json` parser (`serde::de::Visitor` over `ureq` + `rustls` + gzip) — parses 45 MB catalogs in ~1–2 MB RAM with zero GC pauses.
  - GitHub Releases tracker (`SmartTube`, `Jellyfin TV`, `Nova Video Player`, `TV Bro`, `Aerial Views`, `LocalSend`, `Obtainium` + custom `owner/repo`) with ABI/Leanback scoring.
  - Streaming SHA-256 verification and Aurora anonymous dispenser handshake.
- **Featherweight Native Android TV Shell:**
  - Zero Jetpack Compose, zero Coil, zero Coroutines bloat — only `androidx.recyclerview` + OS-native SQLite.
  - Hardware-accelerated 60 fps D-Pad focus transitions (`ViewPropertyAnimator` + `.withLayer()` on `RenderThread`, 0% GPU redraws when idle).
  - Minimal RAM (~20–30 MB idle) and ultra-small R8-minified APK.

## CI Builds & Release Signing
Push to `main` to cross-compile `libferrocore.so` (`arm64-v8a` + `armeabi-v7a`) via `cargo-ndk` and assemble the R8-minified APK.
Optional GitHub Actions Secrets for production signing:
- `KEYSTORE_BASE64`
- `KEYSTORE_PASSWORD`
- `KEY_ALIAS`
- `KEY_PASSWORD`

Push a `v*` tag to publish a GitHub Release automatically.

## License
Licensed under the **GNU Affero General Public License v3.0 (AGPL-3.0)**. See [LICENSE](LICENSE) for details.
