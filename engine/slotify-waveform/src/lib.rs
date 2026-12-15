//! Seek-bar waveform: amplitude + dominant-frequency bars (port of
//! `WaveformAnalysis.kt`). UI hue/ARGB stays in Kotlin.
//!
//! C ABI (`sw_*`) matches the JNA bridge in `WaveformRust.kt`.

use std::f64::consts::PI;

pub const WAVEFORM_BARS: i32 = 240;
pub const WAVEFORM_FFT_SIZE: usize = 512;

/// One bar: peak 0..1 + dominant Hz (0 = silence).
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct WaveformBar {
    pub peak: f32,
    pub freq_hz: f32,
}

/// Build `bar_count` bars from mono PCM in −1..1 (same rules as Kotlin).
pub fn build_waveform(
    samples: &[f32],
    sample_rate: i32,
    duration_ms: i64,
    bar_count: usize,
) -> Vec<WaveformBar> {
    let _ = duration_ms; // stored by caller as WaveformData.durationMs
    if samples.is_empty() || sample_rate <= 0 || bar_count == 0 {
        return Vec::new();
    }
    let mut bars = Vec::with_capacity(bar_count);
    let total = samples.len();
    for b in 0..bar_count {
        let start = ((b as u64 * total as u64) / bar_count as u64) as usize;
        let start = start.min(total.saturating_sub(1));
        let end = (((b + 1) as u64 * total as u64) / bar_count as u64) as usize;
        let end = end.max(start + 1).min(total);
        let energy = slice_energy(samples, start, end);
        let freq = dominant_frequency_hz(samples, start, end, sample_rate);
        bars.push(WaveformBar {
            peak: energy,
            freq_hz: freq,
        });
    }
    normalize_peaks(&mut bars);
    bars
}

/// Peak/RMS blend per slice — identical constants to Kotlin.
fn slice_energy(samples: &[f32], start: usize, end: usize) -> f32 {
    let n = end as isize - start as isize;
    if n <= 0 {
        return 0.0;
    }
    let mut peak = 0.0f32;
    let mut sum_sq = 0.0f64;
    for &s in &samples[start..end] {
        let a = s.abs();
        if a > peak {
            peak = a;
        }
        sum_sq += (a as f64) * (a as f64);
    }
    let rms = (sum_sq / n as f64).sqrt() as f32;
    (0.35 * peak + 0.65 * rms).clamp(0.0, 1.0)
}

/// Strongest FFT bin in [start,end), Hann window, middle of slice, parabolic peak.
pub fn dominant_frequency_hz(samples: &[f32], start: usize, end: usize, sample_rate: i32) -> f32 {
    let n = end.saturating_sub(start);
    let fft_size = WAVEFORM_FFT_SIZE;
    if n < 32 || sample_rate <= 0 {
        return 0.0;
    }
    let center = start + n / 2;
    let half = fft_size / 2;
    let mut window = vec![0usize; fft_size];
    for (i, w) in window.iter_mut().enumerate() {
        let idx = center as isize - half as isize + i as isize;
        *w = idx.clamp(start as isize, end as isize - 1) as usize;
    }
    let mut re = vec![0.0f64; fft_size];
    let mut im = vec![0.0f64; fft_size];
    for i in 0..fft_size {
        let hann = 0.5 * (1.0 - (2.0 * PI * i as f64 / (fft_size as f64 - 1.0)).cos());
        re[i] = samples[window[i]] as f64 * hann;
    }
    fft_in_place(&mut re, &mut im);
    let mut best_bin = 0usize;
    let mut best_mag = 0.0f64;
    for bin in 1..fft_size / 2 {
        let mag = re[bin] * re[bin] + im[bin] * im[bin];
        if mag > best_mag {
            best_mag = mag;
            best_bin = bin;
        }
    }
    if best_mag < 1e-6 {
        return 0.0;
    }
    let y0 = mag_at(&re, &im, best_bin as isize - 1);
    let y1 = mag_at(&re, &im, best_bin as isize);
    let y2 = mag_at(&re, &im, best_bin as isize + 1);
    let denom = y0 - 2.0 * y1 + y2;
    let delta = if denom.abs() > 1e-12 {
        0.5 * (y0 - y2) / denom
    } else {
        0.0
    };
    let bin = best_bin as f64 + delta.clamp(-0.5, 0.5);
    let f = bin * sample_rate as f64 / fft_size as f64;
    (f as f32).clamp(0.0, sample_rate as f32 / 2.0)
}

fn mag_at(re: &[f64], im: &[f64], bin: isize) -> f64 {
    if bin < 0 || bin as usize >= re.len() {
        return 0.0;
    }
    let b = bin as usize;
    re[b] * re[b] + im[b] * im[b]
}

/// In-place radix-2 FFT (power-of-two length).
fn fft_in_place(re: &mut [f64], im: &mut [f64]) {
    let n = re.len();
    assert!(n > 0 && n.is_power_of_two(), "FFT size must be a power of two");
    let mut j = 0usize;
    for i in 1..n {
        let mut bit = n >> 1;
        while j & bit != 0 {
            j ^= bit;
            bit >>= 1;
        }
        j |= bit;
        if i < j {
            re.swap(i, j);
            im.swap(i, j);
        }
    }
    let mut len = 2usize;
    while len <= n {
        let ang = -2.0 * PI / len as f64;
        let w_re = ang.cos();
        let w_im = ang.sin();
        let mut i = 0usize;
        while i < n {
            let mut cur_re = 1.0f64;
            let mut cur_im = 0.0f64;
            for k in 0..len / 2 {
                let u_re = re[i + k];
                let u_im = im[i + k];
                let v_re = re[i + k + len / 2] * cur_re - im[i + k + len / 2] * cur_im;
                let v_im = re[i + k + len / 2] * cur_im + im[i + k + len / 2] * cur_re;
                re[i + k] = u_re + v_re;
                im[i + k] = u_im + v_im;
                re[i + k + len / 2] = u_re - v_re;
                im[i + k + len / 2] = u_im - v_im;
                let n_re = cur_re * w_re - cur_im * w_im;
                cur_im = cur_re * w_im + cur_im * w_re;
                cur_re = n_re;
            }
            i += len;
        }
        len <<= 1;
    }
}

/// Min–max stretch + parabolic shape; constant input → 0.45 mid-height.
pub fn normalize_peaks(bars: &mut [WaveformBar]) {
    if bars.is_empty() {
        return;
    }
    let mut min_peak = f32::MAX;
    let mut max_peak = 0.0f32;
    for b in bars.iter() {
        if b.peak < min_peak {
            min_peak = b.peak;
        }
        if b.peak > max_peak {
            max_peak = b.peak;
        }
    }
    let range = max_peak - min_peak;
    if range < 0.02 {
        for b in bars.iter_mut() {
            b.peak = 0.45;
        }
        return;
    }
    for b in bars.iter_mut() {
        let t = ((b.peak - min_peak) / range).clamp(0.0, 1.0);
        b.peak = (t * t).clamp(0.0, 1.0);
    }
}

// ── C ABI (JNA) ──────────────────────────────────────────────────────────

/// Build waveform into caller-owned `peaks`/`freqs` (len = `bar_count`).
/// Returns number of bars written, or -1 on error.
///
/// # Safety
/// `samples` must be valid for `len` floats; `peaks`/`freqs` for `bar_count`.
#[no_mangle]
pub unsafe extern "C" fn sw_build_waveform(
    samples: *const f32,
    len: usize,
    sample_rate: i32,
    duration_ms: i64,
    bar_count: i32,
    peaks_out: *mut f32,
    freqs_out: *mut f32,
) -> i32 {
    if samples.is_null() || peaks_out.is_null() || freqs_out.is_null() {
        return -1;
    }
    if bar_count <= 0 {
        return -1;
    }
    let bars_n = bar_count as usize;
    let slice = std::slice::from_raw_parts(samples, len);
    let bars = build_waveform(slice, sample_rate, duration_ms, bars_n);
    let n = bars.len().min(bars_n);
    for (i, b) in bars.iter().take(n).enumerate() {
        *peaks_out.add(i) = b.peak;
        *freqs_out.add(i) = b.freq_hz;
    }
    n as i32
}

/// Library version stamp for the bridge.
#[no_mangle]
pub extern "C" fn sw_version() -> u32 {
    1
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::f64::consts::PI;

    #[test]
    fn sine_freq_near_440() {
        let sr = 22050;
        let n = sr * 2;
        let mut samples = vec![0f32; n as usize];
        for (i, s) in samples.iter_mut().enumerate() {
            *s = (2.0 * PI * 440.0 * i as f64 / sr as f64).sin() as f32 * 0.8;
        }
        let bars = build_waveform(&samples, sr, 2000, 40);
        assert_eq!(bars.len(), 40);
        let mut sorted: Vec<f32> = bars.iter().map(|b| b.freq_hz).collect();
        sorted.sort_by(|a, b| a.partial_cmp(b).unwrap());
        let median = sorted[sorted.len() / 2];
        assert!((median - 440.0).abs() < 80.0, "median {median}");
        assert!(bars.iter().all(|b| b.peak >= 0.35 && b.peak <= 0.55));
    }

    #[test]
    fn constant_peaks_mid_height() {
        let bars = vec![WaveformBar { peak: 0.97, freq_hz: 500.0 }; 8];
        let mut b = bars;
        normalize_peaks(&mut b);
        assert!(b.iter().all(|x| (x.peak - 0.45).abs() < 0.01));
    }

    #[test]
    fn c_abi_roundtrip() {
        let sr = 22050;
        let n = sr as usize;
        let samples: Vec<f32> = (0..n)
            .map(|i| (2.0 * PI * 440.0 * i as f64 / sr as f64).sin() as f32)
            .collect();
        let mut peaks = vec![0f32; 16];
        let mut freqs = vec![0f32; 16];
        let written = unsafe {
            sw_build_waveform(
                samples.as_ptr(),
                samples.len(),
                sr,
                1000,
                16,
                peaks.as_mut_ptr(),
                freqs.as_mut_ptr(),
            )
        };
        assert_eq!(written, 16);
        assert!(peaks.iter().all(|p| *p >= 0.0 && *p <= 1.0));
    }
}
