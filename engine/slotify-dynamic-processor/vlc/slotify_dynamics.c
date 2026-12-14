/*
 * slotify_dynamics.c — VLC 3 audio-filter plugin wrapping slotify-dynamic-processor.
 *
 * Chain: decode → [this filter] → output.
 * PCM: S16N (interleaved int16) or FL32 (interleaved float).
 *
 * Params: process-global via C ABI (Kotlin JNA → sdp_set_global_from_plan).
 * GR meter: sdp_last_gain_reduction_db() — same process as vlcj on desktop.
 *
 * Lifecycle breadcrumbs → stderr + /tmp/slotify_dyn.log:
 *   PLUGIN_LOADED → MODULE_REGISTERED → FILTER_OPEN → FORMAT_NEGOTIATED
 *   → PROCESS → FILTER_CLOSE
 */

#include <vlc_common.h>
#include <vlc_plugin.h>
#include <vlc_filter.h>
#include <vlc_block.h>
#include <vlc_es.h>
#include <vlc_aout.h>

#include "slotify_dynamic_processor.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define MODULE_STRING "slotify_dynamics"

static void slotify_log(const char *msg)
{
    FILE *f = fopen("/tmp/slotify_dyn.log", "a");
    if (f) {
        fprintf(f, "%s\n", msg);
        fclose(f);
    }
    fprintf(stderr, "SLOTIFY_DYN: %s\n", msg);
    fflush(stderr);
}

/* dlopen (scan or first use) */
__attribute__((constructor))
static void slotify_dyn_loaded(void)
{
    slotify_log("PLUGIN_LOADED");
}

struct filter_sys_t {
    SdpProcessor *proc;
    int channels;
    int is_float;     /* 1 = FL32, 0 = S16N */
    int logged_first_process;
};

void slotify_vlc_set_from_plan(float boost_db, int enable_limiter, float ceiling_db)
{
    sdp_set_global_from_plan(boost_db, enable_limiter, ceiling_db);
}

float slotify_vlc_gr_db(void)
{
    return sdp_last_gain_reduction_db();
}

static block_t *AudioFilter(filter_t *p_filter, block_t *p_block)
{
    filter_sys_t *sys = p_filter->p_sys;
    char buf[320];
    if (!sys || !sys->proc || !p_block)
        return p_block;

    if (!sys->logged_first_process) {
        sys->logged_first_process = 1;
        snprintf(buf, sizeof(buf),
                 "PROCESS_FIRST buf=%zu nb_samples=%u ch_sys=%d fmt_in_ch=%u fmt_out_ch=%u "
                 "bpf=%u flen=%u",
                 p_block->i_buffer, p_block->i_nb_samples, sys->channels,
                 p_filter->fmt_in.audio.i_channels, p_filter->fmt_out.audio.i_channels,
                 p_filter->fmt_in.audio.i_bytes_per_frame,
                 p_filter->fmt_in.audio.i_frame_length);
        slotify_log(buf);
        sys->logged_first_process = 1;
    }

    sdp_sync_global_params(sys->proc);

    const int ch = sys->channels;
    if (ch <= 0)
        return p_block;

    if (sys->is_float) {
        size_t len = p_block->i_buffer / sizeof(float);
        size_t frames = len / (size_t)ch;
        if (len == 0 || (len % (size_t)ch) != 0) {
            snprintf(buf, sizeof(buf), "SKIP f32 buf=%zu len=%zu ch=%d", p_block->i_buffer, len, ch);
            slotify_log(buf);
            return p_block;
        }
        float *samples = (float *)(void *)p_block->p_buffer;
        int rc = sdp_process_f32(sys->proc, samples, len);
        if (frames == 0 || rc != 0) {
            snprintf(buf, sizeof(buf), "PROC f32 samples=%zu frames=%zu ch=%d rc=%d", len, frames, ch, rc);
            slotify_log(buf);
        }
    } else {
        size_t len = p_block->i_buffer / sizeof(int16_t);
        size_t frames = len / (size_t)ch;
        if (len == 0 || (len % (size_t)ch) != 0) {
            snprintf(buf, sizeof(buf), "SKIP s16 buf=%zu len=%zu ch=%d", p_block->i_buffer, len, ch);
            slotify_log(buf);
            return p_block;
        }
        int16_t *samples = (int16_t *)(void *)p_block->p_buffer;
        int rc = sdp_process_i16(sys->proc, samples, len);
        if (rc != 0) {
            snprintf(buf, sizeof(buf), "PROC s16 samples=%zu frames=%zu ch=%d rc=%d", len, frames, ch, rc);
            slotify_log(buf);
        }
    }
    return p_block;
}

static int Open(vlc_object_t *p_this)
{
    filter_t *p_filter = (filter_t *)p_this;
    es_format_t *in = &p_filter->fmt_in;
    char buf[320];

    slotify_log("FILTER_OPEN");
    /* aout CreateFilter fills fmt_in.audio + i_codec only — i_cat stays 0. */
    {
        const audio_sample_format_t *a = &in->audio;
        snprintf(buf, sizeof(buf),
                 "OPEN_IN cat=%d codec=0x%08x a.fmt=0x%08x rate=%u ch=%u "
                 "phys=0x%x bpf=%u flen=%u",
                 (int)in->i_cat, (unsigned)in->i_codec,
                 (unsigned)a->i_format, a->i_rate, a->i_channels,
                 (unsigned)a->i_physical_channels,
                 a->i_bytes_per_frame, a->i_frame_length);
        slotify_log(buf);
        msg_Err(p_filter, "slotify_dynamics %s", buf);
    }

    const vlc_fourcc_t codec = in->i_codec;
    const vlc_fourcc_t aformat = in->audio.i_format;
    int is_float = 0;
    if (codec == VLC_CODEC_FL32 || codec == VLC_CODEC_F32L || codec == VLC_CODEC_F32B ||
        aformat == VLC_CODEC_FL32 || aformat == VLC_CODEC_F32L || aformat == VLC_CODEC_F32B) {
        is_float = 1;
    } else if (codec == VLC_CODEC_S16N || codec == VLC_CODEC_S16L || codec == VLC_CODEC_S16B ||
               aformat == VLC_CODEC_S16N || aformat == VLC_CODEC_S16L || aformat == VLC_CODEC_S16B) {
        is_float = 0;
    } else {
        snprintf(buf, sizeof(buf), "FAIL unsupported codec=0x%08x a.fmt=0x%08x",
                 (unsigned)codec, (unsigned)aformat);
        slotify_log(buf);
        msg_Err(p_filter, "slotify_dynamics: %s", buf);
        return VLC_EGENERIC;
    }

    unsigned channels = in->audio.i_channels;
    unsigned rate = in->audio.i_rate;
    /* Mono/stereo only. Multichannel: host downmixes or the DSP is skipped
     * (VLC “cannot add user audio filter”) — we never remap channels. */
    if (channels < 1 || channels > 2 || rate < 8000) {
        snprintf(buf, sizeof(buf), "FAIL ch=%u rate=%u (need mono/stereo; downmix or bypass)", channels, rate);
        slotify_log(buf);
        msg_Err(p_filter, "slotify_dynamics: %s", buf);
        return VLC_EGENERIC;
    }

    filter_sys_t *sys = calloc(1, sizeof(*sys));
    if (!sys)
        return VLC_ENOMEM;
    sys->channels = (int)channels;
    sys->is_float = is_float;
    sys->logged_first_process = 0;

    SdpParams initial;
    sdp_params_from_correction_plan(0.0f, 0, 0.0f, &initial);
    sys->proc = sdp_create((float)rate, (int)channels, &initial);
    if (!sys->proc) {
        slotify_log("FAIL sdp_create");
        msg_Err(p_filter, "slotify_dynamics: sdp_create failed");
        free(sys);
        return VLC_ENOMEM;
    }
    sdp_sync_global_params(sys->proc);

    /* In-place filter: fmt_out == fmt_in (required). */
    es_format_Copy(&p_filter->fmt_out, &p_filter->fmt_in);
    p_filter->b_allow_fmt_out_change = false;
    aout_FormatPrepare(&p_filter->fmt_in.audio);
    aout_FormatPrepare(&p_filter->fmt_out.audio);

    p_filter->p_sys = sys;
    p_filter->pf_audio_filter = AudioFilter;
    p_filter->pf_flush = NULL;

    {
        const audio_sample_format_t *fi = &p_filter->fmt_in.audio;
        const audio_sample_format_t *fo = &p_filter->fmt_out.audio;
        snprintf(buf, sizeof(buf),
                 "FORMAT_NEGOTIATED %s %uHz %uch | in.fmt=0x%08x in.ch=%u in.phys=0x%x "
                 "in.bpf=%u in.flen=%u | out.fmt=0x%08x out.ch=%u out.phys=0x%x "
                 "out.bpf=%u out.flen=%u | rust_ch=%d is_float=%d",
                 is_float ? "f32" : "s16", rate, channels,
                 (unsigned)fi->i_format, fi->i_channels, (unsigned)fi->i_physical_channels,
                 fi->i_bytes_per_frame, fi->i_frame_length,
                 (unsigned)fo->i_format, fo->i_channels, (unsigned)fo->i_physical_channels,
                 fo->i_bytes_per_frame, fo->i_frame_length,
                 (int)channels, is_float);
        slotify_log(buf);
        msg_Err(p_filter, "slotify_dynamics: %s", buf);
    }
    return VLC_SUCCESS;
}

static void Close(vlc_object_t *p_this)
{
    filter_t *p_filter = (filter_t *)p_this;
    filter_sys_t *sys = p_filter->p_sys;
    if (!sys)
        return;
    slotify_log("FILTER_CLOSE");
    sdp_destroy(sys->proc);
    free(sys);
    p_filter->p_sys = NULL;
}

vlc_module_begin()
    set_shortname("slotify dynamics")
    set_description("Slotify makeup/compressor/limiter with combined GR metering")
    set_capability("audio filter", 0)
    set_callbacks(Open, Close)
    add_shortcut("slotify_dynamics")
    /* Inside vlc_entry after registration macros — proves bank insert. */
    slotify_log("MODULE_REGISTERED");
vlc_module_end()
