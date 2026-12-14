//! C ABI for hosts: VLC audio-filter plugin now; ExoPlayer `AudioProcessor`
//! / JNI later. POD structs only — no Rust types across the boundary.
//!
//! Design notes for Android (future):
//! - `sdp_process_i16` matches Media3 `AudioProcessor` int16 ByteBuffers.
//! - **Real-time:** `sdp_process_f32` / `sdp_process_i16` do not allocate
//!   (i16 uses a 1KB stack scratch). Call `sdp_set_params` between blocks only.
//!   Channels: mono (1) and stereo (2) only — `sdp_create` rejects > 2.
//!   `sdp_sync_global_params` uses try_lock — never blocks on the audio thread.
//! - `sdp_process_f32` matches float PCM / f32 sinks.
//! - Params are copied into the instance (slot-in): host can push a new
//!   `SdpParams` between blocks without recreating the chain.
//! - `sdp_gain_reduction_db` is lock-free for a UI poller (no mic permission).

use crate::params::{CompressorParams, DynamicsParams, LimiterParams};
use crate::processor::DynamicsProcessor;
use std::os::raw::c_int;
use std::sync::atomic::{AtomicU32, Ordering};
use std::sync::Mutex;

/// C-layout parameter block (keep in sync with `slotify_dynamic_processor.h`).
#[repr(C)]
#[derive(Debug, Clone, Copy)]
pub struct SdpParams {
    pub makeup_db: f32,
    pub compressor_enabled: c_int,
    pub compressor_threshold_db: f32,
    pub compressor_ratio: f32,
    pub compressor_attack_ms: f32,
    pub compressor_release_ms: f32,
    pub compressor_knee_db: f32,
    pub limiter_enabled: c_int,
    pub limiter_ceiling_db: f32,
    pub limiter_attack_ms: f32,
    pub limiter_release_ms: f32,
    pub gr_attack_ms: f32,
    pub gr_release_ms: f32,
}

impl Default for SdpParams {
    fn default() -> Self {
        let d = DynamicsParams::default();
        Self::from(&d)
    }
}

impl From<&DynamicsParams> for SdpParams {
    fn from(p: &DynamicsParams) -> Self {
        Self {
            makeup_db: p.makeup_db,
            compressor_enabled: p.compressor.enabled as c_int,
            compressor_threshold_db: p.compressor.threshold_db,
            compressor_ratio: p.compressor.ratio,
            compressor_attack_ms: p.compressor.attack_ms,
            compressor_release_ms: p.compressor.release_ms,
            compressor_knee_db: p.compressor.knee_db,
            limiter_enabled: p.limiter.enabled as c_int,
            limiter_ceiling_db: p.limiter.ceiling_db,
            limiter_attack_ms: p.limiter.attack_ms,
            limiter_release_ms: p.limiter.release_ms,
            gr_attack_ms: p.gr_attack_ms,
            gr_release_ms: p.gr_release_ms,
        }
    }
}

impl SdpParams {
    pub fn to_dynamics(self) -> DynamicsParams {
        DynamicsParams {
            makeup_db: self.makeup_db,
            compressor: CompressorParams {
                enabled: self.compressor_enabled != 0,
                threshold_db: self.compressor_threshold_db,
                ratio: self.compressor_ratio.max(1.0),
                attack_ms: self.compressor_attack_ms.max(0.0),
                release_ms: self.compressor_release_ms.max(0.0),
                knee_db: self.compressor_knee_db.max(0.0),
            },
            limiter: LimiterParams {
                enabled: self.limiter_enabled != 0,
                ceiling_db: self.limiter_ceiling_db.clamp(-24.0, 0.0),
                attack_ms: self.limiter_attack_ms.max(0.0),
                release_ms: self.limiter_release_ms.max(0.0),
            },
            gr_attack_ms: self.gr_attack_ms.max(0.0),
            gr_release_ms: self.gr_release_ms.max(0.0),
        }
    }

    /// Slotify CorrectionPlan → params (makeup + optional hard limiter).
    pub fn from_correction_plan(boost_db: f32, enable_limiter: c_int, ceiling_db: f32) -> Self {
        SdpParams {
            makeup_db: boost_db,
            compressor_enabled: 0,
            limiter_enabled: enable_limiter,
            limiter_ceiling_db: ceiling_db.clamp(-24.0, 0.0),
            ..SdpParams::default()
        }
    }
}

/// Process-wide GR: value from the **most recently processed** processor
/// (last-writer-wins if several exist). Atomic f32 bits — lock-free UI poll.
/// Prefer `sdp_gain_reduction_db(handle)` when the host has a single instance.
static LAST_GR_BITS: AtomicU32 = AtomicU32::new(0);

/// Process-wide CorrectionPlan params (shared by VLC plugin + Kotlin JNA).
/// Lives in **this** cdylib so every dlopen of the plugin shares one copy.
///
/// Locking model (keep it this simple):
/// - **Control / UI:** `sdp_set_global_from_plan` / `sdp_get_global_plan` use `lock()`
///   — rare (slider / track change), blocking is fine.
/// - **Audio:** `sdp_sync_global_params` uses `try_lock()` only — if the control
///   thread holds the mutex, the callback keeps last params instead of waiting.
/// Uncontended `try_lock` is a single CAS; no allocation, no priority inversion
/// from a blocked audio thread.
static GLOBAL_PARAMS: Mutex<SdpParams> = Mutex::new(SdpParams {
    makeup_db: 0.0,
    compressor_enabled: 0,
    compressor_threshold_db: -18.0,
    compressor_ratio: 2.0,
    compressor_attack_ms: 10.0,
    compressor_release_ms: 100.0,
    compressor_knee_db: 6.0,
    limiter_enabled: 0,
    limiter_ceiling_db: -1.0,
    limiter_attack_ms: 5.0,
    limiter_release_ms: 50.0,
    gr_attack_ms: 1.0,
    gr_release_ms: 80.0,
});

fn publish_gr(db: f32) {
    LAST_GR_BITS.store(db.to_bits(), Ordering::Relaxed);
}

/// Last combined GR (dB) published by any `process` in this process.
/// Safe to poll from a UI thread (Relaxed atomic). See [LAST_GR_BITS].
#[no_mangle]
pub extern "C" fn sdp_last_gain_reduction_db() -> f32 {
    f32::from_bits(LAST_GR_BITS.load(Ordering::Relaxed))
}

/// Push CorrectionPlan into the process-wide param slot (makeup + limiter).
/// VLC filter and Kotlin both call this so Custom gain applies immediately.
#[no_mangle]
pub extern "C" fn sdp_set_global_from_plan(
    boost_db: f32,
    enable_limiter: c_int,
    ceiling_db: f32,
) -> c_int {
    let p = SdpParams::from_correction_plan(boost_db, enable_limiter, ceiling_db);
    if let Ok(mut g) = GLOBAL_PARAMS.lock() {
        *g = p;
        0
    } else {
        -1
    }
}

/// Copy process-wide params into [p] (called every audio block by the VLC filter).
///
/// **Never blocks the audio thread.** Uses `try_lock`: if Kotlin is mid-update,
/// this block keeps the previous params and returns 0. One stale block (~10ms)
/// is inaudible; waiting on a mutex in the callback is not.
#[no_mangle]
pub extern "C" fn sdp_sync_global_params(p: *mut DynamicsProcessor) -> c_int {
    if p.is_null() {
        return -1;
    }
    let Ok(g) = GLOBAL_PARAMS.try_lock() else {
        return 0; // contended — skip this block, do not wait
    };
    let copy = *g;
    drop(g);
    unsafe { &mut *p }.set_params(copy.to_dynamics());
    0
}

/// Read process-wide makeup/limiter for diagnostics (host status line).
#[no_mangle]
pub extern "C" fn sdp_get_global_plan(
    boost_out: *mut f32,
    limiter_out: *mut c_int,
    ceiling_out: *mut f32,
) -> c_int {
    let g = match GLOBAL_PARAMS.lock() {
        Ok(g) => *g,
        Err(_) => return -1,
    };
    if !boost_out.is_null() {
        unsafe { *boost_out = g.makeup_db };
    }
    if !limiter_out.is_null() {
        unsafe { *limiter_out = g.limiter_enabled };
    }
    if !ceiling_out.is_null() {
        unsafe { *ceiling_out = g.limiter_ceiling_db };
    }
    0
}

/// Create a processor. **Mono (1) or stereo (2) only** — else NULL.
/// Multichannel hosts must downmix to stereo first or bypass the DSP.
#[no_mangle]
pub extern "C" fn sdp_create(sample_rate: f32, channels: c_int, params: *const SdpParams) -> *mut DynamicsProcessor {
    if channels < 1 || channels > 2 {
        return std::ptr::null_mut();
    }
    let p = if params.is_null() {
        DynamicsParams::default()
    } else {
        unsafe { *params }.to_dynamics()
    };
    Box::into_raw(Box::new(DynamicsProcessor::new(
        sample_rate,
        channels as usize,
        p,
    )))
}

#[no_mangle]
pub extern "C" fn sdp_destroy(p: *mut DynamicsProcessor) {
    if !p.is_null() {
        drop(unsafe { Box::from_raw(p) });
    }
}

/// Copy new params into an existing instance (no realloc; safe between blocks).
#[no_mangle]
pub extern "C" fn sdp_set_params(p: *mut DynamicsProcessor, params: *const SdpParams) {
    if p.is_null() || params.is_null() {
        return;
    }
    let proc = unsafe { &mut *p };
    let next = unsafe { *params }.to_dynamics();
    proc.set_params(next);
}

#[no_mangle]
pub extern "C" fn sdp_reset(p: *mut DynamicsProcessor) {
    if !p.is_null() {
        unsafe { &mut *p }.reset();
    }
}

#[no_mangle]
/// Per-instance smoothed GR (dB). Lock-free; safe to call from a UI thread
/// while `sdp_process_*` runs on the audio thread (atomic snapshot, not live `gr_db`).
#[no_mangle]
pub extern "C" fn sdp_gain_reduction_db(p: *const DynamicsProcessor) -> f32 {
    if p.is_null() {
        return 0.0;
    }
    unsafe { &*p }.gain_reduction_db()
}

/// True when params are effectively bypass (host may skip work).
#[no_mangle]
pub extern "C" fn sdp_is_neutral(p: *const DynamicsProcessor) -> c_int {
    if p.is_null() {
        return 1;
    }
    unsafe { &*p }.params().is_neutral() as c_int
}

/// Process interleaved f32 PCM in place. `len` = total samples (frames × ch).
#[no_mangle]
pub extern "C" fn sdp_process_f32(p: *mut DynamicsProcessor, samples: *mut f32, len: usize) -> c_int {
    if p.is_null() || samples.is_null() {
        return -1;
    }
    let proc = unsafe { &mut *p };
    let buf = unsafe { std::slice::from_raw_parts_mut(samples, len) };
    if buf.len() % proc.channels() != 0 {
        return -2;
    }
    proc.process_interleaved(buf);
    publish_gr(proc.gain_reduction_db());
    0
}

/// Process interleaved signed 16-bit PCM in place (ExoPlayer `AudioProcessor` shape).
#[no_mangle]
pub extern "C" fn sdp_process_i16(p: *mut DynamicsProcessor, samples: *mut i16, len: usize) -> c_int {
    if p.is_null() || samples.is_null() {
        return -1;
    }
    let proc = unsafe { &mut *p };
    let buf = unsafe { std::slice::from_raw_parts_mut(samples, len) };
    if buf.len() % proc.channels() != 0 {
        return -2;
    }
    // Convert → f32 → process → convert back. Scratch is **stack** only
    // (no heap in the audio callback). CHUNK is a multiple of 1 and 2; we
    // still shrink each step to a whole frame count so stereo never splits.
    const CHUNK: usize = 256;
    let ch = proc.channels();
    let mut scratch = [0f32; CHUNK];
    let mut i = 0;
    while i < buf.len() {
        let mut n = (buf.len() - i).min(CHUNK);
        n -= n % ch; // complete interleaved frames only
        if n == 0 {
            return -2;
        }
        for j in 0..n {
            scratch[j] = buf[i + j] as f32 / 32768.0;
        }
        proc.process_interleaved(&mut scratch[..n]);
        for j in 0..n {
            let v = (scratch[j] * 32767.0).round().clamp(-32768.0, 32767.0);
            buf[i + j] = v as i16;
        }
        i += n;
    }
    publish_gr(proc.gain_reduction_db());
    0
}

/// CorrectionPlan-style helper: build params without going through Rust types in the host.
#[no_mangle]
pub extern "C" fn sdp_params_from_correction_plan(
    boost_db: f32,
    enable_limiter: c_int,
    ceiling_db: f32,
    out: *mut SdpParams,
) -> c_int {
    if out.is_null() {
        return -1;
    }
    unsafe { *out = SdpParams::from_correction_plan(boost_db, enable_limiter, ceiling_db) };
    0
}
