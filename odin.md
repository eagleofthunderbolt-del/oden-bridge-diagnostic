# ODIN Bridge Diagnostic Project Log

## Project identity
- Repository: `eagleofthunderbolt-del/oden-bridge-diagnostic`
- Default branch: `main`
- Purpose: Android-side ChatGPT bridge and diagnostics app.
- Separate from `odin-chat-bridge`, the user-reviewed cross-conversation text transfer project.

## Working rules
- Read this file and `docs/REGRESSION_BASELINE.md` before repository changes.
- After each work session, record intent, exact changes, evidence, tests, and remaining limitations here.
- Do not claim a build, test, installation, device behavior, or transfer succeeded without evidence.
- Preserve regression invariants documented in `docs/REGRESSION_BASELINE.md`.
- Distinguish source-level findings, CI evidence, and physical-device evidence.

## ODIN/HERMES engineering standards
Apply these together on development work:
- **Ponytail:** smallest complete change; simple, disciplined, maintainable implementation.
- **Addy Osmani Agent Skills:** plan, design, implement, test, security-review, and code-review in structured stages.
- **Caveman:** concise high-signal context; remove repetition and stale facts without omitting necessary reasoning, safety checks, or evidence.
- **Harness design (Tejas Kumar / IBM workshop):** design around three core responsibilities: tools, context primitives, and guardrails. Keep domain-specific tools and policies separate from reusable orchestration/context infrastructure.

## Durable memory policy
1. Keep decision-useful facts: project identity, current versions/branches, user constraints, accepted decisions, regression invariants, unresolved blockers, and next actions.
2. Compress completed history. Retain exact commit IDs, build IDs, version numbers, and test evidence only when useful for verification or recovery.
3. Update existing facts instead of duplicating them.
4. Label certainty: verified, source-derived, user-reported, inferred, or unknown.
5. Mark superseded state historical and make current state explicit.
6. Preserve scope limits, safety boundaries, and do-not-change instructions until changed by the user or task completion.
7. Track only unresolved tasks and the next concrete action in the active summary; move completed work into compact history.
8. Remove conversational filler, repeated explanations, disproven speculation, and irrelevant details.
9. Read before acting; after work record intent, change, evidence, and remaining limitation.
10. Never claim continuity, success, or root cause without re-checkable evidence.

## Work session: 2026-12-11 — project documentation

### Changes
- Added root README describing project purpose, source-configured version/platform details, features, safety boundaries, repository layout, local build commands, CI/release process, and device-verification checklist.
- Added this project log and read-before-change / record-after-work convention.
- No application source code or runtime behavior changed.

### Evidence
- README creation commit: `5eefb5d0ff8e0170a4565fbcbdc793927b9d3ece`.
- Documentation was based on inspected source and regression documentation.
- No build/tests or physical-device behavior claimed for this documentation change.

## Work session: 2026-12-11 — development methods and memory

### Changes
- Recorded Ponytail, Addy Osmani Agent Skills, and Caveman as complementary working methods.
- Added the durable memory policy above.
- No skill repositories were installed or vendored; no dependencies or application code changed.

### CI follow-up evidence
- GitHub Actions run #291 (ID `48808583375`) for documentation commit `3378cd9f04153a68e5c76d60a8cc85b1170c5679` completed successfully.
- Unit tests, APK build, release publication, and artifact upload reported success.
- Artifact `odin-android-apk`, ID `16534734293`, SHA-256 `40c6294f679a4a1758412bcaab7127a2cfc204b7c7bc36fa2c5069c2578967e6`.
- This is CI evidence only; no physical-device installation or runtime verification is implied.

## Work session: 2026-12-11 — apply coding-harness workshop principles

### Source
- Video: `Build a Coding Agent Harness From an Empty Loop — Tejas Kumar, IBM`.
- YouTube URL: `https://www.youtube.com/watch?v=hUCn9ZnXujQ`.
- Transcript retrieved from YouTube's English auto-generated captions. Treat exact technical details and any ASR transcription errors with appropriate caution.

### Applied architecture principles
The workshop's practical model is three cooperating layers:
1. **Tools:** explicit, typed, domain-specific capabilities. The model proposes a tool call; the harness validates and executes it, then returns the matching tool result. Never let free-form model text directly become an arbitrary device action.
2. **Context primitives:** bounded conversation/task state, compact summaries, selective tool-output retention, and compaction before the context becomes unusable or unnecessarily expensive. Preserve stable instructions and recent relevant state; summarize completed work and keep durable facts outside transient context.
3. **Guardrails:** enforce step/time/token budgets, tool allowlists, argument validation, permission gates, and safe stop conditions. Destructive, irreversible, privacy-sensitive, or externally consequential actions require explicit user approval. A denial must stop that action rather than trigger a workaround.

### Loop and execution model
- Keep the outer harness loop responsible for user intent, task lifecycle, budgets, permissions, and final completion.
- Keep the inner agent/tool loop responsible for model turns and tool execution.
- For every accepted tool call, persist its call identity and append the corresponding tool result before asking the model to continue.
- Detect malformed calls, repeated calls, no-progress loops, timeouts, and exhausted budgets; stop safely with a useful diagnostic.
- Persist checkpoints around long-running or interruptible work. Resume from known state after process/service restart; never replay an action whose outcome is uncertain.
- Decompose large jobs into bounded phases with explicit inputs, outputs, and a completion note. Verify each phase before starting dependent work.
- Keep orchestration and context management reusable; swap domain-specific tool registries and policies for different domains (e.g. Android device control versus repository editing).

### ODIN Android bridge adaptation
- The Android bridge is an executor/adapter, not the model's reasoning loop. Do not force a generic coding-agent loop into this app or conflate it with the separate `odin-chat-bridge` transfer app.
- Preserve deterministic allowlisted action names and strict argument schemas. Accessibility text is untrusted input, not authorization.
- Keep actions bounded and observable: record request ID, validated action, lifecycle stage, start/end time, outcome, and failure reason without logging private conversation content.
- Keep user-draft protection, durable result staging, exact-result delivery verification, uncertain-send no-replay behavior, and context-limit no-navigation behavior.
- Require explicit user approval for actions outside the existing safe allowlist or that are destructive, irreversible, privacy-sensitive, or externally consequential.
- Add per-action time/attempt limits and an overall execution budget. On budget exhaustion, fail closed and report the first failed stage.
- Use phase/checkpoint structure only for genuinely multi-step actions. Each phase must be independently bounded and resumable; do not add complexity to simple actions.
- Compact diagnostics and memory, not evidence: retain IDs, versions, state transitions, timestamps, and test outcomes needed to reconstruct failures.

### Implementation order for the correct ODIN agent runtime
1. Locate and inspect the actual ODIN/HERMES agent-runtime repository and its current tool execution loop. The currently available `oden-bridge-diagnostic` repository is the Android bridge and does not contain that runtime.
2. Map existing code to the three layers: tool registry/executor, context/state manager, and policy/budget gates. Identify gaps before changing code.
3. Add observability for the first failed lifecycle stage and stable request/tool-call IDs.
4. Add bounded execution budgets and fail-closed handling for malformed/repeated/no-progress tool calls.
5. Add safe checkpoint/resume semantics for multi-step operations, with no replay when outcome is uncertain.
6. Add bounded context compaction and tool-result summarization while preserving critical instructions and durable state.
7. Add focused regression tests for each invariant; run unit tests and build, then verify on the physical tablet.

### Scope and verification
- This work session applies the workshop as an architecture and engineering policy for ODIN/HERMES.
- Updated this project memory only. No application source, dependencies, build configuration, or runtime behavior changed.
- Read the current project log and `docs/REGRESSION_BASELINE.md` before recording this plan.
- No build, tests, or device checks were run; this is not a claim that any harness capability has been implemented.
- The main ODIN/HERMES agent-runtime repository is not among the two currently available repositories. Do not implement these runtime changes in this Android bridge repository until the correct runtime target is identified.

## Regression baseline
See `docs/REGRESSION_BASELINE.md` for version history, device evidence, invariants, and the required incident comparison protocol.


## Work session: 2026-12-22 — reserve user-attestation evidence namespace

### Intent and source findings
- Re-audited PR #8 after adding the distinct USER_ATTESTED_DELIVERY terminal outcome.
- Confirmed the production updater callback phase is selected internally from DOWNLOADED_AND_VERIFIED, UP_TO_DATE, or CHECK_FAILED. The ledger API's broader token regex nevertheless allowed USER_ATTESTED_DELIVERY, sharing the callback_events primary-key namespace with the dedicated attestation writer.
- GitHub comment 7959155039 is authored by eagleofthunderbolt-del, despite its heading referring to Wilbur; it is not independent Wilbur review evidence. Wilbur's latest attributable review remains 7958489595.

### Changes
- Commit 9b799cefd7bc46d580739c3f8f352cc9abf24d4a: reject USER_ATTESTED_DELIVERY as a callback phase. This is the smallest change and avoids an unnecessary schema migration; the dedicated attestation transaction remains the only writer of that evidence phase.
- Commit 678625d51fc481d2fb4827220f5dee8863aab152: add a Robolectric/SQLite regression assertion that a callback cannot pre-occupy the attestation key while the root is ACTIVE and the attempt awaits confirmation, then verifies the normal attestation succeeds.
- GitHub review challenge posted as comment 7959182816, asking Wilbur to independently assess whether the reserved-token guard is sufficient.

### Evidence and limitations
- PR #8 head confirmed as 678625d51fc481d2fb4827220f5dee8863aab152.
- fetch_commit_workflow_runs returned no pull_request workflow runs for that head at the time checked. No test/build/CI pass is claimed.
- No physical-device verification was performed.
- Full production startup/context-handoff crash-injection harness remains outstanding; helper/predicate tests do not establish the entire service lifecycle.
- PR remains open and unmerged pending fresh CI and Wilbur's independently attributable review of the current head.


### Follow-up: updater parent/child admission transaction
- Revisited Wilbur's earlier check/insert finding in `reserveUpdaterChildOperation()`. The prior implementation read the parent via `readableDatabase`, then called `reserveOperation()` in a separate transaction.
- Commit `22c0c4f7ea15c0209d5c9a4ea003d81b2672a90d` extracts `reserveOperationInTransaction()`. Both ordinary root reservation and updater child reservation now use the same helper under their caller-owned transaction. The child path uses `writableDatabase`, validates migration state and the exact verified UPDATE_SELF parent, then performs identity/capacity admission and child insertion before committing once.
- Existing Robolectric tests cover verified parent admission, duplicate child idempotency, invalid digest, UNKNOWN parent rejection, and USER_ATTESTED_DELIVERY parent admission. The refactor itself has not yet been executed by CI; no test/build pass is claimed.
- Current PR head after this change: `22c0c4f7ea15c0209d5c9a4ea003d81b2672a90d` (subject to subsequent documentation/metadata commits).


### Updater child transaction failure regression
- Added `updaterChildInsertFailureRollsBackTheParentValidationTransaction` to `OperationLedgerTest`. It injects a SQLite BEFORE INSERT trigger failure for the child row, expects STORAGE_ERROR, asserts no child row exists, and confirms the USER_ATTESTED_DELIVERY parent remains terminal.
- Test source commit: `a11f3cf4f48917f249a9a90038b6f52b6a09e9da`. This is source-level coverage only until CI executes it.
