# Music metadata standards (reference)

This project **does not vendor** third-party metadata client code. Providers
under `composeApp/src/commonMain/kotlin/com/slotify/app/metadata/` are our own
implementations against public HTTP APIs.

## musicmeta.org / MusicMeta-style descriptions

**musicmeta.org** (and similar MusicBrainz-oriented write-ups) describe a
**vocabulary** for describing artists, releases, tracks, and relationships —
how APIs and apps *label* metadata fields — not a required runtime library.

When we need to be compatible with that style of description:

- Prefer the **field meanings** we already use in `TrackMetadata` /
  `ProviderFetch` (title, artist(s), album, ISRC, year, genres, lyrics, art).
- Map external API JSON onto those fields in our providers; do not import a
  foreign enrichment engine.
- Document any extra identifiers (MusicBrainz IDs, Wikidata QIDs, etc.) on
  the rows that need them (e.g. sidecar / store fields), not as a parallel
  schema.

**Compliance check (when needed):** compare our stored/displayed fields to
the standard’s recommended properties; fill gaps in *our* model only.

## Related

- `MetadataManager` — sequential fetch + normalize.
- `TrackMetadataWriter` — dual-store persist (shards + sidecar).
- Settings → Metadata sources — enable / priority / status per source.
