# Slotify — development handoff

**Branch:** `0.6.3` · **VERSION:** `0.6.3` · Remote: `https://github.com/MichaelPNolan/slotify.git`  
Older lines and full history live in git / portable `memory/` — not here. Push is the user’s job.

**Portable memory (workstation move):** commit-updated tree is **`memory/`** in-repo (see `memory/README.md`). Snapshot **2026-12-14** on `0.6.2` — VLC attach, Rust DSP, Wikipedia bio, JSON→SQL cutover spillover. After `git pull` on another machine, copy **before the first session**:

```bash
SLOTIFY=<repo>
MEM=~/.local/share/mimocode/memory
PID=38612d39-061e-4c67-9e4d-1b1bcfd9957d   # this host’s project id
# or 112c93e6-6779-4ac0-9b35-23f4cdf61bd2  # other workstation id — same MEMORY*.md
mkdir -p "$MEM/projects/$PID" "$MEM/global"
cp -a "$SLOTIFY/memory/projects/$PID/." "$MEM/projects/$PID/"
cp -a "$SLOTIFY/memory/global/MEMORY.md" "$MEM/global/MEMORY.md"
```

Live files under `~/.local/share/mimocode/memory/` win if newer than the snapshot.

## Setup

```bash
cd <slotify>
git pull --ff-only
# First time on a machine: restore portable memory (see header block above)
source env.sh              # JAVA_HOME must exist on this host (probes jdk-21.0.13.1+2 then +9)
source "$HOME/.cargo/env"
./gradlew :composeApp:desktopTest --console=plain
./gradlew :androidApp:slotifyApk --console=plain
# → slotify.apk + androidApp/build/outputs/apk/debug/androidApp-debug.apk
adb install -r androidApp/build/outputs/apk/debug/androidApp-debug.apk
```

Rebuild the APK after any pull — an old APK is stale.

## Phase

**Redesign T1–T18 is done** — that workstream is closed. **Current phase (user 2026-12-14): Rust audio processing** via the custom **`slotify-dynamic-processor`** / `slotify_dynamics` plugin.

**How the plugin is hosted today:** Linux desktop = VLC audio-filter (`vlc/slotify_dynamics.c` + `libslotify_dynamic_processor.so`). **User-verified** on stereo opus 48kHz (makeup/limit audible, GR meter readable). **Do not break this Linux/VLC path.**

**Plan — in order:**

1. **Linux verify on this host:** test-build desktop here; confirm operational JSONs are deleted (only `settings.json` + directory audio sidecars remain); Rust `slotify_dynamics` via VLC still works (`FILTER_OPEN`→`PROCESS`).
2. **Android optional Rust mode (not a wholesale player replace):** keep **MediaPlayer + DynamicsProcessing as default/fallback**. When user enables **Rust Dynamic Balancing**, switch Android backend to **Media3 ExoPlayer** + custom `AudioProcessor` → existing `sdp_*` (same crate; **different linking only** — **no plugin edits**). True GR from Rust atomics (no `RECORD_AUDIO` for metering in Rust mode). Desktop/VLC unchanged. **Plan:** `reports/2026-12-14-rust-dynamics-android-optional.md` (revises Option C framing in `reports/2026-12-13-rust-audio-processing-proposal.md`). Research Media3 first inside that plan’s Phase 2.

Obsolete planning docs removed 2026-12-14: `plans/2026-11-27-loudness-balance.md`, `specs/2026-12-12-modular-rust-sqlite-redesign.md`.

## Recent commits (`0.6.3`)

| Commit | What |
|--------|------|
| `5b41d40` | ExoPlayer EOS `Completed` (radio stuck after track 1); Wikipedia review: word-boundary score, localBest bio, suffix cap, photo normalize/skip-spider, Wikidata P106 gate, transient HTTP ≠ not-found. |
| _(this commit)_ | **Portable `memory/` snapshot + HANDOFF restore** for the other workstation (2026-12-14, branch 0.6.2). Mirror live `MEMORY*.md` onto both project ids (`38612d39` + `112c93e6`); `memory/README.md` + this header document the copy-back. |
| `58f2212` | **DSP RT/mono-stereo + Wikipedia bio.** i16 stack scratch; `try_lock` global plan; atomic GR; mono/stereo only (`sdp_create`/VLC `Open` reject ch>2); envelope attack `max` / release `min`; Wikipedia `ProviderFetch.artistBio` + no photo-only bio wipe + per-source isolation. |
| `45cf6fa` | **Rust dynamics engine** (`slotify-dynamic-processor`) + VLC `slotify_dynamics` filter. Attach: `NativeDiscovery()` **before** `VLC_PLUGIN_PATH` + `libvlc_new` (order is load-bearing). Open accepts aout format (`i_cat` unused). GR meter 12dB + atomic snapshot. Envelope attack `max` / release `min`. Quit `exitProcess(0)`. |
| `9c60d18` | Album reject = ban list in UI (not boolean status); LRCLIB first for lyrics; Android browse_art ≤50KB uniform scale + shutdown sweep; top-bar quit confirm → graceful drain. |
| `e8147bb` | **Scan sidecar enrich for new files only** (existing rows stay SQL-only). Settings **Browse…** folder picker for library roots; picker climbs to `/storage` + **Volumes** shortcut for SD cards. `findByFingerprint` prefers a **live** path so internal → SD moves rebind. |
| `9f95209` | **Cut 0.6.0** — VERSION + user-agents `Slotify/0.6.0`. |
| `7ea6d43` | Mode toasts replace immediately; MetaPlay dynamics label (`sessionLabel`); delete-marked removes SQL rows; MetaPlay rows show `Artist · Album`; Artists browse cache survives tab switches; `artistLocked` single-credit store; graceful shutdown drains sidecar outbox + `flush()` WAL checkpoint. |
| `ed6b704` | **T18** — Convert-or-Quit / migrators / shard API deleted; migration JSON purged at startup; **relational MetaPlay** (header + members + tracks, no JSON document). |

## Hard rules (short)

- **Push = user** unless they explicitly say push in-session. Never stage `BuildInfo.kt` / `.mimocode/**`.
- **Rust DSP (`engine/slotify-dynamic-processor`):** mono/stereo only (reject ch>2). No heap in `sdp_process_*`. Audio `sdp_sync_global_params` is `try_lock` only. GR UI reads atomics (`sdp_gain_reduction_db` / `sdp_last_gain_reduction_db`). **Do not change the plugin crate for Android** — Android = different linking + host code only; never regress the working Linux/VLC path.
- **VLC attach (Linux — protect this):** `NativeDiscovery().discover()` **before** `VLC_PLUGIN_PATH` setenv + `libvlc_new`. RUST attach = `var_Set` on media-player + `:audio-filter=slotify_dynamics`. Plugin install: `make -C engine/slotify-dynamic-processor/vlc install` (includes `vlc-cache-gen`).
- **Wikipedia artist bio/photo:** structured REST summary + media-list + Commons `imageinfo` only (no HTML scrape). Exact title first; never drop a bio for a photo-only score win. Per-source errors isolated in `fetchArtistLookup`.
- **Sidecar reads:** scan enrich for **new files only** + Settings T16 restore. Not on play/UI hot paths.
- **Loudness:** never from album/metadata views (ANR) — playback / explicit Analyse only.
- **Android heap ~256MB** — no multi‑MB single JSON/base64 allocs (sidecar art cap).
- **JNA:** AAR natives via `syncJnaAndroidNatives` only; `verifyAndroidNatives` on every APK.
- **No niri window-shrink** work unless user reopens (rule 14).
- **SD card research:** picker left as-is; user defining path scheme (see session notes). Typical root: `/storage/<uuid>/Music`.
- `env.sh` JAVA_HOME: confirm `$JAVA_HOME/bin/java` after a station switch.
