# Releasing BosonQuiche

BosonQuiche releases follow a straightforward four-stage pipeline:

1. **Code Generation (offline, only on upstream `quiche` bumps):** `python3 codegen/generate_api.py`
2. **Native Cross-Build (CMake + Python glue):** `python3 native/scripts/build_native.py --all`
3. **Distribution Verification & Local Install (Maven):** `mvn -Pdistribution install`
4. **Deploy to Maven Central (Maven):** `mvn -Pdistribution deploy`

Maven handles Java compilation, host JNI testing (`-Xcheck:jni`), packaging of
all 15 artifacts (4 POMs, API JAR/sources/JavaDoc, 5 desktop classifier JARs,
and Android AAR/sources/JavaDoc), GPG signing, and Central Portal upload with no
Python callbacks.

## Prerequisites

- **Maven 3.9.2+** (required by `central-publishing-maven-plugin`)
- A configured **GPG signing key**
- A `central` server entry in `~/.m2/settings.xml` (for `deploy`)
- Cross-build toolchains installed (Docker images for Linux/Windows, Android NDK,
  Rust `aarch64-linux-android` target and `llvm-tools`). See
  [native/README.md](native/README.md#one-time-toolchain-setup) for setup commands.

Check that everything is ready before starting:

```sh
python3 scripts/check_toolchain.py --mode cross-build
```

`check_toolchain.py` only inspects the machine and reports missing items; it
never installs anything.

## Release Steps

### 1. Set the release version

Versions use `<quiche-version>.<release>` (for example `0.30.1.1`). Update the
version in all four POMs (`pom.xml`, `native/pom.xml`, `api/pom.xml`,
`android/pom.xml`):

```sh
mvn versions:set -DnewVersion=0.30.1.1 -DgenerateBackupPoms=false
```

Keep `quiche.version` aligned with `native/quiche.json`, and only increment
`quiche.binding.abi` when the JNI binary contract changes.

### 2. Cross-build all six native libraries

Because the binding version is compiled into every native library, always build
after setting the release version:

```sh
python3 native/scripts/build_native.py --all
```

This builds all six targets (`linux-amd64`, `linux-arm64`, `macos-arm64`,
`android-arm64`, `windows-amd64`, `windows-arm64`), checks each binary's
architecture, exported JNI symbols, embedded binding version, and target
baseline (`glibc 2.28`, `macOS 11.0`, `Android API 33` with 16 KB alignment,
`Windows 10` with static CRT), and stages the outputs under `.build/staged/`.

### 3. Verify locally (optional)

Install the full distribution into `~/.m2/repository` to test with downstream
projects:

```sh
mvn -Pdistribution install
```

Add `-Dgpg.skip=true` for an unsigned local install without GPG.

To rehearse GPG signing and inspect the Maven Central bundle without uploading:

```sh
mvn -Pdistribution deploy -Dcentral.skipUpload=true
```

This writes the signed bundle to `target/central-publishing/central-bundle.zip`.

### 4. Deploy to Maven Central

```sh
mvn -Pdistribution deploy
```

Maven builds all four modules, runs the host JNI test suite with `-Xcheck:jni`,
generates strict JavaDoc and source archives, signs all artifacts with GPG, and
uploads one deployment to the
[Central Portal](https://central.sonatype.com/publishing/deployments).

Because `autoPublish` is set to `false` and `waitUntil` is `validated`, review
the validated deployment in the Central Portal and click **Publish** to release.

### 5. Tag and bump to the next `-SNAPSHOT`

```sh
git tag -a v0.30.1.1 -m "Release 0.30.1.1"
mvn versions:set -DnewVersion=0.30.1.2-SNAPSHOT -DgenerateBackupPoms=false
```
