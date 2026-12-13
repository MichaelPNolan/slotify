# MEMORY spillover — stable core architecture decisions
_Extracted from MEMORY.md ## Architecture decisions (over budget, 2026-11-29). Stable shipped decisions unlikely to be revisited; not relevant to the current focus (T30 YouTube playlist-URL import)._

## Entries

- Tags/scan: desktop jaudiotagger; Android MediaMetadataRetriever. Walks resolve **canonical** paths and dedupe so Slotify symlinks don't double-index.
- Playback: desktop vlcj; Android MediaPlayer.
- **Spotify:** imports = embed URL (`SpotifyEmbedSource`) + public HTML search only. **Sign-in/connection UI removed 2026-11-23** (`48c69e9`, `f32137f` — no PKCE await plumbing in `App`); `connectOAuth`/`connectCookie`/`readBrowserSpDcCookie` kept unused (rule 9); private playlist imports desktop-only. Held PKCE constants: redirect `http://127.0.0.1:43821/callback`, scopes `playlist-read-private playlist-read-collaborative`.
- **Matcher:** ISRC → 0.99; both-axes containment → ≥0.95; blend title 0.55 / artist 0.30 / duration 0.15; wrong-artist gate caps at 0.70; default threshold 0.75. **Also scores filename-parsed title/artist** and takes max(tag, filename) so Android/desktop tag disagreement does not flip matches (user: same filenames must match across stations).
- **Manual pins:** `manual_links.json` playlistId → trackKey → path; rematch applies pins first (pin synthesizes a row even if the index lacks the file). Pins also bind YT downloads to the requesting row. **User 2026-11-23:** pins felt "silly" as the primary path — prefer better fuzzy + Spotify naming; pins are fallback for true manual overrides.
