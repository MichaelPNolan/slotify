Topic: Slotify — feature details extracted from MEMORY.md ## Architecture decisions (2026-11-23 cluster) for budget

# Shipped feature details (2026-11-23)
_Extracted from project MEMORY.md for token budget. Read when touching these features; MEMORY.md keeps one-line pointers._

## Features

- **Cover-art backdrop (2026-11-23; spec/plan/report committed):** on-demand read when the `nowPlaying` path changes → `CoverArtReader` expect/actual (desktop = opus parser + jaudiotagger; Android = parser → jaudiotagger → `MediaMetadataRetriever`, `content://` → retriever only) → common `ByteArray.decodeToImageBitmap()` → `CoverArtCache` LRU(6) → `coverArt: StateFlow` → `CoverBackdrop` behind each screen's **list region only** (headers/search plain; sharp Crop + 45→70 % black scrim; ~250 ms Crossfade). **No embedded art → plain background; never generate or fetch a substitute** (user: "if there is no image … don't try to make or aquire one"). Files: `library/OpusArtwork.kt`, `library/CoverArtReader*.kt`, `ui/CoverBackdrop.kt`. Report: `reports/cover-art-backdrop.md`.
- **Corrupt-file → To be sourced (2026-11-23 `0184b08`):** on `PlayerEvent.Failed` → quarantine in `quarantine.json` (path+mtime+size), drop file from library index, clear matching rows + pins, hold rows via `AppPlaylist.heldTrackKeys`. **NO immediate rematch — user: "rows must sit in To be sourced for manual match/download"** — `Matcher.applyHolds` keeps holds through later rematches; pin write (download / Link-file) clears the hold + un-quarantines; scan skips unchanged quarantined files, rehabilitates when size/mtime changes. Audio file never deleted.
- **Phone download cover art (2026-11-23 `0264b23`):** desktop yt-dlp passes `--embed-thumbnail` (mutagen). Android = yt-dlp `writethumbnail` → **post-remux inject**, because remuxing strips covers (opus muxer rejects the attached-pic stream; CLI `-metadata` exceeds Android's ~128 KB arg limit → ffmetadata sidecar file; mp4 = mjpeg `attached_pic`). Best-effort: failure never fails the download; thumb temp always cleaned.
- **Fix song names (2026-11-23 `1823447`):** Settings → Music library walk; **conservative detection — flag only names with no `X - Y` shape or a leading track number; primary-artist axis only; shaped names left alone** — never reintroduce exact-prefix full-artist matching. Rename relink compares canonical paths and saves library/playlists/pins before advancing; `healMissingMatches` unmatches dead-file rows.
- **Artist shuffle (2026-11-23; `specs/2026-11-23-artist-shuffle-design.md`):** `PlaybackMode.ARTIST_2` / `ARTIST_ALL` via `ArtistSession`; blocks group by **first** artist; `restartAround(artist, collabPartners)` falls back to partner artists; session must anchor at playback start (`anchorArtistSessionToCurrent`) or the first advance picks a random artist.

## Related discovered facts

- **jaudiotagger 3.0.1 (this build): no opus reader at all** ("No Reader associated with this extension:opus"); artwork API is `tag.firstArtwork` (not `createFirstArtwork()`); declared only in desktop/android target blocks — **not visible from commonMain**.
- **OpusTags layout (RFC 7845):** magic + **vendor string first** + comment count + comments; the packet spans dozens of Ogg pages (maxres cover ≈ 880 KB base64; Thai lyric videos embed full lyrics). Walk packets, not page positions, with no page cap; reader budget = 16 MB head (`86274b4`).
- **ffmpeg remux `-c:a copy -f opus` DROPS `METADATA_BLOCK_PICTURE`** (cover surfaces as an attached-pic video stream the opus muxer rejects). Inject covers after the remux, never before.
- **Library LazyColumn keys on `filePath`** — duplicate index rows crash the app ("Key … was already used"). Root cause: pins re-appended on raw `/sdcard` vs canonical paths; fixed via `pinNeedsIndex` (canonical compare), `loadLibrary().distinctBy`, display-level dedupe (`402f111`). Keep index paths unique.

## Related dead ends

- CLI `-metadata METADATA_BLOCK_PICTURE=…` cover injection — E2BIG on desktop, Android ~128 KB arg cap → ffmetadata **file** sidecar instead.
- Opus parser with fixed 64-page cap + 512 KB head read — rejected real files (big art + embedded lyrics) → uncapped packet walk (`86274b4`).
- Assuming `OpusTags` starts at page-1 payload (mutagen layout) — real muxers differ → packet-stream walk.
- Immediate rematch after corrupt-file reset — user rejected (2026-11-23): rows must stay To be sourced until manual match/download.
