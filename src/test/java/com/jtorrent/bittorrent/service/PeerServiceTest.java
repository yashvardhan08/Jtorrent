package com.jtorrent.bittorrent.service;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class PeerServiceTest {

    private static final int PIECE_SIZE = 40_000; // 3 blocks: 16384 + 16384 + 7232

    /** Builds a scripted stream of peer messages. */
    private static final class Wire {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final DataOutputStream out = new DataOutputStream(bytes);

        Wire message(int id, byte[] payload) throws IOException {
            out.writeInt(payload.length + 1);
            out.writeByte(id);
            out.write(payload);
            return this;
        }

        Wire piece(int index, int begin, byte[] data, int from, int len) throws IOException {
            ByteBuffer buf = ByteBuffer.allocate(8 + len).putInt(index).putInt(begin).put(data, from, len);
            return message(PeerService.PIECE, buf.array());
        }

        Wire have(int index) throws IOException {
            return message(PeerService.HAVE, ByteBuffer.allocate(4).putInt(index).array());
        }

        DataInputStream input() {
            return new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()));
        }
    }

    private static byte[] randomData() {
        byte[] data = new byte[PIECE_SIZE];
        new Random(1).nextBytes(data);
        return data;
    }

    private static TorrentManager managerFor(byte[] data, int pieces) throws Exception {
        byte[] hashes = new byte[20 * pieces];
        System.arraycopy(MessageDigest.getInstance("SHA-1").digest(data), 0, hashes, 0, 20);
        return new TorrentManager(pieces, PIECE_SIZE, (long) PIECE_SIZE * pieces, hashes, null);
    }

    private static byte[] downloadWith(Wire wire, TorrentManager manager, PeerService.PeerState state) throws IOException {
        state.choked = false; // downloads only start once the peer has unchoked us
        DataOutputStream sink = new DataOutputStream(new ByteArrayOutputStream());
        return PeerService.downloadPiece(0, sink, wire.input(), state, manager, PeerService.MAX_MESSAGE_LENGTH);
    }

    @Test
    void assemblesOutOfOrderBlocksAndVerifiesHash() throws Exception {
        byte[] data = randomData();
        TorrentManager manager = managerFor(data, 1);
        Wire wire = new Wire()
                .piece(0, 16384, data, 16384, 16384)
                .message(PeerService.UNCHOKE, new byte[0])  // unrelated message is tolerated
                .piece(0, 0, data, 0, 16384)
                .piece(0, 32768, data, 32768, PIECE_SIZE - 32768);

        byte[] result = downloadWith(wire, manager, new PeerService.PeerState(1));
        assertArrayEquals(data, result);
        assertDoesNotThrow(() -> PeerService.verifyHash(0, result, manager));
    }

    @Test
    void detectsHashMismatch() throws Exception {
        byte[] data = randomData();
        TorrentManager manager = managerFor(data, 1);
        byte[] corrupted = data.clone();
        corrupted[0] ^= 1;
        assertThrows(IllegalStateException.class, () -> PeerService.verifyHash(0, corrupted, manager));
    }

    @Test
    void rejectsBlockForWrongPiece() throws Exception {
        byte[] data = randomData();
        Wire wire = new Wire().piece(1, 0, data, 0, 16384);
        assertThrows(PeerService.ProtocolException.class,
                () -> downloadWith(wire, managerFor(data, 2), new PeerService.PeerState(2)));
    }

    @Test
    void rejectsShortBlock() throws Exception {
        byte[] data = randomData();
        Wire wire = new Wire().piece(0, 0, data, 0, 100);
        assertThrows(PeerService.ProtocolException.class,
                () -> downloadWith(wire, managerFor(data, 1), new PeerService.PeerState(1)));
    }

    @Test
    void rejectsMisalignedBlock() throws Exception {
        byte[] data = randomData();
        Wire wire = new Wire().piece(0, 5, data, 0, 16384);
        assertThrows(PeerService.ProtocolException.class,
                () -> downloadWith(wire, managerFor(data, 1), new PeerService.PeerState(1)));
    }

    @Test
    void chokeDuringDownloadAborts() throws Exception {
        byte[] data = randomData();
        Wire wire = new Wire().piece(0, 0, data, 0, 16384).message(PeerService.CHOKE, new byte[0]);
        assertThrows(IOException.class,
                () -> downloadWith(wire, managerFor(data, 1), new PeerService.PeerState(1)));
    }

    @Test
    void haveDuringDownloadUpdatesPeerBitfield() throws Exception {
        byte[] data = randomData();
        TorrentManager manager = managerFor(data, 2);
        PeerService.PeerState state = new PeerService.PeerState(2);
        Wire wire = new Wire()
                .have(1)
                .have(1) // duplicate HAVE must not double count
                .piece(0, 0, data, 0, 16384)
                .piece(0, 16384, data, 16384, 16384)
                .piece(0, 32768, data, 32768, PIECE_SIZE - 32768);

        downloadWith(wire, manager, state);
        assertEquals((byte) 0b0100_0000, state.bitfield[0]);
        assertEquals(1, manager.getAvailability(1));
    }

    @Test
    void rejectsOutOfRangeHaveAndBadBitfieldLength() throws Exception {
        TorrentManager manager = managerFor(randomData(), 2);
        PeerService.PeerState state = new PeerService.PeerState(2);
        assertThrows(PeerService.ProtocolException.class, () -> PeerService.handleControlMessage(
                new PeerService.Message(PeerService.HAVE, ByteBuffer.allocate(4).putInt(2).array()), state, manager));
        assertThrows(PeerService.ProtocolException.class, () -> PeerService.handleControlMessage(
                new PeerService.Message(PeerService.BITFIELD, new byte[2]), state, manager));
    }

    @Test
    void bitfieldDoesNotDoubleCountEarlierHaves() throws Exception {
        TorrentManager manager = managerFor(randomData(), 2);
        PeerService.PeerState state = new PeerService.PeerState(2);
        PeerService.handleControlMessage(
                new PeerService.Message(PeerService.HAVE, ByteBuffer.allocate(4).putInt(0).array()), state, manager);
        PeerService.handleControlMessage(
                new PeerService.Message(PeerService.BITFIELD, new byte[]{(byte) 0b1100_0000}), state, manager);
        assertEquals(1, manager.getAvailability(0));
        assertEquals(1, manager.getAvailability(1));
    }

    @Test
    void rejectsOversizedOrNegativeMessageLength() {
        for (int length : new int[]{-1, PeerService.MAX_MESSAGE_LENGTH + 1}) {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(ByteBuffer.allocate(4).putInt(length).array()));
            assertThrows(PeerService.ProtocolException.class, () -> PeerService.readMessage(in, PeerService.MAX_MESSAGE_LENGTH));
        }
    }

    @Test
    void handshakeValidatesProtocolAndInfoHash() throws Exception {
        byte[] infoHash = new byte[20];
        infoHash[0] = 42;
        String peerId = "-JT0001-000000000000";

        assertDoesNotThrow(() -> PeerService.performHandshake(
                handshakeStream(infoHash), new DataOutputStream(new ByteArrayOutputStream()), infoHash, peerId));

        byte[] otherHash = new byte[20];
        assertThrows(PeerService.ProtocolException.class, () -> PeerService.performHandshake(
                handshakeStream(otherHash), new DataOutputStream(new ByteArrayOutputStream()), infoHash, peerId));
    }

    private static DataInputStream handshakeStream(byte[] infoHash) {
        ByteBuffer buf = ByteBuffer.allocate(68);
        buf.put((byte) 19).put("BitTorrent protocol".getBytes(StandardCharsets.ISO_8859_1))
                .put(new byte[8]).put(infoHash).put(new byte[20]);
        return new DataInputStream(new ByteArrayInputStream(buf.array()));
    }
}
