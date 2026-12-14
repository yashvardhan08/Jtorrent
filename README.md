# Jtorrent — BitTorrent Engine in Java 21

[![CI](https://github.com/yashvardhan08/Jtorrent/actions/workflows/ci.yml/badge.svg)](https://github.com/yashvardhan08/Jtorrent/actions/workflows/ci.yml)
![Java 21](https://img.shields.io/badge/Java-21%20(Virtual%20Threads)-ED8B00)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.0.5-6DB33F)

## 1. Overview

Jtorrent is a **protocol-level BitTorrent download engine** written from scratch in Java 21 without third-party BitTorrent libraries. It speaks native UDP tracker protocol (BEP-0015 with exponential backoff), HTTP/HTTPS trackers, IPv4/IPv6 compact peer discovery (BEP-0023 / BEP-0007), and the BitTorrent peer wire protocol (BEP-0003) over Java 21 virtual threads and lock-free positional `FileChannel` disk I/O, with automatic crash-safe SHA-1 piece recovery on startup.

![Jtorrent Live Download & Crash-Safe Resume](docs/demo.gif)

**Stack:** Java 21, Spring Boot 4.0 (DI only — no web layer), Maven

---

## 2. Architecture Diagram

```
┌──────────────────────────────────────────────────────────────────────────────┐
│                          JtorrentApplication                                 │
│                      (Spring Boot CommandLineRunner)                         │
│                                                                              │
│  ┌─────────────────┐  ┌──────────────────┐  ┌────────────────────────────┐  │
│  │  BencodeParser   │  │  TrackerService   │  │  Main Download Loop       │  │
│  │                  │  │                  │  │                            │  │
│  │  .torrent file   │  │  UDP (BEP-0015)  │  │  Virtual Threads (max 50)  │  │
│  │  → Map<String,   │  │  HTTP(S)         │  │  Peer cooldown (60s)      │  │
│  │    Object>        │  │  announce-list   │  │  Tracker re-query loop    │  │
│  │  infoBytes[]      │  │  fallback        │  │  Live EMA MB/s + ETA (5s)  │  │
│  └────────┬─────────┘  └────────┬─────────┘  └─────────────┬──────────────┘  │
└───────────┼─────────────────────┼──────────────────────────┼─────────────────┘
            │ infoHash, left      │ peerId, infoHash         │
            ▼                     ▼                          ▼

┌──────────────────────────────────────────────────────────────────────────────┐
│                             PeerService                                       │
│               (One instance per peer connection, runs in thread pool)         │
│                                                                              │
│  ┌──────────┐    ┌─────────────┐    ┌───────────────────┐    ┌───────────┐  │
│  │Handshake │───▶│  Send       │───▶│  Wait for         │───▶│ Download  │  │
│  │68 bytes  │    │  Interested │    │  Unchoke +        │    │ Loop      │  │
│  │pstr=19   │    │  (msg ID 2) │    │  BITFIELD/HAVE    │    │           │  │
│  └──────────┘    └─────────────┘    └───────────────────┘    └─────┬─────┘  │
│                                                                    │        │
│  ┌─────────────────────────────────────────────────────────────────┘        │
│  │                                                                          │
│  │  ┌─────────────────────────────────────────────────────────────────┐     │
│  │  │ downloadPiece(index)                                            │     │
│  │  │                                                                 │     │
│  │  │  1. Send initial burst of 16 block requests (msg ID 6, 16KB)   │     │
│  │  │  2. Loop: receive piece responses (msg ID 7)                    │     │
│  │  │  3. On each response: copy block → pieceData[], refill window   │     │
│  │  │  4. When all blocks received: SHA-1 hash verification           │     │
│  │  │  5. On valid: writePiece() + markPieceComplete()                │     │
│  │  │  6. On fail:  markPieceFailed() (releases for other peers)      │     │
│  │  └──────────────────────────────────────┬──────────────────────────┘     │
│  └─────────────────────────────────────────┼────────────────────────────────┘
└────────────────────────────────────────────┼─────────────────────────────────┘
                                             │
                                             ▼

┌──────────────────────────────────────────────────────────────────────────────┐
│                           TorrentManager                                      │
│                   (Piece State & Selection — "The Brain")                      │
│                                                                              │
│  STATE                                     METHODS                           │
│  ┌──────────────────────────────┐          ┌──────────────────────────┐      │
│  │ completedPieces[boolean[]]   │          │ getOptimalPieceToDownload│      │
│  │ inProgressPieces[boolean[]]  │          │   (rarest-first)         │      │
│  │ rarityMap[int[]]             │          │ registerPeerBitfield()   │      │
│  │ completedCount               │          │ registerSinglePiece()    │      │
│  │ piecesAllHashes[byte[]]      │          │ getExpectedHash(index)   │      │
│  │ TorrentFileManager (ref)     │          │ isComplete()             │      │
│  └──────────────────────────────┘          │ writePiece() ───delegates────┐  │
│                                            │ markPieceComplete()         │  │
│                                            │ markPieceFailed()           │  │
│                                            └──────────────────────────┘  │  │
│  All public state methods are synchronized                               │  │
└──────────────────────────────────────────────────────────────────────────┘  │
                                    ┌─────────────────────────────────────────┘
                                    ▼

┌──────────────────────────────────────────────────────────────────────────────┐
│                          TorrentFileManager                                   │
│                         (Disk I/O — "The Hands")                              │
│                                                                              │
│  ┌────────────────────────────────────────────────────────────────────┐      │
│  │ List<FileMapping>                                                  │      │
│  │  ┌──────────────────────┬──────────────┬──────────────┐            │      │
│  │  │ File                 │ startOffset  │ length       │            │      │
│  │  ├──────────────────────┼──────────────┼──────────────┤            │      │
│  │  │ Tears/1-intro.mkv   │ 0            │ 314_572_800  │            │      │
│  │  │ Tears/2-main.mp4    │ 314_572_800  │ 209_715_200  │            │      │
│  │  │ Tears/3-credits.srt │ 524_288_000  │ 47_138_507   │            │      │
│  │  └──────────────────────┴──────────────┴──────────────┘            │      │
│  │                                                                    │      │
│  │  writePiece(pieceIndex, pieceData):                                │      │
│  │    1. globalOffset = pieceIndex × pieceLength                      │      │
│  │    2. For each FileMapping that overlaps:                          │      │
│  │       a. Calculate local offset within the file                    │      │
│  │       b. Slice pieceData[] to fit within file boundary             │      │
│  │       c. RandomAccessFile.seek(offset) + .write(slice)             │      │
│  │       d. Advance bufferOffset, repeat for next file                │      │
│  │                                                                    │      │
│  │  initializeFiles(infoDict, downloadDir):                           │      │
│  │    - Parses single-file (length) or multi-file (files[])           │      │
│  │    - Creates directory structure and pre-allocates all files       │      │
│  └────────────────────────────────────────────────────────────────────┘      │
└──────────────────────────────────────────────────────────────────────────────┘
```

---

## 3. Component Responsibilities

### JtorrentApplication
- **Role:** Orchestrator, entry point
- Creates `TorrentFileManager`, `TorrentManager`, parses `.torrent` file
- Runs the main download loop:
  - Verifies pre-existing files on startup (`verifyExistingPieces()`) to **resume interrupted downloads**
  - Submits peer connections to **Java 21 virtual threads** (bounded at **50 active peers**)
  - Maintains **peer cooldown** (60s between reconnect attempts to same peer)
  - **Re-queries tracker** periodically (respects tracker's `interval`)
  - Logs **live EMA download speed (`MB/s`), ASCII progress bar, and ETA every 5 seconds** via SLF4J
  - Sends `completed` event to tracker when done (or `stopped` via JVM shutdown hook on `SIGINT`)

### TrackerService
- **Role:** Peer discovery
- Supports **UDP tracker protocol (BEP-0015)** — two-step handshake (`connect` → `announce`) with exponential-backoff retries and a persistent session `key`
- Supports **HTTP/HTTPS trackers** — standard GET with timeouts, `&key=`, and bencoded response parsing
- Supports **IPv4 (`peers`, BEP-0023)**, **IPv6 (`peers6`, BEP-0007)**, and non-compact dictionary peer lists
- **Fallback loop** — iterates through `announce-list` tiers, skipping unsupported protocols
- Maps string events (`started`, `completed`, `stopped`) to BEP-0015 integer codes

### PeerService
- **Role:** Peer wire protocol, data transfer
- **Handshake** (68 bytes): sends and verifies `pstrlen=19`, `"BitTorrent protocol"`, info hash, peer ID
- **Interested → Unchoke handshake**: waits for BITFIELD/HAVE and UNCHOKE
- **Rarest-first download loop**: claims optimal piece lease from `TorrentManager`, downloads it
- **Sliding window pipelining** (`WINDOW_SIZE=16`, 256 KB in flight): batches concurrent 16KB block requests
- **SHA-1 verification** on every completed piece before writing to disk
- **Safe failure handling**: releases token-scoped piece lease and drops tainted connection on choke or error

### TorrentManager
- **Role:** Decision maker, state tracker
- Tracks **piece completion** (`completedPieces[]`, `completedCount`, exact `completedBytes`)
- Tracks **token-scoped in-progress piece leases** (45s timeout so slow peers cannot stall pieces indefinitely)
- Tracks **piece rarity** across active peers (`rarityMap[]`, decremented on disconnect)
- **Rarest-first** piece selection with uniform reservoir-sampled random tie-breaking
- Validates torrent piece/hash metadata up front and provides **expected SHA-1 hashes**
- Delegates lock-free positional disk writes to `TorrentFileManager`

### TorrentFileManager
- **Role:** Disk I/O
- **Single-file torrent**: writes to one flat file named after `info.name`
- **Multi-file torrent**: creates full directory tree, pre-allocates each file
- **Boundary-crossing writes**: a single piece can span multiple files — `writePiece()` slices the byte array at file boundaries and writes each segment to the correct file
- **Pre-allocation**: each file is created with `RandomAccessFile.setLength()` before any writes

### BencodeParser
- **Role:** Torrent metadata deserialization
- Parses the Bencoding format (strings, integers, lists, dictionaries)
- Captures raw `info` dictionary bytes **before decoding** (needed for SHA-1 infohash)
- Strings returned as `byte[]` to preserve binary data; keys coerced to `String`

---

## 4. Data Flow Walkthrough

```
1. STARTUP
   JtorrentApplication.main()
     → Spring Boot starts, injects TrackerService, PeerService
     → Reads .torrent file as byte[]
     → BencodeParser.parse() → Map<String, Object> torrentData
     → parser.getInfoBytes() → raw byte[] of "info" dictionary
     → SHA-1(raw info bytes) → infoHash (20 bytes)

2. FILE SETUP
   TorrentFileManager.initializeFiles(info, ".")
     → Detects single-file (has "length") or multi-file (has "files")
     → Creates directories, pre-allocates files via RandomAccessFile.setLength()
     → Builds List<FileMapping> with global byte offsets

3. TRACKER QUERY
   TorrentManager created with totalPieces, pieceSize, totalLength, hashes, fileManager
   TrackerService.getPeers(trackers, infoHash, left, "started")
     → Iterates trackers in order
     → Skips unsupported protocols
     → UDP: BEP-0015 connect → announce (returns raw binary peers)
     → HTTP: GET request with URL-encoded params (returns bencoded response)
     → parseCompactPeers() → List<Peer>

4. PEER CONNECTIONS (concurrent)
   For each peer (up to 50 in thread pool):
     PeerService.connectToPeer(peer, infoHash, peerId, torrentManager)
       → TCP socket to peer.ip:peer.port
       → Send 68-byte handshake
       → Read 68-byte handshake response
       → Send Interested (msg ID 2)
       → Wait for Unchoke (msg ID 1) + BITFIELD (msg ID 5) / HAVE (msg ID 4)
       → registerPeerBitfield() → rarityMap updated

5. DOWNLOAD LOOP (per peer)
   while true:
     manager.getOptimalPieceToDownload(peerBitfield)
       → Skips completed + in-progress pieces
       → Finds rarest piece this peer has
       → Marks it in-progress (other peers skip it)

     downloadPiece(index):
       → Send up to 5 block requests at once (sliding window)
       → Loop: receive piece responses → copy to pieceData[] → send more requests
       → SHA-1 hash(pieceData) == expectedHash?
         YES → manager.writePiece(index, pieceData)
                → delegates to TorrentFileManager.writePiece()
                → slices across file boundaries, writes to RandomAccessFile
                → manager.markPieceComplete(index)
         NO  → manager.markPieceFailed(index) → piece released

6. COMPLETION
   All pieces done → executor.shutdown()
     → TrackerService.getPeers(trackers, infoHash, 0, "completed")
```

---

## 5. BitTorrent Protocol Implementation

### Supported BEPs

| BEP | Description | Status |
|-----|-------------|--------|
| BEP-0003 | BitTorrent Protocol (wire) | ✅ Handshake, Interested, Unchoke, Have, Bitfield, Request, Piece, Choke |
| BEP-0007 | IPv6 Tracker Extension (`peers6`) | ✅ 18-byte compact IPv6 peer parsing |
| BEP-0015 | UDP Tracker Protocol | ✅ Connect + announce, exponential backoff retries, session key, event/error codes |
| BEP-0012 | Multi-tracker (announce-list) | ✅ Tiered fallback |
| BEP-0023 | Compact peer lists | ✅ Tracker uses `compact=1` (with dictionary fallback) |

### Wire Protocol Message IDs

| ID | Message | Implemented |
|----|---------|-------------|
| 0  | Choke | ✅ Handled (throws during download) |
| 1  | Unchoke | ✅ Waited for before download |
| 2  | Interested | ✅ Sent after handshake |
| 3  | Not Interested | ❌ Not sent |
| 4  | Have | ✅ Tracked in rarityMap |
| 5  | Bitfield | ✅ Parsed, fed to rarest-first |
| 6  | Request | ✅ Sent with sliding window |
| 7  | Piece | ✅ Received, assembled, verified |
| 8  | Cancel | ❌ Not sent |

### Block Pipelining

```
WINDOW_SIZE = 16 (256 KB in flight)
blockSize = 16384 (16 KB)

Timeline:
PeerService          Peer
    │                  │
    ├─ Request(0) ────▶│
    ├─ Request(1) ────▶│
    ├─ Request(2) ────▶│
    ├─ Request(3) ────▶│
    ├─ Request(4) ────▶│
    │                  │
    │◀─── Piece(0) ───┤
    ├─ Request(5) ────▶│  ← window refilled
    │◀─── Piece(2) ───┤
    ├─ Request(6) ────▶│
    │◀─── Piece(1) ───┤
    ├─ Request(7) ────▶│
    │◀─── Piece(3) ───┤
    ├─ Request(8) ────▶│
    │   ...            │
```

---

## 6. Concurrency Model

```
JtorrentApplication
    │
    ├── VirtualThreads (max 50 active peers) ── PeerService sessions
    │     │                         │
    │     │  synchronized          │  manager.claimOptimalPiece() (45s lease)
    │     │  (TorrentManager)      │  manager.markPieceComplete()
    │     │                         │  manager.markPieceFailed(claim)
    │     │                         │
    │     │  lock-free positional  │  fileManager.writePiece()
    │     │  FileChannel writes    │     (outside the TorrentManager lock)
    │     │                         │
    │     └── Timeouts: 5s         │  connect + read timeouts
    │
    └── Main thread (periodic)
          │  Thread.sleep(5000)    │  Tracker re-query
          │                         │  Progress logging
```

### Thread Safety Mechanisms

| Mechanism | Where | Purpose |
|-----------|-------|---------|
| `synchronized` methods + token leases | `TorrentManager` | Piece state, 45s lease expiry, rarity, completion — prevents slow peers from holding pieces forever |
| Positional `FileChannel` writes | `TorrentFileManager` | Concurrent writes of different pieces, channels kept open for the download |
| Virtual threads (`MAX_ACTIVE_PEERS=50`) | `JtorrentApplication` | Lightweight blocking socket I/O with bounded concurrent peer connections |
| `ConcurrentHashMap.newKeySet()` | `JtorrentApplication` | Peer deduplication — `add()` fails if already connected |
| Connect + read timeouts | `PeerService` | Stops blocking on dead peers after 5s |
| Per-peer `peerCooldown` | `JtorrentApplication` | Prevents reconnect storms to same peer within 60s |

### Known Gaps

- **No endgame mode**: the last pieces are fetched from one peer each; a slow peer delays completion until its read timeout fires.

---

## 7. Project Structure

```
src/main/java/com/jtorrent/bittorrent/
├── JtorrentApplication.java     Entry point, orchestrator, main loop
├── BencodeParser.java           .torrent file decoder
├── model/
│   └── Peer.java                Record(ip, port)
├── service/
│   ├── PeerService.java         Wire protocol, block pipelining, SHA-1
│   ├── TrackerService.java      UDP/HTTP tracker client, compact peer parsing
│   ├── TorrentManager.java      Piece state, rarest-first selection
│   └── TorrentFileManager.java  Disk I/O, single/multi-file, boundary slicing
└── utils/
    ├── DownloadTelemetry.java   EMA throughput, ASCII progress bar, ETA formatter
    └── PeerIdGenerator.java     Generates 20-byte peer ID (-JT0001-XXXXXXXXXXXX)

src/main/resources/
└── application.properties       Spring app name & SLF4J log level

.github/workflows/ci.yml         GitHub Actions Java 21 build & test pipeline
Dockerfile                       Multi-stage non-root Alpine JRE 21 container
pom.xml                          Spring Boot 4.0.5, Java 21
```

---

## 8. How to Run

```bash
# Build and run tests
./mvnw clean package

# Run (output directory is optional, defaults to the current directory)
java -jar target/bittorrent-0.0.1-SNAPSHOT.jar /path/to/file.torrent [output_directory]

# Or via Maven
./mvnw spring-boot:run -Dspring-boot.run.arguments="/path/to/file.torrent"

# Or via Docker (multi-stage non-root image)
docker build -t jtorrent .
docker run --rm \
  -v "$(pwd)/downloads:/downloads" \
  -v "/path/to/file.torrent:/torrents/input.torrent:ro" \
  jtorrent /torrents/input.torrent /downloads
```

Sample CLI telemetry output:
```text
INFO c.j.bittorrent.JtorrentApplication : [######--------------]  30.0% | 163.5 MB / 544.9 MB (654/2180 pcs) | 12.4 MB/s | ETA 31s | 29 peers
INFO c.j.bittorrent.JtorrentApplication : Download complete: Tears of Steel — Transferred 544.9 MB in 44s (avg 12.4 MB/s)
```

---

## 9. Fixed Bugs & Future Work

### Fixed Issues

| # | Area | Fix |
|---|------|-----|
| 1 | **CHOKE infinite loop** | `PeerService` closes or exits cleanly when choked instead of spinning indefinitely |
| 2 | **Block bounds & alignment validation** | Validates `pieceIndex`, 16 KB offset alignment, request window bounds, and exact expected block length |
| 3 | **UDP tracker response buffer** | Enlarged from 4096 to 65507 bytes (max UDP payload), preventing peer list truncation |
| 4 | **Disk I/O syscalls & lock contention** | Persistent `FileChannel`s with concurrent positional writes; `TorrentManager.writePiece()` no longer holds the piece-selection monitor |
| 5 | **Rarity tracking accuracy** | Decrements availability on peer disconnect (`unregisterPeerBitfield`) and prevents duplicate `HAVE`/`BITFIELD` double counting |
| 6 | **Bencode parser hardening** | `long` string lengths, strict malformed-input validation, nesting depth limit, and top-level-only `info` hash capture |
| 7 | **Path traversal protection** | `TorrentFileManager.resolveSafely()` rejects `..`, separators, drive prefixes, and any path escaping the output directory |
| 8 | **Wire protocol framing** | Validates 68-byte handshake (`pstr` + `infoHash`), message length bounds, `BITFIELD` length, and `HAVE` piece bounds; replaces partial `skipBytes` with full-payload reads |
| 9 | **Session `peer_id` & tracker client** | Reuses a single session `peer_id` across all tracker announces and peer handshakes; adds HTTP/connect timeouts, `?`/`&` URL handling, UDP error-action (`3`) handling, and dictionary peer list parsing |
| 10 | **Exact byte progress & CLI** | Tracks exact verified bytes (including shorter final piece), avoids immediate duplicate announce on startup, merges discovered peers, and accepts an optional `[output_directory]` CLI argument |

### Feature Gaps

| Area | Current | Desired |
|------|---------|---------|
| **DHT** | None | BEP-0005 for trackerless peer discovery |
| **PEX** | None | BEP-0011 for peer exchange between peers |
| **Endgame mode** | None — last few pieces rely on 45s lease expiry | Request remaining blocks from multiple peers, send `CANCEL` (msg ID 8) |
| **Tit-for-tat unchoking** | None — download-only client | BEP-0003 choke/unchoke algorithm |
| **Upload / Seeding** | None — only downloads | Serve `REQUEST` messages via `TorrentFileManager.readPiece()`, send `HAVE` |

---

## 10. Lessons Learned

### 1. Single-File → FileMapping Refactor

The original implementation wrote all pieces into a single `RandomAccessFile` at a byte offset (`pieceIndex × pieceSize`). This worked for single-file torrents but failed with a `NullPointerException` on multi-file torrents (e.g., Internet Archive books with hundreds of page images).

**Refactor:** Extracted `TorrentFileManager` with a `List<FileMapping>` that tracks each file's global byte offset. The `writePiece()` method slices the piece byte array at file boundaries, writing each segment to the correct file. This decoupled disk I/O from piece management — `PeerService` and `TorrentManager` never changed.

**Key insight:** A piece can span multiple files. The slice logic (`Math.max/min` to find the overlap, `System.arraycopy` with offset tracking) handles any combination of piece sizes and file boundaries.

### 2. Separating "Brain" from "Hands"

`TorrentManager` originally handled piece state, rarity, AND disk I/O. By moving I/O to `TorrentFileManager`, each class has a single responsibility:

- **TorrentManager** — decisions (which piece to download next, tracking completion)
- **TorrentFileManager** — execution (pre-allocating disks, writing bytes)

This made testing easier (mock the file manager) and prevented a God Object.

### 3. Synchronization Strategy

Piece selection and completion state in `TorrentManager` are `synchronized`, while `TorrentManager.writePiece()` is intentionally lock-free and delegates to `TorrentFileManager`'s positional `FileChannel` writes so disk I/O never stalls other peer threads.
