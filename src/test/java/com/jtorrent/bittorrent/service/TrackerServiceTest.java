package com.jtorrent.bittorrent.service;

import com.jtorrent.bittorrent.model.Peer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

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
    void parsesDictionaryPeers() {
        List<Object> peers = List.of(
                Map.of("ip", "1.2.3.4".getBytes(StandardCharsets.UTF_8), "port", 51413L),
                Map.of("ip", "5.6.7.8".getBytes(StandardCharsets.UTF_8), "port", 0L));
        assertEquals(List.of(new Peer("1.2.3.4", 51413)), tracker.parseCompactPeers(peers));
        assertTrue(tracker.parseCompactPeers(null).isEmpty());
    }

    @Test
    void announceUrlUsesCorrectSeparator() {
        assertTrue(TrackerService.buildAnnounceUrl("http://t/announce", HASH, PEER_ID, 0, 10, null)
                .startsWith("http://t/announce?info_hash="));
        String withQuery = TrackerService.buildAnnounceUrl("http://t/announce?passkey=abc", HASH, PEER_ID, 5, 10, "started");
        assertTrue(withQuery.startsWith("http://t/announce?passkey=abc&info_hash="));
        assertTrue(withQuery.contains("&downloaded=5&left=10"));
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
}
