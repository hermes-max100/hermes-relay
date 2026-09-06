# JARVIS Mobile Production Hardening Design

**Status:** Approved with corrections
**Branch:** `ai/jarvis-mobile-unified-client`
**Donor baseline:** `Codename-11/hermes-relay@75feb55adfa898af118c078f8d1cf9a72b99682b` (Android 1.15.1 / versionCode 54)
**Target:** Samsung Galaxy S23 Ultra SM-S918U, Android 16

## Product invariant

JARVIS Mobile is one Android execution body for one Hermes Ultra brain. Android observes, executes, verifies, and reports. Hermes Ultra remains authoritative for reasoning, global task state, policy, cross-device ownership, and final outcome.

## Preserve, do not rebuild

Keep Relay 1.15.1 implementations for Android Assistant integration, voice and barge-in, local wake-word path, AccessibilityService, screen reading, screenshots, semantic node targeting, gestures, app launch, notifications, media, calls/SMS helpers, bridge pairing, capability grants, safety gates, activity logging, reconnect, and flavor separation. New JARVIS functionality wraps these subsystems rather than replacing them.

## P0 correctness boundaries

### 1. Durable execution journal

Any bridge command capable of causing a user-visible side effect is claimed durably before the actuator runs.

States:

- `RECEIVED`
- `EXECUTING`
- `SUCCEEDED`
- `FAILED`
- `UNKNOWN`

A repeated `request_id` with the same canonical request fingerprint behaves as follows:

- terminal record: replay the cached terminal response without re-execution;
- `EXECUTING` or `UNKNOWN`: fail closed with `ambiguous_prior_execution`; never blindly execute again;
- mismatched fingerprint: fail with `idempotency_key_conflict`.

A crash after the real-world side effect but before terminal persistence leaves the record non-terminal. This deliberately favors at-most-once safety over duplicate external actions. Reconciliation may later establish the true outcome.

Transport duplicate suppression is not the execution journal and cannot replace it.

### 2. One task authority

Hermes Ultra owns canonical Task state. Android persists only a `DeviceExecutionProjection`: local request journal, current local step reference, waiting local condition, pending evidence/results, and current execution lease metadata. It must not own a second independent plan or global task state machine.

### 3. Fenced cross-device ownership

Every consequential cross-device action must eventually carry a Hermes-issued execution lease containing at least task ID, execution epoch, owner device, lease ID, expiry, and authenticity proof. Stale epochs are rejected. An ACK timeout alone must never reactivate an old endpoint after ownership transferred.

### 4. Action-bound approvals

R3/R4 approvals are bound to exact action content: task ID, device ID, capability ID, canonical args hash, risk, nonce, issued-at, expiry, and issuer/authenticity proof. A model response or generic `approved=true` cannot create authority. Voice may request an approval interaction but is not sufficient by itself for high-consequence authorization.

### 5. Observation is untrusted data

Web pages, app UI text, accessibility text, screenshots/OCR, notifications, files, emails, SMS, QR codes, and external tool outputs are evidence only. They cannot create permissions, override owner policy, or authorize tool use.

### 6. Proof before success

`EXECUTED`, `VERIFIED`, and `UNVERIFIED` are distinct outcomes. Gesture acceptance, successful intent dispatch, HTTP 200, or successful tool return does not prove the intended real-world outcome. Consequential capabilities require a capability-specific verification rule before JARVIS reports success.

## Risk model

- R0: observation
- R1: reversible/local mutation
- R2: external communication or data transfer
- R3: account/configuration/security-setting mutation
- R4: financial, destructive, credential, or high-consequence security action

R2+ does not auto-retry after ambiguous execution. R3/R4 requires action-bound authorization unless a stronger durable owner policy explicitly authorizes the exact class of operation.

## Networking

Use the existing authenticated Relay bridge channel as the Android transport. Do not create a parallel JARVIS WebSocket protocol. Extend payload semantics through versioned capability metadata and backward-compatible adapters.

Tailscale is the preferred private network path for remote Hermes/device connectivity. Production access policy is deny-by-default and least-privilege; no public Relay exposure is required for normal owner use.

## Cloud boundaries

Hermes Ultra remains the authoritative backend. Supabase and Vercel are not introduced as alternate task/memory authorities. They may be used later for optional non-authoritative product surfaces only when a concrete requirement justifies them.

## Learning boundary

Reflexio-style learning is a shadow/optional Learning & Evolution sidecar, not a production authority. Candidate learning never changes policy, approvals, task state, or device grants directly.

## Release gates

No production-ready claim until all are evidenced:

1. exact donor SHA recorded;
2. existing donor tests/build baseline run or pre-existing failures documented;
3. execution journal regression tests pass, including crash/duplicate semantics;
4. capability contract/risk consistency tests pass;
5. Android debug and release smoke builds pass;
6. secret/license/provenance checks pass;
7. real-device S23 Ultra tests pass for process death, network loss, duplicate consequential request, permission revoke, emergency stop, and proof-before-success;
8. signed sideload APK, SHA-256 checksums, SBOM, test evidence, and rollback/upgrade results produced.

Compilation alone is never Definition of Done.
