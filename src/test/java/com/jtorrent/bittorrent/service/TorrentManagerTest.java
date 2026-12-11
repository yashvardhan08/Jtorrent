package com.jtorrent.bittorrent.service;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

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
        assertTrue(manager.markPieceComplete(0));
        assertTrue(manager.markPieceComplete(3));
        assertFalse(manager.markPieceComplete(3)); // duplicate completion is ignored
        assertEquals(15, manager.getCompletedBytes());
        assertEquals(2, manager.getCompletedPiecesCount());
        assertFalse(manager.isComplete());
        assertTrue(manager.markPieceComplete(1));
        assertTrue(manager.markPieceComplete(2));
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

    @Test
    void reclaimsExpiredLeaseAndIgnoresStaleFailureToken() {
        AtomicLong now = new AtomicLong(1_000L);
        TorrentManager m = new TorrentManager(1, 10, 10, new byte[20], null, 5_000L, now::get, new Random(1));

        TorrentManager.PieceClaim slowPeerClaim = m.claimOptimalPiece(bits(0));
        assertNotNull(slowPeerClaim);
        assertTrue(m.isPieceInProgress(0));

        // Still within 5s lease window
        now.set(6_000L);
        assertNull(m.claimOptimalPiece(bits(0)));

        // Lease expired at > 5s: fast peer reclaims piece 0
        now.set(6_001L);
        assertFalse(m.isPieceInProgress(0));
        TorrentManager.PieceClaim fastPeerClaim = m.claimOptimalPiece(bits(0));
        assertNotNull(fastPeerClaim);
        assertNotEquals(slowPeerClaim.token(), fastPeerClaim.token());

        // Slow peer finally errors out: must NOT release fast peer's active lease
        m.markPieceFailed(slowPeerClaim);
        assertTrue(m.isPieceInProgress(0));

        // Fast peer failing DOES release its own lease
        m.markPieceFailed(fastPeerClaim);
        assertFalse(m.isPieceInProgress(0));
    }

    @Test
    void breaksEqualRarityTiesRandomly() {
        TorrentManager m = new TorrentManager(4, 10, 40, new byte[80], null,
                45_000L, System::currentTimeMillis, new Random(42));
        m.registerPeerBitfield(bits(0, 1, 2, 3));

        Set<Integer> chosenFirstChoices = new HashSet<>();
        for (int trial = 0; trial < 20; trial++) {
            TorrentManager.PieceClaim claim = m.claimOptimalPiece(bits(0, 1, 2, 3));
            assertNotNull(claim);
            chosenFirstChoices.add(claim.pieceIndex());
            m.markPieceFailed(claim);
        }
        assertTrue(chosenFirstChoices.size() > 1, "Equal-rarity ties should not always pick index 0");
    }

    @Test
    void validatesMetadataAndHandlesEmptyTorrent() {
        assertThrows(IllegalArgumentException.class, () -> new TorrentManager(-1, 10, 0, new byte[0], null));
        assertThrows(IllegalArgumentException.class, () -> new TorrentManager(1, 0, 10, new byte[20], null));
        assertThrows(IllegalArgumentException.class, () -> new TorrentManager(1, 10, -5, new byte[20], null));
        assertThrows(IllegalArgumentException.class, () -> new TorrentManager(2, 10, 20, new byte[20], null));

        TorrentManager empty = new TorrentManager(0, 16384, 0, new byte[0], null);
        assertDoesNotThrow(() -> empty.registerPeerBitfield(new byte[0]));
        assertTrue(empty.isComplete());
    }
}
