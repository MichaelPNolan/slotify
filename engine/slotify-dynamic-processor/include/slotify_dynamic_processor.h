/* slotify_dynamic_processor.h — C ABI for VLC filter / ExoPlayer AudioProcessor / JNI.
 *
 * Slot-in modes (Android ExoPlayer later):
 *   - int16 interleaved: sdp_process_i16  (Media3 AudioProcessor ByteBuffers)
 *   - float32 interleaved: sdp_process_f32
 *   - sdp_set_params between blocks — no recreate
 *   - sdp_last_gain_reduction_db / sdp_gain_reduction_db — lock-free UI poll,
 *     no RECORD_AUDIO. Safe concurrent with sdp_process_* (atomic snapshots).
 *     sdp_last_* is last-writer-wins if multiple processors exist.
 *
 * Keep struct layout in sync with Rust `SdpParams` (src/c_api.rs).
 */
#ifndef SLOTIFY_DYNAMIC_PROCESSOR_H
#define SLOTIFY_DYNAMIC_PROCESSOR_H

#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct SdpParams {
    float makeup_db;
    int compressor_enabled;
    float compressor_threshold_db;
    float compressor_ratio;
    float compressor_attack_ms;
    float compressor_release_ms;
    float compressor_knee_db;
    int limiter_enabled;
    float limiter_ceiling_db;
    float limiter_attack_ms;
    float limiter_release_ms;
    float gr_attack_ms;
    float gr_release_ms;
} SdpParams;

/* Opaque processor handle */
typedef struct SdpProcessor SdpProcessor;

/** Mono (1) or stereo (2) only. Multichannel: downmix at the host or return NULL / bypass. */
SdpProcessor *sdp_create(float sample_rate, int channels, const SdpParams *params);
void sdp_destroy(SdpProcessor *p);
void sdp_set_params(SdpProcessor *p, const SdpParams *params);
void sdp_reset(SdpProcessor *p);
float sdp_gain_reduction_db(const SdpProcessor *p);
int sdp_is_neutral(const SdpProcessor *p);

/* Interleaved PCM mono/stereo. len = frames * channels. Returns 0 ok, <0 error. */
int sdp_process_f32(SdpProcessor *p, float *samples, size_t len);
int sdp_process_i16(SdpProcessor *p, short *samples, size_t len);

/* Last GR published by any process() in this process (dB, ≥ 0). */
float sdp_last_gain_reduction_db(void);

/* Process-wide CorrectionPlan (shared by VLC filter + Kotlin JNA). */
int sdp_set_global_from_plan(float boost_db, int enable_limiter, float ceiling_db);
/**
 * Copy global plan into p. Never blocks (try_lock). Call from the audio
 * thread every block; if Kotlin is updating, this block keeps old params.
 */
int sdp_sync_global_params(SdpProcessor *p);
int sdp_get_global_plan(float *boost_out, int *limiter_out, float *ceiling_out);

int sdp_params_from_correction_plan(
    float boost_db,
    int enable_limiter,
    float ceiling_db,
    SdpParams *out);

#ifdef __cplusplus
}
#endif

#endif /* SLOTIFY_DYNAMIC_PROCESSOR_H */
