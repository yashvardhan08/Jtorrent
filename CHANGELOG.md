# Changelog

All notable changes to this project will be documented in this file.

## [Unreleased]

### Added

- Crash-safe download resume (`TorrentManager.verifyExistingPieces` + positional `TorrentFileManager.readPiece`), SHA-1 verifying pre-existing single/multi-file data on startup with zero overhead on fresh downloads and BEP-0003 session `downloaded` accounting.
- Live CLI download telemetry (`DownloadTelemetry`): exponential moving average throughput (`MB/s`), ASCII progress bar, `ETA`, 1s main-loop scheduling, and completion transfer summaries.
- GitHub Actions Java 21 CI pipeline (`.github/workflows/ci.yml`) and multi-stage non-root Alpine JRE 21 `Dockerfile`.
- Structured SLF4J/Logback logging across all services (`INFO` lifecycle/progress, `DEBUG` wire/tracker diagnostics).
- Token-scoped 45-second piece leases (`TorrentManager.PieceClaim`) so trickle/stalled peers are automatically reclaimed without stale failure races.
- Uniform reservoir-sampled random tie-breaking in rarest-first piece selection and up-front `.torrent` piece/hash metadata validation.
- Java 21 virtual-thread peer execution (`Executors.newVirtualThreadPerTaskExecutor()`, bounded at 50 active peers) and deeper 16-block (256 KB) request pipelining.
- BEP-0015 UDP exponential-backoff retransmission, persistent 32-bit session `key`, IPv6 compact peer parsing (`peers6`, BEP-0007), and a JVM shutdown hook that sends `event=stopped` on `SIGINT`.
- Optional `[output_directory]` CLI argument on `JtorrentApplication`.
- Comprehensive JUnit 5 unit test suite (43 tests) covering `BencodeParser`, `TorrentManager`, `TorrentFileManager`, `TrackerService`, `PeerService`, and `DownloadTelemetry`.

### Security

- Added path-traversal validation (`TorrentFileManager.resolveSafely`) rejecting `..`, path separators, drive letters, and any path escaping the download directory.

### Fixed

- Restored `spring-boot-starter` compile dependency, pinned Java 21, and removed unused `guava` dependency in `pom.xml`.
- Bug #1 — Fixed `CHOKE` handling so peer connections close cleanly instead of hanging.
- Bug #2, #7, #8 — Hardened peer wire protocol: validated 68-byte handshake (`BitTorrent protocol` + `infoHash`), message length bounds, `BITFIELD` length, `HAVE` bounds, and `PIECE` index/offset/exact block length; eliminated partial `skipBytes` stream desynchronization.
- Bug #3 — Enlarged UDP tracker response buffer from 4096 to 65507 bytes to prevent silent truncation of large peer lists.
- Bug #4 — Replaced per-piece `RandomAccessFile` open/close and outer `TorrentManager` lock during I/O with persistent `FileChannel` positional writes.
- Bug #5 — Decremented piece availability on peer disconnect (`unregisterPeerBitfield`) and prevented double counting across `HAVE` and `BITFIELD`.
- Bug #6 — Hardened `BencodeParser` to parse string lengths as `long`, capture only the top-level `info` dictionary for `infoHash`, enforce nesting depth limits, and reject malformed encodings.
- Bug #9 — Tracked exact verified bytes (accounting for a shorter final piece), reused a single session `peer_id` across trackers and peers, fixed HTTP tracker `?`/`&` query separators and timeouts, validated UDP tracker responses/error packets, and supported non-compact dictionary peer lists.

### Removed

- Unused `TorrentMetadata` record.
