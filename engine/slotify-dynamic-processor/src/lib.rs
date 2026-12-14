//! Real-time dynamics: makeup → compressor → limiter.
//!
//! Analyses amplitude and adjusts amplitude sample by sample (peak envelope,
//! static ratio curve, attack/release smoothing). Combined gain reduction is
//! computed from the **actual** applied compressor/limiter gains — makeup is
//! never counted as reduction.
//!
//! Loudness chips / `CorrectionPlan` stay in Kotlin; this crate only *applies*
//! the numbers it is given.
//!
//! Hosts:
//! - **Linux (now):** VLC audio-filter plugin (`vlc/slotify_dynamics.c`)
//! - **Android (later):** Media3 `AudioProcessor` via C ABI (`sdp_process_i16` / `f32`)

mod c_api;
mod params;
mod processor;

pub use c_api::{
    sdp_create, sdp_destroy, sdp_gain_reduction_db, sdp_is_neutral, sdp_last_gain_reduction_db,
    sdp_params_from_correction_plan, sdp_process_f32, sdp_process_i16, sdp_reset, sdp_set_params,
    SdpParams,
};
pub use params::{CompressorParams, DynamicsParams, LimiterParams};
pub use processor::DynamicsProcessor;

/// Full-scale reference in dBFS used for level conversion.
pub const FULL_SCALE_DB: f32 = 0.0;

/// Convert linear amplitude (≥ 0) to dBFS.
pub fn amp_to_db(amp: f32) -> f32 {
    if amp <= 1e-10 {
        -120.0
    } else {
        20.0 * amp.log10()
    }
}

/// Convert dBFS to linear gain.
pub fn db_to_amp(db: f32) -> f32 {
    10f32.powf(db / 20.0)
}
