# Native builds

One CMake project produces all six JNI libraries. Two entry points drive it:

- **Maven** drives the **host** build directly. `native/pom.xml` runs `cmake --preset host-<platform>`, installs into `native/target/native-install`, and packages the host classifier JAR. `mvn package` / `mvn verify` / `mvn install` need no Python, no Docker, and no NDK.
- **`native/scripts/build_native.py`** is thin cross-build glue that runs the same CMake project for any single target or `--all` six targets (using Docker for Linux and Windows, and the host toolchain for macOS and Android), verifies each binary's baseline and JNI exports, and stages the outputs into `.build/staged/`.

Maven packages `.build/staged/` directly via standard Maven plugins (`maven-enforcer-plugin`, `maven-resources-plugin`, `maven-jar-plugin`) when `-Pdistribution` or `-Pandroid` is active: Maven never calls Python, and Python never packages JARs or AARs.

## Layout

| Path | Role |
| --- | --- |
| `CMakeLists.txt` | The entire native build: resolves the pinned quiche source, drives Cargo for the static archive, compiles and links the JNI library, and installs the binary and `build-info.json` |
| `CMakePresets.json` | One preset per target (`host-macos-arm64`, `host-linux-amd64/arm64`, `android-arm64`, `windows-amd64/arm64`) |
| `platforms.json` | Single platform matrix (id, Rust triple, classifier, library name, machine type, JNI platform, baseline, Android ABI) |
| `quiche.json` | Upstream pin: tag, archive SHA-256, header SHA-256, Cargo features |
| `toolchains.json` | Minimum tool versions for `scripts/check_toolchain.py`, Docker image prefixes, Windows SDK/CRT selectors, Android API/NDK settings |
| `cmake/` | Toolchain files, build-time helpers (`generate_macos_exports.cmake`), and templates (`Cargo.toml.in`, `build-info.json.in`) |
| `src/main/c/` | JNI layer; `boson_quiche.c` includes `generated.inc` from `codegen/` |
| `src/test/c/` | Isolated loader test fixtures compiled when `BOSON_TEST_NATIVES=ON` (`--test-natives`) |
| `docker/` | `Dockerfile.linux` (AlmaLinux 8.10, glibc 2.28 baseline) and `Dockerfile.windows` (Ubuntu 24.04, LLVM 20, cargo-xwin) |
| `scripts/` | Cross-build Python glue (`build_native.py`, `native_config.py`, `native_toolchains.py`, `buildlog.py`) |
| `notices/` | Committed third-party license notices packaged into every JAR and AAR |

## How cross-builds work

1. **Preflight (once):** Run `python3 scripts/check_toolchain.py --mode cross-build` to confirm local tools, NDK, and Docker images are installed. Build scripts do not repeat environment audits.
2. **Upstream source:** `quiche-<tag>.tar.gz` is downloaded once into `.build/downloads/`, verified against `quiche.json`, and extracted to `.build/sources/quiche-<tag>/` (or supplied with `--source`).
3. **CMake + Cargo:** Each target uses a persistent incremental build tree (`.build/native/<target>/` locally, or `/cache/build/<target>/` inside the named Docker volume `boson-quiche-<family>-cache-<arch>`). CMake drives `cargo [xwin] rustc --release --locked` and links `boson_quiche`.
4. **Baseline & export check:** Right after CMake installs each binary, `build_native.py` verifies:
   - Exact exported JNI symbols matching `api/src/main/java/io/bosonnetwork/quiche/Native.java`
   - Embedded binding version matching `pom.xml`
   - Architecture and baseline:
     - Linux: `glibc <= 2.28`, static `libstdc++` and `libgcc`
     - macOS: `arm64`, minimum deployment target `<= 11.0`
     - Android: `aarch64`, 16 KB `PT_LOAD` alignment (`API 33`)
     - Windows: PE32+ `amd64`/`arm64`, Windows 10 subsystem, static CRT
5. **Staging:** Verified outputs land in a single layout consumed by Maven:

```text
.build/staged/
  native/<classifier>/<library>
  native/<classifier>/build-info.json
  android/arm64-v8a/libboson_quiche.so
  android/build-info.json
  test-libraries/
```

## Commands

```sh
python3 native/scripts/build_native.py --target macos-arm64          # one target
python3 native/scripts/build_native.py --target linux-arm64 --linux-docker
python3 native/scripts/build_native.py --target android-arm64
python3 native/scripts/build_native.py --all                         # all six targets
python3 native/scripts/build_native.py --update-lock                 # refresh native/Cargo.lock
python3 native/scripts/build_native.py --update-notices              # refresh native/notices/
```

## Caches and cleanup

| Location | Content |
| --- | --- |
| `.build/downloads`, `.build/sources` | Cached upstream quiche archive and extracted source |
| `.build/cache` | Host Cargo home directories |
| `.build/native/<target>` | Incremental build/install tree (or exported Docker install tree) |
| `.build/staged` | Staged native binaries and host loader test fixtures for Maven |

`rm -rf .build` discards local build outputs safely without affecting Docker cache volumes (`boson-quiche-linux-cache-arm64`, `boson-quiche-linux-cache-amd64`, `boson-quiche-windows-cache-<host-arch>`).

## Related

- [`codegen/README.md`](../codegen/README.md) - offline API code generation.
- [`../README.md`](../README.md) - project overview and build instructions.
- [`../RELEASING.md`](../RELEASING.md) - multi-platform distribution and Maven Central deployment.
