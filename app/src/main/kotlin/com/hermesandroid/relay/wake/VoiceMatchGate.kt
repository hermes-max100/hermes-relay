package com.hermesandroid.relay.wake

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Result of an on-device speaker voice-match verification.
 *
 * All verification occurs strictly on-device against compact local embeddings.
 * Raw audio is never transmitted off the device prior to wake verification.
 */
sealed class VoiceMatchResult {
    data class Matched(
        val confidence: Float,
        val speakerId: String,
        val verifiedAtMs: Long = System.currentTimeMillis(),
        val fromUntrustedAudio: Boolean = false,
    ) : VoiceMatchResult()

    data class Rejected(
        val confidence: Float,
        val reason: String,
    ) : VoiceMatchResult()

    data object NotEnrolled : VoiceMatchResult()
}

/**
 * Compact, non-reversible local acoustic feature embedding extracted from
 * 16 kHz mono PCM16 audio frames. Never retains raw waveform audio.
 */
data class SpeakerVoiceprint(
    val speakerId: String,
    val embedding: FloatArray,
    val sampleCount: Int,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SpeakerVoiceprint) return false
        return speakerId == other.speakerId &&
            sampleCount == other.sampleCount &&
            embedding.contentEquals(other.embedding)
    }

    override fun hashCode(): Int {
        var result = speakerId.hashCode()
        result = 31 * result + embedding.contentHashCode()
        result = 31 * result + sampleCount
        return result
    }
}

/**
 * Fixed-capacity in-RAM ring buffer for local pre-wake audio.
 *
 * Audio stays strictly in volatile process memory so the on-device voice-match
 * gate can inspect the exact utterance that triggered the local keyword
 * spotter. Cleared immediately on mute, stop, or teardown; never uploaded.
 */
class LocalAudioRingBuffer(
    private val capacitySamples: Int = DEFAULT_CAPACITY_SAMPLES,
) {
    private val buffer = ShortArray(capacitySamples.coerceAtLeast(160))
    private var writePos = 0
    private var filled = 0
    private val lock = Any()

    fun append(samples: ShortArray, count: Int) {
        if (count <= 0) return
        val clamped = count.coerceAtMost(samples.size)
        synchronized(lock) {
            for (index in 0 until clamped) {
                buffer[writePos] = samples[index]
                writePos = (writePos + 1) % buffer.size
                if (filled < buffer.size) filled++
            }
        }
    }

    fun snapshot(): ShortArray = synchronized(lock) {
        if (filled == 0) return ShortArray(0)
        val out = ShortArray(filled)
        val start = if (filled < buffer.size) 0 else writePos
        val firstChunk = (buffer.size - start).coerceAtMost(filled)
        System.arraycopy(buffer, start, out, 0, firstChunk)
        val remaining = filled - firstChunk
        if (remaining > 0) {
            System.arraycopy(buffer, 0, out, firstChunk, remaining)
        }
        out
    }

    fun clear() = synchronized(lock) {
        buffer.fill(0)
        writePos = 0
        filled = 0
    }

    companion object {
        /** 1.5 seconds of 16 kHz mono PCM16. */
        const val DEFAULT_CAPACITY_SAMPLES = 24_000
    }
}

/**
 * On-device speaker verification gate that prevents television audio, other
 * people, recordings, or playback audio from waking the assistant, redirecting
 * an active session, or issuing spoken-yes approvals.
 *
 * Supports both direct local PCM feature extraction (log-band Goertzel spectral
 * profile + zero-crossing rate + fundamental pitch estimate) and precomputed
 * normalized embeddings from an on-device neural speaker encoder.
 */
class OnDeviceVoiceMatchGate(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private val enrolledTemplates = ArrayList<SpeakerVoiceprint>()

    fun isEnrolled(): Boolean = synchronized(lock) { enrolledTemplates.isNotEmpty() }

    fun clearEnrollment() = synchronized(lock) {
        enrolledTemplates.clear()
    }

    fun enrollOwnerEmbedding(
        embedding: FloatArray,
        speakerId: String = DEFAULT_OWNER_SPEAKER_ID,
    ): Boolean {
        val normalized = normalizeVector(embedding) ?: return false
        synchronized(lock) {
            enrolledTemplates.add(
                SpeakerVoiceprint(
                    speakerId = speakerId,
                    embedding = normalized,
                    sampleCount = normalized.size,
                )
            )
        }
        return true
    }

    fun enrollOwnerPcm(
        samples: ShortArray,
        count: Int = samples.size,
        speakerId: String = DEFAULT_OWNER_SPEAKER_ID,
    ): Boolean {
        val embedding = extractAcousticEmbedding(samples, count) ?: return false
        return enrollOwnerEmbedding(embedding, speakerId)
    }

    /**
     * Verify a local PCM window against enrolled owner voiceprints.
     *
     * Rejects immediately when local playback/media audio is active or when
     * energy is below the speech floor, so television/speaker output cannot
     * spoof wake or spoken-yes confirmation.
     */
    fun verifyPcm(
        samples: ShortArray,
        count: Int = samples.size,
        threshold: Float = DEFAULT_VOICE_MATCH_THRESHOLD,
        fromPlaybackOrScreen: Boolean = false,
    ): VoiceMatchResult {
        if (fromPlaybackOrScreen) {
            return VoiceMatchResult.Rejected(
                confidence = 0f,
                reason = "playback_or_screen_audio_rejected",
            )
        }
        val templates = synchronized(lock) { enrolledTemplates.toList() }
        if (templates.isEmpty()) return VoiceMatchResult.NotEnrolled

        val candidate = extractAcousticEmbedding(samples, count)
            ?: return VoiceMatchResult.Rejected(
                confidence = 0f,
                reason = "insufficient_speech_energy",
            )
        return verifyEmbeddingInternal(candidate, templates, threshold, fromPlaybackOrScreen = false)
    }

    fun verifyEmbedding(
        candidate: FloatArray,
        threshold: Float = DEFAULT_VOICE_MATCH_THRESHOLD,
        fromPlaybackOrScreen: Boolean = false,
    ): VoiceMatchResult {
        if (fromPlaybackOrScreen) {
            return VoiceMatchResult.Rejected(
                confidence = 0f,
                reason = "playback_or_screen_audio_rejected",
            )
        }
        val templates = synchronized(lock) { enrolledTemplates.toList() }
        if (templates.isEmpty()) return VoiceMatchResult.NotEnrolled
        val normalized = normalizeVector(candidate)
            ?: return VoiceMatchResult.Rejected(
                confidence = 0f,
                reason = "invalid_voice_embedding",
            )
        return verifyEmbeddingInternal(normalized, templates, threshold, fromPlaybackOrScreen = false)
    }

    private fun verifyEmbeddingInternal(
        normalizedCandidate: FloatArray,
        templates: List<SpeakerVoiceprint>,
        threshold: Float,
        fromPlaybackOrScreen: Boolean,
    ): VoiceMatchResult {
        val effectiveThreshold = threshold.coerceIn(
            MIN_VOICE_MATCH_THRESHOLD,
            MAX_VOICE_MATCH_THRESHOLD,
        )
        var bestScore = -1f
        var bestSpeakerId = DEFAULT_OWNER_SPEAKER_ID
        for (template in templates) {
            if (template.embedding.size != normalizedCandidate.size) continue
            val similarity = cosineSimilarity(template.embedding, normalizedCandidate)
            if (similarity > bestScore) {
                bestScore = similarity
                bestSpeakerId = template.speakerId
            }
        }
        val clampedConfidence = bestScore.coerceIn(0f, 1f)
        return if (clampedConfidence >= effectiveThreshold && !fromPlaybackOrScreen) {
            VoiceMatchResult.Matched(
                confidence = clampedConfidence,
                speakerId = bestSpeakerId,
                verifiedAtMs = clockMs(),
                fromUntrustedAudio = false,
            )
        } else {
            VoiceMatchResult.Rejected(
                confidence = clampedConfidence,
                reason = "speaker_mismatch",
            )
        }
    }

    companion object {
        const val DEFAULT_OWNER_SPEAKER_ID = "owner"
        private const val SAMPLE_RATE = 16_000
        private const val MIN_RMS = 0.008f
        private val BAND_FREQUENCIES_HZ = floatArrayOf(
            120f, 200f, 320f, 500f, 750f, 1100f, 1600f, 2300f, 3200f, 4400f,
        )

        /**
         * Section 7 rule: spoken yes counts ONLY when on-device voice match
         * positively confirms the owner and audio is not from TV/playback/screen.
         * Unsure, rejected, or un-enrolled states fail closed to tap confirmation.
         */
        fun isOwnerVerifiedForSpokenApproval(
            result: VoiceMatchResult?,
            minConfidence: Float = DEFAULT_VOICE_MATCH_THRESHOLD,
        ): Boolean {
            val matched = result as? VoiceMatchResult.Matched ?: return false
            if (matched.fromUntrustedAudio) return false
            val floor = minConfidence.coerceIn(
                MIN_VOICE_MATCH_THRESHOLD,
                MAX_VOICE_MATCH_THRESHOLD,
            )
            return matched.confidence >= floor
        }

        /**
         * Extract a compact 12-dim normalized acoustic voiceprint vector from
         * 16 kHz mono PCM16 audio without leaving the device.
         */
        fun extractAcousticEmbedding(samples: ShortArray, count: Int): FloatArray? {
            val length = count.coerceAtMost(samples.size)
            if (length < 320) return null

            val window = FloatArray(length)
            var sumSq = 0.0
            var zeroCrossings = 0
            for (index in 0 until length) {
                val value = samples[index] / 32768.0f
                window[index] = value
                sumSq += (value * value).toDouble()
                if (index > 0 && ((window[index - 1] >= 0f) != (value >= 0f))) {
                    zeroCrossings++
                }
            }
            val rms = sqrt(sumSq / length).toFloat()
            if (rms < MIN_RMS) return null

            val features = FloatArray(BAND_FREQUENCIES_HZ.size + 2)
            for (bandIdx in BAND_FREQUENCIES_HZ.indices) {
                val freq = BAND_FREQUENCIES_HZ[bandIdx]
                val energy = goertzelPower(window, freq, SAMPLE_RATE)
                features[bandIdx] = ln(1.0 + energy * 1000.0).toFloat()
            }
            // Zero-crossing rate scaled into comparable range
            features[BAND_FREQUENCIES_HZ.size] = (zeroCrossings.toFloat() / length) * 10f
            // Fundamental pitch proxy via autocorrelation in 75–350 Hz vocal band
            features[BAND_FREQUENCIES_HZ.size + 1] = estimateNormalizedPitch(window, SAMPLE_RATE)

            return normalizeVector(features)
        }

        private fun goertzelPower(window: FloatArray, targetHz: Float, sampleRate: Int): Double {
            val n = window.size
            val k = (0.5 + (n.toDouble() * targetHz) / sampleRate).toInt().coerceAtLeast(1)
            val omega = (2.0 * PI * k) / n
            val coeff = 2.0 * cos(omega)
            var q0: Double
            var q1 = 0.0
            var q2 = 0.0
            for (index in 0 until n) {
                // Hann window reduces spectral leakage across adjacent bands
                val hann = 0.5 * (1.0 - cos((2.0 * PI * index) / (n - 1).coerceAtLeast(1)))
                q0 = coeff * q1 - q2 + window[index] * hann
                q2 = q1
                q1 = q0
            }
            val real = q1 - q2 * cos(omega)
            val imag = q2 * sin(omega)
            return (real * real + imag * imag) / (n.toDouble() * n.toDouble())
        }

        private fun estimateNormalizedPitch(window: FloatArray, sampleRate: Int): Float {
            val minLag = sampleRate / 350 // ~45 samples
            val maxLag = (sampleRate / 75).coerceAtMost(window.size / 2) // ~213 samples
            if (maxLag <= minLag) return 0f
            var bestLag = minLag
            var bestCorr = Double.NEGATIVE_INFINITY
            val limit = window.size - maxLag
            for (lag in minLag..maxLag) {
                var corr = 0.0
                var i = 0
                while (i < limit) {
                    corr += window[i].toDouble() * window[i + lag].toDouble()
                    i += 2
                }
                if (corr > bestCorr) {
                    bestCorr = corr
                    bestLag = lag
                }
            }
            val pitchHz = sampleRate.toFloat() / bestLag.toFloat()
            return (pitchHz / 100f).coerceIn(0.5f, 4.0f)
        }

        private fun normalizeVector(vector: FloatArray): FloatArray? {
            if (vector.isEmpty()) return null
            var sumSq = 0.0
            for (v in vector) {
                if (!v.isFinite()) return null
                sumSq += (v * v).toDouble()
            }
            val norm = sqrt(sumSq)
            if (norm <= 1e-6) return null
            return FloatArray(vector.size) { index -> (vector[index] / norm).toFloat() }
        }

        private fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
            var dot = 0.0
            for (index in a.indices) {
                dot += (a[index] * b[index]).toDouble()
            }
            return dot.toFloat()
        }
    }
}

/**
 * Process-wide registry connecting on-device speaker voice match between
 * wake-word listening, follow-up voice turns, and the unified hands safety gate.
 */
object DefaultVoiceMatchRegistry {
    val gate = OnDeviceVoiceMatchGate()

    private val _lastResult = MutableStateFlow<VoiceMatchResult>(VoiceMatchResult.NotEnrolled)
    val lastResult: StateFlow<VoiceMatchResult> = _lastResult.asStateFlow()

    fun recordResult(result: VoiceMatchResult) {
        _lastResult.value = result
    }

    internal fun resetForTest() {
        gate.clearEnrollment()
        _lastResult.value = VoiceMatchResult.NotEnrolled
    }
}
