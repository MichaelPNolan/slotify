//! Runtime parameters for one dynamics chain.
//!
//! Defaults mirror Slotify’s shared limiter constants so a chip-driven
//! `CorrectionPlan` maps 1:1 (Kotlin stays the decision layer).

/// Compressor: ratio curve above [threshold_db](CompressorParams::threshold_db).
#[derive(Debug, Clone, PartialEq)]
pub struct CompressorParams {
    /// When false, stage is transparent (gain 1.0).
    pub enabled: bool,
    /// dBFS where reduction starts (typical −20…0).
    pub threshold_db: f32,
    /// > 1. 2.0 = 2:1 above threshold. 1.0 = no reduction.
    pub ratio: f32,
    /// Gain envelope attack (ms). Fast = punchy.
    pub attack_ms: f32,
    /// Gain envelope release (ms). Slow = smoother GR.
    pub release_ms: f32,
    /// Soft knee width in dB (0 = hard knee).
    pub knee_db: f32,
}

impl Default for CompressorParams {
    fn default() -> Self {
        Self {
            enabled: false,
            threshold_db: -18.0,
            ratio: 2.0,
            attack_ms: 10.0,
            release_ms: 100.0,
            knee_db: 6.0,
        }
    }
}

/// Limiter: hard ceiling so peaks cannot exceed [ceiling_db](LimiterParams::ceiling_db).
#[derive(Debug, Clone, PartialEq)]
pub struct LimiterParams {
    pub enabled: bool,
    /// dBFS ceiling (≤ 0). Sample peak after makeup/compress is clamped here.
    pub ceiling_db: f32,
    /// Time for the limiter gain to fall to a new lower value (ms).
    pub attack_ms: f32,
    /// Time for limiter gain to recover toward 1.0 (ms).
    pub release_ms: f32,
}

impl Default for LimiterParams {
    fn default() -> Self {
        Self {
            enabled: false,
            ceiling_db: -1.0,
            // Slotify LIMITER_ATTACK_MS / LIMITER_RELEASE_MS
            attack_ms: 5.0,
            release_ms: 50.0,
        }
    }
}

/// Full chain: makeup first, then compressor, then limiter (hard ceiling).
#[derive(Debug, Clone, PartialEq)]
pub struct DynamicsParams {
    /// Fixed linear gain in dB applied **before** compressor/limiter
    /// (Recommended boost / Custom gain from loudness chips). Not part of GR.
    pub makeup_db: f32,
    pub compressor: CompressorParams,
    pub limiter: LimiterParams,
    /// Smoothing for the published combined GR (display).
    pub gr_attack_ms: f32,
    pub gr_release_ms: f32,
}

impl Default for DynamicsParams {
    fn default() -> Self {
        Self {
            makeup_db: 0.0,
            compressor: CompressorParams::default(),
            limiter: LimiterParams::default(),
            gr_attack_ms: 1.0,
            gr_release_ms: 80.0,
        }
    }
}

impl DynamicsParams {
    /// Slotify-style makeup + optional hard limiter (no separate compressor).
    pub fn from_correction_plan(boost_db: f32, enable_limiter: bool, ceiling_db: f32) -> Self {
        Self {
            makeup_db: boost_db,
            compressor: CompressorParams {
                enabled: false,
                ..Default::default()
            },
            limiter: LimiterParams {
                enabled: enable_limiter,
                ceiling_db: ceiling_db.clamp(-24.0, 0.0),
                ..Default::default()
            },
            ..Default::default()
        }
    }

    pub fn is_neutral(&self) -> bool {
        self.makeup_db.abs() <= 0.01
            && !self.compressor.enabled
            && !self.limiter.enabled
    }
}
