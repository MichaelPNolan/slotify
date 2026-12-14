//! C ABI smoke tests (same shape ExoPlayer/JNI will use).

use slotify_dynamic_processor::{
    sdp_create, sdp_destroy, sdp_gain_reduction_db, sdp_is_neutral, sdp_last_gain_reduction_db,
    sdp_params_from_correction_plan, sdp_process_f32, sdp_process_i16, sdp_reset, sdp_set_params,
    SdpParams,
};
use std::os::raw::c_int;
use std::ptr;

#[test]
fn c_abi_create_process_f32_and_gr() {
    let mut params = SdpParams::default();
    sdp_params_from_correction_plan(6.0, 1, -1.0, &mut params);
    let p = sdp_create(48_000.0, 2, &params);
    assert!(!p.is_null());

    // Hot DC → limiter should engage.
    let mut buf = vec![1.0f32; 4800];
    let rc = sdp_process_f32(p, buf.as_mut_ptr(), buf.len());
    assert_eq!(rc, 0);
    let gr = sdp_gain_reduction_db(p);
    assert!(gr > 0.5, "expected GR after hot signal, got {gr}");
    let last = sdp_last_gain_reduction_db();
    assert!(last > 0.5, "global GR published, got {last}");

    sdp_destroy(p);
}

#[test]
fn c_abi_i16_matches_neutral_passthrough() {
    let params = SdpParams::default(); // neutral
    let p = sdp_create(48_000.0, 2, &params);
    assert!(!p.is_null());
    assert_eq!(sdp_is_neutral(p), 1);

    let mut buf: Vec<i16> = vec![0; 1024];
    for (i, s) in buf.iter_mut().enumerate() {
        *s = ((i % 100) as i16) - 50;
    }
    let before = buf.clone();
    let rc = sdp_process_i16(p, buf.as_mut_ptr(), buf.len());
    assert_eq!(rc, 0);
    for (a, b) in before.iter().zip(buf.iter()) {
        assert_eq!(a, b, "neutral i16 must be bit-identical");
    }
    sdp_destroy(p);
}

#[test]
fn c_abi_set_params_between_blocks() {
    let mut params = SdpParams::default();
    sdp_params_from_correction_plan(0.0, 0, 0.0, &mut params);
    let p = sdp_create(48_000.0, 2, &params);
    assert!(!p.is_null());

    let mut buf = vec![0.5f32; 512];
    assert_eq!(sdp_process_f32(p, buf.as_mut_ptr(), buf.len()), 0);
    assert!(sdp_gain_reduction_db(p) < 0.5);

    // Slot in limiter without recreating (ExoPlayer / live Custom slider).
    sdp_params_from_correction_plan(0.0, 1, -3.0, &mut params);
    sdp_set_params(p, &params);
    assert_eq!(sdp_is_neutral(p), 0);

    let mut hot = vec![1.0f32; 4800];
    assert_eq!(sdp_process_f32(p, hot.as_mut_ptr(), hot.len()), 0);
    let peak = hot.iter().fold(0f32, |m, x| m.max(x.abs()));
    assert!(peak <= 10f32.powf(-3.0 / 20.0) + 1e-3, "ceiling −3, peak {peak}");

    sdp_reset(p);
    sdp_destroy(p);
}

#[test]
fn c_abi_null_safety() {
    sdp_destroy(ptr::null_mut());
    assert_eq!(sdp_process_f32(ptr::null_mut(), ptr::null_mut(), 0), -1);
    assert_eq!(sdp_process_i16(ptr::null_mut(), ptr::null_mut(), 0), -1);
    let _ = sdp_gain_reduction_db(ptr::null());
    let _ = sdp_is_neutral(ptr::null());
    let mut out = SdpParams::default();
    let rc = sdp_params_from_correction_plan(0.0, 0, 0.0, &mut out);
    assert_eq!(rc, 0);
    let _ = 0 as c_int;
}

#[test]
fn sdp_create_rejects_multichannel() {
    let params = SdpParams::default();
    assert!(sdp_create(48_000.0, 3, &params).is_null());
    assert!(sdp_create(48_000.0, 6, &params).is_null());
    assert!(sdp_create(48_000.0, 8, &params).is_null());
    assert!(!sdp_create(48_000.0, 1, &params).is_null());
    assert!(!sdp_create(48_000.0, 2, &params).is_null());
    // leak-free create/destroy of valid handles
    let m = sdp_create(48_000.0, 1, &params);
    assert!(!m.is_null());
    sdp_destroy(m);
    let s = sdp_create(48_000.0, 2, &params);
    assert!(!s.is_null());
    sdp_destroy(s);
}

#[test]
fn sdp_process_i16_keeps_stereo_frames_whole() {
    let params = SdpParams::default();
    let p = sdp_create(48_000.0, 2, &params);
    assert!(!p.is_null());
    // Odd-looking length that is still a multiple of 2 (complete frames).
    let mut buf: Vec<i16> = vec![1000; 2 * 257];
    let rc = sdp_process_i16(p, buf.as_mut_ptr(), buf.len());
    assert_eq!(rc, 0, "len is whole frames of stereo");
    // Buffer length not multiple of channels → error, no partial frame work.
    let mut bad: Vec<i16> = vec![0; 3];
    assert_eq!(sdp_process_i16(p, bad.as_mut_ptr(), bad.len()), -2);
    sdp_destroy(p);
}
