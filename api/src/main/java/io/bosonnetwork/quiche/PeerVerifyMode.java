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

/**
 * Peer certificate verification modes for {@link TlsConfig}.
 */
public enum PeerVerifyMode {
    /**
     * Do not verify peer certificates and do not request a client certificate on servers.
     */
    NONE(0),

    /**
     * Verify the peer certificate chain against configured trust anchors and/or system roots.
     * <p>
     * On servers, set {@link TlsConfig.Builder#requirePeerCert(boolean)} to {@code true} to reject
     * clients that do not present a certificate during the TLS handshake.
     */
    VERIFY_CHAIN(1),

    /**
     * Request and require a peer certificate on both client and server, verifying during the TLS
     * handshake that the peer leaf certificate's SHA-256 DER digest matches
     * {@link TlsConfig.Builder#expectedPeerCertSha256(byte[])}.
     * <p>
     * X.509 CA chain and hostname checks are bypassed while BoringSSL still verifies TLS 1.3
     * {@code CertificateVerify} proof-of-possession of the leaf private key. TLS session
     * resumption and 0-RTT early data are disabled in this mode so the active fingerprint is
     * enforced on every handshake.
     */
    VERIFY_FINGERPRINT(2),

    /**
     * Request and require a peer certificate on both client and server while bypassing X.509 CA
     * chain and hostname validation.
     * <p>
     * BoringSSL still verifies TLS 1.3 {@code CertificateVerify} proof-of-possession of the leaf
     * private key. Callers must inspect {@link Connection#peerCert()} immediately after
     * {@link Connection#isEstablished()} before exchanging application data.
     */
    ACCEPT_SELF_SIGNED(3);

    private final int code;

    PeerVerifyMode(int code) {
        this.code = code;
    }

    int code() {
        return code;
    }
}
