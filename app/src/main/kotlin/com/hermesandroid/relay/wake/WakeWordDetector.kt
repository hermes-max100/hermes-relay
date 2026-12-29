package com.hermesandroid.relay.wake

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig

data class WakePhraseMatch(
    val phrase: String,
    val keywordTag: String,
    val targetPersona: String?,
)

interface WakeWordDetector : AutoCloseable {
    /**
     * Accept a 16 kHz mono PCM16 frame. Returns true when sherpa emits a
     * completed match for an enabled phrase.
     */
    fun accept(samples: ShortArray, count: Int): Boolean

    /**
     * Accept a 16 kHz mono PCM16 frame and return the matched wake phrase
     * metadata, or null when no enabled wake phrase completed on this frame.
     */
    fun acceptWithMatch(samples: ShortArray, count: Int): WakePhraseMatch? =
        if (accept(samples, count)) {
            WakePhraseMatch(
                phrase = DEFAULT_WAKE_PHRASE,
                keywordTag = WakePhrase.HEY_HERMES.keywordTag,
                targetPersona = null,
            )
        } else {
            null
        }
}

fun interface WakeWordDetectorFactory {
    fun create(
        files: WakeWordModelFiles,
        sensitivity: Float,
        confirmationFrames: Int,
    ): WakeWordDetector
}

object WakeWordTuning {
    /** sherpa threshold is 0..1 and higher is harder to trigger. */
    fun threshold(sensitivity: Float): Float = sensitivity.coerceIn(0.2f, 0.9f)

    /**
     * sherpa confirms a decoded keyword after this many trailing blank frames.
     * This is the native KWS confirmation control; a completed keyword result
     * must not be counted again in application code.
     */
    fun trailingBlanks(confirmationFrames: Int): Int = confirmationFrames.coerceIn(1, 5)

    fun matchWakePhrase(
        keyword: String,
        enabledPhrases: Set<String> = DEFAULT_ENABLED_WAKE_PHRASES,
    ): WakePhraseMatch? {
        val candidate = WakePhrase.fromPhraseOrTag(keyword) ?: return null
        val isEnabled = enabledPhrases.any { configured ->
            configured.equals(candidate.displayPhrase, ignoreCase = true) ||
                configured.equals(candidate.keywordTag, ignoreCase = true)
        }
        if (!isEnabled) return null
        return WakePhraseMatch(
            phrase = candidate.displayPhrase,
            keywordTag = candidate.keywordTag,
            targetPersona = candidate.targetPersona,
        )
    }

    fun matchesConfiguredPhrase(
        keyword: String,
        enabledPhrases: Set<String> = DEFAULT_ENABLED_WAKE_PHRASES,
    ): Boolean = matchWakePhrase(keyword, enabledPhrases) != null
}

class SherpaWakeWordDetector(
    files: WakeWordModelFiles,
    sensitivity: Float,
    confirmationFrames: Int,
    private val enabledPhrases: Set<String> = DEFAULT_ENABLED_WAKE_PHRASES,
) : WakeWordDetector {
    private val spotter = KeywordSpotter(
        config = KeywordSpotterConfig(
            featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = files.encoder.absolutePath,
                    decoder = files.decoder.absolutePath,
                    joiner = files.joiner.absolutePath,
                ),
                tokens = files.tokens.absolutePath,
                numThreads = 2,
                provider = "cpu",
                modelType = "zipformer2",
            ),
            keywordsFile = files.keywords.absolutePath,
            keywordsScore = 1.5f,
            keywordsThreshold = WakeWordTuning.threshold(sensitivity),
            numTrailingBlanks = WakeWordTuning.trailingBlanks(confirmationFrames),
        ),
    )
    private val stream: OnlineStream = spotter.createStream()
    private var normalizedSamples = FloatArray(0)
    private var closed = false
    @Volatile
    var lastMatch: WakePhraseMatch? = null
        private set

    override fun accept(samples: ShortArray, count: Int): Boolean =
        acceptWithMatch(samples, count) != null

    override fun acceptWithMatch(samples: ShortArray, count: Int): WakePhraseMatch? {
        if (closed || count <= 0) return null
        if (normalizedSamples.size != count) normalizedSamples = FloatArray(count)
        for (index in 0 until count) {
            normalizedSamples[index] = samples[index] / 32768.0f
        }
        stream.acceptWaveform(normalizedSamples, sampleRate = 16_000)
        var matched: WakePhraseMatch? = null
        while (spotter.isReady(stream)) {
            spotter.decode(stream)
            val keyword = spotter.getResult(stream).keyword
            if (keyword.isNotBlank()) {
                matched = WakeWordTuning.matchWakePhrase(keyword, enabledPhrases)
                // sherpa's KWS contract requires reset immediately after any
                // completed keyword result. Without it the completed result
                // remains attached to the stream and later frames are stale.
                spotter.reset(stream)
                if (matched != null) {
                    lastMatch = matched
                    break
                }
            }
        }
        return matched
    }

    override fun close() {
        if (closed) return
        closed = true
        stream.release()
        spotter.release()
    }
}
