# Boson Quiche

Standalone Maven/JNI bindings for Cloudflare quiche 0.30.1. No Boson, Netty,
Vert.x, ice4j or other Java runtime dependencies are required. The library owns
no sockets, threads or event loops. QUIC and HTTP/3 are both available; HTTP/3
is optional for applications.

## Maven artifacts

All artifacts use the same binding version, currently `0.30.1.1-SNAPSHOT`.
The first three version components identify the upstream quiche release; the
fourth is the BosonQuiche release number.

| Artifact | Packaging | Contents |
| --- | --- | --- |
| `io.bosonnetwork:boson-quiche-parent` | POM | Independent project parent |
| `io.bosonnetwork:boson-quiche` | JAR | Java API and loader; sources and JavaDoc attachments |
| `io.bosonnetwork:boson-quiche-native` | Classified JARs | One desktop native library per classifier |
| `io.bosonnetwork:boson-quiche-android` | AAR | Android ARM64 library and consumer keep rules; depends on the API |

For a desktop JVM, select the API and a native classifier explicitly:

```xml
<dependency>
    <groupId>io.bosonnetwork</groupId>
    <artifactId>boson-quiche</artifactId>
    <version>0.30.1.1-SNAPSHOT</version>
</dependency>
<dependency>
    <groupId>io.bosonnetwork</groupId>
    <artifactId>boson-quiche-native</artifactId>
    <version>0.30.1.1-SNAPSHOT</version>
    <classifier>macos-aarch64</classifier>
    <scope>runtime</scope>
</dependency>
```

Available desktop classifiers are `linux-x86_64`, `linux-aarch64`,
`macos-aarch64`, `windows-x86_64` and `windows-aarch64`. Multiple classifiers
can coexist on the classpath; their native resources, notices and metadata
have distinct paths. The API POM does not select a native platform.

Android applications use an ordinary transitive AAR dependency:

```groovy
dependencies {
    implementation 'io.bosonnetwork:boson-quiche-android:0.30.1.1-SNAPSHOT'
}
```

The AAR requires Android API 33 or later and includes
`jni/arm64-v8a/libboson_quiche.so`. It supplies JNI keep rules for R8/ProGuard
and obtains Java classes from its API dependency. Consumer builds require no
Rust, NDK or CMake. Artifact availability depends on the configured Maven
repository; these coordinates also work with a local file repository.

Desktop native libraries are extracted from `native/<classifier>/` into an
account-owned, private content-addressed cache directory (`%LOCALAPPDATA%` on
Windows, `$XDG_CACHE_HOME` / `~/.cache` on Linux, or `java.io.tmpdir`,
overridable with `-Dboson.quiche.tmpdir=/path/to/cache`) and verified by
owner/ACL checks and SHA-256 before loading. Repeated JVM runs reuse the same
file without leaking temp DLLs on Windows; if account-exclusive ownership cannot
be established or another classloader in the same JVM already loaded the cached
path, the loader falls back to a private temporary directory. An explicit
library can be selected with
`-Dboson.quiche.library=/absolute/path/to/libboson_quiche.dylib` (or `.so` or
`.dll`). Android uses `System.loadLibrary("boson_quiche")`. The loader checks
the internal binding ABI, exact binding version and upstream version before
ordinary native calls. `Quiche.version()` reports the upstream version,
`0.30.1`. Native quiche/BoringSSL symbols are hidden to allow coexistence with
other TLS implementations.

## Build

Requirements: JDK 11+, Maven 3.6.3+, Python 3.9+, Rust 1.88+, C/C++ compiler,
CMake 3.22+ and the host platform development tools. These are minimums:
newer compilers, SDKs and build tools are accepted, and only the values in
[native/toolchains.json](native/toolchains.json) and `native/CMakeLists.txt`
are checked. Release bundling and
publishing require Maven 3.9.2+. The Maven JNI build supports
macOS and Linux hosts. Cross-platform JNI builds for all six targets use the
toolchains described below. Runtime regressions cover macOS arm64, Linux
amd64/arm64 and Android arm64 on API 33 with 4 KB pages and API 37 with 16 KB
pages. Android checks include the R8-minified packaged consumer and CheckJNI.
Windows ARM64 and x64 JVMs also pass all 47 JNI tests and the packaged consumer.
The Windows x64 runtime checks use x64 emulation on Windows ARM64.

Install the LLVM tools component for the selected Rust toolchain before building:

```sh
rustup component add llvm-tools
mvn verify
```

The first build downloads the upstream source pinned to release tag `0.30.1`
from `https://github.com/cloudflare/quiche/archive/refs/tags/0.30.1.tar.gz`
and verifies its SHA-256 checksum. [native/quiche.json](native/quiche.json)
defines the upstream tag, source/header checksums and features. The builder
checks agreement with Maven's `quiche.version` and the API documentation
snapshot. Native dependencies are pinned by
`native/Cargo.lock`; the `ffi`, `qlog`,
`gcongestion` and `sfv` features are enabled. BoringSSL is built and linked
with quiche. No system installation of quiche or BoringSSL is required.

To build against an existing checkout with the matching public header:

```sh
mvn -Dquiche.source=/absolute/path/to/quiche verify
```

Host sources, native build products and Cargo caches are under ignored `.build/`.
Docker builds keep incremental work and dependencies in named volumes, as
described under [native toolchains](#cross-platform-native-toolchains). A
supplied checkout is not modified.

Maven builds the host native library by running CMake from the `native` module;
CMake in turn drives Cargo for the pinned quiche archive. No Maven lifecycle
phase runs Python. The build tree stays in `native/target/cmake` and the install
tree in `native/target/native-install`, which is where the Java JNI tests find
both the library and the loader fixtures. `mvn clean` removes both, so the next
build recompiles the native code. The same build works without Maven:

```sh
cd native
cmake --preset host-macos-arm64 -DBOSON_BINDING_ABI=1 \
    -DBOSON_BINDING_VERSION=0.30.1.1-SNAPSHOT
cmake --build target/cmake --parallel 4
```

Use `host-linux-amd64` or `host-linux-arm64` on Linux. Maven selects the preset
automatically; presets carry the deployment target, JNI platform and target
triple, while `native/platforms.json` remains the single platform matrix.

The project has its own parent POM and manages its dependency versions
independently of other Boson projects. Normal `verify` builds the host native
library, runs host JNI tests and attaches the host native classifier JAR. Build
outputs are under `native/target/` and `api/target/`. The Java API JAR contains
no native libraries or test fixtures. `-Dnative.skip=true` is an expert escape
hatch that reuses an existing `native/target/native-install` tree; it needs a
previous host build in the same workspace.

The API module declares the host native classifier as a test dependency, so any
build that runs the JNI tests must reach the `package` phase where that
classifier JAR is attached. Use `mvn verify` (or `mvn -pl native,api verify`);
`mvn test` alone cannot resolve the classifier and stops with a dependency
error. Building the API module in isolation needs the classifier in the local
repository or `-am`/`-pl native,api`.

After building all six staged JNI targets, package the complete distribution:

```sh
python3 native/scripts/build_native.py --all
mvn -Pdistribution -DskipTests verify
```

The `distribution` profile adds the Android module, skips host CMake compilation,
and packages all five desktop classifier JARs plus the Android AAR directly from
`.build/staged/` using standard Maven plugins (no Python callbacks inside Maven).
It also enables GPG signing and Maven Central deployment (`autoPublish=false`,
`waitUntil=validated`). Use `-Pandroid` to build only the Android AAR
(`mvn -Pandroid -pl api,android -Dmaven.test.skip=true verify` after staging
`android-arm64`).

The repository ships a GitHub Actions workflow (`.github/workflows/ci.yml`) that
verifies generated sources, macOS arm64, Android AAR packaging, Linux amd64/arm64
(glibc 2.28 builders + CheckJNI), and Windows amd64/arm64 cross-builds and native
Windows CheckJNI execution.

## Building and installing the full distribution

Check the cross-build environment once:

```sh
python3 scripts/check_toolchain.py --mode cross-build
```

Cross-build all six native targets into `.build/staged/` (verifying baselines
and JNI exports):

```sh
python3 native/scripts/build_native.py --all
```

Package, verify, and install all 15 distribution artifacts into `~/.m2/repository`:

```sh
mvn -Pdistribution install
```

Pass `-Dgpg.skip=true` for an unsigned local install when no GPG key is configured.
For local host development without cross-building, plain `mvn package`,
`mvn verify`, or `mvn install` builds and tests only the current host platform.

## Releasing to Maven Central

Set the four POM versions to the release version (e.g. `0.30.1.1`), rebuild the
six native targets so their embedded binding version matches, and deploy with
Maven 3.9.2+:

```sh
python3 native/scripts/build_native.py --all
mvn -Pdistribution deploy
```

Add `-Dcentral.skipUpload=true` to rehearse GPG signing and inspect
`target/central-publishing/central-bundle.zip` locally without uploading.
See [RELEASING.md](RELEASING.md) for the complete release steps.

## Cross-platform native toolchains

`native/scripts/build_native.py` drives the same CMake project for Linux
amd64/arm64, macOS arm64, Android arm64, and Windows amd64/arm64. Compiler and
linker flags live in `native/cmake/`, `native/CMakePresets.json`, and the Docker
images. Each built library is verified against its target baseline (`glibc 2.28`,
`macOS 11.0`, `Android API 33` with 16 KB alignment, `Windows 10` with static CRT)
and checked against the JNI declarations in `Native.java`.
See [native/README.md](native/README.md) for full details.

Build the reusable Docker toolchain images and install the Rust cross-target once:

```sh
# Use --platform linux/amd64 and tag :windows-amd64 on an amd64 Linux host.
docker buildx build --platform linux/arm64 -f native/docker/Dockerfile.windows \
    -t boson-quiche-toolchain:windows-arm64 --load native/docker
docker buildx build --platform linux/arm64 -f native/docker/Dockerfile.linux \
    -t boson-quiche-toolchain:linux-arm64 --load native/docker
docker buildx build --platform linux/amd64 -f native/docker/Dockerfile.linux \
    -t boson-quiche-toolchain:linux-amd64 --load native/docker
rustup component add llvm-tools
rustup target add aarch64-linux-android
python3 scripts/check_toolchain.py --mode cross-build
```

Build a single target or all six:

```sh
python3 native/scripts/build_native.py --target android-arm64
python3 native/scripts/build_native.py --target linux-arm64 --linux-docker
python3 native/scripts/build_native.py --target windows-amd64
python3 native/scripts/build_native.py --all
```

Docker builds reuse persistent cache volumes automatically (`boson-quiche-linux-cache-arm64`,
`boson-quiche-linux-cache-amd64`, and `boson-quiche-windows-cache-<host-arch>`).
`rm -rf .build` discards local staged/build files without removing Docker volumes.
To reset a Docker cache volume, remove it with `docker volume rm <volume>`.

## Packet I/O and zero-copy at the JNI boundary

`Connection.recv`, `send`, `streamRecv`, `streamSend`, `dgramRecv`, `dgramSend`
and the HTTP/3 body methods operate directly on **direct ByteBuffers**. JNI
uses `GetDirectBufferAddress` plus the buffer's current position. There is no
payload staging array, JNI array pinning or payload memcpy in these wrappers.
Direct slices, nonzero positions and restricted limits are supported. Read-only
direct buffers are accepted for const input, but not for output or `recv`.

This guarantees no extra payload copy in the binding. quiche itself can copy
data into its stream/retransmission queues; this is not an end-to-end zero-copy
guarantee. Small IDs, certificates, headers, errors and statistics are copied
into Java-owned values. The explicit datagram-purge predicate also receives a
copy, rather than exposing borrowed native memory to an application callback.

All bulk methods use `[position, limit)` and advance the position by the
successful byte count. `recv` decrypts packets in place. `headerInfo` inspects
without advancing the position. Use reusable direct buffers and preserve a
packet's storage until the transport has actually sent it. No native reference
to a supplied buffer is retained after its JNI call returns.

```java
try (Config config = new Config()) {
    config.setApplicationProtos("my-protocol")
          .verifyPeer(true)
          .loadVerifyLocationsFromFile("trusted-peer.pem")
          .setInitialMaxData(1_000_000)
          .setInitialMaxStreamDataBidiLocal(64_000)
          .setInitialMaxStreamDataBidiRemote(64_000)
          .setInitialMaxStreamsBidi(16);

    try (Connection connection = Connection.connect(
            "peer.example", sourceConnectionId, localAddress, peerAddress, config)) {
        ByteBuffer incoming = ByteBuffer.allocateDirect(1350);
        ByteBuffer outgoing = ByteBuffer.allocateDirect(1350);

        // Fill incoming via your UDP/ICE transport, then flip it:
        // connection.recv(incoming, new RecvInfo(observedPeer, observedLocal));

        SendInfo packet;
        while ((packet = connection.send(outgoing.clear())) != null) {
            outgoing.flip();
            // Send the full datagram through your transport to packet.to,
            // from packet.from, respecting packet.delayNanos.
            // Do not reuse outgoing until that send is finished.
        }
        // Schedule connection.timeoutAsNanos(), when not -1.
        // On expiry: connection.onTimeout(), then drain send() again.
    }
}
```

The commented transport operations are supplied by the application. The tests
contain a complete in-memory datagram pump and real client/server handshakes.
For ICE, use its nominated application-data path and keep STUN/consent/relay
maintenance in the ICE layer. Coherent source/destination metadata is required
for QUIC path validation; address changes must be coordinated with ICE.

## API and ownership

- `Config`, `Connection`, `H3Config` and `H3Connection` own native allocations
  and implement `AutoCloseable`. Always close them. `close()` releases memory;
  `Connection.close(application, code, reason)` instead queues a protocol close,
  after which outgoing packets should still be drained.
- Native calls and disposal are serialized per owner. An HTTP/3 connection
  shares its transport's lock and checks that the transport remains open.
  Buffer sharing between application threads remains the caller's concern.
- Structs map to Java value classes: `RecvInfo`, `SendInfo`, `Timespec`, `Stats`,
  `TransportParams`, `PathStats`, `PathEvent`, `H3Header`, `H3Priority` and
  `H3Stats`. Native iterators are consumed and freed inside JNI and returned as
  Java arrays. Events and borrowed byte strings are copied before native memory
  is freed. Java enums preserve the upstream numeric discriminants.
- `send()`, `streamRecv()`, path-event polling and HTTP/3 polling return `null`
  for upstream `DONE`. Count-returning nonblocking methods return `-1` for
  `DONE`; other native errors throw `QuicheException` or `H3Exception`.
  Stream reset/stop exceptions preserve their application error code.
- Partial stream writes are normal. Retry the remaining buffer when writable;
  draining output can generate ACKs, flow-control updates and retransmissions.
  Drive timers even when the transport receives no packets.
- Durations retain upstream units: idle timeouts are milliseconds; path RTT
  fields and `timeoutAsNanos()` are nanoseconds. Native uint64 values use the
  Java long bit pattern. `-1` is the no-timeout sentinel for `UINT64_MAX`.
- `SendInfo.at` preserves quiche's native timespec. `delayNanos` is computed
  against the native monotonic clock and must be scheduled as a relative delay.
  Upstream 0.30.1 returns a zero timespec on macOS/iOS/Windows; pacing timing is
  consequently unavailable through the C API there. Do not interpret it as a
  wall-clock date or a Java `System.nanoTime()` epoch.
- The optional upstream debug logger is process-global and installed once.
  Logging callbacks must not throw (native logging drops callback exceptions).
  Native callbacks cannot re-enter or dispose native owners; purge-predicate
  exceptions propagate after native processing returns.

The standard quiche TLS configuration is used. **Upstream certificate
verification is disabled by default**; clients must explicitly use
`verifyPeer(true)` and an appropriate trust store, or implement an authenticated
pinning policy. Enabling server verification requests a client certificate but
does not require one; inspect `peerCert()` when mutual authentication is needed.
There are no Java TrustManager/private-key callbacks in this vanilla binding.

## Coverage and deliberate boundaries

The public QUIC transport and HTTP/3 functions in the pinned header are mapped,
including configuration, handshake creation, headers/version negotiation/retry,
packet I/O, streams, DATAGRAM queues, connection IDs, path probing/migration,
path events, peer parameters, errors, statistics, ALPN, certificates, sessions,
keylog/qlog paths, HTTP/3 settings/headers/bodies/priorities and GOAWAY.

The external `void *ssl` constructors are not exposed: they require ownership
of an externally constructed BoringSSL object and would defeat the vanilla
configuration boundary. Unix file-descriptor keylog/qlog setters are also not
exposed; the portable path-based functions are available. The deprecated
`set_use_initial_max_data_as_flow_control_win` no-op is omitted. Rust-only APIs
absent from `quiche.h` are outside this binding's scope.

`codegen/generate_api.py` regenerates enums, configuration setters and numeric
struct snapshots from `codegen/quiche.h`, using the repository `LICENSE`
rendered as a comment block. Generated Java/C files retain the
generation marker immediately below that header. Review upstream changes,
update the pin and header together, update `native/Cargo.lock`
explicitly with the build script's `--update-lock`, then rerun the native tests. Do not replace the native
library with an arbitrary quiche build. The generation phase is documented in
[codegen/README.md](codegen/README.md); nothing there runs during a build.

## Java API documentation

Public classes, methods, enum values and struct fields have JavaDoc adapted
from the pinned quiche 0.30.1 Rust API. Defaults, protocol rules and units are
retained; direct-buffer ranges, disposal, copied snapshots, exceptions and
null/-1 DONE results describe this Java binding. Rust examples remain available
through versioned upstream API links. The package documentation explains the
connection-driving model. Upstream BSD attribution is retained in `NOTICE`
and in the generated documentation's `doc-files`.

`mvn verify` generates HTML under `api/target/reports/apidocs/` and attaches
`api/target/boson-quiche-0.30.1.1-SNAPSHOT-javadoc.jar`. JavaDoc uses full
doclint and fails on warnings. Normal generation uses the checked-in snapshot
`codegen/api-docs.json`, so no upstream checkout or network is needed.

To refresh documentation after reviewing an upstream release:

```sh
python3 codegen/import_api_docs.py /absolute/path/to/quiche
python3 codegen/generate_api.py
python3 codegen/api_docs.py
mvn verify
```

`codegen/api_docs.py` renders the snapshot and applies Java-specific contracts
to handwritten public classes; the source generator uses the same renderer.
Review the resulting comments when updating the upstream API. This process
does not alter Java or native method implementations.

## Tests and references

`mvn verify` runs JUnit with `-Xcheck:jni`. Tests exercise native QUIC peers over
memory-delivered datagrams, including certificate validation, IPv4/IPv6, partial
stream writes, DATAGRAMs, timer recovery, reset/close errors, disposal and HTTP/3.
The committed PEM key is a public test fixture and must never be deployed.

References: Cloudflare's [quiche C API](https://github.com/cloudflare/quiche/blob/0.30.1/quiche/include/quiche.h)
and Netty 4.2.20.Final's `codec-native-quic` and `codec-classes-quic`. The binding
is an independent implementation; it does not depend on Netty's internal APIs.

The Java/JNI source is MIT licensed. The upstream header retains its original
BSD notice. Native JAR resources include the quiche and dependency licenses,
BoringSSL notices, and build metadata under `META-INF/` and `native/`.
Dependency notices come from the committed `native/notices/` tree, which
`python3 native/scripts/build_native.py --update-notices` regenerates after a
dependency change; a test fails when it drifts from `native/Cargo.lock`.
