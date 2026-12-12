Topic: Slotify — dead ends index extracted from MEMORY.md for budget (user rejections + failed approaches)

# Dead ends
_Extracted from project MEMORY.md ## Discovered durable knowledge → Dead ends. Read before proposing any of these again._

- Spotify Web API free/dev app → 403 premium-required; `/v1/search` → 429 quota; `open.spotify.com/search` HTML → no SSR ids. Prefer embed import + DDG/Bing HTML search.
- First adaptive `Main.kt` API (`LocalWindow` + named `minimumSize`) — does not compile on CMP 1.12.2.
- Portrait phone shell (412×892 open, 420dp max) — user rejected as undersized corner box; full-window layout restored.
- Single-module `com.android.application` + KMP without AGP 9 bypass flags — fails; use KMP library plugin + app shell.
- Immediate trash/hard-delete from playlist detail — user called it dangerous; use list Mark → trash → Empty trash.
- Full library rescan after each YT download — too slow; single-file index + pin.
- Using playlist name as default YT artist — user rejected even when one artist dominates the playlist.
- Phone parity via exported `match`, music-folder copy, or search-import alone — rematch rebuilds pins+fuzzy; `manual_links.json` must travel.
- Solving Slotify tile fill via niri `window-rule` or researching niri docs — user rejected (project rule 10).
- Silencing Gradle/Kotlin warnings — user rejected (project rule 11).
- `org.jetbrains.compose.material3:material3:1.12.2` — does not exist (use 1.9.0).
- AWT-only clipboard read on this host — empty; use `wl-paste`.
- Scraping `open.spotify.com/search` HTML for playlist ids — no SSR ids (JS-rendered web player).
- Routing track-row play through `togglePlaylistPlay` — always resumed the paused queue instead of the clicked track (fixed: split playPlaylist vs toggle + row-0 `useSavedProgress`).
- **Linux window resize / progressive shrink (user, 2026-11-25 parked → 2026-11-27 reopened + verified fix):** two-way AWT↔`windowState` → stepwise shrink. Event-only (`cb2e936`) left a **1100×740 box in a larger niri tile**. Timer/heartbeat geometry polls = user rejection (“sounds like the bug returning”). **Working:** event-driven X11 `ConfigureNotify` (`XNextEvent`) + AWT ComponentListener; grow **and** shrink; **ignore cfg ~250ms after our `setSize`** so X-client (outer−insets) echo cannot shrink niri; optional `XGetGeometry` re-read as truth. **Dead ends / reversion traps:** (a) writing `windowState` from the side channel; (b) heartbeat/timer polls; (c) adopting raw ConfigureNotify client size into `setSize` (inset shrink loop); (d) ±inset “correction” that walks the OS window; (e) removing X11 adopt entirely (niri stuck at soft-open); (f) **`MAX_INSET_LIKE_PX=64` skip band (2026-12-01 regression, user “5th time”)** — treated real tile shrinks ≤64px as inset noise; (g) X11 parent/frame walk (niri is Wayland). User-verified 2026-11-27: “worked perfectly, resized up and down.” See project MEMORY ## Architecture decisions → Window sizing. Rule 14.
- **Full MD5 of every file to verify a disk copy (user 2026-12-01):** “too overthinking it — go directory by directory.” Prefer simple missing-dir/file lists over checksum audits.
- **Stripping bare “Official Audio” from titles (user 2026-12-01):** only **bracketed** `(Official)` / `(Official Audio)` / `(Audio)` — unbracketed words may be legitimate title text.
- **Batch YT first-non-empty search only:** returning the first fallback query with any hits never merges later phrasings that might clear the min score — use score-aware merge (`searchUntilScore`) when threshold-gated (T93, 2026-11-25; fixed in `75399a7`).
- **ExoPlayer / “Out of Scope” framing for eliminated requirements (user 2026-12-06):** never list ExoPlayer (unused, unwanted) or already-eliminated goals (e.g. single metadata write path) as future/out-of-scope — delete those plan sections instead.
- **Re-importing legacy `metadata.json` over shards every launch (fixed 2026-12-06):** clobbered curated edits; migrate is merge-fill-missing only, then delete legacy.
- **Reading sidecar on every get when shard already has the row:** sidecar is fallback on **miss only**; writes always dual-store with the same timestamp.
- **Backdrop preferring stale sidecar/embedded bytes over a newly fetched `artworkUrl`:** download current URL first; `.cover.jpg` overwrite; order sidecar → fetched cache → embedded.
- **Tag-overwrite seed “upgrade” when stored==remote (user 2026-12-08, LMLY):** never write file tags into JSON after a JSON row exists (rule 35). Seed only when JSON artist empty. Manual edit may write JSON→tags only.
- **Taking Wikipedia exact/first-search hit without music scoring (Cake dessert / Jill Scott footballer):** score toward band/singer/musician/DJ.
- **Reading reject/lock/embed via remote key only after supersession:** use `getMetaForRow` / `putMetaForRow`.
- **Restoring landofoz / `third_party/musicmeta` after 2026-12-08 delete (user):** regressions fix only in `metadata/`; TMT tests already ported to `commonTest`.
- **Chasing “old sidecar / still-migrating metadata.json” as root cause (user 2026-12-07):** dual-store same-ts newer-wins; migration removed — do not re-investigate sidecar age.
- **Analysing the playing track for loudness before play (user 2026-12-08):** skip current; analyse **next 10** only; missing chip → neutral.
- **MediaPlayer `setDataSource` sync on Main when already on Main (fixed `1b0e0b4`):** always `mainHandler.post`; do not “optimize” back to inline run.
- **Dumping TrackMetadataWriter / dual-store logic into AppState, or inventing write-function variants (user 2026-12-08):** sole path = `metadata/TrackMetadataWriter.write` / `fillBlankFields`.
- **Parking metadata under `data/` (user 2026-12-08):** playlists stay non-metadata in `data/`; everything metadata lives in `metadata/`.
- **Splitting artist credits on `&`/`and`; pre-armed `ignoreXUntilMs`; unthrottled 2×/file scan status; blocking Main with dual-store/art HTTP; sync seed/grouping/migrate-on-get; `writeShard` under MetadataStore lock; per-track nested `remoteArtistForPath` during browse grouping** (see MEMORY.md dead-ends pointer).
- **Seed/“upgrade” JSON artist from file tags when JSON already has a value (user 2026-12-08, banned):** e.g. `stored==remote && tags!=stored` wrote `9821huihui` over `Jackson Wang` on reboot (LMLY). Tags fill **empty only** (`canSeedArtistFromTags`); changed tags are not a new track.
- **Re-introducing legacy `metadata.json` migration or one-shot key upgrade as a repeating background job (user):** one-shot supersession only; never re-import monolith over shards every launch.
- **Full-library `filter`+`shuffled()` / per-pick `resolveSymlinkTarget` to build Radio’s 10-track Up Next floor (user 2026-12-09 — banned; use `pickUpNextTracks` O(k) in `e4f9d84`).**
- **Marking tracks played while assembling Up Next (user — mark only in `playAt`/`playLogAt`).**
- **`radioProgressLabel(0,0)` as permanent `0/0 ready` status (use `preparing Up Next…` until the lookahead window has tracks).**
- **Restoring multi-key metadata storage after canonical supersession (user 2026-12-08 — banned):** durable key is **`lib:<symlink-resolved path>`** once matched; `Matcher.trackKey` / panel `title|artist` are bootstrap+match only, never storage after match. One-shot `upgradeSupersededMetadataKeys` folds+deletes old keys. Reject/lock/embed/edit must use `getMetaForRow`/`putMetaForRow` (or `getMetaForTrack`) — not a remote/panel key read. Do not reintroduce multi-key mirrors or permanent field-level merge-on-read.
- **Re-reading/writing metadata via remote `Matcher.trackKey` or panel `title|artist` after a file is matched (post-supersession null/silent-return class — reject album, lock, embed):** always the row façade → canonical storage key.
