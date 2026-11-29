<!--suppress HtmlDeprecatedAttribute -->
<div align="center">
    <img src="assets/icon.svg" width="150" alt="Volt Check app icon">
    <h1>Volt Check</h1>
</div>

**Volt Check** is a minimal, local-only Android app that reads the live voltage
and temperature from an intAct **Battery Guard** car-battery monitor over
Bluetooth LE. It supports Android 16 (API 36) and newer.

I built this as a personal research project, because the vendor's app
doesn't work on the AOSP fork I run.

## What it does

- Scans for the `Battery Guard` by device name.
- Connects to the device over Bluetooth LE.
- Displays the battery's live voltage and temperature.

The app never uses the internet.

## Install a release

Install the release APK from the
[releases](https://github.com/jcmuel/volt-check/releases) page, or via
[Obtainium](https://github.com/ImranR98/Obtainium) by adding this
repository as a source.

## Verify a release

[VERIFYING.md](VERIFYING.md) explains how to check the release APK's
SHA-256 fingerprint and signature, and how to compare the signed APK
with the unsigned artifact built in GitHub Actions.

## Install from source

The toolchain (JDK + Gradle) is pinned in `mise.toml`. Install it, then run the
checks and build the APK:

```bash
mise install
mise x -- gradle check assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Permissions

- `BLUETOOTH_SCAN` / `BLUETOOTH_CONNECT`

The app does not request location access.

## Vibe-coded

This project is vibe-coded: an AI agent wrote the source, and it has not been
independently reviewed by a human. Each commit carries a `Co-Authored-By`
trailer documenting the harness and model used.

To keep quality in check despite that, the project is gated by automated
checks that run on every commit and in CI:

- **Unit tests with a 95% line-coverage gate** — the build fails if coverage drops (kover). Tests run under Robolectric (including Compose UI tests); there are no instrumented tests.
- **Android Lint** — the build fails on Lint errors.
- **ktlint** for formatting.
- **detekt** for static analysis.
- **Dependency locking** — resolved versions and artifact hashes are pinned in the repo.
- **Trivy** scanning the locked dependencies for known CVEs in CI.

On top of that, IDE inspections from **IntelliJ IDEA** are checked on every
commit (via its MCP tooling), and **SonarQube for IDE** analysis is run
manually before releases.

If you spot a problem, please open an issue or PR.
