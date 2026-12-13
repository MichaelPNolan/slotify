# Project memory snapshot (in-repo)

Portable copy of MiMoCode project memory for **workstation moves**. Live memory still lives under the MiMoCode data dir; this tree is the committed snapshot so a clone/pull brings the other machine up to date.

**Snapshot date:** **2026-12-13** (branch `0.5.3` — redesign **T1–T15 done**; next **T16**).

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

Then start MiMoCode from the project root. **Remaining work is `HANDOFF.md` → “Redesign workstream”** — **T1–T15 DONE; next = T16** (rebuild DB from sidecars) → T17 benchmarks → T18 delete obsolete JSON. Session-local task IDs from the old machine do not transfer — recreate from that table.

## Rules for this folder

- **Do commit** updates to `memory/` when memory is brought up to date for a move (user: memories must ride a commit).
- **Do not** put machine secrets here (tokens, cookies, Client IDs).
- Live memory under `~/.local/share/mimocode/memory/` may be newer than this snapshot between moves — prefer live files when both exist on the same host.
- Untracked forever: `BuildInfo.kt`, `.mimocode/**` (this `memory/` tree is intentional and tracked).
