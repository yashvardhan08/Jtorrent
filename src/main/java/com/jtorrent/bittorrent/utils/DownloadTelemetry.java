package com.jtorrent.bittorrent.utils;

import java.util.Locale;

/**
 * Tracks rolling download throughput (exponential moving average) and formats human-readable
 * CLI progress bars, transfer rates, and ETAs.
 */
public class DownloadTelemetry {

    private static final double EMA_ALPHA = 0.35;
    private static final int BAR_WIDTH = 20;

    private final long totalBytes;
    private final long initialCompletedBytes;
    private final long startTimeMs;

    private long lastSampleTimeMs;
    private long lastCompletedBytes;
    private double rollingBytesPerSec = 0.0;
    private boolean hasSpeedSample = false;

    public DownloadTelemetry(long totalBytes, long initialCompletedBytes, long startTimeMs) {
        this.totalBytes = Math.max(0, totalBytes);
        this.initialCompletedBytes = Math.max(0, initialCompletedBytes);
        this.startTimeMs = startTimeMs;
        this.lastSampleTimeMs = startTimeMs;
        this.lastCompletedBytes = this.initialCompletedBytes;
    }

    /** Records a progress sample and updates the rolling EMA throughput estimate. */
    public void sample(long completedBytes, long nowMs) {
        long elapsedMs = nowMs - lastSampleTimeMs;
        if (elapsedMs <= 0) {
            return;
        }
        long deltaBytes = Math.max(0, completedBytes - lastCompletedBytes);
        double instantRate = (deltaBytes * 1000.0) / elapsedMs;

        if (!hasSpeedSample) {
            if (deltaBytes > 0) {
                rollingBytesPerSec = instantRate;
                hasSpeedSample = true;
            }
        } else {
            rollingBytesPerSec = (EMA_ALPHA * instantRate) + ((1.0 - EMA_ALPHA) * rollingBytesPerSec);
        }

        lastCompletedBytes = completedBytes;
        lastSampleTimeMs = nowMs;
    }

    public double getRollingBytesPerSec() {
        return rollingBytesPerSec;
    }

    public String formatProgressLine(long completedBytes, int completedPieces, int totalPieces, int activePeers) {
        double pct = totalBytes == 0 ? 100.0 : Math.min(100.0, (completedBytes * 100.0) / totalBytes);
        long remaining = Math.max(0, totalBytes - completedBytes);
        return String.format(Locale.ROOT, "%s %5.1f%% | %s / %s (%d/%d pcs) | %s | ETA %s | %d peers",
                progressBar(completedBytes, totalBytes, BAR_WIDTH),
                pct,
                formatBytes(completedBytes),
                formatBytes(totalBytes),
                completedPieces,
                totalPieces,
                formatSpeed(rollingBytesPerSec),
                formatEta(remaining, rollingBytesPerSec),
                activePeers);
    }

    public String formatCompletionSummary(long completedBytes, long endTimeMs) {
        long sessionBytes = Math.max(0, completedBytes - initialCompletedBytes);
        double elapsedSec = Math.max(0.001, (endTimeMs - startTimeMs) / 1000.0);
        double avgRate = sessionBytes / elapsedSec;
        return String.format(Locale.ROOT, "Transferred %s in %s (avg %s)",
                formatBytes(sessionBytes),
                formatDuration(Math.max(1L, Math.round(elapsedSec))),
                formatSpeed(avgRate));
    }

    public static String progressBar(long completedBytes, long totalBytes, int width) {
        int filled = totalBytes <= 0
                ? width
                : (int) Math.min(width, Math.max(0, Math.round((completedBytes * (double) width) / totalBytes)));
        StringBuilder bar = new StringBuilder(width + 2);
        bar.append('[');
        for (int i = 0; i < width; i++) {
            bar.append(i < filled ? '#' : '-');
        }
        bar.append(']');
        return bar.toString();
    }

    public static String formatBytes(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        double kb = bytes / 1024.0;
        if (kb < 1024) {
            return String.format(Locale.ROOT, "%.1f KB", kb);
        }
        double mb = kb / 1024.0;
        if (mb < 1024) {
            return String.format(Locale.ROOT, "%.1f MB", mb);
        }
        double gb = mb / 1024.0;
        return String.format(Locale.ROOT, "%.2f GB", gb);
    }

    public static String formatSpeed(double bytesPerSec) {
        return formatBytes(Math.max(0L, Math.round(bytesPerSec))) + "/s";
    }

    public static String formatEta(long remainingBytes, double bytesPerSec) {
        if (remainingBytes <= 0) {
            return "0s";
        }
        if (bytesPerSec < 1.0) {
            return "--:--";
        }
        long seconds = (long) Math.ceil(remainingBytes / bytesPerSec);
        return formatDuration(seconds);
    }

    public static String formatDuration(long totalSeconds) {
        long s = Math.max(0, totalSeconds);
        long hours = s / 3600;
        long minutes = (s % 3600) / 60;
        long seconds = s % 60;
        if (hours > 0) {
            return String.format(Locale.ROOT, "%dh %02dm %02ds", hours, minutes, seconds);
        }
        if (minutes > 0) {
            return String.format(Locale.ROOT, "%02dm %02ds", minutes, seconds);
        }
        return seconds + "s";
    }
}
