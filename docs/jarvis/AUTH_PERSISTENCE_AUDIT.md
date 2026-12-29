# Auth & Sign-In Persistence Audit (WP4B)

**Audit date:** 2026-12-29
**Repository:** `hermes-max100/hermes-relay`
**Branch audited:** `jarvis/integration` pinned at `8535f6374ccd065965e5f514c5d0bb8b50b65832`
**Upstream donor commit:** `75feb55adfa898af118c078f8d1cf9a72b99682b` (`release: Android 1.15.1 and CLI+UI 0.4.0-beta.7`, dated 2026-09-02)

## Finding

1. **No post-September 2026 auth commits exist in this repository.**
   - `git log --all --since="2026-09-07"` returns zero commits.
   - `gh pr list -R hermes-max100/hermes-relay --state all --limit 10` returns only PR #1 (`ai/jarvis-mobile-unified-client` -> `main`, state `OPEN`), whose tip matches the `jarvis/integration` baseline (`8535f6374ccd065965e5f514c5d0bb8b50b65832`).
   - Consequently, the December 2026 sign-in fix (where Chat, Manage, and Voice stopped repeatedly requesting sign-in) is **not committed in this fork baseline**; it lives on the live device install, server configuration, or an upstream commit newer than Android `1.15.1`.

2. **Existing Android `1.15.1` auth/session persistence mechanisms preserved untouched:**
   - `app/src/main/kotlin/com/hermesandroid/relay/auth/AuthManager.kt` and `SessionTokenStore.kt`: StrongBox/TEE `EncryptedSharedPreferences` backed by `SecureStoreCache`, one-shot legacy migration (`migrateFromLegacyIfNeeded`), and `shouldPreservePairedSessionOnAuthFail`.
   - `app/src/main/kotlin/com/hermesandroid/relay/network/upstream/NativeDashboardAuth.kt` and `NativeDashboardSignInCoordinator.kt`: PKCE native dashboard sign-in (`EncryptedNativeDashboardTokenStore`), proactive near-expiry bearer rotation (`DashboardBearerAuth`), serialized rotation (`NativeTokenRefreshCoordinator`), and 503 IdP-outage failover (`preferNativeBearerAfterCookieProviderFailure`) that preserves cookies on disk.
   - `app/src/main/kotlin/com/hermesandroid/relay/network/upstream/DashboardApiClient.kt`, `StandardHermesVoiceClient.kt`, `viewmodel/connection/UpstreamTransportController.kt`, and `ui/screens/DashboardSignInScreen.kt`: unified per-connection `EncryptedDashboardCookieStore`, `DashboardCookieJar` / `DynamicDashboardCookieJar` session-cookie variant collapsing (`hermes_session*`, `__Host-*`, `__Secure-*`), root-path WebView cookie import (`importDashboardCookieHeader`), and canonical WebView callback verification (`dashboardWebViewAuthNavigation`, `canonicalDashboardWebViewAuthBase`) shared across Chat, Manage, and Standard Voice.

## Preservation Rule & Follow-Up

- Zero auth, token-store, cookie-jar, or dashboard sign-in files were modified in the WP4B + WP7 build.
- Before final cutover (Section 11 validation), verify session persistence across Chat, Manage, and Voice against the live server configuration and capture any device-local or server-side auth configuration deltas if newer upstream changes are required.
