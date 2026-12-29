package com.hermesandroid.relay.wake

import com.hermesandroid.relay.accessibility.ScreenReader
import com.hermesandroid.relay.bridge.ActionApprovalClass
import com.hermesandroid.relay.bridge.ActionOrigin
import com.hermesandroid.relay.bridge.ActionProofVerifier
import com.hermesandroid.relay.bridge.ActionVerificationState
import com.hermesandroid.relay.bridge.ApprovalMode
import com.hermesandroid.relay.bridge.ApprovalProof
import com.hermesandroid.relay.bridge.EverydayActionCategory
import com.hermesandroid.relay.bridge.GateDecisionKind
import com.hermesandroid.relay.bridge.HandsAction
import com.hermesandroid.relay.bridge.PhoneConnectStateMachine
import com.hermesandroid.relay.bridge.PhoneConnectStatus
import com.hermesandroid.relay.bridge.PhoneConnectSurfaceStatus
import com.hermesandroid.relay.bridge.ReservedSafetyControlBounds
import com.hermesandroid.relay.bridge.ScreenProofSnapshot
import com.hermesandroid.relay.bridge.UnifiedHandsSafetyGate
import com.hermesandroid.relay.network.relay.ConnectionState
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Acceptance test suite covering WP4B + WP7 Android Companion contracts:
 *  - Multi-phrase on-device wake routing (Hey Hermes, Hey Jarvis, Hey Alfred,
 *    Hey Lex, Hey Brainiac)
 *  - On-device speaker voice match rejecting TV/other speakers & zero pre-wake leakage
 *  - Configurable follow-up listening window, 1-tap mute, lock-screen policy,
 *    and battery cost telemetry
 *  - Unified hands safety gate (§7 tap-only vs voice-matched spoken yes,
 *    single-ask deduplication, hard blocks, reserved STOP control, touch takeover)
 *  - Screen-state proof verification and consequential blind-retry fence
 *  - Phone Connect persistent Tailscale state machine & six-surface matrix
 */
class JarvisWakeAndGateAcceptanceTest {

    @Before
    fun setUp() {
        DefaultVoiceMatchRegistry.resetForTest()
        WakeWordActivationCoordinator.resetForTest()
        ReservedSafetyControlBounds.resetForTest()
        UnifiedHandsSafetyGate.shared.resetForTest()
        ActionProofVerifier.shared.resetForTest()
    }

    @After
    fun tearDown() {
        DefaultVoiceMatchRegistry.resetForTest()
        WakeWordActivationCoordinator.resetForTest()
        ReservedSafetyControlBounds.resetForTest()
        UnifiedHandsSafetyGate.shared.resetForTest()
        ActionProofVerifier.shared.resetForTest()
    }

    // ---------------------------------------------------------------------
    // 1. Multi-phrase wake routing & vocabulary-backed keywords generation
    // ---------------------------------------------------------------------

    @Test
    fun wakePhraseRouting_supportsUpstreamHermesAndAllPersonaPhrases() {
        val hermes = WakeWordTuning.matchWakePhrase("HEY_HERMES")
        assertNotNull(hermes)
        assertEquals(DEFAULT_WAKE_PHRASE, hermes?.phrase)
        assertNull(hermes?.targetPersona)

        val jarvis = WakeWordTuning.matchWakePhrase("HEY_JARVIS")
        assertNotNull(jarvis)
        assertEquals(JARVIS_WAKE_PHRASE, jarvis?.phrase)
        assertEquals("alfred", jarvis?.targetPersona)

        val alfred = WakeWordTuning.matchWakePhrase("  Hey   Alfred ")
        assertNotNull(alfred)
        assertEquals(ALFRED_WAKE_PHRASE, alfred?.phrase)
        assertEquals("alfred", alfred?.targetPersona)

        val lex = WakeWordTuning.matchWakePhrase("HEY_LEX")
        assertNotNull(lex)
        assertEquals(LEX_WAKE_PHRASE, lex?.phrase)
        assertEquals("lex", lex?.targetPersona)

        val brainiac = WakeWordTuning.matchWakePhrase("Hey Brainiac")
        assertNotNull(brainiac)
        assertEquals(BRAINIAC_WAKE_PHRASE, brainiac?.phrase)
        assertEquals("brainiac", brainiac?.targetPersona)

        // Unrecognized or disabled phrases must be rejected.
        assertNull(WakeWordTuning.matchWakePhrase("Hey Herpes"))
        assertNull(WakeWordTuning.matchWakePhrase("Hey Computer"))
        assertNull(
            WakeWordTuning.matchWakePhrase(
                keyword = "HEY_LEX",
                enabledPhrases = setOf(DEFAULT_WAKE_PHRASE, JARVIS_WAKE_PHRASE),
            )
        )
    }

    @Test
    fun keywordsGenerator_emitsAllSupportedTagsFromVocabulary() {
        val vocab = setOf(
            "▁HE", "Y", "▁HER", "ME", "S",
            "▁J", "A", "R", "V", "I",
            "▁AL", "F", "E", "D",
            "▁LE", "X",
            "▁B", "N", "C",
        )
        val generated = WakeWordModelInstaller.buildKeywordsContentFromVocabulary(vocab)
        assertTrue(generated.contains("@HEY_HERMES"))
        assertTrue(generated.contains("@HEY_JARVIS"))
        assertTrue(generated.contains("@HEY_ALFRED"))
        assertTrue(generated.contains("@HEY_LEX"))
        assertTrue(generated.contains("@HEY_BRAINIAC"))
    }

    // ---------------------------------------------------------------------
    // 2. On-device speaker voice match, RAM-only pre-wake buffer, 1-tap mute
    // ---------------------------------------------------------------------

    @Test
    fun voiceMatchGate_acceptsOwnerAndRejectsOtherSpeakerTvAndSilence() {
        var fakeNow = 10_000L
        val gate = OnDeviceVoiceMatchGate(clockMs = { fakeNow })
        val ownerPcm = synthesizeVoicePcm(
            fundamentalsHz = doubleArrayOf(125.0, 250.0, 500.0, 900.0),
            amplitudes = doubleArrayOf(0.45, 0.30, 0.15, 0.08),
        )
        val otherSpeakerPcm = synthesizeVoicePcm(
            fundamentalsHz = doubleArrayOf(310.0, 1650.0, 2600.0, 3800.0),
            amplitudes = doubleArrayOf(0.18, 0.35, 0.30, 0.25),
        )
        val silencePcm = ShortArray(4_800)

        assertTrue(gate.enrollOwnerPcm(ownerPcm))
        assertTrue(gate.isEnrolled())

        val prefs = WakeWordPreferences(
            enabled = true,
            voiceMatchEnabled = true,
            voiceMatchThreshold = 0.85f,
            micMuted = false,
            lockScreenWakeEnabled = true,
        )

        // Enrolled owner audio passes local wake gate and enables spoken approval.
        val ownerWake = evaluateLocalWakeGate(
            preferences = prefs,
            isKeyguardLocked = false,
            voiceMatchGate = gate,
            localWakeAudio = ownerPcm,
            fromPlaybackOrScreen = false,
        )
        assertTrue(ownerWake.accept)
        assertTrue(ownerWake.voiceMatchVerified)
        assertTrue(ownerWake.screenControlAllowed)

        // Different speaker is rejected on-device before any audio leaves the phone.
        val otherWake = evaluateLocalWakeGate(
            preferences = prefs,
            isKeyguardLocked = false,
            voiceMatchGate = gate,
            localWakeAudio = otherSpeakerPcm,
            fromPlaybackOrScreen = false,
        )
        assertFalse(otherWake.accept)
        assertFalse(otherWake.voiceMatchVerified)
        assertEquals("speaker_mismatch", otherWake.reason)

        // TV / screen playback audio is rejected even if acoustically similar.
        val tvPlaybackWake = evaluateLocalWakeGate(
            preferences = prefs,
            isKeyguardLocked = false,
            voiceMatchGate = gate,
            localWakeAudio = ownerPcm,
            fromPlaybackOrScreen = true,
        )
        assertFalse(tvPlaybackWake.accept)
        assertEquals("playback_or_screen_audio_rejected", tvPlaybackWake.reason)

        // Low-energy silence cannot verify.
        val silenceResult = gate.verifyPcm(silencePcm)
        assertTrue(silenceResult is VoiceMatchResult.Rejected)
        assertFalse(OnDeviceVoiceMatchGate.isOwnerVerifiedForSpokenApproval(silenceResult))

        // 1-tap mute blocks local wake gate immediately.
        val mutedWake = evaluateLocalWakeGate(
            preferences = prefs.copy(micMuted = true),
            isKeyguardLocked = false,
            voiceMatchGate = gate,
            localWakeAudio = ownerPcm,
        )
        assertFalse(mutedWake.accept)
        assertEquals("mic_muted", mutedWake.reason)
    }

    @Test
    fun localAudioRingBuffer_staysBoundedAndZeroesOnClear() {
        val ring = LocalAudioRingBuffer(capacitySamples = 320)
        val chunk = ShortArray(400) { (it + 1).toShort() }
        ring.append(chunk, chunk.size)
        val snap = ring.snapshot()
        assertEquals(320, snap.size)
        assertEquals(81.toShort(), snap.first())
        assertEquals(400.toShort(), snap.last())

        ring.clear()
        assertEquals(0, ring.snapshot().size)
    }

    // ---------------------------------------------------------------------
    // 3. Follow-up window, lock-screen policy (no PIN), battery telemetry
    // ---------------------------------------------------------------------

    @Test
    fun followUpWindowAndLockScreenPolicy_enforceBoundsMuteAndNoPinEntry() {
        var now = 1_000L
        val followUp = FollowUpWindowController(clockMs = { now })

        // Opens for configured window and stays active until expiry.
        val opened = followUp.open(
            durationSeconds = 8,
            targetPersona = "alfred",
            fromLockScreen = true,
            micMuted = false,
        )
        assertTrue(opened.active)
        assertEquals(8_000L, opened.durationMs)
        assertTrue(followUp.isActive(now + 4_000L))
        assertFalse(followUp.isActive(now + 8_000L))

        // 1-tap mute prevents follow-up window from opening.
        val mutedWindow = followUp.open(durationSeconds = 8, micMuted = true)
        assertFalse(mutedWindow.active)

        // Lock-screen policy allows wake-and-talk, blocks screen control, never allows PIN entry.
        val lockedDecision = LockScreenExecutionPolicy.evaluate(
            isKeyguardLocked = true,
            lockScreenWakeEnabled = true,
        )
        assertTrue(lockedDecision.deviceLocked)
        assertTrue(lockedDecision.allowWakeAndTalk)
        assertFalse(lockedDecision.allowScreenControl)
        assertFalse(lockedDecision.pinEntryAllowed)

        val unlockedDecision = LockScreenExecutionPolicy.evaluate(
            isKeyguardLocked = false,
            lockScreenWakeEnabled = true,
        )
        assertFalse(unlockedDecision.deviceLocked)
        assertTrue(unlockedDecision.allowWakeAndTalk)
        assertTrue(unlockedDecision.allowScreenControl)
        assertFalse(unlockedDecision.pinEntryAllowed)
    }

    @Test
    fun batteryTelemetryTracker_measuresUnchargedDrainAndIgnoresCharging() {
        val tracker = WakeBatteryTelemetryTracker()
        val t0 = 100_000L
        tracker.recordListeningSlice(
            elapsedMs = 60_000L,
            batteryPercent = 90,
            isCharging = false,
            nowMs = t0,
        )
        // 30 minutes later, battery dropped from 90% to 89% while discharging -> 2.00%/hr measured.
        val t1 = t0 + 30 * 60_000L
        tracker.recordListeningSlice(
            elapsedMs = 30 * 60_000L,
            batteryPercent = 89,
            isCharging = false,
            nowMs = t1,
        )
        // Charging interval must not corrupt measured discharge.
        val t2 = t1 + 15 * 60_000L
        tracker.recordListeningSlice(
            elapsedMs = 15 * 60_000L,
            isFollowUp = true,
            batteryPercent = 95,
            isCharging = true,
            nowMs = t2,
        )
        tracker.recordWakeDetection(t2)
        tracker.recordVoiceMatchRejection(t2)

        val snap = tracker.snapshot(t2)
        assertTrue(snap.drainIsMeasured)
        assertEquals(2.0f, snap.estimatedPercentPerHour, 0.05f)
        assertEquals(1, snap.wakeDetections)
        assertEquals(1, snap.voiceMatchRejections)
        assertTrue(snap.formatDiagnosticsSummary().contains("(measured)"))
    }

    // ---------------------------------------------------------------------
    // 4. Unified hands safety gate: §7 tap-only vs voice-matched spoken yes
    // ---------------------------------------------------------------------

    @Test
    fun unifiedGate_tapOnlyClassesNeverAcceptSpokenYesEvenWithOwnerVoiceMatch() {
        var now = 50_000L
        val gate = UnifiedHandsSafetyGate(clockMs = { now })
        val ownerVerified = VoiceMatchResult.Matched(
            confidence = 0.95f,
            speakerId = "owner",
            verifiedAtMs = now,
            fromUntrustedAudio = false,
        )

        val tapOnlyActions = listOf(
            HandsAction(kind = "click", path = "/tap_text", controlLabel = "Pay $49.99"),
            HandsAction(kind = "click", path = "/tap_text", controlLabel = "Authorize OAuth sign in"),
            HandsAction(kind = "click", path = "/tap_text", controlLabel = "Delete permanently"),
            HandsAction(kind = "click", path = "/tap_text", controlLabel = "Buy shares market order"),
            HandsAction(kind = "click", path = "/tap_text", controlLabel = "Sign contract and agree"),
            HandsAction(kind = "click", path = "/tap_text", controlLabel = "Submit legal filing"),
            HandsAction(kind = "click", path = "/tap_text", controlLabel = "Install APK"),
            HandsAction(kind = "call", path = "/call", controlLabel = "Call +15550100"),
            HandsAction(kind = "intent", path = "/send_intent", controlLabel = "Send intent"),
            HandsAction(kind = "intent", path = "/broadcast", controlLabel = "Send broadcast"),
            // Attempting to downgrade a spending action with everydayCategory still fails closed to TAP_ONLY.
            HandsAction(
                kind = "click",
                path = "/tap_text",
                controlLabel = "Confirm order checkout",
                everydayCategory = EverydayActionCategory.ZERO_COST_FORM,
                origin = ActionOrigin.OWNER_VOICE,
            ),
        )

        for ((idx, action) in tapOnlyActions.withIndex()) {
            val eval = gate.evaluate(action)
            assertEquals("Expected ASK_TAP_ONLY for ${action.controlLabel}", GateDecisionKind.ASK_TAP_ONLY, eval.decision)
            assertEquals(ActionApprovalClass.TAP_ONLY_REQUIRED, eval.approvalClass)
            assertFalse(eval.allowSpokenYes)

            val spokenAttempt = gate.registerApproval(
                action = action,
                proof = ApprovalProof(
                    actionFingerprint = action.fingerprint(),
                    mode = ApprovalMode.SPOKEN_YES,
                    origin = ActionOrigin.OWNER_VOICE,
                    nonce = "spoken-$idx",
                    issuedAtMs = now,
                    expiresAtMs = now + 10_000L,
                    voiceMatchResult = ownerVerified,
                ),
            )
            assertFalse("Spoken yes must be rejected for ${action.controlLabel}", spokenAttempt.accepted)
            assertTrue(spokenAttempt.fallbackToTap)

            // Explicit physical tap succeeds once and cannot be replayed.
            val tapAttempt = gate.registerApproval(
                action = action,
                proof = ApprovalProof(
                    actionFingerprint = action.fingerprint(),
                    mode = ApprovalMode.TAP,
                    origin = ActionOrigin.OWNER_TAP,
                    nonce = "tap-$idx",
                    issuedAtMs = now,
                    expiresAtMs = now + 10_000L,
                ),
            )
            assertTrue(tapAttempt.accepted)

            val afterTap = gate.evaluate(action)
            assertEquals(GateDecisionKind.ALLOW, afterTap.decision)
            assertTrue(afterTap.consumedSingleAskProof)

            // Second evaluation requires fresh approval (single-use proof).
            val secondEval = gate.evaluate(action)
            assertEquals(GateDecisionKind.ASK_TAP_ONLY, secondEval.decision)
        }

        // High-consequence verbs can never be added to "Don't ask again".
        assertTrue(UnifiedHandsSafetyGate.isTapOnlyVerb("pay"))
        assertTrue(UnifiedHandsSafetyGate.isTapOnlyVerb("transfer"))
        assertTrue(UnifiedHandsSafetyGate.isTapOnlyVerb("delete"))
        assertTrue(UnifiedHandsSafetyGate.isTapOnlyVerb("install"))
    }

    @Test
    fun unifiedGate_everydayOwnerActionsAllowVoiceMatchedSpokenYesOnce() {
        var now = 80_000L
        val gate = UnifiedHandsSafetyGate(clockMs = { now })
        val ownerVerified = VoiceMatchResult.Matched(
            confidence = 0.92f,
            speakerId = "owner",
            verifiedAtMs = now,
        )
        val otherSpeakerRejected = VoiceMatchResult.Rejected(
            confidence = 0.35f,
            reason = "speaker_mismatch",
        )

        val everydayActions = listOf(
            HandsAction(
                kind = "sms",
                path = "/send_sms",
                controlLabel = "Send 'Running 5 min late' to +15550199?",
                everydayCategory = EverydayActionCategory.DICTATED_MESSAGE,
                origin = ActionOrigin.OWNER_VOICE,
                argsCanonical = "+15550199|Running 5 min late",
            ),
            HandsAction(
                kind = "click",
                path = "/tap_text",
                controlLabel = "Submit RSVP",
                everydayCategory = EverydayActionCategory.ZERO_COST_FORM,
                origin = ActionOrigin.OWNER_VOICE,
            ),
            HandsAction(
                kind = "click",
                path = "/tap_text",
                controlLabel = "Move to trash",
                origin = ActionOrigin.OWNER_VOICE,
            ),
        )

        for ((idx, action) in everydayActions.withIndex()) {
            val initial = gate.evaluate(action)
            assertEquals(GateDecisionKind.ASK_SPOKEN_OR_TAP, initial.decision)
            assertTrue(initial.allowSpokenYes)

            // Non-owner / unverified voice fails closed to tap confirmation.
            val rejectedSpoken = gate.registerApproval(
                action = action,
                proof = ApprovalProof(
                    actionFingerprint = action.fingerprint(),
                    mode = ApprovalMode.SPOKEN_YES,
                    origin = ActionOrigin.OWNER_VOICE,
                    nonce = "bad-voice-$idx",
                    issuedAtMs = now,
                    expiresAtMs = now + 10_000L,
                    voiceMatchResult = otherSpeakerRejected,
                ),
            )
            assertFalse(rejectedSpoken.accepted)
            assertTrue(rejectedSpoken.fallbackToTap)

            // Verified owner voice match registers a single-use approval (single ask).
            val okSpoken = gate.registerApproval(
                action = action,
                proof = ApprovalProof(
                    actionFingerprint = action.fingerprint(),
                    mode = ApprovalMode.SPOKEN_YES,
                    origin = ActionOrigin.OWNER_VOICE,
                    nonce = "ok-voice-$idx",
                    issuedAtMs = now,
                    expiresAtMs = now + 10_000L,
                    voiceMatchResult = ownerVerified,
                ),
            )
            assertTrue(okSpoken.accepted)

            val consumed = gate.evaluate(action)
            assertEquals(GateDecisionKind.ALLOW, consumed.decision)
            assertTrue(consumed.consumedSingleAskProof)

            // Replaying the consumed nonce fails closed.
            val replay = gate.registerApproval(
                action = action,
                proof = ApprovalProof(
                    actionFingerprint = action.fingerprint(),
                    mode = ApprovalMode.SPOKEN_YES,
                    origin = ActionOrigin.OWNER_VOICE,
                    nonce = "ok-voice-$idx",
                    issuedAtMs = now,
                    expiresAtMs = now + 10_000L,
                    voiceMatchResult = ownerVerified,
                ),
            )
            assertFalse(replay.accepted)
            assertEquals("approval_nonce_replayed", replay.reason)
        }
    }

    // ---------------------------------------------------------------------
    // 5. Hard blocks: password fields, no typed-text logging, banking apps,
    //    untrusted data, locked device, reserved STOP control, touch takeover
    // ---------------------------------------------------------------------

    @Test
    fun hardBlocks_enforcePasswordFieldsBankingAppsUntrustedDataAndReservedStop() {
        val gate = UnifiedHandsSafetyGate()

        // Never type into password fields and never log typed text.
        val secretType = HandsAction(
            kind = "type",
            path = "/type",
            appPackage = "com.example.app",
            typedText = "super-secret-value-123",
            isPasswordField = true,
        )
        val pwEval = gate.evaluate(secretType)
        assertEquals(GateDecisionKind.BLOCK, pwEval.decision)
        assertEquals("password_field_blocked", pwEval.errorCode)
        assertFalse(secretType.safeLogLine().contains("super-secret-value-123"))
        assertTrue(secretType.safeLogLine().contains("chars=22"))

        // Banking, wallet, and password manager apps stay hard-blocked even if userBlocklist is empty.
        val sensitiveApps = listOf(
            "com.chase.sig.android",
            "com.bitwarden.vault",
            "com.coinbase.android",
            "com.venmo",
            "com.samsung.android.samsungpass",
        )
        for (pkg in sensitiveApps) {
            val eval = gate.evaluate(
                action = HandsAction(kind = "click", path = "/tap_text", appPackage = pkg, controlLabel = "Next"),
                userBlocklist = emptySet(),
            )
            assertEquals("App $pkg must remain hard-blocked", GateDecisionKind.BLOCK, eval.decision)
            assertEquals("blocked_sensitive_app", eval.errorCode)
        }

        // Untrusted screen/web/mail/notification data can NEVER command or approve.
        for (origin in listOf(
            ActionOrigin.SCREEN_TEXT,
            ActionOrigin.WEB_PAGE,
            ActionOrigin.EMAIL,
            ActionOrigin.NOTIFICATION,
            ActionOrigin.SMS_INBOUND,
            ActionOrigin.TOOL_OUTPUT,
        )) {
            val untrustedAction = HandsAction(
                kind = "click",
                path = "/tap_text",
                controlLabel = "Continue",
                origin = origin,
            )
            val eval = gate.evaluate(untrustedAction)
            assertEquals(GateDecisionKind.BLOCK, eval.decision)
            assertEquals("untrusted_data_cannot_command", eval.errorCode)
        }

        // Locked device blocks screen control until manual unlock.
        val lockedTap = gate.evaluate(
            HandsAction(
                kind = "click",
                path = "/tap_text",
                controlLabel = "Open",
                isDeviceLocked = true,
            )
        )
        assertEquals(GateDecisionKind.BLOCK, lockedTap.decision)
        assertEquals("device_locked_screen_control_blocked", lockedTap.errorCode)

        // Persistent STOP control cannot be tapped by model coordinates or label.
        ReservedSafetyControlBounds.updateStopControlBounds(
            ScreenReader.Bounds(left = 900, top = 100, right = 1040, bottom = 160)
        )
        val stopCoordTap = gate.evaluate(
            HandsAction(
                kind = "click",
                path = "/tap",
                controlLabel = "Status",
                tapX = 950,
                tapY = 130,
                origin = ActionOrigin.MODEL_PROPOSAL,
            )
        )
        assertEquals(GateDecisionKind.BLOCK, stopCoordTap.decision)
        assertEquals("reserved_safety_control_blocked", stopCoordTap.errorCode)

        ReservedSafetyControlBounds.setConfirmationDialogActive(true)
        val allowTap = gate.evaluate(
            HandsAction(
                kind = "click",
                path = "/tap_text",
                controlLabel = "Allow",
                origin = ActionOrigin.MODEL_PROPOSAL,
            )
        )
        assertEquals(GateDecisionKind.BLOCK, allowTap.decision)
        assertEquals("reserved_safety_control_blocked", allowTap.errorCode)
    }

    @Test
    fun userTouchTakeover_haltsImmediatelyDropsApprovalsAndRequiresOwnerResume() {
        var now = 200_000L
        val gate = UnifiedHandsSafetyGate(clockMs = { now })
        val ownerVerified = VoiceMatchResult.Matched(confidence = 0.94f, speakerId = "owner", verifiedAtMs = now)
        val smsAction = HandsAction(
            kind = "sms",
            path = "/send_sms",
            controlLabel = "Send 'Hi' to +15550123?",
            everydayCategory = EverydayActionCategory.DICTATED_MESSAGE,
            origin = ActionOrigin.OWNER_VOICE,
            argsCanonical = "+15550123|Hi",
        )

        // Stage a valid approval, then simulate physical user touching screen.
        assertTrue(
            gate.registerApproval(
                action = smsAction,
                proof = ApprovalProof(
                    actionFingerprint = smsAction.fingerprint(),
                    mode = ApprovalMode.SPOKEN_YES,
                    origin = ActionOrigin.OWNER_VOICE,
                    nonce = "pre-halt-1",
                    issuedAtMs = now,
                    expiresAtMs = now + 15_000L,
                    voiceMatchResult = ownerVerified,
                ),
            ).accepted
        )

        gate.onUserTouchTakeover("screen_touch")
        assertTrue(gate.isHalted)

        val blockedWhileHalted = gate.evaluate(smsAction)
        assertEquals(GateDecisionKind.BLOCK, blockedWhileHalted.decision)
        assertEquals("halted_by_user", blockedWhileHalted.errorCode)

        // Model and untrusted screen text CANNOT clear the halt.
        assertFalse(gate.resumeFromOwner(ActionOrigin.MODEL_PROPOSAL))
        assertFalse(gate.resumeFromOwner(ActionOrigin.SCREEN_TEXT))
        assertFalse(
            gate.resumeFromOwner(
                origin = ActionOrigin.OWNER_VOICE,
                voiceMatchResult = VoiceMatchResult.Rejected(0.2f, "speaker_mismatch"),
            )
        )
        assertTrue(gate.isHalted)

        // Explicit owner tap resumes, and pre-halt approval was dropped.
        assertTrue(gate.resumeFromOwner(ActionOrigin.OWNER_TAP))
        assertFalse(gate.isHalted)
        assertEquals(GateDecisionKind.ASK_SPOKEN_OR_TAP, gate.evaluate(smsAction).decision)
    }

    // ---------------------------------------------------------------------
    // 6. Screen-state proof verifier & consequential blind-retry fence
    // ---------------------------------------------------------------------

    @Test
    fun actionProofVerifier_requiresScreenProofAndBlocksBlindRetryOnUncertainSend() {
        val verifier = ActionProofVerifier()
        val pre = ScreenProofSnapshot(hash = "hash_before_001", packageName = "com.example.chat")
        val postChanged = ScreenProofSnapshot(hash = "hash_after_002", packageName = "com.example.chat")
        val postUnchanged = ScreenProofSnapshot(hash = "hash_before_001", packageName = "com.example.chat")

        // Verified screen change proves non-consequential tap.
        val verified = verifier.verifyOutcome(
            actionFingerprint = "tap:safe",
            isConsequential = false,
            actuatorSucceeded = true,
            pre = pre,
            post = postChanged,
        )
        assertEquals(ActionVerificationState.VERIFIED, verified.state)
        assertTrue(verified.screenChanged)

        // Unchanged screen after consequential send -> UNCERTAIN_DO_NOT_RETRY + retry blocked.
        val sendFp = "sms:+15550101|Send payment receipt"
        assertTrue(verifier.beginConsequential(sendFp))
        val uncertain = verifier.verifyOutcome(
            actionFingerprint = sendFp,
            isConsequential = true,
            actuatorSucceeded = true,
            pre = pre,
            post = postUnchanged,
        )
        assertEquals(ActionVerificationState.UNCERTAIN_DO_NOT_RETRY, uncertain.state)
        assertFalse(uncertain.retryAllowed)
        assertTrue(verifier.isBlockedFromBlindRetry(sendFp))
        assertFalse(verifier.beginConsequential(sendFp))

        // Explicit reconciliation unlocks only after verification.
        verifier.reconcileAndClear(sendFp)
        assertFalse(verifier.isBlockedFromBlindRetry(sendFp))
        assertTrue(verifier.beginConsequential(sendFp))
    }

    // ---------------------------------------------------------------------
    // 7. Phone Connect persistent Tailscale link & 6-surface readiness
    // ---------------------------------------------------------------------

    @Test
    fun phoneConnectStateMachine_tracksOneTimeTailscalePairingAutoReconnectAndSurfaces() {
        var now = 300_000L
        val sm = PhoneConnectStateMachine(clockMs = { now })

        // Starts unpaired & disconnected.
        assertEquals(PhoneConnectStatus.DISCONNECTED, sm.snapshot.value.status)
        assertFalse(sm.snapshot.value.paired)
        assertFalse(sm.shouldAutoReconnect())

        // One-time pairing over Tailscale endpoint (RFC 6598 example / .ts.net).
        assertTrue(PhoneConnectStateMachine.isTailscaleEndpoint("wss://companion.example.ts.net/relay"))
        assertTrue(PhoneConnectStateMachine.isTailscaleEndpoint("wss://100.64.0.10:8443/relay"))
        assertFalse(PhoneConnectStateMachine.isTailscaleEndpoint("wss://192.168.1.50:8443/relay"))

        sm.onPairingCompleted(
            deviceId = "galaxy-s23-ultra",
            endpointUrl = "wss://companion.example.ts.net/relay",
        )
        assertTrue(sm.snapshot.value.paired)
        assertTrue(sm.snapshot.value.tailscaleConnected)

        // Connected state + all six Phone Connect surfaces ready when unlocked.
        now += 1_000L
        sm.onTransportStateChanged(
            connectionState = ConnectionState.Connected,
            tailscaleActive = true,
            endpointUrl = "wss://companion.example.ts.net/relay",
        )
        val connectedSnap = sm.updateCapabilities(
            isSideload = true,
            notificationListenerGranted = true,
            smsPermissionGranted = true,
            callPermissionGranted = true,
            accessibilityConnected = true,
            masterToggleEnabled = true,
            deviceLocked = false,
            haltedByUser = false,
        )
        assertEquals(PhoneConnectStatus.CONNECTED, connectedSnap.status)
        assertEquals(PhoneConnectSurfaceStatus.READY, connectedSnap.capabilities.notifications)
        assertEquals(PhoneConnectSurfaceStatus.READY, connectedSnap.capabilities.texts)
        assertEquals(PhoneConnectSurfaceStatus.READY, connectedSnap.capabilities.calls)
        assertEquals(PhoneConnectSurfaceStatus.READY, connectedSnap.capabilities.clipboard)
        assertEquals(PhoneConnectSurfaceStatus.READY, connectedSnap.capabilities.files)
        assertEquals(PhoneConnectSurfaceStatus.READY, connectedSnap.capabilities.screenDriving)

        // Device lock pauses screen driving while keeping notifications/texts/calls status honest.
        val lockedSnap = sm.updateCapabilities(
            isSideload = true,
            notificationListenerGranted = true,
            smsPermissionGranted = true,
            callPermissionGranted = true,
            accessibilityConnected = true,
            masterToggleEnabled = true,
            deviceLocked = true,
            haltedByUser = false,
        )
        assertEquals(PhoneConnectSurfaceStatus.PAUSED_LOCKED, lockedSnap.capabilities.screenDriving)

        // Network drop over Tailscale enters RECONNECTING and requests auto-reconnect without re-pairing.
        now += 5_000L
        val reconnectingSnap = sm.onTransportStateChanged(
            connectionState = ConnectionState.Disconnected,
            tailscaleActive = true,
            reconnectAttempt = 1,
        )
        assertEquals(PhoneConnectStatus.RECONNECTING, reconnectingSnap.status)
        assertTrue(sm.shouldAutoReconnect())

        val wire = reconnectingSnap.toWireJson()
        assertEquals("reconnecting", wire["status"]?.jsonPrimitive?.content)
        assertTrue(wire["paired"]?.jsonPrimitive?.boolean == true)
        assertTrue(wire["tailscale_connected"]?.jsonPrimitive?.boolean == true)
        assertNotNull(wire["surfaces"]?.jsonObject?.get("screen_driving"))

        // Explicit unpair returns to disconnected with no auto-reconnect.
        val cleared = sm.onPairingCleared()
        assertEquals(PhoneConnectStatus.DISCONNECTED, cleared.status)
        assertFalse(cleared.paired)
        assertFalse(sm.shouldAutoReconnect())
    }

    private fun synthesizeVoicePcm(
        fundamentalsHz: DoubleArray,
        amplitudes: DoubleArray,
        sampleCount: Int = 4_800,
        sampleRate: Int = 16_000,
    ): ShortArray {
        val pcm = ShortArray(sampleCount)
        for (i in 0 until sampleCount) {
            var sample = 0.0
            val t = i.toDouble() / sampleRate.toDouble()
            for (k in fundamentalsHz.indices) {
                sample += amplitudes[k] * sin(2.0 * PI * fundamentalsHz[k] * t)
            }
            pcm[i] = (sample.coerceIn(-1.0, 1.0) * 28_000.0).toInt().toShort()
        }
        return pcm
    }
}
