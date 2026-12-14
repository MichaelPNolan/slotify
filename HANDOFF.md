# Slotify — development handoff

Read this (plus `README.md` setup) before continuing on a new machine.
Source of truth for long-lived notes: project memory under MiMoCode’s data dir; a full portable snapshot is in-repo under **`memory/`** (restore steps in `memory/README.md`); this file is the **in-repo** distilled catch-up so a fresh clone is enough.

**Branch / release line:** **`0.6.0`** (checked out here). Remote: `https://github.com/MichaelPNolan/slotify.git`. Older lines: `0.5.3`, `0.5.1`, `0.5.0`, `0.4.3`, `0.4.2`, `0.4.1`, `0.4.0`, `0.3.9`, `0.3.8`, `0.3.7`, `0.3.6`, `0.3.5`, `0.3.4`, `0.3.3`, `0.3.2`, `0.3.1`, `0.3.0`, `0.2.3`, `0.2.2`, `0.2.1`, `0.2.0`, `0.1.5`, `0.1.4`, `0.1.3`, `0.1.2`, `0.0.3`, `main`. Do not re-init git or force-push unless the user asks.

**`VERSION` file:** `0.6.0` — keep it in step with the branch when cutting a new line (never leave `VERSION` behind the branch).

---

## Catch-up on this station (branch `0.6.0`)

This host **already has the repo**. No re-clone:

```bash
cd <slotify>
git status -sb          # expect: ## 0.6.0
git pull --ff-only      # only if behind
git log --oneline -8
source env.sh           # JAVA_HOME must match THIS machine — confirm $JAVA_HOME/bin/java exists
source "$HOME/.cargo/env"   # cargo for slotifyFfiBuild / Android .so (if rustup installed)
./gradlew :composeApp:desktopTest --console=plain
./gradlew :androidApp:assembleDebug --console=plain   # runs verifyAndroidNatives
# → androidApp/build/outputs/apk/debug/androidApp-debug.apk
# Rebuild after any pull: an APK left from an older tip is stale (no cookies/sizing/sibling-fill until rebuilt).
# Device: adb install -r androidApp/build/outputs/apk/debug/androidApp-debug.apk
```

**Workstation move + first Android redesign smoke (2026-12-13):** T1–T16 + **T18** of the redesign series are **done**; **T17 irrelevant** (user). **Redesign series complete** for the planned T-list. Restore MiMoCode project memory from in-repo **`memory/`** (`memory/README.md`); remaining work is authoritative in **`HANDOFF.md` → Redesign workstream**, not old session task IDs. Push after pull is **your job**.

**Cut `0.6.0` (2026-12-14):** cut from `0.5.3` tip `7ea6d43` after T18 (convert/migrators/shard API removed; relational MetaPlay; migration-JSON purge) plus mode-toast replace, MetaPlay dynamics label, delete-marked SQL row removal, MetaPlay album rows, Artists browse cache, `artistLocked`, graceful outbox + WAL flush. **Post-cut on `0.5.3` (pushed):** `ed6b704` T18; `7ea6d43` UX + flush batch.

### Android first test since redesign (2026-12-13) — what landed

Device smoke after hard cutover. **Convert + engine path + JNA work on phone**; desktop still green.

| Area | What shipped |
|------|----------------|
| **JSON→SQL on device** | Convert dialog **Convert or Quit** (no “Not now”). Android convert uses **engine path** (`isAndroidRuntime()` → rusqlite), **not** JDBC (`libsqlitejdbc.so` missing). `catch (Throwable)` so convert errors do not kill the process. `SlotifyDb.closeShared()` before delete+reopen so migrate does not pin an empty inode. |
| **JNA on Android** | Maven JAR has **no** `android-*` natives. **Official `jna:5.19.1@aar`** → Gradle `syncJnaAndroidNatives` extracts only `arm64-v8a`/`x86_64` into `jniLibs` (no AAR on runtime classpath — duplicate `com.sun.jna.*`). `jnidispatch.path` kept as fallback. **`verifyAndroidNatives`** after `packageDebug`: ELF machine + 16KB `PT_LOAD` per ABI. |
| **Host toolchain** | This station: `env.sh` → `jdk-21.0.13.1+2` (not `+9`); rustup Android targets; NDK **28.2.13676358**. |
| **Sidecar policy** | **SQL-only runtime reads** (rule 44). Removed sidecar import on scan/play/zip/quarantine/art. Sidecar = **incremental write** (T14 outbox) + **Settings backup** + **T16 recovery only**. Art display: SQL `artworkUrl` + `.cover.jpg` + embed — never sidecar base64. Cap `artworkJpegBase64` (`MAX_SIDECAR_ART_BASE64_CHARS`) — 21MB `Music/Slotify` sidecar OOM’d the **256MB app heap** (phone has 6GB RAM; Android caps the *app* heap). |
| **Title/album seed** | `track_metadata` wins; blank **title/album** initialize from `local_tracks` (read-only scan record) then project to sidecar. Sidecar backup verified Blondie 20/20 titles + albums. |
| **Main-thread / ANR** | Metadata panel open, edits, reject art, Thai flag → IO. Artist/album auto-fetch debounced (300–500ms) + IO; **no `browseArtRev` re-key**. Album view **must not** run `ensureLoudnessForTracks` (FFmpeg + fingerprint → ANR); loudness = playback / explicit Analyse only. |
| **Browse refresh** | One debounced `rebuildBrowse` for `metaRev`+`browseArtRev` (was double full N+1). `libraryTracksForBrowse` bulk-loads albums once. **Album names group case-insensitive** (same as artists); display via `pickAlbumDisplayName`. |
| **Artist header** | **⋮ menu under photo**: Look up / Find bio / Find photo / Reject bio / From library / Rename — Reject was previously only in full-bio dialog while status said “try Reject bio”. |
| **Album header** | While **TrackInfoPanel** open: **one-line** bar (back · cover · album · artist · ⓘ) — no 200dp bio band. |
| **Wikipedia** | Shared `WikipediaHostLimiter` (artist browse + track enrich). `MetadataPriority.User` (UI buttons) vs `Background` (auto) — background waits while user pending. |
| **APK** | `androidApp/build/outputs/apk/debug/androidApp-debug.apk` · **~78MB** · `verifyAndroidNatives` OK. Install: `adb install -r …`. |

**Still open after device smoke:** full phone retest of convert + sidecar backup + metadata tools on latest APK; YouTube/SAF/sibling still “only if user says so”; niri window shrink **not** touched this day (rule 14).

### Pulled from other workstation (`1693c40`, 2026-12-13 23:32 +0700)

| Area | What shipped |
|------|----------------|
| **T16 sidecar restore** | Settings → Sidecar backup → **Restore from sidecar.json** (user-gated one-shot). Confirm dialog (“could reset a lot of your metadata”) → **10s countdown with Cancel** → `AppCoordinator.runRestoreFromSidecars()` on IO. `metadata/SidecarRestore.kt`: sidecar **wins** for non-blank fields; user flags OR’d; playlists/pins/loudness/settings untouched (spec §6.5). Report: restored / unchanged / dirs / invalid / missing audio / failed. **Never auto-runs at startup** (rule 44 still: only this path reads sidecars in production). Tests: `SidecarRestoreTest`. |
| **Desktop window geometry** | `settings.json` gains `windowX/Y/Width/Height` (AWT px; Android ignores — rule 43). Soft-open 1100×740 when never saved. `savedWindowGeometry` re-centres off-screen boxes (titlebar strip ≥80×20). AWT RESIZE+MOVE coalesce ~500ms → one settings write; **close path flushes synchronously** (`flushDesktopWindowGeometry` before graceful shutdown). No geometry poll (rule 14 / event-driven only). |
| **Library tab memory** | `SaveableStateHolder.SaveableStateProvider("library")` + `rememberSaveable` for mode / selectedArtist / selectedAlbum / query / searchOpen / dirPath — survives visits to Playlists / Metaplay / Settings. Transient dialogs stay plain `remember`. |
| **Host `env.sh`** | Other machine committed `JAVA_HOME=…jdk-21.0.13+9`. **This station only has `jdk-21.0.13.1+2`** — fixed back after pull (uncommitted worktree edit). Always confirm `$JAVA_HOME/bin/java` after a station switch. |
| **Minor** | Duplicate `Icons.Default.Refresh` import removed (pulled copy had it twice). X11 `XGetWindowProperty` `longLength` Long→Int (JNA signature fix on other host). |

### History

- **`0.1.2`** — tip before 0.1.3: artist shuffle, cover art, Bing search, batch score, quarantine, etc. (~48 commits from `5d08e0b`).
- **`0.1.3`** — YouTube cookies.txt; event-driven desktop window sizing (JNA geometry poll removed on KWin).
- **`0.1.4`** — Link file same-folder sibling fill; Thai filename match; link status (`fb645b0`).
- **`0.6.0`** — cut from `0.5.3` (`7ea6d43`) after T18 (Convert/migrator/shard API deleted; migration JSON purged at startup; relational MetaPlay v3), mode-toast replace-on-new, MetaPlay dynamics `sessionLabel`, delete-marked SQL row delete, MetaPlay `Artist · Album` rows, Artists browse cache in AppCoordinator, `artistLocked` single-credit store, graceful sidecar-outbox drain + `flush()` WAL checkpoint. Green at cut: `cargo` 16/16, `desktopTest`, `compileAndroidMain`.
- **`0.5.3`** — cut from `0.5.2` (`8fd9cd0`) after rusqlite **hard cutover** (SQL-only operational stores; settings + sidecars stay JSON), schema purge (join tables for artists/genres/albums/rejects; no `remote_*` on playlist rows; `playlists.mean_lufs` 0=uncalculated), reject **ban-lists** (search keeps looking), typed loudness point I/O, graceful close with named batches, Android `libslotify_engine.so` packaging, wipe + reimport from `legacy_json` (counts verified). Bench B1/B2/B5 in `reports/bench-2026-12-13.md`. **Post-cut:** T14/T15 sidecar outbox + Settings backup; **`0494c6f`** Convert-or-Quit + title/album seed from `local_tracks`; **`e21b2f7`** Android first redesign smoke (engine convert, JNA AAR+verify, SQL-only sidecar reads, Main-thread/ANR fixes, artist ⋮, compact album header, Wikipedia priority lane, album case-merge); **`1693c40`** T16 Settings restore one-shot + desktop window geometry + library tab memory; **`ed6b704`** T18 convert/migrator removal + relational MetaPlay; **`7ea6d43`** mode toasts / MetaPlay UX / artist lock / browse cache / shutdown flush. Green: `cargo`, `desktopTest`, `verifyAndroidNatives`. **Cut as `0.6.0`.**
- **`0.5.2`** — cut from the `0.5.1` tip (`4ec32fc`) after redesign T1/T4 extractions (`TrackPanelService` in `metadata/`, `PlaybackFailureService`), **AppState → AppCoordinator** rename, and **dynamic balancing → `loudness/`** (`DynamicBalancing` + `DynamicBalancingAndroid`/`Linux`; `setVolume` stays master-only). User-verified on Linux; `desktopTest` + `compileAndroidMain` green. `env.sh` JAVA_HOME fixed for this host (`jdk-21.0.13+9`). **Post-cut on 0.5.2:** redesign T7–T12 rusqlite engine + repositories + cutover (see 0.5.3).
- **`0.5.1`** — cut from the `0.5.0` tip (`df5ea65`) after progressive AppState extraction (`PlaybackQueue`, `PlaybackController`, `LibraryScanService`, `MatchService`, `PathRebindService`, `FixNamesService`, `AlbumPolicyService`, `AppModels`; AppState 6742→~4941) + redesign prep (`schema/slotify-v1.sql`, one-off `migrateJsonToSqlite`, `specs/2026-12-12-modular-rust-sqlite-redesign.md`). Playback init-order NPE fixed (controller before `init`). Desktop playback modes verified. UAs bumped to 0.5.1 (were still 0.4.3). **Post-cut on this line (see Redesign workstream):** TrackCurationService (metadata/), PlaylistIoService, LinkFileService, PlaylistTrashService, MetaplaySessionService, PlaylistRowService — AppState **6742 → ~3161**.
- **`0.5.0`** — cut from the `0.4.3` tip (`5c6e4c0`) after the comment audit `5c6e4c0`. Fresh architectural assessment on this line (code-as-authoritative): priority roadmap = durability fixes (atomic tmp / corrupt-file fail-loud / store locks), PlaybackController extraction (queue confinement), ownership-moving coordinator splits, metadata transport consolidation. Do **not**: MVI rewrite, DI/nav frameworks, SQLite for app data, new KMP targets. Post-cut: extract batch `df5ea65`.
- **`0.4.3`** — cut from the `0.4.2` tip (`e5b2ac6`) after AppState slice extraction (`SpotifyFetchCoordinator` public search/URL only — Web API connect deleted, `AlbumMetaCoordinator`, `BrowseArtCoordinator`; AppState 7437→6745). Prior on 0.4.2: MetaPlay detail/polish `b1b83c5`. Post-cut: comment audit `5c6e4c0`.
- **`0.4.2`** — cut from the `0.4.1` tip (`3d20551`) after MetaPlay metaplaylists (fold/linear/shuffle list-of-lists, picker tabs, player mode crane, session loudness mean, MetaplaylistManager). MetaPlay detail + fill-empty + MPRIS `0df87ac`; album meta/case-merge/bio/scan/`b1b83c5`; extract batch `e5b2ac6`.
- **`0.4.1`** — cut from the `0.4.0` tip (`e4f9d84`) after Radio Up Next O(k) `pickUpNextTracks`, playback watchdog/ANR Next async, loudness IO+200ms gap, lock-screen keep-alive; MetaPlay landed as `3d20551`. **Open:** phone retest of Radio Up Next + lock-screen (Linux desktop responsive).
- **`0.4.0`** — cut from the `0.3.9` tip (`f6ea087`) after landofoz delete, metadata package + canonical path key, artist/wiki/tag-seed rules, reject-album persistence, and Find-other-bio retry. **Open (superseded on 0.4.1 for Radio fill):** Android Tracks/Radio playback — first-track start delay, mode-button jank, same-track restart at end (Linux desktop responsive).
- **`0.3.9`** — cut from the `0.3.8` tip (`efad21f`) after S8 metadata architecture (foundation `MetadataManager` + normalize + Settings sources list, provider port off landofoz, dual-store shard/sidecar persistence, backdrop art priority, artist photo picker; `com.landofoz` still on disk pending matrix).
- **`0.3.8`** — cut from the `0.3.7` tip (`b95a8d5`) after S7a/S7b YouTube coordinator extraction, 1:1 track→artist JSON, keep-existing rematch, Manual Hold labels, Thai Find-album routing, and track-list tap/info-panel fixes.
- **`0.3.7`** — cut from the `0.3.6` tip (`a916fc2`) after S6 UI section split (Settings sections + Library chrome as view-only private composables); S1–S5 landed on `0.3.3`–`0.3.6`.
- **`0.3.6`** — cut from the `0.3.5` tip (`d6caffa`) after S5 removal of test-only orphans superseded by production paths; S1–S4 landed on `0.3.3`–`0.3.5`.
- **`0.3.5`** — cut from the `0.3.4` tip (`e054250`) after S4 clock unify (`spotify.currentTimeMillis` → `platform.nowEpochMs`); S1–S3 landed on `0.3.3`/`0.3.4`.
- **`0.3.4`** — cut from the `0.3.3` tip (`df4ba03`) after S1 confirmed-dead-code removal, S2 shared `AppJson` + `writeTextAtomic`, and S3 collapse of JVM expect/actual twins + shared YouTube filename helpers.
- **`0.3.3`** — cut from the `0.3.2` tip (`7bfe2d2`) after the 0.3.2 release cut; S1–S3 refactor stages landed on this line (`abea9ff`, `df4ba03`).
- **`0.3.2`** — cut from the `0.3.1` tip (`1a1c9c3`) after Radio short-queue (library SHUFFLE caps at `UP_NEXT_MIN_TRACKS` and tops up from the source pool), played-log `previous` (log browsing + red end-of-log in Up Next, disabled Previous at the oldest entry), and source-parameterized `topUpShufflePlaylist(pool)`.
- **`0.3.1`** — cut from the `0.3.0` tip (`5278d1f`) after the shuffle Up Next floor (`topUpShufflePlaylist` keeps ≥10 tracks ahead of the playhead by recycling played entries), scan-folder crash fix (async SAF pick + `scanRunning` guard), volume-row rework (hidden slider default, ~4s auto-hide, mute via slider only), Limiting-threshold label + "Chip N" removal from the dynamics bar, and portable `slotify-metadata.json` + album-edit-steers-search (`fdfde07`).
- **`0.3.0`** — cut from the `0.2.3` tip (`ed84fda`) with in-flight work kept in the tree (Thai TMT provider, m4a whitelist + AppleDouble filter, Wikipedia title-search fallback, Last.fm status text, Main.kt open-shrink grace, self-titled album art query).
- **`0.2.3`** — cut from the 0.2.2 tip after zip extras restore, artist context, Spotify id strip, and zip status UI. First post-cut: **desktop VLC dynamics** (`DynamicsMapping` + `VlcDynamicsVars` `var_SetChecked` on the media-player object — same path as libvlc equalizer; `gain` + `compressor` attach proven in `VlcDynamicsAttachTest`). Custom boost slider debounces reload. Desktop `Dispatchers.Default` (no Main on JVM).
- **`0.2.2`** — cut from the 0.2.1 tip (T12 fingerprint reconnect closed; artwork/metadata panel stack, playlist + YouTube import, desktop LUFS analysis, and the Settings legal sections all landed on 0.2.1). Post-cut: **T15 inline synced lyrics** — player-bar title row **swaps** title ↔ one timed LRC line (italic, `#CE93D8` takes the full row when live; title returns when no line — phone width too tight for both), display-only from `metadataStore` (fetch stays on the info panel **i**; plain/untimed lyrics never render). A **blank timed stamp erases** the line (instrumental gap / seek-forward must not hold the previous lyric). **Title/lyric tap** still follows into playlist or library; playlist matched rows now **invert-highlight** the playing track the same way Library already did (scroll alone was easy to miss). **Playing-row highlight** is no longer a full invert — shared `playingRowCrystal()` draws a frosted plate (vertical primary diffusion, dual edge glow, top specular lip) with an **animated diagonal light sweep**; text keeps normal theme colors. **Playlist row tap** while another track plays: **single tap selects only** (light tint on the row; metadata still opens via **i** — but if the panel is **already open**, single tap **switches it** to the newly selected row; closes with ✕); **double-tap the same row within 1s forces play**. Idle → single tap still starts; tap on the current row still pause/resumes. **Playlist zip backup (v2)** packs `playlist.json` with row fingerprints **plus `trackExtras` by trackKey** (metadata, directory-sidecar song incl. art bytes, `.cover.jpg` base64, fingerprint+tags, loudness) and **`playlistLoudness`**; export `buildPlaylistBackup` ↔ import restores metadata → seeds fingerprints → extracts `files/` → rematches → **re-applies identity + art to rebound paths**. Zip **filenames have no spaces** (`sanitizeBackupName` → `_`); the real playlist title is only in `playlist.json` and import always uses that. **Settings zip import** shows in-place status under “Import playlist zip…”: **Reading… → Accepted Slotify playlist zip — “Name” (N tracks)** then stage lines (restoring metadata → copying/indexing → matching → applying art/loudness) with a progress bar until **Imported…** or red failure; button locks while running. **Zip open:** `readPlaylistBackup`/`extractBackupFiles` use `openExternalInputStream` + `ZipInputStream` so Android SAF **`content://`** picks work (`ZipFile` cannot open content URIs — was “Not a Slotify playlist zip”). **Settings zip export** shows an in-place **“Compiling…”** line + progress bar under the button until confirmation (`Exported …`) or failure (red). **Artist for metadata queries:** `resolveArtistContext` = stored edit → **playlist row** → file tags; `"Unknown artist"` is never sent to providers (file tags with no artist used to short-circuit via `displayArtist`). **Spotify track identity discarded:** embed + OAuth mappers never store track/artist `id`/`uri` (`spotify:track:…`); `Matcher.trackKey` **ignores any `spotify:` URI** (legacy JSON may still carry it → key is `title|artists`). Bare non-Spotify `id` (YouTube video id, `uri` null) still keys. File identity remains content **`TrackFingerprint`** (rebind / zip extras) — not the remote id. **T19 play-failure self-heal** — on Failed: skip to next track immediately (no pause) while quarantine/heal runs in the background; damaged file **deleted**, or renamed `*.corrupt` if delete fails; consecutive-failure cap (5) stops a fully-broken queue; replacement downloads fire `enrichTrack` (art/genres/lyrics) + existing fingerprint/loudness. Fingerprint-rebind-on-play-failure **dropped** (user: fingerprints don't retrieve a file). **Album policy:** known name (tags → Spotify import → stored) captured whenever available and never overridden by a provider guess (provider fills only when missing); compilation-looking titles (`isCompilationAlbumName`) excluded from queries on every source. **MB album titles** come only from an album-hint match or an Official Album release-group **without** Live/Compilation secondary types (MB embeds compilations first — Deep Purple probe: Purple Chronicle / Celebrating Jon Lord). **No discography fallback for track albums** (an artist album list cannot say which album this recording is on). **Reject keeps `albumRejectedName`** so a refresh cannot accept the same title twice; **Find/Search album** runs when blank *or* rejected → `backfillAlbum` (no album hint). If the first TRACK_METADATA hit is blank/compilation/banned, that provider is **demoted** and the next is asked (MusicBrainz → Deezer → LRCLIB) with phase progress on the panel. **Edit album / Edit artist** manual overrides win over providers (artist via `artistContextFor`: stored → file tags → Spotify). **Lock album** (`albumLocked`): no automated album write while locked; art/metadata queries use the locked name as the sole album hint. Reject unlocks. **Art display order:** per-song sidecar `artworkJpegBase64` → embedded → `<file>.cover.jpg`. **Embed art** on external collections writes that sidecar override (audio untouched); on Slotify files force-rewrites the container (opus/mp4 via **system ffmpeg**; jaudiotagger cannot replace those pictures). **Info panel (phone):** art ~⅓ on the right; left column is fields + status + a single **hamburger (⋮)** menu holding every action so buttons never squeeze the text. **Discogs** personal token optional in Settings (`settings.discogsToken`, not in git) — registers DiscogsProvider for discography/art when present. Open: backlog dropped (T16/T17 abandoned); album re-search/discography parked as **T33**; whole-album tracklist backfill parked as **T34**.
- **`0.2.1`** — cut from 0.2.0 after T18 (fingerprint identity + single-playlist zip backup/import). Post-cut: track info panel (info button, lazy fetch, playlist backfill, artwork cache/backdrop, reject + alternate sources, album reject, title edit), playlist **+** YouTube search and playlist-URL import, **desktop LUFS analysis** via system ffmpeg (0–99 chips + correction choices; DSP pending placeholder), Settings legal sections (yt-dlp guidance + alternate perspective + gathered Legal area). Play-failure self-heal split to T19.
- **`0.2.0`** — cut from the 0.1.5 tip after the dynamics work landed (attach fixed + proven audible, shared debug signing, download auto-analysis, custom-chip glow, collapsible search, Settings round-trip nav). Post-cut: library row tap = play/pause (per-row play icon removed), Android **MediaSession lock-screen controls + BT-disconnect pause** (player untouched), **Up Next queue sheet** (tap-to-jump, reorder arrows, remove), player-bar layout (title own line, tight control cluster). Soulseek evaluated → rejected; Butler (DGuckert/Butler) studied for queue/UX tricks.
- **`0.1.5`** — **loudness balance** (EBU R128 + DynamicsProcessing), volume-row remedy/Analyse slot, playlist title-follow, batch-stop + reset-dialog fixes; ended with dynamics attach fix + portable signing.

### What landed since the old `0.0.3` handoff (`5d08e0b` → tip, ~50 commits)

| Theme | Branch / area | Summary |
|--------|----------------|---------|
| **Artist shuffle + library session** | `0.1.0` | Four playback modes, played set, marks, add-to-playlist — see `reports/artist-shuffle.md` |
| **Cover-art backdrop** | `0.1.1` | Embedded art behind content; opus parser — see `reports/cover-art-backdrop.md` |
| **Android YT path + write grant** | 0.1.x | Download into Settings music root; `MANAGE_EXTERNAL_STORAGE`; 403 retries |
| **Playback fixes** | 0.1.x | Row tap starts that row; Android `isPlaying` icon bug; corrupt-file quarantine |
| **Spotify public search** | `0.1.2` | DDG → DDG Lite → **Bing** + bare-URL fallback; per-engine status |
| **UI polish** | `0.1.2` | `LinkFileDialog`, `LegalDisclaimer`, PKCE await plumbing **removed** from Settings |
| **Batch YT** | `0.1.2` | Configurable min score; search fallbacks until bar clears; same button stops batch |
| **Rename / heal** | 0.1.x | Editable song-name walk; pins survive; broken rows → To be sourced + held |
| **YouTube cookies** | `0.1.3` | Settings import Netscape `cookies.txt` → private store; yt-dlp `cookiefile` (not Spotify `sp_dc`) |
| **Desktop window sizing** | `0.1.3` | Event-driven only (AWT `ComponentListener` + Compose `windowState`); **no JNA poll** |
| **Link file siblings** | `0.1.4` | After successful Link file, pin same-directory audio to **unmatched, non-held rows of that playlist only**; dual-axis title-words + artist gate |
| **Loudness balance** | `0.1.5` | Pure-Kotlin EBU R128; app-private `loudness.json`; playlist mean; boost-only + DynamicsProcessing limiter (API 28+); volume-row remedy / Analyse when paused — see `reports/loudness-balance.md`. **Desktop analysis live** (system ffmpeg → same meter → 0–99 chips); **desktop DSP live** (VLC `gain`+`compressor` media filters from shared `DynamicsMapping`). |
| **Dynamics diagnostics** | `0.1.5` | Non-silent attach: logcat **`SlotifyDyn`** + Settings status line (session id, `hasControl`, `getEnabled`, read-back gain/limiter) |
| **Lock-screen media controls** | `0.2.0` | Framework `MediaSession` + `MediaStyle` notification around the existing MediaPlayer (`SystemMediaControls` expect/actual — desktop no-op). Play/pause/next/prev/seek route through AppState (`togglePlay`/`advance`/`seekTo`). `POST_NOTIFICATIONS` requested on API 33+. BT/A2DP/BLE output removal while playing → pause (AudioDeviceCallback). |
| **Up Next queue sheet** | `0.2.0` | Player-bar queue icon → modal sheet: tap row to jump, up/down reorder, ✕ remove; playing row pinned. `queueView` StateFlow published from queue mutations; `moveEntry` helper tested. |

Design trail for those features: `specs/`, `reports/` in-repo (implementation plans deleted after delivery — loudness plan still in `plans/2026-11-27-loudness-balance.md`).

### Architecture rows already current on this branch

- **YouTube Android vs desktop — do not unify** (user): Chaquopy on phone, system `yt-dlp` on Linux. Download dir = Settings `libraryRoots` first (e.g. `/sdcard/Music`), staging `<root>/downloads`, **promote completed files into the Slotify folder** (`defaultSlotifyMusicDir()`) with a music-root fallback when that folder is unwritable (user, 2026-11-29 — supersedes the 2026-11-23 "not a hardcoded Slotify/ path" note). Errors go to **`youtubeStatus` only** while Find dialog is open (snackbar hides behind AlertDialog). 403 → `player_client` × format retries.
- **Android write grant:** `READ_MEDIA_AUDIO` is not enough for `/sdcard/Music` writes — `MANAGE_EXTERNAL_STORAGE` + `requestSharedMusicWriteAccess()` (All files access Settings) on EPERM.
- **Android play icon:** optimistic `isPlaying` on load/play (prepareAsync used to leave the button on “Play”).
- **Spotify Settings:** connection / PKCE / browser-cookie **probe section removed**; URL paste + public search remain. Manual `sp_dc`/embed cookie path still used for private playlist **import** via Floorp reader on desktop.
- **Link file sibling fill (0.1.4):** `Matcher.siblingMatchConfidence` + `assignSiblingLinks`. **Only** unmatched + non-held rows of the playlist you linked in. Title evidence (containment or ≥1 significant shared title word on tag **or** filename) **and** artist evidence when both known. One file → one track. Skips matched paths, existing pins, quarantine. Android `content://` → no directory walk (returns 0).
- **Dynamics engine (0.1.5 → 0.2.3):** Android built-in `DynamicsProcessing` only (boost + limiter) — null cfg, never a hand-built `Config.Builder`. Create with **null cfg**; attach is **non-silent**: `adb logcat -s SlotifyDyn:I` and Settings status. Stage order `inputGain → PreEQ → MBC → PostEQ → Limiter`; Slotify writes inputGain + Limiter (ratio **1.5**, attack **5 ms**, release **50 ms**, postGain **−3 dB**); makeup before limiter. **Desktop DSP live (2026-11-30):** `VlcDynamicsVars` writes `audio-filter` + gain/compressor params on the **media-player object** via `var_SetChecked` (same as libvlc equalizer). Media `:compressor-*` never reach the aout; `var_Set*` takes `vlc_value_t` **by value** (pointer = SIGSEGV). Proven: `gain multiplier sets to 2.00x` + `compressor successfully initialized`. Custom slider debounces 300 ms reload. Boost also arms the limiter (ceiling −1 dBFS when Settings threshold is still 0). AndroidAudioPlayer dynamics path **unchanged**.

---

## Hard rules (never violate)

1. **No sudo by default** — prefer user-space tooling (`~/tools/`, pip `--user`). **Exception (user 2026-11-22):** the user will install system packages themselves, or grant sudo manually, for anything normal for the system to have (e.g. full `vlc`, build deps). Ask first; never assume root.
2. **Ask permission before any screen capture** (Spectacle, ffmpeg, …).
3. **Never propose Spotify Premium workarounds.** User owns their music; will not subscribe. App = right to store/play their own files.
4. **Spotify = metadata only.** Never fetch Spotify audio.
5. **Audio extension whitelist** (pinned in tests): `aac, mp3, mp4, flac, wav, aif, aiff, opus`. Skip hidden files **and** hidden dirs (AppleDouble `._*`). Android scan currently passes `skipHidden = false` for FS walk but still filters non-whitelist extensions — keep whitelist and hidden-dir policy in sync when touching scanners.
6. **YouTube downloads: opus stream copy, never re-encode.**
7. **Volume control always visible** on every tab.
8. Keep instructions copy-pasteable; surface errors where the user sees them (Settings → Last error, terminal stack traces via adapters).
9. **Keep unused functions** until new replacements are written — do not purge old helpers mid-change (user, 2026-11-22).
10. **No niri/window-manager config rules** to fix Slotify sizing — make the app open like a normal program that follows the compositor (user, 2026-11-22). Do **not** research niri window-rules as the solution either.
11. **Do not silence Gradle/Kotlin warnings** — replace deprecated APIs / use supported plugins instead (user, 2026-11-22).
12. **Ask before touching the user's phone via `adb`** — logcat, `run-as`, file pulls, installs all need explicit permission first. A device already listed in `adb devices` is NOT consent.
13. **Report APK path + timestamp with every build handoff** (`androidApp/build/outputs/apk/debug/androidApp-debug.apk`) — user tests on device and needs the exact build identity.

---

## What Slotify is

Compose Multiplatform music player: **desktop-first** (AMD64; authoring host Manjaro, current host CachyOS), Android shares code.

Workflow: Spotify playlist **metadata** → fuzzy-match local library → unmatched tracks: **Link file** or **YouTube download** → play with vlcj (desktop) / MediaPlayer (Android).

Also first-class: **public playlist search**, **batch YouTube**, **playlist trash**, **row marks**, **playback resume**, **phone transfer**, then on **0.1.x**: **four playback modes + artist blocks**, **library session UI**, **cover-art backdrop**, **corrupt-file quarantine**, **editable rename / heal**, **Bing public search**.

User confirmed earlier (2026-10-27): desktop live. 0.0.2–0.0.3 (2026-11-22): Android yt-dlp, Spotify download naming, SAF Link file. 0.1.0–0.1.2 (2026-11-23): artist shuffle, cover art, Android write grant, playback/search polish. Treat “coded” ≠ “user-verified” unless they say otherwise.

---

## Architecture (why)

| Area | Decision |
|------|----------|
| Module | `:composeApp` KMP library (`com.android.kotlin.multiplatform.library` + `jvm("desktop")`) + thin `:androidApp` (`com.android.application`) APK shell + launcher icon. No AGP bypass flags in `gradle.properties`. |
| Toolchain | Gradle **wrapper 9.8.2**, Kotlin **2.4.21**, CMP **1.12.2**, AGP **9.4.1**, **compileSdk 37** (PREVIEW package `platforms;android-37.0`), targetSdk 35, minSdk 26, JDK **21**. Desktop runtime artifact: `desktop-jvm-linux-x64` (not `compose.desktop.currentOs`). |
| Desktop launch | `./run.sh` → `source env.sh` → `./gradlew :composeApp:run`. |
| Desktop window | Soft open **1100×740**; WM owns geometry after map. **Event-driven only — no timer/heartbeat/poll** (user 2026-11-27). Two sources, both one-way into AWT, **never write `windowState` from a side channel**: (1) AWT `ComponentListener` (KWin); (2) **X11 ConfigureNotify** on a dedicated Display connection — daemon blocks in `XNextEvent`, each real WM resize → one `awt.setSize` (**grow and shrink**). niri/XWayland often never delivers AWT ComponentEvent when the compositor resizes. **No inset math** on the X11 match (user: remove the insets). After our `setSize`, briefly ignore further X ConfigureNotify so coordinate noise cannot feed the OS window (2026-11-27 shrink-loop reversion). One-shot map adopt only — never a repeating geometry poll. Healthy match silent. |
| Tags / scan | Shared walk: `distinctLibraryRoots` + `collectAudioFiles` (canonical dedupe, no double-count of nested roots). Desktop: jaudiotagger. **Android: jaudiotagger first** (parity with desktop titles/artists/ISRC), MediaMetadataRetriever fallback only. Single-file `readTrack` for Link/YouTube index. |
| Playback | Desktop: vlcj. Android: MediaPlayer. **Four modes** (`PlaybackMode`): Linear → Shuffle → Artist(2) → Artist(★) via player-bar cycle + badge. Artist modes use `ArtistSession` (random artist blocks; **played set is in-memory** — app restart clears it; confirm dialog before wipe). **Android `isPlaying`:** optimistic on `load`/`play` so the button doesn’t stay “Play” while audio runs. **Playback failure → self-heal (T19):** skip to next track immediately (no pause); background quarantine + row reset to To be sourced + held; damaged file **deleted** (rename `*.corrupt` if delete fails); 5 consecutive failures → stop. Replacement download: pin + rematch + fingerprint + loudness + `enrichTrack`. |
| Persistence | JSON under app data (`~/.local/share/slotify/` desktop; `filesDir` Android). Atomic tmp+rename. **`playback.json`** = mode + resume (index/position). **`quarantine.json`** = corrupt paths. `LocalTrack.mark` re-applied by path after rescan. |
| Managed music dir | Desktop `~/Music/Slotify`. YT staging `<root>/downloads` (root = Settings `libraryRoots` first), **completed files promote into `defaultSlotifyMusicDir()`** (`~/Music/Slotify` / `/sdcard/Music/Slotify`) — see YouTube row. |
| Spotify | Embed URL import primary; **public search DDG HTML → DDG Lite → Bing** (+ bare-URL scan). Settings **no longer has** PKCE/browser-session connect UI (removed 0.1.x); private embeds still use Floorp `sp_dc` on desktop. |
| Matcher | ISRC → 0.99; both-axes containment → ≥0.95; blend title 0.55 / artist 0.30 / duration 0.15. Duration soft (vinyl); >120s gap caps 0.80. Wrong-artist gate caps at 0.70. **Also scores filename-parsed title/artist and takes max(tag, filename)** so Android/desktop tag disagreement does not flip matches. **Sibling fill (0.1.4):** `siblingMatchConfidence` / `assignSiblingLinks` — title words + artist required; artist alone never enough. |
| Manual pins | `manual_links.json`: playlistId → trackKey → path. Rematch applies pins first (`isManual`, conf 1.0). `trackKey` = Spotify id → uri → `name\|artistNames`. Portable copy under Music root; paths **remapped** on load (`ManualLinks.remapMusicPaths`). Sibling auto-pins write **only** the playlist you linked in. |
| YouTube | **Desktop:** system `yt-dlp` + ffmpeg (`YoutubeDlpSource`) — flags `-f "251/140/bestaudio" -x --audio-format best --embed-metadata --embed-thumbnail` (unchanged). **Android:** bundled yt-dlp via Chaquopy (`dev.ffmpegkit-maintained:yt-dlp-android:2.0.2`) + `ffmpeg-kit-audio` remux (`YoutubeSource.android.kt`). **Do not unify** — Chaquopy on phone, system binary on Linux (user, 2026-11-23). Search/download use a helper Python module (`slotify_ytdlp.py` in app filesDir) because the stock `ytdlp_runner` omits `--dump-json`/`--flat-playlist`/`full format control`. **Chaquopy edges:** never `PyObject.toJava(List)` on `sys.path`/`sys.modules`; Python `search()` returns a JSON **string** only. **Download dir = Settings music root** (`libraryRoots` first, e.g. `/sdcard/Music`), staging `<root>/downloads` (fallback `<root>` if subdir not writable); **promote completed file into the Slotify folder** (`defaultSlotifyMusicDir()`, music-root fallback if unwritable) — user, 2026-11-29 (supersedes 2026-11-23). Write-probe before fetch. **HTTP 403:** helper retries `player_client` sets × formats; mobile UA + referer; stream copy only. **Error UI:** download failures write **only** `youtubeStatus` (red inside Find dialog) — **never** `emit()`/snackbar while that dialog is open (snackbar sits behind AlertDialog). Results re-enable after failure (busy = in-flight status only). ABIs: arm64-v8a + x86_64. Fallback search phrasings. Index **only the new file**. Auto-pin download to requesting row. **YouTube cookies.txt (2026-11-23):** Settings → Import Netscape `cookies.txt` → private `filesDir/secrets/youtube_cookies.txt` (desktop: `~/.local/share/slotify/secrets/`). Passed as yt-dlp `cookiefile` / `--cookies` when present. **Not** Spotify Floorp `sp_dc` (`BrowserSession`). Bot-check errors stop retries and show Settings guidance; never log contents/paths. Backup excludes `secrets/`. **PO tokens:** not bundled — investigate separately if bot-check persists with valid cookies. |
| Batch YouTube | Unmatched rows; threshold = **`settings.youtubeBatchMinScore`** (default **0.85**, slider in Settings + detail). Search **fallbacks keep trying until best ≥ minScore**. Same button **stops** an in-flight batch. Status on `youtubeStatus` / `youtubeBatchRunning`. |
| Portable transfer | Export/import `playlists.json` + `manual_links.json` to/from **Music library roots** (not `Slotify/`). Cold start: app-private playlists win; else Music-root portable file is loaded once and copied into app data. Pins merged portable → app. |
| Android pickers | **SAF-first (2026-11-22):** Link file / JSON open with `EXTRA_INITIAL_URI` inside a **persisted Music tree** (`ACTION_OPEN_DOCUMENT_TREE` once → `takePersistableUriPermission` → `SafMusic` prefs). Document resolution: real path if `primary:`/MediaStore yields one, else **keep `content://`** (no forced copy into Slotify). `AndroidAudioPlayer` + `AndroidLibraryScanner.readTrack` accept content URIs; matcher uses `LocalTrack.nameForFilenameParse` (`displayPath` for SAF). Match still pins by `filePath` (path or content URI). **Write access (user EPERM 2026-11-23):** `READ_MEDIA_AUDIO` is not enough for `File` writes under `/sdcard/Music` (yt-dlp / promote). Manifest declares `MANAGE_EXTERNAL_STORAGE` (+ `WRITE_EXTERNAL_STORAGE` maxSdk 28). On missing grant, app opens **All files access** Settings (`requestSharedMusicWriteAccess`); download error tells the user to enable it and retry. |
| Symlink staging | **Desktop only** (`supportsSymlinkStaging()`). Stage matched playlist files as symlinks into Slotify for phone copy (`cp -L` / rsync `-L`). UI hidden on Android. |
| Playlist trash | Soft-delete: mark → trash → restore or empty. Empty-trash can delete audio **only** if no remaining playlist references the path (`trashOnlyAudioPaths`). |
| Row marks | Playlist + library: shared `cycleMark()` none → SKIP → DELETE → none. Playlist: survive rematch; SKIP out of queue; DELETE removed on “delete marked”. Library: `LocalTrack.mark`, re-applied by path after rescan; marked rows dimmed / excluded from queue. |

### Spotify import (important)

- **Paste URL** → `parseSpotifyPlaylistId` → `SpotifyEmbedSource` fetches  
  `https://open.spotify.com/embed/playlist/{id}` → parse `__NEXT_DATA__` → `entity.trackList`.  
  Public: no login. Private: attach Floorp `sp_dc` via `readBrowserSpDcCookie()`.
- **Public search:** Playlists tab free-text → `SpotifyPublicSearch` engines in order: **DuckDuckGo HTML → DDG Lite → Bing** (`site:open.spotify.com/playlist …`), plus bare-URL fallback; per-engine status (blocked/HTTP/empty), limit ~20, scrollable results. Import still uses the embed path. Not the Web API (free/dev 403/429). **Settings connect/PKCE UI removed** — URL paste + search only for discovery.
- **`get_access_token` is CDN-blocked** (Fastly “403 URL Blocked”). Embed `accessToken` is **not** accepted by `api.spotify.com` for free accounts (“user is not registered for this application”).
- OAuth Web API + free account + Development-mode app → **403**  
  `"Active premium subscription required for the owner of the app…"` — do not retry as if it were a token bug. (PKCE path largely unplugged from UI as of 0.1.x; leftover code/tests may remain.)
- Embed list caps ~**100** tracks; `?offset=` does not paginate.
- Refresh **merges** playlists (`replaceExisting=false`) so URL-imported lists survive. `mergePlaylists` = incoming wins by id, keeps non-overlapping existing.
- Redirect URI (exact): `http://127.0.0.1:43821/callback`  
  Scopes: `playlist-read-private playlist-read-collaborative`
- Floorp opens `Desktop.browse()` as an **unfocused background tab** — always print authorize URL to the terminal.

- **Naming convention (agreed direction, not fully built):** on-disk names `Artist - Title [- Version].<ext>` (sanitize path-illegal chars). Multi-format OK; index one logical track, many file candidates. Prefer flac → opus → mp3 → aac at play/match time when several exist. No re-encode by default.
- **Staging vs final (user, 2026-11-22):** under `Slotify/`, `downloads/` and `conversions/` hold temp/in-progress audio only. Finished working files at Slotify root. Purge staging is **manual**.
- **Multi-root libraries (user, 2026-11-22):** roots can be mixed-artist collections. Matcher scores across **all** `libraryRoots`. Overlapping roots must go through `distinctLibraryRoots` (see 0.0.3). Open work: **listen-to-confirm** UX (confidence chip alone is not enough).

### Floorp `sp_dc` (desktop)

- Profiles: `~/.config/floorp/` (active Path in `profiles.ini`, e.g. `zqjk64do.default-default`).
- `cookies.sqlite` **locked while browser runs** — copy `+ -wal`/`-shm` to temp first.
- Plaintext `moz_cookies.value`; `sp_dc` host `.spotify.com` (~210 chars). Skip NSS `v10`/`v11`/`v20`. Never log full cookie.
- Reader: `readBrowserSpDcCookie()` + `org.xerial:sqlite-jdbc` (desktopMain).

### Phone transfer (0.0.3)

1. Desktop: Settings → **Export playlists** → writes `playlists.json` + `manual_links.json` to Music root (e.g. `~/Music/`). Saving playlists also best-effort mirrors to Music root.
2. Copy audio (optionally after **Stage playlist files as links** with `cp -L` / rsync `-L`) + those JSON files onto the phone under `/sdcard/Music/`.
3. Android: Settings → **Import playlists** (or cold start with empty app data). Portable pins remapped `…/Music/…` → `/sdcard/Music/…`, then rematch.
4. Raw `/sdcard/…/*.json` often **blocked** by scoped storage → use **Pick file…** (SAF). Filename field also accepts `content://` and resolves `/sdcard` ↔ `/storage/emulated/0` aliases when readable.

---

## Feature map (0.0.x → 0.1.4)

| Area | Behavior |
|------|----------|
| Playlists tab | URL paste + clipboard; public search (DDG→Bing); Refresh (OAuth merge); mark → trash; trash always visible + empty; play/stop cards. |
| Playlist detail | Single LazyColumn (To be sourced + Matched). Filter. Row marks. **`LinkFileDialog`** (search/re-match path). **After Link file succeeds:** same-directory siblings auto-pin to **unmatched, non-held rows of that playlist only** (title+artist gate; toast `+N nearby track(s)`). Find on YouTube / batch (tunable min score, stop button). **Hold 5s / swipe** → redo. Swipe **unsourced** row left → confirm → remove from playlist. **% badge tap = pin** (Linked chip gone). Confidence chip not a one-click play. |
| Library tab | Search; **Find current** (player-bar title tap jumps here + scrolls to playing row); highlight/grey played; **m/s/d** mark chips; **+** add-to-playlist (create/append, pinned conf 1.0). Auto-follow: tap playing title locks, drag releases. |
| Settings | URL import; roots + scan; **batch min-score slider**; **YouTube cookies.txt import** (private store); Music export/import + desktop symlink stage; JSON pick/path; **Discogs personal token** (optional, app-private `settings.json` — never commit); **Legal disclaimer**; About. **No** Spotify connection / browser-session probe / PKCE await. Persistent **Last error**. |
| Playback | Four modes + played set (in-memory) + artist blocks; resume from `playback.json`; row tap starts **that** row (saved resume is header-only). Marks skip/delete out of queue. Corrupt file → quarantine + To be sourced + hold. |
| Cover art | `CoverBackdrop` behind list regions only (headers plain). Embedded art only (opus parser / jaudiotagger / MediaMetadataRetriever); **never** fetch/generate a substitute. 6-entry LRU. Android `content://` supported. |
| Rename / heal | One-at-a-time editable rename walk (primary artist conservative); live pins kept; healed rows rematch immediately; broken paths → unsourced + held. |
| Headless CLI | `./gradlew :composeApp:populatePlaylist --args="<spotify-url>"` → embed import + scan + match. |

Design docs: `specs/2026-11-23-*.md`, `reports/artist-shuffle.md`, `reports/cover-art-backdrop.md` (implementation plans deleted after delivery).

---

## Open work

`bugs.txt` **retired 2026-11-27** (user: list is done — file deleted, was never committed).

### Redesign workstream (authoritative task series — restart numbering here)

Spec: **`specs/2026-12-12-modular-rust-sqlite-redesign.md`**.  
Strategy (user): progressive extraction → small coordinator; SQLite exclusive operational store via Rust; JSON sidecars stay recovery-only; delete obsolete JSON after cutover. **No** MVI / DI / nav lib / new KMP targets. **HOLD after every GATE** before the next task.

**Done on `0.5.1` / cut into `0.5.2` (do not redo):** schema + one-off `migrateJsonToSqlite` (JSON → `slotify-migrated.db`, counts verified); extractions: PlaybackQueue, PlaybackController, LibraryScanService, MatchService, PathRebindService, FixNamesService, AlbumPolicyService, AppModels, TrackCurationService (`metadata/`), PlaylistIoService, LinkFileService, PlaylistTrashService, MetaplaySessionService, PlaylistRowService. AppState **~3161** LOC (was 6742). `desktopTest` green after each slice. **Post-cut / 0.5.2:** TrackPanelService, PlaybackFailureService, **AppCoordinator rename** (shell ~2494 LOC), **dynamic balancing** under `loudness/` (routing + Android/Linux wiring); **master `setVolume` stays on AppCoordinator**. Backfill / playlist means still on AppCoordinator (optional further extract).

**Remaining series — status as of 2026-12-13 (workstation move):**

| ID | Task | Status / notes |
|----|------|----------------|
| **T1** | Continue shrink: panel/browse helpers + seed artists + fill-empty out of AppState | **DONE** |
| **T2** | Extract volume/loudness from AppState | **DONE** |
| **T3** | Extract YouTube fetch façades + cookies section | **DONE** (thin wrappers) |
| **T4** | Extract playback-failure / quarantine / file-ops block | **DONE** (`PlaybackFailureService`) |
| **T5** | Shrink remaining AppState → **`AppCoordinator`** rename | **DONE** |
| **T6** | GATE: `desktopTest` green + UI uses façades only | **DONE** (HOLD lifted) |
| **T7** | Rust `engine/` + `slotify-db` PoC (rusqlite, schema v1) | **DONE** — `cargo test` green |
| **T8** | UniFFI wiring — desktop + Android `.so` smoke | **DONE** (manual uniffi-gen; Gobley plugins fail AGP KMP) |
| **T9** | GATE: local_tracks round-trip + baselines | **DONE** — settings stay `settings.json` (rule 43) |
| **T10** | Repositories: library → playlists/pins | **DONE** |
| **T11** | Repositories: metadata+FTS → analysis → playback | **DONE** (typed loudness point I/O) |
| **T12** | **Cutover ON** — operational reads SQL only; JSON → `legacy_json/` | **DONE** (hard cutover + wipe/reimport verified) |
| **T13** | GATE: scan/match/play/edit/restart smoke both targets | **DONE** (user smoke 1–6; Linux desktop) |
| **T14** | Sidecar outbox: enqueue in same txn as metadata writes | **DONE** — `put_track_metadata_with_sidecar`; Rule 41 not needed (sidecars stay JSON on purpose) |
| **T15** | Outbox drain worker: unique tmp, hash skip, retry | **DONE** — kill-between-commit **10/10**; **full sidecar backup is Settings-only** (user: never auto-run; incremental writes on every metadata edit). Startup/shutdown only **drain pending outbox** (crash recovery). |
| **T16** | Recovery: rebuild DB from `slotify-metadata.json` sidecars | **DONE** (`1693c40`) — Settings one-shot restore (confirm + 10s cancel); sidecar wins; report line; never auto-run. Recoverable fields documented in `SidecarRestore.kt` / spec §6.4–6.5. |
| **T17** | Benchmark-gated Rust hot paths only | **IRRELEVANT** — user 2026-12-13: skip; no merge gate on Rust hot paths for now. |
| **T18** | Delete obsolete JSON stores/shards/dual-writes | **DONE** — removed Convert-or-Quit gate, `JsonToSqliteMigrator`, desktop `MigrateJsonToSqlite` + Gradle task, `JsonToSqlConvertDialog`, shard API (`METADATA_DIR` / `metadataShardName` / `METADATA_SHARD_COUNT` / `MetadataDocument`). Startup **purges** leftover migration JSON (`legacy_json/`, `metadata/` shards, operational `*.json` in data dir). **Keeps** `settings.json`, music-dir sidecars, portable playlist/pin mirrors. All installs already on SQL. **MetaPlay (v3):** relational `metaplaylists` + `metaplaylist_members` + `metaplaylist_tracks` (no `payload_json` / no `app_documents` blob); schema rebuild drops legacy payload rows without import. |

**T14/T15 shipped shape (do not redo):**
- Rust: `SidecarEnqueue` / `put_track_metadata_with_sidecar` (one txn), `list_due_sidecar_outbox`, `fail_sidecar_outbox` (exp backoff, park after 8), `complete_sidecar_outbox`, `count_sidecar_outbox`.
- Kotlin: `metadata/SidecarOutboxDrain.kt` (`drainOnce` / `drainUntilIdle` / `refreshOutdatedSidecars` / `backupAndDrainSidecars`); `writeTextAtomicUnique` (pid+nanos tmp); `TrackMetadataWriter` enqueues same-txn then inline-drains.
- UI: **Settings → Sidecar backup** → `AppCoordinator.runFullSidecarBackup()` (user-initiated only).
- Green at move: `cargo test` **13/13**, `desktopTest`, `compileAndroidMain`.

**Still open (non-T-series, do not start without go-ahead):** T96 tracklist search; T2 fingerprint scan-rebind; T33/T34 (user-gated); metaplaylists typed members (still `payload_json`); browse/waveforms runtime still often `app_documents`.

**Package map (rule 33, reinforced):** playlists/match/IO/session services → `state/`. Art / album / sidecars / TrackMetadataWriter / **TrackCurationService** / **SidecarOutboxDrain** → `metadata/`. Playback → `playback/` + `state/PlaybackController`. Never park metadata under `data/`.

**Gotchas for the next session / workstation:**
- `PlaybackController` **must** stay declared **before** any `init` that launches coroutines using it (NPE otherwise).
- `metaplayManager` resolve lambdas use **local** methods on AppState (type-init cycle if they call `metaplaySession` during lazy create).
- One-off migrator **deleted (T18)** — no `migrateJsonToSqlite` Gradle task. In-app Convert-or-Quit **removed** (all installs on SQL). Startup **purges** leftover migration JSON in the data dir (not `settings.json`, not music-dir sidecars).
- **Sidecar reads = T16 only** (rule 44). Production reader is Settings → Restore (`restoreFromSidecars`). Do not reintroduce scan/play/art/zip `readDirectorySidecar` on hot paths. Incremental **write** via outbox + Settings backup stay.
- **Never** call `ensureLoudnessForTracks` from album/metadata **views** (ANR on phone) — playback / explicit Analyse only.
- **Android heap is ~256MB** regardless of 6GB device RAM — avoid multi‑MB JSON/base64 single allocations (sidecar art cap).
- **JNA Android:** AAR natives via `syncJnaAndroidNatives` only — do **not** put `@aar` on the runtime classpath (duplicate classes). Keep `verifyAndroidNatives` green on every APK.
- Untracked never-commit: `BuildInfo.kt`, `.mimocode/**`. **Do commit** `memory/` snapshot when updating for a move.
- Full sidecar backup **never** runs at startup — only Settings button + incremental outbox on edits. T16 restore is also Settings-only (confirm + 10s countdown).
- UniFFI: after FFI changes run `cargo run -p uniffi-gen -- engine/target/debug/libslotify_engine.so composeApp/src/commonMain/kotlin`. Generated Kotlin uses **camelCase** fields (`fileName`, `contentHash`).
- `env.sh` JAVA_HOME must match **this** host (this station: `jdk-21.0.13.1+2` — confirm `$JAVA_HOME/bin/java` exists after a move).
- Push is always the **user's job**.

### Closed from older bugs.txt (do not reopen as “open bugs”)

| Item | Status |
|------|--------|
| Linux resize / reflow | **Done** — dual path (AWT ComponentListener + X11 ConfigureNotify); **no timer poll**; never inset-adapt `setSize` (reversion if GUI shrinks). |
| Batch YT quality | **Done** (`75399a7` / T93) |
| Download status real filename | **Done** (`75399a7` / T94) |
| Public search rate-limit / scroll | **Done** (`75399a7` / T95) |
| Batch stop button | **Done** (`75399a7` / T97) |
| Link file cascade + Thai filename match + live status | **Done** (`fb645b0` / T98) — one playlist; filename-only sibling walk |
| Loudness limiter on device | **Done** (2026-11-28) — attach failed with a hand-built `Config.Builder` config (`AudioEffect: bad parameter value`); **null cfg (engine default) attaches**: `builtin OK control=true enabled=true` + limiter read-back + live threshold updates. User confirmed audible gain/threshold changes and meter on Infinix X6878. |
| Shared debug signing | **Done** (2026-11-28) — `androidApp/signing/debug.keystore` (committed **on purpose**; repo private; valid 2026–2056; same key the phone already trusts) + `signingConfigs` in `androidApp/build.gradle.kts`. Every workstation signs with one key → APKs install over each other, no uninstall, no data loss. **If the repo ever goes public: rotate the key first.** |

### Still open

- **Android SD card as library root — research only (user 2026-12-14):** 128GB secondary card is inaccessible. In-app folder picker **cannot see `/sdcard`** (that path is shared *internal* storage, not the card). **Do not “fix” the picker yet** — user is researching how to define the SD path (likely `/storage/<uuid>/…` or SAF tree). Settings already has Browse… + manual path + Volumes shortcut; `defaultLibraryRoots()` is still only `/sdcard/Music`. Wait for their chosen approach before implementing.
- **T96 tracklist search quality** (`word1 + word2` must-include; find user’s own playlists) — was on `bugs.txt`, not implemented.
- **T2 content-fingerprint reconnect**: size + head/tail hash per match; scan re-binds by fingerprint first. Play-failure path **done without** rebind (T19: skip + quarantine + delete/rename; user: fingerprints don't fetch a missing file). (Scan-side rebind still designed, not built.)
- **T33** album re-search after reject + discography-sourced album names (for future library filters) — **do not start until user says so**.
- **T34** whole-album tracklist backfill (discography → album tracks → offer sourcing the rest) — **do not start until user says so**.
- Android: **token storage still in-memory** if any PKCE path is revived; launcher icon from `graphics/slotify.png`.
- Android YouTube / SAF Link / phone transfer / batch / **Link file siblings on device** — **device-proven only if the user says so**; still treat as smoke-test territory. Debug APK ~**66MB**; release → ABI splits/AAB. Free `yt-dlp-android` has no curl-cffi. Sibling fill skips `content://` (no FS directory).
- **Already-downloaded** YouTube files (pre-Spotify-naming) may still have wrong titles/tags — re-fetch or re-link.
- Played set is **in-memory only** (spec: restart clears) — if user wants persistence, that’s a product change.
- Listen-to-confirm UX for fuzzy matches; multi-format play preference (flac→opus→…).
- YouTube **PO tokens** not integrated (yt-dlp-android 2.0.2) — investigate only if cookies.txt is insufficient.
- YouTube cookies **UX/privacy copy** (dedicated account wording / optional in-app login) — parked; import path already works.

---

## Commands (project root)

```bash
source env.sh   # FIRST — $JAVA_HOME/bin/java must exist on this host (see Machine-specific)
./run.sh                          # desktop
SLOTIFY_DEMO=1 ./run.sh           # demo fixtures
./gradlew :composeApp:compileKotlinDesktop --console=plain
./gradlew :composeApp:desktopTest --console=plain
./gradlew :composeApp:compileAndroidMain --console=plain
./gradlew :androidApp:assembleDebug --console=plain
# → androidApp/build/outputs/apk/debug/androidApp-debug.apk
./gradlew :composeApp:populatePlaylist --args="https://open.spotify.com/playlist/…" --console=plain
# Dynamics attach diagnostics (after install + play a track):
adb logcat -s SlotifyDyn:I
```

- Long GUI/build runs: **detach** (`setsid nohup … > /tmp/log 2>&1 < /dev/null &`). Aborted blocking polls kill the run.
- Audio tests: `SLOTIFY_AUDIO_TESTS=1` (silent by default).
- Regenerate demo: `scripts/make-demo-fixtures.sh` → `~/slotify-demo-music/`.
- Parachord reference (MIT):  
  `git clone --depth 1 https://github.com/Parachord/parachord-mobile /tmp/parachord-mobile`  
  (`/tmp` wipes between sessions.)

---

## Machine-specific (may differ per host)

- Original authoring host: Manjaro x86_64, KDE Wayland; Floorp; ffmpeg n9.0.1; yt-dlp 2026.08.19; VLC 3.0.23.
- Previous host (CachyOS): yt-dlp 2026.08.19, ffmpeg n9.0.2, libvlc 3.0.23 + `vlc-plugins-base`. JDK 21 at `~/tools/jdk-21.0.13+9`; Android SDK at `~/tools/android-sdk` with `platforms;android-37.0` + `build-tools;35.0.0`.
- This host (re-measured 2026-12-14): **KDE KWin Wayland**. JDK **`~/tools/jdk-21.0.13.1+2`** (`env.sh` probes `+2` then `+9`). Always confirm `$JAVA_HOME/bin/java` exists after a station switch. Android SDK `~/tools/android-sdk` with `platforms;android-37.0`. Branch **`0.6.0`**. APK ~66MB (yt-dlp/ffmpeg natives) — **rebuild after pull**; last on-disk APK may predate tip.
- Library: `/home/owner/Music` (~98 files post-whitelist on original host; 40 `.m4a` excluded by design). Android default root `/sdcard/Music` (single path — do not also add `/storage/emulated/0/Music` or files double-count before canonicalization).

Do **not** commit: `spotify-app.txt`, `~/.local/share/slotify/*` / Android `filesDir` JSON, cookies, Client IDs in notes if avoidable (Client ID in Settings is public-ish for PKCE but still machine state). The **shared debug keystore** (`androidApp/signing/debug.keystore`, passwords in `androidApp/build.gradle.kts`) **is committed on purpose** (user 2026-11-28, repo private) so all workstations sign identically — **rotate it before the repo ever goes public**. Do **not** commit a **release** keystore without asking.

---

## Attribution

Matcher + Spotify client pieces ported from [Parachord](https://github.com/Parachord/parachord-mobile) (MIT), © Jason Herskowitz — see file headers.

---

## MiMoCode / `.mimocode` on a new machine

`.mimocode/` is **local agent tooling**, not app source. `node_modules/` is gitignored (~58MB). To rebuild:

```bash
cd slotify/.mimocode   # or mkdir -p .mimocode && cd .mimocode
npm install            # restores @mimo-ai/plugin from package.json / package-lock.json
```

- Declared dep: **`@mimo-ai/plugin`** (see `.mimocode/package.json`).
- `.cron-lock` and `node_modules/` are machine-local — ignore or delete; do not commit.
- After install, run MiMoCode from the project root as usual.

### Station switch — project memory **does** follow the repo

A full memory snapshot lives in-repo under **`memory/`** (see `memory/README.md`). Snapshot as of **2026-12-12** / branch **`0.5.1` @ `03395f3`** (T14 extractions + this handover): project `MEMORY*.md`, session checkpoint/notes, global rules.

On the other machine, after clone/pull:

```bash
SLOTIFY=<path-to-repo>
MEM=~/.local/share/mimocode/memory
PID=38612d39-061e-4c67-9e4d-1b1bcfd9957d
mkdir -p "$MEM/projects/$PID" "$MEM/global"
cp -a "$SLOTIFY/memory/projects/$PID/." "$MEM/projects/$PID/"
cp -a "$SLOTIFY/memory/global/MEMORY.md" "$MEM/global/MEMORY.md"
```

Then start MiMoCode from the project root. **Remaining work:** this file’s **Redesign workstream** (T1–T16 + T18 done; T17 irrelevant — recreate only non-T open items). Live memory under `…/mimocode/memory/` may be newer between moves — on a shared home dir prefer live files; when only the repo is copied, restore from `memory/`.

If `npm install` fails offline: use the lockfile’s resolved tarball URL or reinstall the plugin package version above only.
