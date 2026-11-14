# Building FileXplorer

## Requirements

- JDK 17 (Gradle toolchain) — the Gradle daemon itself may run on 17 or 21.
- Android SDK with `platforms;android-37.0`, `build-tools;36.0.0`,
  `ndk;29.0.14206865` and `cmake;3.22.1`. Point `local.properties`
  (`sdk.dir=...`) or `ANDROID_HOME` at it.
- Python 3, GNU make, gcc and gawk (for the shell build, below).

## Modules

| Module | Purpose |
|---|---|
| `:app` | The application: Compose UI, filesystem backends (`fs/`), jobs (`jobs/`, `ops/`), workspace/tabs (`workspace/`), search, archives, editor, remote backends and the terminal integration. |
| `:terminal` | Terminal emulator and renderer (vendored from Termux, Apache-2.0), the PTY JNI bridge (`src/main/cpp/pty.c`), the terminal view and extra keys. |
| `:shell-runtime` | Packages the zsh binary built by `shell-runtime/tools/build_zsh.py`. |

## The packaged shell

`shell-runtime/tools/build_zsh.py` downloads (or reuses from
`shell-runtime/build/downloads/`) the pinned upstream archives, verifies their
SHA-256, builds ncurses 6.6 (terminfo library only) and an unmodified zsh 5.9.2 with
the NDK for `aarch64-linux-android35`, and emits:

- `build/zsh/jniLibs/arm64-v8a/libfilexplorer_zsh.so` — the zsh executable. Android
  installs it into the app's read-only `nativeLibraryDir`, from which it is executed.
- `build/zsh/assets/filexplorer-shell/` — compiled terminfo for `xterm-256color`
  (an entry authored to match the bundled emulator) and licence notices.

Gradle runs the script automatically before building `:shell-runtime`.

## Commands

```bash
./gradlew :app:assembleDebug            # debug APK
./gradlew :app:testDebugUnitTest :terminal:testDebugUnitTest
```

Release builds require the signing variables used by CI (`FILEXPLORER_SIGNING_STORE`,
`FILEXPLORER_SIGNING_STORE_PASSWORD`, `FILEXPLORER_SIGNING_ALIAS`,
`FILEXPLORER_SIGNING_KEY_PASSWORD`).

## CI and releases

`.github/workflows/main-apk.yml` runs unit tests for every push and pull request.
On `main` it builds the release APK signed with the project key (held only in
encrypted repository secrets), verifies package id, version code, signing certificate
(against `distribution-signing.json`), ABI and 16 KiB alignment, and publishes a GitHub
release `main-<versionCode>` containing `filexplorer-arm64-v8a.apk` and `SHA256SUMS`.
Version codes increase with every run (`100000 + run × 100 + attempt`).
