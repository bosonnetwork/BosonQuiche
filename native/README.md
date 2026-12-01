# Native Builds

A single CMake project (`native/CMakeLists.txt`) compiles the Rust `quiche`
static library (with BoringSSL) via Cargo and links the C JNI wrapper
(`boson_quiche`) for all six targets.

- **Local host builds (`mvn package` / `mvn verify` / `mvn install`):**
  `native/pom.xml` invokes CMake directly using the host preset and packages the
  host classifier JAR. No Python, Docker, or Android NDK is needed.
- **Cross-builds (`native/scripts/build_native.py`):** Thin Python glue that
  drives the same CMake project for one target or `--all` six targets (natively
  on the host for macOS/Android, inside Docker containers for Linux/Windows),
  verifies each binary against its platform baseline and JNI exports, and stages
  the outputs into `.build/staged/` for `mvn -Pdistribution` or `mvn -Pandroid`.

## One-Time Toolchain Setup

For cross-building all six targets (for example on Apple Silicon macOS):

1. Install the Rust `llvm-tools` component and Android target:

   ```sh
   rustup component add llvm-tools
   rustup target add aarch64-linux-android
   ```

2. Install an Android NDK at or above the minimum in `native/toolchains.json`
   (via Android Studio / `sdkmanager`, or set `ANDROID_NDK_HOME`).

3. Build the reusable Docker toolchain images:

   ```sh
   # On an amd64 Linux host, use --platform linux/amd64 and tag :windows-amd64.
   docker buildx build --platform linux/arm64 -f native/docker/Dockerfile.windows \
       -t boson-quiche-toolchain:windows-arm64 --load native/docker
   docker buildx build --platform linux/arm64 -f native/docker/Dockerfile.linux \
       -t boson-quiche-toolchain:linux-arm64 --load native/docker
   docker buildx build --platform linux/amd64 -f native/docker/Dockerfile.linux \
       -t boson-quiche-toolchain:linux-amd64 --load native/docker
   ```

4. Confirm everything is in place:

   ```sh
   python3 scripts/check_toolchain.py --mode cross-build
   ```

## Cross-Build Commands

```sh
# Build all six targets (also stages host loader fixtures for `mvn -Pdistribution verify`)
python3 native/scripts/build_native.py --all

# Build a single target
python3 native/scripts/build_native.py --target macos-arm64
python3 native/scripts/build_native.py --target android-arm64
python3 native/scripts/build_native.py --target linux-arm64 --linux-docker
python3 native/scripts/build_native.py --target linux-amd64 --linux-docker
python3 native/scripts/build_native.py --target windows-amd64
python3 native/scripts/build_native.py --target windows-arm64

# Use an existing local quiche checkout instead of downloading the tarball
python3 native/scripts/build_native.py --all --source /absolute/path/to/quiche

# Build isolated loader test fixtures alongside a single target
python3 native/scripts/build_native.py --target macos-arm64 --test-natives
```

You can also invoke CMake directly without Maven or Python for host development:

```sh
cd native
cmake --preset host-macos-arm64 -DBOSON_BINDING_ABI=1 -DBOSON_BINDING_VERSION=0.30.1.1-SNAPSHOT
cmake --build target/cmake --parallel 4
```

## Baseline and Export Verification

Immediately after CMake installs each binary, `build_native.py` verifies:

- **JNI exports:** exact match against `static native` declarations in
  `api/src/main/java/io/bosonnetwork/quiche/Native.java` plus `JNI_OnLoad` and
  `JNI_OnUnload` (no leaked quiche/BoringSSL symbols).
- **Binding version:** the compiled binary embeds the version from `pom.xml`.
- **Architecture and platform baseline:**
  - **Linux (`linux-amd64`, `linux-arm64`):** ELF64 `x86_64`/`aarch64`, max
    `GLIBC_*` symbol `<= 2.28`, statically linked `libstdc++` and `libgcc`,
    stripped release binary.
  - **macOS (`macos-arm64`):** Mach-O `arm64`, minimum deployment target
    `<= 11.0`.
  - **Android (`android-arm64`):** ELF64 `aarch64`, `PT_LOAD` segment alignment
    `>= 16 KB` (`API 33`), stripped release binary.
  - **Windows (`windows-amd64`, `windows-arm64`):** PE32+ `amd64`/`arm64`,
    Windows 10 OS/subsystem baseline, static CRT (no dynamic `vcruntime`,
    `ucrtbase`, or `msvcp` imports).

## Staging Layout and Caches

Verified cross-build outputs are staged in a flat layout consumed directly by
Maven (`-Pdistribution` and `-Pandroid`, overrideable via `-Dnative.staged.dir`):

```text
.build/staged/
  native/
    linux-x86_64/libboson_quiche.so
    linux-aarch64/libboson_quiche.so
    macos-aarch64/libboson_quiche.dylib
    windows-x86_64/boson_quiche.dll
    windows-aarch64/boson_quiche.dll
  android/
    arm64-v8a/libboson_quiche.so
  test-libraries/
```

Incremental build trees and caches:

| Location | Contents |
| --- | --- |
| `.build/downloads/`, `.build/sources/` | Cached upstream quiche archive and extracted source |
| `.build/cache/` | Host Cargo home cache |
| `.build/native/<target>/` | Incremental local build/install tree (or exported Docker install tree) |
| `.build/staged/` | Verified binaries ready for Maven packaging |
| Docker volumes `boson-quiche-{linux,windows}-cache-{arm64,amd64}` | Persistent Cargo, CMake, and Windows xwin SDK caches for container builds |

`rm -rf .build` safely resets all local generated files without deleting Docker
volumes. To reset a Docker build cache volume, run `docker volume rm <volume>`.

## Directory Layout

| Path | Role |
| --- | --- |
| `CMakeLists.txt` | Full native build (source download/check, Cargo `quiche_ffi`, JNI library, install layout) |
| `CMakePresets.json` | Target presets (`host-macos-arm64`, `host-linux-amd64/arm64`, `android-arm64`, `windows-amd64/arm64`) |
| `platforms.json` | Single platform matrix shared by CMake and Python |
| `quiche.json` | Pinned upstream quiche tag, archive/header SHA-256, and Cargo features |
| `toolchains.json` | Minimum tool versions for `check_toolchain.py`, Docker image prefixes, Windows SDK/CRT selectors, Android API/NDK settings |
| `Cargo.lock` | Locked Rust dependency graph |
| `cmake/` | Android toolchain file, macOS export-list script, and templates (`Cargo.toml.in`, `build-info.json.in`) |
| `docker/` | `Dockerfile.linux` (AlmaLinux 8.10, glibc 2.28) and `Dockerfile.windows` (Ubuntu 24.04, LLVM 20, cargo-xwin) |
| `src/main/c/` | JNI C implementation (`boson_quiche.c`, `h3.inc`, `logging.inc`, generated `generated.inc`) |
| `src/test/c/` | Isolated loader test fixtures compiled when `--test-natives` is set |
| `scripts/` | Cross-build glue (`build_native.py`, `native_config.py`, `native_toolchains.py`, `buildlog.py`) |
| `notices/` | Committed third-party license notices packaged into JARs and AAR |

## Maintenance (Upstream `quiche` Bumps)

After updating `native/quiche.json`, `codegen/quiche.h`, and `pom.xml`:

```sh
python3 native/scripts/build_native.py --update-lock     # refresh native/Cargo.lock
python3 native/scripts/build_native.py --update-notices  # refresh native/notices/
```
