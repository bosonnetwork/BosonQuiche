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
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;

/** Selects a native library and verifies its binding contract before use. */
final class NativeLoader {
    interface Linker {
        void load(String path);

        void loadLibrary(String name);
    }

    private NativeLoader() {
    }

    static void load() {
        Properties expected = metadata();
        String explicit = System.getProperty("boson.quiche.library");
        String platform = explicit == null ? classifier(System.getProperty("os.name", ""),
                System.getProperty("os.arch", ""), System.getProperty("java.vm.name", ""),
                System.getProperty("java.runtime.name", "")) : null;

        loadLibrary(explicit, platform, new Linker() {
            @Override
            public void load(String path) {
                System.load(path);
            }

            @Override
            public void loadLibrary(String name) {
                System.loadLibrary(name);
            }
        });

        int actualAbi;
        String actualVersion;
        try {
            actualAbi = Native.bindingAbi();
        } catch (UnsatisfiedLinkError error) {
            throw incompatible("Native library has no binding ABI metadata; use matching BosonQuiche artifacts", error);
        }

        int expectedAbi = Integer.parseInt(expected.getProperty("binding.abi"));
        if (actualAbi != expectedAbi)
            throw new UnsatisfiedLinkError("Binding ABI mismatch: Java requires " + expectedAbi + ", native has " + actualAbi);

        try {
            actualVersion = Native.bindingVersion();
        } catch (UnsatisfiedLinkError error) {
            throw incompatible("Native library has no binding version metadata; use matching BosonQuiche artifacts", error);
        }

        String expectedVersion = expected.getProperty("binding.version");
        if (!expectedVersion.equals(actualVersion))
            throw new UnsatisfiedLinkError("Binding version mismatch: Java requires " + expectedVersion
                    + ", native has " + actualVersion);

        String expectedQuiche = expected.getProperty("quiche.version");
        String actualQuiche = Native.version();
        if (!expectedQuiche.equals(actualQuiche))
            throw new UnsatisfiedLinkError("Binding requires quiche " + expectedQuiche + ", found " + actualQuiche);

        if (!Native.init())
            throw new UnsatisfiedLinkError("Could not initialize BosonQuiche JNI cache");
    }

    private static UnsatisfiedLinkError incompatible(String message, UnsatisfiedLinkError cause) {
        UnsatisfiedLinkError error = new UnsatisfiedLinkError(message);
        error.initCause(cause);
        return error;
    }

    private static Properties metadata() {
        Properties properties = new Properties();
        try (InputStream input = NativeLoader.class.getResourceAsStream("/META-INF/boson-quiche.properties")) {
            if (input == null)
                throw new UnsatisfiedLinkError("Missing BosonQuiche build metadata; rebuild the Java artifact");

            properties.load(input);
            for (String key : new String[]{"binding.version", "binding.abi", "quiche.version"}) {
                String value = properties.getProperty(key);
                if (value == null || value.isEmpty() || value.contains("${"))
                    throw new UnsatisfiedLinkError("Invalid BosonQuiche build metadata: " + key);
            }

            if (Integer.parseInt(properties.getProperty("binding.abi")) < 1)
                throw new NumberFormatException("Binding ABI must be positive");
        } catch (IOException | NumberFormatException error) {
            throw new ExceptionInInitializerError(error);
        }

        return properties;
    }

    static String classifier(String os, String arch, String vm, String runtime) {
        String system = os.toLowerCase(Locale.ROOT);
        String machine = arch.toLowerCase(Locale.ROOT);
        String virtualMachine = vm.toLowerCase(Locale.ROOT);
        if (virtualMachine.contains("dalvik") || virtualMachine.equals("art")
                || runtime.toLowerCase(Locale.ROOT).contains("android"))
            system = "android";
        else if (system.contains("mac") || system.equals("darwin"))
            system = "macos";
        else if (system.contains("linux"))
            system = "linux";
        else if (system.startsWith("windows"))
            system = "windows";

        if (machine.equals("arm64"))
            machine = "aarch64";
        else if (machine.equals("amd64"))
            machine = "x86_64";

        if ((system.equals("android") || system.equals("macos")) && machine.equals("aarch64")
                || (system.equals("linux") || system.equals("windows"))
                && (machine.equals("x86_64") || machine.equals("aarch64")))
            return system + "-" + machine;

        throw new UnsatisfiedLinkError("Unsupported BosonQuiche platform: os=" + os + ", arch=" + arch
                + ", vm=" + vm + "; supported: Linux/Windows amd64 or arm64, macOS/Android arm64");
    }

    static void loadLibrary(String explicit, String platform, Linker linker) {
        if (explicit != null) {
            if (explicit.isEmpty())
                throw new UnsatisfiedLinkError("boson.quiche.library must not be empty");

            linker.load(new File(explicit).getAbsolutePath());
            return;
        }

        if (platform.equals("android-aarch64")) {
            linker.loadLibrary("boson_quiche");
            return;
        }

        String name = System.mapLibraryName("boson_quiche");
        String resource = "/native/" + platform + "/" + name;
        try (InputStream input = NativeLoader.class.getResourceAsStream(resource)) {
            if (input == null)
                throw new UnsatisfiedLinkError("No bundled native library " + resource
                        + "; set -Dboson.quiche.library=/absolute/path/to/library");

            byte[] payload = input.readAllBytes();
            byte[] expectedHash = sha256(payload);
            Path library = extractCached(platform, name, payload, expectedHash);
            if (library != null) {
                try {
                    linker.load(library.toAbsolutePath().toString());
                    return;
                } catch (UnsatisfiedLinkError error) {
                    if (!isLoadedInAnotherClassLoader(error))
                        throw error;
                }
            }

            Path fallback = extractPrivateTemp(name, payload);
            linker.load(fallback.toAbsolutePath().toString());
        } catch (IOException error) {
            throw new ExceptionInInitializerError(error);
        }
    }

    private static boolean isLoadedInAnotherClassLoader(UnsatisfiedLinkError error) {
        String message = error.getMessage();
        if (message == null)
            return false;

        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("already loaded in another classloader")
                || lower.contains("already loaded in another class loader");
    }

    private static final Set<AclEntryPermission> WINDOWS_WRITE_PERMISSIONS = EnumSet.of(
            AclEntryPermission.WRITE_DATA,
            AclEntryPermission.APPEND_DATA,
            AclEntryPermission.WRITE_ATTRIBUTES,
            AclEntryPermission.WRITE_NAMED_ATTRS,
            AclEntryPermission.WRITE_ACL,
            AclEntryPermission.WRITE_OWNER,
            AclEntryPermission.DELETE,
            AclEntryPermission.DELETE_CHILD);

    private static Path extractCached(String platform, String name, byte[] payload, byte[] expectedHash) {
        Set<String> views = FileSystems.getDefault().supportedFileAttributeViews();
        boolean posix = views.contains("posix");
        boolean acl = !posix && views.contains("acl");
        if (!posix && !acl)
            return null;

        Object selfOwner = currentProcessOwner(posix, acl);
        if (selfOwner == null)
            return null;

        Set<UserPrincipal> trustedWindowsPrincipals = acl ? trustedWindowsPrincipals((UserPrincipal) selfOwner) : null;
        String entryName = platform + "-" + hex(expectedHash).substring(0, 32);
        for (Path cacheRoot : cacheRootCandidates(platform)) {
            Path resolved = extractIntoCacheRoot(cacheRoot, entryName, name, payload, expectedHash,
                    posix, acl, selfOwner, trustedWindowsPrincipals);
            if (resolved != null)
                return resolved;
        }
        return null;
    }

    private static List<Path> cacheRootCandidates(String platform) {
        List<Path> candidates = new ArrayList<>();
        String userTag = hex(sha256(System.getProperty("user.name", "").getBytes(StandardCharsets.UTF_8)))
                .substring(0, 16);
        String configured = System.getProperty("boson.quiche.tmpdir");
        if (configured != null && !configured.isEmpty()) {
            candidates.add(Path.of(configured).resolve("boson-quiche-cache-" + userTag));
            return candidates;
        }

        if (platform.startsWith("windows-")) {
            String localAppData = System.getenv("LOCALAPPDATA");
            if (localAppData != null && !localAppData.isEmpty())
                candidates.add(Path.of(localAppData).resolve("BosonQuiche").resolve("native-cache"));
        } else if (platform.startsWith("linux-")) {
            String xdgCache = System.getenv("XDG_CACHE_HOME");
            if (xdgCache != null && !xdgCache.isEmpty()) {
                candidates.add(Path.of(xdgCache).resolve("boson-quiche").resolve("native-cache"));
            } else {
                String home = System.getProperty("user.home");
                if (home != null && !home.isEmpty())
                    candidates.add(Path.of(home).resolve(".cache").resolve("boson-quiche").resolve("native-cache"));
            }
        }

        String tmp = System.getProperty("java.io.tmpdir");
        if (tmp != null && !tmp.isEmpty())
            candidates.add(Path.of(tmp).resolve("boson-quiche-cache-" + userTag));

        return candidates;
    }

    private static Path extractIntoCacheRoot(Path cacheRoot, String entryName, String name, byte[] payload,
            byte[] expectedHash, boolean posix, boolean acl, Object selfOwner,
            Set<UserPrincipal> trustedWindowsPrincipals) {
        Path cacheDir = cacheRoot.resolve(entryName);
        Path target = cacheDir.resolve(name);
        Path staged = null;
        try {
            if (!ensureSafeDirectory(cacheRoot, posix, acl, selfOwner, trustedWindowsPrincipals))
                return null;

            if (posix && !isSafePosixParent(cacheRoot.getParent(), selfOwner))
                return null;

            if (!ensureSafeDirectory(cacheDir, posix, acl, selfOwner, trustedWindowsPrincipals))
                return null;

            if (verifyOwnedAndPrivate(target, false, false, posix, acl, selfOwner, trustedWindowsPrincipals)
                    && matches(target, payload.length, expectedHash))
                return target;

            staged = posix
                    ? Files.createTempFile(cacheDir, name + ".", ".tmp",
                            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
                    : Files.createTempFile(cacheDir, name + ".", ".tmp");
            Files.write(staged, payload);
            try {
                try {
                    Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException raced) {
                // On Windows another JVM may have concurrently moved and loaded the same DLL.
                if (verifyOwnedAndPrivate(target, false, false, posix, acl, selfOwner, trustedWindowsPrincipals)
                        && matches(target, payload.length, expectedHash))
                    return target;

                return null;
            }
            if (!verifyOwnedAndPrivate(cacheRoot, true, true, posix, acl, selfOwner, trustedWindowsPrincipals)
                    || !verifyOwnedAndPrivate(cacheDir, true, true, posix, acl, selfOwner, trustedWindowsPrincipals)
                    || !verifyOwnedAndPrivate(target, false, false, posix, acl, selfOwner, trustedWindowsPrincipals))
                return null;

            return matches(target, payload.length, expectedHash) ? target : null;
        } catch (IOException | SecurityException ignored) {
            return null;
        } finally {
            if (staged != null) {
                try {
                    Files.deleteIfExists(staged);
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static boolean ensureSafeDirectory(Path directory, boolean posix, boolean acl, Object selfOwner,
            Set<UserPrincipal> trustedWindowsPrincipals) throws IOException {
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            if (posix) {
                Files.createDirectories(directory,
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            } else {
                Files.createDirectories(directory);
            }
        }
        return verifyOwnedAndPrivate(directory, true, true, posix, acl, selfOwner, trustedWindowsPrincipals);
    }

    private static boolean verifyOwnedAndPrivate(Path path, boolean expectDirectory, boolean requireStrictPrivate,
            boolean posix, boolean acl, Object selfOwner, Set<UserPrincipal> trustedWindowsPrincipals) {
        try {
            BasicFileAttributes basic = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            // Reject both POSIX symlinks and Windows NTFS junctions / reparse points.
            if (basic.isSymbolicLink() || basic.isOther())
                return false;

            if (expectDirectory ? !basic.isDirectory() : !basic.isRegularFile())
                return false;

            if (posix) {
                Object uid = Files.getAttribute(path, "unix:uid", LinkOption.NOFOLLOW_LINKS);
                if (uid == null || !uid.equals(selfOwner))
                    return false;

                Set<PosixFilePermission> perms = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
                if (perms.contains(PosixFilePermission.GROUP_WRITE)
                        || perms.contains(PosixFilePermission.OTHERS_WRITE))
                    return false;

                if (requireStrictPrivate && (perms.contains(PosixFilePermission.GROUP_READ)
                        || perms.contains(PosixFilePermission.GROUP_EXECUTE)
                        || perms.contains(PosixFilePermission.OTHERS_READ)
                        || perms.contains(PosixFilePermission.OTHERS_EXECUTE)))
                    return false;

                return true;
            }
            if (acl) {
                UserPrincipal owner = Files.getOwner(path, LinkOption.NOFOLLOW_LINKS);
                if (owner == null || !owner.equals(selfOwner))
                    return false;

                AclFileAttributeView aclView = Files.getFileAttributeView(path, AclFileAttributeView.class,
                        LinkOption.NOFOLLOW_LINKS);
                if (aclView == null)
                    return false;

                for (AclEntry entry : aclView.getAcl()) {
                    if (entry.type() != AclEntryType.ALLOW
                            || entry.flags().contains(AclEntryFlag.INHERIT_ONLY))
                        continue;

                    boolean grantsWrite = false;
                    for (AclEntryPermission permission : entry.permissions()) {
                        if (WINDOWS_WRITE_PERMISSIONS.contains(permission)) {
                            grantsWrite = true;
                            break;
                        }
                    }
                    if (grantsWrite && !trustedWindowsPrincipals.contains(entry.principal()))
                        return false;
                }
                return true;
            }
            return false;
        } catch (IOException | UnsupportedOperationException | SecurityException error) {
            return false;
        }
    }

    private static boolean isSafePosixParent(Path parent, Object selfOwner) {
        if (parent == null)
            return true;

        try {
            Path resolved = parent.toRealPath();
            Object uid = Files.getAttribute(resolved, "unix:uid", LinkOption.NOFOLLOW_LINKS);
            Object modeValue = Files.getAttribute(resolved, "unix:mode", LinkOption.NOFOLLOW_LINKS);
            if (!(uid instanceof Integer) || !(modeValue instanceof Integer))
                return false;

            int mode = (Integer) modeValue;
            boolean sticky = (mode & 01000) != 0;
            boolean groupOrOtherWrite = (mode & 00022) != 0;
            if (uid.equals(selfOwner))
                return !groupOrOtherWrite || sticky;

            // Shared system temp directories (e.g. /tmp) must be root-owned and sticky.
            return ((Integer) uid) == 0 && (!groupOrOtherWrite || sticky);
        } catch (IOException | UnsupportedOperationException | SecurityException error) {
            return false;
        }
    }

    private static Object currentProcessOwner(boolean posix, boolean acl) {
        Path probe = null;
        try {
            probe = posix
                    ? Files.createTempFile(".boson-quiche-owner-", ".tmp",
                            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
                    : Files.createTempFile(".boson-quiche-owner-", ".tmp");
            if (posix)
                return Files.getAttribute(probe, "unix:uid", LinkOption.NOFOLLOW_LINKS);
            if (acl)
                return Files.getOwner(probe, LinkOption.NOFOLLOW_LINKS);
            return null;
        } catch (IOException | UnsupportedOperationException | SecurityException error) {
            return null;
        } finally {
            if (probe != null) {
                try {
                    Files.deleteIfExists(probe);
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static Set<UserPrincipal> trustedWindowsPrincipals(UserPrincipal selfOwner) {
        Set<UserPrincipal> trusted = new HashSet<>();
        trusted.add(selfOwner);
        UserPrincipalLookupService lookup = FileSystems.getDefault().getUserPrincipalLookupService();
        for (String name : new String[]{"NT AUTHORITY\\SYSTEM", "BUILTIN\\Administrators"}) {
            try {
                trusted.add(lookup.lookupPrincipalByName(name));
            } catch (IOException | UnsupportedOperationException ignored) {
            }
        }
        return trusted;
    }

    private static Path extractPrivateTemp(String name, byte[] payload) throws IOException {
        boolean posix = FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
        Path directory = posix
                ? Files.createTempDirectory("boson-quiche-",
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
                : Files.createTempDirectory("boson-quiche-");
        Path library = directory.resolve(name);
        directory.toFile().deleteOnExit();
        library.toFile().deleteOnExit();
        Files.write(library, payload);
        return library;
    }

    private static boolean matches(Path file, int expectedLength, byte[] expectedHash) {
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) != expectedLength)
                return false;

            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            try (InputStream input = Files.newInputStream(file)) {
                int read;
                while ((read = input.read(buffer)) != -1)
                    digest.update(buffer, 0, read);
            }
            return MessageDigest.isEqual(digest.digest(), expectedHash);
        } catch (IOException | NoSuchAlgorithmException error) {
            return false;
        }
    }

    private static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String hex(byte[] bytes) {
        char[] digits = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int value = bytes[i] & 0xff;
            out[i * 2] = digits[value >>> 4];
            out[i * 2 + 1] = digits[value & 0x0f];
        }
        return new String(out);
    }
}

