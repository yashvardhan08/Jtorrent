package com.jtorrent.bittorrent.service;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public class TorrentFileManager {

    public static class FileMapping {
        public final File file;
        public final long startOffset;
        public final long length;

        public FileMapping(File file, long startOffset, long length) {
            this.file = file;
            this.startOffset = startOffset;
            this.length = length;
        }
    }

    private final List<FileMapping> fileMappings = new ArrayList<>();
    private long totalSize = 0;
    private long pieceLength;

    public TorrentFileManager() {}

    public void initializeFiles(Map<String, Object> infoDict, String downloadDirPath) throws Exception {
        Path downloadDir = Path.of(downloadDirPath).toAbsolutePath().normalize();
        byte[] nameBytes = (byte[]) infoDict.get("name");
        String baseName = new String(nameBytes, StandardCharsets.UTF_8);
        this.pieceLength = (long) infoDict.get("piece length");

        if (infoDict.containsKey("files")) {
            File baseFolder = resolveSafely(downloadDir, downloadDir, List.of(baseName)).toFile();
            baseFolder.mkdirs();
            List<Object> filesList = (List<Object>) infoDict.get("files");
            long currentOffset = 0;

            for (Object fileObj : filesList) {
                Map<String, Object> fileDict = (Map<String, Object>) fileObj;
                long length = (long) fileDict.get("length");
                List<Object> pathElements = (List<Object>) fileDict.get("path");

                List<String> segments = new ArrayList<>();
                for (Object pathElem : pathElements) {
                    segments.add(new String((byte[]) pathElem, StandardCharsets.UTF_8));
                }
                File currentFile = resolveSafely(downloadDir, baseFolder.toPath(), segments).toFile();

                currentFile.getParentFile().mkdirs();
                try (RandomAccessFile raf = new RandomAccessFile(currentFile, "rw")) {
                    raf.setLength(length);
                }

                fileMappings.add(new FileMapping(currentFile, currentOffset, length));
                currentOffset += length;
            }
            this.totalSize = currentOffset;
            System.out.println("Initialized Multi-File Torrent: " + fileMappings.size() + " files, " + totalSize + " bytes total.");
        } else {
            long length = (long) infoDict.get("length");
            File singleFile = resolveSafely(downloadDir, downloadDir, List.of(baseName)).toFile();
            singleFile.getParentFile().mkdirs();
            try (RandomAccessFile raf = new RandomAccessFile(singleFile, "rw")) {
                raf.setLength(length);
            }
            fileMappings.add(new FileMapping(singleFile, 0, length));
            this.totalSize = length;
            System.out.println("Initialized Single-File Torrent: " + singleFile.getName());
        }
    }

    /**
     * Resolves torrent-supplied path segments under {@code start}, rejecting anything that could
     * escape {@code root} ("..", absolute paths, drive letters, empty segments, separators).
     */
    static Path resolveSafely(Path root, Path start, List<String> segments) {
        if (segments.isEmpty()) {
            throw new SecurityException("Empty path in torrent");
        }
        Path result = start;
        for (String segment : segments) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")
                    || segment.contains("/") || segment.contains("\\") || segment.contains(":")
                    || segment.indexOf('\0') >= 0) {
                throw new SecurityException("Unsafe path segment in torrent: \"" + segment + "\"");
            }
            result = result.resolve(segment);
        }
        Path normalized = result.toAbsolutePath().normalize();
        if (!normalized.startsWith(root) || normalized.equals(root)) {
            throw new SecurityException("Torrent path escapes download directory: " + normalized);
        }
        return normalized;
    }

    public synchronized void writePiece(int pieceIndex, byte[] pieceData) throws Exception {
        long globalWriteOffset = (long) pieceIndex * this.pieceLength;
        int bytesLeftToWrite = pieceData.length;
        int bufferOffset = 0;

        for (FileMapping mapping : fileMappings) {
            if (globalWriteOffset < (mapping.startOffset + mapping.length) &&
                    (globalWriteOffset + bytesLeftToWrite) > mapping.startOffset) {

                long fileLocalOffset = Math.max(0, globalWriteOffset - mapping.startOffset);
                long maxBytesForThisFile = mapping.length - fileLocalOffset;
                int bytesToWriteNow = (int) Math.min(bytesLeftToWrite, maxBytesForThisFile);

                try (RandomAccessFile raf = new RandomAccessFile(mapping.file, "rw")) {
                    raf.seek(fileLocalOffset);
                    raf.write(pieceData, bufferOffset, bytesToWriteNow);
                }

                globalWriteOffset += bytesToWriteNow;
                bufferOffset += bytesToWriteNow;
                bytesLeftToWrite -= bytesToWriteNow;

                if (bytesLeftToWrite == 0) break;
            }
        }
    }

    public long getTotalSize() {
        return totalSize;
    }
}
