# Architectural Redesign — Modular Kotlin, Rust Engine, SQLite

**Status:** proposal for review — no code changes in this document  
**Date:** 2026-12-12  
**Baseline:** branch `0.5.0` @ `d60801e` (post `5c6e4c0`)  
**Scope:** assessment + target architecture + staged plan (deliverables 1–10)

---

## 0. Executive summary

Slotify today is a working Kotlin/Compose Multiplatform app (Android + Desktop JVM) with a **single process-lifetime `AppState` of 6,742 lines** that owns navigation, playlists, library, matching, playback queue, loudness, metadata curation, imports, and settings. Persistence is **~14 operational JSON files + 32 metadata shards** with uneven locking and silent-empty defaults on corruption. Subsystems underneath (AudioPlayer, metadata providers, scanners) are mostly well bounded.

**Target:**

| Layer | Owns |
|-------|------|
| Kotlin/Compose UI | screens, screen-local state, platform integration |
| App coordinator | wiring + cross-module orchestration only (≪ 3,500 LOC; aim &lt; 800) |
| Kotlin subsystem modules | services that are not performance-critical |
| Rust engine (`slotify-engine`) | SQLite access, migrations, queries/FTS, selected hot paths |
| SQLite | **exclusive operational store** |
| Sidecar service | human-readable FS recovery copies + outbox/retry |
| Filesystem | audio, artwork bytes, downloads, sidecars |

**Non-goals:** MVI rewrite, DI framework, navigation library, new KMP targets, porting playback or the Compose UI to Rust, eliminating JSON sidecars.

**Sequencing principle:** modularize first (behavior-preserving), then introduce SQLite behind repository interfaces, then cut over exclusively, then add sidecar outbox/recovery, then — only where measured — move hot paths into Rust.

---

## 1. Map of the current application architecture

### 1.1 Build & targets

```
slotify/
├── androidApp/          # thin AGP application shell → :composeApp
├── composeApp/          # KMP library: android + jvm("desktop")
│   └── src/
│       ├── commonMain/  # ~29k LOC — shared logic + UI (JVM APIs used freely)
│       ├── androidMain/ # ~3k LOC — MediaPlayer, MediaStore, SAF, Chaquopy yt-dlp
│       ├── desktopMain/ # ~2k LOC — vlcj, system yt-dlp, MPRIS, XDG paths
│       ├── commonTest/  # ~5.7k LOC — pure-function tests (green)
│       └── desktopTest/
├── gradle/libs.versions.toml
└── VERSION / HANDOFF.md / specs/ / reports/
```

- Kotlin 2.4.21, CMP 1.12.2, AGP 9.4.1, Ktor 3.6.0, kotlinx-serialization.
- **Both targets are JVM.** `commonMain` uses `java.io`, `org.json`, jaudiotagger (~124 `java.*` refs). `expect/actual` (~30 decls) covers *behavioral* divergence only.
- No DI, no navigation library, no ViewModel/MVI. One `AppState` per process.

### 1.2 Runtime object graph

```
MainActivity / Main.kt
    └── AppState (singleton, scope = SupervisorJob + Dispatchers.Default)
            ├── AppRepository          → JSON files (settings/playlists/library/…)
            ├── MetadataStore          → metadata/00..31.json
            ├── LoudnessStore, FingerprintsStore, WaveformStore, BrowseArtStore, AlbumMetaStore
            ├── MusicMetaService → MetadataManager → 10 providers (HttpURLConnection)
            ├── AudioPlayer (expect)   → AndroidAudioPlayer | VlcAudioPlayer
            ├── YoutubeSource (expect) → Chaquopy | ProcessBuilder yt-dlp
            ├── SystemMediaControls    → MediaSession | MPRIS
            ├── Coordinators (façades): SpotifyFetch, YoutubeFetch, AlbumMeta, BrowseArt, MetaplaylistManager
            └── 36+ MutableStateFlow, plain `var` queue/playLog, ~160 public methods
                    ▲
                    │ parameter passing (no CompositionLocal)
        UI screens (Library 58 members, PlaylistDetail 36, Settings 29, …)
```

### 1.3 Data flow (today)

```
[UI] ──method call──► AppState ──sync/async──► AppRepository / *Store ──► *.json
  ▲                       │
  └── StateFlow collect ──┘
AppState ──► MusicMetaService ──► providers (org.json + HttpURLConnection)
AppState ──► sidecar put/read (slotify-metadata.json beside music dirs)
```

### 1.4 Persistence inventory (operational vs recovery vs filesystem)

| Artifact | Path | Role today |
|----------|------|------------|
| `settings.json` | app-private | operational |
| `playlists.json` | app-private (+ mirror to Music root) | operational / portable export |
| `library.json` | app-private | operational |
| `manual_links.json` | app-private (+ mirror) | operational / portable export |
| `playback.json`, `metaplaylists.json`, `quarantine.json`, `album_meta.json` | app-private | operational |
| `fingerprints.json`, `loudness.json`, `waveform.json`, `artists.json`, `albums.json` | app-private | operational |
| `metadata/00..31.json` | app-private shards | operational |
| `slotify-metadata.json` | **beside music directories** | **recovery / portable sidecar** |
| `<file>.cover.jpg`, artwork bytes | beside audio / sidecar base64 | filesystem cache |
| Playlist zip exports | user-chosen | backup artifact |

### 1.5 Subsystem quality (from assessment)

| Subsystem | Verdict |
|-----------|---------|
| `AudioPlayer` + platform impls | **Sound** — keep boundary |
| Metadata providers + rate limits | **Sound pattern**, dual HTTP/JSON stacks, manager churn |
| Library scanner expect/actual | **Sound**, platform divergence documented |
| Coordinators with `Host` | **Right direction, façade-only** — mutation stays in AppState |
| Persistence | **Weak** — silent empty defaults, unlocked stores, fixed `.tmp` name |
| Playback queue | **Racy** — plain `var`s across Default-dispatcher coroutines |
| Tests | Green on pure leaves; **zero tests construct AppState** |

---

## 2. Analysis of `AppState.kt` and its responsibilities

### 2.1 Scale

| Metric | Value |
|--------|------:|
| Lines | 6,742 |
| Public methods | ~160 |
| Private methods | ~91 |
| `MutableStateFlow` / `MutableSharedFlow` | 36+ / 2 |
| Plain `private var` state fields | ~31 (incl. queue) |
| Distinct `state.*` members referenced from UI | 184 |
| `repository.save*` call sites | ~69 |
| `Dispatchers.*` usages | ~108 |

### 2.2 Responsibility inventory (section map → target module)

| AppState section (approx. lines) | Responsibility | Target owner |
|----------------------------------|----------------|--------------|
| Flows / stores wiring (233–442) | composition root | `AppCoordinator` |
| Album meta façade (443–1417) | album credits/notes fetch | `metadata` / `AlbumMetaService` |
| Browse art (1418–2095) | artist photo/bio, album art | `metadata` / `BrowseArtService` |
| Playback queue (2096–2154) + Playback (5253–6490) | queue, modes, radio, advance, watchdog | `playback` / `PlaybackController` |
| Metaplay (2155–2614, 4529–4821) | metaplaylists | `playlist` / `MetaplayService` |
| Navigation (2615–2657) | tabs/detail IDs | `AppCoordinator` (or tiny `NavState`) |
| Settings (2658–2669) | settings RMW | `settings` / `SettingsRepository` |
| YouTube cookies (2670–2777) | cookies import | `discovery` / `YoutubeService` |
| Spotify fetch façade (2778–2815, 3062–3628) | public search/import | `discovery` / `SpotifyImportService` |
| Library (2816–3002) | scan, index, quarantine, moves | `library` / `LibraryService` |
| YouTube fetch (3003–3061) | batch/download | `discovery` / `YoutubeFetchCoordinator` |
| Matching (3629–3923) | match/rematch/pins | `library` / `MatchService` (uses `Matcher`) |
| Fix song names (3924–4528) | rename wizard | `library` / `RenameService` |
| Manual links (4822–5252) | pins | `playlist` / `PlaylistRepository` |
| Volume / loudness apply (6491–6728) | dynamics wiring | `playback` + `analysis` |
| Teardown (6729+) | release | `AppCoordinator` |
| Artwork embed/reject/lock (many scattered) | curation writes | `metadata` / `TrackMetadataService` |

### 2.3 God-object symptoms (must not reproduce)

1. **State ownership + side effects + orchestration in one type** — UI calls 184 members.
2. **Coordinators that re-enter** via `Host` lambdas mutating `_library` / `_playlists`.
3. **Persistence sprinkled at call sites** (~69 saves; some sync on caller/Main).
4. **Racy non-flow mutable state** (`queue`, `playLog`) beside flows.
5. **Untested surface** — extraction without moving ownership just renames the problem.

### 2.4 Size thresholds (from brief)

| File / type | Limit |
|-------------|-------|
| `AppCoordinator` (successor of AppState) | **hard warning ≥ 3,500 LOC; target &lt; 800** |
| Any other Kotlin source file | soft cap **~800 LOC** (UI screens may exceed slightly; no new business-logic monsters) |
| Rust module | no single crate/module becomes a second god object |

---

## 3. Proposed modular package and directory structure

### 3.1 Gradle / repo layout

```
slotify/
├── androidApp/                    # unchanged thin shell (AGP application)
├── composeApp/                    # Kotlin UI + subsystems (KMP)
├── engine/                        # Rust workspace (new)
│   ├── Cargo.toml                 # workspace
│   ├── slotify-db/                # schema, migrations, repositories (rusqlite)
│   ├── slotify-query/             # FTS, search, playlist ops over db
│   ├── slotify-scan/              # (stage 6+) walk + fingerprint hash
│   ├── slotify-analysis/          # (stage 6+) LUFS/RMS/peak if moved
│   └── slotify-ffi/               # UniFFI crate — only public C/Kotlin surface
├── gradle/libs.versions.toml
├── scripts/                       # benchmarks, migration dry-run
├── specs/                         # this document + follow-ups
└── docs/
```

**Why a separate `engine/` tree:** gobley expects a Rust project wired from Gradle; keeping it out of `composeApp/src` avoids cluttering KMP source sets and allows `cargo test` independent of Android.

### 3.2 Kotlin packages (`composeApp/src/commonMain/kotlin/com/slotify/app/`)

```
com.slotify.app
├── App.kt                         # entry Composable only
├── coordinator/
│   ├── AppCoordinator.kt          # construction, wiring, bootstrap, release, nav state
│   └── AppGraph.kt                # explicit object graph (manual DI)
├── db/                            # Kotlin-facing repository INTERFACES only
│   ├── Database.kt                # open/migrate/version
│   ├── SettingsRepository.kt
│   ├── LibraryRepository.kt
│   ├── PlaylistRepository.kt
│   ├── MetadataRepository.kt
│   ├── AnalysisRepository.kt      # loudness + waveform + fingerprints
│   ├── DiscoveryRepository.kt     # browse art, album meta, quarantine
│   └── …                          # thin; impls delegate to engine
├── engine/                        # UniFFI wrappers + error mapping (no business rules)
│   ├── Engine.kt
│   └── EngineErrors.kt
├── library/                       # scan orchestration, matching, rename (Kotlin)
├── playlist/                      # metaplay, playlist domain logic
├── metadata/                      # providers, MusicMetaService, curation rules
├── discovery/                     # Spotify public fetch, YouTube fetch
├── playback/                      # PlaybackController + AudioPlayer expect (unchanged player impls)
├── analysis/                      # loudness/waveform analysis orchestration (EbuR128 stays Kotlin initially)
├── settings/                      # AppSettings model + typed accessors
├── search/                        # UI-facing search/filter use-cases (calls db/query)
├── sidecar/                       # SidecarService, SidecarOutboxDrain, RecoveryScanner
├── platform/                      # expect/actual (files, pickers, clipboard, cookies)
├── net/                           # ktor factory (metadata stack may stay on MetadataHttp)
├── model/                         # pure data types shared across modules
└── ui/                            # Compose screens — depends on coordinator + repo interfaces
```

### 3.3 Dependency rules (enforced by package visibility + review)

```
ui ──► coordinator ──► {library, playlist, metadata, discovery, playback, analysis, settings, search, sidecar}
                └──► db (interfaces)
                └──► engine (wrappers)

playback ──► db, analysis (read), platform player
metadata ──► db, net, platform
sidecar  ──► db (outbox), platform FS
library  ──► db, metadata (curation hooks), playback (optional play request)

FORBIDDEN:
  ui ──► db / engine / AppFiles operational JSON
  metadata ──► ui
  any module ──► another module’s internals (only public interfaces)
  sidecar read path used for normal queries (write-through + recovery only)
```

### 3.4 `AppCoordinator` sketch (what replaces the god object)

```kotlin
class AppCoordinator(
    val graph: AppGraph,           // repositories + services
    val nav: NavState,             // tab + detail ids (UiState today)
) {
    val settings: StateFlow<AppSettings>
    val boot: StateFlow<BootState> // storesReady, migration status, splash
    fun selectTab(...); fun openPlaylist(...); fun closeDetail(...)
    fun showMessage(...)
    fun release()
    // NO scan loops, NO metadata rules, NO queue mutation, NO save* calls
}
```

Screens receive **narrow facades** or the specific service they need (`PlaybackController`, `LibraryService`, …), not a 160-method blob. Transitional: a single `AppState` façade may delegate for one stage, then be deleted.

---

## 4. Proposed Kotlin / Rust responsibility boundary

### 4.1 Decision matrix

| Concern | Owner | Rationale |
|---------|-------|-----------|
| Compose UI, navigation, snackbar | **Kotlin** | already works; not a Rust win |
| Playback (VLC / MediaPlayer), MediaSession, MPRIS | **Kotlin** | keep working playback (brief) |
| Spotify/YouTube network, yt-dlp, cookies | **Kotlin** | process/Python/OS integration |
| Metadata HTTP providers, normalization rules | **Kotlin** | latency-bound, rule-heavy, already tested |
| SQLite schema, migrations, transactions | **Rust** | brief; single writer; durability |
| CRUD + indexed queries + FTS | **Rust** | exclusive operational source |
| Playlist match *scoring* (pure) | **Kotlin first**; optional Rust later | Matcher is tested; move only if profiled |
| Library directory walk + SHA-256 fingerprint | **Candidate Rust (stage 6)** | I/O + hashing loop; measure first |
| LUFS/RMS/peak (EbuR128) | **Kotlin first**; candidate Rust (stage 6) | pure compute; measure first |
| Sidecar outbox row writes | **Rust** (same txn as data) | atomicity with DB |
| Sidecar FS write + retry drain | **Kotlin** (or Rust worker) | FS permissions, SAF, UI status |
| Recovery rebuild from sidecars | **Rust scan + Kotlin orchestration** | bulk import in one place |
| JSON *export* mirrors (Music root portable files) | **Kotlin** reads DB → writes export | not operational reads |

### 4.2 FFI surface (UniFFI) — keep small and stable

Expose **repositories, not internals**:

```
slotify-ffi (illustrative)
  open_database(path: String, schema_version: Int) -> EngineHandle
  // settings
  get_settings() / put_settings(json: String)
  // library
  list_tracks(limit, offset, sort) / upsert_tracks(json) / get_track(id)
  // playlists
  list_playlists() / get_playlist(id) / replace_playlist_tracks(...)
  // metadata
  get_metadata(track_key) / put_metadata(json) / search_metadata_fts(q, limit)
  // analysis
  get_loudness(track_key) / put_loudness(...)
  // outbox
  enqueue_sidecar_write(...) / claim_outbox_batch(n) / complete_outbox(id, ok)
  // maintenance
  import_from_json_snapshot(path) / verify_counts() / rebuild_from_sidecars(root)
```

Rules:
- Cross boundary with **JSON strings or UniFFI records** — no leaked Rust types beyond handle.
- All FFI calls are **synchronous inside Rust with WAL**; Kotlin wraps in `Dispatchers.IO`.
- Kotlin never opens a second SQLite connection for operational data.
- Every FFI API has a Kotlin interface twin (`LibraryRepository`) so UI/services stay testable with fakes.

### 4.3 Why Rust here (and what we refuse)

**Adopt Rust for:** durable operational storage, query performance, FTS, transactional outbox, bulk import/recovery, optional scan/hash hot paths.

**Refuse Rust for:** UI, playback engines, provider HTTP, yt-dlp glue, anything without a before/after benchmark.

**No Rust god module:** workspace crates split by domain (`db`, `query`, `scan`, `analysis`, `ffi`); `ffi` contains no business logic.

### 4.4 Tooling (verified)

| Tool | Status |
|------|--------|
| **UniFFI** | Standard Mozilla FFI bindings; appropriate for repository-style API |
| **Gobley** | Real: [github.com/gobley/gobley](https://github.com/gobley/gobley) — “Embed Rust into your Kotlin Multiplatform project”, ~449★, MPL-2.0, Gradle plugin; **88 open issues** (activity risk) |
| **rustine** | Hard fork of Gobley (lidory-dev, 2026-10) — fallback if Gobley stalls |
| **rusqlite** | Mature; bundles SQLite; `bundled` feature avoids system lib variance |
| Android ABIs | Current `arm64-v8a`, `x86_64` only — sufficient; matches yt-dlp/ffmpeg-kit |
| Desktop | `x86_64-unknown-linux-gnu` (primary); extend later if needed |

**Mitigation for Gobley maturity:** pin exact plugin version; wrap all generated bindings in `engine/Engine.kt`; swapping to rustine or raw JNI must not touch `db/` interfaces.

---

## 5. SQLite schema and JSON migration strategy

### 5.1 Design principles

1. **One operational DB file:** `app-private/slotify.db` (+ `-wal`, `-shm`).
2. **WAL mode**, `foreign_keys=ON`, `synchronous=NORMAL` (FULL on checkpoint critical sections if needed).
3. **Single writer connection** in Rust (pool: 1 writer + N readers if required).
4. **Schema version** in `PRAGMA user_version` + `schema_migrations` table.
5. Prefer **normalized tables** for library/playlists/tracks; **JSON columns** only for opaque blobs (settings snapshot optional, export payloads).
6. **FTS5** virtual table for search (title/artist/album/lyrics).
7. Never read operational JSON from Kotlin at runtime after cutover.

### 5.2 Core schema (v1)

```sql
-- migrations bookkeeping
CREATE TABLE schema_migrations (
  version    INTEGER PRIMARY KEY,
  applied_at INTEGER NOT NULL,
  name       TEXT NOT NULL
);

-- single-row or key-value settings (typed columns preferred for hot fields)
CREATE TABLE settings (
  id                     INTEGER PRIMARY KEY CHECK (id = 1),
  library_roots_json     TEXT NOT NULL DEFAULT '[]',
  spotify_client_id      TEXT NOT NULL DEFAULT '',
  match_threshold        REAL NOT NULL DEFAULT 0.75,
  youtube_batch_min_score REAL NOT NULL DEFAULT 0.85,
  volume                 REAL NOT NULL DEFAULT 1.0,
  disclaimer_accepted    INTEGER NOT NULL DEFAULT 0,
  last_added_playlist_id TEXT,
  loudness_balance       INTEGER NOT NULL DEFAULT 0,
  loudness_max_boost_db  REAL NOT NULL DEFAULT 12,
  loudness_default_threshold_db REAL NOT NULL DEFAULT 0,
  show_loudness_chips    INTEGER NOT NULL DEFAULT 1,
  playlist_export_dir    TEXT NOT NULL DEFAULT '',
  discogs_token          TEXT NOT NULL DEFAULT '',
  lastfm_api_key         TEXT NOT NULL DEFAULT '',
  thaimus_api_key        TEXT NOT NULL DEFAULT '',
  metadata_sources_json  TEXT NOT NULL DEFAULT '[]',
  download_folder        TEXT NOT NULL DEFAULT '',
  radio_played_reset_day_key INTEGER NOT NULL DEFAULT 0,
  mpris_enabled          INTEGER NOT NULL DEFAULT 0,
  updated_at             INTEGER NOT NULL
);

-- library index (LocalTrack)
CREATE TABLE local_tracks (
  id              INTEGER PRIMARY KEY,
  file_path       TEXT NOT NULL UNIQUE,
  display_path    TEXT,
  title           TEXT,
  artist          TEXT,
  album           TEXT,
  duration_ms     INTEGER,
  track_number    INTEGER,
  isrc            TEXT,
  file_format     TEXT,
  file_size_bytes INTEGER,
  mark            TEXT,                -- SKIP | DELETE | NULL
  scanned_at      INTEGER
);
CREATE INDEX idx_local_tracks_artist ON local_tracks(artist);
CREATE INDEX idx_local_tracks_album  ON local_tracks(album);
CREATE INDEX idx_local_tracks_title  ON local_tracks(title);

-- remote playlist header (RemotePlaylist)
CREATE TABLE playlists (
  id                TEXT PRIMARY KEY,
  name              TEXT NOT NULL,
  description       TEXT,
  owner_name        TEXT,
  cover_url         TEXT,
  track_count       INTEGER NOT NULL DEFAULT 0,
  snapshot_id       TEXT,
  imported_at       INTEGER NOT NULL DEFAULT 0,
  source            TEXT NOT NULL,      -- OAUTH | COOKIE | JSON
  marked_for_delete INTEGER NOT NULL DEFAULT 0,
  trashed           INTEGER NOT NULL DEFAULT 0
);

-- playlist rows (ResolvedPlaylistTrack + embedded RemoteTrack)
CREATE TABLE playlist_tracks (
  playlist_id   TEXT NOT NULL REFERENCES playlists(id) ON DELETE CASCADE,
  position      INTEGER NOT NULL,
  remote_id     TEXT,
  remote_uri    TEXT,
  remote_name   TEXT NOT NULL,
  remote_artists_json TEXT NOT NULL,    -- [{id,name}]
  remote_album  TEXT,
  remote_duration_ms INTEGER,
  remote_isrc   TEXT,
  remote_track_number INTEGER,
  remote_disc_number  INTEGER,
  remote_explicit INTEGER NOT NULL DEFAULT 0,
  match_local_id INTEGER REFERENCES local_tracks(id),
  match_confidence REAL,
  match_is_manual  INTEGER NOT NULL DEFAULT 0,
  mark          TEXT,
  fingerprint_size_bytes INTEGER,
  fingerprint_head TEXT,
  fingerprint_tail TEXT,
  PRIMARY KEY (playlist_id, position)
);
CREATE INDEX idx_playlist_tracks_match ON playlist_tracks(match_local_id);

CREATE TABLE playlist_held_keys (
  playlist_id TEXT NOT NULL REFERENCES playlists(id) ON DELETE CASCADE,
  track_key   TEXT NOT NULL,
  PRIMARY KEY (playlist_id, track_key)
);

-- manual pins
CREATE TABLE manual_links (
  playlist_id TEXT NOT NULL,
  track_key   TEXT NOT NULL,
  file_path   TEXT NOT NULL,
  updated_at  INTEGER NOT NULL,
  PRIMARY KEY (playlist_id, track_key)
);

-- track metadata (TrackMetadata from shards) — track_key is Matcher.trackKey
CREATE TABLE track_metadata (
  track_key            TEXT PRIMARY KEY,
  isrc                 TEXT NOT NULL DEFAULT '',
  title                TEXT NOT NULL DEFAULT '',
  artist               TEXT NOT NULL DEFAULT '',
  artists_json         TEXT NOT NULL DEFAULT '[]',
  multi_artist         INTEGER NOT NULL DEFAULT 0,
  album                TEXT NOT NULL DEFAULT '',
  artwork_url          TEXT,
  artwork_provider     TEXT,
  album_rejected       INTEGER NOT NULL DEFAULT 0,
  album_rejected_name  TEXT,
  album_locked         INTEGER NOT NULL DEFAULT 0,
  artwork_rejected     INTEGER NOT NULL DEFAULT 0,
  lyrics               TEXT,
  genres_json          TEXT NOT NULL DEFAULT '[]',
  year                 INTEGER,
  is_thai              INTEGER NOT NULL DEFAULT 0,
  thai_source_url      TEXT,
  fetched_at           INTEGER NOT NULL DEFAULT 0
);
-- FTS5 external-content or contentless index
CREATE VIRTUAL TABLE track_metadata_fts USING fts5(
  title, artist, album, lyrics,
  content='track_metadata', content_rowid='rowid'
);
-- keep FTS in sync via triggers or explicit Rust hooks

CREATE TABLE fingerprints (
  file_path   TEXT PRIMARY KEY,
  size_bytes  INTEGER NOT NULL,
  head_hash   TEXT NOT NULL,
  tail_hash   TEXT NOT NULL,
  tags_json   TEXT NOT NULL DEFAULT '{}',   -- TrackTags
  updated_at  INTEGER NOT NULL
);

CREATE TABLE loudness (
  file_path     TEXT PRIMARY KEY,
  lufs          REAL,
  peak_db       REAL,
  sample_rate   INTEGER,
  mode          TEXT,                       -- correction metadata as today
  custom_boost  REAL,
  threshold_db  REAL,
  analyzed_at   INTEGER NOT NULL
);

CREATE TABLE waveforms (
  file_path   TEXT PRIMARY KEY,
  peaks_json  TEXT NOT NULL,                -- or BLOB
  duration_ms INTEGER,
  analyzed_at INTEGER NOT NULL
);

CREATE TABLE browse_artists (           -- artists.json
  name            TEXT PRIMARY KEY,
  photo_url       TEXT,
  bio             TEXT,
  bio_source      TEXT,
  bio_tried_json  TEXT NOT NULL DEFAULT '[]',
  not_found       INTEGER NOT NULL DEFAULT 0,
  updated_at      INTEGER NOT NULL
);

CREATE TABLE browse_albums (            -- albums.json
  artist     TEXT NOT NULL,
  album      TEXT NOT NULL,
  art_url    TEXT,
  not_found  INTEGER NOT NULL DEFAULT 0,
  updated_at INTEGER NOT NULL,
  PRIMARY KEY (artist, album)
);

CREATE TABLE album_meta (               -- album_meta.json
  key TEXT PRIMARY KEY,                  -- artist|album
  payload_json TEXT NOT NULL,            -- full AlbumMeta document
  fetched_at INTEGER NOT NULL
);

CREATE TABLE metaplaylists (
  id TEXT PRIMARY KEY,
  payload_json TEXT NOT NULL,            -- Metaplaylist (or split later)
  created_at INTEGER NOT NULL,
  last_added_at INTEGER NOT NULL
);

CREATE TABLE quarantine (
  file_path TEXT PRIMARY KEY,
  reason    TEXT,
  at        INTEGER NOT NULL
);

CREATE TABLE playback_state (           -- PlaybackStore
  id INTEGER PRIMARY KEY CHECK (id = 1),
  active_playlist_id TEXT,
  shuffle INTEGER NOT NULL DEFAULT 0,
  mode TEXT NOT NULL DEFAULT '',
  by_playlist_json TEXT NOT NULL DEFAULT '{}',
  updated_at INTEGER NOT NULL
);

-- transactional sidecar outbox (§6)
CREATE TABLE sidecar_outbox (
  id           INTEGER PRIMARY KEY AUTOINCREMENT,
  kind         TEXT NOT NULL,            -- directory_sidecar | portable_export
  dir_path     TEXT NOT NULL,
  file_name    TEXT NOT NULL,            -- slotify-metadata.json
  payload_json TEXT NOT NULL,            -- full next document OR patch
  content_hash TEXT NOT NULL,            -- skip no-op writes
  attempts     INTEGER NOT NULL DEFAULT 0,
  next_retry_at INTEGER NOT NULL DEFAULT 0,
  last_error   TEXT,
  created_at   INTEGER NOT NULL,
  updated_at   INTEGER NOT NULL
);
CREATE INDEX idx_outbox_due ON sidecar_outbox(next_retry_at);

-- optional: scan sessions for progress UI
CREATE TABLE scan_runs (
  id INTEGER PRIMARY KEY,
  started_at INTEGER, finished_at INTEGER,
  files_seen INTEGER, files_added INTEGER, status TEXT
);
```

### 5.3 JSON → SQLite migration

**Trigger:** first launch after Stage 3 binary (or Settings → “Import legacy JSON”).

```
1. Detect legacy markers: settings.json exists AND user_version == 0
2. Create new DB at slotify.db.new (do not touch JSON yet)
3. Import in one writer txn (or chunked txns of N=1000):
   settings.json              → settings
   library.json               → local_tracks   (distinctBy path, same as today)
   playlists.json             → playlists + playlist_tracks + playlist_held_keys
   manual_links.json          → manual_links
   metadata/*.json (32)       → track_metadata (+ FTS rebuild)
   fingerprints.json          → fingerprints
   loudness.json              → loudness
   waveform.json              → waveforms
   artists.json / albums.json → browse_* 
   album_meta.json            → album_meta
   metaplaylists.json         → metaplaylists
   quarantine.json            → quarantine
   playback.json              → playback_state
4. verify_counts() — compare row counts vs JSON; write migration_report.json
5. Atomic rename: slotify.db.new → slotify.db; set user_version
6. Move legacy JSON to legacy_json/ (read-only archive, not deleted)
7. Kotlin: after cutover flag, operational reads ONLY via repositories
```

**Rules:**
- Dry-run mode in `scripts/` + desktop CLI: import into temp DB, print diffs, exit non-zero on mismatch.
- Preserve **trackKey** strings byte-for-byte (Matcher compatibility).
- Sidecars (`slotify-metadata.json`) are **not** migrated into being operational — optional *merge* pass uses existing `mergeSidecarSongInto` rules to fill blanks once.
- Portable Music-root `playlists.json` mirrors become **export-only** artifacts generated from SQLite (not read as source except explicit “Import from Music folder” UX which runs a normal import).

### 5.4 What stays off SQLite

| Data | Where |
|------|-------|
| Audio files | filesystem |
| Artwork image bytes | `.cover.jpg` / sidecar base64 / HTTP cache |
| Sidecar `slotify-metadata.json` | filesystem (recovery) |
| Download staging | filesystem |
| Playlist zip backups | user files |
| Legacy JSON archive | `legacy_json/` after migration |

---

## 6. Sidecar synchronisation and recovery design

### 6.1 Roles

```
                    ┌─────────────────────────┐
   domain write ──► │ SQLite txn              │
                    │  + upsert row(s)        │
                    │  + enqueue sidecar_outbox│  (same txn)
                    └───────────┬─────────────┘
                                │ commit
                    ┌───────────▼─────────────┐
                    │ SidecarOutboxDrain      │  (Kotlin worker, IO)
                    │  claim due rows         │
                    │  skip if hash unchanged │
                    │  atomic tmp+rename write│
                    │  mark done / retry      │
                    └───────────┬─────────────┘
                                ▼
                    filesystem: <dir>/slotify-metadata.json
```

### 6.2 SidecarService (Kotlin package `sidecar`)

| API | Behavior |
|-----|----------|
| `onMetadataChanged(trackKey, path)` | compute target dir from **actual** file path (parent of audio file); project `TrackMetadata` → `SidecarSong` via existing `trackMetadataToSidecarSong`; upsert outbox row |
| `drainOnce()` / periodic | claim due rows; read current FS doc; merge with existing rules; skip if serialized payload hash equals `content_hash` and FS mtime/hash matches; else write |
| `recoverScan(root)` | walk dirs; validate `slotify-metadata.json`; produce `RecoveryReport` |
| `applyRecovered(...)` | merge into SQLite using **existing** user-flag precedence (`mergeSidecarSongInto` / `reconcileTrackAndSidecar`) |

**Location rules (no new hierarchy):**
- Sidecar path = `dirname(track.file_path) + "/slotify-metadata.json"` — same as today.
- Albums/artists without a dedicated folder do **not** get invented directories; multi-song directories share one sidecar document keyed by filename (existing model).
- Artwork bytes remain in sidecar `artworkJpegBase64` or `.cover.jpg` as today.

**Write safety:**
- Unique temp name (`slotify-metadata.json.<pid>.<nanos>.tmp`) + `rename` (fixes current fixed-tmp race).
- `mkdirs` with permission error → outbox `last_error`, exponential backoff (`next_retry_at`).
- Max attempts then park as `dead` with UI badge in Settings (“N sidecar writes failed”).

**No-op avoidance:** `content_hash` = hash of canonical JSON payload; skip write when hash matches last successful write for that path.

### 6.3 Consistency

| Scenario | Handling |
|----------|----------|
| Crash after DB commit, before FS write | outbox row remains → drain on next launch |
| Crash mid-FS write | tmp file leftover (ignored); target intact or replaced by rename |
| FS write succeeds, drain crash before complete | re-write same payload (idempotent) |
| Concurrent domain writes | single writer DB serializes outbox enqueues |
| User edits sidecar by hand | next drain uses last-writer rules; optional “sidecar newer” merge on next recovery scan only — normal op does not re-read sidecar for queries |

**Invariant:** normal application reads **never** open sidecar JSON. Sidecars are write-through recovery + explicit import/recovery tools.

### 6.4 Recovery from damaged SQLite

```
1. Detect: open fails / PRAGMA integrity_check fails / user requests rebuild
2. Rename corrupt DB → slotify.db.corrupt-<ts> (keep!)
3. Create fresh DB (schema migrations)
4. RecoveryScanner walks configured library roots:
   - discover slotify-metadata.json
   - parse + validate formatVersion
   - map filename → path under dir → candidate trackKey strategies:
        a) fingerprint rebind if audio present (existing fingerprint path)
        b) canonical path key
        c) title|artist match after scan of audio tags
5. Merge sidecars → track_metadata (user flags OR, fill-blank rules)
6. Optional: re-scan audio → local_tracks
7. Re-import legacy_json/ if still present (higher fidelity for playlists)
8. Report: recovered / conflicts / missing audio / invalid JSON / skipped
```

### 6.5 Recoverability matrix (document for operators)

| Information | In sidecar? | Recovery source |
|-------------|:-----------:|-----------------|
| title, artist, artists, album, isrc, genres, lyrics | **yes** | sidecar |
| artwork URL + jpeg bytes (sidecar songs) | **yes** | sidecar / `.cover.jpg` |
| albumLocked / reject / isThai flags (fmt ≥ 2) | **yes** | sidecar |
| year, thaiSourceUrl | **yes** | sidecar |
| trackKey | **derived** | fingerprint / path / tags |
| playlist membership, order, marks | **no** | `legacy_json/`, zip backups, re-import Spotify |
| manual pins | **no** | `legacy_json/manual_links.json`, zip |
| fingerprints / loudness / waveform | **no** | recompute from audio |
| settings (tokens, roots) | **no** | user re-enter; **separate backup** |
| quarantine, playback resume | **no** | disposable / rebuild |
| Browse art bios (artists.json) | **partial** | re-fetch providers |
| Album credits (album_meta) | **no** | re-fetch |

**Explicit backup recommendation:** Settings → encrypted/export zip already covers playlists+metadata; extend to include `settings.json` **secrets warning** (tokens) as optional export.

---

## 7. Required dependencies and build-system changes

### 7.1 New dependencies

| Component | Add | Notes |
|-----------|-----|-------|
| Rust toolchain | `rustup`, targets `aarch64-linux-android`, `x86_64-linux-android`, `x86_64-unknown-linux-gnu` | CI/dev docs |
| `rusqlite` | `features = ["bundled"]` | no system SQLite |
| `uniffi` | matching Kotlin generator version | via gobley or CLI |
| Gobley Gradle plugin | pinned version in `libs.versions.toml` | or rustine fallback |
| Kotlin `engine` bindings | generated sources under `composeApp` or included build | not hand-edited |

**Remove after cutover (operational path):** none immediately; later drop ad-hoc JSON store classes (`MetadataStore` shards, `AppRepository` operational methods) once unused.

**Keep:** ktor, jaudiotagger, vlcj, Chaquopy, ffmpeg-kit, kotlinx-serialization (export + FFI payloads).

### 7.2 Gradle shape (illustrative)

```kotlin
// settings.gradle.kts
include(":composeApp", ":androidApp", ":engine-binding") // if needed

// composeApp/build.gradle.kts
plugins { ... gobley or equivalent ... }
// depends on generated Kotlin bindings + loads native libs per target

// androidApp packaging
packaging { jniLibs { useLegacyPackaging = true } } // already true for Chaquopy
abiFilters += listOf("arm64-v8a", "x86_64")         // unchanged
```

### 7.3 Native packaging

| Target | Artifact |
|--------|----------|
| Android | `libslotify_engine.so` per ABI inside APK (gobley/NDK) |
| Desktop | `libslotify_engine.so` beside app or on `LD_LIBRARY_PATH`; Compose desktop nativeDistributions must include it |

### 7.4 CI / verify skill updates (when implemented)

- `./gradlew :composeApp:desktopTest` — still green
- `cargo test --workspace` — schema, migration, outbox
- New: `scripts/migration-dry-run.sh` on fixture JSON
- Android: `assembleDebug` + smoke open (native lib loads)

### 7.5 Environment risks

- Gobley issue backlog (88) — pin + facade.
- Desktop packaging of `.so` for `nativeDistributions` (Deb/Msi/Dmg) — validate early (Stage 2 spike).
- Android `useLegacyPackaging=true` already set — good for `.so` extraction.

---

## 8. Staged refactoring and implementation plan

Each stage: **scope · tests · verification · rollback**. No stage mixes unrelated subsystems.

### Stage 0 — Durability hotfixes (Kotlin-only, no schema change)

| | |
|--|--|
| **Scope** | Unique tmp names; corrupt JSON → `*.corrupt` + user-visible error (never silent `[]`); lock Fingerprints/Waveform/BrowseArt stores; move sync `save*` off Main; backup `formatVersion` check |
| **Tests** | Unit: corrupt-file handling, concurrent write tmp isolation |
| **Verify** | `desktopTest` green; manual kill-during-save |
| **Rollback** | single revert commit |
| **Why first** | protects data before any migration |

### Stage 1 — Modularize Kotlin (still JSON persistence)

| | |
|--|--|
| **Scope** | Introduce packages + `AppCoordinator` + move **playback queue** into `PlaybackController` (confinement); extract `LibraryService`, `PlaylistService`, `SettingsService`; screens take narrow deps; shrink `AppState` to delegating façade then delete |
| **Order inside stage** | 1a PlaybackController → 1b Library → 1c Playlist/match → 1d Metadata curation services → 1e Discovery façades → 1f delete AppState |
| **Tests** | New tests construct each service with fake repos; queue race tests; keep existing pure tests |
| **Verify** | `desktopTest`; manual playback smoke both platforms |
| **Rollback** | per-subsystem commits; façade keeps old API until 1f |
| **Exit criteria** | `AppCoordinator` &lt; 800 LOC; no file &gt; ~800 except UI screens; UI does not reference former god methods |

### Stage 2 — Rust engine spike (no production cutover)

| | |
|--|--|
| **Scope** | `engine/` workspace; `slotify-db` with schema v1 + migration runner; gobley wiring; `open_database` + `settings` + `local_tracks` round-trip on **desktop and Android** |
| **Tests** | `cargo test`; instrumented desktop test loading `.so`; Android debug APK loads lib |
| **Verify** | both targets independently; benchmark open+query vs JSON parse (baseline) |
| **Rollback** | feature flag `engine.enabled=false` → ignore engine |
| **Risk gate** | if gobley blocks &gt; N days → evaluate rustine or JNI spike before continuing |

### Stage 3 — Dual-run import + repository cutover

| | |
|--|--|
| **Scope** | Full JSON import (§5.3); Kotlin `*Repository` interfaces implemented over engine; **cutover flag**: operational reads/writes go to SQLite only; JSON writers stopped; `legacy_json/` archive |
| **Order** | settings → library → playlists/pins → metadata+FTS → analysis stores → discovery → playback/metaplay/quarantine |
| **Tests** | migration dry-run fixtures; count verification; repository contract tests (fake vs engine) |
| **Verify** | record-count report; manual: scan, match, play, edit metadata, restart |
| **Rollback** | flag off + restore from `legacy_json/` (JSON still intact until Stage 7 cleanup) |
| **Invariant** | after flag on: **no** Kotlin `AppFiles.readTextOrNull` on operational names |

### Stage 4 — Sidecar outbox + write-through

| | |
|--|--|
| **Scope** | `sidecar_outbox` enqueue in same txn as metadata writes; drain worker; unique tmp; no-op hash; failure UI |
| **Tests** | kill-between-commit-and-drain; permission denied dir; hash skip |
| **Verify** | sidecar content matches DB after batch enrich; restart mid-drain |
| **Rollback** | disable drain (sidecars stale but DB correct) |

### Stage 5 — Recovery rebuild

| | |
|--|--|
| **Scope** | `RecoveryScanner` + `rebuild_from_sidecars`; Settings “Rebuild database from sidecars”; integrity_check path |
| **Tests** | fixture trees: valid, conflicting, invalid JSON, missing audio |
| **Verify** | corrupt DB on purpose → rebuild → playlists re-imported from legacy/export |
| **Rollback** | keep `*.corrupt` DB |

### Stage 6 — Selective Rust hot paths (measure first)

| Candidate | Move if benchmark shows… |
|-----------|---------------------------|
| Directory walk + fingerprint hash | scan of ≥10k files &gt; 20% slower than Kotlin baseline or ANR risk |
| FTS-heavy search | UI search jank at library scale |
| LUFS batch analysis | throughput &lt; Kotlin (unlikely early — validate) |
| Playlist match scoring | only if rematch of large lists is hot |

Each candidate: benchmark → prototype crate → cutover behind flag → keep Kotlin test parity.

### Stage 7 — Cleanup

- Delete dead JSON stores and shard code; remove dual-write paths.
- Trim `legacy_json/` per user policy (keep zip backups).
- Docs: HANDOFF architecture section; README data layout.
- Optional: split UI screens if any grew unmanageable.

### Stage dependency graph

```
Stage 0 ──► Stage 1 ──► Stage 2 ──► Stage 3 ──► Stage 4 ──► Stage 5
                              │                   │
                              └───────────────────┴──► Stage 6 (parallel, measured)
                                                        │
                                                        ▼
                                                      Stage 7
```

---

## 9. Performance benchmarks and regression tests

### 9.1 Baseline capture (before Stage 2 merge)

Record on **reference desktop** and **reference Android device** (same data set, e.g. 2k / 10k tracks if available):

| ID | Metric | Method |
|----|--------|--------|
| B1 | Cold start → interactive | logcat / desktop log timestamp splash→shell |
| B2 | Bootstrap load (JSON parse today) | timed `bootstrapStores` |
| B3 | Library scan wall time | N files, cache-cold |
| B4 | Playlist match (rematch) wall time | one large playlist |
| B5 | Metadata get (single trackKey) p50/p95 | 1k samples |
| B6 | Library search query | typeahead latency |
| B7 | Loudness analysis per minute of audio | existing analyser |
| B8 | Save playlists.json latency | timed save |
| B9 | APK / binary size | assemble outputs |
| B10 | FTS query vs current in-memory filter | after Stage 3 |

Store results in `reports/bench-<date>.md`. **No Stage 6 merge without numbers.**

### 9.2 Regression tests (ongoing)

| Layer | Tests |
|-------|-------|
| Rust | schema migrations up/down; import verify_counts; outbox state machine; FTS sync triggers |
| Kotlin repositories | contract tests with in-memory engine or fake |
| Sidecar | atomic write, retry, no-op skip, recovery merge precedence |
| Playback | queue confinement, advance, failure quarantine (from Stage 1) |
| Existing | full `desktopTest` suite stays green every stage |
| E2E smoke | script: import fixture JSON → scan → match → play → edit → restart |

### 9.3 Success criteria (program level)

1. `AppCoordinator` &lt; 800 LOC; no new file ≥ 3,500 LOC.
2. Zero Kotlin operational reads of legacy JSON after Stage 3.
3. Sidecar outbox: 0 lost updates across kill -9 tests (10/10).
4. Recovery: rebuild from sidecars restores all sidecar-backed metadata fields (§6.5).
5. Benchmarks: B1/B2/B5/B6 not regress &gt; 10% vs baseline without justification; Stage 6 items must improve their target metric.
6. `desktopTest` + `cargo test` green on every stage tag.

---

## 10. Risks, compatibility issues, and rollback strategy

### 10.1 Risk register

| # | Risk | Likelihood | Impact | Mitigation |
|---|------|------------|--------|------------|
| R1 | Gobley immature / abandoned | M | H | pin version; `Engine.kt` facade; rustine fork; JNI fallback spike in Stage 2 gate |
| R2 | Migration data loss | L | **critical** | dry-run counts; keep `legacy_json/`; atomic DB swap; no JSON delete until Stage 7 |
| R3 | Silent JSON defaults already wiped data pre-Stage 0 | M | H | Stage 0 first |
| R4 | Dual sources of truth during Stage 3 | M | H | single cutover flag; CI grep forbids operational `AppFiles` reads post-flag |
| R5 | Sidecar/DB divergence | M | M | outbox same-txn; hash skip; recovery merge rules tested |
| R6 | Android `.so` packaging / ABI | M | H | early APK smoke in Stage 2; keep abiFilters |
| R7 | Desktop nativeDistributions missing `.so` | M | M | package test Deb early |
| R8 | FTS triggers drift | L | M | rebuild FTS in migration; integrity job |
| R9 | Playback regressions during Stage 1 | M | H | PlaybackController first with dedicated tests; feature parity checklist |
| R10 | Scope creep (Rust everything) | M | M | decision matrix §4.1; Stage 6 requires benchmarks |
| R11 | Portable Music-root workflow breaks | M | M | export-from-DB implements same files; explicit import path |
| R12 | Settings tokens lost | L | M | settings import from legacy_json; document secrets backup |
| R13 | Team/agent context: giant PRs | M | M | stage tags; one subsystem per PR |

### 10.2 Compatibility

| Area | Policy |
|------|--------|
| trackKey / Matcher | **frozen** — migration preserves strings |
| Sidecar formatVersion 2 | **preserved**; bump only for new fields |
| Playlist zip v2 | still reads; writes may gain DB-derived payload |
| Desktop primary target | every stage must run desktop first; Android same stage or immediate follow-up |
| Playlists portable mirror | same filenames/format; generated from SQLite |
| Compose UI | no redesign required in Stages 0–5 |

### 10.3 Rollback strategy

| Stage | Rollback |
|-------|----------|
| 0–1 | git revert; JSON still source of truth |
| 2 | disable plugin/flag; engine unused |
| 3 | cutover flag off → old JSON path (still on disk); or restore `legacy_json/` |
| 4 | stop outbox drain |
| 5 | keep `slotify.db.corrupt-*`; restore previous DB backup |
| 6 | per-feature flag back to Kotlin |
| 7 | only after N days stable; archive remains until user purge |

**Always-on safety:** before Stage 3 cutover and before Stage 7 deletion, copy app-private JSON tree to `legacy_json-<date>/`.

### 10.4 Explicit non-goals (restate)

- No new god object in Kotlin **or** Rust.
- No operational JSON reads after cutover.
- No elimination of sidecars.
- No wholesale UI/playback rewrite.
- No Rust without measurement for hot paths.

---

## Appendix A — AppState → module mapping (quick ref)

| Current (AppState) | Stage 1 target |
|--------------------|----------------|
| queue / advance / watchdog | `playback.PlaybackController` |
| scan / quarantine / moves / rename | `library.LibraryService` |
| match / pins / manual links | `library.MatchService` + `playlist` |
| playlists CRUD / trash / metaplay | `playlist.*` |
| metadata enrich / art / lock/reject | `metadata.TrackMetadataService` |
| Spotify / YouTube import | `discovery.*` |
| settings RMW | `settings.SettingsRepository` |
| nav / messages / splash | `coordinator.AppCoordinator` |
| volume / loudness apply | `playback` + `analysis` |

## Appendix B — Deliverable checklist

| # | Deliverable | Section |
|---|-------------|---------|
| 1 | Current architecture map | §1 |
| 2 | AppState analysis | §2 |
| 3 | Package/directory structure | §3 |
| 4 | Kotlin/Rust boundary | §4 |
| 5 | SQLite schema + migration | §5 |
| 6 | Sidecar sync + recovery | §6 |
| 7 | Dependencies / build changes | §7 |
| 8 | Staged plan | §8 |
| 9 | Benchmarks / regression tests | §9 |
| 10 | Risks / rollback | §10 |
