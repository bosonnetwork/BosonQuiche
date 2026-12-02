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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Arrays;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class TlsConfigTest {
    private static byte[] resourceBytes(String name) throws IOException {
        return Files.readAllBytes(Path.of(Pair.resource(name)));
    }

    private static byte[] certDer(byte[] pem) throws Exception {
        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        X509Certificate cert = (X509Certificate) factory.generateCertificate(new ByteArrayInputStream(pem));
        return cert.getEncoded();
    }

    private static byte[] sha256(byte[] data) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(data);
    }

    private static Config configureTransport(Config config) {
        return config
                .setApplicationProtos("boson-p2p")
                .setMaxIdleTimeout(30_000)
                .setMaxRecvUdpPayloadSize(1200)
                .setMaxSendUdpPayloadSize(1200)
                .setInitialMaxData(1_000_000)
                .setInitialMaxStreamDataBidiLocal(256_000)
                .setInitialMaxStreamDataBidiRemote(256_000)
                .setInitialMaxStreamDataUni(256_000)
                .setInitialMaxStreamsBidi(16)
                .setInitialMaxStreamsUni(16)
                .enablePacing(false)
                .enableDgram(true, 16, 16);
    }

    private static final class TlsPair implements AutoCloseable {
        final Connection client;
        final Connection server;

        TlsPair(TlsConfig clientTls, TlsConfig serverTls, String serverName) {
            InetSocketAddress clientAddress = new InetSocketAddress("127.0.0.1", 41000);
            InetSocketAddress serverAddress = new InetSocketAddress("127.0.0.1", 41001);

            try (Config clientConfig = configureTransport(new Config(clientTls));
                    Config serverConfig = configureTransport(new Config(serverTls))) {
                client = Connection.connect(serverName, Pair.cid(), clientAddress, serverAddress, clientConfig);
                ByteBuffer initial = ByteBuffer.allocateDirect(1200);
                SendInfo info = client.send(initial);
                assertNotNull(info);
                initial.flip();
                PacketHeader header = Quiche.headerInfo(initial, 16);
                assertEquals(PacketType.INITIAL, header.type);
                server = Connection.accept(header.destinationId(), null, serverAddress, clientAddress, serverConfig);
                server.recv(initial, new RecvInfo(info.from, info.to));
            }
        }

        void pump() {
            for (int round = 0; round < 256; round++) {
                int count = Pair.transfer(client, server) + Pair.transfer(server, client);
                if (count == 0)
                    return;
            }
            fail("Packet pump did not quiesce");
        }

        void handshake() {
            pump();
            assertTrue(client.isEstablished(), "client handshake");
            assertTrue(server.isEstablished(), "server handshake");
        }

        @Override
        public void close() {
            server.close();
            client.close();
        }
    }

    @Test
    void inMemoryVerifyChainSucceedsAndChecksTrustAndHostname() throws Exception {
        byte[] serverCert = resourceBytes("server-cert.pem");
        byte[] serverKey = resourceBytes("server-key.pem");
        byte[] wrongCert = resourceBytes("peer-ecdsa-cert.pem");

        TlsConfig serverTls = TlsConfig.builder()
                .certChainPem(serverCert)
                .privKeyPem(serverKey)
                .peerVerifyMode(PeerVerifyMode.NONE)
                .build();

        TlsConfig trustedClient = TlsConfig.builder()
                .verifyLocationsPem(serverCert)
                .peerVerifyMode(PeerVerifyMode.VERIFY_CHAIN)
                .build();

        try (TlsPair pair = new TlsPair(trustedClient, serverTls, "localhost")) {
            pair.handshake();
            assertArrayEquals(certDer(serverCert), pair.client.peerCert());
            assertEquals(0, pair.server.peerCert().length);
        }

        // Wrong hostname must fail under VERIFY_CHAIN.
        try (TlsPair pair = new TlsPair(trustedClient, serverTls, "wrong.invalid")) {
            assertEquals(QuicheError.TLS_FAIL, assertThrows(QuicheException.class, pair::pump).error());
        }

        // Wrong trust anchor must fail under VERIFY_CHAIN.
        TlsConfig untrustedClient = TlsConfig.builder()
                .verifyLocationsPem(wrongCert)
                .peerVerifyMode(PeerVerifyMode.VERIFY_CHAIN)
                .build();
        try (TlsPair pair = new TlsPair(untrustedClient, serverTls, "localhost")) {
            assertEquals(QuicheError.TLS_FAIL, assertThrows(QuicheException.class, pair::pump).error());
        }
    }

    @Test
    void inMemoryMutualTlsWithVerifyChainRequiresTrustedClientCert() throws Exception {
        byte[] serverCert = resourceBytes("server-cert.pem");
        byte[] serverKey = resourceBytes("server-key.pem");
        byte[] clientCert = resourceBytes("peer-ecdsa-cert.pem");
        byte[] clientKey = resourceBytes("peer-ecdsa-key.pem");
        byte[] otherCert = resourceBytes("peer2-ecdsa-cert.pem");
        byte[] otherKey = resourceBytes("peer2-ecdsa-key.pem");

        TlsConfig serverTls = TlsConfig.builder()
                .certChainPem(serverCert)
                .privKeyPem(serverKey)
                .verifyLocationsPem(clientCert)
                .peerVerifyMode(PeerVerifyMode.VERIFY_CHAIN)
                .requirePeerCert(true)
                .build();

        TlsConfig goodClient = TlsConfig.builder()
                .certChainPem(clientCert)
                .privKeyPem(clientKey)
                .verifyLocationsPem(serverCert)
                .peerVerifyMode(PeerVerifyMode.VERIFY_CHAIN)
                .build();

        try (TlsPair pair = new TlsPair(goodClient, serverTls, "localhost")) {
            pair.handshake();
            assertArrayEquals(certDer(serverCert), pair.client.peerCert());
            assertArrayEquals(certDer(clientCert), pair.server.peerCert());
        }

        // Anonymous client must be rejected when requirePeerCert is true.
        TlsConfig anonClient = TlsConfig.builder()
                .verifyLocationsPem(serverCert)
                .peerVerifyMode(PeerVerifyMode.VERIFY_CHAIN)
                .build();
        try (TlsPair pair = new TlsPair(anonClient, serverTls, "localhost")) {
            assertEquals(QuicheError.TLS_FAIL, assertThrows(QuicheException.class, pair::pump).error());
        }

        // Client with an untrusted certificate must be rejected.
        TlsConfig untrustedClient = TlsConfig.builder()
                .certChainPem(otherCert)
                .privKeyPem(otherKey)
                .verifyLocationsPem(serverCert)
                .peerVerifyMode(PeerVerifyMode.VERIFY_CHAIN)
                .build();
        try (TlsPair pair = new TlsPair(untrustedClient, serverTls, "localhost")) {
            assertEquals(QuicheError.TLS_FAIL, assertThrows(QuicheException.class, pair::pump).error());
        }

        // Optional client cert (requirePeerCert=false) allows anonymous client.
        TlsConfig optionalServer = TlsConfig.builder()
                .certChainPem(serverCert)
                .privKeyPem(serverKey)
                .verifyLocationsPem(clientCert)
                .peerVerifyMode(PeerVerifyMode.VERIFY_CHAIN)
                .requirePeerCert(false)
                .build();
        try (TlsPair pair = new TlsPair(anonClient, optionalServer, "localhost")) {
            pair.handshake();
            assertEquals(0, pair.server.peerCert().length);
        }
    }

    @Test
    void selfSignedMutualTlsWithVerifyFingerprintPinsBothPeers() throws Exception {
        byte[] serverCert = resourceBytes("peer-ecdsa-cert.pem");
        byte[] serverKey = resourceBytes("peer-ecdsa-key.pem");
        byte[] clientCert = resourceBytes("peer2-ecdsa-cert.pem");
        byte[] clientKey = resourceBytes("peer2-ecdsa-key.pem");
        byte[] serverDer = certDer(serverCert);
        byte[] clientDer = certDer(clientCert);
        byte[] serverFp = sha256(serverDer);
        byte[] clientFp = sha256(clientDer);

        TlsConfig serverTls = TlsConfig.builder()
                .certChainPem(new String(serverCert, StandardCharsets.UTF_8))
                .privKeyPem(new String(serverKey, StandardCharsets.UTF_8))
                .peerVerifyMode(PeerVerifyMode.VERIFY_FINGERPRINT)
                .expectedPeerCertSha256(clientFp)
                .build();

        TlsConfig clientTls = TlsConfig.builder()
                .certChainPem(clientCert)
                .privKeyPem(clientKey)
                .peerVerifyMode(PeerVerifyMode.VERIFY_FINGERPRINT)
                .expectedPeerCertSha256(serverFp)
                .build();

        try (TlsPair pair = new TlsPair(clientTls, serverTls, null)) {
            pair.handshake();
            assertArrayEquals(serverDer, pair.client.peerCert());
            assertArrayEquals(clientDer, pair.server.peerCert());

            // Verify bidirectional stream and datagram exchange over the mTLS session.
            pair.client.streamSend(0, Pair.data("ping".getBytes(StandardCharsets.US_ASCII)), true);
            pair.server.streamSend(1, Pair.data("pong".getBytes(StandardCharsets.US_ASCII)), true);
            pair.client.dgramSend(Pair.data("dg".getBytes(StandardCharsets.US_ASCII)));
            pair.pump();

            ByteBuffer buf = ByteBuffer.allocateDirect(64);
            StreamResult fromClient = pair.server.streamRecv(0, buf);
            assertNotNull(fromClient);
            assertTrue(fromClient.fin);
            assertArrayEquals("ping".getBytes(StandardCharsets.US_ASCII), Pair.take(buf));

            buf.clear();
            StreamResult fromServer = pair.client.streamRecv(1, buf);
            assertNotNull(fromServer);
            assertTrue(fromServer.fin);
            assertArrayEquals("pong".getBytes(StandardCharsets.US_ASCII), Pair.take(buf));

            buf.clear();
            assertEquals(2, pair.server.dgramRecv(buf));
            assertArrayEquals("dg".getBytes(StandardCharsets.US_ASCII), Pair.take(buf));
        }

        // Wrong server fingerprint on client fails handshake.
        byte[] wrongFp = Arrays.copyOf(serverFp, serverFp.length);
        wrongFp[0] ^= 1;
        TlsConfig badClientPin = TlsConfig.builder()
                .certChainPem(clientCert)
                .privKeyPem(clientKey)
                .peerVerifyMode(PeerVerifyMode.VERIFY_FINGERPRINT)
                .expectedPeerCertSha256(wrongFp)
                .build();
        try (TlsPair pair = new TlsPair(badClientPin, serverTls, null)) {
            assertEquals(QuicheError.TLS_FAIL, assertThrows(QuicheException.class, pair::pump).error());
        }

        // Wrong client fingerprint on server fails handshake.
        byte[] wrongClientFp = Arrays.copyOf(clientFp, clientFp.length);
        wrongClientFp[31] ^= 1;
        TlsConfig badServerPin = TlsConfig.builder()
                .certChainPem(serverCert)
                .privKeyPem(serverKey)
                .peerVerifyMode(PeerVerifyMode.VERIFY_FINGERPRINT)
                .expectedPeerCertSha256(wrongClientFp)
                .build();
        try (TlsPair pair = new TlsPair(clientTls, badServerPin, null)) {
            assertEquals(QuicheError.TLS_FAIL, assertThrows(QuicheException.class, pair::pump).error());
        }

        // Anonymous client fails handshake against VERIFY_FINGERPRINT server.
        TlsConfig anonClient = TlsConfig.builder()
                .peerVerifyMode(PeerVerifyMode.VERIFY_FINGERPRINT)
                .expectedPeerCertSha256(serverFp)
                .build();
        try (TlsPair pair = new TlsPair(anonClient, serverTls, null)) {
            assertEquals(QuicheError.TLS_FAIL, assertThrows(QuicheException.class, pair::pump).error());
        }
    }

    @Test
    void selfSignedMutualTlsWithAcceptSelfSignedExposesBothPeerCerts() throws Exception {
        byte[] serverCert = resourceBytes("peer-ecdsa-cert.pem");
        byte[] serverKey = resourceBytes("peer-ecdsa-key.pem");
        byte[] clientCert = resourceBytes("peer2-ecdsa-cert.pem");
        byte[] clientKey = resourceBytes("peer2-ecdsa-key.pem");

        TlsConfig serverTls = TlsConfig.builder()
                .certChainPem(serverCert)
                .privKeyPem(serverKey)
                .peerVerifyMode(PeerVerifyMode.ACCEPT_SELF_SIGNED)
                .build();

        TlsConfig clientTls = TlsConfig.builder()
                .certChainPem(clientCert)
                .privKeyPem(clientKey)
                .peerVerifyMode(PeerVerifyMode.ACCEPT_SELF_SIGNED)
                .build();

        try (TlsPair pair = new TlsPair(clientTls, serverTls, null)) {
            pair.handshake();
            assertArrayEquals(certDer(serverCert), pair.client.peerCert());
            assertArrayEquals(certDer(clientCert), pair.server.peerCert());
        }

        // Anonymous client must still be rejected by ACCEPT_SELF_SIGNED server.
        TlsConfig anonClient = TlsConfig.builder()
                .peerVerifyMode(PeerVerifyMode.ACCEPT_SELF_SIGNED)
                .build();
        try (TlsPair pair = new TlsPair(anonClient, serverTls, null)) {
            assertEquals(QuicheError.TLS_FAIL, assertThrows(QuicheException.class, pair::pump).error());
        }
    }

    @Test
    void validatesTlsConfigAndGuardsMutableConfigMethods() throws Exception {
        byte[] cert = resourceBytes("peer-ecdsa-cert.pem");
        byte[] key = resourceBytes("peer-ecdsa-key.pem");
        byte[] otherKey = resourceBytes("peer2-ecdsa-key.pem");
        byte[] fp = new byte[32];

        // Builder validation.
        assertThrows(IllegalArgumentException.class, () -> TlsConfig.builder().certChainPem(new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> TlsConfig.builder().privKeyPem(new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> TlsConfig.builder().verifyLocationsPem(new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> TlsConfig.builder().expectedPeerCertSha256(new byte[31]));
        assertThrows(IllegalStateException.class, () -> TlsConfig.builder().certChainPem(cert).build());
        assertThrows(IllegalStateException.class, () -> TlsConfig.builder().privKeyPem(key).build());
        assertThrows(IllegalStateException.class, () -> TlsConfig.builder().requirePeerCert(true).build());
        assertThrows(IllegalStateException.class,
                () -> TlsConfig.builder().peerVerifyMode(PeerVerifyMode.NONE).requirePeerCert(true).build());
        assertThrows(IllegalStateException.class,
                () -> TlsConfig.builder().peerVerifyMode(PeerVerifyMode.VERIFY_FINGERPRINT)
                        .expectedPeerCertSha256(fp).requirePeerCert(false).build());
        assertThrows(IllegalStateException.class,
                () -> TlsConfig.builder().peerVerifyMode(PeerVerifyMode.ACCEPT_SELF_SIGNED)
                        .requirePeerCert(false).build());
        assertFalse(TlsConfig.builder().peerVerifyMode(PeerVerifyMode.NONE).requirePeerCert(false).build()
                .requirePeerCert());
        assertThrows(IllegalStateException.class,
                () -> TlsConfig.builder().peerVerifyMode(PeerVerifyMode.VERIFY_FINGERPRINT).build());
        assertThrows(IllegalStateException.class,
                () -> TlsConfig.builder().peerVerifyMode(PeerVerifyMode.NONE).expectedPeerCertSha256(fp).build());
        assertThrows(IllegalStateException.class,
                () -> TlsConfig.builder().peerVerifyMode(PeerVerifyMode.ACCEPT_SELF_SIGNED)
                        .expectedPeerCertSha256(fp).build());

        // Defensive copying on inputs and accessors.
        byte[] certCopy = Arrays.copyOf(cert, cert.length);
        byte[] keyCopy = Arrays.copyOf(key, key.length);
        byte[] fpCopy = Arrays.copyOf(fp, fp.length);
        TlsConfig built = TlsConfig.builder()
                .certChainPem(certCopy)
                .privKeyPem(keyCopy)
                .peerVerifyMode(PeerVerifyMode.VERIFY_FINGERPRINT)
                .expectedPeerCertSha256(fpCopy)
                .build();
        Arrays.fill(certCopy, (byte) 0);
        Arrays.fill(keyCopy, (byte) 0);
        Arrays.fill(fpCopy, (byte) 1);
        assertArrayEquals(cert, built.certChainPem());
        assertArrayEquals(key, built.privKeyPem());
        assertArrayEquals(fp, built.expectedPeerCertSha256());
        assertTrue(built.requirePeerCert());

        // Native validation: invalid PEM, mismatched cert/key, unsupported version.
        TlsConfig invalidPem = TlsConfig.builder()
                .certChainPem("not a pem")
                .privKeyPem(new String(key, StandardCharsets.UTF_8))
                .build();
        assertEquals(QuicheError.TLS_FAIL, assertThrows(QuicheException.class, () -> new Config(invalidPem)).error());

        TlsConfig mismatchedKey = TlsConfig.builder()
                .certChainPem(cert)
                .privKeyPem(otherKey)
                .build();
        assertEquals(QuicheError.TLS_FAIL,
                assertThrows(QuicheException.class, () -> new Config(mismatchedKey)).error());

        TlsConfig minimal = TlsConfig.builder().build();
        assertEquals(QuicheError.UNKNOWN_VERSION,
                assertThrows(QuicheException.class, () -> new Config(0xdeadbeefL, minimal)).error());

        // Guard against mutating TLS settings after constructing Config(TlsConfig).
        try (Config config = new Config(built)) {
            assertThrows(IllegalStateException.class, () -> config.verifyPeer(false));
            assertThrows(IllegalStateException.class, () -> config.loadCertChainFromPemFile("a.pem"));
            assertThrows(IllegalStateException.class, () -> config.loadPrivKeyFromPemFile("b.pem"));
            assertThrows(IllegalStateException.class, () -> config.loadVerifyLocationsFromFile("c.pem"));
            assertThrows(IllegalStateException.class, () -> config.loadVerifyLocationsFromDirectory("dir"));
            assertThrows(IllegalStateException.class, config::enableEarlyData);
            assertThrows(IllegalStateException.class, () -> config.setTicketKey(new byte[48]));
            // Non-TLS/complementary settings remain allowed.
            config.setCurvesList("X25519:P-256").setApplicationProtos("boson-p2p");
        }
    }

    @Test
    void verifyFingerprintDisablesSessionResumptionAndEarlyData() throws Exception {
        byte[] serverCert = resourceBytes("peer-ecdsa-cert.pem");
        byte[] serverKey = resourceBytes("peer-ecdsa-key.pem");
        byte[] clientCert = resourceBytes("peer2-ecdsa-cert.pem");
        byte[] clientKey = resourceBytes("peer2-ecdsa-key.pem");
        byte[] serverFp = sha256(certDer(serverCert));
        byte[] clientFp = sha256(certDer(clientCert));

        // First, establish a normal non-pinned session to obtain a real TLS 1.3 session ticket.
        byte[] ticket;
        TlsConfig openServerTls = TlsConfig.builder()
                .certChainPem(serverCert)
                .privKeyPem(serverKey)
                .peerVerifyMode(PeerVerifyMode.ACCEPT_SELF_SIGNED)
                .build();
        TlsConfig openClientTls = TlsConfig.builder()
                .certChainPem(clientCert)
                .privKeyPem(clientKey)
                .peerVerifyMode(PeerVerifyMode.ACCEPT_SELF_SIGNED)
                .build();
        try (TlsPair initial = new TlsPair(openClientTls, openServerTls, null)) {
            initial.handshake();
            ticket = initial.client.session();
            assertTrue(ticket.length > 0, "expected a TLS session ticket from non-pinned server");
        }

        // A VERIFY_FINGERPRINT server issues no session tickets (SSL_OP_NO_TICKET).
        TlsConfig pinnedServerTls = TlsConfig.builder()
                .certChainPem(serverCert)
                .privKeyPem(serverKey)
                .peerVerifyMode(PeerVerifyMode.VERIFY_FINGERPRINT)
                .expectedPeerCertSha256(clientFp)
                .build();
        TlsConfig pinnedClientTls = TlsConfig.builder()
                .certChainPem(clientCert)
                .privKeyPem(clientKey)
                .peerVerifyMode(PeerVerifyMode.VERIFY_FINGERPRINT)
                .expectedPeerCertSha256(serverFp)
                .build();
        try (TlsPair pinned = new TlsPair(pinnedClientTls, pinnedServerTls, null)) {
            pinned.handshake();
            assertEquals(0, pinned.client.session().length);
            assertFalse(pinned.client.isResumed());
            assertFalse(pinned.server.isResumed());
        }

        // A VERIFY_FINGERPRINT client connection rejects Connection.setSession().
        InetSocketAddress clientAddress = new InetSocketAddress("127.0.0.1", 41010);
        InetSocketAddress serverAddress = new InetSocketAddress("127.0.0.1", 41011);
        byte[] otherFp = Arrays.copyOf(serverFp, serverFp.length);
        otherFp[0] ^= 0x55;
        TlsConfig differentPinClient = TlsConfig.builder()
                .certChainPem(clientCert)
                .privKeyPem(clientKey)
                .peerVerifyMode(PeerVerifyMode.VERIFY_FINGERPRINT)
                .expectedPeerCertSha256(otherFp)
                .build();
        try (Config cfg = configureTransport(new Config(differentPinClient));
                Connection conn = Connection.connect(null, Pair.cid(), clientAddress, serverAddress, cfg)) {
            assertThrows(IllegalStateException.class, () -> conn.setSession(ticket));
        }

        // Even if a non-pinned client attempts to resume with an earlier ticket against a
        // VERIFY_FINGERPRINT server, the server refuses resumption and enforces its pin.
        try (Config clientCfg = configureTransport(new Config(openClientTls));
                Config serverCfg = configureTransport(new Config(pinnedServerTls));
                Connection client = Connection.connect(null, Pair.cid(), clientAddress, serverAddress, clientCfg)) {
            client.setSession(ticket);
            ByteBuffer initial = ByteBuffer.allocateDirect(1200);
            SendInfo info = client.send(initial);
            assertNotNull(info);
            initial.flip();
            PacketHeader header = Quiche.headerInfo(initial, 16);
            try (Connection server = Connection.accept(header.destinationId(), null, serverAddress, clientAddress,
                    serverCfg)) {
                server.recv(initial, new RecvInfo(info.from, info.to));
                for (int round = 0; round < 256; round++) {
                    if (Pair.transfer(client, server) + Pair.transfer(server, client) == 0)
                        break;
                }
                assertTrue(client.isEstablished());
                assertTrue(server.isEstablished());
                assertFalse(client.isResumed());
                assertFalse(server.isResumed());
            }
        }
    }

    private static byte[] establishWithTicketKey(TlsConfig clientTls, TlsConfig serverTls, byte[] ticketKey,
            String serverName, byte[] resumeTicket, boolean expectResumed, byte[] expectedServerPeerCert) {
        InetSocketAddress clientAddress = new InetSocketAddress("127.0.0.1", 41020);
        InetSocketAddress serverAddress = new InetSocketAddress("127.0.0.1", 41021);
        try (Config clientCfg = configureTransport(new Config(clientTls));
                Config serverCfg = configureTransport(new Config(serverTls)).setTicketKey(ticketKey);
                Connection client = Connection.connect(serverName, Pair.cid(), clientAddress, serverAddress,
                        clientCfg)) {
            if (resumeTicket != null)
                client.setSession(resumeTicket);
            ByteBuffer initial = ByteBuffer.allocateDirect(1200);
            SendInfo info = client.send(initial);
            assertNotNull(info);
            initial.flip();
            PacketHeader header = Quiche.headerInfo(initial, 16);
            try (Connection server = Connection.accept(header.destinationId(), null, serverAddress, clientAddress,
                    serverCfg)) {
                server.recv(initial, new RecvInfo(info.from, info.to));
                for (int round = 0; round < 256; round++) {
                    if (Pair.transfer(client, server) + Pair.transfer(server, client) == 0)
                        break;
                }
                assertTrue(client.isEstablished());
                assertTrue(server.isEstablished());
                assertEquals(expectResumed, client.isResumed());
                assertEquals(expectResumed, server.isResumed());
                if (expectedServerPeerCert != null)
                    assertArrayEquals(expectedServerPeerCert, server.peerCert());
                return client.session();
            }
        }
    }

    @Test
    void resumptionIsScopedToClientCertificatePolicy() throws Exception {
        byte[] serverCert = resourceBytes("server-cert.pem");
        byte[] serverKey = resourceBytes("server-key.pem");
        byte[] clientCert = resourceBytes("peer-ecdsa-cert.pem");
        byte[] clientKey = resourceBytes("peer-ecdsa-key.pem");
        byte[] otherCert = resourceBytes("peer2-ecdsa-cert.pem");
        byte[] otherKey = resourceBytes("peer2-ecdsa-key.pem");
        byte[] sharedTicketKey = new byte[48];
        for (int i = 0; i < sharedTicketKey.length; i++)
            sharedTicketKey[i] = (byte) (i + 1);

        TlsConfig noneServer = TlsConfig.builder()
                .certChainPem(serverCert)
                .privKeyPem(serverKey)
                .peerVerifyMode(PeerVerifyMode.NONE)
                .build();
        TlsConfig strictServer = TlsConfig.builder()
                .certChainPem(serverCert)
                .privKeyPem(serverKey)
                .verifyLocationsPem(clientCert)
                .peerVerifyMode(PeerVerifyMode.VERIFY_CHAIN)
                .requirePeerCert(true)
                .build();
        TlsConfig otherCaStrictServer = TlsConfig.builder()
                .certChainPem(serverCert)
                .privKeyPem(serverKey)
                .verifyLocationsPem(otherCert)
                .peerVerifyMode(PeerVerifyMode.VERIFY_CHAIN)
                .requirePeerCert(true)
                .build();
        TlsConfig selfSignedServer = TlsConfig.builder()
                .certChainPem(serverCert)
                .privKeyPem(serverKey)
                .peerVerifyMode(PeerVerifyMode.ACCEPT_SELF_SIGNED)
                .build();

        TlsConfig anonClient = TlsConfig.builder()
                .verifyLocationsPem(serverCert)
                .peerVerifyMode(PeerVerifyMode.VERIFY_CHAIN)
                .build();
        TlsConfig trustedClient = TlsConfig.builder()
                .certChainPem(clientCert)
                .privKeyPem(clientKey)
                .verifyLocationsPem(serverCert)
                .peerVerifyMode(PeerVerifyMode.VERIFY_CHAIN)
                .build();
        TlsConfig otherClient = TlsConfig.builder()
                .certChainPem(otherCert)
                .privKeyPem(otherKey)
                .verifyLocationsPem(serverCert)
                .peerVerifyMode(PeerVerifyMode.VERIFY_CHAIN)
                .build();

        // 1. Anonymous ticket from NONE server cannot resume on strict VERIFY_CHAIN or ACCEPT_SELF_SIGNED.
        byte[] anonTicket = establishWithTicketKey(anonClient, noneServer, sharedTicketKey, "localhost", null, false,
                null);
        assertTrue(anonTicket.length > 0);
        assertEquals(QuicheError.TLS_FAIL, assertThrows(QuicheException.class,
                () -> establishWithTicketKey(anonClient, strictServer, sharedTicketKey, "localhost", anonTicket,
                        false, null)).error());
        assertEquals(QuicheError.TLS_FAIL, assertThrows(QuicheException.class,
                () -> establishWithTicketKey(anonClient, selfSignedServer, sharedTicketKey, "localhost", anonTicket,
                        false, null)).error());

        // 2. Ticket from ACCEPT_SELF_SIGNED cannot resume on strict VERIFY_CHAIN with a different trust policy.
        byte[] selfSignedTicket = establishWithTicketKey(otherClient, selfSignedServer, sharedTicketKey, "localhost",
                null, false, certDer(otherCert));
        assertTrue(selfSignedTicket.length > 0);
        assertEquals(QuicheError.TLS_FAIL, assertThrows(QuicheException.class,
                () -> establishWithTicketKey(otherClient, strictServer, sharedTicketKey, "localhost",
                        selfSignedTicket, false, null)).error());

        // 3. Ticket from strict VERIFY_CHAIN with one trust store cannot resume on strict VERIFY_CHAIN with another.
        byte[] otherCaTicket = establishWithTicketKey(otherClient, otherCaStrictServer, sharedTicketKey, "localhost",
                null, false, certDer(otherCert));
        assertTrue(otherCaTicket.length > 0);
        assertEquals(QuicheError.TLS_FAIL, assertThrows(QuicheException.class,
                () -> establishWithTicketKey(otherClient, strictServer, sharedTicketKey, "localhost", otherCaTicket,
                        false, null)).error());

        // 4. Legitimate same-policy resumption across servers sharing a ticket key still works and preserves peerCert.
        byte[] mtlsTicket = establishWithTicketKey(trustedClient, strictServer, sharedTicketKey, "localhost", null,
                false, certDer(clientCert));
        assertTrue(mtlsTicket.length > 0);
        establishWithTicketKey(trustedClient, strictServer, sharedTicketKey, "localhost", mtlsTicket, true,
                certDer(clientCert));
    }
}
