package com.jtorrent.bittorrent.service;

import com.jtorrent.bittorrent.model.Peer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;

@Service
public class PeerService {

    private static final Logger log = LoggerFactory.getLogger(PeerService.class);

    static final int BLOCK_SIZE = 16384;
    /** 16 x 16 KB = 256 KB in flight per peer to keep high-BDP TCP connections saturated. */
    static final int WINDOW_SIZE = 16;
    static final int CONNECT_TIMEOUT_MS = 5000;
    static final int READ_TIMEOUT_MS = 5000;
    /** Upper bound for any non-bitfield message; generous enough for extension messages. */
    static final int MAX_MESSAGE_LENGTH = 1 << 17;

    private static final byte[] PROTOCOL = "BitTorrent protocol".getBytes(StandardCharsets.ISO_8859_1);

    static final byte CHOKE = 0;
    static final byte UNCHOKE = 1;
    static final byte INTERESTED = 2;
    static final byte HAVE = 4;
    static final byte BITFIELD = 5;
    static final byte REQUEST = 6;
    static final byte PIECE = 7;

    /** A single length-prefixed peer wire message. {@code id == -1} means keep-alive. */
    record Message(byte id, byte[] payload) {
        static final Message KEEP_ALIVE = new Message((byte) -1, new byte[0]);
    }

    /** Thrown when the peer violates the wire protocol; the connection must be dropped. */
    static class ProtocolException extends IOException {
        ProtocolException(String message) {
            super(message);
        }
    }

    /** Mutable per-connection state. */
    static final class PeerState {
        final byte[] bitfield;
        boolean choked = true;
        boolean receivedPieceInfo = false;

        PeerState(int totalPieces) {
            this.bitfield = new byte[(totalPieces + 7) / 8];
        }
    }

    public void connectToPeer(Peer peer, byte[] infoHash, String peerId, TorrentManager manager) throws Exception {
        log.debug("Attempting handshake with {}", peer);

        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(peer.ip(), peer.port()), CONNECT_TIMEOUT_MS);
            socket.setSoTimeout(READ_TIMEOUT_MS);
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
            DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));

            performHandshake(in, out, infoHash, peerId);
            log.debug("Handshake successful with peer {}", peer);

            // --- SEND INTERESTED ---
            out.writeInt(1);
            out.writeByte(INTERESTED);
            out.flush();

            PeerState state = new PeerState(manager.getTotalPieces());
            try {
                runSession(peer, in, out, state, manager);
            } finally {
                // This peer's pieces are no longer available to us.
                manager.unregisterPeerBitfield(state.bitfield);
            }
        }
    }

    private void runSession(Peer peer, DataInputStream in, DataOutputStream out, PeerState state,
                            TorrentManager manager) throws IOException {
        int maxLength = Math.max(MAX_MESSAGE_LENGTH, state.bitfield.length + 1);

        // --- WAIT FOR UNCHOKE AND PIECE INFO ---
        while (state.choked || !state.receivedPieceInfo) {
            handleControlMessage(readMessage(in, maxLength), state, manager);
        }
        log.debug("Ready to start downloading from peer {}", peer);

        // --- DOWNLOAD LOOP ---
        while (true) {
            if (state.choked) {
                log.debug("Peer {} choked us; closing connection", peer);
                return;
            }

            TorrentManager.PieceClaim claim = manager.claimOptimalPiece(state.bitfield);
            if (claim == null) {
                if (manager.isComplete()) return;
                // Block until the peer tells us something new (HAVE/BITFIELD/CHOKE).
                // A read timeout surfaces as an IOException and closes the connection.
                handleControlMessage(readMessage(in, maxLength), state, manager);
                continue;
            }

            int targetPieceIndex = claim.pieceIndex();
            try {
                byte[] data = downloadPiece(targetPieceIndex, out, in, state, manager, maxLength);
                verifyHash(targetPieceIndex, data, manager);
                if (!manager.isPieceCompleted(targetPieceIndex)) {
                    manager.writePiece(targetPieceIndex, data);
                    manager.markPieceComplete(targetPieceIndex);
                }
            } catch (Exception e) {
                // Any failure leaves unknown in-flight blocks on the wire, so we cannot safely
                // reuse this stream: release our lease and drop the connection.
                manager.markPieceFailed(claim);
                log.debug("Piece {} failed from {}: {}", targetPieceIndex, peer, e.getMessage());
                return;
            }
        }
    }

    static void performHandshake(DataInputStream in, DataOutputStream out, byte[] infoHash, String peerId) throws IOException {
        byte[] peerIdBytes = peerId.getBytes(StandardCharsets.ISO_8859_1);
        if (infoHash.length != 20 || peerIdBytes.length != 20) {
            throw new IllegalArgumentException("infoHash and peerId must both be 20 bytes");
        }

        ByteBuffer buffer = ByteBuffer.allocate(68);
        buffer.put((byte) PROTOCOL.length);
        buffer.put(PROTOCOL);
        buffer.put(new byte[8]);     // reserved
        buffer.put(infoHash);
        buffer.put(peerIdBytes);
        out.write(buffer.array());
        out.flush();

        byte[] response = new byte[68];
        in.readFully(response);
        if (response[0] != PROTOCOL.length
                || !Arrays.equals(response, 1, 20, PROTOCOL, 0, PROTOCOL.length)) {
            throw new ProtocolException("Peer did not speak the BitTorrent protocol");
        }
        if (!Arrays.equals(response, 28, 48, infoHash, 0, 20)) {
            throw new ProtocolException("Peer handshake info hash mismatch");
        }
    }

    /** Reads one complete message, enforcing a sane length so a peer cannot desync or exhaust memory. */
    static Message readMessage(DataInputStream in, int maxLength) throws IOException {
        int length = in.readInt();
        if (length == 0) return Message.KEEP_ALIVE;
        if (length < 0 || length > maxLength) {
            throw new ProtocolException("Invalid message length: " + length);
        }
        byte id = in.readByte();
        byte[] payload = new byte[length - 1];
        in.readFully(payload);
        return new Message(id, payload);
    }

    /** Handles state messages (CHOKE/UNCHOKE/HAVE/BITFIELD); everything else is ignored. */
    static void handleControlMessage(Message msg, PeerState state, TorrentManager manager) throws ProtocolException {
        switch (msg.id()) {
            case CHOKE -> state.choked = true;
            case UNCHOKE -> state.choked = false;
            case HAVE -> {
                if (msg.payload().length != 4) throw new ProtocolException("Malformed HAVE");
                int pieceIndex = ByteBuffer.wrap(msg.payload()).getInt();
                if (pieceIndex < 0 || pieceIndex >= manager.getTotalPieces()) {
                    throw new ProtocolException("HAVE index out of range: " + pieceIndex);
                }
                int byteIdx = pieceIndex / 8;
                int mask = 1 << (7 - (pieceIndex % 8));
                if ((state.bitfield[byteIdx] & mask) == 0) {
                    state.bitfield[byteIdx] |= (byte) mask;
                    manager.registerSinglePiece(pieceIndex);
                }
                state.receivedPieceInfo = true;
            }
            case BITFIELD -> {
                if (msg.payload().length != state.bitfield.length) {
                    throw new ProtocolException("BITFIELD length " + msg.payload().length
                            + " != expected " + state.bitfield.length);
                }
                // Count only bits we have not already counted for this peer (e.g. from earlier HAVEs),
                // so availability is never double-counted.
                byte[] newBits = new byte[state.bitfield.length];
                for (int i = 0; i < newBits.length; i++) {
                    newBits[i] = (byte) (msg.payload()[i] & ~state.bitfield[i]);
                    state.bitfield[i] |= msg.payload()[i];
                }
                manager.registerPeerBitfield(newBits);
                state.receivedPieceInfo = true;
            }
            default -> { /* keep-alive, interested, request, cancel, extensions: ignored */ }
        }
    }

    static byte[] downloadPiece(int index, DataOutputStream out, DataInputStream in, PeerState state,
                                TorrentManager manager, int maxLength) throws IOException {
        int pieceSize = manager.getPieceSize(index);
        byte[] pieceData = new byte[pieceSize];
        int totalBlocks = (pieceSize + BLOCK_SIZE - 1) / BLOCK_SIZE;
        boolean[] blockReceived = new boolean[totalBlocks];
        int receivedBlocks = 0;
        int nextBlockToRequest = 0;

        log.debug("Downloading piece #{} ({} bytes, {} blocks, window={})",
                index, pieceSize, totalBlocks, WINDOW_SIZE);

        while (receivedBlocks < totalBlocks) {
            // Keep the request window full, then flush once for the whole batch.
            boolean sent = false;
            while (nextBlockToRequest < totalBlocks && (nextBlockToRequest - receivedBlocks) < WINDOW_SIZE) {
                int begin = nextBlockToRequest * BLOCK_SIZE;
                out.writeInt(13);
                out.writeByte(REQUEST);
                out.writeInt(index);
                out.writeInt(begin);
                out.writeInt(Math.min(BLOCK_SIZE, pieceSize - begin));
                nextBlockToRequest++;
                sent = true;
            }
            if (sent) out.flush();

            Message msg = readMessage(in, maxLength);
            if (msg.id() != PIECE) {
                handleControlMessage(msg, state, manager);
                if (state.choked) throw new IOException("Peer choked us during piece download");
                continue;
            }

            byte[] payload = msg.payload();
            if (payload.length < 8) throw new ProtocolException("Malformed PIECE message");
            ByteBuffer header = ByteBuffer.wrap(payload, 0, 8);
            int pieceIndex = header.getInt();
            int begin = header.getInt();
            int blockLength = payload.length - 8;

            if (pieceIndex != index) {
                throw new ProtocolException("Received block for piece " + pieceIndex + " while downloading " + index);
            }
            if (begin < 0 || begin % BLOCK_SIZE != 0 || begin >= pieceSize) {
                throw new ProtocolException("Invalid block offset: " + begin);
            }
            int blockIdx = begin / BLOCK_SIZE;
            int expectedLength = Math.min(BLOCK_SIZE, pieceSize - begin);
            if (blockIdx >= nextBlockToRequest) {
                throw new ProtocolException("Received unrequested block at offset " + begin);
            }
            if (blockLength != expectedLength) {
                throw new ProtocolException("Block length " + blockLength + " != expected " + expectedLength);
            }

            if (!blockReceived[blockIdx]) {
                System.arraycopy(payload, 8, pieceData, begin, blockLength);
                blockReceived[blockIdx] = true;
                receivedBlocks++;
            }
        }
        return pieceData;
    }

    static void verifyHash(int index, byte[] pieceData, TorrentManager manager) throws Exception {
        byte[] expectedHash = manager.getExpectedHash(index);
        if (expectedHash == null) {
            throw new IllegalStateException("Expected piece hash is missing for piece " + index);
        }
        byte[] actualHash = MessageDigest.getInstance("SHA-1").digest(pieceData);
        if (!Arrays.equals(actualHash, expectedHash)) {
            throw new IllegalStateException("SHA-1 mismatch for piece " + index
                    + ". Expected: " + toHex(expectedHash) + ", Actual: " + toHex(actualHash));
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
