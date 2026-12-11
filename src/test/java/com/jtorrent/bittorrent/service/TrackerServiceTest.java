package com.jtorrent.bittorrent.service;

import com.jtorrent.bittorrent.model.Peer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class TrackerServiceTest {

    private final TrackerService tracker = new TrackerService();
    private static final byte[] HASH = new byte[20];
    private static final String PEER_ID = "-JT0001-123456789012";

    @Test
    void parsesCompactPeers() {
        byte[] blob = {10, 0, 0, 1, 0x1A, (byte) 0xE1, (byte) 192, (byte) 168, 1, 2, 0, 80, 1, 2, 3};
        assertEquals(List.of(new Peer("10.0.0.1", 6881), new Peer("192.168.1.2", 80)),
                tracker.parseCompactPeers(blob));
    }

    @Test
    void parsesCompactIpv6PeersAndExtractsCombined() throws Exception {
        byte[] ipv6Addr = InetAddress.getByName("2001:db8::1").getAddress();
        ByteBuffer buf = ByteBuffer.allocate(36);
        buf.put(ipv6Addr).putShort((short) 6881);
        buf.put(new byte[16]).putShort((short) 0); // port 0 skipped

        List<Peer> v6Peers = tracker.parseCompactPeers6(buf.array());
        assertEquals(1, v6Peers.size());
        Peer v6 = v6Peers.get(0);
        assertEquals(6881, v6.port());
        assertEquals(InetAddress.getByName("2001:db8::1"), InetAddress.getByName(v6.ip()));
        assertTrue(v6.toString().startsWith("[") && v6.toString().endsWith("]:6881"));

        byte[] v4Blob = {10, 0, 0, 1, 0x1A, (byte) 0xE1};
        List<Peer> combined = tracker.extractPeers(Map.of("peers", v4Blob, "peers6", buf.array()));
        assertEquals(2, combined.size());
    }

    @Test
    void parsesDictionaryPeers() {
        List<Object> peers = List.of(
                Map.of("ip", "1.2.3.4".getBytes(StandardCharsets.UTF_8), "port", 51413L),
                Map.of("ip", "5.6.7.8".getBytes(StandardCharsets.UTF_8), "port", 0L));
        assertEquals(List.of(new Peer("1.2.3.4", 51413)), tracker.parseCompactPeers(peers));
        assertTrue(tracker.parseCompactPeers(null).isEmpty());
    }

    @Test
    void announceUrlUsesCorrectSeparatorAndSessionKey() {
        assertTrue(TrackerService.buildAnnounceUrl("http://t/announce", HASH, PEER_ID, 0, 10, null)
                .startsWith("http://t/announce?info_hash="));
        String withQuery = TrackerService.buildAnnounceUrl("http://t/announce?passkey=abc",
                HASH, PEER_ID, 5, 10, "started", 0x1234ABCD);
        assertTrue(withQuery.startsWith("http://t/announce?passkey=abc&info_hash="));
        assertTrue(withQuery.contains("&downloaded=5&left=10"));
        assertTrue(withQuery.contains("&key=1234ABCD"));
        assertTrue(withQuery.endsWith("&event=started"));
    }

    @Test
    void percentEncodesBinary() {
        assertEquals("%00%FFab-", TrackerService.percentEncode(new byte[]{0, (byte) 0xFF, 'a', 'b', '-'}));
    }

    @Test
    void mapsEventCodes() {
        assertEquals(0, TrackerService.eventCode(null));
        assertEquals(1, TrackerService.eventCode("completed"));
        assertEquals(2, TrackerService.eventCode("started"));
        assertEquals(3, TrackerService.eventCode("stopped"));
    }

    @Test
    void validatesUdpResponses() throws IOException {
        byte[] ok = ByteBuffer.allocate(16).putInt(0).putInt(99).putLong(1234L).array();
        assertEquals(1234L, TrackerService.checkUdpResponse(ok, 16, 0, 99, 16).getLong());

        assertThrows(IOException.class, () -> TrackerService.checkUdpResponse(ok, 16, 0, 98, 16), "txid mismatch");
        assertThrows(IOException.class, () -> TrackerService.checkUdpResponse(ok, 4, 0, 99, 16), "too short");
        assertThrows(IOException.class, () -> TrackerService.checkUdpResponse(ok, 12, 0, 99, 16), "below min length");

        byte[] err = ByteBuffer.allocate(13).putInt(3).putInt(99).put("nope!".getBytes(StandardCharsets.UTF_8)).array();
        IOException e = assertThrows(IOException.class, () -> TrackerService.checkUdpResponse(err, 13, 0, 99, 16));
        assertTrue(e.getMessage().contains("nope!"));
    }

    @Test
    void retriesUdpTrackerWithBackoffAndSendsStableSessionKey() throws Exception {
        TrackerService fastTracker = new TrackerService(30, 2);
        AtomicInteger connectPackets = new AtomicInteger();
        AtomicInteger announcePackets = new AtomicInteger();
        AtomicInteger receivedSessionKey = new AtomicInteger();

        try (DatagramSocket server = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            int port = server.getLocalPort();
            Thread responder = Thread.ofVirtual().start(() -> {
                byte[] buf = new byte[512];
                try {
                    while (!server.isClosed()) {
                        DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                        server.receive(pkt);
                        ByteBuffer req = ByteBuffer.wrap(buf, 0, pkt.getLength());
                        req.getLong(); // connection_id
                        int action = req.getInt();
                        int txId = req.getInt();

                        if (action == 0) {
                            // Drop first connect packet to force a retry
                            if (connectPackets.incrementAndGet() == 1) continue;
                            byte[] res = ByteBuffer.allocate(16).putInt(0).putInt(txId).putLong(777L).array();
                            server.send(new DatagramPacket(res, res.length, pkt.getAddress(), pkt.getPort()));
                        } else if (action == 1) {
                            // Drop first announce packet to force a retry
                            if (announcePackets.incrementAndGet() == 1) continue;
                            receivedSessionKey.set(req.getInt(88));
                            byte[] res = ByteBuffer.allocate(26)
                                    .putInt(1).putInt(txId).putInt(60).putInt(1).putInt(2)
                                    .put(new byte[]{127, 0, 0, 1, 0x1A, (byte) 0xE1})
                                    .array();
                            server.send(new DatagramPacket(res, res.length, pkt.getAddress(), pkt.getPort()));
                            return;
                        }
                    }
                } catch (IOException ignored) {
                }
            });

            Map<String, Object> response = fastTracker.getPeersUDP(
                    "udp://127.0.0.1:" + port + "/announce", HASH, PEER_ID, 0, 100, "started");
            responder.join(2000);

            assertEquals(2, connectPackets.get(), "should retry dropped connect packet");
            assertEquals(2, announcePackets.get(), "should retry dropped announce packet");
            assertEquals(fastTracker.getSessionKey(), receivedSessionKey.get());
            assertEquals(List.of(new Peer("127.0.0.1", 6881)), fastTracker.extractPeers(response));
        }
    }
}
