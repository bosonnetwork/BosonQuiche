# BosonQuiche

Java JNI bindings for [Cloudflare quiche](https://github.com/cloudflare/quiche) `0.30.1`.

BosonQuiche provides a vanilla Java 11+ wrapper around quiche's C API with zero
Java runtime dependencies, covering both QUIC transport and HTTP/3. Bulk packet,
stream, datagram, and HTTP/3 body I/O operate directly on direct `ByteBuffer`s
without extra payload copies at the JNI boundary.

## Supported Platforms

| Platform | Artifact / Classifier | Runtime Baseline |
| --- | --- | --- |
| Linux x86_64 | `boson-quiche-native` (`linux-x86_64`) | glibc 2.28+, static libstdc++/libgcc |
| Linux ARM64 | `boson-quiche-native` (`linux-aarch64`) | glibc 2.28+, static libstdc++/libgcc |
| macOS ARM64 | `boson-quiche-native` (`macos-aarch64`) | macOS 11.0+ |
| Windows x86_64 | `boson-quiche-native` (`windows-x86_64`) | Windows 10+, static CRT |
| Windows ARM64 | `boson-quiche-native` (`windows-aarch64`) | Windows 10+, static CRT |
| Android ARM64 | `boson-quiche-android` (AAR, `arm64-v8a`) | Android API 33+, 16 KB page aligned |

All artifacts share the same four-part version (`<quiche-version>.<release>`,
e.g. `0.30.1.1`). BoringSSL is statically linked and all non-JNI symbols are
hidden so the library can coexist with other TLS stacks in the same process.

## Installation

### Desktop JVM (Maven)

Add the Java API artifact together with the native classifier(s) for your target
platform(s). Multiple desktop classifiers can coexist on the same classpath.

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

### Android (Gradle)

The AAR bundles `jni/arm64-v8a/libboson_quiche.so`, R8/ProGuard keep rules for
JNI entry points, and pulls in `boson-quiche` transitively:

```groovy
dependencies {
    implementation 'io.bosonnetwork:boson-quiche-android:0.30.1.1-SNAPSHOT'
}
```

## Quick Start

Like upstream quiche, the library handles the QUIC/HTTP3 state machine while
your application drives UDP I/O and timers:

```java
try (Config config = new Config()) {
    config.setApplicationProtos("my-protocol")
          .verifyPeer(true)
          .loadVerifyLocationsFromFile("trusted-ca.pem")
          .setInitialMaxData(1_000_000)
          .setInitialMaxStreamDataBidiLocal(64_000)
          .setInitialMaxStreamDataBidiRemote(64_000)
          .setInitialMaxStreamsBidi(16);

    try (Connection conn = Connection.connect(
            "peer.example", sourceConnectionId, localAddress, peerAddress, config)) {
        ByteBuffer incoming = ByteBuffer.allocateDirect(1350);
        ByteBuffer outgoing = ByteBuffer.allocateDirect(1350);

        // 1. Feed received UDP datagrams:
        // conn.recv(incoming, new RecvInfo(remoteAddress, localAddress));

        // 2. Drain outgoing UDP datagrams:
        SendInfo info;
        while ((info = conn.send(outgoing.clear())) != null) {
            outgoing.flip();
            // Send outgoing[0..limit) to info.to from info.from (respecting info.delayNanos).
        }

        // 3. Schedule connection timers:
        // long timeoutNanos = conn.timeoutAsNanos(); // -1 when no timer is armed
        // On expiry: conn.onTimeout(), then drain send() again.
    }
}
```

See the JUnit suite under `api/src/test/java/io/bosonnetwork/quiche/` for
complete working examples covering client/server handshakes, streams, datagrams,
path migration, Retry, and HTTP/3.

## Key API Notes

- **Direct `ByteBuffer` I/O:** `Connection.recv`, `send`, `sendOnPath`,
  `streamRecv`, `streamSend`, `dgramRecv`, `dgramSend`, and `H3Connection` body
  methods require direct `ByteBuffer`s. All bulk calls operate on
  `[position, limit)` and advance `position` by the bytes transferred (`recv`
  decrypts in place; `Quiche.headerInfo` does not advance `position`).
- **Resource lifecycle:** `Config`, `Connection`, `H3Config`, and `H3Connection`
  own native memory and implement `AutoCloseable`. Always close them. Calling
  `Connection.close(application, code, reason)` initiates a QUIC protocol close
  (continue draining `send()`), whereas `Connection.close()` frees the native
  handle. Native calls and disposal are synchronized per owner.
- **TLS verification default:** Matching upstream quiche, peer certificate
  verification is **disabled by default**. Clients should explicitly enable
  `config.verifyPeer(true)` and configure a trust store (or validate
  `conn.peerCert()`).
- **Nonblocking results & errors:** Object-returning polling calls (`send`,
  `streamRecv`, `pathEventNext`, `H3Connection.poll`) return `null` on upstream
  `DONE`; count-returning calls return `-1` on `DONE`. Other native errors throw
  `QuicheException` or `H3Exception` (preserving stream reset/stop error codes).
- **Timeouts & pacing:** Idle timeouts use milliseconds; RTTs and
  `timeoutAsNanos()` use nanoseconds (`-1` means no timer armed). `SendInfo.delayNanos`
  is a relative pacing delay (upstream quiche 0.30.1 returns zero timestamps on
  macOS and Windows).
- **Native library loading:** On desktop JVMs, the bundled library is extracted
  once into an account-private content-addressed cache (`%LOCALAPPDATA%` on
  Windows, `$XDG_CACHE_HOME` / `~/.cache` on Linux, or `java.io.tmpdir`) and
  verified by SHA-256 and ownership/ACL checks before loading. Two optional
  system properties override loading behavior:
  - `-Dboson.quiche.library=/absolute/path/to/libboson_quiche.{so,dylib,dll}`:
    load an explicit library directly.
  - `-Dboson.quiche.tmpdir=/path/to/dir`: override the cache base directory.
  - On Android, the loader calls `System.loadLibrary("boson_quiche")`.

## Building from Source

### Host Development Build

Requirements: JDK 11+, Maven 3.6.3+, Rust 1.88+ (with `llvm-tools`), CMake
3.22+, and a C/C++ compiler. No system installation of quiche or BoringSSL is
needed; CMake downloads and verifies the pinned `quiche` `0.30.1` archive
automatically.

```sh
rustup component add llvm-tools
mvn verify     # build host native library + Java API, run JNI tests (-Xcheck:jni) and JavaDoc
mvn install    # build and install host artifacts into ~/.m2/repository
```

Useful options:
- `mvn -Dquiche.source=/absolute/path/to/quiche verify`: build against a local
  quiche checkout instead of downloading the tarball.
- `mvn -Dnative.skip=true verify`: skip CMake and reuse the existing
  `native/target/native-install` output during Java-only iteration.
- Note: run `mvn package`, `mvn verify`, or `mvn install` (not plain `mvn test`),
  because the API tests consume the classifier JAR attached during `package`.

### Multi-Platform Distribution Build

Cross-building all six targets uses `native/scripts/build_native.py` (CMake
locally for macOS/Android and inside Docker for Linux/Windows), followed by pure
Maven packaging:

```sh
# 1. Verify local cross-build toolchains once (optional)
python3 scripts/check_toolchain.py --mode cross-build

# 2. Cross-build all six native libraries into .build/staged/
python3 native/scripts/build_native.py --all

# 3. Package, test, and install all 15 distribution artifacts locally
mvn -Pdistribution install
```

Pass `-Dgpg.skip=true` for an unsigned local install if no GPG key is
configured. See:

- [native/README.md](native/README.md) - CMake presets, Docker toolchain image
  setup, cross-build commands, and baseline checks.
- [RELEASING.md](RELEASING.md) - versioning and deploying to Maven Central.
- [codegen/README.md](codegen/README.md) - offline API code and JavaDoc
  generation when upgrading upstream `quiche`.

## License

BosonQuiche Java and JNI sources are licensed under the [MIT License](LICENSE).
Upstream Cloudflare `quiche` (BSD-2-Clause), BoringSSL, and Rust dependency
notices are included in [NOTICE](NOTICE) and packaged inside every native JAR
and AAR under `META-INF/boson-quiche-native/`.
