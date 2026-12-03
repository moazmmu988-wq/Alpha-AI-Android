package com.alphaai.assistant

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.ByteArrayOutputStream
import kotlin.math.abs

/**
 * The raw microphone: one PCM stream, no transcription on the device.
 *
 * The recognizer used to hand the app text, which meant the audio was already
 * gone by the time the app saw anything - so nothing could be amplified,
 * filtered or trimmed, and the words before the wake phrase were lost. This
 * captures the microphone itself at 16 kHz mono, and every technique that
 * needs real audio happens here:
 *
 *  - a rolling pre-roll, so speech before the trigger is not clipped;
 *  - a per-room noise floor, refreshed continuously;
 *  - automatic gain, so a quiet speaker is still heard;
 *  - a band-pass to the speech range, cutting rumble and hiss;
 *  - end of speech measured per utterance, not on a fixed timer.
 *
 * The stream goes to Gemini as audio. Nothing here turns it into text.
 */
object RawAudio {

    const val SAMPLE_RATE = 16_000
    private const val PRE_ROLL_MS = 1_500
    private const val MIN_UTTERANCE_MS = 450
    private const val MAX_UTTERANCE_MS = 30_000
    /**
     * He asked for ten seconds of silence before a turn counts as finished.
     * It is a deliberate delay: the reply arrives ten seconds after he stops
     * talking, and it is worth it because a pause mid-thought no longer cuts
     * him off.
     */
    private const val END_SILENCE_MS = 10_000

    @Volatile
    private var running = false

    private var thread: Thread? = null
    private var record: AudioRecord? = null

    /** Live level, 0..1, for the pulse and the mic status line. */
    @Volatile
    var level: Float = 0f
        private set

    /** The room's quiet level, learned as it runs. */
    @Volatile
    var noiseFloor: Float = 0.02f
        private set

    fun isRunning(): Boolean = running

    /**
     * While the assistant speaks the session stays open and the samples are
     * simply dropped. Opening and closing AudioRecord for every sentence is
     * what drained resources and crashed, so there is exactly one session for
     * the lifetime of the listener.
     */
    @Volatile
    private var muted = false

    fun mute(on: Boolean) {
        muted = on
        if (on) level = 0f
    }

    fun isMuted(): Boolean = muted

    @SuppressLint("MissingPermission")
    fun start(
        context: Context,
        onUtterance: (ByteArray) -> Unit,
        onError: (String) -> Unit
    ) {
        if (running) return
        running = true
        thread = Thread({
            var rec: AudioRecord? = null
            try {
                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(SAMPLE_RATE)
                rec = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
                record = rec
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    onError("المايك مش متاح دلوقتي")
                    return@Thread
                }
                rec.startRecording()
                loop(rec, onUtterance, onError)
            } catch (t: Throwable) {
                AppLog.add("raw", "capture failed: ${t.javaClass.simpleName}")
                onError("مش قادر أفتح المايك")
            } finally {
                runCatching { rec?.stop() }
                runCatching { rec?.release() }
                record = null
                running = false
            }
        }, "alpha-raw-audio").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        runCatching { record?.stop() }
        runCatching { thread?.join(400) }
        thread = null
        level = 0f
    }

    // ---------- the loop ----------

    private fun loop(rec: AudioRecord, onUtterance: (ByteArray) -> Unit, onError: (String) -> Unit) {
        val preRoll = ShortArray(SAMPLE_RATE * PRE_ROLL_MS / 1000)
        var prePos = 0
        var preFilled = false

        val utterance = ArrayList<Short>(SAMPLE_RATE * 4)
        var speaking = false
        var silentMs = 0
        var speechMs = 0

        // filter state
        var hpPrevIn = 0f
        var hpPrevOut = 0f
        var lpPrev = 0f

        val chunk = ShortArray(640) // 40 ms
        while (running) {
            val read = rec.read(chunk, 0, chunk.size)
            if (read <= 0) {
                if (read < 0) onError("المايك فصل")
                continue
            }
            if (muted) {
                // The session keeps running; nothing is kept while it talks.
                speaking = false
                utterance.clear()
                silentMs = 0
                level = 0f
                continue
            }
            for (i in 0 until read) {
                // high-pass at ~90 Hz, then low-pass at ~7 kHz: the speech band
                val x = chunk[i].toFloat()
                val hp = 0.985f * (hpPrevOut + x - hpPrevIn)
                hpPrevIn = x
                hpPrevOut = hp
                val lp = lpPrev + 0.35f * (hp - lpPrev)
                lpPrev = lp

                // gain: bring the running peak to a comfortable target
                val gained = lp * gainFactor
                val clipped = gained.coerceIn(-32000f, 32000f)
                val sample = clipped.toInt().toShort()

                val amp = abs(sample.toFloat()) / 32768f
                level = if (amp > level) amp else level * 0.85f
                trackPeak(amp)

                // noise floor: fast down, slow up, so a room is learned quickly
                if (amp < noiseFloor) noiseFloor = noiseFloor * 0.995f + amp * 0.005f
                else noiseFloor = noiseFloor * 0.9995f + amp * 0.0005f

                val speech = amp > (noiseFloor * 2.6f).coerceAtLeast(0.012f)

                if (!speaking) {
                    preRoll[prePos] = sample
                    prePos = (prePos + 1) % preRoll.size
                    if (prePos == 0) preFilled = true
                    if (speech) {
                        speaking = true
                        silentMs = 0
                        speechMs = 0
                        utterance.clear()
                        // pre-roll first: the words before the trigger are kept
                        val count = if (preFilled) preRoll.size else prePos
                        val startIdx = if (preFilled) prePos else 0
                        for (k in 0 until count) {
                            utterance.add(preRoll[(startIdx + k) % preRoll.size])
                        }
                        utterance.add(sample)
                    }
                } else {
                    utterance.add(sample)
                    if (speech) {
                        silentMs = 0
                        speechMs += 1000 / SAMPLE_RATE * 0 + 1
                    } else {
                        silentMs += 1000 / SAMPLE_RATE + 1
                    }
                    val speechLengthMs = utterance.size * 1000 / SAMPLE_RATE
                    val endSilence = if (speechLengthMs < 1_200) END_SILENCE_MS - 200 else END_SILENCE_MS
                    val done = silentMs >= endSilence || speechLengthMs >= MAX_UTTERANCE_MS
                    if (done) {
                        speaking = false
                        prePos = 0
                        preFilled = false
                        val totalMs = utterance.size * 1000 / SAMPLE_RATE
                        if (totalMs >= MIN_UTTERANCE_MS) {
                            val samples = ShortArray(utterance.size)
                            for (k in utterance.indices) samples[k] = utterance[k]
                            onUtterance(wav(samples))
                        }
                        utterance.clear()
                        silentMs = 0
                        speechMs = 0
                    }
                }
            }
        }
    }

    // ---------- automatic gain ----------

    @Volatile
    private var peak = 0.05f

    private val gainFactor: Float
        get() {
            val target = 0.35f
            val g = if (peak > 0.001f) target / peak else 4f
            return g.coerceIn(1f, 6f)
        }

    private fun trackPeak(amp: Float) {
        peak = if (amp > peak) amp else peak * 0.999f
        if (peak < 0.01f) peak = 0.01f
    }

    // ---------- wav ----------

    /** A plain 16-bit PCM WAV container. No conversion of the audio itself. */
    fun wav(samples: ShortArray): ByteArray {
        val dataSize = samples.size * 2
        val out = ByteArrayOutputStream(44 + dataSize)
        fun le32(v: Int) {
            out.write(v and 0xFF); out.write((v shr 8) and 0xFF)
            out.write((v shr 16) and 0xFF); out.write((v shr 24) and 0xFF)
        }
        fun le16(v: Int) {
            out.write(v and 0xFF); out.write((v shr 8) and 0xFF)
        }
        out.write("RIFF".toByteArray()); le32(36 + dataSize); out.write("WAVE".toByteArray())
        out.write("fmt ".toByteArray()); le32(16); le16(1); le16(1)
        le32(SAMPLE_RATE); le32(SAMPLE_RATE * 2); le16(2); le16(16)
        out.write("data".toByteArray()); le32(dataSize)
        for (s in samples) { le16(s.toInt() and 0xFF); le16((s.toInt() shr 8) and 0xFF) }
        return out.toByteArray()
    }
}
