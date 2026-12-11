package com.jtorrent.bittorrent;

import com.jtorrent.bittorrent.model.Peer;
import com.jtorrent.bittorrent.service.PeerService;
import com.jtorrent.bittorrent.service.TorrentFileManager;
import com.jtorrent.bittorrent.service.TorrentManager;
import com.jtorrent.bittorrent.service.TrackerService;
import com.jtorrent.bittorrent.utils.PeerIdGenerator;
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

@SpringBootApplication
public class JtorrentApplication implements CommandLineRunner {

    static final int MAX_PEER_THREADS = 50;
    static final long PEER_COOLDOWN_MS = 60_000;
    static final long DEFAULT_TRACKER_INTERVAL_MS = 60_000;
    static final long MAX_TRACKER_INTERVAL_MS = 120_000;
    static final long PROGRESS_LOG_INTERVAL_MS = 30_000;
    static final long LOOP_SLEEP_MS = 5_000;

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
            System.out.println("Usage: java -jar jtorrent.jar <path_to_torrent_file> [output_directory]");
            return;
        }

        Path torrentPath = Path.of(args[0]);
        String outputDir = args.length > 1 ? args[1] : ".";

        if (!Files.exists(torrentPath)) {
            System.out.println("Torrent file not found: " + torrentPath);
            return;
        }

        // --- PARSE TORRENT ---
        BencodeParser parser = new BencodeParser(Files.readAllBytes(torrentPath));
        Map<String, Object> torrentData = (Map<String, Object>) parser.parse();
        byte[] rawInfoBytes = parser.getInfoBytes();
        if (rawInfoBytes == null) {
            System.out.println("Failed to find 'info' dictionary!");
            return;
        }

        byte[] infoHash = MessageDigest.getInstance("SHA-1").digest(rawInfoBytes);
        List<String> trackers = collectTrackers(torrentData);
        if (trackers.isEmpty()) {
            System.out.println("Torrent has no trackers (DHT/magnet-only torrents are not supported).");
            return;
        }

        System.out.println("Loaded " + trackers.size() + " trackers from torrent file.");
        System.out.println("Info Hash (Hex): " + toHex(infoHash));

        Map<String, Object> info = (Map<String, Object>) torrentData.get("info");
        String fileName = new String((byte[]) info.get("name"), StandardCharsets.UTF_8);
        System.out.println("File Name: " + fileName);

        // --- FILE SETUP ---
        TorrentFileManager fileManager = new TorrentFileManager();
        fileManager.initializeFiles(info, outputDir);

        long totalLength = fileManager.getTotalSize();
        long standardPieceLength = ((Number) info.get("piece length")).longValue();
        byte[] piecesAllHashes = (byte[]) info.get("pieces");
        int totalPieces = (int) ((totalLength + standardPieceLength - 1) / standardPieceLength);

        TorrentManager torrentManager = new TorrentManager(totalPieces, (int) standardPieceLength,
                totalLength, piecesAllHashes, fileManager);

        System.out.println("Total Length: " + totalLength + " bytes, " + totalPieces + " pieces");
        System.out.println("Downloading to: " + Path.of(outputDir).toAbsolutePath().normalize());

        // One peer ID for the whole session: trackers and peers must see the same identity.
        String myPeerId = PeerIdGenerator.generate();
        Set<Peer> knownPeers = new LinkedHashSet<>();
        Set<Peer> connectedPeers = ConcurrentHashMap.newKeySet();
        Map<Peer, Long> peerCooldown = new ConcurrentHashMap<>();

        // --- INITIAL ANNOUNCE ---
        long trackerInterval = DEFAULT_TRACKER_INTERVAL_MS;
        try {
            Map<String, Object> response = trackerService.getPeers(trackers, infoHash, myPeerId,
                    0, totalLength, "started");
            trackerInterval = mergeTrackerResponse(response, knownPeers, trackerInterval);
            System.out.println("--- Found " + knownPeers.size() + " Peers ---");
        } catch (Exception e) {
            System.err.println("Tracker failed: " + e.getMessage() + ". Will retry in the main loop.");
        }
        long lastTrackerQuery = System.currentTimeMillis();
        long lastProgressLog = 0;

        ExecutorService executor = Executors.newFixedThreadPool(MAX_PEER_THREADS, runnable -> {
            Thread t = new Thread(runnable);
            t.setDaemon(true); // never keep the JVM alive on a stuck socket
            return t;
        });

        try {
            // --- MAIN LOOP ---
            while (!torrentManager.isComplete()) {
                long completedBytes = torrentManager.getCompletedBytes();
                long left = totalLength - completedBytes;
                long now = System.currentTimeMillis();

                if (now - lastProgressLog > PROGRESS_LOG_INTERVAL_MS) {
                    lastProgressLog = now;
                    int pct = totalLength == 0 ? 100 : (int) (completedBytes * 100 / totalLength);
                    System.out.println("--- Progress: " + completedBytes + " / " + totalLength
                            + " bytes (" + pct + "%), " + connectedPeers.size() + " active peers ---");
                }

                for (Peer currentPeer : knownPeers) {
                    long lastAttempt = peerCooldown.getOrDefault(currentPeer, 0L);
                    if (now - lastAttempt < PEER_COOLDOWN_MS) continue;
                    if (connectedPeers.size() >= MAX_PEER_THREADS) break;
                    if (connectedPeers.add(currentPeer)) {
                        peerCooldown.put(currentPeer, now);
                        executor.submit(() -> {
                            Thread.currentThread().setName("Peer-" + currentPeer.ip());
                            try {
                                peerService.connectToPeer(currentPeer, infoHash, myPeerId, torrentManager);
                            } catch (Exception e) {
                                System.out.println("Peer " + currentPeer + " disconnected: " + e.getMessage());
                            } finally {
                                connectedPeers.remove(currentPeer);
                            }
                        });
                    }
                }

                if (now - lastTrackerQuery > trackerInterval) {
                    lastTrackerQuery = now;
                    try {
                        Map<String, Object> response = trackerService.getPeers(trackers, infoHash, myPeerId,
                                completedBytes, left, null);
                        int before = knownPeers.size();
                        trackerInterval = mergeTrackerResponse(response, knownPeers, trackerInterval);
                        System.out.println("--- Re-queried tracker, " + (knownPeers.size() - before)
                                + " new peers (" + knownPeers.size() + " known) ---");
                    } catch (Exception e) {
                        System.err.println("Tracker re-query failed: " + e.getMessage());
                    }
                }

                Thread.sleep(LOOP_SLEEP_MS);
            }
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(10, TimeUnit.SECONDS);
            fileManager.close();
        }

        System.out.println("Download complete: " + fileName);

        try {
            trackerService.getPeers(trackers, infoHash, myPeerId, totalLength, 0, "completed");
            System.out.println("Sent 'completed' event to tracker.");
        } catch (Exception e) {
            System.err.println("Failed to send completed event: " + e.getMessage());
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

    /** Adds any peers from a tracker response and returns the (capped) re-announce interval. */
    private long mergeTrackerResponse(Map<String, Object> response, Set<Peer> knownPeers, long currentInterval) {
        if (response.containsKey("peers")) {
            knownPeers.addAll(trackerService.parseCompactPeers(response.get("peers")));
        }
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
