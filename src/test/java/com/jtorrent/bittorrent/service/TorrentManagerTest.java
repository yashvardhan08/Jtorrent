package com.jtorrent.bittorrent.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TorrentManagerTest {

    /** 3 pieces of 10 bytes + a final piece of 5 bytes. */
    private final TorrentManager manager = new TorrentManager(4, 10, 35, new byte[80], null);

    private static byte[] bits(int... pieces) {
        byte[] bitfield = new byte[1];
        for (int p : pieces) bitfield[p / 8] |= (byte) (1 << (7 - p % 8));
        return bitfield;
    }

    @Test
    void lastPieceIsShorter() {
        assertEquals(10, manager.getPieceSize(0));
        assertEquals(5, manager.getPieceSize(3));
        assertEquals(0, manager.getPieceSize(4));
    }

    @Test
    void completedBytesUsesExactPieceSizes() {
        manager.markPieceComplete(0);
        manager.markPieceComplete(3);
        manager.markPieceComplete(3); // duplicate completion is ignored
        assertEquals(15, manager.getCompletedBytes());
        assertEquals(2, manager.getCompletedPiecesCount());
        assertFalse(manager.isComplete());
        manager.markPieceComplete(1);
        manager.markPieceComplete(2);
        assertTrue(manager.isComplete());
        assertEquals(35, manager.getCompletedBytes());
    }

    @Test
    void picksRarestPieceThePeerHas() {
        manager.registerPeerBitfield(bits(0, 1, 2));
        manager.registerPeerBitfield(bits(0, 1));
        manager.registerPeerBitfield(bits(0));
        // availability: p0=3, p1=2, p2=1, p3=0
        assertEquals(2, manager.getOptimalPieceToDownload(bits(0, 1, 2)));
        // p2 is now in progress, so the next rarest is p1
        assertEquals(1, manager.getOptimalPieceToDownload(bits(0, 1, 2)));
        assertEquals(-1, manager.getOptimalPieceToDownload(bits()), "peer with no pieces offers nothing");
        assertEquals(3, manager.getOptimalPieceToDownload(bits(3)));
    }

    @Test
    void failedPieceIsReleased() {
        assertEquals(0, manager.getOptimalPieceToDownload(bits(0)));
        assertEquals(-1, manager.getOptimalPieceToDownload(bits(0)));
        manager.markPieceFailed(0);
        assertEquals(0, manager.getOptimalPieceToDownload(bits(0)));
    }

    @Test
    void unregisterDecrementsAvailability() {
        manager.registerPeerBitfield(bits(0, 1));
        manager.registerSinglePiece(1);
        manager.unregisterPeerBitfield(bits(0, 1));
        assertEquals(0, manager.getAvailability(0));
        assertEquals(1, manager.getAvailability(1));
        manager.unregisterPeerBitfield(bits(0)); // never goes negative
        assertEquals(0, manager.getAvailability(0));
    }

    @Test
    void expectedHashSlicesTwentyBytes() {
        byte[] hashes = new byte[40];
        hashes[20] = 7;
        TorrentManager m = new TorrentManager(2, 10, 20, hashes, null);
        assertEquals(7, m.getExpectedHash(1)[0]);
        assertNull(m.getExpectedHash(2));
    }
}
