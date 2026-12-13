//! Slotify operational SQLite (schema v1) via rusqlite.
//!
//! PoC for redesign T7 / Stage 2: open a database, apply `schema/slotify-v1.sql`
//! idempotently, and round-trip `settings` + `local_tracks`. Full JSON import
//! and repository cutover are later stages — this crate only owns the DB edge.
//!
//! Upgrade path for older installs (JSON-only phones): open/create the same
//! file the Kotlin migrator writes (`slotify-migrated.db` → future app DB),
//! apply schema when `user_version` is behind, then (later stages) import JSON
//! shards and archive them under `legacy_json/`.

use rusqlite::{params, Connection, OptionalExtension};
use std::path::Path;

/// Embedded canonical schema — keep in sync with `schema/slotify-v1.sql`.
pub const SCHEMA_V1: &str = include_str!("../../../schema/slotify-v1.sql");

/// Schema version this crate understands (`PRAGMA user_version`).
/// v2: adds `app_documents` (T10 full-fidelity playlists aggregate).
pub const SCHEMA_VERSION: i64 = 2;

/// Open (or create) the operational database at `path` and ensure schema v1.
///
/// Idempotent: re-running on an already-migrated DB is a no-op for DDL
/// (`CREATE TABLE IF NOT EXISTS` in the schema script).
pub fn open_database(path: &Path) -> Result<Connection, DbError> {
    if let Some(parent) = path.parent() {
        if !parent.as_os_str().is_empty() {
            std::fs::create_dir_all(parent)?;
        }
    }
    let conn = Connection::open(path)?;
    conn.pragma_update(None, "journal_mode", "WAL")?;
    conn.pragma_update(None, "foreign_keys", "ON")?;
    migrate_to_latest(&conn)?;
    Ok(conn)
}

/// Apply pending schema steps up to [SCHEMA_VERSION].
pub fn migrate_to_latest(conn: &Connection) -> Result<(), DbError> {
    let version: i64 = conn.query_row("PRAGMA user_version", [], |row| row.get(0))?;
    if version >= SCHEMA_VERSION {
        return Ok(());
    }
    // Script is IF NOT EXISTS — safe on fresh or partially created DBs.
    conn.execute_batch(SCHEMA_V1)?;
    conn.pragma_update(None, "user_version", SCHEMA_VERSION)?;
    // Bookkeeping row (schema_migrations is created by the script above).
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0);
    conn.execute(
        "INSERT OR IGNORE INTO schema_migrations (version, applied_at, name) VALUES (?1, ?2, ?3)",
        params![SCHEMA_VERSION, now, "slotify-v2"],
    )?;
    // One-shot: split legacy artists_json/genres_json into join tables.
    split_metadata_json_lists(conn)?;
    Ok(())
}

// ── app_documents (T10 — full-fidelity JSON aggregates) ─────────────────

/// Load a named document payload (e.g. `"playlists"`), or None if absent.
pub fn get_app_document(conn: &Connection, name: &str) -> Result<Option<String>, DbError> {
    let row = conn
        .query_row(
            "SELECT payload FROM app_documents WHERE name = ?1",
            params![name],
            |r| r.get::<_, String>(0),
        )
        .optional()?;
    Ok(row)
}

/// Insert or replace a named document payload.
pub fn save_app_document(conn: &Connection, name: &str, payload: &str) -> Result<(), DbError> {
    conn.execute(
        "INSERT INTO app_documents (name, payload, updated_at) VALUES (?1, ?2, ?3)
         ON CONFLICT(name) DO UPDATE SET payload = excluded.payload,
                                         updated_at = excluded.updated_at",
        params![name, payload, now_secs()],
    )?;
    Ok(())
}

// ── manual_links (T10 — pins) ───────────────────────────────────────────

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ManualLinkRow {
    pub playlist_id: String,
    pub track_key: String,
    pub file_path: String,
}

/// Replace the entire manual_links table (single-writer operational store).
pub fn replace_manual_links(conn: &Connection, links: &[ManualLinkRow]) -> Result<(), DbError> {
    conn.execute("DELETE FROM manual_links", [])?;
    let now = now_secs();
    for l in links {
        conn.execute(
            "INSERT OR REPLACE INTO manual_links (playlist_id, track_key, file_path, updated_at)
             VALUES (?1, ?2, ?3, ?4)",
            params![l.playlist_id, l.track_key, l.file_path, now],
        )?;
    }
    Ok(())
}

/// All pin rows ordered by playlist then track key.
pub fn list_manual_links(conn: &Connection) -> Result<Vec<ManualLinkRow>, DbError> {
    let mut stmt = conn.prepare(
        "SELECT playlist_id, track_key, file_path FROM manual_links
         ORDER BY playlist_id, track_key",
    )?;
    let rows = stmt.query_map([], |r| {
        Ok(ManualLinkRow {
            playlist_id: r.get(0)?,
            track_key: r.get(1)?,
            file_path: r.get(2)?,
        })
    })?;
    let mut out = Vec::new();
    for row in rows {
        out.push(row?);
    }
    Ok(out)
}

// ── track_metadata + FTS (T11) ──────────────────────────────────────────

/// One curated metadata row (mirrors `track_metadata` / Kotlin `TrackMetadata`).
#[derive(Debug, Clone, PartialEq, Default)]
pub struct TrackMetadataRow {
    pub track_key: String,
    pub isrc: String,
    pub title: String,
    pub artist: String,
    /// JSON array of artist name strings.
    pub artists_json: String,
    pub multi_artist: bool,
    pub album: String,
    pub artwork_url: Option<String>,
    pub artwork_provider: Option<String>,
    pub album_rejected: bool,
    pub album_rejected_name: Option<String>,
    pub album_locked: bool,
    pub artwork_rejected: bool,
    pub lyrics: Option<String>,
    /// JSON array of genre strings.
    pub genres_json: String,
    pub year: Option<i64>,
    pub is_thai: bool,
    pub thai_source_url: Option<String>,
    pub fetched_at: i64,
}

const TRACK_METADATA_COLS: &str = "track_key, isrc, title, artist, artists_json, multi_artist,
    album, artwork_url, artwork_provider, album_rejected, album_rejected_name, album_locked,
    artwork_rejected, lyrics, genres_json, year, is_thai, thai_source_url, fetched_at";

fn track_metadata_from_row(r: &rusqlite::Row<'_>) -> rusqlite::Result<TrackMetadataRow> {
    Ok(TrackMetadataRow {
        track_key: r.get(0)?,
        isrc: r.get(1)?,
        title: r.get(2)?,
        artist: r.get(3)?,
        artists_json: r.get(4)?,
        multi_artist: r.get::<_, i64>(5)? != 0,
        album: r.get(6)?,
        artwork_url: r.get(7)?,
        artwork_provider: r.get(8)?,
        album_rejected: r.get::<_, i64>(9)? != 0,
        album_rejected_name: r.get(10)?,
        album_locked: r.get::<_, i64>(11)? != 0,
        artwork_rejected: r.get::<_, i64>(12)? != 0,
        lyrics: r.get(13)?,
        genres_json: r.get(14)?,
        year: r.get(15)?,
        is_thai: r.get::<_, i64>(16)? != 0,
        thai_source_url: r.get(17)?,
        fetched_at: r.get(18)?,
    })
}

pub fn get_track_metadata(
    conn: &Connection,
    track_key: &str,
) -> Result<Option<TrackMetadataRow>, DbError> {
    let sql = format!("SELECT {TRACK_METADATA_COLS} FROM track_metadata WHERE track_key = ?1");
    let mut row = conn
        .query_row(&sql, params![track_key], track_metadata_from_row)
        .optional()?;
    if let Some(m) = row.as_mut() {
        m.artists_json = join_names_json(conn, "track_artists", track_key)?;
        m.genres_json = join_names_json(conn, "track_genres", track_key)?;
    }
    Ok(row)
}

/// Rebuild a JSON string array from a position-ordered join table.
fn join_names_json(conn: &Connection, table: &str, track_key: &str) -> Result<String, DbError> {
    // table is a static identifier from this module only — not user input.
    let sql = format!("SELECT name FROM {table} WHERE track_key = ?1 ORDER BY position");
    let mut stmt = conn.prepare(&sql)?;
    let names: Vec<String> = stmt
        .query_map(params![track_key], |r| r.get::<_, String>(0))?
        .collect::<Result<_, _>>()?;
    Ok(serde_json::to_string(&names).unwrap_or_else(|_| "[]".into()))
}

fn parse_name_list(json: &str) -> Vec<String> {
    serde_json::from_str::<Vec<String>>(json).unwrap_or_default()
}

/// Replace join-table rows for one track (artists or genres).
fn replace_name_join(
    conn: &Connection,
    table: &str,
    track_key: &str,
    names: &[String],
) -> Result<(), DbError> {
    conn.execute(
        &format!("DELETE FROM {table} WHERE track_key = ?1"),
        params![track_key],
    )?;
    for (i, name) in names.iter().enumerate() {
        if name.is_empty() {
            continue;
        }
        conn.execute(
            &format!(
                "INSERT INTO {table} (track_key, position, name) VALUES (?1, ?2, ?3)"
            ),
            params![track_key, i as i64, name],
        )?;
    }
    Ok(())
}

/// Ensure the primary display album exists in the catalog + membership.
fn upsert_primary_album(
    conn: &Connection,
    track_key: &str,
    album: &str,
    artist: &str,
) -> Result<(), DbError> {
    let name = album.trim();
    if name.is_empty() {
        conn.execute(
            "DELETE FROM track_albums WHERE track_key = ?1 AND is_primary = 1",
            params![track_key],
        )?;
        return Ok(());
    }
    let artist_n = artist.trim();
    // Same display name under one artist collapses to one album_key.
    let album_key = if artist_n.is_empty() {
        name.to_lowercase()
    } else {
        format!("{}\u{241f}{}", artist_n.to_lowercase(), name.to_lowercase())
    };
    conn.execute(
        "INSERT INTO albums (album_key, name, artist) VALUES (?1, ?2, ?3)
         ON CONFLICT(album_key) DO UPDATE SET name = excluded.name, artist = excluded.artist",
        params![album_key, name, if artist_n.is_empty() { None } else { Some(artist_n) }],
    )?;
    conn.execute(
        "INSERT INTO track_albums (track_key, album_key, is_primary) VALUES (?1, ?2, 1)
         ON CONFLICT(track_key, album_key) DO UPDATE SET is_primary = 1",
        params![track_key, album_key],
    )?;
    // Only one primary per track.
    conn.execute(
        "UPDATE track_albums SET is_primary = 0
         WHERE track_key = ?1 AND album_key != ?2 AND is_primary = 1",
        params![track_key, album_key],
    )?;
    Ok(())
}

/// Upsert one metadata row (FTS + artist/genre/album joins; JSON list cols unused).
pub fn put_track_metadata(conn: &Connection, m: &TrackMetadataRow) -> Result<(), DbError> {
    let artists = parse_name_list(&m.artists_json);
    let genres = parse_name_list(&m.genres_json);
    conn.execute(
        "INSERT INTO track_metadata (
            track_key, isrc, title, artist, artists_json, multi_artist,
            album, artwork_url, artwork_provider, album_rejected, album_rejected_name,
            album_locked, artwork_rejected, lyrics, genres_json, year,
            is_thai, thai_source_url, fetched_at
         ) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19)
         ON CONFLICT(track_key) DO UPDATE SET
            isrc = excluded.isrc,
            title = excluded.title,
            artist = excluded.artist,
            multi_artist = excluded.multi_artist,
            album = excluded.album,
            artwork_url = excluded.artwork_url,
            artwork_provider = excluded.artwork_provider,
            album_rejected = excluded.album_rejected,
            album_rejected_name = excluded.album_rejected_name,
            album_locked = excluded.album_locked,
            artwork_rejected = excluded.artwork_rejected,
            lyrics = excluded.lyrics,
            year = excluded.year,
            is_thai = excluded.is_thai,
            thai_source_url = excluded.thai_source_url,
            fetched_at = excluded.fetched_at",
        params![
            m.track_key,
            m.isrc,
            m.title,
            m.artist,
            "[]", // normalized away — see track_artists
            m.multi_artist as i64,
            m.album,
            m.artwork_url,
            m.artwork_provider,
            m.album_rejected as i64,
            m.album_rejected_name,
            m.album_locked as i64,
            m.artwork_rejected as i64,
            m.lyrics,
            "[]", // normalized away — see track_genres
            m.year,
            m.is_thai as i64,
            m.thai_source_url,
            m.fetched_at,
        ],
    )?;
    replace_name_join(conn, "track_artists", &m.track_key, &artists)?;
    replace_name_join(conn, "track_genres", &m.track_key, &genres)?;
    upsert_primary_album(conn, &m.track_key, &m.album, &m.artist)?;
    Ok(())
}

/// Split legacy artists_json/genres_json columns into join tables (one-shot).
/// Idempotent: only rows that still carry non-empty list JSON.
pub fn split_metadata_json_lists(conn: &Connection) -> Result<usize, DbError> {
    let mut stmt = conn.prepare(
        "SELECT track_key, artists_json, genres_json, album, artist
         FROM track_metadata
         WHERE artists_json NOT IN ('[]', '')
            OR genres_json NOT IN ('[]', '')",
    )?;
    let rows: Vec<(String, String, String, String, String)> = stmt
        .query_map([], |r| {
            Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?))
        })?
        .collect::<Result<_, _>>()?;
    let mut n = 0;
    for (key, artists_json, genres_json, album, artist) in rows {
        if artists_json != "[]" && !artists_json.is_empty() {
            replace_name_join(conn, "track_artists", &key, &parse_name_list(&artists_json))?;
        }
        if genres_json != "[]" && !genres_json.is_empty() {
            replace_name_join(conn, "track_genres", &key, &parse_name_list(&genres_json))?;
        }
        if !album.trim().is_empty() {
            upsert_primary_album(conn, &key, &album, &artist)?;
        }
        conn.execute(
            "UPDATE track_metadata SET artists_json = '[]', genres_json = '[]' WHERE track_key = ?1",
            params![key],
        )?;
        n += 1;
    }
    Ok(n)
}

pub fn delete_track_metadata(conn: &Connection, track_key: &str) -> Result<bool, DbError> {
    let n = conn.execute("DELETE FROM track_metadata WHERE track_key = ?1", params![track_key])?;
    Ok(n > 0)
}

/// Every metadata row ordered by track key (artists/genres joined in).
pub fn list_track_metadata(conn: &Connection) -> Result<Vec<TrackMetadataRow>, DbError> {
    let sql = format!("SELECT {TRACK_METADATA_COLS} FROM track_metadata ORDER BY track_key");
    let mut stmt = conn.prepare(&sql)?;
    let rows = stmt.query_map([], track_metadata_from_row)?;
    let mut out = Vec::new();
    for row in rows {
        let mut m = row?;
        m.artists_json = join_names_json(conn, "track_artists", &m.track_key)?;
        m.genres_json = join_names_json(conn, "track_genres", &m.track_key)?;
        out.push(m);
    }
    Ok(out)
}

/// FTS5 search over title/artist/album/lyrics — returns matching track keys.
pub fn search_track_metadata_fts(
    conn: &Connection,
    query: &str,
    limit: i64,
) -> Result<Vec<String>, DbError> {
    // Escape FTS5 special chars by quoting each token as a prefix phrase.
    let tokens: Vec<String> = query
        .split_whitespace()
        .map(|t| {
            let cleaned: String = t.chars().filter(|c| c.is_alphanumeric() || *c == '_').collect();
            if cleaned.is_empty() {
                String::new()
            } else {
                format!("\"{cleaned}\"*")
            }
        })
        .filter(|t| !t.is_empty())
        .collect();
    if tokens.is_empty() {
        return Ok(Vec::new());
    }
    let match_expr = tokens.join(" ");
    let mut stmt = conn.prepare(
        "SELECT m.track_key FROM track_metadata_fts f
         JOIN track_metadata m ON m.rowid = f.rowid
         WHERE track_metadata_fts MATCH ?1
         ORDER BY rank
         LIMIT ?2",
    )?;
    let rows = stmt.query_map(params![match_expr, limit], |r| r.get::<_, String>(0))?;
    let mut out = Vec::new();
    for row in rows {
        out.push(row?);
    }
    Ok(out)
}

// ── loudness (T11 hard cutover — real columns) ──────────────────────────

#[derive(Debug, Clone, PartialEq)]
pub struct LoudnessRow {
    pub file_path: String,
    pub integrated_lufs: f64,
    pub loudness_range: f64,
    pub true_peak_dbtp: f64,
    pub chip0_99: i64,
    pub correction: String,
    pub custom_gain_db: f64,
    pub custom_limit_threshold_db: f64,
    pub analysed_at: i64,
}

pub fn replace_loudness_tracks(conn: &Connection, rows: &[LoudnessRow]) -> Result<(), DbError> {
    let tx = conn.unchecked_transaction()?;
    tx.execute("DELETE FROM loudness", [])?;
    for r in rows {
        tx.execute(
            "INSERT INTO loudness (
                file_path, integrated_lufs, loudness_range, true_peak_dbtp,
                chip0_99, correction, custom_gain_db, custom_limit_threshold_db, analysed_at
             ) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9)",
            params![
                r.file_path,
                r.integrated_lufs,
                r.loudness_range,
                r.true_peak_dbtp,
                r.chip0_99,
                r.correction,
                r.custom_gain_db,
                r.custom_limit_threshold_db,
                r.analysed_at,
            ],
        )?;
    }
    tx.commit()?;
    Ok(())
}

pub fn list_loudness_tracks(conn: &Connection) -> Result<Vec<LoudnessRow>, DbError> {
    let mut stmt = conn.prepare(
        "SELECT file_path, integrated_lufs, loudness_range, true_peak_dbtp,
                chip0_99, correction, custom_gain_db, custom_limit_threshold_db, analysed_at
         FROM loudness ORDER BY file_path",
    )?;
    let rows = stmt.query_map([], |r| {
        Ok(LoudnessRow {
            file_path: r.get(0)?,
            integrated_lufs: r.get(1)?,
            loudness_range: r.get(2)?,
            true_peak_dbtp: r.get(3)?,
            chip0_99: r.get(4)?,
            correction: r.get(5)?,
            custom_gain_db: r.get(6)?,
            custom_limit_threshold_db: r.get(7)?,
            analysed_at: r.get(8)?,
        })
    })?;
    let mut out = Vec::new();
    for row in rows {
        out.push(row?);
    }
    Ok(out)
}

/// One-row upsert — no full-table replace (per-chip writes stay O(1)).
pub fn upsert_loudness_track(conn: &Connection, r: &LoudnessRow) -> Result<(), DbError> {
    conn.execute(
        "INSERT INTO loudness (
            file_path, integrated_lufs, loudness_range, true_peak_dbtp,
            chip0_99, correction, custom_gain_db, custom_limit_threshold_db, analysed_at
         ) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9)
         ON CONFLICT(file_path) DO UPDATE SET
            integrated_lufs = excluded.integrated_lufs,
            loudness_range = excluded.loudness_range,
            true_peak_dbtp = excluded.true_peak_dbtp,
            chip0_99 = excluded.chip0_99,
            correction = excluded.correction,
            custom_gain_db = excluded.custom_gain_db,
            custom_limit_threshold_db = excluded.custom_limit_threshold_db,
            analysed_at = excluded.analysed_at",
        params![
            r.file_path,
            r.integrated_lufs,
            r.loudness_range,
            r.true_peak_dbtp,
            r.chip0_99,
            r.correction,
            r.custom_gain_db,
            r.custom_limit_threshold_db,
            r.analysed_at,
        ],
    )?;
    Ok(())
}

pub fn get_loudness_track(
    conn: &Connection,
    file_path: &str,
) -> Result<Option<LoudnessRow>, DbError> {
    let row = conn
        .query_row(
            "SELECT file_path, integrated_lufs, loudness_range, true_peak_dbtp,
                    chip0_99, correction, custom_gain_db, custom_limit_threshold_db, analysed_at
             FROM loudness WHERE file_path = ?1",
            params![file_path],
            |r| {
                Ok(LoudnessRow {
                    file_path: r.get(0)?,
                    integrated_lufs: r.get(1)?,
                    loudness_range: r.get(2)?,
                    true_peak_dbtp: r.get(3)?,
                    chip0_99: r.get(4)?,
                    correction: r.get(5)?,
                    custom_gain_db: r.get(6)?,
                    custom_limit_threshold_db: r.get(7)?,
                    analysed_at: r.get(8)?,
                })
            },
        )
        .optional()?;
    Ok(row)
}

#[derive(Debug, Clone, PartialEq)]
pub struct PlaylistLoudnessRow {
    pub playlist_id: String,
    pub mean_lufs: f64,
    pub analysed_count: i64,
    pub total_members: i64,
    pub updated_at: i64,
}

pub fn replace_playlist_loudness(
    conn: &Connection,
    rows: &[PlaylistLoudnessRow],
) -> Result<(), DbError> {
    let tx = conn.unchecked_transaction()?;
    tx.execute("DELETE FROM playlist_loudness", [])?;
    for r in rows {
        tx.execute(
            "INSERT INTO playlist_loudness (
                playlist_id, mean_lufs, analysed_count, total_members, updated_at
             ) VALUES (?1,?2,?3,?4,?5)",
            params![r.playlist_id, r.mean_lufs, r.analysed_count, r.total_members, r.updated_at],
        )?;
    }
    tx.commit()?;
    Ok(())
}

pub fn list_playlist_loudness(conn: &Connection) -> Result<Vec<PlaylistLoudnessRow>, DbError> {
    let mut stmt = conn.prepare(
        "SELECT playlist_id, mean_lufs, analysed_count, total_members, updated_at
         FROM playlist_loudness ORDER BY playlist_id",
    )?;
    let rows = stmt.query_map([], |r| {
        Ok(PlaylistLoudnessRow {
            playlist_id: r.get(0)?,
            mean_lufs: r.get(1)?,
            analysed_count: r.get(2)?,
            total_members: r.get(3)?,
            updated_at: r.get(4)?,
        })
    })?;
    let mut out = Vec::new();
    for row in rows {
        out.push(row?);
    }
    Ok(out)
}

/// One-row upsert for a playlist mean profile.
pub fn upsert_playlist_loudness(
    conn: &Connection,
    r: &PlaylistLoudnessRow,
) -> Result<(), DbError> {
    conn.execute(
        "INSERT INTO playlist_loudness (
            playlist_id, mean_lufs, analysed_count, total_members, updated_at
         ) VALUES (?1,?2,?3,?4,?5)
         ON CONFLICT(playlist_id) DO UPDATE SET
            mean_lufs = excluded.mean_lufs,
            analysed_count = excluded.analysed_count,
            total_members = excluded.total_members,
            updated_at = excluded.updated_at",
        params![r.playlist_id, r.mean_lufs, r.analysed_count, r.total_members, r.updated_at],
    )?;
    Ok(())
}

pub fn get_playlist_loudness(
    conn: &Connection,
    playlist_id: &str,
) -> Result<Option<PlaylistLoudnessRow>, DbError> {
    let row = conn
        .query_row(
            "SELECT playlist_id, mean_lufs, analysed_count, total_members, updated_at
             FROM playlist_loudness WHERE playlist_id = ?1",
            params![playlist_id],
            |r| {
                Ok(PlaylistLoudnessRow {
                    playlist_id: r.get(0)?,
                    mean_lufs: r.get(1)?,
                    analysed_count: r.get(2)?,
                    total_members: r.get(3)?,
                    updated_at: r.get(4)?,
                })
            },
        )
        .optional()?;
    Ok(row)
}

// ── fingerprints (T11) ──────────────────────────────────────────────────

#[derive(Debug, Clone, PartialEq)]
pub struct FingerprintRow {
    pub file_path: String,
    pub size_bytes: i64,
    pub head_hash: String,
    pub tail_hash: String,
    /// JSON object — Kotlin `TrackTags`.
    pub tags_json: String,
    pub updated_at: i64,
}

pub fn replace_fingerprints(conn: &Connection, rows: &[FingerprintRow]) -> Result<(), DbError> {
    let tx = conn.unchecked_transaction()?;
    tx.execute("DELETE FROM fingerprints", [])?;
    for r in rows {
        tx.execute(
            "INSERT INTO fingerprints (file_path, size_bytes, head_hash, tail_hash, tags_json, updated_at)
             VALUES (?1,?2,?3,?4,?5,?6)",
            params![r.file_path, r.size_bytes, r.head_hash, r.tail_hash, r.tags_json, r.updated_at],
        )?;
    }
    tx.commit()?;
    Ok(())
}

pub fn list_fingerprints(conn: &Connection) -> Result<Vec<FingerprintRow>, DbError> {
    let mut stmt = conn.prepare(
        "SELECT file_path, size_bytes, head_hash, tail_hash, tags_json, updated_at
         FROM fingerprints ORDER BY file_path",
    )?;
    let rows = stmt.query_map([], |r| {
        Ok(FingerprintRow {
            file_path: r.get(0)?,
            size_bytes: r.get(1)?,
            head_hash: r.get(2)?,
            tail_hash: r.get(3)?,
            tags_json: r.get(4)?,
            updated_at: r.get(5)?,
        })
    })?;
    let mut out = Vec::new();
    for row in rows {
        out.push(row?);
    }
    Ok(out)
}

// ── playback_state (T11 — single row id=1) ──────────────────────────────

#[derive(Debug, Clone, PartialEq, Default)]
pub struct PlaybackStateRow {
    pub active_playlist_id: Option<String>,
    pub shuffle: bool,
    pub mode: String,
    /// JSON object — Kotlin `Map<String, PlaylistProgress>`.
    pub by_playlist_json: String,
    pub updated_at: i64,
}

pub fn get_playback_state(conn: &Connection) -> Result<PlaybackStateRow, DbError> {
    let row = conn
        .query_row(
            "SELECT active_playlist_id, shuffle, mode, by_playlist_json, updated_at
             FROM playback_state WHERE id = 1",
            [],
            |r| {
                Ok(PlaybackStateRow {
                    active_playlist_id: r.get(0)?,
                    shuffle: r.get::<_, i64>(1)? != 0,
                    mode: r.get(2)?,
                    by_playlist_json: r.get(3)?,
                    updated_at: r.get(4)?,
                })
            },
        )
        .optional()?;
    Ok(row.unwrap_or_default())
}

pub fn save_playback_state(conn: &Connection, s: &PlaybackStateRow) -> Result<(), DbError> {
    conn.execute(
        "INSERT INTO playback_state (id, active_playlist_id, shuffle, mode, by_playlist_json, updated_at)
         VALUES (1, ?1, ?2, ?3, ?4, ?5)
         ON CONFLICT(id) DO UPDATE SET
            active_playlist_id = excluded.active_playlist_id,
            shuffle = excluded.shuffle,
            mode = excluded.mode,
            by_playlist_json = excluded.by_playlist_json,
            updated_at = excluded.updated_at",
        params![
            s.active_playlist_id,
            s.shuffle as i64,
            s.mode,
            s.by_playlist_json,
            if s.updated_at > 0 { s.updated_at } else { now_secs() },
        ],
    )?;
    Ok(())
}

// ── quarantine (T11) ────────────────────────────────────────────────────

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct QuarantineRow {
    pub file_path: String,
    pub mtime_ms: i64,
    pub size_bytes: i64,
}

pub fn replace_quarantine(conn: &Connection, rows: &[QuarantineRow]) -> Result<(), DbError> {
    let tx = conn.unchecked_transaction()?;
    tx.execute("DELETE FROM quarantine", [])?;
    for r in rows {
        tx.execute(
            "INSERT OR REPLACE INTO quarantine (file_path, mtime_ms, size_bytes) VALUES (?1,?2,?3)",
            params![r.file_path, r.mtime_ms, r.size_bytes],
        )?;
    }
    tx.commit()?;
    Ok(())
}

pub fn list_quarantine(conn: &Connection) -> Result<Vec<QuarantineRow>, DbError> {
    let mut stmt =
        conn.prepare("SELECT file_path, mtime_ms, size_bytes FROM quarantine ORDER BY file_path")?;
    let rows = stmt.query_map([], |r| {
        Ok(QuarantineRow {
            file_path: r.get(0)?,
            mtime_ms: r.get(1)?,
            size_bytes: r.get(2)?,
        })
    })?;
    let mut out = Vec::new();
    for row in rows {
        out.push(row?);
    }
    Ok(out)
}

// ── waveforms (T11) ─────────────────────────────────────────────────────

#[derive(Debug, Clone, PartialEq)]
pub struct WaveformRow {
    pub file_path: String,
    pub peaks_json: String,
    pub freqs_json: String,
    pub duration_ms: i64,
    pub analysed_at: i64,
}

pub fn replace_waveforms(conn: &Connection, rows: &[WaveformRow]) -> Result<(), DbError> {
    let tx = conn.unchecked_transaction()?;
    tx.execute("DELETE FROM waveforms", [])?;
    for r in rows {
        tx.execute(
            "INSERT INTO waveforms (file_path, peaks_json, freqs_json, duration_ms, analysed_at)
             VALUES (?1,?2,?3,?4,?5)",
            params![r.file_path, r.peaks_json, r.freqs_json, r.duration_ms, r.analysed_at],
        )?;
    }
    tx.commit()?;
    Ok(())
}

pub fn list_waveforms(conn: &Connection) -> Result<Vec<WaveformRow>, DbError> {
    let mut stmt = conn.prepare(
        "SELECT file_path, peaks_json, freqs_json, duration_ms, analysed_at
         FROM waveforms ORDER BY file_path",
    )?;
    let rows = stmt.query_map([], |r| {
        Ok(WaveformRow {
            file_path: r.get(0)?,
            peaks_json: r.get(1)?,
            freqs_json: r.get(2)?,
            duration_ms: r.get(3)?,
            analysed_at: r.get(4)?,
        })
    })?;
    let mut out = Vec::new();
    for row in rows {
        out.push(row?);
    }
    Ok(out)
}

// ── Settings (single row id=1) ──────────────────────────────────────────

#[derive(Debug, Clone, PartialEq)]
pub struct SettingsRow {
    pub volume: f64,
    pub match_threshold: f64,
    pub youtube_batch_min_score: f64,
    pub loudness_balance: bool,
    pub show_loudness_chips: bool,
    pub library_roots_json: String,
}

impl Default for SettingsRow {
    fn default() -> Self {
        Self {
            volume: 1.0,
            match_threshold: 0.75,
            youtube_batch_min_score: 0.85,
            loudness_balance: false,
            show_loudness_chips: true,
            library_roots_json: "[]".to_string(),
        }
    }
}

pub fn get_settings(conn: &Connection) -> Result<SettingsRow, DbError> {
    let row = conn
        .query_row(
            "SELECT volume, match_threshold, youtube_batch_min_score,
                    loudness_balance, show_loudness_chips, library_roots_json
             FROM settings WHERE id = 1",
            [],
            |r| {
                Ok(SettingsRow {
                    volume: r.get(0)?,
                    match_threshold: r.get(1)?,
                    youtube_batch_min_score: r.get(2)?,
                    loudness_balance: r.get::<_, i64>(3)? != 0,
                    show_loudness_chips: r.get::<_, i64>(4)? != 0,
                    library_roots_json: r.get(5)?,
                })
            },
        )
        .optional()?;
    Ok(row.unwrap_or_default())
}

pub fn upsert_settings(conn: &Connection, s: &SettingsRow) -> Result<(), DbError> {
    conn.execute(
        "INSERT INTO settings (
            id, volume, match_threshold, youtube_batch_min_score,
            loudness_balance, show_loudness_chips, library_roots_json, updated_at
         ) VALUES (1, ?1, ?2, ?3, ?4, ?5, ?6, ?7)
         ON CONFLICT(id) DO UPDATE SET
            volume = excluded.volume,
            match_threshold = excluded.match_threshold,
            youtube_batch_min_score = excluded.youtube_batch_min_score,
            loudness_balance = excluded.loudness_balance,
            show_loudness_chips = excluded.show_loudness_chips,
            library_roots_json = excluded.library_roots_json,
            updated_at = excluded.updated_at",
        params![
            s.volume,
            s.match_threshold,
            s.youtube_batch_min_score,
            s.loudness_balance as i64,
            s.show_loudness_chips as i64,
            s.library_roots_json,
            now_secs(),
        ],
    )?;
    Ok(())
}

// ── local_tracks ────────────────────────────────────────────────────────

#[derive(Debug, Clone, PartialEq, Default)]
pub struct LocalTrackRow {
    pub file_path: String,
    pub display_path: Option<String>,
    pub title: Option<String>,
    pub artist: Option<String>,
    pub album: Option<String>,
    pub duration_ms: Option<i64>,
    pub track_number: Option<i64>,
    pub isrc: Option<String>,
    pub file_format: Option<String>,
    pub file_size_bytes: Option<i64>,
    /// `RowMark` name (`SKIP` / `DELETE`) or null.
    pub mark: Option<String>,
}

pub fn insert_local_track(conn: &Connection, t: &LocalTrackRow) -> Result<(), DbError> {
    conn.execute(
        "INSERT INTO local_tracks (
            file_path, display_path, title, artist, album, duration_ms,
            track_number, isrc, file_format, file_size_bytes, mark, scanned_at
         ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12)
         ON CONFLICT(file_path) DO UPDATE SET
            display_path = excluded.display_path,
            title = excluded.title,
            artist = excluded.artist,
            album = excluded.album,
            duration_ms = excluded.duration_ms,
            track_number = excluded.track_number,
            isrc = excluded.isrc,
            file_format = excluded.file_format,
            file_size_bytes = excluded.file_size_bytes,
            mark = excluded.mark,
            scanned_at = excluded.scanned_at",
        params![
            t.file_path,
            t.display_path,
            t.title,
            t.artist,
            t.album,
            t.duration_ms,
            t.track_number,
            t.isrc,
            t.file_format,
            t.file_size_bytes,
            t.mark,
            now_secs(),
        ],
    )?;
    Ok(())
}

const LOCAL_TRACK_COLS: &str = "file_path, display_path, title, artist, album, duration_ms,
    track_number, isrc, file_format, file_size_bytes, mark";

fn local_track_from_row(r: &rusqlite::Row<'_>) -> rusqlite::Result<LocalTrackRow> {
    Ok(LocalTrackRow {
        file_path: r.get(0)?,
        display_path: r.get(1)?,
        title: r.get(2)?,
        artist: r.get(3)?,
        album: r.get(4)?,
        duration_ms: r.get(5)?,
        track_number: r.get(6)?,
        isrc: r.get(7)?,
        file_format: r.get(8)?,
        file_size_bytes: r.get(9)?,
        mark: r.get(10)?,
    })
}

pub fn get_local_track(conn: &Connection, file_path: &str) -> Result<Option<LocalTrackRow>, DbError> {
    let sql = format!("SELECT {LOCAL_TRACK_COLS} FROM local_tracks WHERE file_path = ?1");
    let row = conn
        .query_row(&sql, params![file_path], local_track_from_row)
        .optional()?;
    Ok(row)
}

/// All library rows ordered by file path (flag-gated loadLibrary / verify).
pub fn list_local_tracks(conn: &Connection) -> Result<Vec<LocalTrackRow>, DbError> {
    let sql = format!("SELECT {LOCAL_TRACK_COLS} FROM local_tracks ORDER BY file_path");
    let mut stmt = conn.prepare(&sql)?;
    let rows = stmt.query_map([], local_track_from_row)?;
    let mut out = Vec::new();
    for row in rows {
        out.push(row?);
    }
    Ok(out)
}

pub fn count_local_tracks(conn: &Connection) -> Result<i64, DbError> {
    Ok(conn.query_row("SELECT COUNT(*) FROM local_tracks", [], |r| r.get(0))?)
}

fn now_secs() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

// ── Errors ──────────────────────────────────────────────────────────────

#[derive(Debug)]
pub enum DbError {
    Sqlite(rusqlite::Error),
    Io(std::io::Error),
}

impl std::fmt::Display for DbError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            DbError::Sqlite(e) => write!(f, "sqlite: {e}"),
            DbError::Io(e) => write!(f, "io: {e}"),
        }
    }
}

impl std::error::Error for DbError {}

impl From<rusqlite::Error> for DbError {
    fn from(e: rusqlite::Error) -> Self {
        DbError::Sqlite(e)
    }
}

impl From<std::io::Error> for DbError {
    fn from(e: std::io::Error) -> Self {
        DbError::Io(e)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_db() -> (tempfile::TempDir, Connection) {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("slotify-test.db");
        let conn = open_database(&path).unwrap();
        (dir, conn)
    }

    #[test]
    fn open_applies_schema_v1() {
        let (_dir, conn) = temp_db();
        let version: i64 = conn.query_row("PRAGMA user_version", [], |r| r.get(0)).unwrap();
        assert_eq!(version, SCHEMA_VERSION);
        let n: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='settings'",
                [],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(n, 1);
    }

    #[test]
    fn migrate_is_idempotent() {
        let (_dir, conn) = temp_db();
        migrate_to_latest(&conn).unwrap();
        migrate_to_latest(&conn).unwrap();
        let version: i64 = conn.query_row("PRAGMA user_version", [], |r| r.get(0)).unwrap();
        assert_eq!(version, SCHEMA_VERSION);
    }

    #[test]
    fn settings_round_trip() {
        let (_dir, conn) = temp_db();
        let mut s = SettingsRow::default();
        s.volume = 0.42;
        s.loudness_balance = true;
        s.library_roots_json = r#"["/sdcard/Music"]"#.into();
        upsert_settings(&conn, &s).unwrap();
        let got = get_settings(&conn).unwrap();
        assert_eq!(got, s);

        s.volume = 0.9;
        upsert_settings(&conn, &s).unwrap();
        assert!((get_settings(&conn).unwrap().volume - 0.9).abs() < f64::EPSILON);
    }

    #[test]
    fn local_tracks_round_trip() {
        let (_dir, conn) = temp_db();
        let t = LocalTrackRow {
            file_path: "/music/Artist - Song.opus".into(),
            title: Some("Song".into()),
            artist: Some("Artist".into()),
            album: Some("Album".into()),
            duration_ms: Some(180_000),
            track_number: Some(3),
            isrc: Some("USUM71200001".into()),
            file_format: Some("opus".into()),
            file_size_bytes: Some(4_200_000),
            mark: Some("SKIP".into()),
            display_path: Some("Artist/Song.opus".into()),
            ..Default::default()
        };
        insert_local_track(&conn, &t).unwrap();
        assert_eq!(count_local_tracks(&conn).unwrap(), 1);
        let got = get_local_track(&conn, &t.file_path).unwrap().unwrap();
        assert_eq!(got, t);

        // Upsert same path
        insert_local_track(&conn, &LocalTrackRow {
            title: Some("Song (Edit)".into()),
            ..t.clone()
        })
        .unwrap();
        assert_eq!(count_local_tracks(&conn).unwrap(), 1);
        let got = get_local_track(&conn, &t.file_path).unwrap().unwrap();
        assert_eq!(got.title.as_deref(), Some("Song (Edit)"));

        // list_local_tracks returns every row (flag-gated loadLibrary)
        let all = list_local_tracks(&conn).unwrap();
        assert_eq!(all.len(), 1);
        assert_eq!(all[0].file_path, t.file_path);
        assert_eq!(all[0].mark.as_deref(), Some("SKIP"));
        assert_eq!(all[0].isrc.as_deref(), Some("USUM71200001"));
    }

    #[test]
    fn open_existing_file_is_safe_upgrade_path() {
        // Simulates a phone that only has JSON today: we create the DB file
        // once; later app versions reopen the same path without data loss.
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("slotify.db");
        {
            let conn = open_database(&path).unwrap();
            upsert_settings(&conn, &SettingsRow::default()).unwrap();
            insert_local_track(
                &conn,
                &LocalTrackRow {
                    file_path: "/a.opus".into(),
                    ..Default::default()
                },
            )
            .unwrap();
        }
        let conn = open_database(&path).unwrap();
        assert_eq!(count_local_tracks(&conn).unwrap(), 1);
        assert_eq!(get_settings(&conn).unwrap(), SettingsRow::default());
    }

    #[test]
    fn app_document_round_trip() {
        let (_dir, conn) = temp_db();
        assert!(get_app_document(&conn, "playlists").unwrap().is_none());
        let payload = r#"[{"remote":{"id":"p1","name":"Mix"}}]"#;
        save_app_document(&conn, "playlists", payload).unwrap();
        assert_eq!(
            get_app_document(&conn, "playlists").unwrap().as_deref(),
            Some(payload),
        );
        save_app_document(&conn, "playlists", "[]").unwrap();
        assert_eq!(
            get_app_document(&conn, "playlists").unwrap().as_deref(),
            Some("[]"),
        );
    }

    #[test]
    fn manual_links_replace_and_list() {
        let (_dir, conn) = temp_db();
        replace_manual_links(
            &conn,
            &[
                ManualLinkRow {
                    playlist_id: "p1".into(),
                    track_key: "k1".into(),
                    file_path: "/m/a.opus".into(),
                },
                ManualLinkRow {
                    playlist_id: "p1".into(),
                    track_key: "k2".into(),
                    file_path: "/m/b.opus".into(),
                },
            ],
        )
        .unwrap();
        let rows = list_manual_links(&conn).unwrap();
        assert_eq!(rows.len(), 2);
        assert_eq!(rows[0].track_key, "k1");

        replace_manual_links(
            &conn,
            &[ManualLinkRow {
                playlist_id: "p2".into(),
                track_key: "k9".into(),
                file_path: "/m/z.opus".into(),
            }],
        )
        .unwrap();
        let rows = list_manual_links(&conn).unwrap();
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].playlist_id, "p2");
    }

    #[test]
    fn track_metadata_round_trip_and_fts() {
        let (_dir, conn) = temp_db();
        let m = TrackMetadataRow {
            track_key: "lib:/m/a.opus".into(),
            isrc: "USUM71200001".into(),
            title: "Bohemian Rhapsody".into(),
            artist: "Queen; David Bowie".into(),
            artists_json: r#"["Queen","David Bowie"]"#.into(),
            multi_artist: true,
            album: "A Night at the Opera".into(),
            artwork_url: Some("https://example.com/art.jpg".into()),
            artwork_provider: Some("coverartarchive".into()),
            album_rejected: false,
            album_rejected_name: None,
            album_locked: true,
            artwork_rejected: false,
            lyrics: Some("Is this the real life?".into()),
            genres_json: r#"["rock","opera"]"#.into(),
            year: Some(1975),
            is_thai: false,
            thai_source_url: None,
            fetched_at: 1_700_000_000,
        };
        put_track_metadata(&conn, &m).unwrap();
        let got = get_track_metadata(&conn, &m.track_key).unwrap().unwrap();
        assert_eq!(got.title, m.title);
        assert_eq!(got.artists_json, m.artists_json);
        assert_eq!(got.genres_json, m.genres_json);
        assert_eq!(got.album, m.album);

        // Normalized tables — not JSON list columns.
        let artist_count: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM track_artists WHERE track_key = ?1",
                params![m.track_key],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(artist_count, 2);
        let genre_count: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM track_genres WHERE track_key = ?1",
                params![m.track_key],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(genre_count, 2);
        let primary_album: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM track_albums WHERE track_key = ?1 AND is_primary = 1",
                params![m.track_key],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(primary_album, 1);

        // FTS still works after normalised put
        let hits = search_track_metadata_fts(&conn, "bohemian queen", 10).unwrap();
        assert_eq!(hits, vec![m.track_key.clone()]);

        // Upsert changes joins
        let updated = TrackMetadataRow {
            artists_json: r#"["Queen"]"#.into(),
            genres_json: r#"["rock"]"#.into(),
            ..m.clone()
        };
        put_track_metadata(&conn, &updated).unwrap();
        let got = get_track_metadata(&conn, &m.track_key).unwrap().unwrap();
        assert_eq!(got.artists_json, r#"["Queen"]"#);
        assert_eq!(got.genres_json, r#"["rock"]"#);
        assert_eq!(list_track_metadata(&conn).unwrap().len(), 1);

        assert!(delete_track_metadata(&conn, &m.track_key).unwrap());
        assert!(get_track_metadata(&conn, &m.track_key).unwrap().is_none());
        assert!(search_track_metadata_fts(&conn, "bohemian", 10).unwrap().is_empty());
        let orphans: i64 = conn
            .query_row("SELECT COUNT(*) FROM track_artists", [], |r| r.get(0))
            .unwrap();
        assert_eq!(orphans, 0, "CASCADE should remove join rows");
    }
}
