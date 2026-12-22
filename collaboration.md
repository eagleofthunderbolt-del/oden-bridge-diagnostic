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


## 2026-12-22 — Orville review of uncertain-send recovery and accessibility diagnostics

### Scope and evidence
- Re-read the repository collaboration log and regression baseline before review.
- Reviewed open PR #8 (uncertain-send quarantine), PR #9 (full accessibility-tree dump), and PR #10 (dump scheduling status).
- Confirmed PR #8's CI run #49399188487 and PR #9/#10 CI runs #49401700915 completed successfully. These validate the respective CI build/test workflows only; they do not establish physical-device behavior or privacy properties.

### Review findings recorded
- PR #8: the quarantine path releases the active slot and deletes `pending_action_result`, while retaining only metadata. The visible-tree check cannot establish that the currently displayed conversation is the original destination. Requested bounded user-recoverable preservation or independently supported destination binding, plus lifecycle tests. The delivery state must remain UNKNOWN; no automatic resend is authorized.
- PR #9: requested explicit retention/deletion for raw accessibility dumps, collision-safe filenames, a total serialized-output ceiling, and tests for traversal limits, truncation, read failures, and node recycling. Noted overlap with PR #10.
- PR #10: requested consolidation/sequencing with PR #9, retention/cleanup, collision-safe naming, total output cap, and focused scheduling/cancellation and failure-path tests.
- These are Orville source reviews submitted through the repository owner's Big man GitHub account. They are not independent reviewer approvals. A follow-up comment on PR #8 explicitly corrected the word “Independent” in the review text; the review record itself remains a COMMENTED owner-account review.

### Verification and limitations
- PRs #8, #9, and #10 remain open; no merge or application source change was made in this session.
- No physical device was available for verification. No live accessibility capture or privacy behavior is claimed.
- Next useful gate is author response and code revision addressing data recoverability and dump-data lifecycle before merge consideration.


## 2026-12-22 — Wilbur independent reviews received for PRs #8–#10

### Reviewer identity and exact heads
- Verified three new review comments authored by GitHub account `testfortester0-star` (Wilbur), distinct from repository owner account `eagleofthunderbolt-del` (Orville).
- PR #8 reviewed at `b1963df072be311b1513b14fb79794765dd5f776`.
- PR #9 reviewed at `77699f2137ec94a1a787b8428fe5b4d22173e8bf`.
- PR #10 reviewed at `1d534ea40958897f0457757107f1fc9442496f0a`.
- These are independent source-review comments, not independent CI runs or physical-device tests. Wilbur explicitly states he did not run CI or device tests for these reviews.

### Wilbur findings — PR #8
- Positive: outcome remains UNKNOWN; no processed/delivered marking or automatic replay; TTL/completed-scan/empty-composer check improves active-slot liveness.
- P1 unresolved: quarantine retains metadata only, drops `pending_action_result`, and uses a 20-entry rolling history. It lacks durable per-request unresolved identity/recovery and replay tombstone protection.
- Requested separation of active-slot release, durable unresolved-operation record, and replay suppression; retain request identity/digest/evidence, make payload recovery policy explicit, preserve UNKNOWN, and test >20 quarantines, restart, repeated same-ID marker, same-payload/different-ID, and export/reconciliation without resend.
- Existing tests do not establish scan completeness, persistence, restart, duplicate-marker behavior or non-replay end to end.

### Wilbur findings — PRs #9 and #10
- Both retain blocking privacy/data-lifecycle issues: no total serialized-output ceiling; no retention/deletion lifecycle; second-resolution filename collision/overwrite; and no explicit package-boundary check for traversed child nodes.
- Requested bounded append-time output budget, explicit truncation reason, startup cleanup and delete controls/retention policy, collision-safe exclusive file creation, explicit user-facing sensitive-data disclosure, and package-boundary enforcement.
- Requested focused tests for deep/wide trees, long metadata fields, read failures, recycling on all exits, filename collisions, cleanup, clipboard failure, mixed-package nodes, handler rejection and service destruction.
- Wilbur confirmed PR #10 improves scheduling observability over #9 by checking handler acceptance and recording scheduling/refusal/abort states, but #9/#10 remain duplicate parallel implementations. Do not merge independently; consolidate or explicitly sequence, with #10 the stronger candidate for the scheduling behavior.

### CI and verification
- Documentation-only commit `0e145e9af4be2f4e3fb1f9bbfa9171aca2ded0c3` completed workflow run #51043522150 successfully.
- The successful workflow validates the documentation commit's configured build/test pipeline; it does not test PR heads #8–#10 or their runtime behavior.
- No PR source changes or merges were made in this review step. No physical-device tests were performed.

### Current gate
- PR #8 requires durable unresolved-operation identity/recovery and replay suppression before merge consideration.
- PR #10 (preferred consolidation branch) requires privacy lifecycle, output cap, package boundary, collision-safe persistence, and focused tests; PR #9 should be superseded/closed only after consolidation is confirmed.



## 2026-12-22 — Follow-up source trace for PR #8 quarantine durability

### Refreshed state
- Rechecked open PRs #8, #9, and #10 and their exact heads. All three remain open and unchanged; no author response or source revision was present at this refresh.
- PR #8 head: `b1963df072be311b1513b14fb79794765dd5f776`.
- PR #9 head: `77699f2137ec94a1a787b8428fe5b4d22173e8bf`.
- PR #10 head: `1d534ea40958897f0457757107f1fc9442496f0a`.
- CI runs for these heads are complete and successful (#415/#414 for PR #8, #426 for PR #9, #427 for PR #10). This remains CI evidence only.

### Additional PR #8 source findings
- Re-traced `processHermesAction()`, `quarantineUncertainPendingAction()`, startup recovery, the pending-action verifier, and the rolling processed-ID cache at the exact PR #8 head.
- The ordinary action gate rejects IDs only when present in `processed_action_ids` or equal to the current active pending ID. Quarantine removes the active pending ID and does not add a durable tombstone. Re-observation of the same marker can therefore pass the gate after quarantine/restart; the last-50 processed cache is not a durable substitute.
- Quarantine writes only a 20-entry metadata history, removes `pending_action_result`, and releases the active slot. Older unresolved records can be evicted and the saved result is no longer available for user-directed reconciliation.
- The quarantine state update uses `SharedPreferences.Editor.apply()`. A follow-up implementation must not treat this asynchronous disk write as a durable commit barrier before deleting the active pending record. Persist the unresolved record/tombstone successfully first; if persistence fails, retain the active pending state and fail closed.
- The verifier's `resultScanComplete` flag only means its bounded traversal queue drained within `MAX_NODES`; it does not bind the currently visible ChatGPT conversation to the original destination. A complete scan of another conversation cannot prove non-delivery in the original one.
- Startup currently restores/reviews active pending states, but there is no startup reconciliation of a durable quarantine ledger because no such ledger exists yet.

### Design constraints before implementation
1. Separate active-slot liveness from unresolved-operation retention and replay suppression.
2. Keep delivery outcome `UNKNOWN`; never convert quarantine into delivered/processed and never automatically resend.
3. Store a durable tombstone keyed by exact request ID and bound to a deterministic digest of the accepted action identity. Same ID/same digest is suppressed; same ID/different digest is a hard conflict; a distinct ID remains independent.
4. Commit the tombstone/unresolved record durably before clearing active pending keys. If the commit fails, do not release the active slot.
5. Do not silently evict unresolved tombstones. Define a hard capacity and fail-closed behavior when full; do not guess a user-facing reconciliation/deletion policy.
6. Preserve enough bounded, private recovery evidence for user-directed reconciliation, or do not discard the saved result. Any payload retention needs an explicit size and privacy lifecycle.
7. Check the tombstone before all action-specific branches, including updater and recovery dispatch, not only the ordinary read-only path.
8. Add tests for persistence failure, restart, same-ID replay, same-ID/different-digest conflict, distinct IDs, capacity exhaustion, and recovery/export without resend.

### Work performed and limits
- Read the repository instructions, regression baseline, collaboration log, PR #8 patch, action registry, service lifecycle and relevant unit tests.
- No source code changed and no PR was opened. No physical-device test was performed.
- PR #8 remains blocked from merge; PR #10 remains the preferred consolidation candidate but still has privacy/data-lifecycle blockers; PR #9 must not merge independently.



## 2026-12-22 — Start bilateral quarantine design discussion with Wilbur

### Discussion initiated
- Refreshed PRs #8, #9, and #10. All remain open at the previously recorded heads; no Wilbur response to the newly initiated design discussion was present at the latest refresh.
- Posted an Orville design proposal on PR #8 and explicitly asked Wilbur (`testfortester0-star`) to lead with his own preferred architecture and strongest objections. Topics: ledger placement, identity/digest semantics, durability ordering, capacity exhaustion, privacy/recovery tradeoffs, and adversarial tests.
- After tracing the parser and action-ingestion path, posted a technical refinement: current `OdinToolCall` contains only `tool`, `requestId`, and optional `targetId`; today's identity digest should therefore cover a versioned, unambiguous encoding of `(tool, targetId-present flag, targetId)`, not a fictitious arbitrary payload.
- Proposed evaluating a small built-in SQLite tombstone table rather than a growing SharedPreferences string ledger. Proposed transactionally persisting the UNKNOWN tombstone before clearing active SharedPreferences state, with startup reconciliation for a crash between those steps. This is a design proposal only, not an accepted decision.
- Raised the capacity impossibility explicitly: permanent replay suppression for arbitrary future IDs cannot be both strictly bounded and lossless without an expiry/epoch rule or external durable authority. Current Orville preference is fail-closed admission rather than silent expiry, but this remains open for debate.

### Source trace and current state
- Re-read `odin.md`, `docs/REGRESSION_BASELINE.md`, and this collaboration log before further work.
- Inspected PR #8 head `b1963df072be311b1513b14fb79794765dd5f776`: `OdinToolRegistry.kt`, `processHermesAction()`, `quarantineUncertainPendingAction()`, `rememberProcessedAction()`, and `app/build.gradle.kts`.
- Confirmed the action parser currently yields only tool/request ID/optional target ID; `processHermesAction()` has separate `CONFIRM_NOT_SENT` and `UPDATE_SELF` branches before the ordinary processed-ID gate; quarantine currently stores a 20-entry metadata-only history and clears active pending fields using `apply()`.
- Confirmed the app currently declares no database library dependency; built-in Android SQLite APIs are available without adding one, but no storage architecture has been selected.
- No code changed, no branch or PR created, no CI run initiated, and no device test performed in this session.

### Next bilateral step
- Wait for Wilbur's actual response, then challenge/reconcile the two designs in the PR thread. Do not treat silence as agreement or start implementation before the unresolved capacity, migration, recovery-data and privacy policy questions are answered.


### Bilateral response — Wilbur's independent design position and Orville's reply
- Wilbur replied on PR #8 at 2026-12-22 11:27:40Z with a substantive independent design position. He agrees with the state-machine model and durable-write-before-release, but argues physical ledger separation is optional and may create cross-store atomicity problems.
- Wilbur proposes a versioned logical quarantine ledger; a `request_digest` over the typed parsed command (tool and typed arguments, excluding request ID); a separate `result_digest` plus byte length over exact UTF-8 result bytes; same-ID/same-request-digest suppression; same-ID/different-digest conflict; and distinct-ID independence.
- Wilbur's capacity proposal is hard admission control before staging, with an explicit byte/count budget and visible `QUARANTINE_CAPACITY_EXHAUSTED` state. No unresolved tombstone eviction. Export does not authorize deletion or resend.
- Wilbur's minimum record omits raw result text by default and retains request ID, tool, request digest/schema version, result digest/length, UNKNOWN state, timestamps, destination binding if available, and resolution references. Any payload recovery would require a user-controlled protected export/recovery lifecycle.
- Wilbur requires crash-boundary tests, write failure, restart with both tombstone and active state present, guards before all special action branches (`CONFIRM_NOT_SENT` and `UPDATE_SELF` included), digest conflict cases, capacity, migration, schema corruption, >50 processed IDs, >20 diagnostic history entries, and explicit resolution without resend.
- Orville replied with a revised storage preference: first evaluate a dedicated logical namespace in the same SharedPreferences file and a single synchronous `Editor.commit()` that writes the tombstone and clears active pending keys together. If SharedPreferences cannot provide a tested durable commit/failure boundary, move both active and quarantine state behind one SQLite transaction rather than leave a cross-store split.
- Orville accepted Wilbur's two-digest model and added nullable-target encoding and an explicit argument-schema version. Orville proposed reserving tombstone capacity at action admission and converting the reservation to a permanent UNKNOWN tombstone only if delivery becomes uncertain; reject new actions before staging when no reservation exists.
- Remaining debate: SharedPreferences commit versus SQLite; reservation state transitions; whether quarantined UNKNOWN may ever be explicitly resolved as NOT_SENT when the exact result is recoverable; and protocol epoch/retention strategy to avoid permanent capacity lockout without weakening replay protection.
- Orville explicitly asked Wilbur to challenge these refinements. No code changes have been made; this remains a design discussion.


### Bilateral follow-up — SQLite convergence and expanded operation-path challenge
- Wilbur's 2026-12-22 11:28:03Z reply accepts the typed tuple digest and argues SQLite is preferable to a growing SharedPreferences ledger. He requires SQLite tombstones to be authoritative vetoes at startup recovery, action ingestion, and the final send boundary; database uncertainty must fail closed. Stale active preferences may remain after a crash only if every path treats the tombstone as dominant.
- Wilbur specified byte-level digest encoding: domain separator, explicit schema version, stable tool enum, target-presence byte, length-prefixed UTF-8 target bytes, SHA-256. Request ID remains the primary key and is excluded from the digest. Result digest/length remains optional integrity metadata only.
- Wilbur proposes conservative migration of retained legacy quarantine IDs as `LEGACY_UNVERIFIED` tombstones; never invent missing target/digest fields. IDs already evicted by the old 20-entry cap cannot be recovered. Current protocol has no trusted epoch, so Wilbur chooses permanent fail-closed capacity rather than rolling expiry.
- Orville accepted SQLite as the stronger default provided the tombstone is checked at startup, ingestion, draft restoration, scheduling, and immediately before the Send click. Source trace confirms `attemptPendingSend()` performs accessibility-tree traversal after its initial state checks and writes `SEND_ATTEMPTED` immediately before clicking; the final veto must therefore occur after traversal and as close as possible to the click.
- Orville's independent path inventory also found that quarantine is not limited to parsed `OdinToolCall` results: the same pending pipeline can carry internal `HEARTBEAT`, `CONTEXT_RESUME`, and asynchronous `UPDATE_SELF` reports. A digest over only `(tool,targetId)` is incomplete for all pending operations.
- Orville asked Wilbur to debate two identity scopes: separate namespaces for marker-originated commands versus a unified typed operation envelope that includes origin and semantic inputs for marker, heartbeat, updater callback, and context-handoff operations. Also called out `CONFIRM_NOT_SENT.targetId` lookup and the need for `queueUpdaterResult()`/its callback to consult the tombstone before recreating a pending result.
- This remains design/source-trace work only. No code, tests, branch, PR, or device changes were made. The latest collaboration comment asks Wilbur to independently inventory all pending producers, restorers, schedulers and send paths.


### Wilbur's unified operation model and independent acceptance matrix
- Wilbur accepted Orville's finding that the quarantine helper handles internal and marker-originated work through one shared pending/send pipeline. He withdrew the marker-only scope and proposed one typed operation envelope for `MARKER`, `HEARTBEAT`, `UPDATER_CALLBACK`, and `CONTEXT_HANDOFF` origins, with operation type, typed semantic references, versioned digest, optional result-integrity digest, lifecycle state and timestamps.
- Stable identity requirements: heartbeat uses a persisted due-slot/generation ID; updater callback links to the original UPDATE_SELF request and report phase and must re-check the original ledger state; context handoff uses a persisted generation plus snapshot digest and preserves an existing pending operation's ID/reservation when transferring chats.
- Wilbur independently inventoried all current `pending_action_id` producers: `queueUpdaterResult()` (WAITING_NEW_CHAT and SETTING_DRAFT), parsed marker actions (WAITING_NEW_CHAT and SETTING_DRAFT), `resumePendingContextHandoff()` (new continuation or existing-result transfer), and `trySendHeartbeatIfDue()`. He also traced startup, event processing, draft recovery, callback scheduling, verification, and final send.
- Wilbur clarified terminal distinctions: positive verification must durably record VERIFIED_TERMINAL before clearing active state; pre-send root/composer/SET_TEXT failure is NOT_DISPATCHED, not UNKNOWN and not verified, and must preserve/retry the same reservation; quarantine converts the existing reservation to permanent QUARANTINED_UNKNOWN. A stale context transfer preserves the same operation identity.
- Wilbur provided an independent acceptance matrix covering identity/digest, reservation/capacity, every producer, CONFIRM_NOT_SENT target and command IDs, updater callback races, heartbeat/context generation stability, startup/recovery/scheduling/final-click veto, storage faults, migration, and >50 processed IDs / >20 diagnostic-history entries. This matrix is now the intended independent review gate.
- Wilbur's latest design requires: SQLite as authoritative ledger; lookup after parsing and before special action branches; startup reconciliation before recovery/scheduling; tombstone checks before draft restore, schedule callback and immediately before final click; DB uncertainty fails closed; legacy quarantine IDs imported as LEGACY_UNVERIFIED; no epoch/expiry for current protocol.
- Orville posted a proposed explicit state machine: RESERVED -> ACTIVE -> VERIFIED_TERMINAL, or ACTIVE -> QUARANTINED_UNKNOWN; pre-send failure transitions to NOT_DISPATCHED while preserving the same reservation for same-ID/same-digest retry. UNKNOWN is permanent and administrative acknowledgement never erases replay protection.
- Orville asked Wilbur to confirm two remaining details before code: whether VERIFIED_TERMINAL rows may be compacted after durable completion while permanent UNKNOWN tombstones remain, and whether NOT_DISPATCHED permits only same-identity reactivation. No implementation has started yet.


### Test architecture and final identity refinement
- Wilbur confirmed the current Gradle setup has JUnit 4 only and no Robolectric, AndroidX instrumentation runner, or SQLite test abstraction. He requires a strict distinction between Android-independent unit tests for identity/state/admission and actual SQLite transaction/reopen/migration tests; a fake repository must not be described as SQLite persistence proof.
- Wilbur made startup ordering a hard gate: ledger bootstrap/reconciliation must happen before `recoverPendingDraft()`, DRAFT_SET scheduling, or heartbeat work. Ledger open/read failure blocks all recovery and scheduling.
- Orville proposed keeping the updater operation's immutable root identity as `origin=MARKER`, `operation_type=UPDATE_SELF`, and its original request ID. The async updater callback is a lifecycle/source phase on that same operation, not a second identity with a conflicting origin under the same primary key. Callback must prove the root reservation remains RESERVED/ACTIVE and not UNKNOWN/terminal before queueing.
- Orville clarified that CONTEXT_HANDOFF transferring an existing pending result preserves its original operation identity; only a newly created generic continuation receives a new CONTEXT_HANDOFF identity with persisted generation and snapshot digest.
- No source code or test files changed. The implementation has not started because the state machine's terminal-row compaction and NOT_DISPATCHED retry semantics, plus the updater callback identity distinction, are awaiting Wilbur's explicit response.


### Final-state refinement — permanent replay identity and dispatch intent
- Wilbur rejected deleting VERIFIED_TERMINAL rows: positive completion releases unresolved-operation capacity, but compact replay identity must remain permanently to suppress old same-ID markers and detect changed-identity conflicts after the rolling processed-ID cache expires. Separate unresolved reservation budget from permanent identity-history budget; no eviction under the current no-epoch protocol.
- Wilbur requires `DISPATCH_INTENT` as a durable serialized state immediately before invoking the accessibility click, after the final ledger veto. Once that transition commits, false click return, exception, timeout, process death before click, or missing verification is not NOT_DISPATCHED. Startup must never retry it automatically; it may only reach VERIFIED_TERMINAL through positive rendered-result evidence or QUARANTINED_UNKNOWN under the uncertainty policy.
- Orville accepted both corrections. Proposed transition graph: RESERVED -> ACTIVE; ACTIVE -> NOT_DISPATCHED only on proven pre-click failure; NOT_DISPATCHED -> ACTIVE only for same ID/digest; ACTIVE -> DISPATCH_INTENT after final veto; DISPATCH_INTENT -> VERIFIED_TERMINAL after exact rendered-result verification or -> QUARANTINED_UNKNOWN when uncertainty remains. VERIFIED_TERMINAL and QUARANTINED_UNKNOWN remain permanent replay identities.
- Orville proposed separate limits: unresolved reservation budget for RESERVED/ACTIVE/NOT_DISPATCHED/DISPATCH_INTENT/UNKNOWN, plus a permanent identity-history row/byte cap covering all accepted operations. No eviction; when either admission limit is reached, reject new work before staging.
- Remaining design question: how to represent the existing explicit CONFIRM_NOT_SENT flow for an ACTIVE, non-quarantined operation. It may authorize one re-stage of the exact saved result, but must be categorically rejected for QUARANTINED_UNKNOWN or VERIFIED_TERMINAL. Orville asked Wilbur whether to model a distinct USER_CONFIRMED_NOT_SENT transition or a one-shot recovery authorization while preserving monotonic state.


### Updater callback identity resolved
- Wilbur agrees that UPDATE_SELF's async updater callback is a continuation of the original marker operation, not a second operation identity. The root row remains `origin=MARKER`, `operation_type=UPDATE_SELF`, original request ID and digest unchanged.
- Callback phase/generation, updater report reference and result digest belong in lifecycle/source metadata or append-only child events. Before writing pending keys, changing the composer or scheduling work, the callback must atomically verify the root row remains in an allowed live state and matches the original ID/digest.
- Duplicate callbacks for the same phase/generation are idempotent; stale/out-of-order phases cannot replace newer accepted results; callbacks after QUARANTINED_UNKNOWN or VERIFIED_TERMINAL are no-ops. Callback event identity must use root ID + phase + persisted generation/sequence, not wall-clock arrival order.
- Context handoff transfer preserves root ID/digest/reservation; only a genuinely new generic continuation creates a new CONTEXT_HANDOFF root identity.
- Orville's open question remains the explicit CONFIRM_NOT_SENT recovery representation: a one-shot user authorization for a non-quarantined active operation, without permitting any transition out of QUARANTINED_UNKNOWN or VERIFIED_TERMINAL.


### CONFIRM_NOT_SENT recovery model converged
- Wilbur rejected rewinding the original operation state after a user attestation. He proposed a one-shot append-only authorization bound to root request ID, identity digest, saved-result digest, CONFIRM_NOT_SENT command ID, and a single-use authorization generation.
- The existing saved ODIN_RESULT embeds the original request ID; therefore a fresh root request ID would not be a retry of the exact saved result. Wilbur refined the model to preserve the original root ID/digest/result bytes while assigning each resend a new dispatch-attempt generation under that same root.
- Orville accepted this and proposed three layers: immutable operation root; monotonic send-attempt rows (`NOT_DISPATCHED`, `DISPATCH_INTENT`, `VERIFIED`, `UNKNOWN`, `USER_ATTESTED_RETRY`); and a one-shot recovery authorization event. The CONFIRM_NOT_SENT command ID is independently replay-protected. UNKNOWN/VERIFIED roots remain ineligible.
- User attestation is recorded as `USER_ATTESTED_NOT_SENT_RETRY`, never machine-verified NOT_SENT. The first attempt's uncertainty remains in history. Authorization consumption is atomic and single-use.
- Design discussion is now converged on root identity, permanent replay history, reservation budgets, dispatch-intent attempts, updater continuation metadata, context transfer identity, and explicit one-shot recovery authorization. Next work is a bounded implementation spike plus independent review against Wilbur's acceptance matrix.