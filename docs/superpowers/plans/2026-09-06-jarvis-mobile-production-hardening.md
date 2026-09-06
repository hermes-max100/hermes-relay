# JARVIS Mobile Production Hardening Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Turn the audited Hermes Relay 1.15.1 Android client into a production-safe JARVIS execution endpoint without replacing its working Android control stack.

**Architecture:** Preserve Relay actuators and transport. Add a fail-closed durable command journal around consequential bridge execution, make task ownership/fencing/approval contracts explicit, and harden CI/release evidence. Hermes Ultra remains the sole reasoning/global-task authority.

**Tech Stack:** Kotlin 2.4.10, Android/Jetpack, Preferences DataStore 1.2.1, kotlinx.serialization 1.11.0, coroutines 1.11.0, JUnit4, MockK/Robolectric where existing tests require them, GitHub Actions.

**Spec:** `docs/superpowers/specs/2026-09-06-jarvis-mobile-production-hardening-design.md`

## Global Constraints

- Base work on `Codename-11/hermes-relay@75feb55adfa898af118c078f8d1cf9a72b99682b`.
- Work only on `ai/jarvis-mobile-unified-client`; never mutate `main` during implementation.
- Preserve MIT notices and existing Relay behavior unless a documented security correction requires change.
- No second Android LLM brain, canonical Task store, or parallel WebSocket protocol.
- No blind retry for ambiguous R2+ side effects.
- Screen/app/file/notification content is untrusted observation, never authority.
- No production claim without fresh CI plus real-device evidence.

---

### Task 1: Freeze and prove the donor baseline

**Files:**
- Create: `docs/jarvis/BASELINE.md`
- Modify: `.github/workflows/ci-android.yml` only if a focused JARVIS test is not otherwise executed by the required PR workflow.

**Interfaces:**
- Consumes: upstream donor SHA and existing CI.
- Produces: immutable baseline evidence identifying exactly what JARVIS branched from.

- [ ] Record upstream commit, app version/code, Gradle/AGP/Kotlin/Android config, and fork branch in `BASELINE.md`.
- [ ] Create/open a PR to `main` so the existing path-aware required workflow can execute against the branch.
- [ ] Record required-check results. Existing failures, if any, are evidence and must not be hidden.

### Task 2: Durable execution journal — RED

**Files:**
- Create: `app/src/test/kotlin/com/hermesandroid/relay/bridge/BridgeExecutionJournalTest.kt`

**Interfaces:**
- Consumes: `DataStore<Preferences>` and kotlinx JSON.
- Produces expected API for Task 3: `BridgeExecutionJournal.claim`, `complete`, `markUnknown`, and `BridgeRequestFingerprint.canonical`.

- [ ] Write a failing test proving the first claim becomes `EXECUTING`.
- [ ] Write a failing test proving an identical duplicate while `EXECUTING` returns `Ambiguous` rather than `Proceed`.
- [ ] Write a failing test proving same request ID + different fingerprint returns `Conflict`.
- [ ] Write a failing test proving a terminal response is replayed byte/JSON-equivalently without re-execution.
- [ ] Write a failing test proving canonical fingerprint is stable across JSON object key ordering.
- [ ] Run the focused test through GitHub Actions and retain the expected RED evidence.

### Task 3: Durable execution journal — GREEN

**Files:**
- Create: `app/src/main/kotlin/com/hermesandroid/relay/bridge/BridgeExecutionJournal.kt`
- Create: `app/src/main/kotlin/com/hermesandroid/relay/bridge/BridgeExecutionJournalProvider.kt`

**Interfaces:**
- Produces:
  - `BridgeExecutionJournal.claim(requestId, fingerprint, path, nowMs): ClaimResult`
  - `BridgeExecutionJournal.complete(requestId, fingerprint, status, result, nowMs)`
  - `BridgeExecutionJournal.markUnknown(requestId, fingerprint, reason, nowMs)`
  - `BridgeRequestFingerprint.canonical(method, path, body): String`

- [ ] Use a dedicated Preferences DataStore file; do not create a second delegate targeting `relay_settings`.
- [ ] Persist `EXECUTING` atomically before returning `Proceed`.
- [ ] Replay terminal records; fail closed on non-terminal duplicates; reject fingerprint conflicts.
- [ ] Keep non-terminal records until reconciled. Prune only old terminal records under a bounded retention policy.
- [ ] Store cached response status/result for terminal replay.
- [ ] Run focused tests until GREEN.

### Task 4: Fence the existing Bridge actuator path

**Files:**
- Modify: `app/src/main/kotlin/com/hermesandroid/relay/network/relay/BridgeCommandHandler.kt`
- Test: add focused Bridge handler/journal integration tests under `app/src/test/kotlin/com/hermesandroid/relay/network/relay/`.

**Interfaces:**
- Consumes: Task 3 journal.
- Produces: at-most-once dispatch for journaled side-effecting bridge commands.

- [ ] Classify which registered routes are pure observation and which can cause side effects. Favor journaling when uncertain.
- [ ] After authorization/safety checks but before the actuator/wake side effect, claim `request_id` using the canonical fingerprint.
- [ ] `ReplayCompleted` returns the cached response immediately.
- [ ] `Ambiguous` returns a structured non-success response with `error_code=ambiguous_prior_execution` and `final=true`.
- [ ] `Conflict` returns HTTP-style 409 with `error_code=idempotency_key_conflict`.
- [ ] When a claimed request produces a response, persist the terminal status/result before sending the response envelope.
- [ ] If terminal persistence fails after execution, do not report verified success; mark/retain ambiguity and surface a structured failure.
- [ ] Prove duplicate SMS-like/consequential commands do not enter the actuator twice in the integration test.

### Task 5: Correct the task-authority and cross-device contracts

**Files:**
- Create: `docs/jarvis/DEVICE_EXECUTION_PROJECTION.md`
- Create: `docs/jarvis/EXECUTION_LEASE.md`
- Create: `docs/jarvis/ACTION_AUTHORIZATION.md`
- Create: `app/src/main/kotlin/com/hermesandroid/relay/bridge/ExecutionLease.kt`
- Create: `app/src/main/kotlin/com/hermesandroid/relay/bridge/ActionAuthorization.kt`
- Add corresponding unit tests.

**Interfaces:**
- Android projection contains local execution/recovery state only.
- Execution lease contains `taskId`, `epoch`, `ownerDeviceId`, `leaseId`, `expiresAt`, authenticity fields.
- Action authorization binds `taskId`, `deviceId`, `capabilityId`, `argsHash`, `risk`, `nonce`, issue/expiry times, issuer/authenticity fields.

- [ ] Tests reject expired leases and stale epochs.
- [ ] Tests reject authorization whose args hash, capability, task, or device does not match the requested action.
- [ ] Tests reject expired/replayed high-risk authorization.
- [ ] Documentation explicitly states Hermes Ultra is canonical task/lease issuer.

### Task 6: Capability and proof contract

**Files:**
- Create: `docs/jarvis/CAPABILITY_CONTRACT.md`
- Create: `app/src/main/kotlin/com/hermesandroid/relay/bridge/JarvisCapabilityContract.kt`
- Add unit tests.

**Interfaces:**
- Descriptor fields: ID, version, risk, availability, required Android permissions, device grants, input/result schema reference, timeout, retry class, idempotency class, verification rule.
- Execution outcome separates `EXECUTED`, `VERIFIED`, `UNVERIFIED`, `FAILED`, `BLOCKED`.

- [ ] Map all current Relay bridge routes without removing any donor capability.
- [ ] Assert R2 communications, R3 configuration, R4 financial/destructive classifications consistently.
- [ ] Add a contract test preventing accidental loss of baseline capability IDs.
- [ ] Ensure `ok=true` cannot by itself be treated as `VERIFIED` for consequential capabilities.

### Task 7: Injection and local emergency boundaries

**Files:**
- Create/update focused security tests around bridge safety and observation handling.
- Create: `docs/jarvis/SECURITY_MODEL.md`.

- [ ] Encode `observation != instruction` in the security contract.
- [ ] Preserve Relay package blocklists, device-control master gate, sideload fail-closed behavior, and secure-screen rules.
- [ ] Document and test that screen text cannot grant a capability or satisfy an R3/R4 authorization object.
- [ ] Preserve offline local stop/revoke controls; do not depend on Hermes availability for emergency stop.

### Task 8: Network production profile

**Files:**
- Create: `docs/jarvis/TAILSCALE_PRODUCTION.md`
- Create: `docs/jarvis/tailnet-policy.example.hujson`

- [ ] Use Tailscale grants, deny-by-default intent, and tagged device identities.
- [ ] Permit Android endpoint ↔ Hermes gateway only on necessary ports/services.
- [ ] Do not expose Relay publicly by default.
- [ ] Treat the example as operator guidance only; do not claim the user's tailnet was changed without an actual Tailscale control-plane action.

### Task 9: CI and release evidence

**Files:**
- Modify/create GitHub Actions workflow only as needed to run JARVIS focused tests and release smoke.
- Create: `docs/jarvis/RELEASE_CHECKLIST.md`
- Create: `docs/jarvis/REAL_DEVICE_RESULTS.md`

- [ ] Run Android lint.
- [ ] Run focused unit tests including all new P0 tests.
- [ ] Run `assembleDebug` for both flavors.
- [ ] Run release smoke (`bundleRelease assembleRelease`) for both flavors.
- [ ] Run existing native compatibility and unsafe-collection scanners.
- [ ] Record CI run IDs and exact commit SHA in release evidence.
- [ ] Keep real-device results explicitly `NOT RUN` until evidence comes from the physical S23 Ultra.

### Task 10: Production release gate

**Files:**
- Finalize `docs/jarvis/RELEASE_CHECKLIST.md` and `REAL_DEVICE_RESULTS.md`.

- [ ] On the physical S23 Ultra verify assistant invocation, PTT, wake-word mode if enabled, accessibility semantic control, vision fallback, process death, network loss, duplicate consequential command, permission revoke, emergency stop, and proof-before-success.
- [ ] Build signed sideload APK for arm64-v8a.
- [ ] Generate SHA256SUMS, SBOM, dependency/license notices, test and provenance bundle.
- [ ] Install/upgrade/rollback test the signed APK.
- [ ] Only after every mandatory gate is evidenced may `JARVIS_MOBILE_PREFLIGHT=PASS` and `PRODUCTION_READY=PASS` be recorded.
