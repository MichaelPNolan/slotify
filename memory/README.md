# Project memory snapshot (in-repo)

Portable copy of MiMoCode project memory for **workstation moves**. Live memory still lives under the MiMoCode data dir; this tree is the committed snapshot so a clone/pull brings the other machine up to date.

**Snapshot date:** 2026-12-12 (branch `0.5.1` @ `03395f3` — T14 extractions + redesign handover).

## Layout

| Path | Source on a live machine |
|------|--------------------------|
| `projects/38612d39-061e-4c67-9e4d-1b1bcfd9957d/` | `~/.local/share/mimocode/memory/projects/38612d39-061e-4c67-9e4d-1b1bcfd9957d/` (Slotify project memory: `MEMORY.md` + spillover `MEMORY-*.md`) |
| `sessions/ses_-ffe5d96654513ffeJD0Xtc5v9/` | `~/.local/share/mimocode/memory/sessions/ses_-ffe5d96654513ffeJD0Xtc5v9/` (checkpoint + notes for the handover session) |
| `global/MEMORY.md` | `~/.local/share/mimocode/memory/global/MEMORY.md` (cross-project rules: push is user’s job, never delete branches, …) |

Project id `38612d39-…` is this repo’s MiMoCode project id on the original machine. If a fresh install assigns a **new** project id, restore under the **new** id’s folder (or keep this id if the tooling accepts a fixed path — see below).

## Restore on the other machine

After clone/pull, before the first Slotify session:

```bash
SLOTIFY=<path-to-repo>
MEM=~/.local/share/mimocode/memory
PID=38612d39-061e-4c67-9e4d-1b1bcfd9957d

mkdir -p "$MEM/projects/$PID" "$MEM/global"
cp -a "$SLOTIFY/memory/projects/$PID/." "$MEM/projects/$PID/"
cp -a "$SLOTIFY/memory/global/MEMORY.md" "$MEM/global/MEMORY.md"

# Optional — only if you want this session’s checkpoint/notes as history:
# SID=ses_-ffe5d96654513ffeJD0Xtc5v9
# mkdir -p "$MEM/sessions/$SID"
# cp -a "$SLOTIFY/memory/sessions/$SID/." "$MEM/sessions/$SID/"
```

Then start MiMoCode from the project root. **Remaining work is `HANDOFF.md` → “Redesign workstream” T1–T18** (authoritative). Session-local task IDs from the old machine do not transfer — recreate tasks from that table.

## Rules for this folder

- **Do commit** updates to `memory/` when memory is brought up to date for a move (user: memories must ride a commit).
- **Do not** put machine secrets here (tokens, cookies, Client IDs).
- Live memory under `~/.local/share/mimocode/memory/` may be newer than this snapshot between moves — prefer live files when both exist on the same host.
- Untracked forever: `BuildInfo.kt`, `.mimocode/**` (this `memory/` tree is intentional and tracked).
