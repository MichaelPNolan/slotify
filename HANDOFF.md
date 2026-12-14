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

**UI polish.** Redesign T1–T18 is done (T17 irrelevant). Large SD-card library (`/storage/<uuid>/…`) smoke-tested: radio playback + sidecar/tag metadata intact. No open task list.

## Recent commits (`0.6.2`)

| Commit | What |
|--------|------|
| `45cf6fa` | **Rust dynamics engine** (`slotify-dynamic-processor`) + VLC `slotify_dynamics` filter. Attach: `NativeDiscovery()` **before** `VLC_PLUGIN_PATH` + `libvlc_new` (order is load-bearing). Open accepts aout format (`i_cat` unused). GR meter 12dB + atomic snapshot. Envelope attack `max` / release `min`. Quit `exitProcess(0)`. |
| `9c60d18` | Album reject = ban list in UI (not boolean status); LRCLIB first for lyrics; Android browse_art ≤50KB uniform scale + shutdown sweep; top-bar quit confirm → graceful drain. |
| `e8147bb` | **Scan sidecar enrich for new files only** (existing rows stay SQL-only). Settings **Browse…** folder picker for library roots; picker climbs to `/storage` + **Volumes** shortcut for SD cards. `findByFingerprint` prefers a **live** path so internal → SD moves rebind. |
| `9f95209` | **Cut 0.6.0** — VERSION + user-agents `Slotify/0.6.0`. |
| `7ea6d43` | Mode toasts replace immediately; MetaPlay dynamics label (`sessionLabel`); delete-marked removes SQL rows; MetaPlay rows show `Artist · Album`; Artists browse cache survives tab switches; `artistLocked` single-credit store; graceful shutdown drains sidecar outbox + `flush()` WAL checkpoint. |
| `ed6b704` | **T18** — Convert-or-Quit / migrators / shard API deleted; migration JSON purged at startup; **relational MetaPlay** (header + members + tracks, no JSON document). |

## Hard rules (short)

- **Push = user.** Never stage `BuildInfo.kt` / `.mimocode/**`.
- **Sidecar reads:** scan enrich for **new files only** + Settings T16 restore. Not on play/UI hot paths.
- **Loudness:** never from album/metadata views (ANR) — playback / explicit Analyse only.
- **Android heap ~256MB** — no multi‑MB single JSON/base64 allocs (sidecar art cap).
- **JNA:** AAR natives via `syncJnaAndroidNatives` only; `verifyAndroidNatives` on every APK.
- **No niri window-shrink** work unless user reopens (rule 14).
- **SD card research:** picker left as-is; user defining path scheme (see session notes). Typical root: `/storage/<uuid>/Music`.
- `env.sh` JAVA_HOME: confirm `$JAVA_HOME/bin/java` after a station switch.
