package com.slotify.app.playback

import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import com.slotify.app.loudness.DynamicBalancingAndroidRust
import com.sun.jna.Pointer
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Media3 [AudioProcessor] that feeds decoded PCM into the existing Rust DSP
 * (`libslotify_dynamic_processor.so` / `sdp_process_*`).
 *
 * **Host-only** — no DSP math in Kotlin. Mono/stereo PCM16 or float only;
 * other formats throw [AudioProcessor.UnhandledAudioFormatException] so the
 * sink can fall back without our processor. ch>2 is never configured.
 *
 * Media3 contract: [queueInput] consumes input and stages output;
 * [getOutput] returns the staged buffer (EMPTY_BUFFER when none).
 *
 * Params: process-wide CorrectionPlan via
 * [DynamicBalancingAndroidRust.setGlobalFromPlan] + per-block
 * `sdp_sync_global_params` (try_lock) inside process helpers.
 */
class SlotifyAudioProcessor : AudioProcessor {

    private var handle: Pointer? = null
    private var encoding: Int = C.ENCODING_PCM_16BIT
    private var active: Boolean = false
    private var outBuf: ByteBuffer = AudioProcessor.EMPTY_BUFFER

    /** Combined GR (dB) from this instance; 0 when idle. */
    fun gainReductionDb(): Float = DynamicBalancingAndroidRust.gainReductionDb(handle)

    override fun configure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (!DynamicBalancingAndroidRust.ensureLoaded()) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        val ch = inputAudioFormat.channelCount
        if (ch < 1 || ch > 2) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        val enc = inputAudioFormat.encoding
        if (enc != C.ENCODING_PCM_16BIT && enc != C.ENCODING_PCM_FLOAT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        val rate = inputAudioFormat.sampleRate
        if (rate <= 0) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        releaseHandle()
        val h = DynamicBalancingAndroidRust.create(rate.toFloat(), ch)
            ?: throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        handle = h
        encoding = enc
        active = true
        outBuf = AudioProcessor.EMPTY_BUFFER
        Log.i(TAG, "configured rate=$rate ch=$ch enc=$enc")
        return inputAudioFormat
    }

    override fun isActive(): Boolean = active && handle != null

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!isActive() || !inputBuffer.hasRemaining()) {
            outBuf = AudioProcessor.EMPTY_BUFFER
            return
        }
        val h = handle ?: run {
            outBuf = AudioProcessor.EMPTY_BUFFER
            return
        }
        val bytes = inputBuffer.remaining()
        when (encoding) {
            C.ENCODING_PCM_16BIT -> {
                val nShorts = bytes / 2
                if (nShorts <= 0) {
                    inputBuffer.position(inputBuffer.limit())
                    outBuf = AudioProcessor.EMPTY_BUFFER
                    return
                }
                val shorts = ShortArray(nShorts)
                val dup = inputBuffer.duplicate()
                dup.order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until nShorts) shorts[i] = dup.getShort()
                DynamicBalancingAndroidRust.processI16(h, shorts, nShorts.toLong())
                inputBuffer.position(inputBuffer.limit())
                outBuf = packShorts(shorts, nShorts, nShorts * 2)
            }
            C.ENCODING_PCM_FLOAT -> {
                val nFloats = bytes / 4
                if (nFloats <= 0) {
                    inputBuffer.position(inputBuffer.limit())
                    outBuf = AudioProcessor.EMPTY_BUFFER
                    return
                }
                val floats = FloatArray(nFloats)
                val dup = inputBuffer.duplicate()
                dup.order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until nFloats) floats[i] = dup.getFloat()
                DynamicBalancingAndroidRust.processF32(h, floats, nFloats.toLong())
                inputBuffer.position(inputBuffer.limit())
                outBuf = packFloats(floats, nFloats, nFloats * 4)
            }
            else -> {
                inputBuffer.position(inputBuffer.limit())
                outBuf = AudioProcessor.EMPTY_BUFFER
            }
        }
    }

    override fun queueEndOfStream() {
        // Nothing buffered beyond last queueInput.
    }

    override fun getOutput(): ByteBuffer = outBuf

    override fun isEnded(): Boolean = false

    override fun flush() {
        outBuf = AudioProcessor.EMPTY_BUFFER
        handle?.let { DynamicBalancingAndroidRust.reset(it) }
    }

    override fun reset() {
        releaseHandle()
        active = false
        outBuf = AudioProcessor.EMPTY_BUFFER
    }

    private fun packShorts(shorts: ShortArray, n: Int, byteCount: Int): ByteBuffer {
        if (outBuf === AudioProcessor.EMPTY_BUFFER || outBuf.capacity() < byteCount) {
            outBuf = ByteBuffer.allocateDirect(byteCount)
        }
        outBuf.clear()
        outBuf.order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until n) outBuf.putShort(shorts[i])
        outBuf.flip()
        return outBuf
    }

    private fun packFloats(floats: FloatArray, n: Int, byteCount: Int): ByteBuffer {
        if (outBuf === AudioProcessor.EMPTY_BUFFER || outBuf.capacity() < byteCount) {
            outBuf = ByteBuffer.allocateDirect(byteCount)
        }
        outBuf.clear()
        outBuf.order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until n) outBuf.putFloat(floats[i])
        outBuf.flip()
        return outBuf
    }

    private fun releaseHandle() {
        handle?.let { DynamicBalancingAndroidRust.destroy(it) }
        handle = null
    }

    companion object {
        private const val TAG = "SlotifyDyn"
    }
}
