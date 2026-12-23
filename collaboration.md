# ODIN Collaboration Log

## 2026-12-11 — Tool-building target inspection

### User intent
Continue the ODIN tool-building work using this repository:
`eagleofthunderbolt-del/oden-bridge-diagnostic`.

### Verified repository state
- Repository is accessible through the connected GitHub integration; default branch is `main`.
- README identifies this project as the Android device-side ChatGPT bridge/diagnostic app, not the standalone ODIN/HERMES reasoning and orchestration runtime.
- Current action parser allowlists `DEVICE_TIME`, `DEVICE_STATUS`, `DIAGNOSTICS`, `UPDATE_SELF`, and `CONFIRM_NOT_SENT`.
- The regular action execution path currently implements `DEVICE_TIME`, `DEVICE_STATUS`, and `DIAGNOSTICS`; updater and recovery actions have dedicated guarded paths.
- Existing safeguards include bounded action parsing, pending-action tracking, draft preservation, staged results, exact-result delivery verification, and no blind resend when delivery is uncertain.
- `odin.md` explicitly says not to implement the generic agent-runtime loop in this Android bridge and records that the main runtime repository has not yet been identified.

### Scope decision
Treat this repository as ODIN's Android device-side tool adapter. Do not insert a generic LLM reasoning loop, context manager, or repository/browser orchestration engine into the Accessibility Service. New device capabilities must be explicit, typed, allowlisted, bounded, permission-gated, observable, and covered by regression tests. Existing delivery/recovery invariants remain mandatory.

### Work performed
- Inspected repository README, project engineering notes, regression baseline, source tree, and the current action dispatch/parser.
- No application source code changed.
- No build, unit tests, APK generation, or physical-device checks were run.

### Next implementation step
Build the device-side tool layer as a small typed registry around the existing supported actions, without changing their execution or delivery semantics. First extract action metadata/argument validation into independently testable code; then route existing dispatch through it in a separate, minimal change. Add focused tests for supported names, malformed IDs/targets, and unknown-tool rejection. Keep generic orchestration/context tools in the actual ODIN runtime repository when that repository is available.


## 2026-12-11 — Typed device tool registry

### Changes
- Added `OdinToolRegistry` and typed `OdinToolCall` models for the five existing Android bridge actions.
- Centralized action-name allowlisting and bounded request/target ID parsing.
- Routed the existing action dispatcher through the registry without changing per-action execution or recovery behavior.
- Reused the registry allowlist when reconstructing action markers split across accessibility fragments.
- Added focused tests for supported actions, legacy marker forms, malformed identifiers, unknown tools, and action categories.

### Safety and scope
- Categories are descriptive metadata, not permission grants. Existing lifecycle, pending-action, user-draft, update, and recovery gates remain in their current execution paths.
- No generic model loop, arbitrary command execution, or additional device capability was introduced.
- Logs are kept only in this `collaboration.md` file.

### Verification
- CI is configured to run `:app:testDebugUnitTest` and `:app:assembleDebug` on push to `main`.
- CI result and physical-device behavior are not yet verified.


### Commit and CI follow-up
- Registry: `9df70c8`; dispatcher: `2ec819b`; shared marker allowlist: `f23076d`; tests: `6624b11`.
- Corrected Kotlin interpolation in the registry, marker parser, and tests: final source/test commit `2204321`.
- GitHub Actions run #310 (`48817638814`) checked out the final commit and reached unit-test execution, but the job was cancelled by the runner before the test task completed. A retry was also cancelled during Gradle setup. This is neither a pass nor a code-test failure.
- No APK artifact was produced by this run. Physical-device verification remains outstanding.


## 2026-12-11 — Stabilize CI and cover split action capture

### Findings
- Read `odin.md` and `docs/REGRESSION_BASELINE.md` before editing, as required by the project memory.
- The previous CI run was cancelled during the Gradle installation step; the unit-test task never started. It was not a failing test result.
- The workflow used `cancel-in-progress: true` for a shared release concurrency group. This allows a newer push to cancel an active build, making multi-commit development runs unreliable.

### Changes
- Changed the workflow concurrency policy to preserve the active build instead of cancelling it on a newer push.
- Added focused tests for action markers split across accessibility fragments, split tool names/IDs/targets, legacy HERMES prefix, unknown-tool rejection, incomplete IDs, and character-budget fail-closed behavior.
- No new device action or permission was added. This remains a parser/tool-layer reliability improvement.

### Verification
- CI must complete on the resulting commit. The earlier cancelled run is not counted as a pass.
- No physical-device behavior is claimed.


## 2026-12-11 — Fix CI-discovered parser regressions

### Evidence
- The stabilized workflow reached Gradle and executed the unit-test task.
- Run #318 (`48818621473`) compiled the app and tests, then reported 23 tests with 2 failures:
  - `ActionMarkerCaptureTest.capturesSplitTargetAndLegacyPrefix`: split target text was greedily absorbed into the request ID.
  - `OdinToolRegistryTest.rejectsUnknownToolsAndMalformedIdentifiers`: parser accepted the valid prefix of an ID containing a dot.
- This is a genuine test failure, not a runner cancellation.

### Fix
- Make fragment reconstruction test progressively larger bounded windows, so unrelated following accessibility nodes are not merged into a marker.
- Make request/target extraction lazy and require the marker to end at a bounded window boundary, preserving split IDs while distinguishing the optional target field.
- Reject malformed ID/target suffixes instead of accepting a valid prefix.
- Keep the existing five-tool allowlist and execution safeguards unchanged.

### Verification
- Re-run the complete unit-test task and APK build after this fix. No pass or APK is claimed until the resulting workflow finishes.


### Follow-up correction
- Source review caught a Kotlin raw-string interpolation escape introduced while writing the bounded parser. Corrected it before treating the next CI result as valid.
- The latest CI run for the previous intermediate commit is superseded by this correction; only the run for the final commit is authoritative.


### Second CI diagnosis and parser correction
- Run #326 compiled but failed four assertions. The progressively-shortest-window approach could accept an ID fragment before later accessibility fragments completed it; it also exposed an optional-target backtracking case in the registry.
- Updated fragment scanning to prefer the longest bounded window and require the request ID to end at the target field, closing marker, or window end. This keeps split IDs intact and separates the optional target.
- Hardened registry parsing so a malformed `target=` field cannot be silently ignored by backtracking.
- Existing split-marker recovery regression tests remain part of the full suite.


### Source review correction
- Corrected a duplicate optional-target group introduced while tightening the registry regex. The registry now has one target capture and explicitly rejects an unparsed second/malformed `target=` field.
- Corrected the fragment-parser comment to match its longest-window scan.


### CI scheduling status
- The workflow for the corrected source commit was created as run #343 but cancelled before GitHub assigned a build job. It produced no test or build result.
- The previous actionable test run (#326) did compile sources but failed four marker/registry assertions. Those assertions have been addressed in the current source; Python regex checks were used only as a sanity check and do not replace Kotlin/Gradle CI.
- Re-triggering the full workflow once after the source fixes; do not treat any cancelled run as verification.
- Additional device capabilities are intentionally held until the Android unit-test and APK-build gates pass. This bridge remains the tablet-side adapter, not the missing main ODIN reasoning runtime.


## 2026-12-11 — CI verified; add read-only network health tool

### CI evidence
- Workflow run #346 (`48820512882`) completed successfully on commit `6cb009074e0d59b83638e60c73f3d386624f8990`.
- Full `:app:testDebugUnitTest` passed; `:app:assembleDebug` passed; release manifest, publication, and artifact upload passed.
- CI artifact `odin-android-apk`, ID `16543555370`, SHA-256 `36b1cdf17f98a1cf94ce5136d24543630a06bec05e5306137a1b4dab4ff7a920`.
- This verifies the current tool-registry/parser source on CI. It does not prove installation or runtime behavior on the tablet.

### New tool in review branch
- Add `DEVICE_NETWORK` as a read-only, allowlisted device tool.
- Report only active-network availability, capabilities availability, internet capability, validated/captive-portal state, and coarse transport type.
- Do not expose SSID, BSSID, IP address, carrier, or other network identifiers.
- Add only Android's normal `ACCESS_NETWORK_STATE` permission.
- Add pure formatter tests and registry allowlist coverage.
- Bump candidate to Odin 0.6.26 / versionCode 61.
- Gate GitHub release publication to push events so pull-request CI can test/build without publishing a release. The main-branch push remains the release gate.

### Verification status
- Changes are staged on `feat/device-network-tool`.
- Pull-request CI and physical-tablet verification remain pending.


### DEVICE_NETWORK merge and CI evidence
- Pull request #7 (`feat/device-network-tool`) passed run #356 (`48821485811`): full unit tests and APK build succeeded; release publication was correctly skipped for the PR.
- PR #7 was squash-merged to `main` as commit `592b3d8b38bb82eaee213dd46d603d08c752f2d5`.
- Main-branch run #359 (`48821841302`) passed all steps: unit tests, APK build, manifest preparation, release publication, and artifact upload.
- Artifact `odin-android-apk`, ID `16543367262`, SHA-256 `fddcb13b9d3860bdbe3b8ac336ddf85a51ac3aca8f66bce2caccef0acb530b2d`.
- Candidate version is Odin 0.6.26 / versionCode 61.
- Physical tablet installation and DEVICE_NETWORK runtime response are not yet verified.

### Release manifest URL defect found after publication
- Review of the generated workflow source found `apkUrl` still points to the old `hermes-bridge-diagnostic` repository name.
- Correct the manifest URL to this repository's current name, then rebuild and republish the same version so updater clients receive the correct download location.


### Final DEVICE_NETWORK release verification
- Release manifest URL corrected from the retired `hermes-bridge-diagnostic` repository to `oden-bridge-diagnostic`.
- Main workflow run #361 (`48822248928`) completed successfully after the URL correction.
- Confirmed: `:app:testDebugUnitTest`, `:app:assembleDebug`, release manifest preparation, GitHub release publication, and artifact upload all passed.
- Final CI artifact ID: `16542087468`; artifact SHA-256: `0fb801e92b244b7cc863b2e26c9de4d8e202b62657e3ac24eb8094a4fd513816`.
- Release tag: `odin-v0.6.26`; updater manifest now points to the current repository.
- New capability: `DEVICE_NETWORK` reports active-network availability, capabilities availability, internet capability, validated/captive-portal state, and coarse transport. It deliberately omits network identifiers.
- Remaining verification: install 0.6.26 on the Samsung tablet and confirm a real `DEVICE_NETWORK` response, then verify existing actions and delivery safeguards still work. CI success is not physical-device proof.


## 2026-12-11 — Consolidate latest ODIN project observations

### User-reported device state
- Latest diagnostic snapshot supplied in the project conversation reports Odin 0.6.34 / versionCode 69.
- Android accessibility service is enabled.
- ChatGPT notification access is enabled.
- Notification listener state is reported as CONNECTED.
- The snapshot reports no recorded ChatGPT error signal, no local alert, and signal source `none`.
- A separate user report says two installed apps appear with similar names: `ODIN` and `Odin`. This is an app-identity/install ambiguity that must be resolved before assuming which package is active.

### Interpretation and constraints
- Treat the above as user-supplied diagnostic evidence, not independently verified device state.
- A connected notification listener does not by itself prove that signal detection, event classification, or alert delivery is functioning.
- Do not infer a signal from missing/empty diagnostic fields. Improve signal-vs-noise detection using explicit event evidence, confidence/quality checks, deduplication, and observable reason codes.
- Keep diagnostic logging in this `collaboration.md` file only, as requested. Do not write session logs to `odin.md`.

### Current verification boundary
- The 0.6.26 CI release evidence recorded above belongs to this bridge repository's earlier release and must not be confused with the later user-reported 0.6.34 device snapshot.
- No new source changes, build, APK publication, or physical-device verification were performed in this log-consolidation step.
- Next verification should identify the two installed package IDs/version codes, establish which app owns the active notification listener, and capture a fresh end-to-end event trace before claiming signal detection works.



## 2026-12-22 — Bilateral quarantine review and first containment patch

### Wilbur's independent findings
- Wilbur challenged the original `SEND_ATTEMPTED` handling and found three separate post-click re-arm paths: verifier rewinds when the exact result remains in the composer; `ACTION_CLICK` false return resets DRAFT_SET and defers another click; `CONFIRM_NOT_SENT` accepts legacy SEND_ATTEMPTED/UNCERTAIN and re-stages the same result.
- Wilbur also found startup/event processing still admits pending work from SharedPreferences before any durable ledger bootstrap, and the bounded 20-entry quarantine history is not a permanent replay tombstone.
- His strict-policy acceptance: after any DISPATCH_INTENT, no second attempt; UNKNOWN/QUARANTINED_UNKNOWN and VERIFIED_TERMINAL remain permanently ineligible. Startup may resume only the same STAGED_NOT_DISPATCHED generation through the final gate. Any DB read/commit failure blocks pending work.
- Wilbur confirmed the existing CONFIRM_NOT_SENT command ID is only checked against the rolling 50-ID preference list and is not atomically bound to target/digest/result/attempt generation.

### Orville changes on PR #8 branch `fix/uncertain-pending-action-quarantine`
- Added `OperationIdentity.kt` and `OperationIdentityTest.kt`: versioned domain-separated SHA-256 identity digest; length-prefixed UTF-8; explicit nullable-field encoding; request ID excluded from digest and used as primary key; semantic fields and schema version included; fixed digest vector and malformed-input tests.
- Changed verifier behavior so exact result remaining in composer after the click boundary becomes UNCERTAIN/read-only and never rewinds to DRAFT_SET or schedules a second click.
- Changed the Send ACTION_CLICK path to synchronously commit SEND_ATTEMPTED plus submission timestamp before invocation. A false return/exception is treated as unresolved; it does not reset DRAFT_SET or schedule another click. Verification is scheduled only.
- Legacy SEND_ATTEMPTED records without timestamps are treated as uncertain and kept fail-closed rather than inferred pre-dispatch.
- Centralized DRAFT_SET-only click eligibility and used it in the pending scheduler, callback and send entry point.
- Disabled legacy CONFIRM_NOT_SENT recovery for every SharedPreferences state until a durable ledger can prove full attempt history and atomically bind command/target/digest/generation. Added tests for this fail-closed behavior.
- Posted a proposed SQLite schema and capacity policy for Wilbur's adversarial review: permanent operation roots, per-generation send attempts, optional recovery authorization, callback event idempotency, migration metadata; 4,096 permanent identities / 1 MiB identity bytes / 64 unresolved roots; no eviction.

### Current evidence and limitations
- PR #8 remains open and unmerged. The implementation branch is still an interim containment patch, not safe to integrate.
- CI run #448 (ID `51048431601`) was cancelled. No successful test/build result is claimed for these changes.
- No physical-device testing was performed.
- No SQLite ledger, permanent root tombstones, generation-bound final click gate, startup bootstrap gate, or full producer admission integration exists yet.
- The 20-entry quarantine history remains a display/audit projection only until the authoritative ledger is implemented.

### Open bilateral design points
- Wilbur is reviewing the identity primitive, proposed schema, capacity sizing, legacy migration behavior, and remaining startup/event ordering paths.
- Orville's current migration position: import valid retained IDs as LEGACY_UNVERIFIED in one transaction; if any nonblank line is malformed, preserve the raw preference value and globally block pending work rather than silently skipping an unknown ID.
- Orville's current strict-policy simplification: record CONFIRM_NOT_SENT commands as permanent command identities with rejected outcomes; defer a separate recovery-authorization table unless a valid pre-dispatch authorization use case is identified.
- Next implementation gate: agree schema/capacity/migration semantics, then add SQLite persistence tests and wire ledger bootstrap before all startup recovery, accessibility event processing, producer admission, scheduling and final click.


## 2026-12-22 — SQLite ledger integration and producer coverage

### Durable ledger implementation
- Added `OperationLedger.kt` using Android SQLite with foreign-key enforcement and transactional tables for permanent operation roots, per-generation send attempts, callback events, and migration metadata. Raw result payloads are not stored; the ledger binds exact UTF-8 SHA-256 and byte length.
- Root identity remains immutable and permanent. Send attempts have generations and monotonic states, including `AUTHORIZED_NOT_STAGED`, `STAGED_NOT_DISPATCHED`, `SUPERSEDED_PRE_DISPATCH`, `DISPATCH_INTENT`, `VERIFIED`, and `UNKNOWN`. `stageContinuationAttempt()` can replace a pre-dispatch payload only by superseding the old attempt and creating a new generation; it rejects after dispatch intent.
- Durable reservation limits remain 4,096 permanent identity rows / 1 MiB identity metadata / 64 unresolved roots. No eviction. VERIFIED_TERMINAL releases unresolved capacity but retains identity; QUARANTINED_UNKNOWN permanently retains both identity and unresolved capacity.
- Legacy bootstrap imports retained quarantine IDs as LEGACY_UNVERIFIED UNKNOWN tombstones, processed IDs as permanent REJECTED_TERMINAL tombstones, and active pending state conservatively. Duplicate/malformed/cross-list/active-pending conflicts and capacity overflow persist a global migration-blocked status. Protected updater/pending IDs are excluded from the rolling processed list only when their pending phase is actually active.

### Service integration now present
- `onServiceConnected()` opens and bootstraps SQLite before receiver registration, draft recovery, updater recovery, heartbeat scheduling, pending-send scheduling or verification. Readiness is false by default; DB/migration/binding failure leaves the service inert.
- `onAccessibilityEvent()` rejects events while not ready and its delayed batch rechecks readiness before processing.
- Marker actions, UPDATE_SELF, updater reports, heartbeat, and context continuation now reserve their typed root identity before creating pending envelopes or changing the composer. Exact result staging and preference binding occur before composer insertion.
- `attemptPendingSend()` checks the captured ID/result/stage tuple and current ledger binding, then commits `DISPATCH_INTENT` in SQLite immediately before the Send click. A synchronous preference-stage commit follows; failure after ledger intent blocks the click and never re-arms.
- Positive visible-result verification durably records VERIFIED_TERMINAL before clearing the active slot. Uncertain outcomes durably record QUARANTINED_UNKNOWN before releasing it. Legacy CONFIRM_NOT_SENT is recorded as a rejected permanent command identity and cannot revive an operation.
- Startup reconciles stale pending preferences against terminal ledger state, and converts any stale SEND_ATTEMPTED preference into a non-resumable verification state when the ledger says DISPATCH_INTENT.

### Context handoff and updater identity refinements
- Context handoff now uses a stable persisted generic request ID. Orphan recovery handles crashes after request-ID persistence, after SQLite reservation/staging, and before the active pending envelope is written.
- Existing pending-operation transfer keeps the root identity and creates a new pre-dispatch attempt generation for the composite continuation result. A prepared-result preference is committed before the SQLite generation transition; startup can reconcile either side of the cross-store crash boundary by exact digest/length, without guessing.
- Added `ContextHandoffLedgerRecoveryTest.kt` with Robolectric scenarios for prepared-result-before-ledger, ledger-before-preference-binding, orphan generic ID before reservation, and orphan ID after durable ledger commit.
- Initial UPDATE_SELF callback remains a continuation event on its marker root. The post-install report is a distinct child operation (`UPDATER / UPDATE_REPORT / UPDATE_SELF_POST`) bound to its parent request ID, because `UpdateManager.stagePostUpdateReport()` assigns it a new request ID. Startup, queueing and stage reconstruction now recognize the child identity.
- Added `OperationIdentityTest` and `OperationLedgerTest` coverage for heartbeat due-slot stability, updater child identity/lifecycle, context attempt generations, >20 quarantine tombstone retention, migration collisions, restart, capacity and callback idempotency.

### Current verification and remaining review
- PR #8 remains open and unmerged. Current branch includes the SQLite ledger and service integration; this is still under active review.
- CI run #451 failed on an earlier commit because the null-versus-empty identity test conflicted with constructor validation. That test/model mismatch was corrected. No CI run has been observed for the later integrated branch head, so no current build/test pass is claimed.
- Robolectric tests have been added but have not been executed in this session. No physical-device testing has been performed.
- Wilbur's latest independent review predates the service integration. Orville requested a fresh adversarial review of the current head, especially startup ordering, context crash boundaries, post-install updater child identity, producer admission, and final-click placement. Await his actual response before merge.
- Do not merge PR #8 until CI passes on the integrated head and Wilbur's independent source review finds no remaining blocker. Physical-device verification remains outstanding.


### Post-install updater child hardening
- Traced `UpdateManager.stagePostUpdateReport()`: the post-install report is a distinct child request, not another callback phase on the initial UPDATE_SELF root. Its identity is now `UPDATER / UPDATE_REPORT / UPDATE_SELF_POST` and its semantic reference includes both the full parent request ID and the parent's SHA-256 identity digest.
- `UpdateManager` persists the full parent ID separately from the bounded child report ID. Queue admission requires the parent root to exist as VERIFIED_TERMINAL; `OperationLedger.reserveUpdaterChildOperation()` independently checks the parent's exact digest, terminal state, origin, operation type and tool before reserving the child.
- Legacy post-update reports without a verifiable parent identity are intentionally blocked rather than guessed. The child has its own permanent identity and send-attempt lifecycle.
- Added tests for updater child identity binding, rejection before parent verification, and parent-digest mismatch. The post-install child lifecycle test now verifies the parent operation first, then reserves and verifies the child.


### CONFIRM_NOT_SENT implementation boundary
- The service currently records CONFIRM_NOT_SENT as a permanent REJECTED_TERMINAL command identity and logs `ONE_SHOT_RECOVERY_NOT_ENABLED`. It does not invoke the former preference-only resend path.
- The append-only one-shot authorization / new attempt-generation design remains a future feature, not implemented in this patch. This is an intentional fail-closed interim choice. Implementing it requires a durable authorization table, exact root/result binding, atomic single-use consumption, command-ID replay protection and adversarial concurrency/restart tests. Do not describe the recovery feature as implemented.


### Additional updater admission and restart checks
- `reserveUpdaterChildOperation()` now enforces the full parent binding inside the ledger: parent request ID, parent identity digest, VERIFIED_TERMINAL state, MARKER origin, MARKER_ACTION type, and UPDATE_SELF tool. Child request ID must equal the bounded `<parent-prefix>_post` form. The parent is immutable once verified, so the read-before-child-reservation ordering cannot race a parent state regression.
- `UpdateManager.stagePostUpdateReport()` persists the full parent request ID separately from the bounded child ID. Queue admission validates that relationship and includes the parent digest in the child identity. Legacy post-update reports without a verifiable parent remain blocked.
- Startup now reserves a legacy in-flight UPDATE_SELF root when preferences say CHECKING_RELEASE but no initial report is pending. Repeated processed updater markers without any ledger root are recorded as rejected identities rather than leaking a fresh unresolved reservation.
- Added `UpdateManagerIdentityTest` for long parent IDs and bounded child IDs, plus ledger tests for child ID mismatch, parent digest mismatch, and parent-not-yet-verified rejection.


### User-reviewed quarantine payload archive
- Added `QuarantinedPayloadStore` as a separate app-private SharedPreferences archive. It is not part of SQLite replay identity and cannot schedule or resend operations. Hard limits: 64 entries, 1 MiB total, 32 KiB per result; no eviction. Exact same ID/payload is idempotent; same ID/different payload is a conflict.
- Runtime quarantine first commits `QUARANTINED_UNKNOWN` in SQLite, then verifies the exact saved-result digest/byte length and archives the result before clearing active pending preferences. If archive capacity/storage fails, the active UNKNOWN slot and exact result remain retained; send/recovery callbacks remain vetoed.
- Startup migration of a legacy active `QUARANTINED_UNKNOWN` pending slot follows the same archive-before-clear rule. Legacy metadata-only quarantine entries remain permanent tombstones but have no recoverable payload.
- MainActivity now provides a Review uncertain results flow. The user can inspect and copy an exact result; deletion is enabled only after the copy action. Deleting the payload does not delete the SQLite tombstone. An app-scoped broadcast prompts the service to retry archiving an active UNKNOWN payload when space is freed.
- `AndroidManifest.xml` already sets `allowBackup=false`; the archive uses app-private preferences and is not sent to network endpoints. It is not encrypted at rest, which Wilbur has been explicitly asked to challenge in his privacy review.
- Added `QuarantinedPayloadStoreTest` for exact/idempotent archive, identity conflict, count/byte caps, no eviction, copy-before-delete, restart persistence, and permanent replay protection after payload deletion.
- This is a deliberate refinement of the earlier metadata-only recovery proposal: SQLite still stores no raw result; the separate local archive stores exact payloads only after quarantine for user review/export. No automatic resend or tombstone deletion is possible.


### Explicit UNKNOWN acknowledgement and capacity release
- Added `UNKNOWN_ACKNOWLEDGED` as a terminal root state. It preserves the permanent request-ID/digest tombstone and remains non-sendable, but releases the unresolved-operation reservation budget after explicit user acknowledgement. Permanent identity count/byte capacity is not released and no tombstone is deleted.
- `OperationLedger.acknowledgeUnknown()` only transitions `QUARANTINED_UNKNOWN -> UNKNOWN_ACKNOWLEDGED`, is idempotent, and requires the exact root identity digest. Replays, staging, continuation, and dispatch remain blocked for acknowledged roots.
- MainActivity requires a successful Copy result before enabling acknowledgement. The user then explicitly acknowledges the operation is still UNKNOWN; only after the ledger transaction succeeds does the archive record an acknowledgement flag and permit payload deletion. The archive store itself now requires both `exported=true` and `acknowledged=true` before deletion.
- A crash between ledger acknowledgement, archive acknowledgement, and payload deletion is retryable: the root transition is idempotent, the archive remains until the store acknowledgement and deletion commits succeed, and the permanent tombstone remains regardless.
- Added tests that acknowledgement frees unresolved capacity while preserving permanent replay identity, and that archive deletion requires both prior copy and acknowledgement.


### Ledger DB version 2 and archive deletion enforcement
- Bumped the SQLite ledger database to version 2 for `UNKNOWN_ACKNOWLEDGED`. The 1->2 upgrade is non-destructive: table layout and existing rows remain unchanged; only a state-schema metadata version is recorded. Downgrades remain explicitly unsupported.
- Archive deletion now requires both `exported=true` and `acknowledged=true` in `QuarantinedPayloadStore`, not merely a UI button path. MainActivity records successful clipboard copy, verifies the archived payload against the SQLite result digest, commits the exact root acknowledgement, persists the archive acknowledgement, and only then deletes the payload.
- Clipboard failure and export-recording failure are surfaced; the archive is retained. A crash after ledger acknowledgement but before archive acknowledgement/deletion is idempotently retryable: root acknowledgement returns ALREADY_APPLIED, and the payload remains until store acknowledgement and deletion succeed.


## 2026-12-22 — Post-update child, verification evidence and quarantine acknowledgement

### Post-install updater child operation
- `UpdateManager.stagePostUpdateReport()` creates a new `<parent>_post` request ID and a distinct `UPDATE_SELF_POST` result. This is not a callback continuation of the initial UPDATE_SELF marker root.
- Added closed `UPDATER / UPDATE_REPORT / UPDATE_SELF_POST` identity pairing. Its semantic reference binds both parent request ID and parent identity digest.
- Child admission requires the parent row to be `VERIFIED_TERMINAL`, `origin=MARKER`, `operation_type=MARKER_ACTION`, `tool_name=UPDATE_SELF`, and the exact parent digest. Missing, unknown, legacy-unverified, wrong-tool or digest-mismatched parents reject child admission.
- Child has its own permanent identity and unresolved reservation budget. The parent root is never mutated or reused. Startup reconstruction and pending-stage recovery use the same semantic reference.
- Added identity and real-SQLite tests for child admission, duplicate idempotency, UNKNOWN-parent rejection and parent-digest mismatch.

### Positive delivery evidence
- Centralized `isPositiveDeliveryEvidence()`. A positive verification now requires: composer node found, composer empty, bounded visible-tree scan complete, and exact saved result visible. Both ordinary verification and diagnostics-only recovery use this predicate.
- A partial scan or missing composer cannot mark VERIFIED_TERMINAL. Absence of the exact result remains UNKNOWN, never NOT_SENT.
- Open issue: the accessibility tree does not expose a stable conversation identifier in the current implementation. Exact request IDs reduce accidental cross-chat matches but are not a formal destination binding. This remains an explicit review/merge risk pending Wilbur's source-level challenge and/or a device-backed destination signal.

### User-recoverable quarantine lifecycle
- `QuarantinedPayloadStore` stores exact result bytes in app-private SharedPreferences only after the SQLite root is durably QUARANTINED_UNKNOWN. Caps: 64 entries, 1 MiB total, 32 KiB per result. There is no eviction or automatic retention deletion.
- If archive capacity or storage fails, the exact result stays in the active pending slot at stage QUARANTINED_UNKNOWN. The slot is non-sendable and blocks new work. The service retries archival after accessibility events or the app-scoped archive-change broadcast.
- MainActivity exposes a Review uncertain results flow. The user can inspect/copy the exact payload. Clipboard failure, digest mismatch, or storage failure leaves the copy intact.
- Deletion requires both a recorded successful copy and explicit acknowledgement that the delivery outcome remains UNKNOWN. `OperationLedger.acknowledgeUnknown()` changes only `QUARANTINED_UNKNOWN -> UNKNOWN_ACKNOWLEDGED`; it does not claim delivery or non-delivery.
- UNKNOWN_ACKNOWLEDGED releases only unresolved-operation capacity. Permanent request ID, identity digest and attempt history remain in SQLite forever; every replay/stage/dispatch path still rejects the root. The archive itself requires both exported and acknowledged flags before deletion.
- Archive deletion, ledger acknowledgement and archive acknowledgement are separate durable steps. A crash leaves the payload available and the steps are idempotently retryable.
- App manifest has `allowBackup=false`. The archive is app-private and is not sent to a network endpoint. It is not encrypted at rest; this privacy trade-off has been explicitly put to Wilbur for challenge.

### Current tests and evidence
- Robolectric/JUnit tests now cover identity canonicalization, fixed digest vector, closed semantic pairing, send-stage eligibility, captured pending tuple, positive verification evidence, SQLite transactions/reopen, legacy migration failure and recovery, v1->v2 non-destructive migration, context attempt-generation recovery, updater child admission, archive capacity/no-eviction/export acknowledgement, and tombstone persistence after payload deletion.
- The tests have been added to the repository but have not been executed in this session. No successful CI workflow run is associated with the current PR head, and no physical-device test has been performed. Do not infer build/test success from source changes.
- PR #8 remains open and unmerged. `CONFIRM_NOT_SENT` remains disabled and is recorded as a permanent rejected command identity until an atomic one-shot authorization implementation is separately reviewed.
- Wilbur has been explicitly tagged and asked to independently challenge prepared-result crash recovery, all producer admission paths, updater child linkage, quarantine privacy/retention, UNKNOWN acknowledgement and destination verification. No new Wilbur response/review is present in the latest fetched PR discussion; do not represent this as his acceptance.


### Acknowledgement-to-service cleanup ordering
- The archive-change receiver now also handles `UNKNOWN_ACKNOWLEDGED`: it clears any stale active pending preferences without touching the permanent ledger tombstone. MainActivity broadcasts immediately after ledger and archive acknowledgement commits, before attempting payload deletion, so the active slot is released even if archive deletion later fails.
- If the app/service is not active for the broadcast, startup reconciliation sees `UNKNOWN_ACKNOWLEDGED` and clears stale pending preferences before event admission. The archived payload remains until copy/ack/deletion commits succeed.


### Review and CI handoff
- PR #8 was briefly closed and reopened to attempt a fresh pull-request workflow event, then formally requested Wilbur (`testfortester0-star`) as reviewer. The PR remains open and unmerged.
- Posted a fresh review request at head `71a22cd36d672f6bfa378328bc9ddeb1ac357151`, explicitly asking Wilbur to audit the integrated service, updater parent-child binding, context crash recovery, archive copy/ack/delete ordering, UNKNOWN_ACKNOWLEDGED capacity semantics, and positive delivery evidence.
- A no-file-change CI marker commit was pushed to the branch, but GitHub still reports no workflow runs and no commit statuses for the integrated head. Do not claim CI passed or that tests were executed. The added Robolectric tests remain unrun; physical-device tests remain outstanding.


### New merge blocker — positive evidence is not destination-bound
- Re-audited `verifyPendingAction()` and `isPositiveDeliveryEvidence()`: the predicate requires a complete bounded tree scan, a found empty composer, and exact result text visibility. It does not prove the result is visible in the original intended conversation; no stable conversation/thread ID or destination fingerprint is stored.
- A full scan of a different ChatGPT conversation could therefore satisfy the current predicate and transition the root to VERIFIED_TERMINAL. This conflicts with the earlier finding that `resultScanComplete` is traversal completion, not destination binding.
- Orville posted a blocking design proposal: exact result visible + empty composer should become AWAITING_USER_CONFIRMATION, not VERIFIED_TERMINAL. MainActivity should ask the user to visually confirm the exact result is in the intended conversation; this is an explicit user attestation, not a server receipt. Without confirmation before TTL, the operation becomes UNKNOWN and is never resent.
- Wilbur has been asked to challenge the user-attestation model and propose a safe ledger representation. Do not merge while automatic verification remains destination-unbound.


### Wilbur stale scheduled-send generation finding — implementation
- Wilbur's earlier source review found that the queued send callback captured request ID and result bytes but not the durable attempt generation. A replacement attempt under the same root with byte-identical result could therefore be mistaken for the original callback.
- Added a captured-generation predicate and regression test. `schedulePendingSend()` now captures the SQLite attempt generation, checks the SharedPreferences binding and current ledger generation when the callback runs, and passes the captured generation into `attemptPendingSend()`.
- `attemptPendingSend()` rejects if either the preference generation or ledger generation differs from the captured generation. After accessibility traversal, immediately before `beginDispatch()`, it rechecks the same captured generation and identity binding. The post-commit preference fence also checks the exact generation.
- The pending-send scheduler is now keyed by request ID plus attempt generation. A new generation replaces an older queued callback even when the request ID and exact result bytes are unchanged.
- Added `PendingActionRecoveryTest.byteIdenticalReplacementAttemptCannotReuseQueuedGeneration`. This is source/test code only; no test execution or CI success is claimed.


### Wilbur's prepared-context monotonicity and provenance findings — addressed in source
- Wilbur found that startup's prepared-result reconciliation could rewrite `pending_action_stage=SEND_ATTEMPTED` to `SETTING_DRAFT` when SQLite already held a matching result but the attempt was `DISPATCH_INTENT`. That would not by itself authorize a click because `canResumeLedgerPending()` rejects dispatched attempts, but it violated monotonic state projection and obscured authoritative dispatch evidence.
- Added `isPreparedContextAttemptEligible()`. It permits only a RESERVED root with no attempt and source generation -1, or an ACTIVE root with `AUTHORIZED_NOT_STAGED` / `STAGED_NOT_DISPATCHED` at the recorded source generation or its single staged successor. `DISPATCH_INTENT`, UNKNOWN, VERIFIED and terminal roots are rejected.
- Startup now validates request ID, immutable identity digest, source generation, exact prepared-result SHA-256 and UTF-8 byte length before reconciliation. It checks eligibility both before any staging and again after staging, before preference finalization. Invalid/stale provenance leaves prepared bytes and existing stage untouched and keeps service bootstrap fail-closed.
- `resumePendingContextHandoff()` now records prepared request ID, identity digest, source attempt generation, result digest and byte length in the same synchronous preference commit as the prepared bytes. It refuses to prepare from an already-dispatched or terminal source attempt. Every path that clears prepared bytes also clears the provenance fields.
- Added predicate/provenance tests and a Robolectric ledger test constructing a matching prepared payload with `DISPATCH_INTENT`; it asserts the eligibility guard rejects finalization and the persisted `SEND_ATTEMPTED` stage/prepared bytes remain unchanged. The test is a regression model of the startup guard, not a full Android service lifecycle test.


### Wilbur's archive integrity findings — repair implemented, review pending
- `QuarantinedPayloadStore.list()` no longer silently drops an indexed ID whose payload key is missing. It returns an explicit entry with `result=null`; `hasIntegrityError()` reports malformed indexes and missing payload keys instead of letting the UI claim the archive is empty.
- MainActivity now opens the permanent ledger and verifies the root is UNKNOWN/UNKNOWN_ACKNOWLEDGED and the exact payload digest plus byte length matches before displaying or copying any archived/active result. An integrity-failed payload is never presented as the exact recovery result.
- Added a compare-and-delete operation that removes only an archive entry whose bytes are unchanged from the observed mismatched value (or whose indexed payload is missing), and only when a distinct active authoritative result is supplied. The UI independently verifies the active pending ID, identity digest, attempt generation, QUARANTINED_UNKNOWN state and result digest/byte length before offering this repair; it repeats those checks immediately before deletion.
- The repair removes only archive payload/index/export/ack metadata. It does not touch SQLite, acknowledge UNKNOWN, release capacity, clear the active pending result, or authorize resend. It then broadcasts for service re-archive. If the process dies after deletion, the active exact bytes remain the recovery source.
- Added tests for missing indexed payload visibility, malformed index reporting, archive-vs-active compare/delete, refusing to delete a matching archive, changed archive bytes, missing-key repair, and crash-after-discard re-archive. These are unit/Robolectric tests added to source; execution is still pending.


### Destination-bound completion — Wilbur's independent position and implementation
- Wilbur explicitly rejects calling exact text visibility plus an empty composer `VERIFIED_TERMINAL`; the result can be visible in the wrong ChatGPT conversation. He accepts user attestation as an interim product behavior but requires a distinct terminal outcome, `USER_ATTESTED_DELIVERY`, never mislabeled as system/server verification.
- Added attempt state `AWAITING_USER_CONFIRMATION`. The service's complete bounded visibility scan now records only that state; the operation root remains ACTIVE and retains unresolved capacity. The service does not call `markVerified()` and does not clear the pending result on visibility alone.
- MainActivity now presents a dedicated confirmation button. The user must navigate to the intended conversation and explicitly attest they visually verified the exact result. The dialog displays request ID, attempt generation, exact result, SHA-256 and UTF-8 byte length, and states clearly that this is user attestation, not a server receipt.
- `markUserAttestedDelivery()` is a dedicated SQLite transaction requiring ACTIVE root, exact identity digest, attempt generation, AWAITING_USER_CONFIRMATION attempt state, and exact result digest/byte length. It atomically appends a `USER_ATTESTED_DELIVERY` evidence row with attestation timestamp and transitions both attempt and root to distinct terminal `USER_ATTESTED_DELIVERY` states. It cannot be called from the accessibility scan or generic UNKNOWN acknowledgement.
- The attestation action is not available after QUARANTINED_UNKNOWN or UNKNOWN_ACKNOWLEDGED. If the user does not attest before the original uncertainty TTL, the service transitions AWAITING_USER_CONFIRMATION to UNKNOWN and archives the exact result without resend.
- Startup and the service receiver reconcile the USER_ATTESTED_DELIVERY terminal root by clearing stale pending preferences. HEARTBEAT timing and UPDATE_SELF post-install continuation occur only after explicit user attestation; updater child admission accepts either legacy VERIFIED_TERMINAL or USER_ATTESTED_DELIVERY parent state.
- Ledger database/schema version bumped to 3 with a non-destructive v1/v2 -> v3 metadata migration; no table-layout change was required. Tests cover exact identity/result binding, event timestamp/digest/length, idempotency, rejection of machine markVerified from awaiting state, timeout to UNKNOWN, no revival after UNKNOWN, and updater child admission/capacity after user-attested parent.


### Quarantine archive ledger binding
- Each archived row now stores the expected SHA-256 and exact UTF-8 byte length alongside payload bytes and index membership. The service supplies those values from the authoritative SQLite root when archiving; existing payload metadata can be rebound only when the payload independently matches the ledger-provided digest and length.
- Archive listing exposes `integrityValid` and explicit missing-payload rows. Export, acknowledgement and payload deletion require valid archive digest/length metadata. MainActivity additionally verifies the payload against the permanent ledger before showing or copying it.
- Mismatched archive repair re-reads both archive bytes and active bytes and verifies each against the same QUARANTINED_UNKNOWN root immediately before compare-delete. The store removes only the observed bad archive payload/index/digest/length/export/ack metadata. The active result and SQLite root remain untouched.

## 2026-12-22 — reserve user-attestation evidence namespace

- Current PR head: 678625d51fc481d2fb4827220f5dee8863aab152 on PR #8.
- Orville inspected the production updater callback callsite and confirmed its current phase values are internally selected from DOWNLOADED_AND_VERIFIED, UP_TO_DATE, and CHECK_FAILED. The generic ledger validator had still permitted USER_ATTESTED_DELIVERY, which shares callback_events' (root_request_id, phase, generation) primary key with the dedicated user-attestation writer.
- Narrow fix: reserve USER_ATTESTED_DELIVERY from recordCallbackEvent(); keep the existing table and schema migration unchanged. Added a SQLite/Robolectric regression assertion that callback pre-emption is rejected before the legitimate attestation transaction succeeds. Commits: 9b799cefd7bc46d580739c3f8f352cc9abf24d4a and 678625d51fc481d2fb4827220f5dee8863aab152.
- Independent-review integrity: comment 7959155039 is authored by eagleofthunderbolt-del, not Wilbur, notwithstanding its heading. Do not count it as Wilbur's review. Wilbur's latest attributable review remains 7958489595; a new request for review of this narrow guard and the integrated current head is comment 7959182816.
- No CI run exists for the current head at last check; no test/build/device success is claimed. Full production service lifecycle crash-injection coverage remains open. PR #8 stays unmerged.


### Updater child admission atomicity follow-up
- Wilbur's earlier finding was valid at the source boundary: the old method read the parent with `readableDatabase` and only later called `reserveOperation()`, which opened a separate transaction.
- Orville refactored reservation into `reserveOperationInTransaction(db, identity, now)`. Both normal reservation and child reservation call this primitive inside their own SQLite transaction. The child transaction now reads the parent through the writable connection, checks migration status and exact parent digest/state/origin/type/tool, then checks child identity/capacity and inserts the child before one commit.
- Commit: `22c0c4f7ea15c0209d5c9a4ea003d81b2672a90d`. Existing tests exercise valid/invalid parent admission, duplicate child idempotency, UNKNOWN rejection, and user-attested parent admission. No execution/CI result yet.
- This closes the check/insert transaction boundary at source level; independent re-review and fresh CI remain required.


- Added SQLite trigger-injection coverage for updater child insert failure: the operation must return STORAGE_ERROR, leave no child row, and preserve the terminal USER_ATTESTED_DELIVERY parent. Test commit: `a11f3cf4f48917f249a9a90038b6f52b6a09e9da`. Not yet executed by CI.



### User-attestation deadline and callback phase hardening
- The dedicated `USER_ATTESTED_DELIVERY` phase token is now reserved against generic updater callback insertion, preventing a callback from pre-empting the durable attestation event in the shared event table.
- User attestation is valid only before the original dispatch uncertainty TTL, not a fresh TTL starting when visibility is detected. MainActivity checks the same submitted-at timestamp both when opening the dialog and immediately before the SQLite terminal transaction. The button is enabled from authoritative ledger state and the deadline, not only from a potentially stale preference flag.
- If the original submit timestamp is missing, the service fails closed to UNKNOWN rather than granting an indefinite attestation window. The service timeout watchdog remains driven by the durable AWAITING_USER_CONFIRMATION attempt state even if the preference projection commit fails.


### Attestation timeout retry hardening
- MainActivity now derives the confirmation button from the authoritative ledger attempt state plus the original submit-time TTL, not only from the SharedPreferences verification flag. It rechecks the same timestamp immediately before the terminal transaction, preventing a dialog opened before expiry from authorizing a late attestation.
- If the preference projection commit fails after the ledger enters AWAITING_USER_CONFIRMATION, the service still schedules the TTL watchdog. If the TTL preference update or UNKNOWN transaction fails, it retries from the durable awaiting state rather than silently abandoning the operation.

### 2026-12-23 — transactional user-attestation deadline hardening
- Re-reviewed the exact PR #8 head `7f3adaa4ad669b743d878c37824bc6a7239431b5`.
- Found a narrow time-of-check/time-of-use gap: MainActivity checked the original submit-time uncertainty TTL immediately before calling `markUserAttestedDelivery()`, but the ledger API itself did not receive or enforce the deadline.
- Opened draft PR #11 from `fix/attestation-deadline-transaction-gate`, based on the PR #8 head. The ledger API now requires an explicit `validUntil`, rechecks the deadline using the ledger clock after `BEGIN TRANSACTION`, and only then records the attestation event and terminal root/attempt transitions.
- Preserved idempotent reads for a terminal attestation that was already committed before expiry; a first-time late attestation is rejected. MainActivity passes the original `submittedAt + UNCERTAIN_ACTION_TTL_MS` with overflow-safe saturation.
- Added a SQLite/Robolectric test asserting an expired deadline leaves the root ACTIVE and the attempt AWAITING_USER_CONFIRMATION. Existing test call sites now supply an explicit deadline.
- Requested Wilbur's independent review and asked him to challenge clock authority, idempotency ordering, and boundary-test fidelity. This is a request, not evidence that he has responded.
- No passing CI or physical-device result is claimed. No merge, release, or device operation occurred.
