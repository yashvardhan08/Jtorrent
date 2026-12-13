package com.jtorrent.bittorrent.utils;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DownloadTelemetryTest {

    @Test
    void formatsSizesRatesDurationsAndBars() {
        assertEquals("512 B", DownloadTelemetry.formatBytes(512));
        assertEquals("2.0 KB", DownloadTelemetry.formatBytes(2048));
        assertEquals("5.5 MB", DownloadTelemetry.formatBytes(Math.round(5.5 * 1024 * 1024)));
        assertEquals("1.50 GB", DownloadTelemetry.formatBytes(Math.round(1.5 * 1024 * 1024 * 1024)));

        assertEquals("10.0 MB/s", DownloadTelemetry.formatSpeed(10 * 1024 * 1024));
        assertEquals("--:--", DownloadTelemetry.formatEta(1024, 0.0));
        assertEquals("0s", DownloadTelemetry.formatEta(0, 1024));
        assertEquals("45s", DownloadTelemetry.formatDuration(45));
        assertEquals("02m 05s", DownloadTelemetry.formatDuration(125));
        assertEquals("1h 01m 01s", DownloadTelemetry.formatDuration(3661));

        assertEquals("[#####-----]", DownloadTelemetry.progressBar(50, 100, 10));
        assertEquals("[##########]", DownloadTelemetry.progressBar(0, 0, 10));
    }

    @Test
    void computesRollingThroughputAndSessionSummary() {
        long mb = 1024L * 1024L;
        // Resumed at 20 MB out of 100 MB
        DownloadTelemetry telemetry = new DownloadTelemetry(100 * mb, 20 * mb, 1_000L);

        // +10 MB in 1s => 10 MB/s initial sample
        telemetry.sample(30 * mb, 2_000L);
        assertEquals(10.0 * mb, telemetry.getRollingBytesPerSec(), 1.0);

        String line = telemetry.formatProgressLine(30 * mb, 30, 100, 18);
        assertTrue(line.contains("[######--------------]  30.0%"));
        assertTrue(line.contains("30.0 MB / 100.0 MB (30/100 pcs)"));
        assertTrue(line.contains("10.0 MB/s"));
        assertTrue(line.contains("ETA 7s"));
        assertTrue(line.contains("18 peers"));

        // Finish remaining 70 MB (80 MB session total) over 8 seconds => avg 10.0 MB/s
        String summary = telemetry.formatCompletionSummary(100 * mb, 9_000L);
        assertEquals("Transferred 80.0 MB in 8s (avg 10.0 MB/s)", summary);
    }
}
