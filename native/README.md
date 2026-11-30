# Native builds

One CMake project produces the six JNI libraries. Two entry points drive it:

- **Maven** builds the **host** target only. `native/pom.xml` runs
  `cmake --preset host-<platform>`, installs into `native/target/native-install`
  and lets the `jar`/`aar` plugins package the result. `mvn verify` therefore
  needs no Docker and no NDK.
- **`native/scripts/build_native.py`** builds any single target or, with
  `--all`, all six. Cross targets run inside the pinned builder containers; the
  Android library uses the host's NDK.
- **`scripts/build_all.py --targets all`** is the release entry point: it calls
  `build_native.py` per target, runs `mvn -Pdistribution clean verify`, the Linux
  runtime suites and the artifact checks, and records the evidence.

`native/scripts/package_artifacts.py` is the seam between the two: it validates
cached libraries against the current sources and copies them into a Maven
`target/` directory. Maven never compiles a cross target, and Python never
packages a JAR.

## Layout

| Path | Role |
| --- | --- |
| `CMakeLists.txt` | The whole native build: resolves the pinned source, builds the Rust archive through Cargo, links the JNI layer, installs and describes the result |
| `CMakePresets.json` | One preset per target (`host-macos-arm64`, `host-linux-amd64/arm64`, `android-arm64`, `windows-amd64/arm64`); selects the toolchain file and the `BOSON_*` cache variables |
| `platforms.json` | The single platform matrix: id, Rust triple, classifier, library name, machine type, JNI platform, baseline, Android ABI |
| `quiche.json` | The upstream pin: tag, archive checksum, header checksum, Cargo features |
| `toolchains.json` | Minimum Rust/CMake versions, builder image names, Windows SDK/CRT selectors, minimum NDK revision and API level |
| `cmake/` | Toolchain files, build-time helpers (`generate_macos_exports.cmake`) and templates: `Cargo.toml.in` for the driver crate, `build-info.json.in` for the installed manifest |
| `src/main/c/` | The JNI layer; `boson_quiche.c` includes `generated.inc` from `codegen/` |
| `src/test/c/` | Loader fixtures for the negative tests that `--test-natives` compiles |
| `docker/` | `Dockerfile.linux` (AlmaLinux 8.10, glibc 2.28 baseline) and `Dockerfile.windows` (Ubuntu 24.04, LLVM 20, cargo-xwin) |
| `scripts/` | The Python tooling described below |
| `notices/` | Committed per-dependency licences that travel inside the JAR/AAR |

## `scripts/`

| File | Role |
| --- | --- |
| `build_native.py` | Resolves inputs, builds, inspects and stages one target; also `--update-lock`, `--update-notices` and `--validate-only` |
| `native_config.py` | `ROOT`, the platform matrix, the pin checks, source download/extraction, digests, `cmake_identity()`, the per-target build lock |
| `native_toolchains.py` | Builder image identity, Windows SDK/CRT preparation, NDK discovery, Rust version gate, archive inspection, licence collection |
| `package_artifacts.py` | Validates staged libraries and stages them for Maven (`validate`, `desktop`, `android`) |
| `test_runtime.py` | Runs the 47-case JNI suite against a staged library in a container or on an emulator |
| `native_copyright.py` | Renders `../LICENSE` as the comment block generated sources carry |
| `buildlog.py` | Console output for every script |


## The build, step by step

1. **Inputs and identity.** `build_native.py` reads `platforms.json`,
   `toolchains.json` and the pin, resolves the builder (host compiler versions or
   the Docker image id plus the Dockerfile hash) and assembles the input dict:
   target spec, quiche pin, Cargo lockfile, CMake recipe (`cmake_identity()`),
   the JNI sources and `Native.java`, the toolchain selector and the builder.
   Its hash names the build directory (`.build/native/<target>/<identity>`, or
   `/cache/build/<target>/<identity>` in a container), so a recipe change can
   never reuse a stale CMake cache.

2. **Upstream source.** The archive named by `quiche.json` is downloaded once to
   `.build/downloads`, verified against `archive_sha256` and extracted to
   `.build/sources/quiche-<tag>`. CMake performs the same steps when Maven runs
   without `-Dquiche.source=...`, and both sides check the extracted
   `quiche/include/quiche.h` against `header_sha256`.

3. **Rust.** CMake drives `cargo [xwin] rustc --release --locked --target <triple>` on a
   generated driver crate that re-exports quiche; the archive lands in
   `<build>/rust/<triple>/release/`. For Windows targets, Python only provisions
   the Windows SDK and bootstraps cargo-xwin's CMake toolchain file before
   handing the build to CMake (`-DBOSON_CARGO_SUBCOMMAND=xwin`). Cargo decides
   its own staleness, so CMake does not track the archive timestamp.

4. **C and JNI.** `add_library(boson_quiche SHARED src/main/c/boson_quiche.c)`
   compiles the JNI layer together with `generated.inc`, links the Rust archive
   and the platform libraries, and applies the target link options: a version
   script that exports only `JNI_OnLoad`, `JNI_OnUnload` and
   `Java_io_bosonnetwork_quiche_Native_*`, `-z defs`, and
   `-Wl,-z,max-page-size=16384` on Android so the library satisfies the 16 KB
   page rule.

5. **Inspection.** The staged archive's machine type and FFI symbols are checked
   with the `llvm-tools` binaries, Windows additionally links a C-API smoke
   binary, and the shared library's exports are compared with the declarations in
   `api/src/main/java/io/bosonnetwork/quiche/Native.java`.

6. **Staging.** The result is written atomically to
   `.build/staged/<target>/jni/`:

   ```
   libboson_quiche.<ext>   the shared library
   build.json              schema, target, the full input dict, file hashes,
                           machine list, exported symbols
   licenses/               licence files collected from the Rust dependencies
   ```

   `--stage archive` stages the static archives instead, and `--test-natives`
   adds the loader fixtures under `test-libraries/`.

## The Maven seam

`package_artifacts.py` runs in three places:

| Call | Phase | Effect |
| --- | --- | --- |
| `validate --distribution true` (root POM, `distribution` profile) | `validate` | Fails fast unless all six staged libraries match the current sources and recipe |
| `desktop --output target/native-resources --distribution true` (`native/pom.xml`) | `prepare-package` | Places five desktop libraries plus `build.json` and the notices where `maven-jar-plugin` can pack them |
| `android --output target/aar-contents` (`android/pom.xml`) | `prepare-package` | Places the Android library, manifest, ProGuard rules and notices into the AAR contents |

`validate(target)` is what makes the second and third call safe: it re-reads
`build.json`, re-checks its own hashes, recomputes every input against the working
tree (pin, features, Cargo lock, CMake recipe, JNI sources, `Native.java`,
toolchains), and reads the binary header to confirm the real architecture. A
library built from a different recipe is rejected, never packaged.

## Runtime tests

`test_runtime.py --target <linux-amd64|linux-arm64|android-arm64>` copies the
staged library into a container or emulator run, executes the JNI/loader
cases, and writes `.build/runtime-tests/<target>/result.json` with the status,
binding version and ABI, native hash and test count. `build_all.py` turns that
file into runtime evidence; `mvn verify` covers the host target through Surefire.

## Host and container builds

| Target | Where it runs | Requirements |
| --- | --- | --- |
| `macos-arm64` | host, Apple Silicon | Xcode tools, CMake, Rust with `llvm-tools` |
| `android-arm64` | host | The same plus an NDK at or above `toolchains.json` |
| `linux-amd64`, `linux-arm64` | the matching Linux host, or `boson-quiche-toolchain:linux-<arch>` | A direct Linux build needs gcc and the platform libraries. Docker is used on macOS and when `--linux-docker` is set |
| `windows-amd64`, `windows-arm64` | `boson-quiche-toolchain:windows-<host-arch>` on macOS or Linux | Docker engine and the image matching the host architecture (`windows-arm64` on Apple Silicon / Linux arm64, `windows-amd64` on Linux amd64); the Windows SDK and CRT are prepared inside the container volume |

A container receives exactly five mounts: the extracted source (read-only), the
output directory (read-write), `native/` (read-only), `LICENSE` (read-only, the
generated driver crate quotes it) and the single `Native.java` whose declarations
the export check reads. Everything heavy stays in the named cache volume
`boson-quiche-<family>-cache-<arch>`, which also survives `rm -rf .build`.

## Commands

```sh
python3 native/scripts/build_native.py --target macos-arm64          # one target
python3 native/scripts/build_native.py --all                          # all six, staged as JNI libraries
python3 native/scripts/build_native.py --target linux-arm64 --stage archive
python3 native/scripts/build_native.py --target macos-arm64 --test-natives
python3 native/scripts/build_native.py --target macos-arm64 --validate-only
python3 native/scripts/build_native.py --target macos-arm64 --update-lock
python3 native/scripts/build_native.py --update-notices

python3 native/scripts/package_artifacts.py validate --distribution true
python3 native/scripts/test_runtime.py --target linux-arm64
python3 scripts/build_all.py --targets all                           # the release path
```

`--validate-only` re-checks a staged target without compiling, which is what
`build_all.py --reuse` uses. `--update-lock` and `--update-notices` are
maintenance commands, run by hand after an upstream bump.
`build_all.py` selects the Docker builders for Linux staging and runtime checks,
including on Linux hosts. Local `mvn verify` uses the host toolchain.

## Caches and cleanup

| Location | Content |
| --- | --- |
| `.build/sources`, `.build/downloads` | Extracted and archived upstream source |
| `.build/cache` | Host Cargo home directories |
| `.build/native/<target>/<identity>` | Per-identity build and install tree |
| `.build/staged/<target>` | The staged libraries and their `build.json` |
| `.build/validation`, `.build/runtime-tests`, `.build/qualification` | Evidence |
| `.build/locks` | The per-target build lock |

`rm -rf .build` is always safe: it discards generated files only. The next build
uses the toolchains already installed and re-fetches the pinned source; it never
installs a toolchain. Docker volumes are not affected and keep incremental work.

## Toolchain boundary

`scripts/check_toolchain.py` is the only thing that inspects the machine, and it
only reports. A person or CI prepares the toolchains; a build uses what is
installed or stops with the name of what is missing. No build step downloads a
compiler, an SDK or an NDK, and no step fills a cache behind the user's back.

## Build identity and validation

Every staged library carries `build.json` with the complete input dict and the
hashes of its own files. `identity(inputs)` names its build directory, and
`package_artifacts.validate()` recomputes the same values whenever a library is
about to be packaged. That is what allows `--prebuilt`, `mvn -Pdistribution` and
the release scripts to trust `.build/staged` without rebuilding: a library built
from a different pin, toolchain or CMake recipe is rejected instead of shipped.

## Related

- [`codegen/README.md`](../codegen/README.md) - the generated API surface that
  this build compiles.
- [`../README.md`](../README.md) - user-facing build instructions.
- [`../RELEASING.md`](../RELEASING.md) - how a validated build becomes a signed
  release.
