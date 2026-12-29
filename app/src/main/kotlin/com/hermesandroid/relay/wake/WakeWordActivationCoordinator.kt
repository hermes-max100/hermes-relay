package com.hermesandroid.relay.wake

import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class WakeWordActivation(
    val id: String = UUID.randomUUID().toString(),
    val startNewSession: Boolean,
    val profileRouting: WakeWordProfileRouting,
    val source: WakeWordActivationSource = WakeWordActivationSource.ForegroundService,
    val matchedPhrase: String = DEFAULT_WAKE_PHRASE,
    val targetPersona: String? = null,
    val voiceMatchVerified: Boolean = false,
    val fromLockScreen: Boolean = false,
    val screenControlAllowed: Boolean = !fromLockScreen,
    val fromFollowUpWindow: Boolean = false,
)

enum class WakeWordActivationSource {
    ForegroundService,
    SystemAssistant,
    FollowUpWindow,
}

/**
 * Lock-screen execution boundary:
 *  - Wake-and-talk is allowed while locked when opted in.
 *  - Screen control is ALWAYS blocked until the device is unlocked.
 *  - Device PIN/passcode/pattern is NEVER stored, requested, or entered.
 */
data class LockScreenAccessDecision(
    val deviceLocked: Boolean,
    val allowWakeAndTalk: Boolean,
    val allowScreenControl: Boolean,
    val pinEntryAllowed: Boolean = false,
)

object LockScreenExecutionPolicy {
    fun evaluate(
        isKeyguardLocked: Boolean,
        lockScreenWakeEnabled: Boolean = true,
    ): LockScreenAccessDecision = LockScreenAccessDecision(
        deviceLocked = isKeyguardLocked,
        allowWakeAndTalk = if (isKeyguardLocked) lockScreenWakeEnabled else true,
        allowScreenControl = !isKeyguardLocked,
        pinEntryAllowed = false,
    )
}

/**
 * Configurable post-reply follow-up listening window state.
 * Allows short conversational follow-up without repeating the wake phrase,
 * still gated by 1-tap mute and on-device owner voice match.
 */
data class FollowUpWindowState(
    val active: Boolean = false,
    val expiresAtMs: Long = 0L,
    val durationMs: Long = 0L,
    val targetPersona: String? = null,
    val fromLockScreen: Boolean = false,
) {
    fun remainingMs(nowMs: Long): Long =
        if (!active) 0L else (expiresAtMs - nowMs).coerceAtLeast(0L)

    fun isOpenAt(nowMs: Long): Boolean = active && nowMs < expiresAtMs
}

class FollowUpWindowController(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val _state = MutableStateFlow(FollowUpWindowState())
    val state: StateFlow<FollowUpWindowState> = _state.asStateFlow()

    fun open(
        durationSeconds: Int,
        targetPersona: String? = null,
        fromLockScreen: Boolean = false,
        micMuted: Boolean = false,
    ): FollowUpWindowState {
        val clampedSeconds = durationSeconds.coerceIn(
            MIN_FOLLOW_UP_WINDOW_SECONDS,
            MAX_FOLLOW_UP_WINDOW_SECONDS,
        )
        if (micMuted || clampedSeconds <= 0) {
            return close()
        }
        val now = clockMs()
        val durationMs = clampedSeconds * 1000L
        val next = FollowUpWindowState(
            active = true,
            expiresAtMs = now + durationMs,
            durationMs = durationMs,
            targetPersona = targetPersona,
            fromLockScreen = fromLockScreen,
        )
        _state.value = next
        return next
    }

    fun isActive(nowMs: Long = clockMs()): Boolean {
        val current = _state.value
        if (!current.active) return false
        if (nowMs >= current.expiresAtMs) {
            _state.value = FollowUpWindowState()
            return false
        }
        return true
    }

    fun close(): FollowUpWindowState {
        val closed = FollowUpWindowState()
        _state.value = closed
        return closed
    }
}

/**
 * Durable-within-process handoff between the microphone service and Compose.
 * StateFlow (instead of an event-only SharedFlow) lets a background detection
 * remain pending until the user opens the actionable notification.
 */
object WakeWordActivationCoordinator {
    private val _pending = MutableStateFlow<WakeWordActivation?>(null)
    val pending: StateFlow<WakeWordActivation?> = _pending.asStateFlow()

    fun request(activation: WakeWordActivation) {
        _pending.value = activation
    }

    fun consume(id: String): Boolean {
        val current = _pending.value ?: return false
        if (current.id != id) return false
        _pending.value = null
        return true
    }

    internal fun resetForTest() {
        _pending.value = null
    }
}
