# Revised proposal: Rust Dynamic Balancing as an optional Android mode

**Date:** 2026-12-14 · **Branch:** `0.6.2` · **Status:** integration plan only — **no source changes**  
**Supersedes:** Android “replace MediaPlayer” framing in `reports/2026-12-13-rust-audio-processing-proposal.md` §3.1 Option C (that doc remains for offline loudness/waveform research).  
**Related:** HANDOFF Phase · `engine/slotify-dynamic-processor` (unchanged for this work)

---

## 0. Goal (user requirements)

Make **Rust Dynamic Balancing** an **optional, self-contained Android playback mode**:

| # | Requirement |
|---|-------------|
| 1 | **Default:** keep existing `AndroidAudioPlayer` + OS `DynamicsProcessing` when Rust is **disabled**. |
| 2 | **Optional Rust mode:** when user enables Rust Dynamic Balancing, Android switches playback backend to **Media3 ExoPlayer** and feeds decoded PCM into the **existing** Rust DSP via a custom `AudioProcessor`. |
| 3 | **Reuse Rust DSP** for makeup, compression, threshold limiting, GR metering — **no duplicate DSP in Kotlin**. |
| 4 | **Clean mode switch:** init, playback state, current track, position, play/pause preserved. |
| 5 | **Fallback:** existing player + dynamics stay; no removal / no unnecessary refactor. |
| 6 | **True GR from Rust** processing — not Android audio recording / output capture; drop `RECORD_AUDIO` **for metering** when Rust mode owns GR. |
| 7 | **Preserve** background/FG service/MediaSession multitasking; **desktop/VLC path unchanged**. |
| 8 | **Keep public `AudioPlayer` interface** so the rest of the app does not care which Android backend is active. |

**Before implementation:** inspect architecture (done below), produce this minimal-change plan, identify GR → UI path, verify `RECORD_AUDIO` dependencies (done below).

---

## 1. Current architecture (code as source of truth)

### 1.1 Public surface (keep)

```
AudioPlayer (commonMain)
  snapshot / events / load / play / pause / seekTo / setVolume
  setLoudnessCorrection / reapplyPendingCorrection
  dynamicsStatus / reductionMeter / stop / release
createAudioPlayer(): AudioPlayer   // expect/actual
```

- Desktop actual: `VlcAudioPlayer` — **untouched by this plan.**
- Android actual: `AndroidAudioPlayer` — **default and fallback.**
- Consumers: `AppCoordinator` holds `private val player: AudioPlayer = createAudioPlayer()` (fixed at construct today); `PlaybackController` only sees the interface; `reductionMeter` → volume-row bar (`VolumeControl`).

### 1.2 Android default path (keep as-is when Rust off)

| Piece | Role |
|-------|------|
| `AndroidAudioPlayer` | `android.media.MediaPlayer`; all calls on Main via `onPlayerThread` |
| `DynamicBalancingAndroid` | OS `DynamicsProcessing` (API 28+): input gain + limiter on session |
| `AndroidAudioPlayer.ensureMeter` | `Visualizer` PEAK_RMS → `gainReductionDb(peak, thr, ratio)` **estimate** → `reductionMeter` |
| `RECORD_AUDIO` | Manifest + `MainActivity` request — **only** for Visualizer metering |

Settings: `dynamicsEngine` `PLATFORM` (default) | `RUST`.  
Android Settings toggle for Rust is **hidden today** (`if (!usesAndroidDynamicsEngine())` in `SettingsScreen`); `notifyDynamicsEngine` on Android is a **no-op** with comment “ExoPlayer host is a later phase.”

### 1.3 Desktop RUST path (do not change)

`DynamicBalancingLinux` + VLC `:audio-filter=slotify_dynamics` → same crate.  
GR UI: JNA `sdp_last_gain_reduction_db()` poll (~50ms) into `reductionMeter`.  
**No Android work may alter VLC attach order, plugin `.c`, or Linux JNA load paths.**

### 1.4 Rust DSP C ABI (reuse as-is — no plugin crate edits)

From `include/slotify_dynamic_processor.h`:

| API | Use on Android |
|-----|----------------|
| `sdp_create` / `sdp_destroy` | One processor per ExoPlayer audio chain (mono/stereo only) |
| `sdp_process_i16` / `sdp_process_f32` | In-place PCM from Media3 `AudioProcessor` buffers |
| `sdp_set_params` / `sdp_sync_global_params` | Plan updates; audio thread `try_lock` only |
| `sdp_set_global_from_plan` | Same CorrectionPlan push as desktop JNA |
| `sdp_gain_reduction_db(p)` / `sdp_last_gain_reduction_db()` | **Lock-free UI GR** — no mic / no Visualizer |

Header already documents ExoPlayer `AudioProcessor` ByteBuffers + “no RECORD_AUDIO” for GR poll.

### 1.5 `RECORD_AUDIO` dependency audit

| Site | Needs RECORD_AUDIO? |
|------|---------------------|
| `AndroidAudioPlayer.ensureMeter` (Visualizer) | **Yes** (session/mix capture) |
| `MainActivity` permission launcher | Only to feed Visualizer |
| `AndroidManifest.xml` declaration | Same |
| Rust `sdp_*` GR poll | **No** — atomics in-process |
| Offline loudness / waveform | **No** |
| MediaProjection / AudioPlaybackCapture | **Not used; out of scope** |

**Conclusion:** `RECORD_AUDIO` exists **solely** for the PLATFORM limiter-bar estimate.  
- **RUST mode active:** skip Visualizer → **no metering permission needed** for GR.  
- **PLATFORM mode:** keep Visualizer + permission (fallback unchanged).  
Later (optional, separate go-ahead): gate permission request on “PLATFORM && limiter bar on” so pure-Rust users never see the prompt. Do **not** remove the permission from the manifest until PLATFORM metering is retired (user choice, not this plan).

### 1.6 Background / multitasking (preserve)

- `PlaybackService` FG service (`FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK`) — pins process; notification owned by `AndroidSystemMediaControls`.
- MediaSession / lock-screen / BT pause — wrap `AudioPlayer` callbacks; **backend-agnostic** if snapshot/events stay identical.
- Graceful shutdown, sidecar drain, loudness lookahead jobs — independent of which Android backend is active.

**Rule:** mode switch must not tear down `PlaybackService`/MediaSession ownership; only swap the engine behind `AudioPlayer`.

---

## 2. Design: optional mode, minimal change

### 2.1 One sentence

**When `dynamicsEngine == RUST` on Android, use Media3 ExoPlayer + custom `AudioProcessor` → existing `sdp_*`; otherwise keep today’s MediaPlayer + DynamicsProcessing unchanged.**

### 2.2 Layers (new vs untouched)

```
                    ┌─────────────────────────────────────┐
  App / UI /        │  AudioPlayer interface (UNCHANGED)  │
  PlaybackController│  snapshot, events, load/play/…      │
                    │  reductionMeter, dynamicsStatus     │
                    └──────────────┬──────────────────────┘
                                   │
                    ┌──────────────▼──────────────────────┐
  Android only      │ AndroidPlayerRouter (NEW, thin)     │
  (androidMain)     │  delegates to active backend        │
                    │  swap on dynamicsEngine change      │
                    └───────┬─────────────────┬───────────┘
                            │                 │
              PLATFORM (default)        RUST (optional)
                            │                 │
              AndroidAudioPlayer      ExoPlayerAudioPlayer (NEW)
              DynamicsProcessing      Media3 + SlotifyAudioProcessor
              Visualizer GR est.      sdp_* true GR (no RECORD_AUDIO)
                            │                 │
                            └────────┬────────┘
                                     │
                          libslotify_dynamic_processor.so
                          (same crate; Android link only)
```

| Component | Change |
|-----------|--------|
| `AudioPlayer` / `PlayerSnapshot` / `PlayerEvent` | **None** (doc comments only if needed) |
| `AndroidAudioPlayer` + `DynamicBalancingAndroid` | **None** for fallback behaviour (maybe extract shared helpers only if forced) |
| Desktop `VlcAudioPlayer` / `DynamicBalancingLinux` | **None** |
| Rust crate `slotify-dynamic-processor` | **None** (link/package only) |
| `createAudioPlayer()` Android | Return **router** that picks backend from settings |
| `ExoPlayerAudioPlayer` | **New** — implements `AudioPlayer` |
| `SlotifyAudioProcessor` | **New** — Media3 `AudioProcessor` → `sdp_process_*` |
| `DynamicBalancingAndroidRust` (name TBD) | **New** — JNA/`Native.load` of `sdp_set_global_from_plan` + GR poll (mirror Linux) |
| `SettingsScreen` | Show Rust toggle on **Android** (same switch as desktop) |
| `notifyDynamicsEngine` (android) | Set router mode + hot-swap if needed |
| Gradle | Cross-compile **cdylib** `libslotify_dynamic_processor.so` into `jniLibs` (alongside `slotify_engine`) |
| Manifest / MainActivity | Keep RECORD_AUDIO for PLATFORM; optional later gate (§1.5) |

### 2.3 Why a router (not rewriting `AppCoordinator`)

Today: `private val player: AudioPlayer = createAudioPlayer()` — one instance for process lifetime.

**Minimal options:**

| Option | Pros | Cons |
|--------|------|------|
| **A. Router/delegate (recommended)** | App still holds one `AudioPlayer`; router forwards to `MediaPlayerBackend` or `ExoPlayerBackend`; swap internals on settings change | Small new androidMain class; must forward all methods carefully |
| B. Recreate `player` in AppCoordinator | Clearer ownership | Touches coordinator field, re-wires PlaybackController, higher regression risk |
| C. Single class with both engines inside | One file | Bloats `AndroidAudioPlayer`; violates “don’t refactor working player” |

**Choose A** unless implementation shows router forwarding is messier than B.

### 2.4 Media3 ExoPlayer + custom AudioProcessor

**Stack (Android RUST mode only):**

```
MediaItem (file path / content URI)
  → Media3 ExoPlayer (decoder)
  → Rendering pipeline
  → SlotifyAudioProcessor (custom AudioProcessor in the audio sink chain)
       onInputBuffer / onQueueInputBuffer:
         sdp_sync_global_params (try_lock)
         sdp_process_i16 or sdp_process_f32 (in place)
         (GR published automatically inside process)
  → AudioTrack (device out)
```

**`SlotifyAudioProcessor` responsibilities (host-only, outside Rust crate):**

1. `configure(inputAudioFormat)` → if ch∉{1,2} **bypass** (or reject like VLC Open); `sdp_create(rate, ch, params)`.
2. `process(buffer)` → `sdp_process_*` in place; no heap in the audio path beyond Media3’s own buffers.
3. `setCorrectionPlan(...)` → `sdp_set_global_from_plan` (same numbers as desktop).
4. `reset` / `onDisabled` → `sdp_destroy`.
5. Expose GR for UI: either
   - **poll** `sdp_last_gain_reduction_db()` on a 50ms coroutine (same as VLC), or
   - poll `sdp_gain_reduction_db(handle)` if handle is retained on UI-safe side.

**Do not** reimplement makeup/compress/limit in Kotlin.  
**Do not** modify `processor.rs` / `c_api.rs` / VLC `.c` for Android.

**Gradle / packaging (linking only):**

- Extend `slotifyFfiBuildAndroid` (or sibling task) to  
  `cargo build -p slotify-dynamic-processor --release --target aarch64-linux-android,x86_64-linux-android`
- Copy `libslotify_dynamic_processor.so` into `jniLibs/{arm64-v8a,x86_64}/` next to `libslotify_engine.so`.
- Load via JNA `Native.load("slotify_dynamic_processor", …)` (Android already has official JNA AAR natives).
- Extend `verifyAndroidNatives` to assert the new `.so` ELF machine + PT_LOAD (same rules as engine).

### 2.5 GR → UI (requirement 6)

| Mode | `reductionMeter` source |
|------|-------------------------|
| PLATFORM | Existing Visualizer estimate (unchanged) |
| RUST | **Rust atomic GR** → normalize by `REDUCTION_METER_FULL_DB` (12 dB full-scale, same as desktop) → `StateFlow` 0..1 |

```
AudioProcessor (audio thread)          UI (main / Default)
  sdp_process_* 
    → publish AtomicU32 GR
                                       delay(50)
                                         sdp_last_gain_reduction_db()
                                         norm = (gr / 12).coerceIn(0, 1)
                                         _reductionMeter.value = norm
```

- **No** `Visualizer`, **no** `RECORD_AUDIO`, **no** mix capture in RUST mode.
- Settings `dynamicsStatus` can show live `GR x.x dB` like desktop (`VlcAudioPlayer.ensureGrPolling`).
- `VolumeControl` comment update: “Rust engine GR or Android Visualizer estimate.”

### 2.6 Clean mode switch (requirement 4)

**Trigger:** `AppCoordinator.updateSettings` when `dynamicsEngine` changes → `notifyDynamicsEngine(engine)` (implement Android actual).

**Switch algorithm (router):**

1. **Capture** from active backend: `path`, `positionMs`, `isPlaying` (from `snapshot`).
2. **Pause + release** old backend (`stop`/`release` semantics — free natives).
3. **Activate** new backend; `load(path, startPaused = !wasPlaying)`.
4. On prepared: `seekTo(positionMs)`; if `wasPlaying` → `play()` else stay paused.
5. **Re-push** last `CorrectionPlan` via `setLoudnessCorrection` (pending values live in each backend; router should keep a copy of last plan and re-apply after swap).
6. **Re-apply** master `setVolume`.
7. Emit same `PlayerSnapshot` shape so UI does not flash empty.

**Edge cases:**

| Case | Handling |
|------|----------|
| No track loaded | Just flip mode; no reload |
| Seek in flight | Cancel debounce; use captured position (or hold target if still valid) |
| Mid-prepare | Bump loadGen equivalent; ignore late errors from disposed backend |
| RUST selected but `.so` missing | Status line + **stay/fallback to PLATFORM** with explicit log (`SlotifyDyn`); do not silent-fail audio |
| Switch while Radio/lookahead running | Only swap player; loudness lookahead jobs unchanged |
| Lock-screen command during swap | Serialize swap on Main/player thread; drop or queue one command |

**Do not** change `PlaybackService` start/stop on swap.

### 2.7 Settings UX

- Reuse existing switch: show on **Android and desktop** (remove `if (!usesAndroidDynamicsEngine())` guard for the switch row; keep Android diagnostics section for PLATFORM).
- Copy when RUST on (Android):  
  **“Rust: makeup → compress → limit via ExoPlayer + Rust DSP; gain-reduction from real processing (no mic).”**
- Copy when PLATFORM: unchanged diagnostics.
- Toggle still writes `settings.dynamicsEngine` only; swap is side effect of `notifyDynamicsEngine`.

### 2.8 Explicit non-goals

- No desktop/VLC changes.
- No removal of `AndroidAudioPlayer`, `DynamicBalancingAndroid`, or Visualizer code.
- No Rust crate DSP logic changes; no Kotlin reimplementation of compressor/limiter.
- No AudioPlaybackCapture / MediaProjection / “record what you hear.”
- No wholesale “replace MediaPlayer always.”
- Offline loudness/waveform Rust move — separate track (old proposal §3.2–3.3).

---

## 3. Minimal-change integration plan (phased)

> Rule 15 (“do not change the audio player”) is superseded **only** for this optional workstream after Linux gate + user go-ahead (already recorded in memory). Default path remains production-safe.

### Phase 0 — Linux gate (this host, before Android coding)

1. Desktop test-build + `desktopTest` green.  
2. Confirm operational JSONs deleted (only `settings.json` + sidecars).  
3. Confirm VLC RUST path: `FILTER_OPEN` → `PROCESS`, GR meter OK.  
4. **Do not** touch VLC attach while doing Android work.

### Phase 1 — Package Rust `.so` for Android (linking only)

1. Gradle: build `slotify-dynamic-processor` for Android ABIs; copy into `jniLibs`.  
2. Extend `verifyAndroidNatives` for the new library.  
3. Smoke: JNA `Native.load` + `sdp_create`/`sdp_process_i16` unit-style androidTest or instrumentation (optional first) — **no player yet**.  
4. **No** changes to `src/lib.rs` / `c_api.rs` behaviour.

### Phase 2 — `SlotifyAudioProcessor` + ExoPlayer backend (feature-flagged)

1. Add Media3 dependency (`androidx.media3-exoplayer` + `media3-common` for `AudioProcessor`).  
2. Implement `SlotifyAudioProcessor` (configure/process/reset → `sdp_*`).  
3. Implement `ExoPlayerAudioPlayer : AudioPlayer` (load/play/pause/seek/volume/status/events/GR poll).  
4. **Not wired** to settings yet — internal factory or debug switch only.  
5. Desktop tests untouched; Android: play one local file with RUST forced, verify GR > 0 under loud content.

### Phase 3 — Router + settings switch

1. Android `createAudioPlayer()` → `AndroidPlayerRouter`.  
2. Implement `notifyDynamicsEngine` to select backend + **stateful swap** (§2.6).  
3. Show Rust switch in Android Settings; default remains **PLATFORM**.  
4. Re-apply CorrectionPlan + volume after swap; status line shows engine + GR.  
5. Verify: background service, lock-screen, BT pause, Radio advance, graceful quit — both modes.

### Phase 4 — Permission honesty (small, optional same PR or follow-up)

1. RUST mode: do not start Visualizer; GR from Rust only.  
2. Optionally skip `RECORD_AUDIO` request when `usesRustDynamics && Android`.  
3. Keep manifest permission for PLATFORM fallback.  
4. Settings/privacy copy: *GR meter in Rust mode uses in-app processing, not microphone/recording.*

### Phase 5 — Hardening

1. Format matrix: mp3/flac/ogg/m4a/wav/opus as already supported.  
2. ch > 2 → bypass processor (log), matching plugin rule.  
3. Performance: no heap in `process`; watch ANR (all ExoPlayer callbacks off Main where required; Media3 handles most of this).  
4. Battery/Doze: keep existing wake-mode / FG service behaviour.  
5. User listen test vs PLATFORM (makeup/limit audible, GR bar readable).

---

## 4. GR exposure detail (requirement 6)

**Already in crate (do not reinvent):**

```text
sdp_process_*  →  publish_gr(combined_db)   // AtomicU32, lock-free
sdp_last_gain_reduction_db()                // process-wide last writer
sdp_gain_reduction_db(p)                    // per-handle
```

**UI path (Android RUST):**

```kotlin
// inside ExoPlayerAudioPlayer — mirror VlcAudioPlayer.ensureGrPolling
grJob = scope.launch {
  while (true) {
    delay(50)
    if (!rustActive) { _reductionMeter.value = 0f; continue }
    val gr = DynamicBalancingAndroidRust.lastGainReductionDb() // sdp_last_*
    _reductionMeter.value = (gr / REDUCTION_METER_FULL_DB).coerceIn(0f, 1f)
  }
}
```

**Contrast with PLATFORM (kept):**

```text
Visualizer peak → gainReductionDb(peak, thr, ratio) → estimate
  (requires RECORD_AUDIO; not true envelope GR)
```

**Requirement 6 satisfied** when RUST mode is active: meter = actual compressor/limiter GR from `sdp_process_*`, zero audio recording.

---

## 5. Risk register

| Risk | Mitigation |
|------|------------|
| Accidental VLC/Linux regression | Phase 0 gate; no edits under `vlc/` or `DynamicBalancingLinux` apply path; desktop tests must stay green |
| Mode swap loses position/state | Explicit capture/restore checklist §2.6 + manual test matrix |
| RUST `.so` missing on device | Detect load failure → status + remain PLATFORM |
| Double dynamics (OS effect + Rust) | RUST backend **must not** attach `DynamicBalancingAndroid`; PLATFORM **must not** attach ExoPlayer processor |
| `sdp_*` RT violations from Kotlin | Only `try_lock` sync + poll GR; no locks on audio thread from UI |
| Media3 codec gaps vs MediaPlayer | Feature matrix test; fallback message; keep PLATFORM available |
| Rule 15 / rule 29 historical tension | User 2026-12-14 explicitly wants optional ExoPlayer **only for Rust mode**; default remains MediaPlayer — recorded in memory |
| Heap / ANR | No multi-MB allocs in processor; Media3 off Main; Android heap ~256MB rule |

---

## 6. Test plan (before calling it done)

| # | Case | Expect |
|---|------|--------|
| T1 | Default install, Rust off | Identical to today: MediaPlayer + DynamicsProcessing + Visualizer bar |
| T2 | Enable Rust while playing | Swap keeps path, position ±seek tolerance, play state; status shows Rust |
| T3 | Disable Rust mid-track | Back to MediaPlayer; DynamicsProcessing plan re-applied; Visualizer bar returns |
| T4 | Loud track, Rust on | GR bar moves from **Rust** values; logcat no Visualizer; no RECORD_AUDIO prompt if gated |
| T5 | Neutral plan (no boost/limit) | Processor neutral / bypass; audio clean; GR ~0 |
| T6 | Lock screen play/pause/seek | Works in both modes (MediaSession same) |
| T7 | Screen off + FG service | Playback continues both modes |
| T8 | Radio / queue advance | Unchanged (controller talks only to `AudioPlayer`) |
| T9 | Desktop Linux RUST | Unchanged `FILTER_OPEN`→`PROCESS` |
| T10 | `verifyAndroidNatives` | Engine + dynamic processor present, correct ELF |
| T11 | ch>2 file (if any) | Bypass processor, no crash |
| T12 | Graceful quit | Drain + exit both modes |

---

## 7. File touch list (expected)

| Path | Action |
|------|--------|
| `engine/slotify-dynamic-processor/**` | **No logic change** (package/link only) |
| `composeApp/src/desktopMain/...` | **No change** |
| `composeApp/src/commonMain/.../AudioPlayer.kt` | Docs only if needed |
| `composeApp/src/commonMain/.../SettingsScreen.kt` | Show Rust switch on Android |
| `composeApp/src/commonMain/.../AppCoordinator.kt` | Only if router needs hooks beyond `notifyDynamicsEngine` |
| `composeApp/src/androidMain/.../AndroidAudioPlayer.kt` | Prefer **untouched** |
| `composeApp/src/androidMain/.../LoudnessAnalyser.android.kt` | Implement `notifyDynamicsEngine` |
| `composeApp/src/androidMain/.../playback/AndroidPlayerRouter.kt` | **New** |
| `composeApp/src/androidMain/.../playback/ExoPlayerAudioPlayer.kt` | **New** |
| `composeApp/src/androidMain/.../playback/SlotifyAudioProcessor.kt` | **New** |
| `composeApp/src/androidMain/.../loudness/DynamicBalancingAndroidRust.kt` | **New** (JNA plan + GR) |
| `composeApp/build.gradle.kts` / `androidApp/build.gradle.kts` | Build/copy/verify dynamic processor `.so` |
| `AndroidManifest.xml` / `MainActivity` | Keep permission; optional request gate |
| `HANDOFF.md` / memory | Point Phase at this doc |

---

## 8. Decision summary

| Question | Answer |
|----------|--------|
| Replace Android player always? | **No** — optional mode only |
| Default backend | **MediaPlayer + DynamicsProcessing** (unchanged) |
| Rust mode backend | **Media3 ExoPlayer + custom AudioProcessor → sdp_*** |
| Duplicate DSP in Kotlin? | **No** |
| Change plugin crate for Android? | **No** — linking + host only |
| GR source in Rust mode | **`sdp_*` atomics** — no recording |
| `RECORD_AUDIO` | Required only for PLATFORM Visualizer; not for Rust GR |
| Desktop/VLC | **Frozen** for this workstream |
| Public interface | **`AudioPlayer` unchanged** |
| Mode switch | Router captures state → swap → restore path/pos/play + plan + volume |

**Implementation go-ahead:** after Phase 0 Linux gate on this machine (user already directed this sequence). Media3 research spikes (decoder formats, `AudioProcessor` insertion point in Media3 sink, file vs content URI) are the first coding step of Phase 2 — still no plugin edits.
