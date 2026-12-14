package com.slotify.app.data

/** Embedded schema v1 — keep in sync with schema/slotify-v1.sql. */
object SlotifySchema {
    val v1: String = """
-- Slotify operational SQLite schema v1
-- Canonical target for JSON → SQLite migration and the future rusqlite engine.
-- Keep in sync with specs/2026-12-12-modular-rust-sqlite-redesign.md §5.

PRAGMA foreign_keys = ON;

CREATE TABLE IF NOT EXISTS schema_migrations (
  version    INTEGER PRIMARY KEY,
  applied_at INTEGER NOT NULL,
  name       TEXT NOT NULL
);

-- ── Settings (single row) ──────────────────────────────────────────────
CREATE TABLE IF NOT EXISTS settings (
  id                            INTEGER PRIMARY KEY CHECK (id = 1),
  library_roots_json            TEXT NOT NULL DEFAULT '[]',
  spotify_client_id             TEXT NOT NULL DEFAULT '',
  match_threshold               REAL NOT NULL DEFAULT 0.75,
  youtube_batch_min_score       REAL NOT NULL DEFAULT 0.85,
  volume                        REAL NOT NULL DEFAULT 1.0,
  disclaimer_accepted           INTEGER NOT NULL DEFAULT 0,
  last_added_playlist_id        TEXT,
  loudness_balance              INTEGER NOT NULL DEFAULT 0,
  loudness_max_boost_db         REAL NOT NULL DEFAULT 12,
  loudness_default_threshold_db REAL NOT NULL DEFAULT 0,
  show_loudness_chips           INTEGER NOT NULL DEFAULT 1,
  playlist_export_dir           TEXT NOT NULL DEFAULT '',
  discogs_token                 TEXT NOT NULL DEFAULT '',
  lastfm_api_key                TEXT NOT NULL DEFAULT '',
  thaimus_api_key               TEXT NOT NULL DEFAULT '',
  metadata_sources_json         TEXT NOT NULL DEFAULT '[]',
  download_folder               TEXT NOT NULL DEFAULT '',
  radio_played_reset_day_key    INTEGER NOT NULL DEFAULT 0,
  mpris_enabled                 INTEGER NOT NULL DEFAULT 0,
  updated_at                    INTEGER NOT NULL DEFAULT 0
);

-- ── Library index ──────────────────────────────────────────────────────
CREATE TABLE IF NOT EXISTS local_tracks (
  id              INTEGER PRIMARY KEY,
  file_path       TEXT NOT NULL UNIQUE,
  display_path    TEXT,
  title           TEXT,
  artist          TEXT,
  album           TEXT,
  duration_ms     INTEGER,
  track_number    INTEGER,
  isrc            TEXT,
  file_format     TEXT,
  file_size_bytes INTEGER,
  mark            TEXT,
  scanned_at      INTEGER
);
CREATE INDEX IF NOT EXISTS idx_local_tracks_artist ON local_tracks(artist);
CREATE INDEX IF NOT EXISTS idx_local_tracks_album  ON local_tracks(album);
CREATE INDEX IF NOT EXISTS idx_local_tracks_title  ON local_tracks(title);

-- ── Playlists ──────────────────────────────────────────────────────────
-- Playlist header. No remote/Spotify ids — identity is our own `id`.
-- mean_lufs: playlist average loudness; 0 = not calculated yet.
-- (analysed_count / total_members are derived from member tracks at read time.)
CREATE TABLE IF NOT EXISTS playlists (
  id                TEXT PRIMARY KEY,
  name              TEXT NOT NULL,
  description       TEXT,
  owner_name        TEXT,
  cover_url         TEXT,
  track_count       INTEGER NOT NULL DEFAULT 0,
  snapshot_id       TEXT,
  imported_at       INTEGER NOT NULL DEFAULT 0,
  source            TEXT NOT NULL,
  marked_for_delete INTEGER NOT NULL DEFAULT 0,
  trashed           INTEGER NOT NULL DEFAULT 0,
  mean_lufs         REAL NOT NULL DEFAULT 0
);

-- One playable/display row. GUI reads: title, artist, optional album,
-- local_path (audio), mark; loudness/fingerprints join by local_path.
-- Unmatched rows keep title/artist only (local_path NULL) until sourced.
CREATE TABLE IF NOT EXISTS playlist_tracks (
  playlist_id       TEXT NOT NULL REFERENCES playlists(id) ON DELETE CASCADE,
  position          INTEGER NOT NULL,
  title             TEXT NOT NULL,
  artist            TEXT,
  album             TEXT,
  duration_ms       INTEGER,
  isrc              TEXT,
  track_number      INTEGER,
  disc_number       INTEGER,
  explicit          INTEGER NOT NULL DEFAULT 0,
  local_path        TEXT,
  match_confidence  REAL,
  match_is_manual   INTEGER NOT NULL DEFAULT 0,
  mark              TEXT,
  PRIMARY KEY (playlist_id, position)
);
CREATE INDEX IF NOT EXISTS idx_playlist_tracks_path
  ON playlist_tracks(local_path);

-- Rows held after corrupt-reset (unsourced until pin/download).
CREATE TABLE IF NOT EXISTS playlist_held_keys (
  playlist_id TEXT NOT NULL REFERENCES playlists(id) ON DELETE CASCADE,
  track_key   TEXT NOT NULL,
  PRIMARY KEY (playlist_id, track_key)
);

-- User pins: playlist row → audio file (survives rematch).
CREATE TABLE IF NOT EXISTS manual_links (
  playlist_id TEXT NOT NULL,
  track_key   TEXT NOT NULL,
  file_path   TEXT NOT NULL,
  updated_at  INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (playlist_id, track_key)
);

-- ── Curated track metadata (from metadata/00..31.json shards) ──────────
-- 1:1 scalars only. Artists/genres/albums/rejects live in join tables below.
CREATE TABLE IF NOT EXISTS track_metadata (
  track_key           TEXT PRIMARY KEY,
  isrc                TEXT NOT NULL DEFAULT '',
  title               TEXT NOT NULL DEFAULT '',
  artist              TEXT NOT NULL DEFAULT '',
  multi_artist        INTEGER NOT NULL DEFAULT 0,
  album               TEXT NOT NULL DEFAULT '',
  artwork_url         TEXT,
  artwork_provider    TEXT,
  album_locked        INTEGER NOT NULL DEFAULT 0,
  lyrics              TEXT,
  year                INTEGER,
  is_thai             INTEGER NOT NULL DEFAULT 0,
  thai_source_url     TEXT,
  fetched_at          INTEGER NOT NULL DEFAULT 0
);

CREATE VIRTUAL TABLE IF NOT EXISTS track_metadata_fts USING fts5(
  title, artist, album, lyrics,
  content='track_metadata', content_rowid='rowid'
);

CREATE TRIGGER IF NOT EXISTS track_metadata_ai AFTER INSERT ON track_metadata BEGIN
  INSERT INTO track_metadata_fts(rowid, title, artist, album, lyrics)
  VALUES (new.rowid, new.title, new.artist, new.album, COALESCE(new.lyrics, ''));
END;
CREATE TRIGGER IF NOT EXISTS track_metadata_ad AFTER DELETE ON track_metadata BEGIN
  INSERT INTO track_metadata_fts(track_metadata_fts, rowid, title, artist, album, lyrics)
  VALUES ('delete', old.rowid, old.title, old.artist, old.album, COALESCE(old.lyrics, ''));
END;
CREATE TRIGGER IF NOT EXISTS track_metadata_au AFTER UPDATE ON track_metadata BEGIN
  INSERT INTO track_metadata_fts(track_metadata_fts, rowid, title, artist, album, lyrics)
  VALUES ('delete', old.rowid, old.title, old.artist, old.album, COALESCE(old.lyrics, ''));
  INSERT INTO track_metadata_fts(rowid, title, artist, album, lyrics)
  VALUES (new.rowid, new.title, new.artist, new.album, COALESCE(new.lyrics, ''));
END;

-- Many artists / genres per track (normalized — not artists_json/genres_json).
CREATE TABLE IF NOT EXISTS track_artists (
  track_key TEXT NOT NULL REFERENCES track_metadata(track_key) ON DELETE CASCADE,
  position  INTEGER NOT NULL,
  name      TEXT NOT NULL,
  PRIMARY KEY (track_key, position)
);
CREATE INDEX IF NOT EXISTS idx_track_artists_name ON track_artists(name);

CREATE TABLE IF NOT EXISTS track_genres (
  track_key TEXT NOT NULL REFERENCES track_metadata(track_key) ON DELETE CASCADE,
  position  INTEGER NOT NULL,
  name      TEXT NOT NULL,
  PRIMARY KEY (track_key, position)
);
CREATE INDEX IF NOT EXISTS idx_track_genres_name ON track_genres(name);

-- Album catalog + membership (a track may appear on more than one album).
-- track_metadata.album stays the *display/primary* album (1:1 UI lock/reject).
CREATE TABLE IF NOT EXISTS albums (
  album_key TEXT PRIMARY KEY,
  name      TEXT NOT NULL,
  artist    TEXT
);

CREATE TABLE IF NOT EXISTS track_albums (
  track_key TEXT NOT NULL REFERENCES track_metadata(track_key) ON DELETE CASCADE,
  album_key TEXT NOT NULL REFERENCES albums(album_key) ON DELETE CASCADE,
  is_primary INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (track_key, album_key)
);
CREATE INDEX IF NOT EXISTS idx_track_albums_album ON track_albums(album_key);

-- False-positive rejects: a track can ban many album titles / artwork URLs
-- so search keeps going until it finds something not on these lists.
CREATE TABLE IF NOT EXISTS track_album_rejects (
  track_key TEXT NOT NULL REFERENCES track_metadata(track_key) ON DELETE CASCADE,
  name      TEXT NOT NULL,
  PRIMARY KEY (track_key, name)
);

CREATE TABLE IF NOT EXISTS track_artwork_rejects (
  track_key TEXT NOT NULL REFERENCES track_metadata(track_key) ON DELETE CASCADE,
  url       TEXT NOT NULL,
  PRIMARY KEY (track_key, url)
);

-- ── Fingerprints ───────────────────────────────────────────────────────
CREATE TABLE IF NOT EXISTS fingerprints (
  file_path  TEXT PRIMARY KEY,
  size_bytes INTEGER NOT NULL,
  head_hash  TEXT NOT NULL,
  tail_hash  TEXT NOT NULL,
  tags_json  TEXT NOT NULL DEFAULT '{}',
  updated_at INTEGER NOT NULL DEFAULT 0
);

-- ── Loudness ───────────────────────────────────────────────────────────
CREATE TABLE IF NOT EXISTS loudness (
  file_path            TEXT PRIMARY KEY,
  integrated_lufs      REAL NOT NULL,
  loudness_range       REAL NOT NULL,
  true_peak_dbtp       REAL NOT NULL,
  chip0_99             INTEGER NOT NULL,
  correction           TEXT NOT NULL DEFAULT 'RECOMMENDED',
  custom_gain_db       REAL NOT NULL DEFAULT 0,
  custom_limit_threshold_db REAL NOT NULL DEFAULT 0,
  analysed_at          INTEGER NOT NULL DEFAULT 0
);

-- ── Waveforms ──────────────────────────────────────────────────────────
CREATE TABLE IF NOT EXISTS waveforms (
  file_path   TEXT PRIMARY KEY,
  peaks_json  TEXT NOT NULL,
  freqs_json  TEXT NOT NULL DEFAULT '[]',
  duration_ms INTEGER NOT NULL DEFAULT 0,
  analysed_at INTEGER NOT NULL DEFAULT 0
);

-- ── Browse art (artists.json / albums.json) ────────────────────────────
CREATE TABLE IF NOT EXISTS browse_artists (
  name             TEXT PRIMARY KEY,
  url              TEXT,
  provider         TEXT,
  not_found        INTEGER NOT NULL DEFAULT 0,
  fetched_at       INTEGER NOT NULL DEFAULT 0,
  bio              TEXT,
  bio_source       TEXT,
  bio_not_found    INTEGER NOT NULL DEFAULT 0,
  bio_tried_json   TEXT NOT NULL DEFAULT '[]',
  track_keys_json  TEXT NOT NULL DEFAULT '[]',
  updated_at       INTEGER NOT NULL DEFAULT 0
);

-- albums.json keys are "artist␟album" (U+241F); keep raw key for fidelity.
CREATE TABLE IF NOT EXISTS browse_albums (
  album_key       TEXT PRIMARY KEY,
  artist          TEXT NOT NULL DEFAULT '',
  album           TEXT NOT NULL DEFAULT '',
  url             TEXT,
  provider        TEXT,
  not_found       INTEGER NOT NULL DEFAULT 0,
  fetched_at      INTEGER NOT NULL DEFAULT 0,
  bio             TEXT,
  bio_source      TEXT,
  bio_not_found   INTEGER NOT NULL DEFAULT 0,
  bio_tried_json  TEXT NOT NULL DEFAULT '[]',
  track_keys_json TEXT NOT NULL DEFAULT '[]',
  updated_at      INTEGER NOT NULL DEFAULT 0
);

-- ── Album credits / notes (album_meta.json) ────────────────────────────
CREATE TABLE IF NOT EXISTS album_meta (
  key          TEXT PRIMARY KEY,
  payload_json TEXT NOT NULL,
  fetched_at   INTEGER NOT NULL DEFAULT 0
);

-- ── Metaplaylists (relational — no payload_json) ───────────────────────
CREATE TABLE IF NOT EXISTS metaplaylists (
  id            TEXT PRIMARY KEY,
  name          TEXT NOT NULL,
  mode          TEXT NOT NULL DEFAULT 'FOLD_LINEAR',
  created_at    INTEGER NOT NULL DEFAULT 0,
  last_added_at INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS metaplaylist_members (
  metaplay_id  TEXT NOT NULL REFERENCES metaplaylists(id) ON DELETE CASCADE,
  position     INTEGER NOT NULL,
  kind         TEXT NOT NULL,
  ref          TEXT NOT NULL,
  label        TEXT NOT NULL,
  album_artist TEXT,
  PRIMARY KEY (metaplay_id, position)
);
CREATE TABLE IF NOT EXISTS metaplaylist_tracks (
  metaplay_id TEXT NOT NULL REFERENCES metaplaylists(id) ON DELETE CASCADE,
  position    INTEGER NOT NULL,
  file_path   TEXT NOT NULL,
  PRIMARY KEY (metaplay_id, position)
);

-- ── Quarantine ─────────────────────────────────────────────────────────
CREATE TABLE IF NOT EXISTS quarantine (
  file_path TEXT PRIMARY KEY,
  mtime_ms  INTEGER NOT NULL DEFAULT 0,
  size_bytes INTEGER NOT NULL DEFAULT 0
);

-- ── Playback resume ────────────────────────────────────────────────────
CREATE TABLE IF NOT EXISTS playback_state (
  id                  INTEGER PRIMARY KEY CHECK (id = 1),
  active_playlist_id  TEXT,
  shuffle             INTEGER NOT NULL DEFAULT 0,
  mode                TEXT NOT NULL DEFAULT '',
  by_playlist_json    TEXT NOT NULL DEFAULT '{}',
  updated_at          INTEGER NOT NULL DEFAULT 0
);

-- ── Sidecar outbox (Stage 4; created early so txn shape is stable) ─────
CREATE TABLE IF NOT EXISTS sidecar_outbox (
  id            INTEGER PRIMARY KEY AUTOINCREMENT,
  kind          TEXT NOT NULL,
  dir_path      TEXT NOT NULL,
  file_name     TEXT NOT NULL,
  payload_json  TEXT NOT NULL,
  content_hash  TEXT NOT NULL,
  attempts      INTEGER NOT NULL DEFAULT 0,
  next_retry_at INTEGER NOT NULL DEFAULT 0,
  last_error    TEXT,
  created_at    INTEGER NOT NULL,
  updated_at    INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_outbox_due ON sidecar_outbox(next_retry_at);

-- ── Full-fidelity operational documents (T10) ──────────────────────────
-- Runtime playlists aggregate lives here as JSON (preserves match LocalTrack
-- snapshots that a pure FK join cannot). Relational playlists/* tables above
-- stay for the migrator + verify_counts. Manual links stay relational.
CREATE TABLE IF NOT EXISTS app_documents (
  name       TEXT PRIMARY KEY,
  payload    TEXT NOT NULL,
  updated_at INTEGER NOT NULL DEFAULT 0
);
"""
}
