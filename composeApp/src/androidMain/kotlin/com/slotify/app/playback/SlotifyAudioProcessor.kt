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

    private var inCalls: Long = 0L
    private var inBytes: Long = 0L
    private var outBytes: Long = 0L
    private var emptyOutCalls: Long = 0L
    private var lastRem: Int = 0
    private var lastRc: Int = 0
    private var lastFlowLogMs: Long = 0L

    private fun resetCounters() {
        inCalls = 0L
        inBytes = 0L
        outBytes = 0L
        emptyOutCalls = 0L
        lastRem = 0
        lastRc = 0
        lastFlowLogMs = System.currentTimeMillis()
    }

    /** Combined GR (dB) from this instance; 0 when idle. */
    fun gainReductionDb(): Float = DynamicBalancingAndroidRust.gainReductionDb(handle)

    override fun configure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (!DynamicBalancingAndroidRust.ensureLoaded()) {
            Log.w(TAG, "configure REJECT rust lib unavailable fmt=$inputAudioFormat")
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        val ch = inputAudioFormat.channelCount
        if (ch < 1 || ch > 2) {
            Log.w(TAG, "configure REJECT ch=$ch > 2")
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        val enc = inputAudioFormat.encoding
        if (enc != C.ENCODING_PCM_16BIT && enc != C.ENCODING_PCM_FLOAT) {
            Log.w(TAG, "configure REJECT unsupported enc=$enc")
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        val rate = inputAudioFormat.sampleRate
        if (rate <= 0) {
            Log.w(TAG, "configure REJECT rate=$rate")
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        releaseHandle()
        val h = DynamicBalancingAndroidRust.create(rate.toFloat(), ch)
            ?: throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        handle = h
        encoding = enc
        active = true
        outBuf = AudioProcessor.EMPTY_BUFFER
        resetCounters()
        Log.i(TAG, "configured rate=$rate ch=$ch enc=$enc active=$active")
        return inputAudioFormat
    }

    override fun isActive(): Boolean = active && handle != null

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!isActive() || !inputBuffer.hasRemaining()) {
            if (!isActive()) {
                Log.w(TAG, "queueInput INACTIVE rem=${inputBuffer.remaining()}")
            }
            outBuf = AudioProcessor.EMPTY_BUFFER
            return
        }
        val h = handle ?: run {
            Log.w(TAG, "queueInput NULL_HANDLE rem=${inputBuffer.remaining()}")
            outBuf = AudioProcessor.EMPTY_BUFFER
            return
        }
        val bytes = inputBuffer.remaining()
        inCalls++
        inBytes += bytes
        lastRem = bytes
        var rc = 0
        when (encoding) {
            C.ENCODING_PCM_16BIT -> {
                val nShorts = bytes / 2
                if (nShorts <= 0) {
                    Log.w(TAG, "queueInput TINY_PCM16 bytes=$bytes")
                    inputBuffer.position(inputBuffer.limit())
                    emptyOutCalls++
                    outBuf = AudioProcessor.EMPTY_BUFFER
                    return
                }
                val shorts = ShortArray(nShorts)
                val dup = inputBuffer.duplicate()
                dup.order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until nShorts) shorts[i] = dup.getShort()
                rc = DynamicBalancingAndroidRust.processI16(h, shorts, nShorts.toLong())
                inputBuffer.position(inputBuffer.limit())
                outBuf = packShorts(shorts, nShorts, nShorts * 2)
            }
            C.ENCODING_PCM_FLOAT -> {
                val nFloats = bytes / 4
                if (nFloats <= 0) {
                    Log.w(TAG, "queueInput TINY_F32 bytes=$bytes")
                    inputBuffer.position(inputBuffer.limit())
                    emptyOutCalls++
                    outBuf = AudioProcessor.EMPTY_BUFFER
                    return
                }
                val floats = FloatArray(nFloats)
                val dup = inputBuffer.duplicate()
                dup.order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until nFloats) floats[i] = dup.getFloat()
                rc = DynamicBalancingAndroidRust.processF32(h, floats, nFloats.toLong())
                inputBuffer.position(inputBuffer.limit())
                outBuf = packFloats(floats, nFloats, nFloats * 4)
            }
            else -> {
                Log.w(TAG, "queueInput UNHANDLED_ENC enc=$encoding bytes=$bytes")
                inputBuffer.position(inputBuffer.limit())
                emptyOutCalls++
                outBuf = AudioProcessor.EMPTY_BUFFER
                return
            }
        }
        lastRc = rc
        val outRem = outBuf.remaining()
        outBytes += outRem
        if (rc != 0) {
            Log.w(TAG, "queueInput RC=$rc bytes=$bytes enc=$encoding outRem=$outRem")
        }
        if (inCalls <= 3L) {
            Log.i(TAG, "queueInput#$inCalls rem=$bytes outRem=$outRem rc=$rc enc=$encoding")
        } else {
            val now = System.currentTimeMillis()
            if (now - lastFlowLogMs >= 2_000L) {
                lastFlowLogMs = now
                Log.i(
                    TAG,
                    "FLOW inCalls=$inCalls inBytes=$inBytes outBytes=$outBytes " +
                        "empty=$emptyOutCalls lastRem=$lastRem lastRc=$lastRc",
                )
            }
        }
    }

    override fun queueEndOfStream() {
        Log.i(TAG, "EOS_SEEN inCalls=$inCalls inBytes=$inBytes outBytes=$outBytes lastRc=$lastRc")
    }

    override fun getOutput(): ByteBuffer = outBuf

    override fun isEnded(): Boolean = false

    override fun flush() {
        Log.i(TAG, "FLUSH inCalls=$inCalls inBytes=$inBytes outBytes=$outBytes lastRc=$lastRc")
        outBuf = AudioProcessor.EMPTY_BUFFER
        resetCounters()
        handle?.let { DynamicBalancingAndroidRust.reset(it) }
    }

    override fun reset() {
        Log.i(TAG, "RESET inCalls=$inCalls inBytes=$inBytes outBytes=$outBytes active=$active")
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
