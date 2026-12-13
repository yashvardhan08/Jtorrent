package com.jtorrent.bittorrent;

import com.jtorrent.bittorrent.model.Peer;
import com.jtorrent.bittorrent.service.PeerService;
import com.jtorrent.bittorrent.service.TorrentFileManager;
import com.jtorrent.bittorrent.service.TorrentManager;
import com.jtorrent.bittorrent.service.TrackerService;
import com.jtorrent.bittorrent.utils.DownloadTelemetry;
import com.jtorrent.bittorrent.utils.PeerIdGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@SpringBootApplication
public class JtorrentApplication implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(JtorrentApplication.class);

    static final int MAX_ACTIVE_PEERS = 50;
    static final long PEER_COOLDOWN_MS = 60_000;
    static final long DEFAULT_TRACKER_INTERVAL_MS = 60_000;
    static final long MAX_TRACKER_INTERVAL_MS = 120_000;
    static final long PROGRESS_LOG_INTERVAL_MS = 5_000;
    static final long LOOP_SLEEP_MS = 1_000;

    @Autowired
    private TrackerService trackerService;

    @Autowired
    private PeerService peerService;

    public static void main(String[] args) {
        SpringApplication.run(JtorrentApplication.class, args);
    }

    @Override
    @SuppressWarnings("unchecked")
    public void run(String... args) throws Exception {
        if (args.length == 0) {
            log.info("Usage: java -jar jtorrent.jar <path_to_torrent_file> [output_directory]");
            return;
        }

        Path torrentPath = Path.of(args[0]);
        String outputDir = args.length > 1 ? args[1] : ".";

        if (!Files.exists(torrentPath)) {
            log.error("Torrent file not found: {}", torrentPath);
            return;
        }

        // --- PARSE TORRENT ---
        BencodeParser parser = new BencodeParser(Files.readAllBytes(torrentPath));
        Map<String, Object> torrentData = (Map<String, Object>) parser.parse();
        byte[] rawInfoBytes = parser.getInfoBytes();
        if (rawInfoBytes == null) {
            log.error("Failed to find 'info' dictionary in {}", torrentPath);
            return;
        }

        byte[] infoHash = MessageDigest.getInstance("SHA-1").digest(rawInfoBytes);
        List<String> trackers = collectTrackers(torrentData);
        if (trackers.isEmpty()) {
            log.error("Torrent has no trackers (DHT/magnet-only torrents are not supported).");
            return;
        }

        log.info("Loaded {} trackers from torrent file", trackers.size());
        log.info("Info Hash (Hex): {}", toHex(infoHash));

        Map<String, Object> info = (Map<String, Object>) torrentData.get("info");
        String fileName = new String((byte[]) info.get("name"), StandardCharsets.UTF_8);
        log.info("File Name: {}", fileName);

        // --- VALIDATE METADATA & FILE SETUP ---
        if (!(info.get("piece length") instanceof Number pieceLenNum)) {
            log.error("Invalid torrent: missing numeric 'piece length'");
            return;
        }
        long standardPieceLength = pieceLenNum.longValue();
        if (standardPieceLength <= 0 || standardPieceLength > Integer.MAX_VALUE) {
            log.error("Invalid torrent 'piece length': {}", standardPieceLength);
            return;
        }
        if (!(info.get("pieces") instanceof byte[] piecesAllHashes) || piecesAllHashes.length % 20 != 0) {
            log.error("Invalid torrent: 'pieces' hash blob is missing or not a multiple of 20 bytes");
            return;
        }

        TorrentFileManager fileManager = new TorrentFileManager();
        fileManager.initializeFiles(info, outputDir);

        long totalLength = fileManager.getTotalSize();
        int totalPieces = (int) ((totalLength + standardPieceLength - 1) / standardPieceLength);
        if (piecesAllHashes.length != totalPieces * 20) {
            fileManager.close();
            log.error("Invalid torrent: expected {} piece hashes ({} bytes), got {} bytes",
                    totalPieces, totalPieces * 20, piecesAllHashes.length);
            return;
        }

        TorrentManager torrentManager = new TorrentManager(totalPieces, (int) standardPieceLength,
                totalLength, piecesAllHashes, fileManager);

        log.info("Total Length: {} bytes, {} pieces", totalLength, totalPieces);
        log.info("Downloading to: {}", Path.of(outputDir).toAbsolutePath().normalize());

        torrentManager.verifyExistingPieces();
        long initialCompletedBytes = torrentManager.getCompletedBytes();
        if (torrentManager.isComplete()) {
            log.info("All {} pieces already verified on disk for '{}'; download is already complete.",
                    totalPieces, fileName);
            fileManager.close();
            return;
        }

        // One peer ID for the whole session: trackers and peers must see the same identity.
        String myPeerId = PeerIdGenerator.generate();
        Set<Peer> knownPeers = new LinkedHashSet<>();
        Set<Peer> connectedPeers = ConcurrentHashMap.newKeySet();
        Map<Peer, Long> peerCooldown = new ConcurrentHashMap<>();

        // --- INITIAL ANNOUNCE ---
        long trackerInterval = DEFAULT_TRACKER_INTERVAL_MS;
        long initialLeft = totalLength - initialCompletedBytes;
        try {
            Map<String, Object> response = trackerService.getPeers(trackers, infoHash, myPeerId,
                    0, initialLeft, "started");
            trackerInterval = mergeTrackerResponse(response, knownPeers, trackerInterval);
            log.info("Found {} peers from initial tracker announce", knownPeers.size());
        } catch (Exception e) {
            log.warn("Initial tracker announce failed: {}. Will retry in the main loop.", e.getMessage());
        }
        long startTimeMs = System.currentTimeMillis();
        long lastTrackerQuery = startTimeMs;
        long lastProgressLog = 0;
        DownloadTelemetry telemetry = new DownloadTelemetry(totalLength, initialCompletedBytes, startTimeMs);

        // Notify tracker with 'stopped' if the JVM terminates mid-download (e.g. Ctrl+C).
        AtomicBoolean finished = new AtomicBoolean(false);
        Thread shutdownHook = new Thread(() -> {
            if (!finished.get()) {
                long done = torrentManager.getCompletedBytes();
                long sessionDownloaded = Math.max(0, done - initialCompletedBytes);
                try {
                    trackerService.getPeers(trackers, infoHash, myPeerId,
                            sessionDownloaded, totalLength - done, "stopped");
                    log.info("Sent 'stopped' event to tracker.");
                } catch (Exception e) {
                    log.debug("Failed to send 'stopped' event on shutdown: {}", e.getMessage());
                }
                try {
                    fileManager.close();
                } catch (Exception ignored) {
                }
            }
        }, "jtorrent-shutdown");
        Runtime.getRuntime().addShutdownHook(shutdownHook);

        // Java 21 virtual threads handle blocking peer socket I/O with minimal memory overhead;
        // MAX_ACTIVE_PEERS bounds the number of simultaneous TCP connections.
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

        try {
            // --- MAIN LOOP ---
            while (!torrentManager.isComplete()) {
                long completedBytes = torrentManager.getCompletedBytes();
                long left = totalLength - completedBytes;
                long now = System.currentTimeMillis();
                telemetry.sample(completedBytes, now);

                if (now - lastProgressLog >= PROGRESS_LOG_INTERVAL_MS) {
                    lastProgressLog = now;
                    log.info("{}", telemetry.formatProgressLine(
                            completedBytes, torrentManager.getCompletedPiecesCount(), totalPieces, connectedPeers.size()));
                }

                for (Peer currentPeer : knownPeers) {
                    long lastAttempt = peerCooldown.getOrDefault(currentPeer, 0L);
                    if (now - lastAttempt < PEER_COOLDOWN_MS) continue;
                    if (connectedPeers.size() >= MAX_ACTIVE_PEERS) break;
                    if (connectedPeers.add(currentPeer)) {
                        peerCooldown.put(currentPeer, now);
                        executor.submit(() -> {
                            Thread.currentThread().setName("peer-" + currentPeer);
                            try {
                                peerService.connectToPeer(currentPeer, infoHash, myPeerId, torrentManager);
                            } catch (Exception e) {
                                log.debug("Peer {} disconnected: {}", currentPeer, e.getMessage());
                            } finally {
                                connectedPeers.remove(currentPeer);
                            }
                        });
                    }
                }

                if (now - lastTrackerQuery > trackerInterval) {
                    lastTrackerQuery = now;
                    long sessionDownloaded = Math.max(0, completedBytes - initialCompletedBytes);
                    try {
                        Map<String, Object> response = trackerService.getPeers(trackers, infoHash, myPeerId,
                                sessionDownloaded, left, null);
                        int before = knownPeers.size();
                        trackerInterval = mergeTrackerResponse(response, knownPeers, trackerInterval);
                        log.info("Re-queried tracker: {} new peers ({} known)",
                                knownPeers.size() - before, knownPeers.size());
                    } catch (Exception e) {
                        log.warn("Tracker re-query failed: {}", e.getMessage());
                    }
                }

                Thread.sleep(LOOP_SLEEP_MS);
            }
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(10, TimeUnit.SECONDS);
            fileManager.close();
        }

        finished.set(true);
        try {
            Runtime.getRuntime().removeShutdownHook(shutdownHook);
        } catch (IllegalStateException ignored) {
            // Shutdown already in progress
        }

        long endTimeMs = System.currentTimeMillis();
        telemetry.sample(totalLength, endTimeMs);
        log.info("Download complete: {} — {}", fileName, telemetry.formatCompletionSummary(totalLength, endTimeMs));

        long totalSessionDownloaded = Math.max(0, totalLength - initialCompletedBytes);
        try {
            trackerService.getPeers(trackers, infoHash, myPeerId, totalSessionDownloaded, 0, "completed");
            log.info("Sent 'completed' event to tracker.");
        } catch (Exception e) {
            log.warn("Failed to send completed event: {}", e.getMessage());
        }
    }

    /** Builds a de-duplicated tracker list from "announce" and every tier of "announce-list". */
    @SuppressWarnings("unchecked")
    static List<String> collectTrackers(Map<String, Object> torrentData) {
        Set<String> trackers = new LinkedHashSet<>();
        if (torrentData.get("announce") instanceof byte[] announce) {
            trackers.add(new String(announce, StandardCharsets.UTF_8));
        }
        if (torrentData.get("announce-list") instanceof List<?> tiers) {
            for (Object tierObj : tiers) {
                if (!(tierObj instanceof List<?> tier)) continue;
                for (Object trackerObj : tier) {
                    trackers.add(trackerObj instanceof byte[] b
                            ? new String(b, StandardCharsets.UTF_8)
                            : trackerObj.toString());
                }
            }
        }
        return new ArrayList<>(trackers);
    }

    /** Adds any IPv4/IPv6 peers from a tracker response and returns the (capped) re-announce interval. */
    private long mergeTrackerResponse(Map<String, Object> response, Set<Peer> knownPeers, long currentInterval) {
        knownPeers.addAll(trackerService.extractPeers(response));
        if (response.get("interval") instanceof Number interval && interval.longValue() > 0) {
            return Math.min(interval.longValue() * 1000, MAX_TRACKER_INTERVAL_MS);
        }
        return currentInterval;
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
