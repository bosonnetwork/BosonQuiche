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

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class ConnectionTest {
    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "::1"})
    void verifiedHandshakeAndBidirectionalStreams(String host) {
        try (Pair pair = new Pair(host, "boson-test", true)) {
            pair.handshake();
            assertFalse(pair.client.isServer());
            assertTrue(pair.server.isServer());
            assertArrayEquals("boson-test".getBytes(StandardCharsets.US_ASCII), pair.client.applicationProto());
            assertArrayEquals("localhost".getBytes(StandardCharsets.US_ASCII), pair.server.serverName());
            assertTrue(pair.client.peerCert().length > 0);
            assertFalse(pair.client.isResumed());
            assertFalse(pair.client.isInEarlyData());
            assertNull(pair.client.peerError());
            assertEquals(pair.clientAddress, pair.client.pathStats(0).localAddress);
            assertEquals(pair.serverAddress, pair.client.pathStats(0).peerAddress);
            byte[] payload = new byte[32768];
            Arrays.fill(payload, (byte) 0x8a);
            ByteBuffer input = Pair.data(payload);
            int accepted = pair.client.streamSend(0, input, true);
            assertTrue(accepted > 0 && accepted < payload.length, "Exercise an actual partial native stream write");
            pair.client.streamPriority(0, 2, true);
            pair.pump();
            while (input.hasRemaining()) {
                int before = input.position();
                pair.client.streamSend(0, input, true);
                pair.pump();
                assertTrue(input.position() > before, "Stream must progress after peer ACKs");
            }

            assertTrue(pair.server.streamReadable(0));
            assertTrue(pair.server.isReadable());
            assertTrue(Arrays.stream(pair.server.readable()).anyMatch(id -> id == 0));
            ByteBuffer received = ByteBuffer.allocateDirect(payload.length);
            StreamResult result = pair.server.streamRecv(0, received);
            assertNotNull(result);
            assertTrue(result.fin);
            assertArrayEquals(payload, Pair.take(received));
            assertTrue(pair.server.streamFinished(0));
            pair.server.streamSend(0, Pair.data(new byte[]{9, 8, 7}), true);
            pair.pump();
            received.clear();
            result = pair.client.streamRecv(0, received);
            assertNotNull(result);
            assertTrue(result.fin);
            assertArrayEquals(new byte[]{9, 8, 7}, Pair.take(received));
            assertEquals(QuicheError.INVALID_STREAM_STATE,
                    assertThrows(QuicheException.class, () -> pair.client.streamRecv(0, received.clear())).error());
            assertTrue(pair.client.stats().sent > 0);
            assertTrue(pair.client.stats().recv > 0);
            assertTrue(pair.client.stats().sentBytes > 0);
            assertEquals(20, pair.client.peerTransportParams().peerInitialMaxStreamsBidi);
            assertTrue(pair.client.pathStats(0).rtt > 0);
            assertTrue(pair.client.timeoutAsNanos() > 0);
            assertTrue(pair.client.maxSendUdpPayloadSize() >= 1200);
            assertTrue(pair.client.sendQuantum() > 0);
            assertTrue(pair.client.peerStreamsLeftBidi() > 0);
            assertTrue(pair.client.peerStreamsLeftUni() > 0);
            assertTrue(pair.client.traceId().length > 0);
            assertTrue(pair.client.sourceId().length > 0);
            assertTrue(pair.client.destinationId().length > 0);
            assertTrue(pair.client.sourceIds().length > 0);
            assertTrue(pair.client.paths(pair.clientAddress).length > 0);
        }
    }

    @Test
    void datagramsQueuesPurgeAndCallbacks() {
        try (Pair pair = new Pair()) {
            pair.handshake();
            assertTrue(pair.client.dgramMaxWritableLen() > 0);
            assertEquals(-1, pair.server.dgramRecv(ByteBuffer.allocateDirect(128)));
            pair.client.dgramSend(Pair.data(new byte[]{1}));
            pair.client.dgramSend(Pair.data(new byte[]{2}));
            assertEquals(2, pair.client.dgramSendQueueLen());
            pair.client.dgramPurgeOutgoing(data -> data[0] == 1);
            assertEquals(1, pair.client.dgramSendQueueLen());
            assertThrows(IllegalStateException.class, () -> pair.client.dgramPurgeOutgoing(data -> {
                pair.client.close();

                return false;
            }));
            assertFalse(pair.client.isDisposed());
            RuntimeException error = new RuntimeException("predicate failed");
            assertSame(error, assertThrows(RuntimeException.class, () -> pair.client.dgramPurgeOutgoing(data -> {
                throw error;
            })));
            pair.pump();
            assertEquals(1, pair.server.dgramRecvQueueLen());
            assertEquals(1, pair.server.dgramRecvFrontLen());
            ByteBuffer out = ByteBuffer.allocateDirect(128);
            assertEquals(1, pair.server.dgramRecv(out));
            assertArrayEquals(new byte[]{2}, Pair.take(out));
            assertEquals(0, pair.server.dgramRecvQueueByteSize());
            assertEquals(0, pair.client.dgramSendQueueByteSize());
            assertFalse(pair.client.isDgramSendQueueFull());
            assertFalse(pair.server.isDgramRecvQueueFull());
        }
    }

    @Test
    void rejectsUntrustedCertificate() {
        try (Pair pair = new Pair("127.0.0.1", "boson-test", false)) {
            QuicheException error = assertThrows(QuicheException.class, pair::pump);
            assertEquals(QuicheError.TLS_FAIL, error.error());
            assertFalse(pair.client.isEstablished());
        }
    }

    @Test
    void closeErrorsAndStreamReset() {
        try (Pair pair = new Pair()) {
            pair.handshake();
            pair.client.streamSend(0, Pair.data(new byte[]{1, 2}), false);
            pair.pump();
            pair.client.streamShutdown(0, Shutdown.WRITE, 42);
            pair.pump();
            QuicheException error = assertThrows(QuicheException.class,
                    () -> pair.server.streamRecv(0, ByteBuffer.allocateDirect(32)));
            assertEquals(QuicheError.STREAM_RESET, error.error());
            assertEquals(42, error.streamErrorCode());
            pair.client.close(true, 123, new byte[]{4, 5});
            pair.pump();
            assertNotNull(pair.client.localError());
            assertNotNull(pair.server.peerError());
            assertTrue(pair.server.peerError().application);
            assertEquals(123, pair.server.peerError().code);
            assertArrayEquals(new byte[]{4, 5}, pair.server.peerError().reason());
            assertTrue(pair.server.isDraining());
        }
    }

    @Test
    void timerDrivesRecoveryAfterLostInitial() {
        try (Config config = Pair.config("boson-test");
                Connection client = Connection.connect("localhost", Pair.cid(), new java.net.InetSocketAddress(
                        "127.0.0.1", 10000), new java.net.InetSocketAddress("127.0.0.1", 10001), config)) {
            ByteBuffer packet = ByteBuffer.allocateDirect(1350);
            assertNotNull(client.send(packet));
            while (client.send(packet.clear()) != null) {
                /* Drop all handshake datagrams. */
            }

            long timeout = client.timeoutAsNanos();
            assertTrue(timeout > 0);
            LockSupport.parkNanos(timeout + 5_000_000);
            client.onTimeout();
            assertNotNull(client.send(packet.clear()));
        }
    }

    @Test
    void idleTimeoutAndConcurrentDispose() throws InterruptedException {
        try (Config config = Pair.config("boson-test");
                Connection client = Connection.connect("localhost", Pair.cid(), new java.net.InetSocketAddress(
                        "127.0.0.1", 10000), new java.net.InetSocketAddress("127.0.0.1", 10001), config)) {
            client.setMaxIdleTimeout(5);
            ByteBuffer packet = ByteBuffer.allocateDirect(1350);
            while (client.send(packet.clear()) != null) {
                /* Drop packets to exercise idle expiry. */
            }

            long deadline = System.nanoTime() + 5_000_000_000L;
            while (!client.isClosed() && System.nanoTime() < deadline) {
                LockSupport.parkNanos(client.timeoutAsNanos() + 5_000_000);
                client.onTimeout();
            }

            assertTrue(client.isClosed());
            assertTrue(client.isTimedOut());
        }

        try (Pair pair = new Pair()) {
            pair.handshake();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            CountDownLatch started = new CountDownLatch(1);
            Thread reader = new Thread(() -> {
                started.countDown();

                try {
                    for (int i = 0; i < 10000; i++)
                        pair.client.stats();
                } catch (IllegalStateException expected) {
                    /* Disposal raced with a query. */
                } catch (Throwable unexpected) {
                    failure.set(unexpected);
                }
            });
            reader.start();
            started.await();
            pair.client.close();
            reader.join();
            assertNull(failure.get());
            assertThrows(IllegalStateException.class, pair.client::stats);
        }
    }

    @Test
    void buffersAndAddressesAreCheckedBeforeNativeCalls() {
        try (Pair pair = new Pair()) {
            assertThrows(NullPointerException.class, () -> pair.client.recv(null, new RecvInfo(pair.serverAddress, pair.clientAddress)));
            assertThrows(NullPointerException.class, () -> pair.client.recv(ByteBuffer.allocateDirect(100), null));
            assertThrows(NullPointerException.class, () -> pair.client.send(null));
            assertThrows(NullPointerException.class, () -> pair.client.sendOnPath(null, pair.clientAddress, pair.serverAddress));
            assertThrows(NullPointerException.class, () -> pair.client.streamSend(0, null, false));
            assertThrows(NullPointerException.class, () -> pair.client.streamRecv(0, null));
            assertThrows(NullPointerException.class, () -> pair.client.streamShutdown(0, null, 0));
            assertThrows(NullPointerException.class, () -> pair.client.probePath(null, pair.serverAddress));
            assertThrows(NullPointerException.class, () -> pair.client.probePath(pair.clientAddress, null));
            assertThrows(NullPointerException.class, () -> pair.client.migrate(null, pair.serverAddress));
            assertThrows(NullPointerException.class, () -> pair.client.migrate(pair.clientAddress, null));
            assertThrows(NullPointerException.class, () -> pair.client.isPathValidated(pair.clientAddress, null));
            assertThrows(NullPointerException.class, () -> pair.client.sendQuantumOnPath(pair.clientAddress, null));
            assertThrows(NullPointerException.class, () -> pair.client.sendAckElicitingOnPath(pair.clientAddress, null));
            assertThrows(IllegalArgumentException.class, () -> pair.client.recv(ByteBuffer.allocateDirect(100)
                    .asReadOnlyBuffer(), new RecvInfo(pair.serverAddress, pair.clientAddress)));
            assertThrows(IllegalArgumentException.class, () -> pair.client.send(ByteBuffer.allocate(100)));
            assertThrows(IllegalArgumentException.class,
                    () -> new RecvInfo(java.net.InetSocketAddress.createUnresolved("invalid.test", 10),
                            pair.clientAddress));
            assertThrows(IllegalArgumentException.class, () -> pair.client.newScid(new byte[21], new byte[16], false));
            ByteBuffer tooSmall = ByteBuffer.allocateDirect(20);
            assertNull(pair.server.send(tooSmall));
            assertEquals(0, tooSmall.position());
        }
    }

    @Test
    void streamReadinessCapacityStopSendingDgramTooShortAndTransportClose() {
        try (Pair pair = new Pair()) {
            pair.handshake();
            assertEquals(-1, pair.server.streamReadableNext());
            assertTrue(pair.client.timeoutAsMillis() >= 0);

            // Open stream 0 and exercise streamCapacity / streamWritable / writable / streamWritableNext.
            assertEquals(4, pair.client.streamSend(0, Pair.data(new byte[]{1, 2, 3, 4}), false));
            assertTrue(pair.client.streamCapacity(0) > 0);
            assertTrue(pair.client.streamWritable(0, 64));
            assertFalse(pair.client.streamWritable(0, 10_000_000));
            pair.pump();

            assertEquals(0, pair.server.streamReadableNext());
            ByteBuffer out = ByteBuffer.allocateDirect(32);
            StreamResult first = pair.server.streamRecv(0, out);
            assertNotNull(first);
            assertEquals(4, first.bytes);
            assertEquals(-1, pair.server.streamReadableNext());

            // Lower the watermark back below available capacity so writable() reports stream 0.
            assertTrue(pair.client.streamWritable(0, 16));
            long[] writableStreams = pair.client.writable();
            assertTrue(Arrays.stream(writableStreams).anyMatch(id -> id == 0));

            // Open stream 4 and exercise streamWritableNext() (returns each newly armed stream once).
            assertEquals(1, pair.client.streamSend(4, Pair.data(new byte[]{1}), false));
            assertEquals(4, pair.client.streamWritableNext());
            assertEquals(-1, pair.client.streamWritableNext());

            // STOP_SENDING via Shutdown.READ propagates STREAM_STOPPED with the application error code.
            pair.server.streamShutdown(0, Shutdown.READ, 77);
            pair.pump();
            QuicheException stopped = assertThrows(QuicheException.class,
                    () -> pair.client.streamSend(0, Pair.data(new byte[]{5}), false));
            assertEquals(QuicheError.STREAM_STOPPED, stopped.error());
            assertEquals(77, stopped.streamErrorCode());

            // Datagram receive into a too-short buffer reports BUFFER_TOO_SHORT without advancing position.
            pair.client.dgramSend(Pair.data(new byte[]{10, 20, 30, 40}));
            pair.pump();
            assertEquals(4, pair.server.dgramRecvFrontLen());
            ByteBuffer tooSmallDgram = ByteBuffer.allocateDirect(2);
            assertEquals(QuicheError.BUFFER_TOO_SHORT,
                    assertThrows(QuicheException.class, () -> pair.server.dgramRecv(tooSmallDgram)).error());
            assertEquals(0, tooSmallDgram.position());
            pair.client.dgramSend(Pair.data(new byte[]{50, 60}));
            pair.pump();
            out.clear();
            assertEquals(2, pair.server.dgramRecv(out));
            assertArrayEquals(new byte[]{50, 60}, Pair.take(out));

            // Transport-level close (application = false) and defensive-copy isolation on ConnectionError.reason().
            byte[] reason = {7, 8, 9};
            pair.client.close(false, 9, reason);
            reason[0] = 0;
            pair.pump();
            ConnectionError localErr = pair.client.localError();
            ConnectionError peerErr = pair.server.peerError();
            assertNotNull(localErr);
            assertNotNull(peerErr);
            assertFalse(localErr.application);
            assertFalse(peerErr.application);
            assertEquals(9, peerErr.code);
            byte[] copiedReason = peerErr.reason();
            assertArrayEquals(new byte[]{7, 8, 9}, copiedReason);
            copiedReason[0] = 0;
            assertArrayEquals(new byte[]{7, 8, 9}, peerErr.reason());
        }
    }

    @Test
    void retryAcceptWithOriginalDestinationConnectionId() {
        java.net.InetSocketAddress clientAddr = new java.net.InetSocketAddress("127.0.0.1", 41000);
        java.net.InetSocketAddress serverAddr = new java.net.InetSocketAddress("127.0.0.1", 41001);
        try (Config clientConfig = Pair.config("boson-test");
                Config serverConfig = Pair.config("boson-test")) {
            serverConfig.loadCertChainFromPemFile(Pair.resource("server-cert.pem"))
                    .loadPrivKeyFromPemFile(Pair.resource("server-key.pem"));
            clientConfig.verifyPeer(true).loadVerifyLocationsFromFile(Pair.resource("server-cert.pem"));

            try (Connection client = Connection.connect("localhost", Pair.cid(), clientAddr, serverAddr, clientConfig)) {
                ByteBuffer buf = ByteBuffer.allocateDirect(1350);
                SendInfo initialInfo = client.send(buf);
                assertNotNull(initialInfo);
                buf.flip();
                PacketHeader initialHeader = Quiche.headerInfo(buf, 16);
                assertEquals(PacketType.INITIAL, initialHeader.type);

                byte[] originalDcid = initialHeader.destinationId();
                byte[] retryScid = Pair.cid();
                byte[] token = {11, 22, 33, 44};
                ByteBuffer retryPacket = ByteBuffer.allocateDirect(1350);
                int retryLen = Quiche.retry(initialHeader.sourceId(), originalDcid, retryScid, token,
                        initialHeader.version, retryPacket);
                assertTrue(retryLen > 0);
                retryPacket.flip();
                assertEquals(retryLen, client.recv(retryPacket, new RecvInfo(serverAddr, clientAddr)));

                buf.clear();
                SendInfo retriedInfo = client.send(buf);
                assertNotNull(retriedInfo);
                buf.flip();
                PacketHeader retriedHeader = Quiche.headerInfo(buf, 16);
                assertEquals(PacketType.INITIAL, retriedHeader.type);
                assertArrayEquals(retryScid, retriedHeader.destinationId());
                assertArrayEquals(token, retriedHeader.token());

                try (Connection server = Connection.accept(retryScid, originalDcid, serverAddr, clientAddr, serverConfig)) {
                    server.recv(buf, new RecvInfo(retriedInfo.from, retriedInfo.to));
                    for (int round = 0; round < 64 && (!client.isEstablished() || !server.isEstablished()); round++) {
                        Pair.transfer(server, client);
                        Pair.transfer(client, server);
                    }
                    assertTrue(client.isEstablished());
                    assertTrue(server.isEstablished());

                    client.streamSend(0, Pair.data(new byte[]{42}), true);
                    Pair.transfer(client, server);
                    ByteBuffer out = ByteBuffer.allocateDirect(16);
                    StreamResult result = server.streamRecv(0, out);
                    assertNotNull(result);
                    assertTrue(result.fin);
                    assertArrayEquals(new byte[]{42}, Pair.take(out));
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "::1"})
    void zeroAllocSendPacketAndDefaultRecvCompleteHandshakeAndStreams(String host) {
        try (Pair pair = new Pair(host, "boson-test", true)) {
            ByteBuffer wire = ByteBuffer.allocateDirect(1400);
            long[] delay = {-1L};
            for (int round = 0; round < 64 && (!pair.client.isEstablished() || !pair.server.isEstablished()); round++) {
                transferFast(pair.client, pair.server, wire, delay);
                transferFast(pair.server, pair.client, wire, null);
            }
            assertTrue(pair.client.isEstablished());
            assertTrue(pair.server.isEstablished());
            assertTrue(delay[0] >= 0L);

            byte[] payload = new byte[16384];
            Arrays.fill(payload, (byte) 0x5c);
            ByteBuffer input = Pair.data(payload);
            while (input.hasRemaining()) {
                pair.client.streamSend(0, input, true);
                transferFast(pair.client, pair.server, wire, null);
                transferFast(pair.server, pair.client, wire, null);
            }
            ByteBuffer received = ByteBuffer.allocateDirect(payload.length);
            StreamResult res = pair.server.streamRecv(0, received);
            assertNotNull(res);
            assertTrue(res.fin);
            assertArrayEquals(payload, Pair.take(received));
        }
    }

    @Test
    void sendPacketAndDefaultRecvValidateArgumentsAndLifecycle() throws Exception {
        byte[] localIp = java.net.InetAddress.getByName("fe80::1").getAddress();
        byte[] peerIp = java.net.InetAddress.getByName("fe80::2").getAddress();
        java.net.InetSocketAddress clientAddr = new java.net.InetSocketAddress(
                java.net.Inet6Address.getByAddress(null, localIp, 7), 42000);
        java.net.InetSocketAddress serverAddr = new java.net.InetSocketAddress(
                java.net.Inet6Address.getByAddress(null, peerIp, 9), 42001);

        try (Config clientConfig = Pair.config("boson-test");
                Config serverConfig = Pair.config("boson-test")) {
            serverConfig.loadCertChainFromPemFile(Pair.resource("server-cert.pem"))
                    .loadPrivKeyFromPemFile(Pair.resource("server-key.pem"));
            clientConfig.verifyPeer(true).loadVerifyLocationsFromFile(Pair.resource("server-cert.pem"));

            try (Connection client = Connection.connect("localhost", Pair.cid(), clientAddr, serverAddr, clientConfig)) {
                ByteBuffer wire = ByteBuffer.allocateDirect(1400);
                // Empty delay array must fail before consuming any packet from quiche.
                assertThrows(IllegalArgumentException.class, () -> client.sendPacket(wire, new long[0]));
                assertEquals(0, wire.position());

                // Heap and read-only buffers are rejected.
                assertThrows(IllegalArgumentException.class, () -> client.sendPacket(ByteBuffer.allocate(1400)));
                assertThrows(IllegalArgumentException.class, () -> client.sendPacket(wire.asReadOnlyBuffer()));
                assertThrows(IllegalArgumentException.class, () -> client.recv(ByteBuffer.allocate(1400)));
                assertThrows(IllegalArgumentException.class, () -> client.recv(wire.asReadOnlyBuffer()));

                // Undersized buffer cannot fit the padded Initial packet: returns DONE (-1) without advancing.
                ByteBuffer tiny = ByteBuffer.allocateDirect(4);
                assertEquals(-1, client.sendPacket(tiny));
                assertEquals(0, tiny.position());

                // Empty buffer throws BUFFER_TOO_SHORT without advancing; unparseable datagram is ignored.
                ByteBuffer empty = ByteBuffer.allocateDirect(0);
                assertEquals(QuicheError.BUFFER_TOO_SHORT,
                        assertThrows(QuicheException.class, () -> client.recv(empty)).error());
                assertEquals(0, empty.position());
                ByteBuffer malformed = ByteBuffer.allocateDirect(4);
                malformed.put(new byte[]{0, 1, 2, 3}).flip();
                assertEquals(4, client.recv(malformed));
                assertEquals(4, malformed.position());

                // Non-zero starting position is preserved and advanced by exact written length.
                wire.position(16);
                long[] delay = {-1L};
                int initialLen = client.sendPacket(wire, delay);
                assertTrue(initialLen > 0);
                assertEquals(16 + initialLen, wire.position());
                assertTrue(delay[0] >= 0L);

                // Server accepts and receives the Initial packet via default-path recv(ByteBuffer) over scoped IPv6.
                wire.limit(16 + initialLen).position(16);
                try (Connection server = Connection.accept(Pair.cid(), null, serverAddr, clientAddr, serverConfig)) {
                    int consumed = server.recv(wire);
                    assertEquals(initialLen, consumed);
                    assertEquals(16 + initialLen, wire.position());
                    for (int round = 0; round < 64 && (!client.isEstablished() || !server.isEstablished()); round++) {
                        transferFast(client, server, wire, null);
                        transferFast(server, client, wire, null);
                    }
                    assertTrue(client.isEstablished());
                    assertTrue(server.isEstablished());

                    // Drain any remaining ACK packets, then verify DONE (-1) leaves position and delay untouched.
                    transferFast(client, server, wire, null);
                    wire.clear();
                    wire.position(24);
                    delay[0] = 999L;
                    assertEquals(-1, client.sendPacket(wire, delay));
                    assertEquals(24, wire.position());
                    assertEquals(999L, delay[0]);
                }

                // Closed connection rejects both recv(ByteBuffer) and sendPacket(ByteBuffer).
                client.close();
                wire.clear();
                assertThrows(IllegalStateException.class, () -> client.sendPacket(wire));
                assertThrows(IllegalStateException.class, () -> client.recv(wire));
            }
        }
    }

    private static void transferFast(Connection sender, Connection receiver, ByteBuffer wire, long[] delayOut) {
        while (true) {
            wire.clear();
            int written = delayOut == null ? sender.sendPacket(wire) : sender.sendPacket(wire, delayOut);
            if (written < 0)
                return;

            assertEquals(written, wire.position());
            wire.flip();
            while (wire.hasRemaining()) {
                int consumed = receiver.recv(wire);
                if (consumed < 0)
                    break;
            }
        }
    }
}
