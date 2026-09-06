# JARVIS Mobile Frozen Baseline

**Baseline status:** SOURCE FROZEN / VERIFICATION PENDING
**Captured:** 2026-09-06

## Primary donor

- Repository: `Codename-11/hermes-relay`
- License: MIT (preserve donor notices)
- Frozen commit: `75feb55adfa898af118c078f8d1cf9a72b99682b`
- Upstream commit message: `release: Android 1.15.1 and CLI+UI 0.4.0-beta.7`
- Android app version: `1.15.1`
- Android versionCode: `54`
- Fork implementation repository: `hermes-max100/hermes-relay`
- Implementation branch: `ai/jarvis-mobile-unified-client`
- Branch was created directly from the frozen upstream commit, not from the stale fork `main`.

## Stale fork state retained for provenance

At the start of this work, `hermes-max100/hermes-relay@main` pointed to:

- commit `2ec7b7aac9dcd8294d4122848a88b190600d1539`
- Android 1.14.0 / Plugin 1.11.0 release merge

No implementation work is based on that stale commit.

## Build toolchain from frozen donor

From `gradle/libs.versions.toml` at the frozen commit:

- AGP `9.3.2`
- Kotlin `2.4.10`
- Compose BOM `2026.08.00`
- Navigation Compose `2.10.0`
- OkHttp `5.5.0`
- kotlinx.serialization `1.11.0`
- kotlinx.coroutines `1.11.0`
- DataStore `1.2.1`
- security-crypto `1.1.0`
- Tink Android `1.23.0`
- CameraX `1.6.1`
- Media3 `1.11.0`
- sherpa-onnx `v1.13.4`
- ONNX Runtime Android `1.27.0`

JDK in Android CI: Java 17.

## Donor subsystems that are preservation requirements

The frozen donor already implements and therefore must not be accidentally removed or replaced during JARVIS hardening:

- Android Assistant/voice integration;
- local wake-word path;
- VAD, streaming voice, TTS and barge-in;
- AccessibilityService;
- accessibility tree, node search, semantic node IDs;
- tap/tap_text/long-press/type/swipe/drag/scroll/global keys;
- screen hashing/diff and screenshot path;
- app discovery/launch;
- media controls;
- clipboard;
- contacts/location/call/SMS capability paths;
- native share/MMS handoff;
- Relay pairing and authenticated bridge transport;
- closed bridge command/capability registry;
- sideload-vs-Play fail-closed separation;
- package blocklist, destructive-action confirmation and activity log;
- reconnect and connection management.

## Verification evidence

The repository's upstream Android CI defines these relevant proof commands:

- Android lint: `./gradlew lint --console=plain`
- Focused sideload unit tests: `./gradlew :app:testSideloadDebugUnitTest ...`
- Debug APKs: `./gradlew assembleDebug --console=plain`
- Release smoke: `./gradlew bundleRelease assembleRelease --console=plain`
- Native compatibility scanner: `python3 scripts/check-android-native-compat.py ...`
- Unsupported Android collection API scanner: `python3 scripts/check-android-collection-apis.py ...`

### Current evidence state

- Existing donor unit-test baseline: **PENDING CI**
- Android lint: **PENDING CI**
- Debug build: **PENDING CI**
- Release build smoke: **PENDING CI**
- Real-device S23 Ultra acceptance tests: **NOT RUN**
- Signed production APK: **NOT GENERATED**
- `JARVIS_MOBILE_PREFLIGHT`: **NOT PASS**
- `PRODUCTION_READY`: **NOT PASS**

These values must only be changed by a commit that references fresh CI or physical-device evidence.
