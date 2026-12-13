Topic: Slotify — metadata parsing & storage rules spillover (MEMORY.md rules 32/34/35/38/39 + 2 discovered entries)

# Metadata parsing rules spillover
_Extracted from MEMORY.md ## Rules and ## Discovered durable knowledge. Index lines live in MEMORY.md; keep rule numbers stable._

## Rules (from MEMORY.md ## Rules)

32. **Artist list parse (user 2026-12-07, **refined 2026-12-08**):** split on `;` `,` **`/` `\`** + feat/ft/featuring — **never** `&` or `and` (rule: duo acts `Brooks & Dunn` stay one credit). **Exception:** slash with **both sides ≤3 letters** stays one act (`AC/DC`, not `AC`+`DC` — filename sanitize / `primaryArtistName`). Strip `friends` tokens. **Generational suffixes are not separate artists:** `Jr.` `Sr.` `II` `III` `PhD`… fold into the **previous** name with delimiter removed (`"Harry Connick, Jr."` → `["Harry Connick Jr."]`); a lone leading suffix is dropped (never a list entry named `"Jr."`).

34. **Dual-store (user 2026-12-07):** edits write shards **and** sidecar with **one identical** `fetchedAtEpochMs`; on read, **newer-wins** equalize. Sidecar read on **shard miss only**. Do **not** chase “old sidecar / migration erasing edits” theories — legacy `metadata.json` migration was **removed** (`1b0e0b4` + phone file deleted). See rule 35 for tags.

35. **Tags are read only at first creation when no JSON exists (user 2026-12-08 — non-negotiable):** file tags / filename seed JSON **only** when a track is first downloaded or imported **and** there is **no** stored `TrackMetadata` row yet. After any JSON exists, tags **never** write into JSON — no “upgrade stored==remote from tags”, no scan/seed/enrich overwrite of a non-blank field (rule 26). Manual artist edit may **write** file tags so the file matches curated JSON; that is JSON→tags, not tags→JSON. “New artist like a new track” is first-creation only. LMLY regression: seed branch overwrote Jackson Wang with tag `9821huihui` on reboot — branch **removed**; do not reintroduce.

38. **Album meta keys always lowercase (user 2026-12-11):** artist and album names used as keys (especially `albumMetaKey` / `album_meta.json`) must be **trimmed + lowercased** so capitalization variants collapse into one record. Display names may keep original case; keys never do.

39. **No hardcoded artist/band examples in production scoring (user 2026-12-11):** Wikipedia/music-score and similar matchers must stay **generic** (queries and titles as parameters). Example names belong only in unit tests or comments — user: “your code looks shockingly poor it literally has the band name and examples written into it.”

## Discovered (from MEMORY.md ## Discovered durable knowledge)

- **Multi-artist parse (rule 32):** `;` `,` `/` `\` + feat/ft/featuring; **`&`/`and` not separators**; short–short slash (`AC/DC`) stays one credit; **suffix fold** (`Jr.` → previous name + space); strip friends tokens. Panel open fills `artists`/`multiArtist` once. Album search one credit at a time; art after hit uses winning credit.
- **Metadata multi-key history → supersession (2026-12-06→08):** YT rows used videoId, panel used `title|artist` (`2c5ac0d` multi-key mirror). **User 2026-12-08:** field-level merge-on-read rejected; design = **one durable `lib:<resolved path>` key**, legacy keys upgraded then **deleted** (`upgradeSupersededMetadataKeys`). Thai offline `enrichTrack` keeps stored `visibleTitle`/`visibleArtist` (tags fill blanks only — rule 26).
