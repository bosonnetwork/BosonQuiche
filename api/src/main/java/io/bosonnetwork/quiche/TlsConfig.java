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

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;

/**
 * Immutable in-memory TLS credentials and peer-verification settings for {@link Config}.
 * <p>
 * Use this configuration to load PEM certificate chains, private keys, and trust anchors directly
 * from memory without writing temporary key files to disk, or to enable self-signed mutual TLS
 * via {@link PeerVerifyMode#VERIFY_FINGERPRINT} or {@link PeerVerifyMode#ACCEPT_SELF_SIGNED}.
 * <p>
 * All byte arrays are defensively copied on input and output.
 */
public final class TlsConfig {
    private final byte[] certChainPem;
    private final byte[] privKeyPem;
    private final byte[] verifyLocationsPem;
    private final boolean useSystemVerifyPaths;
    private final PeerVerifyMode peerVerifyMode;
    private final boolean requirePeerCert;
    private final byte[] expectedPeerCertSha256;

    private TlsConfig(Builder builder) {
        this.certChainPem = copy(builder.certChainPem);
        this.privKeyPem = copy(builder.privKeyPem);
        this.verifyLocationsPem = copy(builder.verifyLocationsPem);
        this.useSystemVerifyPaths = builder.useSystemVerifyPaths;
        this.peerVerifyMode = builder.peerVerifyMode;
        this.requirePeerCert = builder.peerVerifyMode == PeerVerifyMode.VERIFY_FINGERPRINT
                || builder.peerVerifyMode == PeerVerifyMode.ACCEPT_SELF_SIGNED
                || Boolean.TRUE.equals(builder.requirePeerCert);
        this.expectedPeerCertSha256 = copy(builder.expectedPeerCertSha256);
    }

    /**
     * Creates a new {@link Builder} initialized to {@link PeerVerifyMode#NONE} and no credentials.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Returns a defensive copy of the PEM-encoded certificate chain, or {@code null} when unset.
     *
     * @return the PEM certificate chain bytes, or {@code null}
     */
    public byte[] certChainPem() {
        return copy(certChainPem);
    }

    /**
     * Returns a defensive copy of the PEM-encoded private key, or {@code null} when unset.
     *
     * @return the PEM private key bytes, or {@code null}
     */
    public byte[] privKeyPem() {
        return copy(privKeyPem);
    }

    /**
     * Returns a defensive copy of the PEM-encoded trusted CA/peer certificates, or {@code null}
     * when unset.
     *
     * @return the PEM verify-location bytes, or {@code null}
     */
    public byte[] verifyLocationsPem() {
        return copy(verifyLocationsPem);
    }

    /**
     * Returns whether system default trust roots are loaded into the TLS context.
     *
     * @return {@code true} if system trust roots are enabled
     */
    public boolean useSystemVerifyPaths() {
        return useSystemVerifyPaths;
    }

    /**
     * Returns the peer certificate verification mode.
     *
     * @return the verification mode
     */
    public PeerVerifyMode peerVerifyMode() {
        return peerVerifyMode;
    }

    /**
     * Returns whether servers reject peers that do not present a certificate during the handshake.
     * Always {@code true} for {@link PeerVerifyMode#VERIFY_FINGERPRINT} and
     * {@link PeerVerifyMode#ACCEPT_SELF_SIGNED}.
     *
     * @return {@code true} if a peer certificate is required
     */
    public boolean requirePeerCert() {
        return requirePeerCert;
    }

    /**
     * Returns a defensive copy of the expected 32-byte SHA-256 leaf certificate DER fingerprint,
     * or {@code null} when unset.
     *
     * @return the 32-byte SHA-256 fingerprint, or {@code null}
     */
    public byte[] expectedPeerCertSha256() {
        return copy(expectedPeerCertSha256);
    }

    byte[] certChainPemRaw() {
        return certChainPem;
    }

    byte[] privKeyPemRaw() {
        return privKeyPem;
    }

    byte[] verifyLocationsPemRaw() {
        return verifyLocationsPem;
    }

    byte[] expectedPeerCertSha256Raw() {
        return expectedPeerCertSha256;
    }

    private static byte[] copy(byte[] value) {
        return value == null ? null : Arrays.copyOf(value, value.length);
    }

    /**
     * Builder for {@link TlsConfig}.
     */
    public static final class Builder {
        private byte[] certChainPem;
        private byte[] privKeyPem;
        private byte[] verifyLocationsPem;
        private boolean useSystemVerifyPaths;
        private PeerVerifyMode peerVerifyMode = PeerVerifyMode.NONE;
        private Boolean requirePeerCert;
        private byte[] expectedPeerCertSha256;

        private Builder() {
        }

        /**
         * Sets the PEM-encoded leaf certificate and optional intermediate chain. Must be paired
         * with {@link #privKeyPem(byte[])}.
         *
         * @param pem the non-empty PEM-encoded certificate chain bytes
         * @return this builder
         */
        public Builder certChainPem(byte[] pem) {
            this.certChainPem = copyNonEmpty(pem, "pem");
            return this;
        }

        /**
         * Sets the PEM-encoded leaf certificate and optional intermediate chain from a UTF-8 string.
         * Must be paired with {@link #privKeyPem(String)}.
         *
         * @param pem the non-empty PEM-encoded certificate chain string
         * @return this builder
         */
        public Builder certChainPem(String pem) {
            return certChainPem(Objects.requireNonNull(pem, "pem").getBytes(StandardCharsets.UTF_8));
        }

        /**
         * Sets the PEM-encoded private key matching the configured certificate chain.
         *
         * @param pem the non-empty PEM-encoded private key bytes
         * @return this builder
         */
        public Builder privKeyPem(byte[] pem) {
            this.privKeyPem = copyNonEmpty(pem, "pem");
            return this;
        }

        /**
         * Sets the PEM-encoded private key from a UTF-8 string matching the configured certificate
         * chain.
         *
         * @param pem the non-empty PEM-encoded private key string
         * @return this builder
         */
        public Builder privKeyPem(String pem) {
            return privKeyPem(Objects.requireNonNull(pem, "pem").getBytes(StandardCharsets.UTF_8));
        }

        /**
         * Sets one or more PEM-encoded trusted certificates used by
         * {@link PeerVerifyMode#VERIFY_CHAIN}.
         *
         * @param pem the non-empty PEM-encoded trust-anchor bytes
         * @return this builder
         */
        public Builder verifyLocationsPem(byte[] pem) {
            this.verifyLocationsPem = copyNonEmpty(pem, "pem");
            return this;
        }

        /**
         * Sets one or more PEM-encoded trusted certificates from a UTF-8 string used by
         * {@link PeerVerifyMode#VERIFY_CHAIN}.
         *
         * @param pem the non-empty PEM-encoded trust-anchor string
         * @return this builder
         */
        public Builder verifyLocationsPem(String pem) {
            return verifyLocationsPem(Objects.requireNonNull(pem, "pem").getBytes(StandardCharsets.UTF_8));
        }

        /**
         * Configures whether to load default operating-system trust roots into the TLS store.
         * Defaults to {@code false}.
         *
         * @param use {@code true} to load system trust roots
         * @return this builder
         */
        public Builder useSystemVerifyPaths(boolean use) {
            this.useSystemVerifyPaths = use;
            return this;
        }

        /**
         * Sets the peer certificate verification mode. Defaults to {@link PeerVerifyMode#NONE}.
         *
         * @param mode the verification mode
         * @return this builder
         */
        public Builder peerVerifyMode(PeerVerifyMode mode) {
            this.peerVerifyMode = Objects.requireNonNull(mode, "mode");
            return this;
        }

        /**
         * Configures whether servers require clients to present a certificate under
         * {@link PeerVerifyMode#VERIFY_CHAIN}. Defaults to {@code false}; always effective for
         * {@link PeerVerifyMode#VERIFY_FINGERPRINT} and {@link PeerVerifyMode#ACCEPT_SELF_SIGNED}.
         *
         * @param require {@code true} to reject clients without a certificate
         * @return this builder
         */
        public Builder requirePeerCert(boolean require) {
            this.requirePeerCert = require;
            return this;
        }

        /**
         * Sets the expected 32-byte SHA-256 digest of the peer's leaf DER certificate. Required
         * when {@link #peerVerifyMode(PeerVerifyMode)} is {@link PeerVerifyMode#VERIFY_FINGERPRINT}.
         *
         * @param sha256 the 32-byte SHA-256 digest
         * @return this builder
         */
        public Builder expectedPeerCertSha256(byte[] sha256) {
            Objects.requireNonNull(sha256, "sha256");
            if (sha256.length != 32)
                throw new IllegalArgumentException("Expected SHA-256 fingerprint must be 32 bytes");

            this.expectedPeerCertSha256 = Arrays.copyOf(sha256, sha256.length);
            return this;
        }

        /**
         * Validates and builds an immutable {@link TlsConfig}.
         *
         * @return the new {@link TlsConfig}
         */
        public TlsConfig build() {
            if ((certChainPem == null) != (privKeyPem == null))
                throw new IllegalStateException("certChainPem and privKeyPem must both be set or both omitted");
            if (peerVerifyMode == PeerVerifyMode.NONE && Boolean.TRUE.equals(requirePeerCert))
                throw new IllegalStateException("requirePeerCert cannot be enabled when peerVerifyMode is NONE");
            if ((peerVerifyMode == PeerVerifyMode.VERIFY_FINGERPRINT
                    || peerVerifyMode == PeerVerifyMode.ACCEPT_SELF_SIGNED)
                    && Boolean.FALSE.equals(requirePeerCert))
                throw new IllegalStateException("requirePeerCert cannot be disabled for " + peerVerifyMode);
            if (peerVerifyMode == PeerVerifyMode.VERIFY_FINGERPRINT && expectedPeerCertSha256 == null)
                throw new IllegalStateException("expectedPeerCertSha256 is required for VERIFY_FINGERPRINT");
            if (peerVerifyMode != PeerVerifyMode.VERIFY_FINGERPRINT && expectedPeerCertSha256 != null)
                throw new IllegalStateException("expectedPeerCertSha256 is only valid with VERIFY_FINGERPRINT");

            return new TlsConfig(this);
        }

        private static byte[] copyNonEmpty(byte[] value, String name) {
            Objects.requireNonNull(value, name);
            if (value.length == 0)
                throw new IllegalArgumentException(name + " must not be empty");

            return Arrays.copyOf(value, value.length);
        }
    }
}
