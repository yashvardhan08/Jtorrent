package com.jtorrent.bittorrent.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.LongSupplier;

public class TorrentManager {

    private static final Logger log = LoggerFactory.getLogger(TorrentManager.class);

    /** Default maximum time a single peer may hold an in-progress piece before another peer can reclaim it. */
    public static final long DEFAULT_PIECE_TIMEOUT_MS = 45_000L;

    /** Identifies a specific piece assignment so stale failures do not clobber a newer assignee. */
    public record PieceClaim(int pieceIndex, long token) {}

    private final int totalPieces;
    private final int standardPieceSize;
    private final long totalLength;
    private final byte[] piecesAllHashes;
    private final TorrentFileManager fileManager;
    private final long pieceTimeoutMs;
    private final LongSupplier clock;
    private final Random random;

    private final boolean[] completedPieces;
    private final int[] rarityMap;
    private final boolean[] inProgressPieces;
    private final long[] claimTimestampMs;
    private final long[] claimTokens;
    private long nextClaimToken = 1;
    private int completedCount = 0;
    private long completedBytes = 0;

    public TorrentManager(int totalPieces, int standardPieceSize, long totalLength,
                          byte[] piecesAllHashes, TorrentFileManager fileManager) {
        this(totalPieces, standardPieceSize, totalLength, piecesAllHashes, fileManager,
                DEFAULT_PIECE_TIMEOUT_MS, System::currentTimeMillis, null);
    }

    TorrentManager(int totalPieces, int standardPieceSize, long totalLength,
                   byte[] piecesAllHashes, TorrentFileManager fileManager,
                   long pieceTimeoutMs, LongSupplier clock, Random random) {
        if (totalPieces < 0) {
            throw new IllegalArgumentException("totalPieces cannot be negative: " + totalPieces);
        }
        if (standardPieceSize <= 0) {
            throw new IllegalArgumentException("standardPieceSize must be positive: " + standardPieceSize);
        }
        if (totalLength < 0) {
            throw new IllegalArgumentException("totalLength cannot be negative: " + totalLength);
        }
        if (piecesAllHashes == null || piecesAllHashes.length != totalPieces * 20) {
            throw new IllegalArgumentException("Expected " + (totalPieces * 20)
                    + " bytes of SHA-1 piece hashes, got "
                    + (piecesAllHashes == null ? "null" : piecesAllHashes.length));
        }
        if (pieceTimeoutMs <= 0) {
            throw new IllegalArgumentException("pieceTimeoutMs must be positive: " + pieceTimeoutMs);
        }

        this.totalPieces = totalPieces;
        this.standardPieceSize = standardPieceSize;
        this.totalLength = totalLength;
        this.piecesAllHashes = piecesAllHashes;
        this.fileManager = fileManager;
        this.pieceTimeoutMs = pieceTimeoutMs;
        this.clock = clock;
        this.random = random;
        this.completedPieces = new boolean[totalPieces];
        this.rarityMap = new int[totalPieces];
        this.inProgressPieces = new boolean[totalPieces];
        this.claimTimestampMs = new long[totalPieces];
        this.claimTokens = new long[totalPieces];
    }

    public int getStandardPieceSize() {
        return this.standardPieceSize;
    }

    public int getTotalPieces() {
        return this.totalPieces;
    }

    /** Get the exact size of a specific piece (handles final irregular piece). */
    public int getPieceSize(int pieceIndex) {
        if (pieceIndex < 0 || pieceIndex >= totalPieces) {
            return 0;
        }
        if (pieceIndex == totalPieces - 1) {
            return (int) (totalLength - (long) (totalPieces - 1) * standardPieceSize);
        }
        return standardPieceSize;
    }

    /** Get the expected SHA-1 hash for a specific piece index. */
    public byte[] getExpectedHash(int pieceIndex) {
        if (pieceIndex < 0 || pieceIndex >= totalPieces) {
            return null;
        }
        int offset = pieceIndex * 20;
        return Arrays.copyOfRange(piecesAllHashes, offset, offset + 20);
    }

    public synchronized int getCompletedPiecesCount() {
        return completedCount;
    }

    /** Exact number of verified bytes, accounting for the shorter final piece. */
    public synchronized long getCompletedBytes() {
        return completedBytes;
    }

    public synchronized boolean isPieceCompleted(int pieceIndex) {
        return pieceIndex >= 0 && pieceIndex < totalPieces && completedPieces[pieceIndex];
    }

    public synchronized boolean isPieceInProgress(int pieceIndex) {
        if (pieceIndex < 0 || pieceIndex >= totalPieces || !inProgressPieces[pieceIndex]) {
            return false;
        }
        return clock.getAsLong() - claimTimestampMs[pieceIndex] <= pieceTimeoutMs;
    }

    public synchronized void markPieceInProgress(int pieceIndex) {
        if (pieceIndex >= 0 && pieceIndex < totalPieces) {
            inProgressPieces[pieceIndex] = true;
            claimTimestampMs[pieceIndex] = clock.getAsLong();
            claimTokens[pieceIndex] = nextClaimToken++;
        }
    }

    public synchronized void registerSinglePiece(int pieceIndex) {
        if (pieceIndex >= 0 && pieceIndex < totalPieces) {
            rarityMap[pieceIndex]++;
        }
    }

    /** Called when a peer sends a Bitfield (Message ID 5). */
    public synchronized void registerPeerBitfield(byte[] bitfield) {
        for (int i = 0; i < totalPieces; i++) {
            int byteIndex = i / 8;
            int bitIndex = 7 - (i % 8);
            if (byteIndex < bitfield.length && ((bitfield[byteIndex] >> bitIndex) & 1) == 1) {
                rarityMap[i]++;
            }
        }
        if (totalPieces > 0) {
            log.debug("Updated rarity map (piece 0 availability: {})", rarityMap[0]);
        }
    }

    /**
     * Called when a peer disconnects: removes that peer's pieces from the availability counts so
     * rarest-first keeps reflecting the peers we can actually download from.
     */
    public synchronized void unregisterPeerBitfield(byte[] bitfield) {
        for (int i = 0; i < totalPieces; i++) {
            int byteIndex = i / 8;
            int bitIndex = 7 - (i % 8);
            if (byteIndex < bitfield.length && ((bitfield[byteIndex] >> bitIndex) & 1) == 1 && rarityMap[i] > 0) {
                rarityMap[i]--;
            }
        }
    }

    public synchronized int getAvailability(int pieceIndex) {
        return rarityMap[pieceIndex];
    }

    /**
     * Finds the rarest piece {@code peerBitfield} offers that is not completed and does not have
     * an active (unexpired) lease, breaking ties uniformly at random via reservoir sampling.
     */
    public synchronized PieceClaim claimOptimalPiece(byte[] peerBitfield) {
        long now = clock.getAsLong();
        Random rng = this.random != null ? this.random : ThreadLocalRandom.current();

        int targetPiece = -1;
        int lowestAvailability = Integer.MAX_VALUE;
        int tieCount = 0;

        for (int i = 0; i < totalPieces; i++) {
            if (completedPieces[i]) continue;

            if (inProgressPieces[i]) {
                if (now - claimTimestampMs[i] <= pieceTimeoutMs) continue;
                inProgressPieces[i] = false;
                log.debug("Reclaimed expired lease on piece {}", i);
            }

            int byteIndex = i / 8;
            int bitIndex = 7 - (i % 8);
            boolean peerHasPiece = byteIndex < peerBitfield.length && ((peerBitfield[byteIndex] >> bitIndex) & 1) == 1;
            if (!peerHasPiece) continue;

            int availability = rarityMap[i];
            if (availability < lowestAvailability) {
                lowestAvailability = availability;
                targetPiece = i;
                tieCount = 1;
            } else if (availability == lowestAvailability && rng.nextInt(++tieCount) == 0) {
                targetPiece = i;
            }
        }

        if (targetPiece == -1) {
            return null;
        }

        inProgressPieces[targetPiece] = true;
        claimTimestampMs[targetPiece] = now;
        long token = nextClaimToken++;
        claimTokens[targetPiece] = token;
        return new PieceClaim(targetPiece, token);
    }

    public synchronized int getOptimalPieceToDownload(byte[] peerBitfield) {
        PieceClaim claim = claimOptimalPiece(peerBitfield);
        return claim == null ? -1 : claim.pieceIndex();
    }

    /**
     * Not synchronized on purpose: disk I/O must not block piece selection for every other peer
     * thread. TorrentFileManager is safe for concurrent writes of different pieces.
     */
    public void writePiece(int pieceIndex, byte[] data) throws Exception {
        fileManager.writePiece(pieceIndex, data);
    }

    /**
     * Scans any pre-existing files on disk at startup, SHA-1 verifying each candidate piece so an
     * interrupted download resumes where it left off without re-downloading verified pieces.
     *
     * @return number of valid pieces recovered from disk
     */
    public int verifyExistingPieces() throws Exception {
        if (fileManager == null || !fileManager.hasExistingFiles() || totalPieces == 0) {
            return 0;
        }

        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
        int recovered = 0;

        for (int i = 0; i < totalPieces; i++) {
            int pieceSize = getPieceSize(i);
            if (!fileManager.hasExistingDataInRange(i, pieceSize)) {
                continue;
            }
            byte[] onDisk = fileManager.readPiece(i, pieceSize);
            sha1.reset();
            if (Arrays.equals(sha1.digest(onDisk), getExpectedHash(i))) {
                synchronized (this) {
                    if (!completedPieces[i]) {
                        completedPieces[i] = true;
                        inProgressPieces[i] = false;
                        completedCount++;
                        completedBytes += pieceSize;
                        recovered++;
                    }
                }
            }
        }

        if (recovered > 0) {
            log.info("Recovered {} / {} verified pieces from disk ({} bytes)",
                    recovered, totalPieces, getCompletedBytes());
        }
        return recovered;
    }

    public synchronized boolean isComplete() {
        return completedCount >= totalPieces;
    }

    /**
     * Atomically checks whether {@code pieceIndex} is still needed; returns {@code true} only for
     * the first peer to complete it so duplicate completions (after a lease expiry) do not rewrite disk.
     */
    public synchronized boolean markPieceComplete(int pieceIndex) {
        if (pieceIndex < 0 || pieceIndex >= totalPieces || completedPieces[pieceIndex]) {
            return false;
        }
        completedPieces[pieceIndex] = true;
        inProgressPieces[pieceIndex] = false;
        completedCount++;
        completedBytes += getPieceSize(pieceIndex);
        log.info("Piece {} completed ({} / {})", pieceIndex, completedCount, totalPieces);
        return true;
    }

    /** Releases a specific lease only if no newer peer has reclaimed the piece since. */
    public synchronized void markPieceFailed(PieceClaim claim) {
        int pieceIndex = claim.pieceIndex();
        if (pieceIndex >= 0 && pieceIndex < totalPieces && claimTokens[pieceIndex] == claim.token()) {
            inProgressPieces[pieceIndex] = false;
            log.debug("Piece {} failed verification or transfer and was released", pieceIndex);
        }
    }

    public synchronized void markPieceFailed(int pieceIndex) {
        if (pieceIndex >= 0 && pieceIndex < totalPieces) {
            inProgressPieces[pieceIndex] = false;
        }
        log.debug("Piece {} failed verification or transfer and was released", pieceIndex);
    }
}
