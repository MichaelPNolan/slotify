# Investigation: Consolidating Slotify audio processing in Rust

**Date:** 2026-12-13 · **Branch:** `0.5.3` · **Status:** research only — **no source changes**  
**Task:** HANDOFF redesign **T1.17** (research proposal; supersedes vague “benchmark-gated hot paths” framing)

> **Revision 2026-12-14 — Android live dynamics:** optional **Rust Dynamic Balancing** mode via Media3 ExoPlayer `AudioProcessor` (default remains MediaPlayer + DynamicsProcessing). **Authoritative plan:** [`2026-12-14-rust-dynamics-android-optional.md`](2026-12-14-rust-dynamics-android-optional.md). Do **not** treat §3.1 Option C as “always replace MediaPlayer.” Offline loudness/waveform sections below still stand.

---

## 0. Executive summary

| Area | Worth moving to Rust? | Confidence |
|------|----------------------|------------|
| **Offline loudness (EBU R128)** | **Yes — strong candidate** | High |
| **Offline waveform FFT / bar colours** | **Yes — good candidate** | High |
| **Live compressor/limiter + true GR meters** | **Only with a playback-pipeline change** | Medium (cost high) |
| **Live frequency graph from playback PCM** | Same as live DSP — needs PCM tap | Medium |
| **RECORD_AUDIO removal** | **Only if metering leaves `Visualizer`** and we own the PCM buffer | High (conditional) |
| **SQLite / existing engine** | Already Rust — unchanged | — |

**Bottom line:** Consolidating **analysis** (loudness + waveform) into a Rust audio module is low-risk and matches the existing UniFFI engine. Consolidating **live dynamics + metering** is not a side module — it requires taking PCM ownership away from `MediaPlayer` (Android) and VLC (desktop), which is a playback rewrite, not a DSP drop-in.

---

## 1. What exists today (code as source of truth)

### 1.1 Playback

| Platform | Engine | Dynamics | Metering |
|----------|--------|----------|----------|
| **Android** | `android.media.MediaPlayer` (`AndroidAudioPlayer`) | OS **`DynamicsProcessing`** (API 28+, **null cfg**): **input gain + limiter only** | **`Visualizer` PEAK_RMS** on session → `gainReductionDb(peakDb, thr, ratio)` approximation → `reductionMeter` 0..1 |
| **Desktop** | **vlcj / VLC** (`VlcAudioPlayer`) | VLC **`audio-filter`**: `gain` + `compressor` media vars (`DynamicBalancingLinux`) | **None** (`reductionMeter` stuck at 0) |

Shared decision logic: `CorrectionPlan` / `computeCorrectionPlan` in `loudness/DynamicBalancing.kt` (makeup boost, limiter on/off, threshold, volume-row `LoudnessBar`). Platform code only **applies** the plan.

Limiter constants (Android + VLC mirrored): ratio **1.5**, attack **5 ms**, release **50 ms**, post gain **−3 dB**, threshold from settings (−24..0 dBFS).

### 1.2 Loudness analysis (offline, not live)

```
file → ffmpeg / ffmpeg-kit decode → temp f32le PCM → Kotlin EbuR128 → LoudnessResult → LoudnessStore → SQL loudness table (Rust)
```

- **`EbuR128.kt` is Kotlin** (~192 lines): K-weighting, gated LUFS, LRA, true-peak not computed in the analyser path described (result fields: integrated, range, true peak as stored — verify field sources when touching this).
- **Rust `slotify-db` only stores** `loudness` / playlist mean rows — **there is no Rust R128 implementation today.**
- Android: `FFmpegKit` → cache `.f32` → `EbuR128`. Desktop: system `ffmpeg` → temp file → same Kotlin analyser.

### 1.3 Waveform / FFT / graph colours (offline)

```
file → ffmpeg decode mono f32 @ 22.05 kHz → buildWaveform() [Kotlin radix-2 FFT per bar] → WaveformStore → seek-bar colours
```

- `WaveformAnalysis.kt`: 240 bars, 512-pt FFT, Hann, dominant bin + parabolic interp, `argbFromFrequencyHz` for `WaveformSlider`.
- **Not a live spectrum** of the playback stream — computed once per track (background), cached.

### 1.4 Reduction meter today (why the brief is right to be suspicious)

Android meter path (`AndroidAudioPlayer.ensureMeter`):

1. `Visualizer(sessionId)` + `MEASUREMENT_MODE_PEAK_RMS`
2. Every 50 ms: peak in millibels → dBFS  
3. **`gainReductionDb(peakDb, threshold, ratio)`** — algebraic “how much a ratio compressor *would* pull this peak down”
4. Normalize by `REDUCTION_FULL_DB` (3 dB) → bar

That is **not** envelope-based gain reduction from `DynamicsProcessing`. It is a **level-vs-threshold estimate**. The OS effect does not expose per-stage GR to the app. Desktop has **no** equivalent.

### 1.5 `RECORD_AUDIO`

- Declared in `AndroidManifest.xml` for **`Visualizer`** on the playback session (comment + `MainActivity` request).
- Visualizer reads the **output mix / session capture** — that is capture of audio (including other apps depending on mode), not “just our decoder.”
- **Internal processing of buffers the app already owns does not require `RECORD_AUDIO`.**  
  **AudioPlaybackCapture / mix capture does.**

### 1.6 Engine / FFI today

Workspace: `slotify-db`, `slotify-ffi` (`cdylib` `slotify_engine`), `uniffi-gen`.  
Deps: rusqlite, uniffi, serde — **no audio crates**.  
Kotlin: generated `slotify_engine.kt` + JNA load; Android `.so` packaged per ABI with `verifyAndroidNatives`.

---

## 2. Premises in the brief — corrections

| Brief said | Actual |
|------------|--------|
| “Existing EBU R128 loudness analysis” in Rust context | **Kotlin** analyser; Rust only **persists** results |
| “Existing Kotlin dynamics processor” | **Not a Kotlin DSP graph** — OS `DynamicsProcessing` / VLC filters; Kotlin only **plans** parameters + approximate meter |
| “Graph visualising dynamics over time” + FFT colours | **Offline waveform seek bar** (peak + dominant freq), not live dynamics scope |
| Consolidate “these functions” into one Rust module | **Three different lifetimes:** offline analysis, live DSP, UI metering — must not be one blob |

---

## 3. Section-by-section investigation

### 3.1 Gain reduction (live)

**Goal (from brief):** compressor GR dB, limiter GR dB, separate meters, attack/release, threshold/ratio, makeup, peak protect, stereo link — **true** GR from envelope/gain computer, not I/O level delta.

#### What “true GR” requires

A compressor in the signal path must:

1. Receive **PCM** (post-decode, pre- or post-volume).
2. Run envelope + gain computer per block.
3. Output **processed PCM** + **scalar GR** (comp) and **GR** (limiter) per block/meter window.

`DynamicsProcessing` does (1)–(3) internally but **does not publish GR** to the app. VLC compressor likewise has no app-facing GR API in our current binding.

#### Option A — Stay on OS/VLC dynamics (status quo)

| | |
|--|--|
| **Reuse** | `CorrectionPlan`, attach logic, `SlotifyDyn` diagnostics, VLC var path |
| **Replace** | Nothing in DSP; optionally improve meter honesty (label as “peak vs threshold”, not “GR”) |
| **GR meters** | **Not available** as true GR |
| **Cost** | None |
| **Verdict** | Keeps working; **does not meet** the brief’s true-GR requirements |

#### Option B — Rust DSP **in front of** current players (hybrid)

Decode → Rust process → feed player. **Not feasible** without owning decode/output:

- Android `MediaPlayer` does not accept arbitrary PCM in (except AssetFileDescriptor of a file — would need encode-after-process = crazy).
- VLC `vlcj` plays files/URLs, not app-processed PCM streams (unless we spin a custom stream/child process).

#### Option C — Replace playback output with Rust-processed PCM (**the real consolidation**)

**Android sketch:**

```
MediaExtractor/MediaCodec or ffmpeg decode
    → ring buffer
    → Rust: compressor → limiter → makeup → meter taps
    → AudioTrack (or Oboe/AAudio)
```

**Desktop sketch:**

```
ffmpeg decode (or libav)
    → Rust DSP
    → cpal / rodio / PulseAudio out
```

| | |
|--|--|
| **Reuse** | `CorrectionPlan` thresholds/ratios/UI; loudness store; playlist logic; UniFFI packaging |
| **Replace** | `AndroidAudioPlayer` MediaPlayer core; `VlcAudioPlayer` output path (or keep VLC as optional “direct” mode) |
| **Keep in Kotlin** | Transport UI, queue, MPRIS/MediaSession glue (feed from new engine) |
| **GR meters** | **Real** — from Rust envelope |
| **Risk** | **High** — codec coverage, gapless, seek, BT, focus, error paths, battery, ANR — all re-proven |
| **Verdict** | Only path that satisfies true GR + custom attack/release + stereo link **and** can drop Visualizer |

#### Option D — Stay on MediaPlayer, add custom `AudioEffect` in native code

Android `AudioEffect` / `DynamicsProcessing` cannot be replaced by an arbitrary app `.so` on the session without implementing the **audio effect HAL ABI** (vendor). **Not practical** for a Play-style app APK.

**Recommendation for §1:**  
- **Short term:** Option A + honest metering copy (or keep approximate bar).  
- **If true GR is a product requirement:** plan **Option C as a separate project** (Android first), behind a feature flag, with VLC desktop as phase 2 or “direct mode.”  
- **Do not** claim Rust GR while still on `DynamicsProcessing`.

---

### 3.2 Loudness — `ebur128` / `ebur128-stream` vs existing Kotlin

**Current:** Kotlin `EbuR128` + ffmpeg decode (both targets). Proven in production (`LoudnessAnalyser*Test`, playlist chips, balance).

**Proposed crate:** brief says `ebur128-stream`. On crates.io the usual candidates are **`ebur128`** (pure Rust R128) and related wrappers — **verify exact name/API before locking** (research step).

| Question | Assessment |
|----------|------------|
| Meaningful advantage? | **Likely: speed + no temp `.f32` files** if decode also moves to Rust (symphonia/ffmpeg-sys) **or** if we stream f32 from ffmpeg pipe into Rust without disk. |
| Correctness risk | Must **A/B vs Kotlin** on a fixture set (sine, pink, real tracks): ΔLUFS within ~0.1 LU, LRA within tolerance. |
| Duplicate functionality? | **Yes if we add Rust R128 while keeping Kotlin `EbuR128`.** Migration rule: one analyser behind `analyseFileLoudness`, Kotlin becomes fallback/tests only. |
| Already in Rust? | **No** — only storage. |

**Reuse:** ffmpeg decode recipes (channel layout, 48 kHz shortcut on Android), `LoudnessResult` shape, store/SQL.  
**Replace:** Kotlin `EbuR128.process*` call sites with UniFFI `analyse_loudness(path) -> LoudnessResult`.  
**Remain Kotlin:** `CorrectionPlan`, chips, playlist means UI.

**Dependency note:** Prefer **pure Rust R128** over linking `libebur128` (C) for Android ABI simplicity — unless benchmarks show C lib needed.

---

### 3.3 FFT / frequency analysis — `rustfft`

**Current:** Kotlin in-place radix-2, 512-pt, per waveform bar; colours pure Kotlin (`hueFromFrequencyHz` / `argbFromFrequencyHz`).

| Question | Assessment |
|----------|------------|
| Replace Kotlin FFT? | **Plausible** when waveform analysis moves to Rust with loudness (same decode pass). |
| `rustfft` value | Mature, SIMD-friendly; overkill for 512-pt × 240 bars **unless** we also want **live** band analysis later. |
| Live graph? | Today’s rainbow seek bar is **offline**. A live spectrum would need playback PCM (§3.1 Option C) — separate feature. |
| Log grouping / colour data | Colour mapping can **stay Kotlin** (UI); Rust returns `freqHz` + peak only — avoids FFI for ARGB. |

**Verdict:** Move **`buildWaveform` + FFT** with the analysis module; **keep colour/HSV in Kotlin**. Keep `WaveformAnalysisTest` equivalents as Rust unit tests + a golden-vector test against Kotlin outputs before delete.

---

### 3.4 Integration & FFI (efficient, low copy)

#### Offline analysis API (phase 1 — recommended)

UniFFI (JSON or typed records — match existing engine style):

```text
analyse_loudness(path: String) -> Option<LoudnessResult>
analyse_waveform(path: String, bar_count: u32) -> Option<WaveformData>
```

Implementation options:

| Strategy | Copies | Notes |
|----------|--------|-------|
| **A. ffmpeg pipe → Rust only** | One PCM buffer in Rust | Best; may use `ffmpeg` CLI pipe (desktop) / ffmpeg-kit pipe (Android) **or** link decoding later |
| **B. Keep temp f32 file → Rust reads file** | Same as today, Kotlin out | Easiest migration; still disk churn |
| **C. Decode in Rust (symphonia)** | Fewest system deps long-term | Big scope: codec matrix vs ffmpeg; **not** required for first cut |

**Recommendation:** **B then A.** Phase 1: Kotlin still runs ffmpeg → path to PCM **or** pipe into `analyse_*` that reads stdin; Phase 2: optional symphonia if decode dominates.

Avoid: per-bar FFI calls (240 round-trips). **One call returns full bar array.**

#### Live DSP API (phase 3 — only with Option C)

```text
// block-oriented, fixed size (e.g. 256 frames)
process_block(interleaved: [f32], channels: u32, sr: u32)
  -> ProcessedBlock { out, comp_gr_db, lim_gr_db, in_peak_db, out_peak_db }
// optional: set_dynamics(CompressorParams | LimiterParams | Makeup)
```

- Process **on audio thread**; UI meters via lock-free or 10–20 Hz snapshot (not 50 Hz Visualizer poll forever).
- **No allocations** in `process_block` (preallocated scratch).
- Desktop and Android share the same crate — parameters from existing `CorrectionPlan`.

#### Playback continuity / background

- Offline analysis stays on **background executors** (as today: `AppCoordinator` loudness/waveform jobs) — do not run on UI thread.
- Live DSP must not block decode; use a dedicated audio thread + ring buffers.
- Graceful close: stop analysis jobs (existing shutdown drain), stop audio engine last.

---

### 3.5 Android permissions

| Path | Permission |
|------|------------|
| **Today:** `Visualizer` on MediaPlayer session | **`RECORD_AUDIO`** (capture mix/session) |
| **Own PCM → AudioTrack → Rust meter** | **No `RECORD_AUDIO`** for metering own buffers |
| **AudioPlaybackCapture / “record what you hear”** | `RECORD_AUDIO` + MediaProjection — **out of scope; do not add** |
| **ffmpeg decode of files the app can read** | Storage/media permissions only (already needed for library) |

**Conclusion:** Moving **processing + metering into the app’s own PCM pipeline** (Option C) **can eliminate `RECORD_AUDIO`** *if* `Visualizer` is removed. It does **not** eliminate need for media read access. Distinguish clearly in Settings/privacy copy: *we never record the microphone or other apps’ audio.*

If Option A remains, **keep** `RECORD_AUDIO` for the limiter bar (or drop the bar and the permission — product choice).

---

### 3.6 Compatibility

| Target | Assessment |
|--------|------------|
| **Android ARM64** | Existing `libslotify_engine.so` pipeline already ships arm64 + x86_64; add pure-Rust crates (rustfft, ebur128) — **no new NDK APIs**. Live DSP adds real-time constraints (16 KB pages already verified). |
| **Desktop Linux** | Same `.so` via JNA; cpal/Pulse for Option C phase 2. VLC path can remain “classic dynamics” until parity. |
| **Kotlin playback architecture** | Offline phase: **untouched** transport. Live phase: **replaces** player core — must keep `AudioPlayer` interface (`play/pause/seek/setLoudnessCorrection/reductionMeter`) so UI/coordinator stay stable. |
| **SQLite schema** | **No change** for analysis results (existing `loudness`, `waveforms` tables). |
| **User settings** | Reuse `loudnessBalance`, boost, threshold, chips, `showLoudnessChips` — `CorrectionPlan` remains the single decision function. |

---

## 4. Architecture proposal

### Phase 0 — Research closure (this document)

- Agree scope: **analysis first**, live DSP only as separate gated project.
- Verify crates: `rustfft`, `ebur128` (or `ebur128-stream` if it exists and is maintained) — license (MIT/Apache), no C deps unless required.

### Phase 1 — `slotify-audio` crate (offline analysis) — **recommended next implementation**

```
engine/
  slotify-db/        (existing)
  slotify-ffi/       (existing — add analyse_* wrappers)
  slotify-audio/     (NEW: loudness + waveform; no DB)
  uniffi-gen/
```

| | |
|--|--|
| **Reuse** | ffmpeg decode (both platforms), `LoudnessResult` / `WaveformData` field meanings, tests as golden vectors |
| **Replace** | Kotlin `EbuR128` + `fftInPlace` **on the hot analysis path** |
| **Remain Kotlin** | `CorrectionPlan`, UI colours, stores, SQL writes, player attach |
| **FFI** | 2 methods; regenerate UniFFI; keep Android packaging green |
| **Gates** | ΔLUFS/LRA vs Kotlin fixtures; waveform bars match within epsilon; `desktopTest` + `cargo test`; no APK native verify regressions |

### Phase 2 — Pipe decode into Rust (drop temp files) — optional

- ffmpeg stdout → Rust analyser; delete cache `.f32` juggling on Android.

### Phase 3 — Live Rust dynamics + true GR — **separate proposal / gated**

Only after product confirms true GR is worth replacing MediaPlayer/VLC output:

1. Spike: Android AudioTrack path + Rust limiter A/B against `DynamicsProcessing` (blind listen + GR traces).
2. Feature flag: `useRustDynamics`.
3. Desktop: either same pipeline or keep VLC with approximate/no meter.
4. Remove `Visualizer` + **`RECORD_AUDIO`** when Android flag is default-on.
5. MediaSession/MPRIS still driven from Kotlin transport.

### Phase 4 — Cleanup

- Delete dead Kotlin analyser code only after flag default + N days (align with redesign **T18** spirit).
- HANDOFF architecture row update (when implementation lands — not in this research pass).

---

## 5. Performance considerations

| Workload | Today | Expected with Rust |
|----------|-------|-------------------|
| LUFS on 3–5 min track | ffmpeg + Kotlin R128 + temp file I/O | Similar if ffmpeg stays; **faster** if pipe/symphonia + native R128; **less disk** |
| Waveform 240×512 FFT | Kotlin | `rustfft` likely faster; **not** the bottleneck vs decode |
| Live GR at 48 kHz block | N/A (approx meter) | Must be ≪ real-time (orders of magnitude headroom in Rust) |
| FFI overhead | N/A offline (Kotlin in-proc) | 1 call per file — negligible vs decode |

**Do not** micro-optimize FFT before decode path is measured.  
**Do not** run live DSP on the UI thread.

---

## 6. What to reuse / replace / keep in Kotlin

### Reuse (as-is)

- `CorrectionPlan` / `computeCorrectionPlan` / `LoudnessBar` UI copy  
- Limiter constants and Settings sliders  
- `LoudnessStore` + SQL `loudness` / playlist means  
- `WaveformStore` + seek UI (consumes bars)  
- ffmpeg / ffmpeg-kit decode **until** Phase 2/3  
- UniFFI + Android `.so` packaging + `verifyAndroidNatives`  
- Background analysis job structure in `AppCoordinator`

### Replace (when phases approved)

| Item | With |
|------|------|
| Kotlin `EbuR128` on analysis path | Rust R128 in `slotify-audio` |
| Kotlin `fftInPlace` / `buildWaveform` core | Rust waveform builder (`rustfft` or radix-2) |
| Android `Visualizer` GR approximation | Rust GR taps (**only** with live pipeline) |
| Android `DynamicsProcessing` | Rust compressor/limiter (**only** Option C) |
| Desktop VLC gain/compressor (optional later) | Same Rust DSP + cpal (or keep VLC) |

### Keep in Kotlin (explicitly)

- All UI, navigation, playlists, matching, metadata  
- Player **transport** interfaces and MediaSession/MPRIS glue  
- HSV/ARGB colour mapping for bars  
- Sidecar/SQL operational stores (already settled)  
- `settings.json` dynamics user prefs  

---

## 7. Risks

| Risk | Mitigation |
|------|------------|
| Two loudness implementations disagree | Golden tests; single cutover flag; delete Kotlin path only after parity |
| Live DSP replaces MediaPlayer → format/seek regressions | Spike behind flag; keep old player until checklist green (mp3/flac/ogg/m4a/wav, seek, BT, focus) |
| Real-time glitches (xruns) | Block size tuning, no alloc/lock on audio thread, long-device soak |
| APK size / ABI | Pure Rust deps small; watch `.so` count (already 2 libs + Chaquopy) |
| Scope creep (rewrite everything) | Phases; **no** live DSP without separate go-ahead |
| `RECORD_AUDIO` removal breaks meter if flag off | Permission tied to feature: request only if Visualizer path active |
| Crate `ebur128-stream` missing/abandoned | Fallback `ebur128` or keep Kotlin R128 |

---

## 8. Migration plan (summary)

1. **This doc** — stakeholder review (user).  
2. **Spike S1 (½–1 day):** Rust `analyse_loudness` + `analyse_waveform` on desktop against Kotlin fixtures — **no app wiring**.  
3. **S2:** Wire UniFFI + Kotlin façade behind internal flag; desktop then Android; golden tests in `desktopTest`.  
4. **S3:** Default-on offline analysis; keep Kotlin as test oracle; temp-file removal if piped.  
5. **S4 (optional, separate approval):** Live DSP spike on Android only → product listen test → flag.  
6. **S5:** Drop `Visualizer`/`RECORD_AUDIO` only when S4 is default.  
7. **Docs:** HANDOFF architecture + privacy note when (and only when) code lands.

---

## 9. Deliverable checklist (research)

- [x] Architectural proposal (this file)  
- [x] Dependency assessment (rustfft / ebur128 — verify names at implementation)  
- [x] Performance considerations  
- [x] Migration plan (phased)  
- [x] Reuse / replace / remain-Kotlin lists  
- [x] Permission analysis (`RECORD_AUDIO` vs internal PCM)  
- [x] Compatibility notes (ARM64, desktop, player, schema, settings)  
- [ ] **User go-ahead** for Phase 1 implementation (separate task)  
- [ ] **User go-ahead** for any live DSP / player replacement (separate task)

---

## 10. References (in-repo)

- `composeApp/.../loudness/EbuR128.kt`, `DynamicBalancing.kt`, `LoudnessAnalyser.*.kt`  
- `composeApp/.../androidMain/.../DynamicBalancingAndroid.kt`, `AndroidAudioPlayer.kt` (Visualizer meter)  
- `composeApp/.../desktopMain/.../DynamicBalancingLinux.kt`, `VlcAudioPlayer.kt`  
- `composeApp/.../waveform/WaveformAnalysis.kt`, `WaveformAnalyser.*.kt`  
- `composeApp/.../playback/AudioPlayer.kt` (`reductionMeter`, `setLoudnessCorrection`)  
- `engine/slotify-db` (loudness tables only), `engine/slotify-ffi`  
- Manifest: `RECORD_AUDIO` + `MainActivity` Visualizer permission  
- Spec: `specs/2026-12-12-modular-rust-sqlite-redesign.md` § Stage 6 / §9 (historical T17 framing)
