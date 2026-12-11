package com.jtorrent.bittorrent.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Maps the torrent's global byte space onto one or more files and writes verified pieces.
 * <p>
 * Writes use positional {@link FileChannel#write(ByteBuffer, long)} on channels that stay open for
 * the whole download, so concurrent writes of different pieces need no global lock.
 */
public class TorrentFileManager implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(TorrentFileManager.class);

    public static class FileMapping {
        public final File file;
        public final long startOffset;
        public final long length;
        private FileChannel channel;

        public FileMapping(File file, long startOffset, long length) {
            this.file = file;
            this.startOffset = startOffset;
            this.length = length;
        }

        /** Opens the channel on first use and keeps it open (avoids open/close per piece). */
        synchronized FileChannel channel() throws IOException {
            // Reopen if a thread interrupt closed it (FileChannel is interruptible).
            if (channel == null || !channel.isOpen()) {
                channel = FileChannel.open(file.toPath(), StandardOpenOption.WRITE, StandardOpenOption.READ);
            }
            return channel;
        }

        synchronized void close() throws IOException {
            if (channel != null) {
                channel.close();
                channel = null;
            }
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
            log.info("Initialized multi-file torrent: {} files, {} bytes total", fileMappings.size(), totalSize);
        } else {
            long length = (long) infoDict.get("length");
            File singleFile = resolveSafely(downloadDir, downloadDir, List.of(baseName)).toFile();
            singleFile.getParentFile().mkdirs();
            try (RandomAccessFile raf = new RandomAccessFile(singleFile, "rw")) {
                raf.setLength(length);
            }
            fileMappings.add(new FileMapping(singleFile, 0, length));
            this.totalSize = length;
            log.info("Initialized single-file torrent: {} ({} bytes)", singleFile.getName(), totalSize);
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

    /** Thread-safe: fileMappings is immutable after initialization and FileChannel positional writes are concurrent-safe. */
    public void writePiece(int pieceIndex, byte[] pieceData) throws IOException {
        long globalWriteOffset = (long) pieceIndex * this.pieceLength;
        int bytesLeftToWrite = pieceData.length;
        int bufferOffset = 0;

        for (FileMapping mapping : fileMappings) {
            if (globalWriteOffset < (mapping.startOffset + mapping.length) &&
                    (globalWriteOffset + bytesLeftToWrite) > mapping.startOffset) {

                long fileLocalOffset = Math.max(0, globalWriteOffset - mapping.startOffset);
                long maxBytesForThisFile = mapping.length - fileLocalOffset;
                int bytesToWriteNow = (int) Math.min(bytesLeftToWrite, maxBytesForThisFile);

                FileChannel channel = mapping.channel();
                ByteBuffer slice = ByteBuffer.wrap(pieceData, bufferOffset, bytesToWriteNow);
                long position = fileLocalOffset;
                while (slice.hasRemaining()) {
                    position += channel.write(slice, position);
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

    List<FileMapping> getFileMappings() {
        return List.copyOf(fileMappings);
    }

    @Override
    public void close() throws IOException {
        IOException first = null;
        for (FileMapping mapping : fileMappings) {
            try {
                mapping.close();
            } catch (IOException e) {
                if (first == null) first = e;
            }
        }
        if (first != null) throw first;
    }
}
