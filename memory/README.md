# Project memory snapshot (in-repo)

Portable copy of MiMoCode project memory for **workstation moves**. Live memory still lives under the MiMoCode data dir; this tree is the committed snapshot so a clone/pull brings the other machine up to date.

**Snapshot date:** **2026-12-14** (branch **`0.6.2`** — VERSION `0.6.2`; Rust DSP + VLC `slotify_dynamics` user-verified; Cut 0.6.1/0.6.2 + DSP/Wikipedia commits).

## Layout

| Path | Source on a live machine |
|------|--------------------------|
| `projects/112c93e6-6779-4ac0-9b35-23f4cdf61bd2/` | `~/.local/share/mimocode/memory/projects/112c93e6-6779-4ac0-9b35-23f4cdf61bd2/` (**active** Slotify project id on 2026-12-13 host) |
| `projects/38612d39-061e-4c67-9e4d-1b1bcfd9957d/` | Older project id (original workstation) — keep if the other machine still uses it |
| `sessions/ses_ffe5d9531fbf9ffeqPf3LNBdpc/` | Current move-session checkpoint + notes |
| `sessions/ses_-ffe5d96654513ffeJD0Xtc5v9/` | Older handover session (history) |
| `global/MEMORY.md` | `~/.local/share/mimocode/memory/global/MEMORY.md` (cross-project rules: push is user’s job, never delete branches, …) |

Project id **`112c93e6-…`** is the active MiMoCode project id on the 2026-12-13 machine. **`38612d39-…`** is the original id — restore under whichever id a fresh install assigns (or copy both).

## Restore on the other machine

After clone/pull, before the first Slotify session:

```bash
SLOTIFY=<path-to-repo>
MEM=~/.local/share/mimocode/memory

# Active project (2026-12-13):
PID=112c93e6-6779-4ac0-9b35-23f4cdf61bd2
mkdir -p "$MEM/projects/$PID" "$MEM/global"
cp -a "$SLOTIFY/memory/projects/$PID/." "$MEM/projects/$PID/"
cp -a "$SLOTIFY/memory/global/MEMORY.md" "$MEM/global/MEMORY.md"

# Legacy project id (if this machine used 38612d39):
# PID2=38612d39-061e-4c67-9e4d-1b1bcfd9957d
# mkdir -p "$MEM/projects/$PID2"
# cp -a "$SLOTIFY/memory/projects/$PID2/." "$MEM/projects/$PID2/"

# Optional session history:
# SID=ses_ffe5d9531fbf9ffeqPf3LNBdpc
# mkdir -p "$MEM/sessions/$SID"
# cp -a "$SLOTIFY/memory/sessions/$SID/." "$MEM/sessions/$SID/"
```

Then start MiMoCode from the project root. **Status (HANDOFF 2026-12-14, branch `0.6.2`):** redesign **T1–T18 DONE** (closed). **Current phase: Rust audio processing** with custom **`slotify-dynamic-processor`** / `slotify_dynamics` — works on **Linux/VLC** (user-verified; do not break). **Plan:** (1) Linux verify build + operational JSONs gone + VLC plugin still works; (2) **optional Android Rust mode** — default stays MediaPlayer + DynamicsProcessing; enabling Rust switches to Media3 ExoPlayer + `AudioProcessor` → existing `sdp_*` (**same plugin, different linking, no plugin edits**); GR from Rust (no mic for metering). **Proposal:** `reports/2026-12-14-rust-dynamics-android-optional.md`. Obsolete planning docs deleted (`plans/2026-11-27-loudness-balance.md`, `specs/2026-12-12-modular-rust-sqlite-redesign.md`). Session-local task IDs from older machines do not transfer.

## What is new since 2026-12-13 (this host: `38612d39-…`)

- **VLC attach RESOLVED:** `NativeDiscovery()` **before** `VLC_PLUGIN_PATH` + `libvlc_new`; `Open()` must not require `fmt_in.i_cat` (aout leaves it 0). Stereo opus 48kHz user-verified (`FILTER_OPEN` → `PROCESS`).
- **Rust DSP** (`engine/slotify-dynamic-processor`): mono/stereo only; RT-safe (`try_lock` plan, atomic GR, no heap in process); envelope attack `max` / release `min`; GR meter 12dB. Commits `45cf6fa`, `58f2212`.
- **Wikipedia bio:** Depeche Mode-class leads; `ProviderFetch.artistBio`; no bio wiped by photo-only hits; per-source error isolation.
- **Cuts:** `74c8d1a` Cut 0.6.1 → `546419d` Cut 0.6.2 on branch `0.6.2`.
- Spillover added: `MEMORY-json-sql-cutover.md`, `MEMORY-shipped-stable-arch.md` (Android/SQL ops 2026-12-13 extracted from index).

Both project ids under `projects/` now carry the **same** `MEMORY*.md` so either machine id restores the latest rules/decisions. Extra historical files on `112c93e6-…` are kept.

## Rules for this folder

- **Do commit** updates to `memory/` when memory is brought up to date for a move (user: memories must ride a commit).
- **Do not** put machine secrets here (tokens, cookies, Client IDs).
- Live memory under `~/.local/share/mimocode/memory/` may be newer than this snapshot between moves — prefer live files when both exist on the same host.
- Untracked forever: `BuildInfo.kt`, `.mimocode/**` (this `memory/` tree is intentional and tracked).
