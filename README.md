# FerroStore TV

Standalone Android TV app store for Jio Set-Top Boxes (JHSB-series), built with Kotlin and Jetpack Compose for TV.

## Phase 1 — Loopback ADB PoC
- Pure-Kotlin loopback ADB client (`127.0.0.1:5555`) with persistent 2048-bit RSA keypair.
- Zero-copy streaming installs via `exec:pm install-write` + `pm install-commit` to bypass disabled stock `PackageInstaller` UIs.
- Automated R8-minified APK builds via GitHub Actions.

## License
Licensed under the **GNU Affero General Public License v3.0 (AGPL-3.0)**. See [LICENSE](LICENSE) for details.
