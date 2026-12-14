# Slotify — development handoff

**Branch:** `0.6.2` · **VERSION:** `0.6.2` · Remote: `https://github.com/MichaelPNolan/slotify.git`  
Older lines and full history live in git / portable `memory/` — not here. Push is the user’s job.

## Setup

```bash
cd <slotify>
git pull --ff-only
source env.sh              # JAVA_HOME must exist on this host (probes jdk-21.0.13.1+2 then +9)
source "$HOME/.cargo/env"
./gradlew :composeApp:desktopTest --console=plain
./gradlew :androidApp:slotifyApk --console=plain
# → slotify.apk + androidApp/build/outputs/apk/debug/androidApp-debug.apk
adb install -r androidApp/build/outputs/apk/debug/androidApp-debug.apk
```

Rebuild the APK after any pull — an old APK is stale.

## Phase

**Rust DSP hardening + Wikipedia artist browse.** Redesign T1–T18 is done (T17 irrelevant). Large SD-card library (`/storage/<uuid>/…`) smoke-tested. User-verified desktop RUST dynamics on stereo opus 48kHz (makeup/limit audible, GR meter readable). No open task list.

## Recent commits (`0.6.2`)

| Commit | What |
|--------|------|
| _(this commit)_ | **DSP RT/mono-stereo + Wikipedia bio.** i16 stack scratch (no heap in audio callback); `sdp_sync_global_params` `try_lock` so audio never blocks on Kotlin; `sdp_gain_reduction_db` atomic snapshot (no race with `process`). **Mono/stereo only** — `sdp_create` rejects ch>2; VLC `Open` requires 1–2 ch (host downmix/bypass). Envelope attack `max` / release `min` on shared peak. Wikipedia: Depeche Mode lead (`English electronic band`) scores; `fetch()` returns `ProviderFetch.artistBio`; never replace a real bio with a photo-only hit; per-source try/catch so Last.fm cannot abort Wikipedia. |
| `45cf6fa` | **Rust dynamics engine** (`slotify-dynamic-processor`) + VLC `slotify_dynamics` filter. Attach: `NativeDiscovery()` **before** `VLC_PLUGIN_PATH` + `libvlc_new` (order is load-bearing). Open accepts aout format (`i_cat` unused). GR meter 12dB + atomic snapshot. Envelope attack `max` / release `min`. Quit `exitProcess(0)`. |
| `9c60d18` | Album reject = ban list in UI (not boolean status); LRCLIB first for lyrics; Android browse_art ≤50KB uniform scale + shutdown sweep; top-bar quit confirm → graceful drain. |
| `e8147bb` | **Scan sidecar enrich for new files only** (existing rows stay SQL-only). Settings **Browse…** folder picker for library roots; picker climbs to `/storage` + **Volumes** shortcut for SD cards. `findByFingerprint` prefers a **live** path so internal → SD moves rebind. |
| `9f95209` | **Cut 0.6.0** — VERSION + user-agents `Slotify/0.6.0`. |
| `7ea6d43` | Mode toasts replace immediately; MetaPlay dynamics label (`sessionLabel`); delete-marked removes SQL rows; MetaPlay rows show `Artist · Album`; Artists browse cache survives tab switches; `artistLocked` single-credit store; graceful shutdown drains sidecar outbox + `flush()` WAL checkpoint. |
| `ed6b704` | **T18** — Convert-or-Quit / migrators / shard API deleted; migration JSON purged at startup; **relational MetaPlay** (header + members + tracks, no JSON document). |

## Hard rules (short)

- **Push = user** unless they explicitly say push in-session. Never stage `BuildInfo.kt` / `.mimocode/**`.
- **Rust DSP (`engine/slotify-dynamic-processor`):** mono/stereo only (reject ch>2). No heap in `sdp_process_*`. Audio `sdp_sync_global_params` is `try_lock` only. GR UI reads atomics (`sdp_gain_reduction_db` / `sdp_last_gain_reduction_db`).
- **VLC attach:** `NativeDiscovery().discover()` **before** `VLC_PLUGIN_PATH` setenv + `libvlc_new`. RUST attach = `var_Set` on media-player + `:audio-filter=slotify_dynamics`. Plugin install: `make -C engine/slotify-dynamic-processor/vlc install` (includes `vlc-cache-gen`).
- **Wikipedia artist bio/photo:** structured REST summary + media-list + Commons `imageinfo` only (no HTML scrape). Exact title first; never drop a bio for a photo-only score win. Per-source errors isolated in `fetchArtistLookup`.
- **Sidecar reads:** scan enrich for **new files only** + Settings T16 restore. Not on play/UI hot paths.
- **Loudness:** never from album/metadata views (ANR) — playback / explicit Analyse only.
- **Android heap ~256MB** — no multi‑MB single JSON/base64 allocs (sidecar art cap).
- **JNA:** AAR natives via `syncJnaAndroidNatives` only; `verifyAndroidNatives` on every APK.
- **No niri window-shrink** work unless user reopens (rule 14).
- **SD card research:** picker left as-is; user defining path scheme (see session notes). Typical root: `/storage/<uuid>/Music`.
- `env.sh` JAVA_HOME: confirm `$JAVA_HOME/bin/java` after a station switch.
