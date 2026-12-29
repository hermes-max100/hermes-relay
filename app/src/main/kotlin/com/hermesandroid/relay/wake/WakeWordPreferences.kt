package com.hermesandroid.relay.wake

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.hermesandroid.relay.data.relayDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

const val DEFAULT_WAKE_PHRASE = "Hey Hermes"
const val JARVIS_WAKE_PHRASE = "Hey Jarvis"
const val ALFRED_WAKE_PHRASE = "Hey Alfred"
const val LEX_WAKE_PHRASE = "Hey Lex"
const val BRAINIAC_WAKE_PHRASE = "Hey Brainiac"

const val DEFAULT_FOLLOW_UP_WINDOW_SECONDS = 8
const val MIN_FOLLOW_UP_WINDOW_SECONDS = 0
const val MAX_FOLLOW_UP_WINDOW_SECONDS = 30

const val DEFAULT_VOICE_MATCH_THRESHOLD = 0.78f
const val MIN_VOICE_MATCH_THRESHOLD = 0.60f
const val MAX_VOICE_MATCH_THRESHOLD = 0.95f

/**
 * Supported on-device wake phrases.
 *
 * [HEY_HERMES] remains active by default for upstream compatibility alongside
 * the JARVIS product phrase and persona-addressed phrases.
 */
enum class WakePhrase(
    val displayPhrase: String,
    val keywordTag: String,
    val targetPersona: String?,
    val fallbackBpeTokens: String,
) {
    HEY_HERMES(
        displayPhrase = DEFAULT_WAKE_PHRASE,
        keywordTag = "HEY_HERMES",
        targetPersona = null,
        fallbackBpeTokens = "▁HE Y ▁HER ME S",
    ),
    HEY_JARVIS(
        displayPhrase = JARVIS_WAKE_PHRASE,
        keywordTag = "HEY_JARVIS",
        targetPersona = "alfred",
        fallbackBpeTokens = "▁HE Y ▁J A R V I S",
    ),
    HEY_ALFRED(
        displayPhrase = ALFRED_WAKE_PHRASE,
        keywordTag = "HEY_ALFRED",
        targetPersona = "alfred",
        fallbackBpeTokens = "▁HE Y ▁AL F R E D",
    ),
    HEY_LEX(
        displayPhrase = LEX_WAKE_PHRASE,
        keywordTag = "HEY_LEX",
        targetPersona = "lex",
        fallbackBpeTokens = "▁HE Y ▁LE X",
    ),
    HEY_BRAINIAC(
        displayPhrase = BRAINIAC_WAKE_PHRASE,
        keywordTag = "HEY_BRAINIAC",
        targetPersona = "brainiac",
        fallbackBpeTokens = "▁HE Y ▁B R A I N I A C",
    );

    companion object {
        fun normalize(raw: String): String =
            raw.replace('_', ' ')
                .trim()
                .replace(Regex("\\s+"), " ")

        fun fromPhraseOrTag(raw: String): WakePhrase? {
            val normalized = normalize(raw)
            if (normalized.isEmpty()) return null
            return entries.firstOrNull { entry ->
                entry.displayPhrase.equals(normalized, ignoreCase = true) ||
                    entry.keywordTag.equals(raw.trim(), ignoreCase = true)
            }
        }
    }
}

val SUPPORTED_WAKE_PHRASES: List<WakePhrase> = WakePhrase.entries

val DEFAULT_ENABLED_WAKE_PHRASES: Set<String> =
    WakePhrase.entries.mapTo(linkedSetOf()) { it.displayPhrase }

enum class WakeWordProfileRouteMode(val storageValue: String) {
    Active("active"),
    Specific("specific");

    companion object {
        fun fromStorage(value: String?): WakeWordProfileRouteMode =
            entries.firstOrNull { it.storageValue == value } ?: Active
    }
}

/**
 * Future-safe routing shape. Preserves the active profile, provider, and model
 * unless explicitly pinned to a specific profile.
 */
data class WakeWordProfileRouting(
    val mode: WakeWordProfileRouteMode = WakeWordProfileRouteMode.Active,
    val profileName: String? = null,
)

data class WakeWordPreferences(
    val enabled: Boolean = false,
    val assistantEnabled: Boolean = false,
    val phrase: String = DEFAULT_WAKE_PHRASE,
    /** Higher is stricter (fewer false activations), matching upstream. */
    val sensitivity: Float = 0.3f,
    val confirmationFrames: Int = 3,
    val startNewSession: Boolean = true,
    val profileRouting: WakeWordProfileRouting = WakeWordProfileRouting(),
    /** On-device enabled wake phrases (upstream Hey Hermes + JARVIS/persona phrases). */
    val enabledPhrases: Set<String> = DEFAULT_ENABLED_WAKE_PHRASES,
    /** Require on-device owner voice match before waking or accepting spoken yes. */
    val voiceMatchEnabled: Boolean = true,
    /** Cosine similarity threshold for on-device speaker voice match. */
    val voiceMatchThreshold: Float = DEFAULT_VOICE_MATCH_THRESHOLD,
    /** Seconds to stay in local follow-up listening after a reply (0 disables). */
    val followUpWindowSeconds: Int = DEFAULT_FOLLOW_UP_WINDOW_SECONDS,
    /** 1-tap mute flag: stops local AudioRecord capture immediately when true. */
    val micMuted: Boolean = false,
    /** Allow wake-and-talk on lock screen (screen control stays locked until unlock). */
    val lockScreenWakeEnabled: Boolean = true,
    /** Persisted cumulative active wake-listening duration for battery telemetry. */
    val batteryActiveListeningMs: Long = 0L,
    /** Persisted cumulative measured battery drain percent during active listening. */
    val batteryEstimatedDrainPercent: Float = 0f,
)

internal enum class WakeWordListenerMode {
    ForegroundService,
    SystemAssistant,
}

internal data class WakeWordListenerFlags(
    val foregroundService: Boolean,
    val systemAssistant: Boolean,
)

internal fun flagsForWakeWordMode(mode: WakeWordListenerMode): WakeWordListenerFlags =
    when (mode) {
        WakeWordListenerMode.ForegroundService -> WakeWordListenerFlags(
            foregroundService = true,
            systemAssistant = false,
        )
        WakeWordListenerMode.SystemAssistant -> WakeWordListenerFlags(
            foregroundService = false,
            systemAssistant = true,
        )
    }

class WakeWordPreferencesRepository(
    private val dataStore: DataStore<Preferences>,
) {
    constructor(context: Context) : this(context.relayDataStore)

    private companion object {
        val KEY_ENABLED = booleanPreferencesKey("wake_word_enabled")
        val KEY_ASSISTANT_ENABLED = booleanPreferencesKey("assistant_wake_word_enabled")
        val KEY_PHRASE = stringPreferencesKey("wake_word_phrase")
        val KEY_SENSITIVITY = floatPreferencesKey("wake_word_sensitivity")
        val KEY_CONFIRMATION_FRAMES = intPreferencesKey("wake_word_confirmation_frames")
        val KEY_START_NEW_SESSION = booleanPreferencesKey("wake_word_start_new_session")
        val KEY_PROFILE_ROUTE_MODE = stringPreferencesKey("wake_word_profile_route_mode")
        val KEY_PROFILE_NAME = stringPreferencesKey("wake_word_profile_name")
        val KEY_ENABLED_PHRASES = stringSetPreferencesKey("wake_word_enabled_phrases")
        val KEY_VOICE_MATCH_ENABLED = booleanPreferencesKey("wake_word_voice_match_enabled")
        val KEY_VOICE_MATCH_THRESHOLD = floatPreferencesKey("wake_word_voice_match_threshold")
        val KEY_FOLLOW_UP_WINDOW_SECONDS = intPreferencesKey("wake_word_follow_up_window_seconds")
        val KEY_MIC_MUTED = booleanPreferencesKey("wake_word_mic_muted")
        val KEY_LOCK_SCREEN_WAKE_ENABLED =
            booleanPreferencesKey("wake_word_lock_screen_wake_enabled")
        val KEY_BATTERY_ACTIVE_LISTENING_MS =
            longPreferencesKey("wake_word_battery_active_listening_ms")
        val KEY_BATTERY_DRAIN_PERCENT =
            floatPreferencesKey("wake_word_battery_drain_percent")
    }

    val flow: Flow<WakeWordPreferences> = dataStore.data
        .map { prefs ->
            val routeMode = WakeWordProfileRouteMode.fromStorage(prefs[KEY_PROFILE_ROUTE_MODE])
            val storedPhrases = prefs[KEY_ENABLED_PHRASES]
                ?.mapNotNull { WakePhrase.fromPhraseOrTag(it)?.displayPhrase }
                ?.toSet()
                ?.takeIf { it.isNotEmpty() }
                ?: DEFAULT_ENABLED_WAKE_PHRASES
            WakeWordPreferences(
                enabled = prefs[KEY_ENABLED] ?: false,
                assistantEnabled = prefs[KEY_ASSISTANT_ENABLED] ?: false,
                phrase = DEFAULT_WAKE_PHRASE,
                sensitivity = (prefs[KEY_SENSITIVITY] ?: 0.3f).coerceIn(0.2f, 0.9f),
                confirmationFrames = (prefs[KEY_CONFIRMATION_FRAMES] ?: 3).coerceIn(1, 5),
                startNewSession = prefs[KEY_START_NEW_SESSION] ?: true,
                profileRouting = WakeWordProfileRouting(
                    mode = routeMode,
                    profileName = prefs[KEY_PROFILE_NAME]
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() },
                ),
                enabledPhrases = storedPhrases,
                voiceMatchEnabled = prefs[KEY_VOICE_MATCH_ENABLED] ?: true,
                voiceMatchThreshold = (prefs[KEY_VOICE_MATCH_THRESHOLD]
                    ?: DEFAULT_VOICE_MATCH_THRESHOLD)
                    .coerceIn(MIN_VOICE_MATCH_THRESHOLD, MAX_VOICE_MATCH_THRESHOLD),
                followUpWindowSeconds = (prefs[KEY_FOLLOW_UP_WINDOW_SECONDS]
                    ?: DEFAULT_FOLLOW_UP_WINDOW_SECONDS)
                    .coerceIn(MIN_FOLLOW_UP_WINDOW_SECONDS, MAX_FOLLOW_UP_WINDOW_SECONDS),
                micMuted = prefs[KEY_MIC_MUTED] ?: false,
                lockScreenWakeEnabled = prefs[KEY_LOCK_SCREEN_WAKE_ENABLED] ?: true,
                batteryActiveListeningMs = (prefs[KEY_BATTERY_ACTIVE_LISTENING_MS] ?: 0L)
                    .coerceAtLeast(0L),
                batteryEstimatedDrainPercent = (prefs[KEY_BATTERY_DRAIN_PERCENT] ?: 0f)
                    .coerceAtLeast(0f),
            )
        }
        .distinctUntilChanged()

    suspend fun setEnabled(enabled: Boolean) {
        dataStore.edit {
            if (enabled) {
                val flags = flagsForWakeWordMode(WakeWordListenerMode.ForegroundService)
                it[KEY_ENABLED] = flags.foregroundService
                it[KEY_ASSISTANT_ENABLED] = flags.systemAssistant
                it[KEY_PHRASE] = DEFAULT_WAKE_PHRASE
            } else {
                it[KEY_ENABLED] = false
            }
        }
    }

    suspend fun setAssistantEnabled(enabled: Boolean) {
        dataStore.edit {
            if (enabled) {
                val flags = flagsForWakeWordMode(WakeWordListenerMode.SystemAssistant)
                it[KEY_ENABLED] = flags.foregroundService
                it[KEY_ASSISTANT_ENABLED] = flags.systemAssistant
                it[KEY_PHRASE] = DEFAULT_WAKE_PHRASE
            } else {
                it[KEY_ASSISTANT_ENABLED] = false
            }
        }
    }

    suspend fun setSensitivity(sensitivity: Float) {
        dataStore.edit { it[KEY_SENSITIVITY] = sensitivity.coerceIn(0.2f, 0.9f) }
    }

    suspend fun setConfirmationFrames(frames: Int) {
        dataStore.edit { it[KEY_CONFIRMATION_FRAMES] = frames.coerceIn(1, 5) }
    }

    suspend fun setStartNewSession(enabled: Boolean) {
        dataStore.edit { it[KEY_START_NEW_SESSION] = enabled }
    }

    suspend fun setEnabledPhrases(phrases: Set<String>) {
        val canonical = phrases
            .mapNotNull { WakePhrase.fromPhraseOrTag(it)?.displayPhrase }
            .toSet()
            .ifEmpty { setOf(DEFAULT_WAKE_PHRASE) }
        dataStore.edit { it[KEY_ENABLED_PHRASES] = canonical }
    }

    suspend fun setVoiceMatchEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_VOICE_MATCH_ENABLED] = enabled }
    }

    suspend fun setVoiceMatchThreshold(threshold: Float) {
        dataStore.edit {
            it[KEY_VOICE_MATCH_THRESHOLD] = threshold.coerceIn(
                MIN_VOICE_MATCH_THRESHOLD,
                MAX_VOICE_MATCH_THRESHOLD,
            )
        }
    }

    suspend fun setFollowUpWindowSeconds(seconds: Int) {
        dataStore.edit {
            it[KEY_FOLLOW_UP_WINDOW_SECONDS] = seconds.coerceIn(
                MIN_FOLLOW_UP_WINDOW_SECONDS,
                MAX_FOLLOW_UP_WINDOW_SECONDS,
            )
        }
    }

    suspend fun setMicMuted(muted: Boolean) {
        dataStore.edit { it[KEY_MIC_MUTED] = muted }
    }

    suspend fun setLockScreenWakeEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_LOCK_SCREEN_WAKE_ENABLED] = enabled }
    }

    suspend fun recordBatteryTelemetry(
        activeListeningMs: Long,
        measuredDrainPercent: Float,
    ) {
        dataStore.edit {
            it[KEY_BATTERY_ACTIVE_LISTENING_MS] = activeListeningMs.coerceAtLeast(0L)
            it[KEY_BATTERY_DRAIN_PERCENT] = measuredDrainPercent.coerceAtLeast(0f)
        }
    }

    /**
     * Stored now so a future profile-specific phrase UI can migrate without a
     * schema rewrite. Product code intentionally writes Active in this release.
     */
    suspend fun setProfileRouting(routing: WakeWordProfileRouting) {
        dataStore.edit { prefs ->
            prefs[KEY_PROFILE_ROUTE_MODE] = routing.mode.storageValue
            val profileName = routing.profileName?.trim()?.takeIf { it.isNotEmpty() }
            if (profileName == null) {
                prefs.remove(KEY_PROFILE_NAME)
            } else {
                prefs[KEY_PROFILE_NAME] = profileName
            }
            prefs[KEY_PHRASE] = DEFAULT_WAKE_PHRASE
        }
    }
}
