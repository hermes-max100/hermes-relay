package com.hermesandroid.relay.wake

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.hermesandroid.relay.MainActivity
import com.hermesandroid.relay.R
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.abs

enum class WakeWordRuntimeState {
    Stopped,
    Starting,
    Listening,
    PausedForVoice,
    AwaitingUser,
    Error,
}

/**
 * Explicit user-visible microphone state surfaced in the persistent foreground
 * notification, voice overlay, and diagnostics.
 */
enum class WakeMicVisibilityState {
    Stopped,
    Muted,
    ListeningLocal,
    FollowUpWindow,
    PausedForVoice,
    AwaitingUser,
    Error,
}

enum class WakeWordTestPhase {
    Idle,
    Listening,
    Detected,
    TimedOut,
    Unavailable,
}

data class WakeWordTestState(
    val phase: WakeWordTestPhase = WakeWordTestPhase.Idle,
    val inputLevel: Float = 0f,
)

internal fun wakeWordInputLevel(samples: ShortArray, count: Int): Float {
    if (count <= 0) return 0f
    var peak = 0
    for (index in 0 until count.coerceAtMost(samples.size)) {
        peak = maxOf(peak, abs(samples[index].toInt()))
    }
    return (peak / 32768f).coerceIn(0f, 1f)
}

/**
 * Pure gate decision combining on-device wake detection, speaker voice match,
 * 1-tap mute, and lock-screen policy. Zero network audio is ever emitted prior
 * to this gate returning an accepted activation.
 */
internal data class LocalWakeGateDecision(
    val accept: Boolean,
    val reason: String,
    val voiceMatchVerified: Boolean = false,
    val fromLockScreen: Boolean = false,
    val screenControlAllowed: Boolean = false,
)

internal fun evaluateLocalWakeGate(
    preferences: WakeWordPreferences,
    isKeyguardLocked: Boolean,
    voiceMatchGate: OnDeviceVoiceMatchGate,
    localWakeAudio: ShortArray,
    fromPlaybackOrScreen: Boolean = false,
): LocalWakeGateDecision {
    if (preferences.micMuted) {
        return LocalWakeGateDecision(accept = false, reason = "mic_muted")
    }
    val lockDecision = LockScreenExecutionPolicy.evaluate(
        isKeyguardLocked = isKeyguardLocked,
        lockScreenWakeEnabled = preferences.lockScreenWakeEnabled,
    )
    if (!lockDecision.allowWakeAndTalk) {
        return LocalWakeGateDecision(
            accept = false,
            reason = "lock_screen_wake_disabled",
            fromLockScreen = isKeyguardLocked,
            screenControlAllowed = false,
        )
    }
    if (!preferences.voiceMatchEnabled) {
        return LocalWakeGateDecision(
            accept = true,
            reason = "voice_match_disabled",
            voiceMatchVerified = false,
            fromLockScreen = lockDecision.deviceLocked,
            screenControlAllowed = lockDecision.allowScreenControl,
        )
    }
    if (!voiceMatchGate.isEnrolled()) {
        // When voice match is enabled without an enrolled owner voiceprint yet,
        // wake still works locally (zero audio leaves pre-wake), while
        // voiceMatchVerified stays false so spoken-yes approvals fail closed to tap.
        return LocalWakeGateDecision(
            accept = true,
            reason = "voice_match_not_enrolled",
            voiceMatchVerified = false,
            fromLockScreen = lockDecision.deviceLocked,
            screenControlAllowed = lockDecision.allowScreenControl,
        )
    }
    val matchResult = voiceMatchGate.verifyPcm(
        samples = localWakeAudio,
        count = localWakeAudio.size,
        threshold = preferences.voiceMatchThreshold,
        fromPlaybackOrScreen = fromPlaybackOrScreen,
    )
    DefaultVoiceMatchRegistry.recordResult(matchResult)
    return if (OnDeviceVoiceMatchGate.isOwnerVerifiedForSpokenApproval(
            matchResult,
            preferences.voiceMatchThreshold,
        )
    ) {
        LocalWakeGateDecision(
            accept = true,
            reason = "owner_voice_matched",
            voiceMatchVerified = true,
            fromLockScreen = lockDecision.deviceLocked,
            screenControlAllowed = lockDecision.allowScreenControl,
        )
    } else {
        val rejectReason = (matchResult as? VoiceMatchResult.Rejected)?.reason
            ?: "speaker_mismatch"
        LocalWakeGateDecision(
            accept = false,
            reason = rejectReason,
            voiceMatchVerified = false,
            fromLockScreen = lockDecision.deviceLocked,
            screenControlAllowed = false,
        )
    }
}

/**
 * User-started microphone foreground service for on-device wake phrases
 * ("Hey Hermes", "Hey Jarvis", "Hey Alfred", "Hey Lex", "Hey Brainiac"),
 * on-device speaker voice match, configurable follow-up window, 1-tap mute,
 * lock-screen wake-and-talk, and battery telemetry.
 *
 * The service never sends captured audio over a network. Network access is
 * used only by the explicit first-enable model install before this service is
 * started.
 */
class WakeWordForegroundService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val resourceLock = Any()
    private val stopRequested = AtomicBoolean(false)
    @Volatile private var recognitionJob: Job? = null
    private var recorder: AudioRecord? = null
    private var detector: WakeWordDetector? = null
    private var microphoneLease: MicrophoneLease? = null
    private val localAudioRingBuffer = LocalAudioRingBuffer()
    private val followUpController = FollowUpWindowController()
    private val batteryTracker = WakeBatteryTelemetryTracker()
    private var followUpExpiryJob: Job? = null
    @Volatile private var voiceSessionActive = false
    @Volatile private var currentPreferences = WakeWordPreferences()
    private var testTimeoutJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        runningInstance = this
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Satisfy the modern five-second watchdog before any action branch.
        startForegroundNotification(runtimeState.value)
        when (intent?.action) {
            ACTION_STOP -> {
                finishWakeWordTest(WakeWordTestPhase.Idle)
                closeFollowUpWindowInternal()
                stopRecognition()
                setRuntimeState(WakeWordRuntimeState.Stopped, WakeMicVisibilityState.Stopped)
                scope.launch {
                    persistBatteryTelemetry()
                    runCatching {
                        WakeWordPreferencesRepository(applicationContext).setEnabled(false)
                    }
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
            ACTION_TOGGLE_MUTE -> {
                val nextMuted = !_micMuted.value
                applyMutedState(nextMuted)
            }
            ACTION_MUTE -> applyMutedState(true)
            ACTION_UNMUTE -> applyMutedState(false)
            ACTION_START, null -> startFromPersistedSettings()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        closeFollowUpWindowInternal()
        stopRecognition()
        localAudioRingBuffer.clear()
        finishWakeWordTest(WakeWordTestPhase.Idle)
        if (runningInstance === this) runningInstance = null
        _runtimeState.value = WakeWordRuntimeState.Stopped
        _micVisibilityState.value = WakeMicVisibilityState.Stopped
        _followUpState.value = FollowUpWindowState()
        scope.cancel()
        super.onDestroy()
    }

    private fun startFromPersistedSettings() {
        if (recognitionJob?.isActive == true || voiceSessionActive) return
        setRuntimeState(WakeWordRuntimeState.Starting, WakeMicVisibilityState.Stopped)
        scope.launch {
            val prefs = WakeWordPreferencesRepository(applicationContext).flow.first()
            currentPreferences = prefs
            batteryTracker.hydrate(
                persistedActiveMs = prefs.batteryActiveListeningMs,
                persistedDrainPercent = prefs.batteryEstimatedDrainPercent,
            )
            _batteryTelemetry.value = batteryTracker.snapshot()
            _micMuted.value = prefs.micMuted
            if (!prefs.enabled) {
                setRuntimeState(WakeWordRuntimeState.Stopped, WakeMicVisibilityState.Stopped)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return@launch
            }
            if (prefs.micMuted) {
                setRuntimeState(WakeWordRuntimeState.PausedForVoice, WakeMicVisibilityState.Muted)
                return@launch
            }
            startRecognition(prefs)
        }
    }

    private fun applyMutedState(muted: Boolean) {
        _micMuted.value = muted
        currentPreferences = currentPreferences.copy(micMuted = muted)
        scope.launch {
            runCatching {
                WakeWordPreferencesRepository(applicationContext).setMicMuted(muted)
            }
        }
        if (muted) {
            closeFollowUpWindowInternal()
            finishWakeWordTest(WakeWordTestPhase.Idle)
            stopRecognition()
            localAudioRingBuffer.clear()
            setRuntimeState(WakeWordRuntimeState.PausedForVoice, WakeMicVisibilityState.Muted)
        } else if (!voiceSessionActive && currentPreferences.enabled) {
            val previousJob = recognitionJob
            scope.launch {
                previousJob?.join()
                if (!_micMuted.value && !voiceSessionActive && currentPreferences.enabled) {
                    startRecognition(currentPreferences)
                }
            }
        }
    }

    private fun openFollowUpWindowInternal(
        durationSeconds: Int?,
        targetPersona: String?,
    ) {
        if (_micMuted.value) return
        val effectiveSeconds = (durationSeconds ?: currentPreferences.followUpWindowSeconds)
            .coerceIn(MIN_FOLLOW_UP_WINDOW_SECONDS, MAX_FOLLOW_UP_WINDOW_SECONDS)
        if (effectiveSeconds <= 0) return

        val locked = isDeviceKeyguardLocked()
        val state = followUpController.open(
            durationSeconds = effectiveSeconds,
            targetPersona = targetPersona,
            fromLockScreen = locked,
            micMuted = _micMuted.value,
        )
        _followUpState.value = state
        if (!state.active) return

        setRuntimeState(runtimeState.value, WakeMicVisibilityState.FollowUpWindow)
        followUpExpiryJob?.cancel()
        followUpExpiryJob = scope.launch {
            delay(state.durationMs)
            closeFollowUpWindowInternal()
        }
    }

    private fun closeFollowUpWindowInternal() {
        followUpExpiryJob?.cancel()
        followUpExpiryJob = null
        _followUpState.value = followUpController.close()
        if (_micVisibilityState.value == WakeMicVisibilityState.FollowUpWindow) {
            val nextVisibility = when {
                _micMuted.value -> WakeMicVisibilityState.Muted
                runtimeState.value == WakeWordRuntimeState.Listening ->
                    WakeMicVisibilityState.ListeningLocal
                runtimeState.value == WakeWordRuntimeState.PausedForVoice ->
                    WakeMicVisibilityState.PausedForVoice
                else -> WakeMicVisibilityState.Stopped
            }
            setRuntimeState(runtimeState.value, nextVisibility)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startRecognition(preferences: WakeWordPreferences) {
        if (voiceSessionActive || preferences.micMuted || _micMuted.value) {
            if (preferences.micMuted || _micMuted.value) {
                setRuntimeState(WakeWordRuntimeState.PausedForVoice, WakeMicVisibilityState.Muted)
            }
            return
        }
        if (recognitionJob?.isActive == true) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            fail("Microphone permission is required")
            return
        }
        val files = WakeWordModelInstaller(this).installedFiles()
        if (files == null) {
            fail("Wake-word model is not installed")
            return
        }
        val lease = MicrophoneOwnershipCoordinator.tryAcquire(MicrophoneOwner.WakeWord)
        if (lease == null) {
            setRuntimeState(
                WakeWordRuntimeState.PausedForVoice,
                WakeMicVisibilityState.PausedForVoice,
            )
            return
        }
        microphoneLease = lease
        stopRequested.set(false)
        recognitionJob = scope.launch {
            var matchedPhrase: WakePhraseMatch? = null
            var acceptedDecision: LocalWakeGateDecision? = null
            var testDetection = false
            var unattachedDetector: WakeWordDetector? = null
            var lastBatteryTickMs = System.currentTimeMillis()
            try {
                val createdDetector = SherpaWakeWordDetector(
                    files = files,
                    sensitivity = preferences.sensitivity,
                    confirmationFrames = preferences.confirmationFrames,
                    enabledPhrases = preferences.enabledPhrases,
                )
                unattachedDetector = createdDetector
                val minBuffer = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                ).coerceAtLeast(SAMPLE_RATE / 5 * 2)
                val createdRecorder = AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(SAMPLE_RATE)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuffer * 2)
                    .build()
                if (createdRecorder.state != AudioRecord.STATE_INITIALIZED) {
                    createdRecorder.release()
                    throw IllegalStateException("Wake-word microphone failed to initialize")
                }
                synchronized(resourceLock) {
                    if (stopRequested.get()) {
                        createdRecorder.release()
                        return@launch
                    }
                    detector = createdDetector
                    recorder = createdRecorder
                    unattachedDetector = null
                }
                createdRecorder.startRecording()
                setRuntimeState(
                    WakeWordRuntimeState.Listening,
                    if (followUpController.isActive()) {
                        WakeMicVisibilityState.FollowUpWindow
                    } else {
                        WakeMicVisibilityState.ListeningLocal
                    },
                )

                val samples = ShortArray(FRAME_SAMPLES)
                while (!stopRequested.get()) {
                    val count = createdRecorder.read(samples, 0, samples.size)
                    if (count < 0) throw IllegalStateException("Wake-word microphone read failed: $count")
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastBatteryTickMs >= BATTERY_TELEMETRY_INTERVAL_MS) {
                        val (pct, charging) = probeBatteryState()
                        _batteryTelemetry.value = batteryTracker.recordListeningSlice(
                            elapsedMs = nowMs - lastBatteryTickMs,
                            isFollowUp = followUpController.isActive(nowMs),
                            batteryPercent = pct,
                            isCharging = charging,
                            nowMs = nowMs,
                        )
                        lastBatteryTickMs = nowMs
                        persistBatteryTelemetry()
                    }
                    if (count <= 0) continue

                    // Pre-wake audio stays strictly in RAM for local voice-match gating.
                    localAudioRingBuffer.append(samples, count)
                    if (_testState.value.phase == WakeWordTestPhase.Listening) {
                        _testState.value = _testState.value.copy(
                            inputLevel = wakeWordInputLevel(samples, count),
                        )
                    }

                    val phraseHit = createdDetector.acceptWithMatch(samples, count)
                    if (phraseHit != null) {
                        val isTestMode = _testState.value.phase == WakeWordTestPhase.Listening
                        if (isTestMode) {
                            matchedPhrase = phraseHit
                            testDetection = true
                            break
                        }
                        val decision = evaluateLocalWakeGate(
                            preferences = currentPreferences,
                            isKeyguardLocked = isDeviceKeyguardLocked(),
                            voiceMatchGate = DefaultVoiceMatchRegistry.gate,
                            localWakeAudio = localAudioRingBuffer.snapshot(),
                        )
                        if (decision.accept) {
                            _batteryTelemetry.value = batteryTracker.recordWakeDetection(nowMs)
                            matchedPhrase = phraseHit
                            acceptedDecision = decision
                            break
                        } else {
                            // Rejected locally (TV / other speaker / lock policy) — keep
                            // listening on-device; zero audio leaves the device.
                            _batteryTelemetry.value =
                                batteryTracker.recordVoiceMatchRejection(nowMs)
                            Log.i(TAG, "local wake rejected (${decision.reason}); staying local")
                        }
                    } else if (followUpController.isActive(nowMs) &&
                        wakeWordInputLevel(samples, count) >= FOLLOW_UP_SPEECH_PEAK_THRESHOLD
                    ) {
                        val localWindow = localAudioRingBuffer.snapshot()
                        if (localWindow.size >= FOLLOW_UP_MIN_SAMPLES) {
                            val decision = evaluateLocalWakeGate(
                                preferences = currentPreferences,
                                isKeyguardLocked = isDeviceKeyguardLocked(),
                                voiceMatchGate = DefaultVoiceMatchRegistry.gate,
                                localWakeAudio = localWindow,
                            )
                            if (decision.accept) {
                                val activeFollowUp = followUpController.state.value
                                _batteryTelemetry.value = batteryTracker.recordWakeDetection(nowMs)
                                matchedPhrase = WakePhraseMatch(
                                    phrase = currentPreferences.phrase,
                                    keywordTag = "FOLLOW_UP_WINDOW",
                                    targetPersona = activeFollowUp.targetPersona,
                                )
                                acceptedDecision = decision
                                break
                            } else {
                                _batteryTelemetry.value =
                                    batteryTracker.recordVoiceMatchRejection(nowMs)
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                if (!stopRequested.get()) {
                    Log.w(TAG, "wake listening failed", t)
                    fail(t.message ?: "Wake-word listener failed")
                }
            } finally {
                val nowMs = System.currentTimeMillis()
                if (nowMs > lastBatteryTickMs) {
                    val (pct, charging) = probeBatteryState()
                    _batteryTelemetry.value = batteryTracker.recordListeningSlice(
                        elapsedMs = nowMs - lastBatteryTickMs,
                        isFollowUp = followUpController.isActive(nowMs),
                        batteryPercent = pct,
                        isCharging = charging,
                        nowMs = nowMs,
                    )
                }
                localAudioRingBuffer.clear()
                runCatching { unattachedDetector?.close() }
                releaseRecognitionResources()
                recognitionJob = null
            }
            val detectedMatch = matchedPhrase
            if (detectedMatch != null && !stopRequested.get()) {
                if (testDetection) {
                    Log.i(TAG, "wake-word microphone test detected ${detectedMatch.keywordTag}")
                    finishWakeWordTest(WakeWordTestPhase.Detected)
                    if (!voiceSessionActive && currentPreferences.enabled && !_micMuted.value) {
                        startRecognition(currentPreferences)
                    }
                } else {
                    onWakeDetected(
                        preferences = currentPreferences,
                        match = detectedMatch,
                        decision = acceptedDecision ?: LocalWakeGateDecision(
                            accept = true,
                            reason = "default",
                            screenControlAllowed = !isDeviceKeyguardLocked(),
                        ),
                    )
                }
            }
        }
    }

    private fun startWakeWordTest() {
        if (voiceSessionActive ||
            _micMuted.value ||
            runtimeState.value != WakeWordRuntimeState.Listening ||
            recognitionJob?.isActive != true
        ) {
            finishWakeWordTest(WakeWordTestPhase.Unavailable)
            return
        }
        testTimeoutJob?.cancel()
        _testState.value = WakeWordTestState(phase = WakeWordTestPhase.Listening)
        Log.i(TAG, "wake-word microphone test armed")
        testTimeoutJob = scope.launch {
            delay(TEST_DURATION_MS)
            if (_testState.value.phase == WakeWordTestPhase.Listening) {
                Log.i(TAG, "wake-word microphone test timed out")
                finishWakeWordTest(WakeWordTestPhase.TimedOut)
            }
        }
    }

    private fun finishWakeWordTest(phase: WakeWordTestPhase) {
        testTimeoutJob?.cancel()
        testTimeoutJob = null
        _testState.value = WakeWordTestState(phase = phase)
    }

    /**
     * Synchronous mic handoff: stop and release AudioRecord before any caller
     * enters the existing voice capture path.
     */
    private fun pauseForVoice() {
        voiceSessionActive = true
        if (_testState.value.phase == WakeWordTestPhase.Listening) {
            finishWakeWordTest(WakeWordTestPhase.Unavailable)
        }
        stopRecognition()
        setRuntimeState(
            WakeWordRuntimeState.PausedForVoice,
            if (_micMuted.value) WakeMicVisibilityState.Muted else WakeMicVisibilityState.PausedForVoice,
        )
    }

    private fun setVoiceSessionActive(active: Boolean) {
        voiceSessionActive = active
        if (active) {
            pauseForVoice()
        } else {
            val previousJob = recognitionJob
            scope.launch {
                // The cancelled reader's finally block owns detector teardown.
                // Waiting prevents it from closing a newly created detector or
                // releasing the new listener's microphone lease as stale work.
                previousJob?.join()
                if (!voiceSessionActive &&
                    !_micMuted.value &&
                    currentPreferences.enabled &&
                    WakeWordActivationCoordinator.pending.value == null
                ) {
                    startRecognition(currentPreferences)
                }
            }
        }
    }

    private fun reloadSettings() {
        finishWakeWordTest(WakeWordTestPhase.Idle)
        val previousJob = recognitionJob
        stopRecognition()
        scope.launch {
            // The previous job owns the JNI detector teardown. Do not create a
            // replacement until that teardown has completed.
            previousJob?.join()
            currentPreferences = WakeWordPreferencesRepository(applicationContext).flow.first()
            _micMuted.value = currentPreferences.micMuted
            if (currentPreferences.micMuted) {
                setRuntimeState(WakeWordRuntimeState.PausedForVoice, WakeMicVisibilityState.Muted)
            } else if (!voiceSessionActive && currentPreferences.enabled) {
                startRecognition(currentPreferences)
            }
        }
    }

    private fun stopRecognition() {
        stopRequested.set(true)
        synchronized(resourceLock) {
            runCatching { recorder?.stop() }
            runCatching { recorder?.release() }
            recorder = null
            microphoneLease?.let(MicrophoneOwnershipCoordinator::release)
            microphoneLease = null
        }
        // Closing the native detector concurrently with accept() can race in
        // JNI. Stopping AudioRecord unblocks the reader; its finally block owns
        // detector close after accept() has returned.
        recognitionJob?.cancel()
    }

    private fun releaseRecognitionResources() {
        synchronized(resourceLock) {
            runCatching { recorder?.stop() }
            runCatching { recorder?.release() }
            recorder = null
            runCatching { detector?.close() }
            detector = null
            microphoneLease?.let(MicrophoneOwnershipCoordinator::release)
            microphoneLease = null
        }
    }

    private fun onWakeDetected(
        preferences: WakeWordPreferences,
        match: WakePhraseMatch,
        decision: LocalWakeGateDecision,
    ) {
        // releaseRecognitionResources() has completed before this callback.
        Log.i(
            TAG,
            "wake phrase ${match.keywordTag} accepted (voiceMatch=${decision.voiceMatchVerified}, locked=${decision.fromLockScreen})",
        )
        val inFollowUp = followUpController.isActive()
        if (inFollowUp) {
            closeFollowUpWindowInternal()
        }
        WakeWordActivationCoordinator.request(
            WakeWordActivation(
                startNewSession = if (inFollowUp) false else preferences.startNewSession,
                profileRouting = preferences.profileRouting,
                source = if (inFollowUp) {
                    WakeWordActivationSource.FollowUpWindow
                } else {
                    WakeWordActivationSource.ForegroundService
                },
                matchedPhrase = match.phrase,
                targetPersona = match.targetPersona,
                voiceMatchVerified = decision.voiceMatchVerified,
                fromLockScreen = decision.fromLockScreen,
                screenControlAllowed = decision.screenControlAllowed,
                fromFollowUpWindow = inFollowUp,
            )
        )
        setRuntimeState(WakeWordRuntimeState.AwaitingUser, WakeMicVisibilityState.AwaitingUser)
    }

    private fun isDeviceKeyguardLocked(): Boolean = runCatching {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        km?.isKeyguardLocked == true
    }.getOrDefault(false)

    private fun probeBatteryState(): Pair<Int?, Boolean> = runCatching {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val pct = if (level >= 0 && scale > 0) (level * 100 / scale) else null
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        pct to charging
    }.getOrDefault(null to false)

    private suspend fun persistBatteryTelemetry() {
        val snap = batteryTracker.snapshot()
        runCatching {
            WakeWordPreferencesRepository(applicationContext).recordBatteryTelemetry(
                activeListeningMs = snap.totalListeningMs,
                measuredDrainPercent = snap.measuredDrainPercent,
            )
        }
    }

    private fun fail(message: String) {
        Log.w(TAG, message)
        setRuntimeState(WakeWordRuntimeState.Error, WakeMicVisibilityState.Error)
    }

    private fun setRuntimeState(
        state: WakeWordRuntimeState,
        micVisibility: WakeMicVisibilityState = defaultMicVisibilityFor(state),
    ) {
        _runtimeState.value = state
        _micVisibilityState.value = micVisibility
        startForegroundNotification(state)
    }

    private fun defaultMicVisibilityFor(state: WakeWordRuntimeState): WakeMicVisibilityState =
        when {
            _micMuted.value -> WakeMicVisibilityState.Muted
            state == WakeWordRuntimeState.Listening && followUpController.isActive() ->
                WakeMicVisibilityState.FollowUpWindow
            state == WakeWordRuntimeState.Listening -> WakeMicVisibilityState.ListeningLocal
            state == WakeWordRuntimeState.PausedForVoice -> WakeMicVisibilityState.PausedForVoice
            state == WakeWordRuntimeState.AwaitingUser -> WakeMicVisibilityState.AwaitingUser
            state == WakeWordRuntimeState.Error -> WakeMicVisibilityState.Error
            else -> WakeMicVisibilityState.Stopped
        }

    @SuppressLint("ForegroundServiceType")
    private fun startForegroundNotification(state: WakeWordRuntimeState) {
        ensureChannel()
        val notification = buildNotification(state)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Could not foreground wake-word microphone service", t)
            stopSelf()
        }
    }

    private fun buildNotification(state: WakeWordRuntimeState): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val immutableUpdate = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val launchPending = PendingIntent.getActivity(this, 0, launchIntent, immutableUpdate)
        val stopPending = PendingIntent.getService(
            this,
            1,
            Intent(this, WakeWordForegroundService::class.java).setAction(ACTION_STOP),
            immutableUpdate,
        )
        val toggleMutePending = PendingIntent.getService(
            this,
            2,
            Intent(this, WakeWordForegroundService::class.java).setAction(ACTION_TOGGLE_MUTE),
            immutableUpdate,
        )
        val isMuted = _micMuted.value
        val text = when {
            isMuted -> "Microphone muted (tap Unmute to resume local wake listening)"
            _followUpState.value.active ->
                "Follow-up window active locally (no wake phrase needed)"
            state == WakeWordRuntimeState.Starting ->
                getString(R.string.wake_word_notification_starting)
            state == WakeWordRuntimeState.Listening ->
                getString(R.string.wake_word_notification_listening)
            state == WakeWordRuntimeState.PausedForVoice ->
                getString(R.string.wake_word_notification_paused)
            state == WakeWordRuntimeState.AwaitingUser ->
                getString(R.string.wake_word_notification_detected)
            state == WakeWordRuntimeState.Error ->
                getString(R.string.wake_word_notification_error)
            else -> getString(R.string.wake_word_notification_stopped)
        }
        val muteLabel = if (isMuted) "Unmute" else "Mute"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.wake_word_notification_title))
            .setContentText(text)
            .setContentIntent(launchPending)
            .setOngoing(true)
            .setOnlyAlertOnce(state != WakeWordRuntimeState.AwaitingUser)
            .setPriority(
                if (state == WakeWordRuntimeState.AwaitingUser) {
                    NotificationCompat.PRIORITY_HIGH
                } else {
                    NotificationCompat.PRIORITY_LOW
                }
            )
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, muteLabel, toggleMutePending)
            .addAction(0, getString(R.string.wake_word_notification_stop), stopPending)
            .apply {
                if (state == WakeWordRuntimeState.AwaitingUser) {
                    addAction(0, getString(R.string.wake_word_notification_open), launchPending)
                }
            }
            .build()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.wake_word_notification_channel),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.wake_word_notification_channel_desc)
                setShowBadge(false)
            }
        )
    }

    companion object {
        private const val TAG = "WakeWordService"
        const val CHANNEL_ID = "wake_word_microphone"
        const val NOTIFICATION_ID = 4714
        const val ACTION_START = "com.hermesandroid.relay.wake.START"
        const val ACTION_STOP = "com.hermesandroid.relay.wake.STOP"
        const val ACTION_TOGGLE_MUTE = "com.hermesandroid.relay.wake.TOGGLE_MUTE"
        const val ACTION_MUTE = "com.hermesandroid.relay.wake.MUTE"
        const val ACTION_UNMUTE = "com.hermesandroid.relay.wake.UNMUTE"
        private const val SAMPLE_RATE = 16_000
        private const val FRAME_SAMPLES = 1_600
        private const val TEST_DURATION_MS = 10_000L
        private const val BATTERY_TELEMETRY_INTERVAL_MS = 60_000L
        private const val FOLLOW_UP_SPEECH_PEAK_THRESHOLD = 0.08f
        private const val FOLLOW_UP_MIN_SAMPLES = 4_800

        private val _runtimeState = MutableStateFlow(WakeWordRuntimeState.Stopped)
        val runtimeState: StateFlow<WakeWordRuntimeState> = _runtimeState.asStateFlow()
        private val _micVisibilityState = MutableStateFlow(WakeMicVisibilityState.Stopped)
        val micVisibilityState: StateFlow<WakeMicVisibilityState> =
            _micVisibilityState.asStateFlow()
        private val _micMuted = MutableStateFlow(false)
        val micMuted: StateFlow<Boolean> = _micMuted.asStateFlow()
        private val _followUpState = MutableStateFlow(FollowUpWindowState())
        val followUpState: StateFlow<FollowUpWindowState> = _followUpState.asStateFlow()
        private val _batteryTelemetry = MutableStateFlow(WakeBatterySnapshot())
        val batteryTelemetry: StateFlow<WakeBatterySnapshot> = _batteryTelemetry.asStateFlow()
        private val _testState = MutableStateFlow(WakeWordTestState())
        val testState: StateFlow<WakeWordTestState> = _testState.asStateFlow()

        @Volatile
        private var runningInstance: WakeWordForegroundService? = null

        fun start(context: Context) {
            val appContext = context.applicationContext
            val intent = Intent(appContext, WakeWordForegroundService::class.java)
                .setAction(ACTION_START)
            ContextCompat.startForegroundService(appContext, intent)
        }

        fun stop(context: Context) {
            context.applicationContext.stopService(
                Intent(context.applicationContext, WakeWordForegroundService::class.java)
            )
            _runtimeState.value = WakeWordRuntimeState.Stopped
            _micVisibilityState.value = WakeMicVisibilityState.Stopped
            _followUpState.value = FollowUpWindowState()
            _testState.value = WakeWordTestState()
        }

        /** 1-tap mute toggle callable from UI or notification. */
        fun toggleMute(context: Context) {
            val next = !_micMuted.value
            setMuted(context, next)
        }

        fun setMuted(context: Context, muted: Boolean) {
            val instance = runningInstance
            if (instance != null) {
                instance.applyMutedState(muted)
            } else {
                _micMuted.value = muted
                if (muted) {
                    _micVisibilityState.value = WakeMicVisibilityState.Muted
                    _followUpState.value = FollowUpWindowState()
                }
            }
        }

        fun openFollowUpWindow(
            durationSeconds: Int? = null,
            targetPersona: String? = null,
        ) {
            runningInstance?.openFollowUpWindowInternal(durationSeconds, targetPersona)
        }

        fun closeFollowUpWindow() {
            runningInstance?.closeFollowUpWindowInternal()
                ?: run { _followUpState.value = FollowUpWindowState() }
        }

        fun prepareForVoice() {
            runningInstance?.pauseForVoice()
        }

        fun setVoiceSessionActive(active: Boolean) {
            runningInstance?.setVoiceSessionActive(active)
        }

        fun reloadSettings() {
            runningInstance?.reloadSettings()
        }

        fun startTest() {
            runningInstance?.startWakeWordTest()
                ?: run {
                    _testState.value = WakeWordTestState(
                        phase = WakeWordTestPhase.Unavailable,
                    )
                }
        }
    }
}
