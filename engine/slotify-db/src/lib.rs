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
/// v3: relational metaplaylists (header + members + tracks; no payload_json).
pub const SCHEMA_VERSION: i64 = 3;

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
    if version < 3 {
        rebuild_metaplaylists_relational(conn)?;
    }
    conn.pragma_update(None, "user_version", SCHEMA_VERSION)?;
    // Bookkeeping row (schema_migrations is created by the script above).
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0);
    conn.execute(
        "INSERT OR IGNORE INTO schema_migrations (version, applied_at, name) VALUES (?1, ?2, ?3)",
        params![SCHEMA_VERSION, now, "slotify-v3"],
    )?;
    // One-shot: split legacy artists_json/genres_json into join tables.
    split_metadata_json_lists(conn)?;
    Ok(())
}

/// v3: replace legacy `metaplaylists(payload_json)` with header + child rows.
/// Old payload rows are **not** imported (no JSON repair path).
fn rebuild_metaplaylists_relational(conn: &Connection) -> Result<(), DbError> {
    let has_payload: bool = {
        let mut stmt = conn.prepare("PRAGMA table_info(metaplaylists)")?;
        let mut rows = stmt.query([])?;
        let mut found = false;
        while let Some(row) = rows.next()? {
            let name: String = row.get(1)?;
            if name == "payload_json" {
                found = true;
                break;
            }
        }
        found
    };
    if !has_payload {
        // Fresh DB (or already relational) — SCHEMA_V1 IF NOT EXISTS is enough.
        return Ok(());
    }
    let tx = conn.unchecked_transaction()?;
    tx.execute("DROP TABLE IF EXISTS metaplaylist_tracks", [])?;
    tx.execute("DROP TABLE IF EXISTS metaplaylist_members", [])?;
    tx.execute("DROP TABLE IF EXISTS metaplaylists", [])?;
    tx.execute_batch(
        "CREATE TABLE metaplaylists (
  id            TEXT PRIMARY KEY,
  name          TEXT NOT NULL,
  mode          TEXT NOT NULL DEFAULT 'FOLD_LINEAR',
  created_at    INTEGER NOT NULL DEFAULT 0,
  last_added_at INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE metaplaylist_members (
  metaplay_id  TEXT NOT NULL REFERENCES metaplaylists(id) ON DELETE CASCADE,
  position     INTEGER NOT NULL,
  kind         TEXT NOT NULL,
  ref          TEXT NOT NULL,
  label        TEXT NOT NULL,
  album_artist TEXT,
  PRIMARY KEY (metaplay_id, position)
);
CREATE TABLE metaplaylist_tracks (
  metaplay_id TEXT NOT NULL REFERENCES metaplaylists(id) ON DELETE CASCADE,
  position    INTEGER NOT NULL,
  file_path   TEXT NOT NULL,
  PRIMARY KEY (metaplay_id, position)
);",
    )?;
    // Stale JSON aggregate must not be read after the cutover.
    tx.execute("DELETE FROM app_documents WHERE name = 'metaplaylists'", [])?;
    tx.commit()?;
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

// ── track_metadata + FTS (T11 / schema purge) ──────────────────────────

/// Curated metadata row. DB stores only 1:1 scalars; list/reject fields are
/// wire-only and round-trip through join tables (`track_artists`, …).
#[derive(Debug, Clone, PartialEq, Default)]
pub struct TrackMetadataRow {
    pub track_key: String,
    pub isrc: String,
    pub title: String,
    pub artist: String,
    /// Wire: artist names (loaded from / written to `track_artists`).
    pub artists_json: String,
    pub multi_artist: bool,
    pub album: String,
    pub artwork_url: Option<String>,
    pub artwork_provider: Option<String>,
    /// Wire: true when the current album name is on the ban list.
    pub album_rejected: bool,
    /// Wire: most recent banned album title (legacy single-name field).
    pub album_rejected_name: Option<String>,
    /// Wire: every banned album title (`track_album_rejects`).
    pub album_rejected_names_json: String,
    pub album_locked: bool,
    /// Wire: true when any artwork URL is banned.
    pub artwork_rejected: bool,
    /// Wire: every banned artwork URL (`track_artwork_rejects`).
    pub artwork_rejected_urls_json: String,
    pub lyrics: Option<String>,
    /// Wire: genre names (loaded from / written to `track_genres`).
    pub genres_json: String,
    pub year: Option<i64>,
    pub is_thai: bool,
    pub thai_source_url: Option<String>,
    pub fetched_at: i64,
}

const TRACK_METADATA_COLS: &str = "track_key, isrc, title, artist, multi_artist,
    album, artwork_url, artwork_provider, album_locked, lyrics,
    year, is_thai, thai_source_url, fetched_at";

fn track_metadata_from_row(r: &rusqlite::Row<'_>) -> rusqlite::Result<TrackMetadataRow> {
    Ok(TrackMetadataRow {
        track_key: r.get(0)?,
        isrc: r.get(1)?,
        title: r.get(2)?,
        artist: r.get(3)?,
        multi_artist: r.get::<_, i64>(4)? != 0,
        album: r.get(5)?,
        artwork_url: r.get(6)?,
        artwork_provider: r.get(7)?,
        album_locked: r.get::<_, i64>(8)? != 0,
        lyrics: r.get(9)?,
        year: r.get(10)?,
        is_thai: r.get::<_, i64>(11)? != 0,
        thai_source_url: r.get(12)?,
        fetched_at: r.get(13)?,
        // filled from joins in get/list
        artists_json: "[]".into(),
        genres_json: "[]".into(),
        album_rejected: false,
        album_rejected_name: None,
        album_rejected_names_json: "[]".into(),
        artwork_rejected: false,
        artwork_rejected_urls_json: "[]".into(),
    })
}

fn join_names_json(conn: &Connection, table: &str, track_key: &str) -> Result<String, DbError> {
    let sql = format!("SELECT name FROM {table} WHERE track_key = ?1 ORDER BY position");
    let mut stmt = conn.prepare(&sql)?;
    let names: Vec<String> = stmt
        .query_map(params![track_key], |r| r.get::<_, String>(0))?
        .collect::<Result<_, _>>()?;
    Ok(serde_json::to_string(&names).unwrap_or_else(|_| "[]".into()))
}

fn join_reject_json(conn: &Connection, table: &str, col: &str, track_key: &str) -> Result<String, DbError> {
    // table/col are static identifiers from this module only.
    let sql = format!("SELECT {col} FROM {table} WHERE track_key = ?1 ORDER BY {col}");
    let mut stmt = conn.prepare(&sql)?;
    let names: Vec<String> = stmt
        .query_map(params![track_key], |r| r.get::<_, String>(0))?
        .collect::<Result<_, _>>()?;
    Ok(serde_json::to_string(&names).unwrap_or_else(|_| "[]".into()))
}

fn parse_name_list(json: &str) -> Vec<String> {
    serde_json::from_str::<Vec<String>>(json).unwrap_or_default()
}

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
            &format!("INSERT INTO {table} (track_key, position, name) VALUES (?1, ?2, ?3)"),
            params![track_key, i as i64, name],
        )?;
    }
    Ok(())
}

fn replace_reject_join(
    conn: &Connection,
    table: &str,
    col: &str,
    track_key: &str,
    values: &[String],
) -> Result<(), DbError> {
    conn.execute(
        &format!("DELETE FROM {table} WHERE track_key = ?1"),
        params![track_key],
    )?;
    for v in values {
        if v.trim().is_empty() {
            continue;
        }
        conn.execute(
            &format!("INSERT OR IGNORE INTO {table} (track_key, {col}) VALUES (?1, ?2)"),
            params![track_key, v],
        )?;
    }
    Ok(())
}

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
    conn.execute(
        "UPDATE track_albums SET is_primary = 0
         WHERE track_key = ?1 AND album_key != ?2 AND is_primary = 1",
        params![track_key, album_key],
    )?;
    Ok(())
}

fn hydrate_joins(conn: &Connection, m: &mut TrackMetadataRow) -> Result<(), DbError> {
    m.artists_json = join_names_json(conn, "track_artists", &m.track_key)?;
    m.genres_json = join_names_json(conn, "track_genres", &m.track_key)?;
    m.album_rejected_names_json = join_reject_json(
        conn,
        "track_album_rejects",
        "name",
        &m.track_key,
    )?;
    m.artwork_rejected_urls_json = join_reject_json(
        conn,
        "track_artwork_rejects",
        "url",
        &m.track_key,
    )?;
    let names = parse_name_list(&m.album_rejected_names_json);
    m.album_rejected = !names.is_empty();
    m.album_rejected_name = names.last().cloned();
    m.artwork_rejected = !parse_name_list(&m.artwork_rejected_urls_json).is_empty();
    Ok(())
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
        hydrate_joins(conn, m)?;
    }
    Ok(row)
}

/// Upsert 1:1 scalars + replace artist/genre/album/reject joins.
pub fn put_track_metadata(conn: &Connection, m: &TrackMetadataRow) -> Result<(), DbError> {
    let artists = parse_name_list(&m.artists_json);
    let genres = parse_name_list(&m.genres_json);
    let album_bans = {
        let mut v = parse_name_list(&m.album_rejected_names_json);
        if let Some(n) = m.album_rejected_name.as_ref().map(|s| s.trim().to_string()) {
            if !n.is_empty() && !v.iter().any(|x| x.eq_ignore_ascii_case(&n)) {
                v.push(n);
            }
        }
        if m.album_rejected && v.is_empty() {
            // legacy boolean without name — nothing to ban
        }
        v
    };
    let art_bans = parse_name_list(&m.artwork_rejected_urls_json);

    conn.execute(
        "INSERT INTO track_metadata (
            track_key, isrc, title, artist, multi_artist,
            album, artwork_url, artwork_provider, album_locked, lyrics,
            year, is_thai, thai_source_url, fetched_at
         ) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14)
         ON CONFLICT(track_key) DO UPDATE SET
            isrc = excluded.isrc,
            title = excluded.title,
            artist = excluded.artist,
            multi_artist = excluded.multi_artist,
            album = excluded.album,
            artwork_url = excluded.artwork_url,
            artwork_provider = excluded.artwork_provider,
            album_locked = excluded.album_locked,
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
            m.multi_artist as i64,
            m.album,
            m.artwork_url,
            m.artwork_provider,
            m.album_locked as i64,
            m.lyrics,
            m.year,
            m.is_thai as i64,
            m.thai_source_url,
            m.fetched_at,
        ],
    )?;
    replace_name_join(conn, "track_artists", &m.track_key, &artists)?;
    replace_name_join(conn, "track_genres", &m.track_key, &genres)?;
    replace_reject_join(conn, "track_album_rejects", "name", &m.track_key, &album_bans)?;
    replace_reject_join(conn, "track_artwork_rejects", "url", &m.track_key, &art_bans)?;
    upsert_primary_album(conn, &m.track_key, &m.album, &m.artist)?;
    Ok(())
}

/// No-op kept for migrate_to_latest callers — legacy JSON list columns are
/// gone from the schema; joins are written only via put_track_metadata.
pub fn split_metadata_json_lists(_conn: &Connection) -> Result<usize, DbError> {
    Ok(0)
}

// ── Sidecar outbox (T14 — enqueue same txn as metadata writes) ──────────

/// Intent to write one `slotify-metadata.json` after the metadata txn commits.
/// `payload_json` is the **full next** directory sidecar document; `content_hash`
/// lets the T15 drain skip no-op rewrites.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SidecarEnqueue {
    pub kind: String,
    pub dir_path: String,
    pub file_name: String,
    pub payload_json: String,
    pub content_hash: String,
}

/// Insert one outbox row; returns the new row id.
pub fn enqueue_sidecar_write(conn: &Connection, e: &SidecarEnqueue) -> Result<i64, DbError> {
    let now = now_secs();
    conn.execute(
        "INSERT INTO sidecar_outbox (
            kind, dir_path, file_name, payload_json, content_hash,
            attempts, next_retry_at, last_error, created_at, updated_at
         ) VALUES (?1, ?2, ?3, ?4, ?5, 0, 0, NULL, ?6, ?6)",
        params![
            e.kind,
            e.dir_path,
            e.file_name,
            e.payload_json,
            e.content_hash,
            now
        ],
    )?;
    Ok(conn.last_insert_rowid())
}

/// Mark one outbox row done after a successful FS write (delete — drain owns
/// the row until complete). True when a row existed.
pub fn complete_sidecar_outbox(conn: &Connection, id: i64) -> Result<bool, DbError> {
    let n = conn.execute("DELETE FROM sidecar_outbox WHERE id = ?1", params![id])?;
    Ok(n > 0)
}

/// Pending outbox rows (T15 drain / diagnostics).
pub fn count_sidecar_outbox(conn: &Connection) -> Result<i64, DbError> {
    Ok(conn.query_row("SELECT COUNT(*) FROM sidecar_outbox", [], |r| r.get(0))?)
}

/// One `sidecar_outbox` row claimed for drain.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SidecarOutboxRow {
    pub id: i64,
    pub kind: String,
    pub dir_path: String,
    pub file_name: String,
    pub payload_json: String,
    pub content_hash: String,
    pub attempts: i64,
    pub next_retry_at: i64,
    pub last_error: Option<String>,
}

/// Attempts before a row is parked (no longer due until far future).
pub const OUTBOX_MAX_ATTEMPTS: i64 = 8;
/// Park horizon (~10 years) — treated as dead until manual intervention.
pub const OUTBOX_PARK_SECS: i64 = 10 * 365 * 24 * 3600;

fn outbox_from_row(r: &rusqlite::Row<'_>) -> rusqlite::Result<SidecarOutboxRow> {
    Ok(SidecarOutboxRow {
        id: r.get(0)?,
        kind: r.get(1)?,
        dir_path: r.get(2)?,
        file_name: r.get(3)?,
        payload_json: r.get(4)?,
        content_hash: r.get(5)?,
        attempts: r.get(6)?,
        next_retry_at: r.get(7)?,
        last_error: r.get(8)?,
    })
}

/// Due outbox rows (`next_retry_at <= now`), oldest first. Parked rows
/// (`next_retry_at` far future) are not returned.
pub fn list_due_sidecar_outbox(
    conn: &Connection,
    now: i64,
    limit: i64,
) -> Result<Vec<SidecarOutboxRow>, DbError> {
    let mut stmt = conn.prepare(
        "SELECT id, kind, dir_path, file_name, payload_json, content_hash,
                attempts, next_retry_at, last_error
         FROM sidecar_outbox
         WHERE next_retry_at <= ?1
         ORDER BY id
         LIMIT ?2",
    )?;
    let rows = stmt.query_map(params![now, limit], outbox_from_row)?;
    let mut out = Vec::new();
    for row in rows {
        out.push(row?);
    }
    Ok(out)
}

/// Record a failed drain attempt: bump `attempts`, exponential backoff, park
/// after [OUTBOX_MAX_ATTEMPTS]. True when the row existed.
pub fn fail_sidecar_outbox(conn: &Connection, id: i64, error: &str) -> Result<bool, DbError> {
    let now = now_secs();
    let attempts: Option<i64> = conn
        .query_row(
            "SELECT attempts FROM sidecar_outbox WHERE id = ?1",
            params![id],
            |r| r.get(0),
        )
        .optional()?;
    let Some(attempts) = attempts else {
        return Ok(false);
    };
    let next_attempts = attempts + 1;
    let next_retry_at = if next_attempts >= OUTBOX_MAX_ATTEMPTS {
        now + OUTBOX_PARK_SECS
    } else {
        // 2, 4, 8 … seconds (cap 1024s)
        now + (1i64 << next_attempts.min(10))
    };
    conn.execute(
        "UPDATE sidecar_outbox
         SET attempts = ?2, last_error = ?3, next_retry_at = ?4, updated_at = ?5
         WHERE id = ?1",
        params![id, next_attempts, error, next_retry_at, now],
    )?;
    Ok(true)
}

/// Upsert one metadata row **and** enqueue its sidecar write in a single
/// transaction — crash after commit leaves a pending outbox row (T15 drains);
/// crash before commit loses both. Returns the outbox row id.
pub fn put_track_metadata_with_sidecar(
    conn: &Connection,
    m: &TrackMetadataRow,
    sidecar: &SidecarEnqueue,
) -> Result<i64, DbError> {
    let tx = conn.unchecked_transaction()?;
    put_track_metadata(&tx, m)?;
    let id = enqueue_sidecar_write(&tx, sidecar)?;
    tx.commit()?;
    Ok(id)
}

pub fn delete_track_metadata(conn: &Connection, track_key: &str) -> Result<bool, DbError> {
    let n = conn.execute("DELETE FROM track_metadata WHERE track_key = ?1", params![track_key])?;
    Ok(n > 0)
}

/// Every metadata row ordered by track key (joins hydrated).
pub fn list_track_metadata(conn: &Connection) -> Result<Vec<TrackMetadataRow>, DbError> {
    let sql = format!("SELECT {TRACK_METADATA_COLS} FROM track_metadata ORDER BY track_key");
    let mut stmt = conn.prepare(&sql)?;
    let rows = stmt.query_map([], track_metadata_from_row)?;
    let mut out = Vec::new();
    for row in rows {
        let mut m = row?;
        hydrate_joins(conn, &mut m)?;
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

/// Write playlist mean onto `playlists.mean_lufs` (0 = not calculated).
/// Counts are derived at read time — not stored on the playlist row.
pub fn upsert_playlist_loudness(
    conn: &Connection,
    r: &PlaylistLoudnessRow,
) -> Result<(), DbError> {
    conn.execute(
        "UPDATE playlists SET mean_lufs = ?1 WHERE id = ?2",
        params![r.mean_lufs, r.playlist_id],
    )?;
    Ok(())
}

/// Profile for one playlist; `mean_lufs = 0` means not calculated (None).
/// `analysed_count` / `total_members` are left 0 here — callers derive them
/// from member tracks + the loudness table when needed for display.
pub fn get_playlist_loudness(
    conn: &Connection,
    playlist_id: &str,
) -> Result<Option<PlaylistLoudnessRow>, DbError> {
    let row = conn
        .query_row(
            "SELECT id, mean_lufs FROM playlists WHERE id = ?1",
            params![playlist_id],
            |r| {
                Ok(PlaylistLoudnessRow {
                    playlist_id: r.get(0)?,
                    mean_lufs: r.get(1)?,
                    analysed_count: 0,
                    total_members: 0,
                    updated_at: 0,
                })
            },
        )
        .optional()?;
    Ok(row.filter(|r| r.mean_lufs != 0.0))
}

/// All playlists with a calculated mean (`mean_lufs != 0`).
pub fn list_playlist_loudness(conn: &Connection) -> Result<Vec<PlaylistLoudnessRow>, DbError> {
    let mut stmt = conn.prepare(
        "SELECT id, mean_lufs FROM playlists WHERE mean_lufs != 0.0 ORDER BY id",
    )?;
    let rows = stmt.query_map([], |r| {
        Ok(PlaylistLoudnessRow {
            playlist_id: r.get(0)?,
            mean_lufs: r.get(1)?,
            analysed_count: 0,
            total_members: 0,
            updated_at: 0,
        })
    })?;
    let mut out = Vec::new();
    for row in rows {
        out.push(row?);
    }
    Ok(out)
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

// ── metaplaylists (v3 relational — header + members + tracks) ───────────

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MetaplayMemberRow {
    pub kind: String,
    pub r#ref: String,
    pub label: String,
    pub album_artist: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MetaplaylistRow {
    pub id: String,
    pub name: String,
    pub mode: String,
    pub created_at: i64,
    pub last_added_at: i64,
    pub members: Vec<MetaplayMemberRow>,
    pub track_paths: Vec<String>,
}

/// Replace the entire metaplaylist set (single-writer operational store).
pub fn replace_metaplaylists(conn: &Connection, lists: &[MetaplaylistRow]) -> Result<(), DbError> {
    let tx = conn.unchecked_transaction()?;
    tx.execute("DELETE FROM metaplaylist_tracks", [])?;
    tx.execute("DELETE FROM metaplaylist_members", [])?;
    tx.execute("DELETE FROM metaplaylists", [])?;
    for m in lists {
        tx.execute(
            "INSERT INTO metaplaylists (id, name, mode, created_at, last_added_at)
             VALUES (?1, ?2, ?3, ?4, ?5)",
            params![m.id, m.name, m.mode, m.created_at, m.last_added_at],
        )?;
        for (i, mem) in m.members.iter().enumerate() {
            tx.execute(
                "INSERT INTO metaplaylist_members
                   (metaplay_id, position, kind, ref, label, album_artist)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
                params![
                    m.id,
                    i as i64,
                    mem.kind,
                    mem.r#ref,
                    mem.label,
                    mem.album_artist
                ],
            )?;
        }
        for (i, path) in m.track_paths.iter().enumerate() {
            tx.execute(
                "INSERT INTO metaplaylist_tracks (metaplay_id, position, file_path)
                 VALUES (?1, ?2, ?3)",
                params![m.id, i as i64, path],
            )?;
        }
    }
    // Never leave the old JSON aggregate readable.
    tx.execute("DELETE FROM app_documents WHERE name = 'metaplaylists'", [])?;
    tx.commit()?;
    Ok(())
}

/// Every metaplaylist in creation order with members and manual tracks.
pub fn list_metaplaylists(conn: &Connection) -> Result<Vec<MetaplaylistRow>, DbError> {
    let mut stmt = conn.prepare(
        "SELECT id, name, mode, created_at, last_added_at
         FROM metaplaylists ORDER BY created_at, id",
    )?;
    let headers: Vec<(String, String, String, i64, i64)> = stmt
        .query_map([], |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, String>(2)?,
                r.get::<_, i64>(3)?,
                r.get::<_, i64>(4)?,
            ))
        })?
        .collect::<Result<_, _>>()?;

    let mut out = Vec::with_capacity(headers.len());
    for (id, name, mode, created_at, last_added_at) in headers {
        let mut mstmt = conn.prepare(
            "SELECT kind, ref, label, album_artist
             FROM metaplaylist_members WHERE metaplay_id = ?1 ORDER BY position",
        )?;
        let members: Vec<MetaplayMemberRow> = mstmt
            .query_map(params![id], |r| {
                Ok(MetaplayMemberRow {
                    kind: r.get(0)?,
                    r#ref: r.get(1)?,
                    label: r.get(2)?,
                    album_artist: r.get(3)?,
                })
            })?
            .collect::<Result<_, _>>()?;

        let mut tstmt = conn.prepare(
            "SELECT file_path FROM metaplaylist_tracks
             WHERE metaplay_id = ?1 ORDER BY position",
        )?;
        let track_paths: Vec<String> = tstmt
            .query_map(params![id], |r| r.get(0))?
            .collect::<Result<_, _>>()?;

        out.push(MetaplaylistRow {
            id,
            name,
            mode,
            created_at,
            last_added_at,
            members,
            track_paths,
        });
    }
    Ok(out)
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

/// Remove one library row by absolute path (delete-marked / failed-file cleanup).
pub fn delete_local_track(conn: &Connection, file_path: &str) -> Result<bool, DbError> {
    let n = conn.execute("DELETE FROM local_tracks WHERE file_path = ?1", params![file_path])?;
    Ok(n > 0)
}

/// Force WAL contents into the main DB file and truncate the WAL.
/// Called on graceful shutdown so nothing is left only in `slotify.db-wal`.
pub fn flush_to_disk(conn: &Connection) -> Result<(), DbError> {
    // TRUNCATE: checkpoint and reset the WAL file (no leftover -wal bytes).
    conn.query_row("PRAGMA wal_checkpoint(TRUNCATE)", [], |_| Ok(()))?;
    Ok(())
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
    fn metaplaylists_round_trip_relational() {
        let (_dir, conn) = temp_db();
        let sample = MetaplaylistRow {
            id: "meta-1".into(),
            name: "WomenRock".into(),
            mode: "FOLD_SHUFFLE".into(),
            created_at: 10,
            last_added_at: 20,
            members: vec![
                MetaplayMemberRow {
                    kind: "ALBUM".into(),
                    r#ref: "Jagged Little Pill".into(),
                    label: "Jagged Little Pill".into(),
                    album_artist: Some("Alanis Morissette".into()),
                },
                MetaplayMemberRow {
                    kind: "ARTIST".into(),
                    r#ref: "Alicia Keys".into(),
                    label: "Alicia Keys".into(),
                    album_artist: None,
                },
            ],
            track_paths: vec!["/music/a.mp3".into(), "/music/b.mp3".into()],
        };
        replace_metaplaylists(&conn, &[sample.clone()]).unwrap();
        let got = list_metaplaylists(&conn).unwrap();
        assert_eq!(got.len(), 1);
        assert_eq!(got[0], sample);
        // No JSON document left behind.
        let doc: Option<String> = conn
            .query_row(
                "SELECT payload FROM app_documents WHERE name = 'metaplaylists'",
                [],
                |r| r.get(0),
            )
            .optional()
            .unwrap();
        assert!(doc.is_none());
        // Empty replace clears children too.
        replace_metaplaylists(&conn, &[]).unwrap();
        assert!(list_metaplaylists(&conn).unwrap().is_empty());
        let n: i64 = conn
            .query_row("SELECT COUNT(*) FROM metaplaylist_members", [], |r| r.get(0))
            .unwrap();
        assert_eq!(n, 0);
    }

    #[test]
    fn rebuild_drops_legacy_payload_json_table() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("legacy.db");
        {
            let conn = Connection::open(&path).unwrap();
            conn.execute_batch(
                "CREATE TABLE metaplaylists (
                  id TEXT PRIMARY KEY,
                  payload_json TEXT NOT NULL,
                  created_at INTEGER NOT NULL DEFAULT 0,
                  last_added_at INTEGER NOT NULL DEFAULT 0
                );
                CREATE TABLE app_documents (
                  name TEXT PRIMARY KEY,
                  payload TEXT NOT NULL,
                  updated_at INTEGER NOT NULL DEFAULT 0
                );
                INSERT INTO metaplaylists (id, payload_json) VALUES ('old', '[{}]');
                INSERT INTO app_documents (name, payload) VALUES ('metaplaylists', '[]');
                PRAGMA user_version = 2;",
            )
            .unwrap();
        }
        let conn = Connection::open(&path).unwrap();
        migrate_to_latest(&conn).unwrap();
        let cols: Vec<String> = {
            let mut stmt = conn.prepare("PRAGMA table_info(metaplaylists)").unwrap();
            let mut rows = stmt.query([]).unwrap();
            let mut out = Vec::new();
            while let Some(r) = rows.next().unwrap() {
                out.push(r.get::<_, String>(1).unwrap());
            }
            out
        };
        assert!(cols.contains(&"name".into()));
        assert!(!cols.contains(&"payload_json".into()));
        let n: i64 = conn
            .query_row("SELECT COUNT(*) FROM metaplaylists", [], |r| r.get(0))
            .unwrap();
        assert_eq!(n, 0, "legacy payload rows are not imported");
        let doc: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM app_documents WHERE name = 'metaplaylists'",
                [],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(doc, 0);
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
    fn flush_checkpoint_succeeds_after_write() {
        let (_dir, conn) = temp_db();
        insert_local_track(
            &conn,
            &LocalTrackRow {
                file_path: "/music/flush.opus".into(),
                title: Some("Flush".into()),
                ..Default::default()
            },
        )
        .unwrap();
        flush_to_disk(&conn).unwrap();
        // Data still readable after checkpoint.
        assert_eq!(count_local_tracks(&conn).unwrap(), 1);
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
            album_rejected_names_json: "[]".into(),
            album_locked: true,
            artwork_rejected: false,
            artwork_rejected_urls_json: "[]".into(),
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

    fn sample_meta(key: &str) -> TrackMetadataRow {
        TrackMetadataRow {
            track_key: key.into(),
            isrc: String::new(),
            title: "Song".into(),
            artist: "Artist".into(),
            artists_json: r#"["Artist"]"#.into(),
            multi_artist: false,
            album: "LP".into(),
            artwork_url: None,
            artwork_provider: None,
            album_rejected: false,
            album_rejected_name: None,
            album_rejected_names_json: "[]".into(),
            album_locked: false,
            artwork_rejected: false,
            artwork_rejected_urls_json: "[]".into(),
            lyrics: None,
            genres_json: "[]".into(),
            year: None,
            is_thai: false,
            thai_source_url: None,
            fetched_at: 1_700_000_000,
        }
    }

    fn sample_sidecar(hash: &str) -> SidecarEnqueue {
        SidecarEnqueue {
            kind: "directory_sidecar".into(),
            dir_path: "/music/Album".into(),
            file_name: "slotify-metadata.json".into(),
            payload_json: r#"{"formatVersion":2,"songs":{}}"#.into(),
            content_hash: hash.into(),
        }
    }

    #[test]
    fn put_with_sidecar_enqueues_outbox_row() {
        let (_dir, conn) = temp_db();
        assert_eq!(count_sidecar_outbox(&conn).unwrap(), 0);
        let id = put_track_metadata_with_sidecar(
            &conn,
            &sample_meta("lib:/music/Album/a.opus"),
            &sample_sidecar("abc"),
        )
        .unwrap();
        assert!(id > 0);
        assert_eq!(count_sidecar_outbox(&conn).unwrap(), 1);
        assert!(get_track_metadata(&conn, "lib:/music/Album/a.opus")
            .unwrap()
            .is_some());
        let (kind, dir, file, hash): (String, String, String, String) = conn
            .query_row(
                "SELECT kind, dir_path, file_name, content_hash FROM sidecar_outbox WHERE id = ?1",
                params![id],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )
            .unwrap();
        assert_eq!(kind, "directory_sidecar");
        assert_eq!(dir, "/music/Album");
        assert_eq!(file, "slotify-metadata.json");
        assert_eq!(hash, "abc");
    }

    #[test]
    fn put_with_sidecar_rolls_back_when_enqueue_fails() {
        let (_dir, conn) = temp_db();
        conn.execute_batch(
            "CREATE TRIGGER fail_outbox BEFORE INSERT ON sidecar_outbox
             WHEN NEW.content_hash = 'fail'
             BEGIN SELECT RAISE(ABORT, 'boom'); END;",
        )
        .unwrap();
        let err = put_track_metadata_with_sidecar(
            &conn,
            &sample_meta("lib:/m/x.opus"),
            &sample_sidecar("fail"),
        );
        assert!(err.is_err(), "enqueue failure must fail the txn");
        assert!(
            get_track_metadata(&conn, "lib:/m/x.opus").unwrap().is_none(),
            "metadata put must roll back with the failed enqueue"
        );
        assert_eq!(count_sidecar_outbox(&conn).unwrap(), 0);
    }

    #[test]
    fn complete_sidecar_outbox_removes_row() {
        let (_dir, conn) = temp_db();
        let id = put_track_metadata_with_sidecar(
            &conn,
            &sample_meta("lib:/m/y.opus"),
            &sample_sidecar("h1"),
        )
        .unwrap();
        assert!(complete_sidecar_outbox(&conn, id).unwrap());
        assert_eq!(count_sidecar_outbox(&conn).unwrap(), 0);
        assert!(!complete_sidecar_outbox(&conn, id).unwrap());
        // Metadata survives sidecar complete.
        assert!(get_track_metadata(&conn, "lib:/m/y.opus")
            .unwrap()
            .is_some());
    }

    #[test]
    fn list_due_sidecar_outbox_orders_and_limits() {
        let (_dir, conn) = temp_db();
        let a = enqueue_sidecar_write(&conn, &sample_sidecar("a")).unwrap();
        let b = enqueue_sidecar_write(&conn, &sample_sidecar("b")).unwrap();
        let due = list_due_sidecar_outbox(&conn, now_secs(), 10).unwrap();
        assert_eq!(due.len(), 2);
        assert_eq!(due[0].id, a);
        assert_eq!(due[1].id, b);
        let limited = list_due_sidecar_outbox(&conn, now_secs(), 1).unwrap();
        assert_eq!(limited.len(), 1);
        assert_eq!(limited[0].id, a);
        // Parked / future rows are not due.
        conn.execute(
            "UPDATE sidecar_outbox SET next_retry_at = ?2 WHERE id = ?1",
            params![a, now_secs() + 3600],
        )
        .unwrap();
        let due = list_due_sidecar_outbox(&conn, now_secs(), 10).unwrap();
        assert_eq!(due.len(), 1);
        assert_eq!(due[0].id, b);
    }

    #[test]
    fn fail_sidecar_outbox_backs_off_then_parks() {
        let (_dir, conn) = temp_db();
        let id = enqueue_sidecar_write(&conn, &sample_sidecar("r")).unwrap();

        for i in 0..OUTBOX_MAX_ATTEMPTS {
            assert!(fail_sidecar_outbox(&conn, id, "disk full").unwrap());
            let (attempts, next_retry, err): (i64, i64, String) = conn
                .query_row(
                    "SELECT attempts, next_retry_at, last_error FROM sidecar_outbox WHERE id = ?1",
                    params![id],
                    |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
                )
                .unwrap();
            assert_eq!(attempts, i + 1);
            assert_eq!(err, "disk full");
            if i + 1 < OUTBOX_MAX_ATTEMPTS {
                assert!(next_retry > now_secs(), "backoff must be in the future");
                assert!(
                    list_due_sidecar_outbox(&conn, now_secs(), 10)
                        .unwrap()
                        .is_empty(),
                    "backoff row is not immediately due"
                );
                // Simulate waiting out the backoff for the next fail.
                conn.execute(
                    "UPDATE sidecar_outbox SET next_retry_at = 0 WHERE id = ?1",
                    params![id],
                )
                .unwrap();
            } else {
                assert!(
                    next_retry >= now_secs() + OUTBOX_PARK_SECS - 60,
                    "max attempts parks the row"
                );
                assert!(
                    list_due_sidecar_outbox(&conn, now_secs(), 10)
                        .unwrap()
                        .is_empty(),
                    "parked row is not due"
                );
            }
        }
        assert!(!fail_sidecar_outbox(&conn, 999_999, "x").unwrap());
    }
}
