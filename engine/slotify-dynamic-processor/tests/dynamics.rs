//! Behaviour tests: compressor, limiter, combined GR, makeup exclusion.

use slotify_dynamic_processor::{
    amp_to_db, db_to_amp, CompressorParams, DynamicsParams, DynamicsProcessor, LimiterParams,
};

/// Fill a stereo buffer with constant amplitude `amp` (both channels).
fn stereo_dc(frames: usize, amp: f32) -> Vec<f32> {
    let mut v = Vec::with_capacity(frames * 2);
    for _ in 0..frames {
        v.push(amp);
        v.push(amp);
    }
    v
}

/// Sine stereo at `freq` Hz, peak `amp`.
fn stereo_sine(frames: usize, sample_rate: f32, freq: f32, amp: f32) -> Vec<f32> {
    let mut v = Vec::with_capacity(frames * 2);
    for i in 0..frames {
        let t = i as f32 / sample_rate;
        let s = amp * (2.0 * std::f32::consts::PI * freq * t).sin();
        v.push(s);
        v.push(s);
    }
    v
}

fn peak_of(buf: &[f32]) -> f32 {
    buf.iter().fold(0f32, |m, &x| m.max(x.abs()))
}

/// Peak of the last `tail` samples — skips attack / envelope settle at the start.
fn peak_tail(buf: &[f32], tail: usize) -> f32 {
    let start = buf.len().saturating_sub(tail);
    peak_of(&buf[start..])
}

#[test]
fn below_threshold_compressor_is_transparent() {
    let mut p = DynamicsParams::default();
    p.compressor = CompressorParams {
        enabled: true,
        threshold_db: -12.0,
        ratio: 4.0,
        attack_ms: 1.0,
        release_ms: 10.0,
        knee_db: 0.0,
    };
    let mut proc = DynamicsProcessor::new(48_000.0, 2, p);
    // −18 dBFS peak ≈ 0.126 — under −12 threshold.
    let mut buf = stereo_dc(4800, db_to_amp(-18.0));
    proc.process_interleaved(&mut buf);
    let out = peak_of(&buf);
    let in_amp = db_to_amp(-18.0);
    assert!(
        (out - in_amp).abs() < 1e-3,
        "expected near-unity, got {out} vs {in_amp}"
    );
    assert!(proc.gain_reduction_db() < 0.2, "GR should be ~0");
}

#[test]
fn compressor_reduces_over_ratio() {
    let mut p = DynamicsParams::default();
    p.compressor = CompressorParams {
        enabled: true,
        threshold_db: -20.0,
        ratio: 4.0,
        attack_ms: 0.1,
        release_ms: 50.0,
        knee_db: 0.0,
    };
    let mut proc = DynamicsProcessor::new(48_000.0, 2, p);
    // Peak 0 dBFS: over = 20 dB → GR = 20 * (1 − 1/4) = 15 dB → steady out ≈ −15 dBFS
    let mut buf = stereo_dc(9600, 1.0);
    proc.process_interleaved(&mut buf);
    // Skip attack ramp — full-buffer peak would still include the first frames at unity.
    let out_db = amp_to_db(peak_tail(&buf, 2400));
    assert!(
        (out_db - (-15.0)).abs() < 1.0,
        "expected ≈ −15 dBFS after 4:1 from 0 dBFS, got {out_db}"
    );
    assert!(
        (proc.gain_reduction_db() - 15.0).abs() < 2.0,
        "GR ≈ 15 dB, got {}",
        proc.gain_reduction_db()
    );
}

#[test]
fn makeup_boosts_but_is_not_gain_reduction() {
    let mut p = DynamicsParams::default();
    p.makeup_db = 6.0;
    p.limiter = LimiterParams {
        enabled: true,
        ceiling_db: -1.0,
        attack_ms: 0.0,
        release_ms: 10.0,
    };
    let mut proc = DynamicsProcessor::new(48_000.0, 2, p);

    // Quiet signal: +6 dB makeup, no limiting.
    let mut quiet = stereo_dc(4800, db_to_amp(-20.0));
    proc.process_interleaved(&mut quiet);
    let out_db = amp_to_db(peak_of(&quiet));
    assert!(
        (out_db - (-14.0)).abs() < 0.5,
        "makeup +6 on −20 → ≈ −14, got {out_db}"
    );
    assert!(
        proc.gain_reduction_db() < 0.5,
        "makeup must not count as GR, got {}",
        proc.gain_reduction_db()
    );
}

#[test]
fn limiter_holds_ceiling_on_hot_signal() {
    let mut p = DynamicsParams::default();
    p.limiter = LimiterParams {
        enabled: true,
        ceiling_db: -1.0,
        attack_ms: 0.05,
        release_ms: 20.0,
    };
    let mut proc = DynamicsProcessor::new(48_000.0, 2, p);
    let ceiling = db_to_amp(-1.0);
    let mut buf = stereo_sine(19200, 48_000.0, 440.0, 1.0);
    proc.process_interleaved(&mut buf);
    let pk = peak_tail(&buf, 4800);
    assert!(
        pk <= ceiling + 1e-3,
        "peak {pk} must not exceed ceiling {ceiling}"
    );
    assert!(
        proc.gain_reduction_db() > 0.5,
        "hot sine should show GR, got {}",
        proc.gain_reduction_db()
    );
}

#[test]
fn combined_gr_matches_applied_comp_and_lim_not_makeup() {
    let mut p = DynamicsParams::default();
    p.makeup_db = 5.0;
    p.compressor = CompressorParams {
        enabled: true,
        threshold_db: -30.0,
        ratio: 1.5,
        attack_ms: 0.0,
        release_ms: 1000.0,
        knee_db: 0.0,
    };
    p.limiter = LimiterParams {
        enabled: true,
        ceiling_db: -6.0,
        attack_ms: 0.0,
        release_ms: 1000.0,
    };
    let mut proc = DynamicsProcessor::new(48_000.0, 2, p);

    let mut buf = stereo_dc(4800, 1.0);
    proc.process_interleaved(&mut buf);

    let out_db = amp_to_db(peak_tail(&buf, 1200));
    assert!(
        (out_db - (-6.0)).abs() < 0.5,
        "limited output ≈ −6 dBFS, got {out_db}"
    );

    let gr = proc.gain_reduction_db();
    assert!(gr > 1.0, "expected real dynamics GR, got {gr}");
    assert!(gr < 40.0, "GR {gr} should be finite");
}

#[test]
fn stereo_channels_stay_linked() {
    let mut p = DynamicsParams::default();
    p.compressor = CompressorParams {
        enabled: true,
        threshold_db: -20.0,
        ratio: 4.0,
        attack_ms: 0.0,
        release_ms: 500.0,
        knee_db: 0.0,
    };
    let mut proc = DynamicsProcessor::new(48_000.0, 2, p);
    // L hot, R quiet — linked detector uses max → both get same gain.
    let mut buf = Vec::new();
    for _ in 0..4800 {
        buf.push(1.0); // L
        buf.push(db_to_amp(-40.0)); // R
    }
    proc.process_interleaved(&mut buf);
    let l_out = buf[buf.len() - 2];
    let r_out = buf[buf.len() - 1];
    let in_ratio = 1.0 / db_to_amp(-40.0);
    let out_ratio = l_out / r_out.max(1e-12);
    assert!(
        (in_ratio - out_ratio).abs() / in_ratio < 0.05,
        "linked gain: in_ratio={in_ratio} out_ratio={out_ratio}"
    );
}

#[test]
fn correction_plan_maps_to_params() {
    let p = DynamicsParams::from_correction_plan(4.5, true, -1.0);
    assert!((p.makeup_db - 4.5).abs() < 1e-6);
    assert!(p.limiter.enabled);
    assert!((p.limiter.ceiling_db - (-1.0)).abs() < 1e-6);
    assert!(!p.compressor.enabled);
    assert!(!p.is_neutral());

    let n = DynamicsParams::from_correction_plan(0.0, false, 0.0);
    assert!(n.is_neutral());
}

#[test]
fn neutral_params_pass_audio_through() {
    let mut proc = DynamicsProcessor::new(48_000.0, 2, DynamicsParams::default());
    let mut buf = stereo_sine(2048, 48_000.0, 1000.0, 0.5);
    let before = buf.clone();
    proc.process_interleaved(&mut buf);
    for (a, b) in before.iter().zip(buf.iter()) {
        assert!((a - b).abs() < 1e-6, "neutral must not alter samples");
    }
    assert!(proc.gain_reduction_db() < 1e-3);
}
