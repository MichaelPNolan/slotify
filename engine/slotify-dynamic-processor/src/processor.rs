//! Block processor: interleaved f32 PCM, stereo-linked peak envelope.

use std::sync::atomic::{AtomicU32, Ordering};

use crate::params::DynamicsParams;
use crate::{amp_to_db, db_to_amp};

/// One dynamics chain instance (create per stream / sample-rate).
pub struct DynamicsProcessor {
    params: DynamicsParams,
    sample_rate: f32,
    channels: usize,

    /// Linked peak envelope (linear, always ≥ 0).
    envelope: f32,
    /// Smoothed compressor gain (linear).
    comp_gain: f32,
    /// Smoothed limiter gain (linear).
    lim_gain: f32,
    /// Smoothed combined dynamics GR in dB (≥ 0). **Audio-thread only.**
    gr_db: f32,
    /// UI-visible snapshot of [Self::gr_db] (f32 bits). Written after each
    /// process block / reset; never read or written from the audio loop except
    /// that store. Safe to load from another thread (Relaxed is enough for a
    /// display meter).
    gr_db_bits: AtomicU32,
}

impl DynamicsProcessor {
    /// Slotify supports **mono (1) and stereo (2) only**. Host must downmix
    /// or bypass for 5.1+; we never remap or drop channels here.
    pub fn new(sample_rate: f32, channels: usize, params: DynamicsParams) -> Self {
        let sr = if sample_rate > 0.0 { sample_rate } else { 48_000.0 };
        debug_assert!(
            (1..=2).contains(&channels),
            "slotify DSP is mono/stereo only (got {channels} ch) — downmix or bypass at the host",
        );
        let ch = if channels < 1 { 1 } else { channels.min(2) };
        Self {
            params,
            sample_rate: sr,
            channels: ch,
            envelope: 0.0,
            comp_gain: 1.0,
            lim_gain: 1.0,
            gr_db: 0.0,
            gr_db_bits: AtomicU32::new(0.0f32.to_bits()),
        }
    }

    pub fn sample_rate(&self) -> f32 {
        self.sample_rate
    }

    pub fn channels(&self) -> usize {
        self.channels
    }

    /// Replace parameters (non-RT control thread). Keeps envelopes (no click reset).
    pub fn set_params(&mut self, params: DynamicsParams) {
        self.params = params;
    }

    pub fn params(&self) -> &DynamicsParams {
        &self.params
    }

    /// Smoothed combined compressor+limiter gain reduction in dB (makeup excluded).
    ///
    /// Reads the **atomic snapshot**, not the live audio-thread field — safe to
    /// call from a UI poller while `process_interleaved` runs on the audio thread.
    pub fn gain_reduction_db(&self) -> f32 {
        f32::from_bits(self.gr_db_bits.load(Ordering::Relaxed))
    }

    /// Reset envelopes (seek / flush). Publishes 0 GR for the UI.
    pub fn reset(&mut self) {
        self.envelope = 0.0;
        self.comp_gain = 1.0;
        self.lim_gain = 1.0;
        self.gr_db = 0.0;
        self.publish_gr(0.0);
    }

    /// Store smoothed GR for cross-thread UI reads (end of audio block).
    fn publish_gr(&self, db: f32) {
        self.gr_db_bits.store(db.to_bits(), Ordering::Relaxed);
    }

    /// Process interleaved PCM **in place**. Length must be a multiple of channels.
    pub fn process_interleaved(&mut self, samples: &mut [f32]) {
        let ch = self.channels;
        // Mono/stereo only — never treat multichannel as N independent streams.
        if ch == 0 || ch > 2 || samples.is_empty() {
            return;
        }
        let frames = samples.len() / ch;
        let makeup = db_to_amp(self.params.makeup_db);

        // Scalar copies once per block — no Clone/heap in the sample loop.
        let comp_on = self.params.compressor.enabled;
        let comp_thr = self.params.compressor.threshold_db;
        let comp_ratio = self.params.compressor.ratio;
        let comp_knee = self.params.compressor.knee_db;
        let lim_on = self.params.limiter.enabled;
        let lim_ceiling_db = self.params.limiter.ceiling_db;

        let comp_attack = coeff(self.sample_rate, self.params.compressor.attack_ms);
        let comp_release = coeff(self.sample_rate, self.params.compressor.release_ms);
        let lim_attack = coeff(self.sample_rate, self.params.limiter.attack_ms);
        let lim_release = coeff(self.sample_rate, self.params.limiter.release_ms);
        let gr_attack = coeff(self.sample_rate, self.params.gr_attack_ms);
        let gr_release = coeff(self.sample_rate, self.params.gr_release_ms);

        let ceiling_amp = if lim_on {
            db_to_amp(lim_ceiling_db)
        } else {
            f32::INFINITY
        };

        for frame in 0..frames {
            // Linked peak: max |x| across channels.
            let mut peak = 0.0f32;
            for c in 0..ch {
                let a = samples[frame * ch + c].abs();
                if a > peak {
                    peak = a;
                }
            }

            // Shared peak envelope when both stages are on.
            let (det_attack, det_release) = select_detector_coeffs(
                comp_on,
                lim_on,
                comp_attack,
                comp_release,
                lim_attack,
                lim_release,
            );
            let a = if peak > self.envelope {
                det_attack
            } else {
                det_release
            };
            self.envelope += a * (peak - self.envelope);
            if self.envelope < 0.0 {
                self.envelope = 0.0;
            }

            // Compressor static curve → smoothed gain.
            let target_comp = if comp_on && comp_ratio > 1.0 {
                compressor_gain(self.envelope, comp_thr, comp_ratio, comp_knee)
            } else {
                1.0
            };
            let c_a = if target_comp < self.comp_gain {
                comp_attack
            } else {
                comp_release
            };
            self.comp_gain += c_a * (target_comp - self.comp_gain);
            self.comp_gain = self.comp_gain.clamp(0.0, 1.0);

            // Makeup × compressor.
            let g_pre_lim = makeup * self.comp_gain;
            for c in 0..ch {
                samples[frame * ch + c] *= g_pre_lim;
            }

            // Limiter: hard ceiling on post-makeup/compress peak.
            let mut post_peak = 0.0f32;
            for c in 0..ch {
                let a = samples[frame * ch + c].abs();
                if a > post_peak {
                    post_peak = a;
                }
            }
            let target_lim = if lim_on && post_peak > ceiling_amp && post_peak > 0.0 {
                ceiling_amp / post_peak
            } else {
                1.0
            };
            let l_a = if target_lim < self.lim_gain {
                lim_attack
            } else {
                lim_release
            };
            self.lim_gain += l_a * (target_lim - self.lim_gain);
            self.lim_gain = self.lim_gain.clamp(0.0, 1.0);

            // Hard catch-up so this sample never exceeds the ceiling.
            let mut g_lim = self.lim_gain;
            if lim_on && post_peak > 0.0 {
                let max_ok = ceiling_amp / post_peak;
                if post_peak * g_lim > ceiling_amp {
                    g_lim = max_ok.min(g_lim);
                    self.lim_gain = g_lim;
                }
            }
            if g_lim < 1.0 {
                for c in 0..ch {
                    samples[frame * ch + c] *= g_lim;
                }
            }

            // Combined GR from **applied** comp×lim gains (makeup excluded).
            let applied = self.comp_gain * g_lim;
            let instant_gr = if applied > 1e-6 {
                (-amp_to_db(applied)).max(0.0)
            } else {
                120.0
            };
            let g_a = if instant_gr > self.gr_db {
                gr_attack
            } else {
                gr_release
            };
            self.gr_db += g_a * (instant_gr - self.gr_db);
            if self.gr_db < 0.0 {
                self.gr_db = 0.0;
            }
        }

        // One Relaxed store per block for the UI meter — not per sample.
        self.publish_gr(self.gr_db);
    }
}

/// One-pole coefficient for time constant [ms] at [sample_rate] Hz.
/// One-pole smoother step `a` for time constant `ms`.
/// `y += a * (target - y)`. **Larger `a` is faster**: `ms <= 0` → 1.0 (instant);
/// longer `ms` → smaller `a`. Use max() for faster attack, min() for slower release.
fn coeff(sample_rate: f32, ms: f32) -> f32 {
    if ms <= 0.0 {
        return 1.0;
    }
    let samples = (sample_rate * ms / 1000.0).max(1.0);
    1.0 - (-1.0 / samples).exp()
}

/// Pick peak-envelope coeffs when stages share one detector.
/// Combined: attack = faster of the two (**max** coeff), release = slower (**min**).
fn select_detector_coeffs(
    comp_on: bool,
    lim_on: bool,
    comp_attack: f32,
    comp_release: f32,
    lim_attack: f32,
    lim_release: f32,
) -> (f32, f32) {
    if comp_on && lim_on {
        (comp_attack.max(lim_attack), comp_release.min(lim_release))
    } else if comp_on {
        (comp_attack, comp_release)
    } else {
        (lim_attack, lim_release)
    }
}

#[cfg(test)]
mod envelope_coeffs {
    use super::{coeff, select_detector_coeffs};

    #[test]
    fn larger_coeff_is_faster() {
        let fast = coeff(48_000.0, 1.0);
        let slow = coeff(48_000.0, 50.0);
        assert!(fast > slow, "fast={fast} slow={slow}");
        assert_eq!(coeff(48_000.0, 0.0), 1.0);
    }

    #[test]
    fn combined_attack_is_faster_release_is_slower() {
        let (det_a, det_r) = select_detector_coeffs(
            true,
            true,
            0.2, // comp attack (faster)
            0.05, // comp release (faster)
            0.1, // lim attack (slower)
            0.2, // lim release (slower)
        );
        assert_eq!(det_a, 0.2, "attack must take max (faster)");
        assert_eq!(det_r, 0.05, "release must take min (slower)");
    }

    #[test]
    fn single_stage_uses_its_own_times() {
        let (a, r) = select_detector_coeffs(true, false, 0.3, 0.01, 0.9, 0.9);
        assert_eq!((a, r), (0.3, 0.01));
        let (a, r) = select_detector_coeffs(false, true, 0.3, 0.01, 0.2, 0.05);
        assert_eq!((a, r), (0.2, 0.05));
    }
}

/// Static compressor gain (linear) for envelope level [level] (linear ≥ 0).
///
/// Hard/soft knee on the dB overage:
/// - below threshold (− knee/2): unity
/// - above threshold (+ knee/2): `gr = over * (1 − 1/ratio)`
/// - inside knee: quadratic blend into the asymptote
fn compressor_gain(level: f32, threshold_db: f32, ratio: f32, knee_db: f32) -> f32 {
    let level_db = amp_to_db(level);
    let thr = threshold_db;
    let slope = 1.0 - 1.0 / ratio.max(1.0);
    let knee = knee_db.max(0.0);

    let gr_db = if knee <= 0.0 {
        // Hard knee.
        let over = level_db - thr;
        if over <= 0.0 {
            0.0
        } else {
            over * slope
        }
    } else {
        let half = knee * 0.5;
        if level_db <= thr - half {
            0.0
        } else if level_db >= thr + half {
            (level_db - thr) * slope
        } else {
            // Soft knee: x = level − (thr − half); gr = slope * x² / (2 * knee)
            let x = level_db - (thr - half);
            slope * x * x / (2.0 * knee)
        }
    };

    db_to_amp(-gr_db.max(0.0))
}
