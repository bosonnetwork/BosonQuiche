# Releasing BosonQuiche

BosonQuiche uses a four-stage build workflow with strict tool boundaries:

1. **Code Generation (offline):** `python3 codegen/generate_api.py` (only when bumping upstream `quiche`).
2. **JNI Build (CMake + Python cross-build glue):** `python3 native/scripts/build_native.py --all` cross-builds all six targets into `.build/staged/` and checks each binary against its platform baseline (`glibc 2.28`, `macOS 11`, `Android API 33` with 16 KB alignment, `Windows 10` with static CRT) and exported JNI symbols.
3. **Java Build (Maven):** `mvn -Pdistribution install` packages and verifies all four modules (15 artifacts: 4 POMs, API JAR/sources/JavaDoc, 5 desktop classifier JARs, Android AAR/sources/JavaDoc) and installs them into the local Maven repository.
4. **Deploy (Maven):** `mvn -Pdistribution deploy` signs the full distribution with GPG and uploads one deployment to Maven Central (`autoPublish=false`, `waitUntil=validated`).

## Prerequisites

Use Maven 3.9.2+ for Central Portal publishing, a configured GPG signing key, and a `central` server entry in `~/.m2/settings.xml`.

Verify the cross-build environment once before building:

```sh
python3 scripts/check_toolchain.py --mode cross-build
```

`check_toolchain.py` only reports; it never installs tools. See [README.md](README.md) for Docker image and NDK setup commands.

## Release steps

### 1. Set the release version

For upstream quiche `0.30.1`, binding releases use `0.30.1.1`, `0.30.1.2`, etc. Update the version in the root `pom.xml` and the `<parent><version>` in `native/pom.xml`, `api/pom.xml`, and `android/pom.xml` (for example with `mvn versions:set -DnewVersion=0.30.1.1 -DgenerateBackupPoms=false`).

Keep `quiche.version` aligned with `native/quiche.json`, and leave `quiche.binding.abi` unchanged unless the JNI contract changes. Because native libraries embed the binding version, rebuild the native targets after changing the version.

### 2. Cross-build all six native targets

```sh
python3 native/scripts/build_native.py --all
```

This builds `linux-amd64`, `linux-arm64`, `macos-arm64`, `android-arm64`, `windows-amd64`, and `windows-arm64` via CMake (using Docker for Linux and Windows, and the local host toolchain for macOS and Android), verifies each binary's architecture, exported JNI symbols, embedded binding version, and platform baseline, and stages the outputs under `.build/staged/`.

### 3. Local install or dry-run bundle (optional)

Install the complete distribution into `~/.m2/repository` for local consumer testing:

```sh
mvn -Pdistribution install
```

Pass `-Dgpg.skip=true` if you want an unsigned local install without GPG.

To rehearse GPG signing and Maven Central bundle assembly without uploading:

```sh
mvn -Pdistribution deploy -Dcentral.skipUpload=true
```

This writes the signed bundle to `target/central-publishing/central-bundle.zip`.

### 4. Deploy to Maven Central

```sh
mvn -Pdistribution deploy
```

Maven runs the full four-module build, executes the host JNI test suite with `-Xcheck:jni`, builds strict JavaDoc and sources, signs all artifacts with GPG, and uploads one deployment to the [Central Portal](https://central.sonatype.com/publishing/deployments). Because `autoPublish` is `false`, finish publication manually in the Portal after reviewing the validated deployment.

### 5. Bump back to the next `-SNAPSHOT`

After tagging and releasing, advance the POM versions to the next `-SNAPSHOT` (for example `0.30.1.2-SNAPSHOT`).
