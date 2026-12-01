/*
 * Copyright (c) 2026 bosonnetwork.io
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package io.bosonnetwork.quiche;

import java.io.File;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.*;

class NativeLoaderTest {
    @ParameterizedTest
    @CsvSource({"Linux,amd64,HotSpot,Java Runtime Environment,linux-x86_64",
                "Linux,aarch64,HotSpot,Java Runtime Environment,linux-aarch64",
                "Mac OS X,arm64,OpenJDK,OpenJDK Runtime Environment,macos-aarch64",
                "Darwin,aarch64,OpenJDK,OpenJDK Runtime Environment,macos-aarch64",
                "Windows 11,amd64,HotSpot,Java Runtime Environment,windows-x86_64",
                "Windows 11,arm64,HotSpot,Java Runtime Environment,windows-aarch64",
                "Linux,aarch64,Dalvik,Android Runtime,android-aarch64",
                "Linux,arm64,ART,Android Runtime,android-aarch64"})
    void selectsTargetBeforeChoosingTheLoadingMechanism(String os, String arch, String vm,
                                                        String runtime, String expected) {
        assertEquals(expected, NativeLoader.classifier(os, arch, vm, runtime));
    }

    @Test
    void unsupportedPlatformsFailWithTheSelectedPlatform() {
        UnsatisfiedLinkError android = assertThrows(UnsatisfiedLinkError.class,
                () -> NativeLoader.classifier("Linux", "x86_64", "Dalvik", "Android Runtime"));
        assertTrue(android.getMessage().contains("arch=x86_64"));
        assertThrows(UnsatisfiedLinkError.class,
                () -> NativeLoader.classifier("FreeBSD", "amd64", "OpenJDK", "OpenJDK"));
        assertThrows(UnsatisfiedLinkError.class,
                () -> NativeLoader.classifier("Mac OS X", "x86_64", "OpenJDK", "OpenJDK"));
    }

    @Test
    void androidUsesItsPackagedLibraryWithoutResourceExtraction() {
        RecordingLinker linker = new RecordingLinker();
        NativeLoader.loadLibrary(null, "android-aarch64", linker);
        assertEquals(List.of("library:boson_quiche"), linker.calls);
    }

    @Test
    void explicitOverridePrecedesPlatformSelection() {
        RecordingLinker linker = new RecordingLinker();
        NativeLoader.loadLibrary("custom-native-library", null, linker);
        assertEquals(List.of("path:" + new File("custom-native-library").getAbsolutePath()), linker.calls);
    }

    @Test
    void desktopResourceIsExtractedToAnIsolatedDirectory() throws Exception {
        String platform = NativeLoader.classifier(System.getProperty("os.name"), System.getProperty("os.arch"),
                System.getProperty("java.vm.name"), System.getProperty("java.runtime.name"));
        Path tmpRoot = Files.createTempDirectory("boson-quiche-cache-test-");
        String previous = System.getProperty("boson.quiche.tmpdir");
        System.setProperty("boson.quiche.tmpdir", tmpRoot.toString());
        try {
            RecordingLinker linker = new RecordingLinker();
            NativeLoader.loadLibrary(null, platform, linker);
            NativeLoader.loadLibrary(null, platform, linker);
            assertEquals(2, linker.calls.size());
            assertEquals(linker.calls.get(0), linker.calls.get(1),
                    "Repeated loads must reuse the same content-addressed cached library");
            Path library = Path.of(linker.calls.get(0).substring("path:".length()));
            assertTrue(Files.isRegularFile(library));
            assertEquals(System.mapLibraryName("boson_quiche"), library.getFileName().toString());
            assertTrue(library.startsWith(tmpRoot));
            assertTrue(library.getParent().getFileName().toString().startsWith(platform + "-"));
            assertTrue(library.getParent().getParent().getFileName().toString().startsWith("boson-quiche-cache-"));

            // Corrupting the cached binary must be detected and repaired before loading.
            byte[] valid = Files.readAllBytes(library);
            Files.write(library, new byte[]{1, 2, 3, 4});
            RecordingLinker repair = new RecordingLinker();
            NativeLoader.loadLibrary(null, platform, repair);
            assertEquals(1, repair.calls.size());
            Path repaired = Path.of(repair.calls.get(0).substring("path:".length()));
            assertArrayEquals(valid, Files.readAllBytes(repaired));

            // On POSIX, a non-private (e.g. group/world-readable) cache root must be rejected
            // in favor of an isolated private temp directory.
            if (java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
                Path cacheRoot = library.getParent().getParent();
                Files.setPosixFilePermissions(cacheRoot,
                        java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
                RecordingLinker fallback = new RecordingLinker();
                NativeLoader.loadLibrary(null, platform, fallback);
                assertEquals(1, fallback.calls.size());
                Path fallbackPath = Path.of(fallback.calls.get(0).substring("path:".length()));
                assertFalse(fallbackPath.startsWith(tmpRoot),
                        "Non-private cache root must fall back to a private temp directory");
                Files.setPosixFilePermissions(cacheRoot,
                        java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
            }

            // A regular file or symlink configured as boson.quiche.tmpdir must fall back
            // to an isolated private temp directory rather than trusting the redirected path.
            Path regularFile = tmpRoot.resolve("not-a-directory");
            Files.write(regularFile, new byte[]{1});
            System.setProperty("boson.quiche.tmpdir", regularFile.toString());
            RecordingLinker fileFallback = new RecordingLinker();
            NativeLoader.loadLibrary(null, platform, fileFallback);
            assertEquals(1, fileFallback.calls.size());
            Path fileFallbackPath = Path.of(fileFallback.calls.get(0).substring("path:".length()));
            assertFalse(fileFallbackPath.startsWith(tmpRoot),
                    "Regular-file tmpdir must fall back to a private temp directory");

            Path linkTarget = Files.createDirectory(tmpRoot.resolve("real-dir"));
            Path symlinkBase = Files.createDirectory(tmpRoot.resolve("symlink-base"));
            Path plantedCacheRoot = symlinkBase.resolve(library.getParent().getParent().getFileName());
            boolean symlinkCreated = false;
            try {
                Files.createSymbolicLink(plantedCacheRoot, linkTarget);
                symlinkCreated = true;
            } catch (UnsupportedOperationException | java.io.IOException ignored) {
                /* Symlink creation may require elevated privileges on Windows. */
            }
            if (symlinkCreated) {
                System.setProperty("boson.quiche.tmpdir", symlinkBase.toString());
                RecordingLinker symlinkFallback = new RecordingLinker();
                NativeLoader.loadLibrary(null, platform, symlinkFallback);
                assertEquals(1, symlinkFallback.calls.size());
                Path symlinkFallbackPath = Path.of(symlinkFallback.calls.get(0).substring("path:".length()));
                assertFalse(symlinkFallbackPath.startsWith(tmpRoot),
                        "Symlinked cache root must fall back to a private temp directory");
            }
            System.setProperty("boson.quiche.tmpdir", tmpRoot.toString());

            // A second classloader in the same JVM must fall back to an isolated copy
            // when the cached path is already loaded in another classloader.
            String expectedVersion = Quiche.version();
            String[] entries = System.getProperty("java.class.path").split(java.util.regex.Pattern.quote(File.pathSeparator));
            URL[] urls = new URL[entries.length];
            for (int i = 0; i < entries.length; i++)
                urls[i] = Path.of(entries[i]).toUri().toURL();
            try (URLClassLoader first = new URLClassLoader(urls, ClassLoader.getPlatformClassLoader());
                    URLClassLoader second = new URLClassLoader(urls, ClassLoader.getPlatformClassLoader())) {
                Object v1 = Class.forName("io.bosonnetwork.quiche.Quiche", true, first)
                        .getMethod("version").invoke(null);
                Object v2 = Class.forName("io.bosonnetwork.quiche.Quiche", true, second)
                        .getMethod("version").invoke(null);
                assertEquals(expectedVersion, v1);
                assertEquals(expectedVersion, v2);
            }

            // Unrelated UnsatisfiedLinkError failures must not be masked by fallback.
            assertThrows(UnsatisfiedLinkError.class, () -> NativeLoader.loadLibrary(null, platform,
                    new NativeLoader.Linker() {
                        @Override
                        public void load(String path) {
                            throw new UnsatisfiedLinkError("corrupt binary");
                        }

                        @Override
                        public void loadLibrary(String name) {
                            throw new AssertionError("unexpected loadLibrary");
                        }
                    }));
        } finally {
            if (previous == null)
                System.clearProperty("boson.quiche.tmpdir");
            else
                System.setProperty("boson.quiche.tmpdir", previous);
            try (var walk = Files.walk(tmpRoot)) {
                walk.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (Exception ignored) {
                    }
                });
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"abi,Binding ABI mismatch", "version,Binding version mismatch",
                "upstream,Binding requires quiche", "legacy,has no binding ABI metadata"})
    void staleNativeArtifactsFailBeforeNormalApiCalls(String fixture, String message) throws Exception {
        Path directory = Path.of(System.getProperty("boson.quiche.test.libraries"));
        Path library = directory.resolve(System.mapLibraryName("loader_" + fixture));
        assertTrue(Files.isRegularFile(library), "Missing loader fixture " + library);
        probe(message, library);
    }

    @Test
    void matchingArtifactsLoadInAFreshJvm() throws Exception {
        probe("success", null);
    }

    @Test
    void matchingArtifactsLoadThroughAnExplicitPath() throws Exception {
        String platform = NativeLoader.classifier(System.getProperty("os.name"), System.getProperty("os.arch"),
                System.getProperty("java.vm.name"), System.getProperty("java.runtime.name"));
        Path directory = Files.createTempDirectory("boson-quiche-explicit-test-");
        Path library = directory.resolve(System.mapLibraryName("boson_quiche"));
        // Windows DLL locks must not mask the probe result during cleanup.
        directory.toFile().deleteOnExit();
        library.toFile().deleteOnExit();
        try (InputStream input = NativeLoader.class.getResourceAsStream(
                "/native/" + platform + "/" + library.getFileName())) {
            assertNotNull(input);
            Files.copy(input, library, StandardCopyOption.REPLACE_EXISTING);
        }

        probe("success", library);
    }

    private static void probe(String expected, Path library) throws Exception {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.add("-Xcheck:jni");
        if (library != null)
            command.add("-Dboson.quiche.library=" + library.toAbsolutePath());

        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add(NativeLoadProbe.class.getName());
        command.add(expected);
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            fail("Native loader probe timed out");
        }

        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.exitValue(), output);
    }

    private static final class RecordingLinker implements NativeLoader.Linker {
        private final List<String> calls = new ArrayList<>();

        @Override
        public void load(String path) {
            calls.add("path:" + path);
        }

        @Override
        public void loadLibrary(String name) {
            calls.add("library:" + name);
        }
    }
}

