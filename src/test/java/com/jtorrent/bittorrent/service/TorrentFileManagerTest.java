package com.jtorrent.bittorrent.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
}
