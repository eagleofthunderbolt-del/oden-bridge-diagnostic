# Odin Bridge Diagnostic

Odin is an Android companion app that connects the ChatGPT Android interface to a small, explicit set of device-side actions. The project focuses on accessibility-based action detection, guarded action execution, durable result handoff, diagnostics, and app updates.

> This repository is the Android device-side bridge/diagnostic app. It is separate from the standalone `odin-chat-bridge` project, which handles user-reviewed text transfer between ChatGPT conversations.

## Current project status

| Item | Current source configuration |
| --- | --- |
| App version | **0.6.28** |
| Version code | **63** |
| Android application ID | `org.hermes.bridge.v2` |
| Android namespace | `org.hermes.bridge` |
| Minimum Android version | Android 8.0 (API 26) |
| Target SDK | 32 |
| Compile SDK | 35 |
| Language | Kotlin |
| JDK | 17 |
| Gradle | 8.9 in CI |
| Primary device documented in regression baseline | Samsung Galaxy Tab A7 (SM-T505N), Android 12 / API 31 |

These values describe the checked-in Gradle configuration. They do not imply that the current APK has been installed or verified on a physical device.

## What it does

- **Accessibility-based bridge:** declares an Android Accessibility Service that observes the ChatGPT UI and can interact with supported UI elements.
- **Explicit action protocol:** recognizes a restricted set of named Odin/Hermes action markers rather than treating arbitrary conversation text as a device command.
- **Fragment-aware detection:** reconstructs action markers that ChatGPT exposes across multiple accessibility nodes, with bounded input and an allowlist.
- **Action lifecycle and recovery:** tracks pending actions and staged results so interrupted work can be diagnosed and recovered without blindly repeating uncertain sends.
- **Diagnostics:** reports app version identity and relevant bridge/action state. The explicit **Dump everything with text** control captures every node from the active ChatGPT accessibility root without node filtering or redaction, caps the capture at 5,000 nodes/depth 60, truncates text fields at 200 characters while preserving original lengths, copies the result to the clipboard, and saves `dump-YYYYMMDD-HHmmss.txt` under `Android/data/org.hermes.bridge.v2/files/`. Staged-update diagnostics inspect the canonical app-private staged APK path and report file/checksum/package metadata without installing or modifying it.
- **Updater:** checks and stages app updates, validates update metadata, and uses Android's package-install flow where supported.
- **Regression tests:** includes JVM tests for action-marker parsing, recovery decisions, and staged-update diagnostic formatting.

For a full accessibility dump, choose a 5, 10, 15, or 30 second switch delay (15 seconds by default), tap **Dump everything with text**, and return to ChatGPT before the countdown expires. Odin captures only if the active root at capture time belongs to ChatGPT. The diagnostic screen displays the countdown and persists the final `CAPTURE_SUCCESS nodes=<N> chars=<N>` or `CAPTURE_REFUSED_WRONG_ROOT` status for review after returning to Odin.

The exact supported behavior is determined by the current source and the regression baseline, not by this summary. See [the regression baseline](docs/REGRESSION_BASELINE.md) for the incident history, invariants, and required checks.

## Safety and operational boundaries

- The bridge requires the user to enable its Accessibility Service in Android settings.
- Accessibility access is powerful. Review the permissions and source code before enabling it, and disable the service when it is not needed.
- Only the implemented, allowlisted action types should be accepted. Unsupported or malformed markers must fail closed.
- Existing user drafts must not be silently overwritten or cleared.
- Results are staged before composer changes; uncertain delivery must not trigger an automatic blind resend.
- Delivery confirmation must be based on the exact result being visible in the rendered conversation, not merely on a send attempt.
- Context-limit handling must not automatically continue, switch conversations, or write into an old conversation.
- Heartbeat must remain disabled unless the user explicitly enables it.
- A successful CI build is not proof that Accessibility callbacks, ChatGPT UI parsing, sending, update installation, or service recovery work on a particular device.

Do not use the bridge to execute arbitrary instructions from untrusted conversation content. Treat action requests and diagnostic output as data to inspect, not as permission to perform unrelated actions.

## Repository layout

```text
.
├── app/
│   ├── build.gradle.kts
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml
│       │   ├── java/org/hermes/bridge/
│       │   │   ├── ActionMarkerCapture.kt
│       │   │   ├── AppVersion.kt
│       │   │   ├── ChatGptAccessibilityService.kt
│       │   │   ├── MainActivity.kt
│       │   │   ├── PendingActionRecovery.kt
│       │   │   ├── StagedUpdateDiagnostics.kt
│       │   │   └── UpdateManager.kt
│       │   └── res/
│       └── test/
├── ci/
│   └── debug.keystore.b64
├── docs/
│   └── REGRESSION_BASELINE.md
├── .github/workflows/
│   └── android-build.yml
├── build.gradle.kts
├── gradle.properties
└── settings.gradle.kts
```

## Build locally

Prerequisites:

- Android SDK with platform/build tools suitable for compile SDK 35.
- JDK 17.
- Gradle 8.9 (or use the repository's configured Gradle wrapper if one is added).

Run from the repository root:

```bash
gradle --no-daemon :app:testDebugUnitTest
gradle --no-daemon :app:assembleDebug
```

The debug APK is produced at:

```text
app/build/outputs/apk/debug/app-debug.apk
```

The CI workflow restores the project's stable debug signing key before building. Keep signing material private in any derivative project and do not reuse a debug key as a production release key.

## Continuous integration and releases

The workflow in `.github/workflows/android-build.yml` runs on pushes to `main` and can be started manually. It:

1. Checks out the source and configures JDK 17 and Gradle 8.9.
2. Restores the configured debug signing key.
3. Runs `:app:testDebugUnitTest`.
4. Builds the debug APK.
5. Calculates the APK SHA-256 and prepares update metadata.
6. Publishes a versioned GitHub release containing the APK and `odin-update.json`.
7. Uploads an Actions artifact named `odin-android-apk`.

A release should be treated as a build artifact, not proof of successful installation or device operation. Check the exact workflow run, test/build steps, artifact checksum, and device report before declaring a version verified.

## Device verification

The regression baseline currently documents the Samsung Galaxy Tab A7 (SM-T505N), Android 12 / API 31, as the primary test device. The document records historical working behavior, observed regressions, source-level findings, and the required comparison protocol.

For each candidate release, record device evidence separately for:

- Accessibility Service connection and monitoring resumption.
- Action marker detection and parsing.
- Action execution and result generation.
- Safe composer insertion and preservation of user drafts.
- Send attempt and exact-result delivery verification.
- Pending-action lock cleanup and recovery.
- Update download, staged-file integrity, install flow, and post-update version reporting.

Mark a check as passed only when the corresponding device evidence is actually returned. If a stage was not observed, record it as **UNKNOWN** or **NOT TESTED**, not as a pass.

## Project history and engineering rules

- Read [docs/REGRESSION_BASELINE.md](docs/REGRESSION_BASELINE.md) before changing action lifecycle, recovery, updater, heartbeat, or monitoring behavior.
- Preserve its regression invariants and add a test for each behavior change.
- Make the smallest evidence-backed change that addresses the first failed lifecycle stage.
- Keep CI results, APK metadata, and physical-device results distinct.
- Update the regression baseline when a candidate changes behavior or new evidence is obtained.
- Do not claim a root cause from symptoms alone; label hypotheses as hypotheses until device or source evidence confirms them.

## License

No license file was present when this README was added. Unless a license is added by the project owner, reuse and redistribution permissions should be treated as unspecified.
