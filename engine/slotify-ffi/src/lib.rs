//! UniFFI surface for Slotify operational SQLite (T8 / Stage 2).
//!
//! Thin wrappers only — no business rules. Kotlin calls this via generated
//! bindings; the façade in `composeApp` `engine/Engine.kt` must be the only
//! place app code touches (so rustine/JNI swap stays isolated).

use slotify_db::{
    complete_sidecar_outbox, count_sidecar_outbox, delete_track_metadata, fail_sidecar_outbox,
    flush_to_disk, get_app_document, get_loudness_track, get_playback_state, get_playlist_loudness,
    get_settings, get_track_metadata, insert_local_track, list_due_sidecar_outbox, list_fingerprints,
    list_loudness_tracks, list_local_tracks, list_manual_links, list_metaplaylists,
    list_playlist_loudness, list_quarantine, list_track_metadata, list_waveforms, open_database,
    put_track_metadata, put_track_metadata_with_sidecar, replace_fingerprints,
    replace_loudness_tracks, replace_manual_links, replace_metaplaylists, replace_quarantine,
    replace_waveforms, save_app_document, save_playback_state, search_track_metadata_fts,
    upsert_loudness_track, upsert_playlist_loudness, upsert_settings, FingerprintRow, LoudnessRow,
    ManualLinkRow, LocalTrackRow, MetaplaylistRow, MetaplayMemberRow, PlaylistLoudnessRow,
    PlaybackStateRow, QuarantineRow, SettingsRow, SidecarEnqueue, SidecarOutboxRow,
    TrackMetadataRow, WaveformRow,
};
use std::path::Path;
use std::sync::Mutex;

/// Handle to an open operational database (one process = one writer path).
#[derive(uniffi::Object)]
pub struct SlotifyDatabase {
    conn: Mutex<rusqlite::Connection>,
}

#[uniffi::export]
impl SlotifyDatabase {
    /// Open (or create) the DB at [path] and ensure schema v1.
    #[uniffi::constructor]
    pub fn open(path: String) -> Result<Self, SlotifyError> {
        let conn = open_database(Path::new(&path))
            .map_err(|e| SlotifyError::Message(e.to_string()))?;
        Ok(Self {
            conn: Mutex::new(conn),
        })
    }

    /// Snapshot of the settings row (defaults if missing).
    pub fn get_settings(&self) -> Result<SettingsSnapshot, SlotifyError> {
        let conn = self.conn.lock().unwrap();
        let s = get_settings(&conn).map_err(err)?;
        Ok(SettingsSnapshot {
            volume: s.volume,
            match_threshold: s.match_threshold,
            youtube_batch_min_score: s.youtube_batch_min_score,
            loudness_balance: s.loudness_balance,
            show_loudness_chips: s.show_loudness_chips,
            library_roots_json: s.library_roots_json,
        })
    }

    /// Insert or update the single settings row.
    pub fn save_settings(&self, s: SettingsSnapshot) -> Result<(), SlotifyError> {
        let conn = self.conn.lock().unwrap();
        upsert_settings(
            &conn,
            &SettingsRow {
                volume: s.volume,
                match_threshold: s.match_threshold,
                youtube_batch_min_score: s.youtube_batch_min_score,
                loudness_balance: s.loudness_balance,
                show_loudness_chips: s.show_loudness_chips,
                library_roots_json: s.library_roots_json,
            },
        )
        .map_err(err)
    }

    /// Upsert one library row by absolute file path.
    pub fn upsert_local_track(&self, t: LocalTrackSnapshot) -> Result<(), SlotifyError> {
        let conn = self.conn.lock().unwrap();
        insert_local_track(&conn, &local_track_row(t)).map_err(err)
    }

    /// Look up a library row by path; null if absent.
    pub fn get_local_track(&self, file_path: String) -> Result<Option<LocalTrackSnapshot>, SlotifyError> {
        let conn = self.conn.lock().unwrap();
        let row = slotify_db::get_local_track(&conn, &file_path).map_err(err)?;
        Ok(row.map(local_track_snapshot))
    }

    /// Every library row ordered by file path (flag-gated loadLibrary).
    pub fn list_local_tracks(&self) -> Result<Vec<LocalTrackSnapshot>, SlotifyError> {
        let conn = self.conn.lock().unwrap();
        let rows = list_local_tracks(&conn).map_err(err)?;
        Ok(rows.into_iter().map(local_track_snapshot).collect())
    }

    /// Number of rows in `local_tracks` (smoke / verify_counts).
    pub fn count_local_tracks(&self) -> Result<i64, SlotifyError> {
        let conn = self.conn.lock().unwrap();
        slotify_db::count_local_tracks(&conn).map_err(err)
    }

    /// Remove one library row by absolute path; true if a row was deleted.
    pub fn delete_local_track(&self, file_path: String) -> Result<bool, SlotifyError> {
        let conn = self.conn.lock().unwrap();
        slotify_db::delete_local_track(&conn, &file_path).map_err(err)
    }

    // ── T10: full-fidelity documents + pins ──

    /// Named document payload (`"playlists"`), or null if absent.
    pub fn get_app_document(&self, name: String) -> Result<Option<String>, SlotifyError> {
        let conn = self.conn.lock().unwrap();
        get_app_document(&conn, &name).map_err(err)
    }

    /// Insert or replace a named document payload.
    pub fn save_app_document(&self, name: String, payload: String) -> Result<(), SlotifyError> {
        let conn = self.conn.lock().unwrap();
        save_app_document(&conn, &name, &payload).map_err(err)
    }

    /// Replace all pin rows: JSON array of `{playlistId, trackKey, filePath}`.
    pub fn replace_manual_links(&self, links_json: String) -> Result<(), SlotifyError> {
        let rows: Vec<ManualLinkDto> =
            serde_json::from_str(&links_json).map_err(|e| SlotifyError::Message(e.to_string()))?;
        let conn = self.conn.lock().unwrap();
        let owned: Vec<ManualLinkRow> = rows
            .into_iter()
            .map(|r| ManualLinkRow {
                playlist_id: r.playlist_id,
                track_key: r.track_key,
                file_path: r.file_path,
            })
            .collect();
        replace_manual_links(&conn, &owned).map_err(err)
    }

    /// All pin rows as a JSON array of `{playlistId, trackKey, filePath}`.
    pub fn list_manual_links(&self) -> Result<String, SlotifyError> {
        let conn = self.conn.lock().unwrap();
        let rows = list_manual_links(&conn).map_err(err)?;
        let dto: Vec<ManualLinkDto> = rows
            .into_iter()
            .map(|r| ManualLinkDto {
                playlist_id: r.playlist_id,
                track_key: r.track_key,
                file_path: r.file_path,
            })
            .collect();
        serde_json::to_string(&dto).map_err(|e| SlotifyError::Message(e.to_string()))
    }

    // ── T11: track_metadata + FTS ──

    /// One metadata row as JSON (`TrackMetadata` wire shape), or null.
    pub fn get_track_metadata(&self, track_key: String) -> Result<Option<String>, SlotifyError> {
        let conn = self.conn.lock().unwrap();
        let row = get_track_metadata(&conn, &track_key).map_err(err)?;
        Ok(row
            .map(|r| serde_json::to_string(&metadata_dto(r)))
            .transpose()
            .map_err(|e| SlotifyError::Message(e.to_string()))?)
    }

    /// Upsert one metadata row from JSON (`TrackMetadata` wire shape).
    pub fn put_track_metadata(&self, payload: String) -> Result<(), SlotifyError> {
        let dto: TrackMetadataDto =
            serde_json::from_str(&payload).map_err(|e| SlotifyError::Message(e.to_string()))?;
        let conn = self.conn.lock().unwrap();
        put_track_metadata(&conn, &metadata_row(dto)).map_err(err)
    }

    /// Upsert metadata **and** enqueue its sidecar write in one transaction.
    /// Returns the `sidecar_outbox` row id (complete after FS write, or leave
    /// pending for the T15 drain worker).
    pub fn put_track_metadata_with_sidecar(
        &self,
        payload: String,
        sidecar: SidecarOutboxEnqueue,
    ) -> Result<i64, SlotifyError> {
        let dto: TrackMetadataDto =
            serde_json::from_str(&payload).map_err(|e| SlotifyError::Message(e.to_string()))?;
        let conn = self.conn.lock().unwrap();
        put_track_metadata_with_sidecar(
            &conn,
            &metadata_row(dto),
            &SidecarEnqueue {
                kind: sidecar.kind,
                dir_path: sidecar.dir_path,
                file_name: sidecar.file_name,
                payload_json: sidecar.payload_json,
                content_hash: sidecar.content_hash,
            },
        )
        .map_err(err)
    }

    /// Remove one outbox row after a successful sidecar FS write.
    pub fn complete_sidecar_outbox(&self, id: i64) -> Result<bool, SlotifyError> {
        let conn = self.conn.lock().unwrap();
        complete_sidecar_outbox(&conn, id).map_err(err)
    }

    /// Pending `sidecar_outbox` rows (drain progress / tests).
    pub fn count_sidecar_outbox(&self) -> Result<i64, SlotifyError> {
        let conn = self.conn.lock().unwrap();
        count_sidecar_outbox(&conn).map_err(err)
    }

    /// Due outbox rows for the T15 drain (`next_retry_at <= nowSec`, oldest first).
    pub fn list_due_sidecar_outbox(&self, now_sec: i64, limit: i64) -> Result<Vec<SidecarOutboxRecord>, SlotifyError> {
        let conn = self.conn.lock().unwrap();
        let rows = list_due_sidecar_outbox(&conn, now_sec, limit).map_err(err)?;
        Ok(rows.into_iter().map(sidecar_outbox_record).collect())
    }

    /// Record a failed drain attempt (backoff / park after max attempts).
    pub fn fail_sidecar_outbox(&self, id: i64, error: String) -> Result<bool, SlotifyError> {
        let conn = self.conn.lock().unwrap();
        fail_sidecar_outbox(&conn, id, &error).map_err(err)
    }

    /// Remove one metadata row; true if it existed.
    pub fn delete_track_metadata(&self, track_key: String) -> Result<bool, SlotifyError> {
        let conn = self.conn.lock().unwrap();
        delete_track_metadata(&conn, &track_key).map_err(err)
    }

    /// Every metadata row as a JSON array (flag-gated allEntries).
    pub fn list_track_metadata(&self) -> Result<String, SlotifyError> {
        let conn = self.conn.lock().unwrap();
        let rows = list_track_metadata(&conn).map_err(err)?;
        let dto: Vec<TrackMetadataDto> = rows.into_iter().map(metadata_dto).collect();
        serde_json::to_string(&dto).map_err(|e| SlotifyError::Message(e.to_string()))
    }

    /// FTS5 search — matching track keys, best rank first.
    pub fn search_track_metadata(&self, query: String, limit: i64) -> Result<Vec<String>, SlotifyError> {
        let conn = self.conn.lock().unwrap();
        search_track_metadata_fts(&conn, &query, limit).map_err(err)
    }

    // ── T11 hard cutover: relational analysis / playback stores ──

    /// Replace all loudness track rows (JSON array of wire objects).
    pub fn replace_loudness_tracks(&self, rows_json: String) -> Result<(), SlotifyError> {
        let rows: Vec<LoudnessDto> =
            serde_json::from_str(&rows_json).map_err(|e| SlotifyError::Message(e.to_string()))?;
        let conn = self.conn.lock().unwrap();
        let owned: Vec<LoudnessRow> = rows.into_iter().map(loudness_row).collect();
        replace_loudness_tracks(&conn, &owned).map_err(err)
    }

    pub fn list_loudness_tracks(&self) -> Result<String, SlotifyError> {
        let conn = self.conn.lock().unwrap();
        let rows = list_loudness_tracks(&conn).map_err(err)?;
        let dto: Vec<LoudnessDto> = rows.into_iter().map(loudness_dto).collect();
        serde_json::to_string(&dto).map_err(|e| SlotifyError::Message(e.to_string()))
    }

    pub fn list_playlist_loudness(&self) -> Result<String, SlotifyError> {
        let conn = self.conn.lock().unwrap();
        let rows = list_playlist_loudness(&conn).map_err(err)?;
        let dto: Vec<PlaylistLoudnessDto> = rows.into_iter().map(playlist_loudness_dto).collect();
        serde_json::to_string(&dto).map_err(|e| SlotifyError::Message(e.to_string()))
    }

    // ── Point get/put — typed UniFFI records, no JSON text in the middle ──

    /// One loudness row by path (null if never analysed).
    pub fn get_loudness(&self, file_path: String) -> Result<Option<LoudnessRecord>, SlotifyError> {
        let conn = self.conn.lock().unwrap();
        Ok(get_loudness_track(&conn, &file_path)
            .map_err(err)?
            .map(|r| loudness_record(r)))
    }

    /// Single-row upsert — O(1), does not rewrite the whole table.
    pub fn put_loudness(&self, row: LoudnessRecord) -> Result<(), SlotifyError> {
        let conn = self.conn.lock().unwrap();
        upsert_loudness_track(&conn, &loudness_row_from_record(row)).map_err(err)
    }

    /// All loudness rows as typed records (initial store load).
    pub fn list_loudness(&self) -> Result<Vec<LoudnessRecord>, SlotifyError> {
        let conn = self.conn.lock().unwrap();
        Ok(list_loudness_tracks(&conn)
            .map_err(err)?
            .into_iter()
            .map(loudness_record)
            .collect())
    }

    pub fn get_playlist_loudness_profile(
        &self,
        playlist_id: String,
    ) -> Result<Option<PlaylistLoudnessRecord>, SlotifyError> {
        let conn = self.conn.lock().unwrap();
        Ok(get_playlist_loudness(&conn, &playlist_id)
            .map_err(err)?
            .map(playlist_loudness_record))
    }

    pub fn put_playlist_loudness_profile(
        &self,
        row: PlaylistLoudnessRecord,
    ) -> Result<(), SlotifyError> {
        let conn = self.conn.lock().unwrap();
        upsert_playlist_loudness(&conn, &playlist_loudness_row_from_record(row)).map_err(err)
    }

    pub fn list_playlist_loudness_profiles(&self) -> Result<Vec<PlaylistLoudnessRecord>, SlotifyError> {
        let conn = self.conn.lock().unwrap();
        Ok(list_playlist_loudness(&conn)
            .map_err(err)?
            .into_iter()
            .map(playlist_loudness_record)
            .collect())
    }

    pub fn replace_fingerprints(&self, rows_json: String) -> Result<(), SlotifyError> {
        let rows: Vec<FingerprintDto> =
            serde_json::from_str(&rows_json).map_err(|e| SlotifyError::Message(e.to_string()))?;
        let conn = self.conn.lock().unwrap();
        let owned: Vec<FingerprintRow> = rows.into_iter().map(fingerprint_row).collect();
        replace_fingerprints(&conn, &owned).map_err(err)
    }

    pub fn list_fingerprints(&self) -> Result<String, SlotifyError> {
        let conn = self.conn.lock().unwrap();
        let rows = list_fingerprints(&conn).map_err(err)?;
        let dto: Vec<FingerprintDto> = rows.into_iter().map(fingerprint_dto).collect();
        serde_json::to_string(&dto).map_err(|e| SlotifyError::Message(e.to_string()))
    }

    /// Playback resume as JSON (`PlaybackStore` wire shape).
    pub fn get_playback_state(&self) -> Result<String, SlotifyError> {
        let conn = self.conn.lock().unwrap();
        let s = get_playback_state(&conn).map_err(err)?;
        serde_json::to_string(&playback_dto(s)).map_err(|e| SlotifyError::Message(e.to_string()))
    }

    pub fn save_playback_state(&self, payload: String) -> Result<(), SlotifyError> {
        let dto: PlaybackDto =
            serde_json::from_str(&payload).map_err(|e| SlotifyError::Message(e.to_string()))?;
        let conn = self.conn.lock().unwrap();
        save_playback_state(&conn, &playback_row(dto)).map_err(err)
    }

    pub fn replace_quarantine(&self, rows_json: String) -> Result<(), SlotifyError> {
        let rows: Vec<QuarantineDto> =
            serde_json::from_str(&rows_json).map_err(|e| SlotifyError::Message(e.to_string()))?;
        let conn = self.conn.lock().unwrap();
        let owned: Vec<QuarantineRow> = rows
            .into_iter()
            .map(|r| QuarantineRow {
                file_path: r.file_path,
                mtime_ms: r.mtime_ms,
                size_bytes: r.size_bytes,
            })
            .collect();
        replace_quarantine(&conn, &owned).map_err(err)
    }

    pub fn list_quarantine(&self) -> Result<String, SlotifyError> {
        let conn = self.conn.lock().unwrap();
        let rows = list_quarantine(&conn).map_err(err)?;
        let dto: Vec<QuarantineDto> = rows
            .into_iter()
            .map(|r| QuarantineDto {
                file_path: r.file_path,
                mtime_ms: r.mtime_ms,
                size_bytes: r.size_bytes,
            })
            .collect();
        serde_json::to_string(&dto).map_err(|e| SlotifyError::Message(e.to_string()))
    }

    pub fn replace_waveforms(&self, rows_json: String) -> Result<(), SlotifyError> {
        let rows: Vec<WaveformDto> =
            serde_json::from_str(&rows_json).map_err(|e| SlotifyError::Message(e.to_string()))?;
        let conn = self.conn.lock().unwrap();
        let owned: Vec<WaveformRow> = rows.into_iter().map(waveform_row).collect();
        replace_waveforms(&conn, &owned).map_err(err)
    }

    pub fn list_waveforms(&self) -> Result<String, SlotifyError> {
        let conn = self.conn.lock().unwrap();
        let rows = list_waveforms(&conn).map_err(err)?;
        let dto: Vec<WaveformDto> = rows.into_iter().map(waveform_dto).collect();
        serde_json::to_string(&dto).map_err(|e| SlotifyError::Message(e.to_string()))
    }

    // ── Metaplaylists (relational v3 — JSON only as FFI wire format) ──

    /// Replace all metaplaylists from a JSON array (`Metaplaylist` wire shape).
    pub fn replace_metaplaylists(&self, lists_json: String) -> Result<(), SlotifyError> {
        let dto: Vec<MetaplaylistDto> =
            serde_json::from_str(&lists_json).map_err(|e| SlotifyError::Message(e.to_string()))?;
        let conn = self.conn.lock().unwrap();
        let owned: Vec<MetaplaylistRow> = dto.into_iter().map(metaplaylist_row).collect();
        replace_metaplaylists(&conn, &owned).map_err(err)
    }

    /// All metaplaylists as a JSON array (`Metaplaylist` wire shape).
    pub fn list_metaplaylists(&self) -> Result<String, SlotifyError> {
        let conn = self.conn.lock().unwrap();
        let rows = list_metaplaylists(&conn).map_err(err)?;
        let dto: Vec<MetaplaylistDto> = rows.into_iter().map(metaplaylist_dto).collect();
        serde_json::to_string(&dto).map_err(|e| SlotifyError::Message(e.to_string()))
    }

    /// WAL checkpoint into the main DB file (graceful shutdown flush).
    pub fn flush(&self) -> Result<(), SlotifyError> {
        let conn = self.conn.lock().unwrap();
        flush_to_disk(&conn).map_err(err)
    }
}

/// Wire shape matching Kotlin `TrackMetadata` (kotlinx camelCase JSON).
#[derive(serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
struct TrackMetadataDto {
    track_key: String,
    #[serde(default)]
    isrc: String,
    #[serde(default)]
    title: String,
    #[serde(default)]
    artist: String,
    #[serde(default)]
    artists: Vec<String>,
    #[serde(default)]
    multi_artist: bool,
    #[serde(default)]
    album: String,
    #[serde(default)]
    artwork_url: Option<String>,
    #[serde(default)]
    artwork_provider: Option<String>,
    #[serde(default)]
    album_rejected: bool,
    #[serde(default)]
    album_rejected_name: Option<String>,
    #[serde(default)]
    album_rejected_names: Vec<String>,
    #[serde(default)]
    album_locked: bool,
    #[serde(default)]
    artwork_rejected: bool,
    #[serde(default)]
    artwork_rejected_urls: Vec<String>,
    #[serde(default)]
    lyrics: Option<String>,
    #[serde(default)]
    genres: Vec<String>,
    #[serde(default)]
    year: Option<i64>,
    #[serde(default)]
    is_thai: bool,
    #[serde(default)]
    thai_source_url: Option<String>,
    #[serde(default)]
    fetched_at_epoch_ms: i64,
}

fn metadata_dto(r: TrackMetadataRow) -> TrackMetadataDto {
    TrackMetadataDto {
        track_key: r.track_key,
        isrc: r.isrc,
        title: r.title,
        artist: r.artist,
        artists: serde_json::from_str(&r.artists_json).unwrap_or_default(),
        multi_artist: r.multi_artist,
        album: r.album,
        artwork_url: r.artwork_url,
        artwork_provider: r.artwork_provider,
        album_rejected: r.album_rejected,
        album_rejected_name: r.album_rejected_name,
        album_rejected_names: serde_json::from_str(&r.album_rejected_names_json)
            .unwrap_or_default(),
        album_locked: r.album_locked,
        artwork_rejected: r.artwork_rejected,
        artwork_rejected_urls: serde_json::from_str(&r.artwork_rejected_urls_json)
            .unwrap_or_default(),
        lyrics: r.lyrics,
        genres: serde_json::from_str(&r.genres_json).unwrap_or_default(),
        year: r.year,
        is_thai: r.is_thai,
        thai_source_url: r.thai_source_url,
        fetched_at_epoch_ms: r.fetched_at,
    }
}

fn metadata_row(d: TrackMetadataDto) -> TrackMetadataRow {
    TrackMetadataRow {
        track_key: d.track_key,
        isrc: d.isrc,
        title: d.title,
        artist: d.artist,
        artists_json: serde_json::to_string(&d.artists).unwrap_or_else(|_| "[]".into()),
        multi_artist: d.multi_artist,
        album: d.album,
        artwork_url: d.artwork_url,
        artwork_provider: d.artwork_provider,
        album_rejected: d.album_rejected,
        album_rejected_name: d.album_rejected_name,
        album_rejected_names_json: serde_json::to_string(&d.album_rejected_names)
            .unwrap_or_else(|_| "[]".into()),
        album_locked: d.album_locked,
        artwork_rejected: d.artwork_rejected,
        artwork_rejected_urls_json: serde_json::to_string(&d.artwork_rejected_urls)
            .unwrap_or_else(|_| "[]".into()),
        lyrics: d.lyrics,
        genres_json: serde_json::to_string(&d.genres).unwrap_or_else(|_| "[]".into()),
        year: d.year,
        is_thai: d.is_thai,
        thai_source_url: d.thai_source_url,
        fetched_at: d.fetched_at_epoch_ms,
    }
}

/// Wire shape for pin JSON exchanged with Kotlin (camelCase).
#[derive(serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
struct ManualLinkDto {
    playlist_id: String,
    track_key: String,
    file_path: String,
}

fn err(e: slotify_db::DbError) -> SlotifyError {
    SlotifyError::Message(e.to_string())
}

fn local_track_row(t: LocalTrackSnapshot) -> LocalTrackRow {
    LocalTrackRow {
        file_path: t.file_path,
        display_path: t.display_path,
        title: t.title,
        artist: t.artist,
        album: t.album,
        duration_ms: t.duration_ms,
        track_number: t.track_number,
        isrc: t.isrc,
        file_format: t.file_format,
        file_size_bytes: t.file_size_bytes,
        mark: t.mark,
    }
}

fn local_track_snapshot(r: LocalTrackRow) -> LocalTrackSnapshot {
    LocalTrackSnapshot {
        file_path: r.file_path,
        display_path: r.display_path,
        title: r.title,
        artist: r.artist,
        album: r.album,
        duration_ms: r.duration_ms,
        track_number: r.track_number,
        isrc: r.isrc,
        file_format: r.file_format,
        file_size_bytes: r.file_size_bytes,
        mark: r.mark,
    }
}

/// Flat UniFFI error — message only (no business rules).
/// `flat_error` is **enum-only** in UniFFI 0.29 (not a struct).
#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error, uniffi::Error)]
#[uniffi(flat_error)]
pub enum SlotifyError {
    #[error("{0}")]
    Message(String),
}

#[derive(uniffi::Record)]
pub struct SettingsSnapshot {
    pub volume: f64,
    pub match_threshold: f64,
    pub youtube_batch_min_score: f64,
    pub loudness_balance: bool,
    pub show_loudness_chips: bool,
    pub library_roots_json: String,
}

#[derive(uniffi::Record)]
pub struct LocalTrackSnapshot {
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

// ── Wire DTOs (camelCase JSON matching Kotlin) ──────────────────────────

/// Sidecar outbox intent enqueued in the same txn as a metadata put (T14).
#[derive(uniffi::Record, Clone)]
pub struct SidecarOutboxEnqueue {
    pub kind: String,
    pub dir_path: String,
    pub file_name: String,
    /// Full next `slotify-metadata.json` document.
    pub payload_json: String,
    /// Hash of `payload_json` — T15 drain skips no-op writes.
    pub content_hash: String,
}

/// One due `sidecar_outbox` row for the drain worker (T15).
#[derive(uniffi::Record, Clone)]
pub struct SidecarOutboxRecord {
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

fn sidecar_outbox_record(r: SidecarOutboxRow) -> SidecarOutboxRecord {
    SidecarOutboxRecord {
        id: r.id,
        kind: r.kind,
        dir_path: r.dir_path,
        file_name: r.file_name,
        payload_json: r.payload_json,
        content_hash: r.content_hash,
        attempts: r.attempts,
        next_retry_at: r.next_retry_at,
        last_error: r.last_error,
    }
}

/// Typed UniFFI record for point get/put (no JSON text on the hot path).
#[derive(uniffi::Record, Clone)]
pub struct LoudnessRecord {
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

fn loudness_record(r: LoudnessRow) -> LoudnessRecord {
    LoudnessRecord {
        file_path: r.file_path,
        integrated_lufs: r.integrated_lufs,
        loudness_range: r.loudness_range,
        true_peak_dbtp: r.true_peak_dbtp,
        chip0_99: r.chip0_99,
        correction: r.correction,
        custom_gain_db: r.custom_gain_db,
        custom_limit_threshold_db: r.custom_limit_threshold_db,
        analysed_at: r.analysed_at,
    }
}

fn loudness_row_from_record(r: LoudnessRecord) -> LoudnessRow {
    LoudnessRow {
        file_path: r.file_path,
        integrated_lufs: r.integrated_lufs,
        loudness_range: r.loudness_range,
        true_peak_dbtp: r.true_peak_dbtp,
        chip0_99: r.chip0_99,
        correction: r.correction,
        custom_gain_db: r.custom_gain_db,
        custom_limit_threshold_db: r.custom_limit_threshold_db,
        analysed_at: r.analysed_at,
    }
}

#[derive(uniffi::Record, Clone)]
pub struct PlaylistLoudnessRecord {
    pub playlist_id: String,
    pub mean_lufs: f64,
    pub analysed_count: i64,
    pub total_members: i64,
    pub updated_at: i64,
}

fn playlist_loudness_record(r: PlaylistLoudnessRow) -> PlaylistLoudnessRecord {
    PlaylistLoudnessRecord {
        playlist_id: r.playlist_id,
        mean_lufs: r.mean_lufs,
        analysed_count: r.analysed_count,
        total_members: r.total_members,
        updated_at: r.updated_at,
    }
}

fn playlist_loudness_row_from_record(r: PlaylistLoudnessRecord) -> PlaylistLoudnessRow {
    PlaylistLoudnessRow {
        playlist_id: r.playlist_id,
        mean_lufs: r.mean_lufs,
        analysed_count: r.analysed_count,
        total_members: r.total_members,
        updated_at: r.updated_at,
    }
}

#[derive(serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
struct LoudnessDto {
    file_path: String,
    integrated_lufs: f64,
    loudness_range: f64,
    true_peak_dbtp: f64,
    // Kotlin LoudnessWire uses chip0_99 (not serde camelCase chip099).
    #[serde(rename = "chip0_99")]
    chip0_99: i64,
    correction: String,
    custom_gain_db: f64,
    custom_limit_threshold_db: f64,
    analysed_at: i64,
}

fn loudness_dto(r: LoudnessRow) -> LoudnessDto {
    LoudnessDto {
        file_path: r.file_path,
        integrated_lufs: r.integrated_lufs,
        loudness_range: r.loudness_range,
        true_peak_dbtp: r.true_peak_dbtp,
        chip0_99: r.chip0_99,
        correction: r.correction,
        custom_gain_db: r.custom_gain_db,
        custom_limit_threshold_db: r.custom_limit_threshold_db,
        analysed_at: r.analysed_at,
    }
}

fn loudness_row(d: LoudnessDto) -> LoudnessRow {
    LoudnessRow {
        file_path: d.file_path,
        integrated_lufs: d.integrated_lufs,
        loudness_range: d.loudness_range,
        true_peak_dbtp: d.true_peak_dbtp,
        chip0_99: d.chip0_99,
        correction: d.correction,
        custom_gain_db: d.custom_gain_db,
        custom_limit_threshold_db: d.custom_limit_threshold_db,
        analysed_at: d.analysed_at,
    }
}

#[derive(serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
struct PlaylistLoudnessDto {
    playlist_id: String,
    mean_lufs: f64,
    analysed_count: i64,
    total_members: i64,
    updated_at: i64,
}

fn playlist_loudness_dto(r: PlaylistLoudnessRow) -> PlaylistLoudnessDto {
    PlaylistLoudnessDto {
        playlist_id: r.playlist_id,
        mean_lufs: r.mean_lufs,
        analysed_count: r.analysed_count,
        total_members: r.total_members,
        updated_at: r.updated_at,
    }
}

#[derive(serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
struct FingerprintDto {
    path: String,
    size_bytes: i64,
    head_hash: String,
    tail_hash: String,
    tags_json: String,
    updated_at: i64,
}

fn fingerprint_dto(r: FingerprintRow) -> FingerprintDto {
    FingerprintDto {
        path: r.file_path,
        size_bytes: r.size_bytes,
        head_hash: r.head_hash,
        tail_hash: r.tail_hash,
        tags_json: r.tags_json,
        updated_at: r.updated_at,
    }
}

fn fingerprint_row(d: FingerprintDto) -> FingerprintRow {
    FingerprintRow {
        file_path: d.path,
        size_bytes: d.size_bytes,
        head_hash: d.head_hash,
        tail_hash: d.tail_hash,
        tags_json: d.tags_json,
        updated_at: d.updated_at,
    }
}

#[derive(serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
struct PlaybackDto {
    active_playlist_id: Option<String>,
    shuffle: bool,
    mode: String,
    by_playlist_json: String,
}

fn playback_dto(s: PlaybackStateRow) -> PlaybackDto {
    PlaybackDto {
        active_playlist_id: s.active_playlist_id,
        shuffle: s.shuffle,
        mode: s.mode,
        by_playlist_json: s.by_playlist_json,
    }
}

fn playback_row(d: PlaybackDto) -> PlaybackStateRow {
    PlaybackStateRow {
        active_playlist_id: d.active_playlist_id,
        shuffle: d.shuffle,
        mode: d.mode,
        by_playlist_json: d.by_playlist_json,
        updated_at: 0,
    }
}

#[derive(serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
struct QuarantineDto {
    file_path: String,
    mtime_ms: i64,
    size_bytes: i64,
}

#[derive(serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
struct WaveformDto {
    file_path: String,
    peaks_json: String,
    freqs_json: String,
    duration_ms: i64,
    analysed_at: i64,
}

fn waveform_dto(r: WaveformRow) -> WaveformDto {
    WaveformDto {
        file_path: r.file_path,
        peaks_json: r.peaks_json,
        freqs_json: r.freqs_json,
        duration_ms: r.duration_ms,
        analysed_at: r.analysed_at,
    }
}

fn waveform_row(d: WaveformDto) -> WaveformRow {
    WaveformRow {
        file_path: d.file_path,
        peaks_json: d.peaks_json,
        freqs_json: d.freqs_json,
        duration_ms: d.duration_ms,
        analysed_at: d.analysed_at,
    }
}

/// Wire shape matching Kotlin `Metaplaylist` (kotlinx defaults + camelCase).
#[derive(serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
struct MetaplaylistDto {
    id: String,
    name: String,
    #[serde(default = "default_metaplay_mode")]
    mode: String,
    #[serde(default)]
    members: Vec<MetaplayMemberDto>,
    #[serde(default)]
    #[serde(rename = "trackPaths")]
    track_paths: Vec<String>,
    #[serde(default)]
    #[serde(rename = "createdAtEpochMs")]
    created_at_epoch_ms: i64,
    #[serde(default)]
    #[serde(rename = "lastAddedAtEpochMs")]
    last_added_at_epoch_ms: i64,
}

fn default_metaplay_mode() -> String {
    "FOLD_LINEAR".into()
}

#[derive(serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
struct MetaplayMemberDto {
    kind: String,
    r#ref: String,
    label: String,
    #[serde(default)]
    album_artist: Option<String>,
}

fn metaplaylist_row(d: MetaplaylistDto) -> MetaplaylistRow {
    MetaplaylistRow {
        id: d.id,
        name: d.name,
        mode: d.mode,
        created_at: d.created_at_epoch_ms,
        last_added_at: d.last_added_at_epoch_ms,
        members: d
            .members
            .into_iter()
            .map(|m| MetaplayMemberRow {
                kind: m.kind,
                r#ref: m.r#ref,
                label: m.label,
                album_artist: m.album_artist,
            })
            .collect(),
        track_paths: d.track_paths,
    }
}

fn metaplaylist_dto(r: MetaplaylistRow) -> MetaplaylistDto {
    MetaplaylistDto {
        id: r.id,
        name: r.name,
        mode: r.mode,
        members: r
            .members
            .into_iter()
            .map(|m| MetaplayMemberDto {
                kind: m.kind,
                r#ref: m.r#ref,
                label: m.label,
                album_artist: m.album_artist,
            })
            .collect(),
        track_paths: r.track_paths,
        created_at_epoch_ms: r.created_at,
        last_added_at_epoch_ms: r.last_added_at,
    }
}

uniffi::setup_scaffolding!();
