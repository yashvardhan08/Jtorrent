package com.jtorrent.bittorrent.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class TorrentFileManagerTest {

    @TempDir
    Path tempDir;

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static Map<String, Object> fileEntry(long length, String... path) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("length", length);
        entry.put("path", java.util.Arrays.stream(path).map(TorrentFileManagerTest::b).map(x -> (Object) x).toList());
        return entry;
    }

    private static Map<String, Object> multiFileInfo(String name, long pieceLength, List<Object> files) {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("name", b(name));
        info.put("piece length", pieceLength);
        info.put("files", files);
        return info;
    }

    @Test
    void writesPiecesAcrossFileBoundaries() throws Exception {
        // files of 3, 4 and 5 bytes; pieces of 4 bytes => piece 0 spans a.txt + sub/b.txt, etc.
        Map<String, Object> info = multiFileInfo("root", 4, List.of(
                fileEntry(3, "a.txt"), fileEntry(4, "sub", "b.txt"), fileEntry(5, "c.txt")));

        try (TorrentFileManager fm = new TorrentFileManager()) {
            fm.initializeFiles(info, tempDir.toString());
            assertEquals(12, fm.getTotalSize());
            fm.writePiece(0, b("ABCD"));
            fm.writePiece(2, b("IJKL"));
            fm.writePiece(1, b("EFGH"));
        }

        assertEquals("ABC", Files.readString(tempDir.resolve("root/a.txt")));
        assertEquals("DEFG", Files.readString(tempDir.resolve("root/sub/b.txt")));
        assertEquals("HIJKL", Files.readString(tempDir.resolve("root/c.txt")));
    }

    @Test
    void writesSingleFileTorrentWithShortLastPiece() throws Exception {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("name", b("movie.bin"));
        info.put("piece length", 4L);
        info.put("length", 6L);

        try (TorrentFileManager fm = new TorrentFileManager()) {
            fm.initializeFiles(info, tempDir.toString());
            fm.writePiece(1, b("EF"));
            fm.writePiece(0, b("ABCD"));
        }
        assertEquals("ABCDEF", Files.readString(tempDir.resolve("movie.bin")));
    }

    @Test
    void rejectsPathTraversal() {
        for (List<Object> files : List.<List<Object>>of(
                List.of(fileEntry(1, "..", "evil.txt")),
                List.of(fileEntry(1, "ok", "..", "..", "evil.txt")),
                List.of(fileEntry(1, "C:", "evil.txt")),
                List.of(fileEntry(1, "a/../../evil.txt")),
                List.of(fileEntry(1, "a\\..\\..\\evil.txt")),
                List.of(fileEntry(1)))) {
            TorrentFileManager fm = new TorrentFileManager();
            assertThrows(SecurityException.class,
                    () -> fm.initializeFiles(multiFileInfo("root", 4, files), tempDir.toString()));
        }
        assertFalse(Files.exists(tempDir.resolveSibling("evil.txt")));
    }

    @Test
    void rejectsUnsafeTorrentName() {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("name", b(".."));
        info.put("piece length", 4L);
        info.put("length", 1L);
        assertThrows(SecurityException.class,
                () -> new TorrentFileManager().initializeFiles(info, tempDir.toString()));
    }

    @Test
    void resumesVerifiedPiecesAcrossMultiFileBoundariesAndRejectsCorruptedData() throws Exception {
        Map<String, Object> info = multiFileInfo("root", 4, List.of(
                fileEntry(3, "a.txt"), fileEntry(4, "sub", "b.txt"), fileEntry(5, "c.txt")));

        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
        byte[] hashes = new byte[60];
        System.arraycopy(sha1.digest(b("ABCD")), 0, hashes, 0, 20);
        sha1.reset();
        System.arraycopy(sha1.digest(b("EFGH")), 0, hashes, 20, 20);
        sha1.reset();
        System.arraycopy(sha1.digest(b("IJKL")), 0, hashes, 40, 20);

        // Session 1: fresh download writes piece 0 and piece 2, then "crashes" before piece 1
        try (TorrentFileManager fm1 = new TorrentFileManager()) {
            fm1.initializeFiles(info, tempDir.toString());
            assertFalse(fm1.hasExistingFiles(), "brand-new download should report no existing files");
            TorrentManager tm1 = new TorrentManager(3, 4, 12, hashes, fm1);
            assertEquals(0, tm1.verifyExistingPieces());

            fm1.writePiece(0, b("ABCD"));
            fm1.writePiece(2, b("IJKL"));
        }

        // Session 2: restart recovers piece 0 and piece 2, leaves missing piece 1 uncompleted
        try (TorrentFileManager fm2 = new TorrentFileManager()) {
            fm2.initializeFiles(info, tempDir.toString());
            assertTrue(fm2.hasExistingFiles());
            TorrentManager tm2 = new TorrentManager(3, 4, 12, hashes, fm2);

            assertEquals(2, tm2.verifyExistingPieces());
            assertTrue(tm2.isPieceCompleted(0));
            assertFalse(tm2.isPieceCompleted(1));
            assertTrue(tm2.isPieceCompleted(2));
            assertEquals(8, tm2.getCompletedBytes());
        }

        // Corrupt c.txt on disk -> Session 3 rejects corrupted piece 2 and keeps valid piece 0
        Files.writeString(tempDir.resolve("root/c.txt"), "XXXXX");
        try (TorrentFileManager fm3 = new TorrentFileManager()) {
            fm3.initializeFiles(info, tempDir.toString());
            TorrentManager tm3 = new TorrentManager(3, 4, 12, hashes, fm3);

            assertEquals(1, tm3.verifyExistingPieces());
            assertTrue(tm3.isPieceCompleted(0));
            assertFalse(tm3.isPieceCompleted(2));
        }
    }
}
