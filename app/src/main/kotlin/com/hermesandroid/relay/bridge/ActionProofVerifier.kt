package com.hermesandroid.relay.bridge

import java.util.concurrent.ConcurrentHashMap

/**
 * Explicit outcome separation for device actions: gesture acceptance or
 * intent dispatch alone NEVER proves a real-world outcome.
 */
enum class ActionVerificationState {
    VERIFIED,
    UNVERIFIED,
    UNCERTAIN_DO_NOT_RETRY,
    FAILED,
    BLOCKED,
}

data class ScreenProofSnapshot(
    val hash: String?,
    val packageName: String?,
    val nodeCount: Int = 0,
    val capturedAtMs: Long = System.currentTimeMillis(),
)

data class ActionProofReport(
    val state: ActionVerificationState,
    val screenChanged: Boolean,
    val preHash: String?,
    val postHash: String?,
    val prePackage: String?,
    val postPackage: String?,
    val retryAllowed: Boolean,
    val summary: String,
)

/**
 * Requires screen-state (or actuator-level) proof before reporting a mutating
 * action done, and fences consequential sends/posts/payments so an uncertain
 * outcome is NEVER blindly repeated.
 */
class ActionProofVerifier {
    private enum class ConsequentialState {
        IN_FLIGHT,
        VERIFIED,
        UNCERTAIN_DO_NOT_RETRY,
    }

    private val consequentialLedger = ConcurrentHashMap<String, ConsequentialState>()

    /**
     * Claim a consequential action fingerprint before running the actuator.
     * Returns false if this exact action is already in-flight or ended in an
     * uncertain state (never blindly repeat an uncertain send/post/payment).
     */
    fun beginConsequential(actionFingerprint: String): Boolean {
        val prior = consequentialLedger.putIfAbsent(actionFingerprint, ConsequentialState.IN_FLIGHT)
        return prior == null
    }

    /**
     * Evaluate pre/post screen snapshots and actuator status to classify the
     * true verification state.
     */
    fun verifyOutcome(
        actionFingerprint: String,
        isConsequential: Boolean,
        actuatorSucceeded: Boolean,
        pre: ScreenProofSnapshot?,
        post: ScreenProofSnapshot?,
        expectedPackage: String? = null,
        explicitActuatorProof: Boolean = false,
    ): ActionProofReport {
        val screenChanged = pre?.hash != null && post?.hash != null && pre.hash != post.hash
        val packageMatched = !expectedPackage.isNullOrBlank() &&
            post?.packageName?.equals(expectedPackage, ignoreCase = true) == true
        val proved = explicitActuatorProof || screenChanged || packageMatched

        if (!actuatorSucceeded) {
            if (isConsequential) {
                // Consequential failure may still have partially crossed the wire;
                // mark uncertain rather than permitting blind retries.
                consequentialLedger[actionFingerprint] = ConsequentialState.UNCERTAIN_DO_NOT_RETRY
                return ActionProofReport(
                    state = ActionVerificationState.UNCERTAIN_DO_NOT_RETRY,
                    screenChanged = screenChanged,
                    preHash = pre?.hash,
                    postHash = post?.hash,
                    prePackage = pre?.packageName,
                    postPackage = post?.packageName,
                    retryAllowed = false,
                    summary = "Consequential action did not confirm success; retry blocked to prevent duplicate send/post/payment",
                )
            }
            return ActionProofReport(
                state = ActionVerificationState.FAILED,
                screenChanged = screenChanged,
                preHash = pre?.hash,
                postHash = post?.hash,
                prePackage = pre?.packageName,
                postPackage = post?.packageName,
                retryAllowed = true,
                summary = "Action execution failed",
            )
        }

        if (proved) {
            if (isConsequential) {
                consequentialLedger[actionFingerprint] = ConsequentialState.VERIFIED
            }
            return ActionProofReport(
                state = ActionVerificationState.VERIFIED,
                screenChanged = screenChanged,
                preHash = pre?.hash,
                postHash = post?.hash,
                prePackage = pre?.packageName,
                postPackage = post?.packageName,
                retryAllowed = false,
                summary = if (explicitActuatorProof) {
                    "Verified by actuator completion receipt"
                } else if (packageMatched) {
                    "Verified foreground transition to $expectedPackage"
                } else {
                    "Verified screen state change (${pre?.hash?.take(8)} -> ${post?.hash?.take(8)})"
                },
            )
        }

        if (isConsequential) {
            consequentialLedger[actionFingerprint] = ConsequentialState.UNCERTAIN_DO_NOT_RETRY
            return ActionProofReport(
                state = ActionVerificationState.UNCERTAIN_DO_NOT_RETRY,
                screenChanged = false,
                preHash = pre?.hash,
                postHash = post?.hash,
                prePackage = pre?.packageName,
                postPackage = post?.packageName,
                retryAllowed = false,
                summary = "No screen-state proof observed after consequential action; do not blindly retry",
            )
        }

        return ActionProofReport(
            state = ActionVerificationState.UNVERIFIED,
            screenChanged = false,
            preHash = pre?.hash,
            postHash = post?.hash,
            prePackage = pre?.packageName,
            postPackage = post?.packageName,
            retryAllowed = true,
            summary = "Action dispatched but screen state did not visibly change",
        )
    }

    fun isBlockedFromBlindRetry(actionFingerprint: String): Boolean {
        val state = consequentialLedger[actionFingerprint] ?: return false
        return state == ConsequentialState.IN_FLIGHT ||
            state == ConsequentialState.UNCERTAIN_DO_NOT_RETRY
    }

    fun reconcileAndClear(actionFingerprint: String) {
        consequentialLedger.remove(actionFingerprint)
    }

    internal fun resetForTest() {
        consequentialLedger.clear()
    }

    companion object {
        val shared = ActionProofVerifier()
    }
}
