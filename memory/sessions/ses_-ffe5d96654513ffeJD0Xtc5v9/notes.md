# Session notes
_Free-form scratchpad for the main agent. Append entries as you go; the checkpoint writer reconciles them at checkpoint events. Format each entry as `## [turn N · YYYY-MM-DDTHH:MM:SSZ]` (minute precision UTC, seconds optional) followed by free-form body. Before appending: scan existing entries — if you've already noted substantially similar content, add a short `(see entry above)` reference instead of duplicating._

## [turn · 2026-12-12T14:46]
User: ensure memory that brings the project up to date on the other machine is in **another commit**.
Actions: refreshed project MEMORY.md (tip `03395f3`, T14 done, HANDOFF T1–T18 authoritative); snapshotted
project + session + global memory into repo `memory/` with restore README; HANDOFF station-switch now points
at `memory/`. Separate commit after this (not mixed with code). Never stage BuildInfo / .mimocode.
