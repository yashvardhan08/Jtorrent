package com.jtorrent.bittorrent.utils;

import java.security.SecureRandom;

public class PeerIdGenerator {

    private static final SecureRandom RANDOM = new SecureRandom();

    /**
     * Generates a 20-byte Azureus-style peer ID: "-JT0001-" followed by 12 random digits.
     * Generate once per session and reuse it for every tracker announce and peer handshake.
     */
    public static String generate() {
        StringBuilder id = new StringBuilder("-JT0001-");
        while (id.length() < 20) {
            id.append(RANDOM.nextInt(10));
        }
        return id.toString();
    }
}
