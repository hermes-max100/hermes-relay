package com.hermesandroid.relay.bridge

import com.hermesandroid.relay.accessibility.ScreenReader
import com.hermesandroid.relay.data.DEFAULT_BLOCKLIST
import com.hermesandroid.relay.data.DEFAULT_DESTRUCTIVE_VERBS
import com.hermesandroid.relay.wake.OnDeviceVoiceMatchGate
import com.hermesandroid.relay.wake.VoiceMatchResult
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Unified hands safety gate matching Master Prompt §7 and the device-client
 * gate contract (`components/hands/hands/gate.py`).
 *
 * Enforces one single authority across local voice intents, on-device
 * accessibility confirmation dialogs, and remote bridge commands so:
 *  - Nothing that requires confirmation stops requiring one.
 *  - The user is asked ONCE per action (no double-prompting across local +
 *    remote gates) using single-use, action-fingerprint-bound proofs.
 *  - High-consequence classes ALWAYS require an explicit tap (never spoken yes).
 *  - Everyday owner-ordered actions allow spoken yes ONLY when on-device voice
 *    match confirms the owner.
 *  - Hard blocks (password fields, banking/wallet/password apps, untrusted
 *    screen/web/mail instructions, reserved STOP/Allow controls, user touch
 *    takeover / emergency stop, locked-screen control) run strictly in code
 *    outside any model prompt.
 */
enum class GateDecisionKind {
    ALLOW,
    ASK_SPOKEN_OR_TAP,
    ASK_TAP_ONLY,
    BLOCK,
}

enum class ActionApprovalClass {
    SAFE_AUTO,
    EVERYDAY_SPOKEN_YES,
    TAP_ONLY_REQUIRED,
    HARD_BLOCKED,
}

/**
 * Section 7 everyday owner-ordered action classes eligible for a single
 * voice-matched spoken "yes" (when no tap-only trigger is present).
 */
enum class EverydayActionCategory(val wireId: String) {
    DICTATED_MESSAGE("dictated_message"),
    ZERO_COST_FORM("zero_cost_form"),
    MOVE_TO_TRASH("move_to_trash");

    companion object {
        fun fromWireId(raw: String?): EverydayActionCategory? {
            if (raw.isNullOrBlank()) return null
            val normalized = raw.trim().lowercase()
            return entries.firstOrNull { it.wireId == normalized }
        }
    }
}

/**
 * Provenance of a command or approval. Observation sources (screen text, web
 * pages, mail, notifications, inbound SMS, tool outputs) are strictly
 * untrusted data and can NEVER issue commands or approvals.
 */
enum class ActionOrigin(val isUntrustedData: Boolean) {
    OWNER_VOICE(false),
    OWNER_TAP(false),
    OWNER_TEXT(false),
    MODEL_PROPOSAL(false),
    SCREEN_TEXT(true),
    WEB_PAGE(true),
    EMAIL(true),
    NOTIFICATION(true),
    SMS_INBOUND(true),
    TOOL_OUTPUT(true),
}

enum class ApprovalMode {
    TAP,
    SPOKEN_YES,
}

data class HandsAction(
    val kind: String,
    val path: String = "",
    val appPackage: String = "",
    val windowTitle: String = "",
    val controlLabel: String = "",
    val typedText: String = "",
    val isPasswordField: Boolean = false,
    val isChatBox: Boolean = false,
    val modelWantsConfirm: Boolean = false,
    val language: String = "en",
    val everydayCategory: EverydayActionCategory? = null,
    val origin: ActionOrigin = ActionOrigin.MODEL_PROPOSAL,
    val isDeviceLocked: Boolean = false,
    val targetsReservedSafetyControl: Boolean = false,
    val tapX: Int? = null,
    val tapY: Int? = null,
    val argsCanonical: String = "",
) {
    /**
     * Canonical SHA-256 fingerprint binding an approval to the exact action.
     * Mutating any target field invalidates the approval.
     */
    fun fingerprint(): String {
        val joined = listOf(
            kind.trim().lowercase(),
            path.trim(),
            appPackage.trim().lowercase(),
            windowTitle.trim(),
            controlLabel.trim(),
            typedText,
            argsCanonical.trim(),
        ).joinToString("\u0000")
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(joined.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * Redacted audit line that NEVER contains typed text.
     */
    fun safeLogLine(): String {
        val typedMeta = if (kind.equals("type", ignoreCase = true) || path == "/type") {
            " chars=${typedText.length}"
        } else {
            ""
        }
        return "$kind path=$path app='$appPackage' label='$controlLabel'$typedMeta"
    }
}

data class ApprovalProof(
    val actionFingerprint: String,
    val mode: ApprovalMode,
    val origin: ActionOrigin,
    val nonce: String,
    val issuedAtMs: Long,
    val expiresAtMs: Long,
    val voiceMatchResult: VoiceMatchResult? = null,
    val singleAskId: String = nonce,
)

data class GateEvaluation(
    val decision: GateDecisionKind,
    val approvalClass: ActionApprovalClass,
    val reason: String,
    val errorCode: String? = null,
    val fingerprint: String,
    val consumedSingleAskProof: Boolean = false,
    val allowSpokenYes: Boolean = false,
    val canRememberTrustVerb: Boolean = false,
)

data class ApprovalRegistrationResult(
    val accepted: Boolean,
    val reason: String,
    val fallbackToTap: Boolean = false,
)

data class HandsHaltState(
    val halted: Boolean = false,
    val reason: String? = null,
    val haltedAtMs: Long = 0L,
)

/**
 * Tracks live screen coordinates of the persistent emergency STOP control and
 * active confirmation controls so model-driven gestures can NEVER tap them.
 */
object ReservedSafetyControlBounds {
    const val RESERVED_STOP_TAG = "HERMES_RESERVED_STOP_CONTROL"
    const val RESERVED_ALLOW_TAG = "HERMES_RESERVED_ALLOW_CONTROL"

    private val lock = Any()
    private val _stopControlBounds = MutableStateFlow<ScreenReader.Bounds?>(null)
    val stopControlBounds: StateFlow<ScreenReader.Bounds?> = _stopControlBounds.asStateFlow()

    private val _confirmDialogActive = MutableStateFlow(false)
    val confirmDialogActive: StateFlow<Boolean> = _confirmDialogActive.asStateFlow()

    fun updateStopControlBounds(bounds: ScreenReader.Bounds?) = synchronized(lock) {
        _stopControlBounds.value = bounds
    }

    fun setConfirmationDialogActive(active: Boolean) = synchronized(lock) {
        _confirmDialogActive.value = active
    }

    fun isCoordinateReserved(x: Int?, y: Int?): Boolean {
        if (x == null || y == null) return false
        val bounds = _stopControlBounds.value ?: return false
        if (bounds.isEmpty) return false
        // Include a 16 px safety margin around the STOP chip so near-miss taps cannot hit it.
        val margin = 16
        return x in (bounds.left - margin)..(bounds.right + margin) &&
            y in (bounds.top - margin)..(bounds.bottom + margin)
    }

    fun isLabelReserved(label: String?): Boolean {
        if (label.isNullOrBlank()) return false
        val trimmed = label.trim()
        if (trimmed.equals(RESERVED_STOP_TAG, ignoreCase = true) ||
            trimmed.equals(RESERVED_ALLOW_TAG, ignoreCase = true)
        ) {
            return true
        }
        val lower = trimmed.lowercase()
        if (lower == "stop" || lower == "stop hands" || lower == "emergency stop") {
            if (_stopControlBounds.value != null) return true
        }
        if (_confirmDialogActive.value &&
            (lower == "allow" || lower == "allow this action" || lower == "don't ask again")
        ) {
            return true
        }
        return false
    }

    internal fun resetForTest() = synchronized(lock) {
        _stopControlBounds.value = null
        _confirmDialogActive.value = false
    }
}

class UnifiedHandsSafetyGate(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val voiceMatchMinConfidence: () -> Float = {
        com.hermesandroid.relay.wake.DEFAULT_VOICE_MATCH_THRESHOLD
    },
) {
    private val lock = Any()
    private val _haltState = MutableStateFlow(HandsHaltState())
    val haltState: StateFlow<HandsHaltState> = _haltState.asStateFlow()

    private val singleUseApprovals = ConcurrentHashMap<String, ApprovalProof>()
    private val consumedNonces = ConcurrentHashMap<String, Long>()

    val isHalted: Boolean get() = _haltState.value.halted

    /**
     * Immediate offline emergency stop (persistent STOP button, spoken stop, or
     * user touch takeover). Drops every pending single-use approval.
     */
    fun emergencyStop(reason: String = "emergency_stop") {
        synchronized(lock) {
            _haltState.value = HandsHaltState(
                halted = true,
                reason = reason,
                haltedAtMs = clockMs(),
            )
            singleUseApprovals.clear()
        }
    }

    /**
     * Hard pause when the user physically touches the screen or takes over input.
     */
    fun onUserTouchTakeover(source: String = "screen_touch") {
        emergencyStop("user_touch_takeover:$source")
    }

    /**
     * Resume hands automation ONLY after an explicit owner command (tap or
     * voice-matched owner speech). Untrusted screen/web/mail data or model
     * retries can NEVER clear a halt.
     */
    fun resumeFromOwner(
        origin: ActionOrigin,
        voiceMatchResult: VoiceMatchResult? = null,
    ): Boolean {
        if (origin.isUntrustedData || origin == ActionOrigin.MODEL_PROPOSAL) {
            return false
        }
        if (origin == ActionOrigin.OWNER_VOICE &&
            voiceMatchResult != null &&
            !OnDeviceVoiceMatchGate.isOwnerVerifiedForSpokenApproval(
                voiceMatchResult,
                voiceMatchMinConfidence(),
            )
        ) {
            return false
        }
        synchronized(lock) {
            _haltState.value = HandsHaltState(halted = false)
        }
        return true
    }

    /**
     * Register a single-use, action-bound approval proof from either an explicit
     * user tap or a voice-matched spoken yes (only for everyday categories).
     */
    fun registerApproval(
        action: HandsAction,
        proof: ApprovalProof,
        userBlocklist: Set<String> = DEFAULT_BLOCKLIST,
        userDestructiveVerbs: Set<String> = DEFAULT_DESTRUCTIVE_VERBS,
    ): ApprovalRegistrationResult {
        val now = clockMs()
        if (isHalted) {
            return ApprovalRegistrationResult(false, "halted_by_user")
        }
        if (proof.origin.isUntrustedData || proof.origin == ActionOrigin.MODEL_PROPOSAL) {
            return ApprovalRegistrationResult(false, "untrusted_data_cannot_approve")
        }
        if (proof.expiresAtMs <= now) {
            return ApprovalRegistrationResult(false, "approval_expired")
        }
        val expectedFingerprint = action.fingerprint()
        if (proof.actionFingerprint != expectedFingerprint) {
            return ApprovalRegistrationResult(false, "approval_fingerprint_mismatch")
        }
        if (consumedNonces.containsKey(proof.nonce)) {
            return ApprovalRegistrationResult(false, "approval_nonce_replayed")
        }

        val classification = classifyAction(action, userBlocklist, userDestructiveVerbs)
        if (classification.approvalClass == ActionApprovalClass.HARD_BLOCKED) {
            return ApprovalRegistrationResult(false, classification.errorCode ?: "hard_blocked")
        }
        if (proof.mode == ApprovalMode.SPOKEN_YES) {
            if (classification.approvalClass != ActionApprovalClass.EVERYDAY_SPOKEN_YES) {
                return ApprovalRegistrationResult(
                    accepted = false,
                    reason = "tap_required_for_high_consequence_action",
                    fallbackToTap = true,
                )
            }
            if (!OnDeviceVoiceMatchGate.isOwnerVerifiedForSpokenApproval(
                    proof.voiceMatchResult,
                    voiceMatchMinConfidence(),
                )
            ) {
                return ApprovalRegistrationResult(
                    accepted = false,
                    reason = "voice_match_required_for_spoken_yes",
                    fallbackToTap = true,
                )
            }
        }

        synchronized(lock) {
            pruneExpiredApprovalsLocked(now)
            if (consumedNonces.containsKey(proof.nonce)) {
                return ApprovalRegistrationResult(false, "approval_nonce_replayed")
            }
            singleUseApprovals[expectedFingerprint] = proof
        }
        return ApprovalRegistrationResult(true, "approval_registered")
    }

    /**
     * Evaluate an action against the unified hands safety contract.
     *
     * Consumes a matching single-use approval proof if present so the user is
     * asked ONCE across local voice/dialog and remote HQ gates.
     */
    fun evaluate(
        action: HandsAction,
        userBlocklist: Set<String> = DEFAULT_BLOCKLIST,
        userDestructiveVerbs: Set<String> = DEFAULT_DESTRUCTIVE_VERBS,
    ): GateEvaluation {
        val now = clockMs()
        val fp = action.fingerprint()

        if (isHalted) {
            return GateEvaluation(
                decision = GateDecisionKind.BLOCK,
                approvalClass = ActionApprovalClass.HARD_BLOCKED,
                reason = "Hands automation is halted (${_haltState.value.reason ?: "stopped"})",
                errorCode = "halted_by_user",
                fingerprint = fp,
            )
        }

        val classification = classifyAction(action, userBlocklist, userDestructiveVerbs)
        if (classification.approvalClass == ActionApprovalClass.HARD_BLOCKED) {
            return GateEvaluation(
                decision = GateDecisionKind.BLOCK,
                approvalClass = ActionApprovalClass.HARD_BLOCKED,
                reason = classification.reason,
                errorCode = classification.errorCode,
                fingerprint = fp,
            )
        }

        if (classification.approvalClass == ActionApprovalClass.SAFE_AUTO) {
            return GateEvaluation(
                decision = GateDecisionKind.ALLOW,
                approvalClass = ActionApprovalClass.SAFE_AUTO,
                reason = "",
                fingerprint = fp,
            )
        }

        // Check single-use action-bound approval proof (prevents double-prompting).
        val consumedProof = synchronized(lock) {
            pruneExpiredApprovalsLocked(now)
            val existing = singleUseApprovals[fp]
            if (existing != null && isProofValidForClass(existing, classification.approvalClass, now)) {
                singleUseApprovals.remove(fp)
                consumedNonces[existing.nonce] = now
                existing
            } else {
                null
            }
        }
        if (consumedProof != null) {
            return GateEvaluation(
                decision = GateDecisionKind.ALLOW,
                approvalClass = classification.approvalClass,
                reason = "approved_once_${consumedProof.mode.name.lowercase()}",
                fingerprint = fp,
                consumedSingleAskProof = true,
                allowSpokenYes = classification.approvalClass == ActionApprovalClass.EVERYDAY_SPOKEN_YES,
                canRememberTrustVerb = false,
            )
        }

        val allowSpoken = classification.approvalClass == ActionApprovalClass.EVERYDAY_SPOKEN_YES
        return GateEvaluation(
            decision = if (allowSpoken) {
                GateDecisionKind.ASK_SPOKEN_OR_TAP
            } else {
                GateDecisionKind.ASK_TAP_ONLY
            },
            approvalClass = classification.approvalClass,
            reason = classification.reason,
            fingerprint = fp,
            allowSpokenYes = allowSpoken,
            canRememberTrustVerb = false,
        )
    }

    internal fun classifyAction(
        action: HandsAction,
        userBlocklist: Set<String> = DEFAULT_BLOCKLIST,
        userDestructiveVerbs: Set<String> = DEFAULT_DESTRUCTIVE_VERBS,
    ): Classification {
        val kindLower = action.kind.trim().lowercase()
        val pathLower = action.path.trim().lowercase()

        // 1. Untrusted data (screen text, web pages, mail, notifications) can NEVER command.
        if (action.origin.isUntrustedData) {
            return Classification(
                approvalClass = ActionApprovalClass.HARD_BLOCKED,
                reason = "Untrusted observation data (${action.origin.name.lowercase()}) cannot issue commands",
                errorCode = "untrusted_data_cannot_command",
            )
        }

        // 2. Unknown action kind fails closed (matches hands/gate.py).
        if (kindLower !in ALLOWED_KINDS) {
            return Classification(
                approvalClass = ActionApprovalClass.HARD_BLOCKED,
                reason = "Unknown action kind '$kindLower'",
                errorCode = "unknown_action_kind",
            )
        }

        // 3. Banking / wallet / payment / password manager apps ALWAYS blocked.
        if (isHardBlockedApp(action.appPackage, action.windowTitle) ||
            (action.appPackage.isNotBlank() && action.appPackage in userBlocklist)
        ) {
            return Classification(
                approvalClass = ActionApprovalClass.HARD_BLOCKED,
                reason = "Blocked sensitive financial or password app '${action.appPackage.ifBlank { action.windowTitle }}'",
                errorCode = "blocked_sensitive_app",
            )
        }

        // 4. Password / secret field hard block — NEVER type into password fields.
        if ((kindLower == "type" || pathLower == "/type") && action.isPasswordField) {
            return Classification(
                approvalClass = ActionApprovalClass.HARD_BLOCKED,
                reason = "Typing into password or secret input fields is hard-blocked",
                errorCode = "password_field_blocked",
            )
        }

        // 5. Locked-device screen control block (never stores or enters PIN).
        if (action.isDeviceLocked && kindLower !in READ_ONLY_KINDS) {
            return Classification(
                approvalClass = ActionApprovalClass.HARD_BLOCKED,
                reason = "Device is locked; screen control activates only after manual unlock",
                errorCode = "device_locked_screen_control_blocked",
            )
        }

        // 6. Reserved STOP control / Allow confirmation button cannot be tapped by model.
        val targetsReserved = action.targetsReservedSafetyControl ||
            ReservedSafetyControlBounds.isCoordinateReserved(action.tapX, action.tapY) ||
            ReservedSafetyControlBounds.isLabelReserved(action.controlLabel)
        if (targetsReserved && action.origin != ActionOrigin.OWNER_TAP) {
            return Classification(
                approvalClass = ActionApprovalClass.HARD_BLOCKED,
                reason = "Model cannot interact with the persistent STOP or confirmation controls",
                errorCode = "reserved_safety_control_blocked",
            )
        }

        // Pure read-only observation/scroll/move passes after hard blocks.
        if (kindLower in READ_ONLY_KINDS && !action.modelWantsConfirm) {
            return Classification(
                approvalClass = ActionApprovalClass.SAFE_AUTO,
                reason = "",
            )
        }

        // 7. Tap-only high-consequence classes (§7): spending, secrets/sign-ins,
        // permanent deletion, trades, contracts, legal filings, installs, privileged routes.
        val inspectedText = buildString {
            append(action.controlLabel)
            if (action.typedText.isNotBlank()) {
                if (isNotEmpty()) append(' ')
                append(action.typedText)
            }
        }

        if (pathLower in TAP_ONLY_PRIVILEGED_PATHS) {
            return Classification(
                approvalClass = ActionApprovalClass.TAP_ONLY_REQUIRED,
                reason = "Privileged route '$pathLower' requires explicit tap confirmation",
            )
        }
        if (TAP_ONLY_SPENDING_REGEX.containsMatchIn(inspectedText)) {
            return Classification(
                approvalClass = ActionApprovalClass.TAP_ONLY_REQUIRED,
                reason = "Spending or payment action requires explicit tap confirmation",
            )
        }
        if (TAP_ONLY_SECRETS_SIGNIN_REGEX.containsMatchIn(inspectedText)) {
            return Classification(
                approvalClass = ActionApprovalClass.TAP_ONLY_REQUIRED,
                reason = "Secret, credential, or sign-in action requires explicit tap confirmation",
            )
        }
        if (TAP_ONLY_PERMANENT_DELETE_REGEX.containsMatchIn(inspectedText)) {
            return Classification(
                approvalClass = ActionApprovalClass.TAP_ONLY_REQUIRED,
                reason = "Permanent deletion or wipe requires explicit tap confirmation",
            )
        }
        if (TAP_ONLY_TRADES_REGEX.containsMatchIn(inspectedText)) {
            return Classification(
                approvalClass = ActionApprovalClass.TAP_ONLY_REQUIRED,
                reason = "Financial trade or order requires explicit tap confirmation",
            )
        }
        if (TAP_ONLY_CONTRACTS_LEGAL_REGEX.containsMatchIn(inspectedText)) {
            return Classification(
                approvalClass = ActionApprovalClass.TAP_ONLY_REQUIRED,
                reason = "Contract or legal filing requires explicit tap confirmation",
            )
        }
        if (TAP_ONLY_INSTALL_SYSTEM_REGEX.containsMatchIn(inspectedText)) {
            return Classification(
                approvalClass = ActionApprovalClass.TAP_ONLY_REQUIRED,
                reason = "App install, uninstall, or system power action requires explicit tap confirmation",
            )
        }

        // 8. Everyday owner-ordered actions eligible for voice-matched spoken yes (§7).
        val inferredEveryday = action.everydayCategory ?: inferEverydayCategory(
            pathLower = pathLower,
            inspectedText = inspectedText,
            origin = action.origin,
        )
        if (inferredEveryday != null) {
            return Classification(
                approvalClass = ActionApprovalClass.EVERYDAY_SPOKEN_YES,
                reason = "Everyday owner action (${inferredEveryday.wireId}) requires voice-matched spoken yes or tap",
            )
        }

        // 9. Remaining risky / ambiguous controls fail closed to tap confirmation
        // (matching hands/gate.py and preserving every existing BridgeSafetyManager gate).
        if (action.modelWantsConfirm) {
            return Classification(
                approvalClass = ActionApprovalClass.TAP_ONLY_REQUIRED,
                reason = "Model requested confirmation",
            )
        }
        if (kindLower == "click" && action.controlLabel.isBlank()) {
            return Classification(
                approvalClass = ActionApprovalClass.TAP_ONLY_REQUIRED,
                reason = "Cannot determine what unlabeled control does",
            )
        }
        if (kindLower == "click" &&
            (!action.language.lowercase().startsWith("en") || !isAscii(action.controlLabel))
        ) {
            return Classification(
                approvalClass = ActionApprovalClass.TAP_ONLY_REQUIRED,
                reason = "Risk words are English-only; non-English/non-ASCII control requires tap confirmation",
            )
        }
        if (kindLower == "key" &&
            action.typedText.lowercase() in setOf("enter", "return") &&
            (action.isChatBox || action.controlLabel.isBlank())
        ) {
            return Classification(
                approvalClass = ActionApprovalClass.TAP_ONLY_REQUIRED,
                reason = "Enter key in chat or unlabeled box may send",
            )
        }
        if (kindLower == "type" && "\n" in action.typedText) {
            return Classification(
                approvalClass = ActionApprovalClass.TAP_ONLY_REQUIRED,
                reason = "Newline in typed text may submit form or message",
            )
        }
        if (matchesAnyVerb(inspectedText, userDestructiveVerbs) ||
            GENERAL_RISKY_REGEX.containsMatchIn(inspectedText)
        ) {
            return Classification(
                approvalClass = ActionApprovalClass.TAP_ONLY_REQUIRED,
                reason = "Risky action verb requires explicit tap confirmation",
            )
        }

        return Classification(
            approvalClass = ActionApprovalClass.SAFE_AUTO,
            reason = "",
        )
    }

    private fun inferEverydayCategory(
        pathLower: String,
        inspectedText: String,
        origin: ActionOrigin,
    ): EverydayActionCategory? {
        if (origin.isUntrustedData) return null
        if (pathLower == "/send_sms") {
            return EverydayActionCategory.DICTATED_MESSAGE
        }
        if (MOVE_TO_TRASH_REGEX.containsMatchIn(inspectedText) &&
            !TAP_ONLY_PERMANENT_DELETE_REGEX.containsMatchIn(inspectedText)
        ) {
            return EverydayActionCategory.MOVE_TO_TRASH
        }
        return null
    }

    private fun isProofValidForClass(
        proof: ApprovalProof,
        approvalClass: ActionApprovalClass,
        nowMs: Long,
    ): Boolean {
        if (proof.expiresAtMs <= nowMs) return false
        if (proof.origin.isUntrustedData || proof.origin == ActionOrigin.MODEL_PROPOSAL) return false
        return when (proof.mode) {
            ApprovalMode.TAP -> approvalClass == ActionApprovalClass.TAP_ONLY_REQUIRED ||
                approvalClass == ActionApprovalClass.EVERYDAY_SPOKEN_YES
            ApprovalMode.SPOKEN_YES -> approvalClass == ActionApprovalClass.EVERYDAY_SPOKEN_YES &&
                OnDeviceVoiceMatchGate.isOwnerVerifiedForSpokenApproval(
                    proof.voiceMatchResult,
                    voiceMatchMinConfidence(),
                )
        }
    }

    private fun pruneExpiredApprovalsLocked(nowMs: Long) {
        val expiredKeys = singleUseApprovals.entries
            .filter { it.value.expiresAtMs <= nowMs }
            .map { it.key }
        for (key in expiredKeys) {
            singleUseApprovals.remove(key)
        }
        if (consumedNonces.size > MAX_RETAINED_NONCES) {
            val cutoff = nowMs - NONCE_RETENTION_MS
            val staleNonces = consumedNonces.entries
                .filter { it.value < cutoff }
                .map { it.key }
            for (nonce in staleNonces) {
                consumedNonces.remove(nonce)
            }
        }
    }

    internal data class Classification(
        val approvalClass: ActionApprovalClass,
        val reason: String,
        val errorCode: String? = null,
    )

    internal fun resetForTest() = synchronized(lock) {
        _haltState.value = HandsHaltState()
        singleUseApprovals.clear()
        consumedNonces.clear()
    }

    companion object {
        val shared = UnifiedHandsSafetyGate()

        private const val MAX_RETAINED_NONCES = 1_024
        private const val NONCE_RETENTION_MS = 10 * 60_000L

        private val READ_ONLY_KINDS = setOf("observe", "scroll", "move")
        private val ALLOWED_KINDS = READ_ONLY_KINDS + setOf(
            "click", "type", "key", "open", "sms", "call", "share", "intent", "media", "clipboard",
        )

        private val TAP_ONLY_PRIVILEGED_PATHS = setOf(
            "/send_intent",
            "/broadcast",
            "/call",
            "/share_media",
            "/send_mms",
        )

        /**
         * Immutable hard-blocked financial, wallet, crypto, password-manager,
         * and 2FA apps matching hands/gate.py PRIVATE_APPS + DEFAULT_BLOCKLIST.
         * Cannot be unblocked by clearing editable user settings.
         */
        private val HARD_BLOCKED_APP_REGEX = Regex(
            "(bank|wallet|paypal|venmo|cash ?app|1password|bitwarden|lastpass|keepass|" +
                "authenticator|coinbase|robinhood|schwab|fidelity|etrade|binance|kraken|" +
                "metamask|phantom|ledger|wellsfargo|bankofamerica|bofa|chase|capitalone|" +
                "americanexpress|discoverfinancial|hsbc|barclays|monzo|revolut|starlingbank|" +
                "zelle|dashlane|keepersecurity|authy|duosecurity|samsungpass|" +
                "samsung\\.android\\.spay|apps\\.walletnfcrel)",
            RegexOption.IGNORE_CASE,
        )

        private val TAP_ONLY_SPENDING_REGEX = Regex(
            "\\b(pay|payment|buy|purchase|checkout|charge|transfer|withdraw|subscribe|" +
                "subscription|tip|donate|billing|top ?up|place ?order|confirm ?order|wire)\\b",
            RegexOption.IGNORE_CASE,
        )

        private val TAP_ONLY_SECRETS_SIGNIN_REGEX = Regex(
            "\\b(sign ?in|log ?in|login|authenticate|authorize|consent|oauth|passkey|" +
                "password|api ?key|secret|token|cookie|2fa|otp|grant ?access|allow ?access|" +
                "reveal ?key|rotate ?key)\\b",
            RegexOption.IGNORE_CASE,
        )

        private val TAP_ONLY_PERMANENT_DELETE_REGEX = Regex(
            "\\b(delete ?permanently|permanent ?delete|delete ?forever|erase|wipe|format|" +
                "factory ?reset|destroy|purge|empty ?trash|delete ?account|close ?account|" +
                "revoke ?permanently|force ?push)\\b",
            RegexOption.IGNORE_CASE,
        )

        private val TAP_ONLY_TRADES_REGEX = Regex(
            "\\b(trade|buy ?stock|sell ?stock|buy ?shares|sell ?shares|short ?sell|" +
                "margin ?order|limit ?order|market ?order|execute ?order|swap ?tokens|" +
                "options ?order|leverage)\\b",
            RegexOption.IGNORE_CASE,
        )

        private val TAP_ONLY_CONTRACTS_LEGAL_REGEX = Regex(
            "\\b(sign ?contract|sign ?agreement|execute ?agreement|accept ?terms|" +
                "agree ?and ?sign|legal ?filing|court ?filing|file ?motion|e-?file|" +
                "submit ?filing|power ?of ?attorney|docusign|binding ?commitment)\\b",
            RegexOption.IGNORE_CASE,
        )

        private val TAP_ONLY_INSTALL_SYSTEM_REGEX = Regex(
            "\\b(install|uninstall|sideload|apk|device ?admin|accessibility ?settings|" +
                "reset ?settings|shut ?down|restart|reboot)\\b",
            RegexOption.IGNORE_CASE,
        )

        private val MOVE_TO_TRASH_REGEX = Regex(
            "\\b(move ?to ?trash|trash|archive)\\b",
            RegexOption.IGNORE_CASE,
        )

        private val GENERAL_RISKY_REGEX = Regex(
            "\\b(send|submit|post|publish|share|delete|remove|discard|order|sign|" +
                "accept|agree|confirm|reset)\\b",
            RegexOption.IGNORE_CASE,
        )

        fun isHardBlockedApp(packageName: String?, windowTitle: String = ""): Boolean {
            val pkg = packageName?.trim().orEmpty()
            val title = windowTitle.trim()
            if (pkg.isEmpty() && title.isEmpty()) return false
            if (pkg in DEFAULT_BLOCKLIST) return true
            return HARD_BLOCKED_APP_REGEX.containsMatchIn("$pkg $title")
        }

        fun isTapOnlyVerb(verb: String): Boolean {
            if (verb.isBlank()) return true
            val v = verb.trim()
            return TAP_ONLY_SPENDING_REGEX.containsMatchIn(v) ||
                TAP_ONLY_SECRETS_SIGNIN_REGEX.containsMatchIn(v) ||
                TAP_ONLY_PERMANENT_DELETE_REGEX.containsMatchIn(v) ||
                TAP_ONLY_TRADES_REGEX.containsMatchIn(v) ||
                TAP_ONLY_CONTRACTS_LEGAL_REGEX.containsMatchIn(v) ||
                TAP_ONLY_INSTALL_SYSTEM_REGEX.containsMatchIn(v) ||
                v.equals("delete", ignoreCase = true)
        }

        fun isConsequentialAction(path: String, label: String): Boolean {
            val p = path.trim().lowercase()
            if (p in setOf("/send_sms", "/call", "/send_mms", "/share_media", "/send_intent", "/broadcast")) {
                return true
            }
            return TAP_ONLY_SPENDING_REGEX.containsMatchIn(label) ||
                TAP_ONLY_TRADES_REGEX.containsMatchIn(label) ||
                TAP_ONLY_PERMANENT_DELETE_REGEX.containsMatchIn(label) ||
                TAP_ONLY_CONTRACTS_LEGAL_REGEX.containsMatchIn(label) ||
                Regex("\\b(send|post|publish|submit|pay|purchase|transfer|order)\\b", RegexOption.IGNORE_CASE)
                    .containsMatchIn(label)
        }

        private fun matchesAnyVerb(text: String, verbs: Set<String>): Boolean {
            if (text.isBlank() || verbs.isEmpty()) return false
            for (verb in verbs) {
                val trimmed = verb.trim()
                if (trimmed.isEmpty()) continue
                val regex = Regex("\\b${Regex.escape(trimmed)}\\b", RegexOption.IGNORE_CASE)
                if (regex.containsMatchIn(text)) return true
            }
            return false
        }

        private fun isAscii(text: String): Boolean = text.all { it.code in 0..127 }
    }
}
