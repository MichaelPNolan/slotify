Topic: Slotify — stable HANDOFF/product rules (extracted from MEMORY.md ## Rules)

# Spillover: stable rules
_Extracted from MEMORY.md ## Rules (over budget). Project-durable; not the current ANR/Main-thread focus._

From HANDOFF.md (project-durable):

3. **Never propose Spotify Premium workarounds.** User owns their music; will not subscribe.
4. **Spotify = metadata only.** Never fetch Spotify audio.
5. **Audio extension whitelist** (pinned in tests): `aac, mp3, mp4, **m4a**, flac, wav, aif, aiff, opus` (`m4a` added 2026-12-01 so `/Music/backup` clones index — Howard Jones was all `.m4a`). Skip hidden files **and** hidden dirs; **always skip AppleDouble `._*`** even when `skipHidden=false` (Android scan) — next scan drops any already-indexed `._*` rows.
6. **YouTube downloads: opus stream copy, never re-encode.**
7. **Volume control always visible** on every tab.
8. Keep instructions copy-pasteable; surface errors where the user sees them (Settings → Last error, terminal stack traces via adapters).
9. **Keep unused functions** until new replacements are written — do not purge old helpers mid-change (user, 2026-11-22).
17. **Non-destructive external collections + symlink safety** (user, 2026-11-29): pre-existing music collections (files outside `defaultSlotifyMusicDir()`) are never renamed or written to — fix-names scans only the Slotify folder + subdirs; fetched metadata/artwork for those files goes to a per-directory **`slotify-metadata.json`** sidecar. Art mux **never writes through symlinks** and **never overwrites existing embedded art**. Finished downloads **promote into the Slotify folder**; `downloads/` is staging only.
18. **No spaces in zip export filenames** (user, 2026-11-30): `sanitizeBackupName` → `_` (shells show spaces as `\ `). The real playlist title lives only in `playlist.json`; import always uses that name, never the zip filename.
19. **No Spotify track identity in stored track data** (user, 2026-11-30): embed + OAuth importers never write track/artist `id`/`uri` (`spotify:track:…`). `Matcher.trackKey` **ignores any `spotify:` URI` (legacy JSON may still carry it → key is `title|artists`). Bare non-Spotify `id` with `uri==null` (YouTube video id) still keys. Do not rewrite existing JSON to strip fields. File identity = content **`TrackFingerprint`**, not a remote id.
20. **Lyrics fetch is user-driven only** (user, 2026-11-29): never auto-fetch lyrics because a track is playing — user opens **i** to fetch metadata. Inline player-bar line is display-only from `metadataStore`.
22. **Find empty fields is single-track only** (user, 2026-12-02): runs on the open info-panel track — **never** a whole-library/playlist batch.
23. **Thai tracks must not hit Western metadata APIs** (user, 2026-12-02): Thai Music Timeline only when `thaimusApiKey` set; otherwise skip network (no Last.fm/MB/Deezer/etc. for Thai).
26. **Tags never overwrite visible metadata** (user 2026-12-03; **tightened 2026-12-08**; **re-verified in code 2026-12-09**): file tags / filename are read **only** when a track is first downloaded or imported **and** **no JSON metadata exists** yet (first creation). After any JSON row exists, tags **never** write into JSON — no seed “upgrade”, no scan/enrich overwrite of non-blank fields. Seed gate = `canSeedArtistFromTags` (JSON artist empty/Unknown only); the LMLY `stored==remote && tags!=stored` branch is **removed** — do not reintroduce. Filename may supply a missing artist only on first creation (`Artist - Title`). Manual edit may push JSON→file tags (`setMetadataArtist`); never the reverse after JSON exists. See MEMORY.md rule 35.
27. **Edit album must steer search immediately** (user 2026-12-03); Lock only prevents automated overwrite — not a gate on using the edited name as the query hint.
