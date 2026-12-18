# Building and releasing

## Requirements

* JDK 17 (only `javac`, `keytool` and the `java` runtime that `d8`/`apksigner` call)
* Android SDK with `platforms/android-34/android.jar` and `build-tools/34.0.0` or newer
  (`aapt2`, `d8`, `zipalign`, `apksigner`)

No Gradle, no AndroidX, no third-party libraries. The app compiles against `android.jar` alone and
the APK contains a single `classes.dex` of roughly 100 KB.

The manifest keeps its `package` attribute because `aapt2 link` needs it; that is also why the repo
does not ship a Gradle build (AGP 8+ rejects manifests that declare `package`). The script below is
the canonical, tested build.

## Build

```bash
export ANDROID_HOME=/path/to/android-sdk        # or set ANDROID_JAR / BUILD_TOOLS explicitly
bash tools/build-apk.sh                         # -> dist/SamDrop-1.0.0.apk
bash tools/build-apk.sh --version-name 1.1.0 --version-code 2
bash tools/build-apk.sh --debug                 # same pipeline, debug keystore
```

The pipeline is `aapt2 compile` → `aapt2 link` → `javac` → `d8` → zip `classes.dex` → `zipalign` →
`apksigner` (v1+v2+v3), and it ends by verifying the signature.

## Signing

* `keystore/samdrop-dev.jks` is a **development key** checked into the repository so that successive
  builds and CI produce upgrade-compatible APKs. Alias and passwords are the defaults in
  `tools/build-apk.sh` (`samdrop` / `samdrop`); override with `SAMDROP_KEYSTORE`,
  `SAMDROP_KEYSTORE_PASS`, `SAMDROP_KEY_ALIAS`.
* For anything beyond personal use, generate your own key and keep it out of Git.

## Tests

```bash
bash tools/test-protocol.sh     # binary formats on the JVM
bash tools/interop-test.sh      # real receiver vs. a Python AirDrop sender
```

Both need only a JDK and Python 3 — no device, no emulator.

## Continuous integration

`.github/workflows/build.yml` runs both suites and then builds the APK on `ubuntu-latest`, where the
Android SDK and build-tools are preinstalled, and uploads it as a workflow artifact.

## Installing the result

```bash
adb install -r dist/SamDrop-1.0.0.apk
```

or copy the APK to the phone and open it (allow installation from unknown sources).
