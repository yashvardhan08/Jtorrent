package com.jtorrent.bittorrent.service;

import com.jtorrent.bittorrent.BencodeParser;
import com.jtorrent.bittorrent.model.Peer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

@Service
public class TrackerService {

    private static final Logger log = LoggerFactory.getLogger(TrackerService.class);

    static final int LISTEN_PORT = 6881;
    static final int NUM_WANT = 50;
    static final int UDP_TIMEOUT_MS = 5000;
    static final int HTTP_CONNECT_TIMEOUT_MS = 5000;
    static final int HTTP_READ_TIMEOUT_MS = 10000;

    private static final long UDP_PROTOCOL_ID = 0x41727101980L;
    private static final int ACTION_CONNECT = 0;
    private static final int ACTION_ANNOUNCE = 1;
    private static final int ACTION_ERROR = 3;

    private final Random random = new SecureRandom();

    /**
     * Announces to each tracker in order until one responds.
     *
     * @param peerId     our stable 20-byte session peer ID (must be the same one used in peer handshakes)
     * @param downloaded bytes verified so far
     * @param left       bytes still needed
     * @param event      "started", "completed", "stopped" or null for a regular announce
     */
    public Map<String, Object> getPeers(List<String> trackers, byte[] infoHash, String peerId,
                                        long downloaded, long left, String event) throws Exception {
        Exception lastException = null;

        for (String url : trackers) {
            try {
                log.debug("Attempting tracker: {}", url);

                if (url.startsWith("udp://")) {
                    return getPeersUDP(url, infoHash, peerId, downloaded, left, event);
                } else if (url.startsWith("http://") || url.startsWith("https://")) {
                    return getPeersHTTP(url, infoHash, peerId, downloaded, left, event);
                } else {
                    log.debug("Skipping unsupported tracker protocol: {}", url);
                }
            } catch (Exception e) {
                log.warn("Tracker failed ({}): {}", url, e.getMessage());
                lastException = e;
            }
        }

        throw new RuntimeException("All trackers failed to respond. Last error: " +
                (lastException != null ? lastException.getMessage() : "Unknown"));
    }

    static int eventCode(String event) {
        if (event == null) return 0;
        return switch (event.toLowerCase()) {
            case "completed" -> 1;
            case "started" -> 2;
            case "stopped" -> 3;
            default -> 0;
        };
    }

    private Map<String, Object> getPeersUDP(String announceUrl, byte[] infoHash, String peerId,
                                            long downloaded, long left, String event) throws Exception {
        URI uri = new URI(announceUrl);
        String host = uri.getHost();
        if (host == null || uri.getPort() == -1) {
            throw new IOException("UDP tracker URL must include host and port: " + announceUrl);
        }
        int port = uri.getPort();

        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setSoTimeout(UDP_TIMEOUT_MS);
            InetAddress address = InetAddress.getByName(host);

            // --- CONNECT ---
            int connectTransactionId = random.nextInt();
            ByteBuffer connectReq = ByteBuffer.allocate(16);
            connectReq.putLong(UDP_PROTOCOL_ID);
            connectReq.putInt(ACTION_CONNECT);
            connectReq.putInt(connectTransactionId);
            socket.send(new DatagramPacket(connectReq.array(), 16, address, port));

            byte[] connectResBuf = new byte[2048];
            DatagramPacket connectResPacket = new DatagramPacket(connectResBuf, connectResBuf.length);
            socket.receive(connectResPacket);
            ByteBuffer connectRes = checkUdpResponse(connectResBuf, connectResPacket.getLength(),
                    ACTION_CONNECT, connectTransactionId, 16);
            long connectionId = connectRes.getLong();

            // --- ANNOUNCE ---
            int announceTransactionId = random.nextInt();
            ByteBuffer announceReq = ByteBuffer.allocate(98);
            announceReq.putLong(connectionId);
            announceReq.putInt(ACTION_ANNOUNCE);
            announceReq.putInt(announceTransactionId);
            announceReq.put(infoHash);
            announceReq.put(peerId.getBytes(StandardCharsets.ISO_8859_1));
            announceReq.putLong(downloaded);
            announceReq.putLong(left);
            announceReq.putLong(0);                 // uploaded
            announceReq.putInt(eventCode(event));
            announceReq.putInt(0);                  // IP address (default)
            announceReq.putInt(random.nextInt());   // key
            announceReq.putInt(NUM_WANT);
            announceReq.putShort((short) LISTEN_PORT);
            socket.send(new DatagramPacket(announceReq.array(), 98, address, port));

            byte[] announceResBuf = new byte[65507];
            DatagramPacket announceResPacket = new DatagramPacket(announceResBuf, announceResBuf.length);
            socket.receive(announceResPacket);
            ByteBuffer announceRes = checkUdpResponse(announceResBuf, announceResPacket.getLength(),
                    ACTION_ANNOUNCE, announceTransactionId, 20);

            int interval = announceRes.getInt();
            announceRes.getInt(); // leechers
            announceRes.getInt(); // seeders

            byte[] peersBytes = new byte[announceRes.remaining()];
            announceRes.get(peersBytes);

            Map<String, Object> responseMap = new HashMap<>();
            responseMap.put("interval", (long) interval);
            responseMap.put("peers", peersBytes);
            return responseMap;
        }
    }

    /**
     * Validates a UDP tracker response header and returns a buffer positioned just after it.
     * Handles BEP-0015 error packets (action 3).
     */
    static ByteBuffer checkUdpResponse(byte[] buf, int length, int expectedAction, int transactionId,
                                       int minLength) throws IOException {
        if (length < 8) {
            throw new IOException("UDP tracker response too short (" + length + " bytes)");
        }
        ByteBuffer res = ByteBuffer.wrap(buf, 0, length);
        int action = res.getInt();
        int txId = res.getInt();
        if (txId != transactionId) {
            throw new IOException("UDP tracker transaction ID mismatch");
        }
        if (action == ACTION_ERROR) {
            String message = new String(buf, 8, length - 8, StandardCharsets.UTF_8);
            throw new IOException("UDP tracker error: " + message);
        }
        if (action != expectedAction) {
            throw new IOException("Unexpected UDP tracker action " + action + " (expected " + expectedAction + ")");
        }
        if (length < minLength) {
            throw new IOException("UDP tracker response too short (" + length + " < " + minLength + " bytes)");
        }
        return res;
    }

    static String buildAnnounceUrl(String announceUrl, byte[] infoHash, String peerId,
                                   long downloaded, long left, String event) {
        StringBuilder url = new StringBuilder(announceUrl);
        url.append(announceUrl.contains("?") ? '&' : '?')
                .append("info_hash=").append(percentEncode(infoHash))
                .append("&peer_id=").append(percentEncode(peerId.getBytes(StandardCharsets.ISO_8859_1)))
                .append("&port=").append(LISTEN_PORT)
                .append("&uploaded=0")
                .append("&downloaded=").append(downloaded)
                .append("&left=").append(left)
                .append("&compact=1")
                .append("&numwant=").append(NUM_WANT);
        if (event != null && !event.isEmpty()) {
            url.append("&event=").append(event);
        }
        return url.toString();
    }

    static String percentEncode(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 3);
        for (byte b : bytes) {
            int c = b & 0xFF;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.' || c == '~') {
                sb.append((char) c);
            } else {
                sb.append(String.format("%%%02X", c));
            }
        }
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> getPeersHTTP(String announceUrl, byte[] infoHash, String peerId,
                                             long downloaded, long left, String event) throws Exception {
        String url = buildAnnounceUrl(announceUrl, infoHash, peerId, downloaded, left, event);
        HttpURLConnection connection = (HttpURLConnection) URI.create(url).toURL().openConnection();
        connection.setRequestMethod("GET");
        connection.setConnectTimeout(HTTP_CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(HTTP_READ_TIMEOUT_MS);

        try (java.io.InputStream in = connection.getInputStream()) {
            byte[] responseBytes = in.readAllBytes();
            Object parsed = new BencodeParser(responseBytes).parse();
            if (!(parsed instanceof Map)) {
                throw new IOException("Tracker response is not a bencoded dictionary");
            }
            Map<String, Object> response = (Map<String, Object>) parsed;
            if (response.get("failure reason") instanceof byte[] reason) {
                throw new IOException("Tracker failure: " + new String(reason, StandardCharsets.UTF_8));
            }
            return response;
        } finally {
            connection.disconnect();
        }
    }

    /**
     * Parses either the compact (BEP-0023, 6 bytes per peer) or the dictionary form of the peer list.
     */
    @SuppressWarnings("unchecked")
    public List<Peer> parseCompactPeers(Object peersBlob) {
        List<Peer> peerList = new ArrayList<>();
        if (peersBlob == null) return peerList;

        if (peersBlob instanceof List<?> list) {
            for (Object entry : list) {
                if (!(entry instanceof Map)) continue;
                Map<String, Object> dict = (Map<String, Object>) entry;
                Object ip = dict.get("ip");
                Object port = dict.get("port");
                if (ip instanceof byte[] ipBytes && port instanceof Number portNum) {
                    int p = portNum.intValue();
                    if (p > 0 && p <= 65535) {
                        peerList.add(new Peer(new String(ipBytes, StandardCharsets.UTF_8), p));
                    }
                }
            }
            return peerList;
        }

        byte[] peers = peersBlob instanceof String s
                ? s.getBytes(StandardCharsets.ISO_8859_1)
                : (byte[]) peersBlob;

        for (int i = 0; i <= peers.length - 6; i += 6) {
            String ip = String.format("%d.%d.%d.%d",
                    peers[i] & 0xFF, peers[i + 1] & 0xFF, peers[i + 2] & 0xFF, peers[i + 3] & 0xFF);
            int port = ((peers[i + 4] & 0xFF) << 8) | (peers[i + 5] & 0xFF);
            if (port != 0) {
                peerList.add(new Peer(ip, port));
            }
        }
        return peerList;
    }
}
