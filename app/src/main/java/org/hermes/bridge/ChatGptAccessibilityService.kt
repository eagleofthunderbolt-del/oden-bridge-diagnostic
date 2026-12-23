package org.hermes.bridge

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

class ChatGptAccessibilityService : AccessibilityService() {
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var operationLedgerReady = false
    private var operationLedger: OperationLedger? = null
    private var scheduledPendingSendId: String? = null
    private var scheduledPendingSendGeneration: Int? = null
    private var pendingSendRunnable: Runnable? = null
    private var scheduledPendingVerificationId: String? = null
    private var pendingVerificationRunnable: Runnable? = null
    private var heartbeatRunnable: Runnable? = null
    private var heartbeatSettingReceiverRegistered = false
    private val heartbeatSettingReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_QUARANTINE_ARCHIVE_CHANGED) {
                retryQuarantinedPayloadArchive()
                return
            }
            val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            val enabled = prefs.getBoolean("heartbeat_enabled", false)
            if (enabled && !prefs.getBoolean(KEY_MONITORING_PAUSED, false)) {
                if (prefs.getString("pending_action_tool", "") == "HEARTBEAT" &&
                    prefs.getString("pending_action_stage", "") == "DRAFT_SET") {
                    schedulePendingSend(500L)
                } else {
                    scheduleHeartbeatCheck(1000L)
                }
            } else {
                heartbeatRunnable?.let(mainHandler::removeCallbacks)
                heartbeatRunnable = null
                // OFF means fully dormant: clear stale due state and never enqueue
                // another heartbeat draft. Keep any already-staged result durable.
                prefs.edit().putBoolean("heartbeat_due", false).apply()
                if (prefs.getString("pending_action_tool", "") == "HEARTBEAT" &&
                    prefs.getString("pending_action_stage", "") == "DRAFT_SET") {
                    pendingSendRunnable?.let(mainHandler::removeCallbacks)
                    pendingSendRunnable = null
                    scheduledPendingSendId = null
                    scheduledPendingSendGeneration = null
                }
            }
            recordEvent(System.currentTimeMillis(), "HEARTBEAT_SETTING_CHANGED", "",
                "enabled=" + enabled)
        }
    }
    private var contextHandoffRetryRunnable: Runnable? = null
    override fun onServiceConnected() {
        super.onServiceConnected()
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        operationLedgerReady = false
        val ledger = try {
            OperationLedger(applicationContext)
        } catch (error: Exception) {
            recordEvent(System.currentTimeMillis(), "OPERATION_LEDGER_BOOTSTRAP_BLOCKED", "",
                "reason=DATABASE_OPEN_FAILED type=" + error.javaClass.simpleName)
            return
        }
        val pendingId = prefs.getString("pending_action_id", null)
        val pendingResult = prefs.getString("pending_action_result", null)
        val pendingTool = prefs.getString("pending_action_tool", null)
        val pendingStage = prefs.getString("pending_action_stage", null)
        val processedIds = prefs.getString("processed_action_ids", "").orEmpty()
        val protectedIds = mutableSetOf<String>()
        pendingId?.let(protectedIds::add)
        if (prefs.getBoolean("updater_initial_report_pending", false)) {
            prefs.getString("updater_initial_report_id", null)
                ?.takeIf { it.isNotBlank() }
                ?.let(protectedIds::add)
        }
        if (prefs.getBoolean("updater_post_update_report_pending", false)) {
            prefs.getString("updater_post_update_report_id", null)
                ?.takeIf { it.isNotBlank() }
                ?.let(protectedIds::add)
        }
        if (prefs.getString("updater_phase", "") == "CHECKING_RELEASE") {
            prefs.getString("updater_request_id", null)
                ?.takeIf { it.isNotBlank() }
                ?.let(protectedIds::add)
        }
        var legacyPending = if (!pendingId.isNullOrBlank() && !pendingResult.isNullOrBlank() &&
            !pendingTool.isNullOrBlank() && !pendingStage.isNullOrBlank()
        ) {
            LegacyPendingOperation(pendingId, pendingTool, pendingStage, pendingResult)
        } else if (pendingId != null || pendingResult != null || pendingTool != null || pendingStage != null) {
            recordEvent(System.currentTimeMillis(), "OPERATION_LEDGER_BOOTSTRAP_BLOCKED", "",
                "reason=INCOMPLETE_LEGACY_PENDING_RECORD")
            ledger.close()
            return
        } else null
        val bootstrapped = ledger.bootstrapLegacyState(
            prefs.getString("quarantined_pending_actions", "").orEmpty(),
            processedIds,
            legacyPending,
            System.currentTimeMillis(),
            protectedProcessedIds = protectedIds
        )
        if (!bootstrapped) {
            recordEvent(System.currentTimeMillis(), "OPERATION_LEDGER_BOOTSTRAP_BLOCKED", "",
                "reason=LEGACY_MIGRATION_OR_DATABASE_FAILURE")
            ledger.close()
            return
        }
        // Recover a generic context continuation whose durable ledger reservation
        // committed before the active pending SharedPreferences envelope was written.
        if (legacyPending == null &&
            prefs.getString("pending_action_id", null) == null &&
            prefs.getBoolean("context_handoff_pending", false) &&
            prefs.getBoolean("context_handoff_action_clicked", false)
        ) {
            val orphanRequestId = prefs.getString("context_handoff_request_id", null)
            if (!orphanRequestId.isNullOrBlank()) {
                val snapshotText = prefs.getString("context_handoff_snapshot", "").orEmpty()
                val continuation = buildString {
                    append("resume-odin\n\n")
                    append("The previous ChatGPT conversation reached its context limit. Continue the user's active task using this partial snapshot of the visible conversation. Older messages may be missing.\n\n")
                    append("ODIN_CONTEXT_SNAPSHOT\n")
                    append(snapshotText)
                }
                val identity = runCatching {
                    contextResumeOperationIdentity(orphanRequestId, snapshotText)
                }.getOrNull()
                if (identity == null) {
                    recordEvent(System.currentTimeMillis(), "OPERATION_LEDGER_BOOTSTRAP_BLOCKED", "",
                        "reason=ORPHAN_CONTEXT_IDENTITY_INVALID")
                    ledger.close()
                    return
                }
                val admission = ledger.reserveOperation(identity, System.currentTimeMillis())
                val root = ledger.snapshot(orphanRequestId)
                if ((admission != LedgerAdmission.CREATED && admission != LedgerAdmission.ALREADY_EXISTS) ||
                    root == null ||
                    (root.rootState != OperationRootState.RESERVED &&
                        root.rootState != OperationRootState.ACTIVE)
                ) {
                    recordEvent(System.currentTimeMillis(), "OPERATION_LEDGER_BOOTSTRAP_BLOCKED", "",
                        "reason=ORPHAN_CONTEXT_ADMISSION_FAILED outcome=" + admission.name)
                    ledger.close()
                    return
                }
                val staged = ledger.stageInitialAttempt(identity, continuation, System.currentTimeMillis())
                if (staged != LedgerTransition.APPLIED && staged != LedgerTransition.ALREADY_APPLIED) {
                    recordEvent(System.currentTimeMillis(), "OPERATION_LEDGER_BOOTSTRAP_BLOCKED", "",
                        "reason=ORPHAN_CONTEXT_STAGE_FAILED outcome=" + staged.name)
                    ledger.close()
                    return
                }
                val snapshot = ledger.snapshot(orphanRequestId)
                if (snapshot == null || !ledger.matchesSavedResult(orphanRequestId, continuation)) {
                    recordEvent(System.currentTimeMillis(), "OPERATION_LEDGER_BOOTSTRAP_BLOCKED", "",
                        "reason=ORPHAN_CONTEXT_RESULT_BINDING_FAILED")
                    ledger.close()
                    return
                }
                val generation = snapshot.attemptGeneration
                val saved = generation != null && prefs.edit()
                    .putString("pending_action_id", orphanRequestId)
                    .putString("pending_action_result", continuation)
                    .putString("pending_action_tool", "CONTEXT_RESUME")
                    .putString("pending_action_semantic_reference", identity.semanticReference)
                    .putString("pending_action_identity_digest", snapshot.identityDigest)
                    .putInt("pending_action_attempt_generation", generation)
                    .putString("pending_action_stage", "WAITING_NEW_CHAT")
                    .putLong("pending_action_detected_time", System.currentTimeMillis())
                    .commit()
                if (!saved) {
                    recordEvent(System.currentTimeMillis(), "OPERATION_LEDGER_BOOTSTRAP_BLOCKED", "",
                        "reason=ORPHAN_CONTEXT_ENVELOPE_COMMIT_FAILED")
                    ledger.close()
                    return
                }
            }
        }
        val inFlightUpdaterId = prefs.getString("updater_request_id", null)
        if (legacyPending == null &&
            prefs.getString("updater_phase", "") == "CHECKING_RELEASE" &&
            !prefs.getBoolean("updater_initial_report_pending", false) &&
            !inFlightUpdaterId.isNullOrBlank()
        ) {
            val updaterIdentity = markerOperationIdentity(inFlightUpdaterId, "UPDATE_SELF")
            if (updaterIdentity == null) {
                recordEvent(System.currentTimeMillis(), "OPERATION_LEDGER_BOOTSTRAP_BLOCKED", "",
                    "reason=IN_FLIGHT_UPDATER_IDENTITY_INVALID")
                ledger.close()
                return
            }
            val admission = ledger.reserveOperation(updaterIdentity, System.currentTimeMillis())
            val updaterRoot = ledger.snapshot(inFlightUpdaterId)
            if ((admission != LedgerAdmission.CREATED && admission != LedgerAdmission.ALREADY_EXISTS) ||
                updaterRoot == null ||
                updaterRoot.identityDigest != updaterIdentity.digestHex() ||
                (updaterRoot.rootState != OperationRootState.RESERVED &&
                    updaterRoot.rootState != OperationRootState.ACTIVE)
            ) {
                recordEvent(System.currentTimeMillis(), "OPERATION_LEDGER_BOOTSTRAP_BLOCKED", "",
                    "reason=IN_FLIGHT_UPDATER_RESERVATION_FAILED outcome=" + admission.name)
                ledger.close()
                return
            }
        }
        // If the active pending envelope vanished but SQLite still records a
        // dispatched attempt, the original payload bytes cannot be reconstructed
        // from the ledger's digest-only record. Keep the service closed rather than
        // silently orphaning the attempt or admitting unrelated send/attestation work.
        // Older SharedPreferences envelopes predate the persisted generation field.
        // The ledger migration represents their single legacy attempt as generation 1.
        // Reconstruct that binding only when the migrated legacy root and exact payload
        // agree; all non-legacy or mismatched envelopes remain fail-closed.
        val persistedPendingGeneration = if (legacyPending != null) {
            prefs.getInt("pending_action_attempt_generation", -1)
        } else {
            -1
        }
        val recoveredPendingGeneration = when {
            legacyPending == null -> null
            persistedPendingGeneration > 0 -> persistedPendingGeneration
            else -> {
                val migratedSnapshot = ledger.snapshot(legacyPending.requestId)
                if (migratedSnapshot?.identityDigest == "LEGACY_UNVERIFIED" &&
                    migratedSnapshot.attemptGeneration == 1 &&
                    ledger.matchesSavedResult(legacyPending.requestId, legacyPending.result)
                ) {
                    1
                } else {
                    null
                }
            }
        }
        if (ledger.hasActiveDispatchedAttemptWithoutEnvelope(
            legacyPending?.requestId,
            legacyPending?.result,
            recoveredPendingGeneration
        )) {
            recordEvent(System.currentTimeMillis(), "OPERATION_LEDGER_BOOTSTRAP_BLOCKED", "",
                "reason=ACTIVE_DISPATCHED_ROOT_WITHOUT_PENDING_ENVELOPE resend=false verification=false attestation=false")
            ledger.close()
            return
        }
        if (legacyPending != null && legacyPending.stage != "WAITING_NEW_CHAT" &&
            legacyPending.stage != "SEND_ATTEMPTED"
        ) {
            val legacySnapshot = ledger.snapshot(legacyPending.requestId)
            if (legacySnapshot?.identityDigest == "LEGACY_UNVERIFIED" &&
                (legacySnapshot.rootState == OperationRootState.RESERVED ||
                    legacySnapshot.rootState == OperationRootState.ACTIVE)
            ) {
                val staged = ledger.stageLegacyAttempt(
                    legacyPending.requestId, legacyPending.result, System.currentTimeMillis()
                )
                if (staged != LedgerTransition.APPLIED && staged != LedgerTransition.ALREADY_APPLIED) {
                    recordEvent(System.currentTimeMillis(), "OPERATION_LEDGER_BOOTSTRAP_BLOCKED", "",
                        "reason=LEGACY_PENDING_STAGE_FAILED state=" + staged.name)
                    ledger.close()
                    return
                }
            }
        }
        var untimedDispatchRecovery: Pair<String, String>? = null
        if (legacyPending != null) {
            var snapshot = ledger.snapshot(legacyPending.requestId)
            if (snapshot == null) {
                recordEvent(System.currentTimeMillis(), "OPERATION_LEDGER_BOOTSTRAP_BLOCKED", "",
                    "reason=ACTIVE_PENDING_LEDGER_ROOT_MISSING")
                ledger.close()
                return
            }
            if (legacyPending.toolName == "UPDATE_SELF_POST" &&
                snapshot.identityDigest == "LEGACY_UNVERIFIED"
            ) {
                recordEvent(System.currentTimeMillis(), "OPERATION_LEDGER_BOOTSTRAP_BLOCKED", "",
                    "reason=LEGACY_POST_UPDATE_PARENT_NOT_PROVEN")
                ledger.close()
                return
            }
            val expectedIdentity = when (legacyPending.toolName) {
                "HEARTBEAT" -> heartbeatOperationIdentity(legacyPending.requestId)
                "UPDATE_SELF_POST" -> {
                    val reference = prefs.getString("pending_action_semantic_reference", null)
                    if (reference.isNullOrBlank()) null else runCatching {
                        OperationIdentity(
                            requestId = legacyPending.requestId,
                            origin = OperationOrigin.UPDATER,
                            operationType = "UPDATE_REPORT",
                            toolName = "UPDATE_SELF_POST",
                            semanticReference = reference
                        )
                    }.getOrNull()
                }
                "CONTEXT_RESUME" -> {
                    val reference = prefs.getString("pending_action_semantic_reference", null)
                    if (reference.isNullOrBlank()) null else runCatching {
                        OperationIdentity(
                            requestId = legacyPending.requestId,
                            origin = OperationOrigin.CONTEXT_HANDOFF,
                            operationType = "CONTEXT_RESUME",
                            toolName = "CONTEXT_RESUME",
                            semanticReference = reference
                        )
                    }.getOrNull()
                }
                else -> markerOperationIdentity(legacyPending.requestId, legacyPending.toolName)
            }
            val identityMatches = snapshot.identityDigest == "LEGACY_UNVERIFIED" ||
                (expectedIdentity != null && snapshot.identityDigest == expectedIdentity.digestHex())
            if (!identityMatches) {
                recordEvent(System.currentTimeMillis(), "OPERATION_LEDGER_BOOTSTRAP_BLOCKED", "",
                    "reason=ACTIVE_PENDING_IDENTITY_MISMATCH")
                ledger.close()
                return
            }

            val preparedResult = prefs.getString("context_handoff_prepared_result", null)
            if (!preparedResult.isNullOrBlank()) {
                val preparedRequestId = prefs.getString("context_handoff_prepared_request_id", null)
                val preparedIdentityDigest = prefs.getString(
                    "context_handoff_prepared_identity_digest", null
                )
                val preparedSourceGeneration = prefs.getInt(
                    "context_handoff_prepared_source_generation", Int.MIN_VALUE
                )
                val preparedResultDigest = prefs.getString(
                    "context_handoff_prepared_result_digest", null
                )
                val preparedResultBytes = prefs.getInt(
                    "context_handoff_prepared_result_bytes", -1
                )
                val preparedMetadataValid =
                    preparedSourceGeneration != Int.MIN_VALUE &&
                    isPreparedContextProvenanceValid(
                        preparedRequestId, legacyPending.requestId,
                        preparedIdentityDigest, snapshot.identityDigest,
                        preparedSourceGeneration, preparedResult,
                        preparedResultDigest, preparedResultBytes
                    ) &&
                    isPreparedContextAttemptEligible(
                        snapshot.rootState, snapshot.attemptState,
                        snapshot.attemptGeneration, preparedSourceGeneration
                    )
                if (!preparedMetadataValid) {
                    recordEvent(System.currentTimeMillis(), "OPERATION_LEDGER_BOOTSTRAP_BLOCKED", "",
                        "reason=PREPARED_CONTEXT_PROVENANCE_OR_ATTEMPT_STATE_MISMATCH")
                    ledger.close()
                    return
                }
                val currentMatches = ledger.matchesSavedResult(
                    legacyPending.requestId, legacyPending.result
                )
                val preparedMatches = ledger.matchesSavedResult(
                    legacyPending.requestId, preparedResult
                )
                val reservedWithoutAttempt = snapshot.rootState == OperationRootState.RESERVED &&
                    snapshot.attemptGeneration == null
                if (!preparedMatches) {
                    if (!currentMatches && !reservedWithoutAttempt) {
                        recordEvent(System.currentTimeMillis(), "OPERATION_LEDGER_BOOTSTRAP_BLOCKED", "",
                            "reason=PREPARED_CONTEXT_BASELINE_MISMATCH")
                        ledger.close()
                        return
                    }
                    val transition = when {
                        snapshot.identityDigest == "LEGACY_UNVERIFIED" &&
                            snapshot.attemptState == SendAttemptState.AUTHORIZED_NOT_STAGED ->
                            ledger.stageLegacyAttempt(
                                legacyPending.requestId, preparedResult, System.currentTimeMillis()
                            )
                        snapshot.attemptGeneration != null ->
                            ledger.stageContinuationAttempt(
                                legacyPending.requestId,
                                snapshot.identityDigest,
                                snapshot.attemptGeneration,
                                preparedResult,
                                System.currentTimeMillis()
                            ).first
                        expectedIdentity != null ->
                            ledger.stageInitialAttempt(
                                expectedIdentity, preparedResult, System.currentTimeMillis()
                            )
                        else -> LedgerTransition.REJECTED
                    }
                    if (transition != LedgerTransition.APPLIED &&
                        transition != LedgerTransition.ALREADY_APPLIED
                    ) {
                        recordEvent(System.currentTimeMillis(), "OPERATION_LEDGER_BOOTSTRAP_BLOCKED", "",
                            "reason=PREPARED_CONTEXT_LEDGER_STAGE_FAILED state=" + transition.name)
                        ledger.close()
                        return
                    }
                    snapshot = ledger.snapshot(legacyPending.requestId)
                    if (snapshot == null || !ledger.matchesSavedResult(
                            legacyPending.requestId, preparedResult
                        ) || !isPreparedContextAttemptEligible(
                            snapshot.rootState, snapshot.attemptState,
                            snapshot.attemptGeneration, preparedSourceGeneration
                        )
                    ) {
                        recordEvent(System.currentTimeMillis(), "OPERATION_LEDGER_BOOTSTRAP_BLOCKED", "",
                            "reason=PREPARED_CONTEXT_DIGEST_MISMATCH")
                        ledger.close()
                        return
                    }
                }
                val generation = snapshot.attemptGeneration
                val finalized = prefs.edit()
                    .putString("pending_action_result", preparedResult)
                    .putString("pending_action_stage", "SETTING_DRAFT")
                    .putString("pending_action_identity_digest", snapshot.identityDigest)
                    .putBoolean("context_handoff_pending", false)
                    .remove("context_handoff_snapshot")
                    .remove("context_handoff_old_action_id")
                    .remove("context_handoff_prepared_result")
                    .remove("context_handoff_prepared_request_id")
                    .remove("context_handoff_prepared_identity_digest")
                    .remove("context_handoff_prepared_source_generation")
                    .remove("context_handoff_prepared_result_digest")
                    .remove("context_handoff_prepared_result_bytes")
                if (generation != null) finalized.putInt("pending_action_attempt_generation", generation)
                else finalized.remove("pending_action_attempt_generation")
                if (!finalized.commit()) {
                    recordEvent(System.currentTimeMillis(), "OPERATION_LEDGER_BOOTSTRAP_BLOCKED", "",
                        "reason=PREPARED_CONTEXT_PREFERENCE_FINALIZE_FAILED")
                    ledger.close()
                    return
                }
                legacyPending = legacyPending.copy(
                    result = preparedResult,
                    stage = "SETTING_DRAFT"
                )
            } else {
                val reservedWithoutAttempt = snapshot.rootState == OperationRootState.RESERVED &&
                    snapshot.attemptGeneration == null
                val currentMatches = ledger.matchesSavedResult(
                    legacyPending.requestId, legacyPending.result
                )
                val deferredHandoff = legacyPending.stage == "WAITING_NEW_CHAT" &&
                    reservedWithoutAttempt
                if (!currentMatches && !deferredHandoff) {
                    recordEvent(System.currentTimeMillis(), "OPERATION_LEDGER_BOOTSTRAP_BLOCKED", "",
                        "reason=ACTIVE_PENDING_RESULT_MISMATCH")
                    ledger.close()
                    return
                }
                if (reservedWithoutAttempt && !deferredHandoff) {
                    if (expectedIdentity == null) {
                        recordEvent(System.currentTimeMillis(), "OPERATION_LEDGER_BOOTSTRAP_BLOCKED", "",
                            "reason=UNSTAGED_PENDING_IDENTITY_UNAVAILABLE")
                        ledger.close()
                        return
                    }
                    val staged = ledger.stageInitialAttempt(
                        expectedIdentity, legacyPending.result, System.currentTimeMillis()
                    )
                    if (staged != LedgerTransition.APPLIED &&
                        staged != LedgerTransition.ALREADY_APPLIED
                    ) {
                        recordEvent(System.currentTimeMillis(), "OPERATION_LEDGER_BOOTSTRAP_BLOCKED", "",
                            "reason=UNSTAGED_PENDING_RECOVERY_FAILED state=" + staged.name)
                        ledger.close()
                        return
                    }
                    snapshot = ledger.snapshot(legacyPending.requestId)
                    if (snapshot == null || !ledger.matchesSavedResult(
                            legacyPending.requestId, legacyPending.result
                        )
                    ) {
                        recordEvent(System.currentTimeMillis(), "OPERATION_LEDGER_BOOTSTRAP_BLOCKED", "",
                            "reason=RECOVERED_PENDING_DIGEST_MISMATCH")
                        ledger.close()
                        return
                    }
                }
            }

            val bindingEditor = prefs.edit()
                .putString("pending_action_identity_digest", snapshot.identityDigest)
            val generation = snapshot.attemptGeneration
            if (generation != null) bindingEditor.putInt("pending_action_attempt_generation", generation)
            else bindingEditor.remove("pending_action_attempt_generation")
            if (!bindingEditor.commit()) {
                recordEvent(System.currentTimeMillis(), "OPERATION_LEDGER_BOOTSTRAP_BLOCKED", "",
                    "reason=ACTIVE_PENDING_LEDGER_BINDING_PERSIST_FAILED")
                ledger.close()
                return
            }
            if (snapshot.rootState == OperationRootState.ACTIVE &&
                snapshot.attemptState == SendAttemptState.AWAITING_USER_CONFIRMATION
            ) {
                if (!ledger.matchesSavedResult(legacyPending.requestId, legacyPending.result) ||
                    !prefs.edit()
                        .putString("pending_action_verification_state", "AWAITING_USER_CONFIRMATION")
                        .commit()
                ) {
                    recordEvent(System.currentTimeMillis(), "OPERATION_LEDGER_BOOTSTRAP_BLOCKED", "",
                        "reason=USER_ATTESTATION_STATE_RECONCILIATION_FAILED")
                    ledger.close()
                    return
                }
            }
            when (snapshot.rootState) {
                OperationRootState.VERIFIED_TERMINAL,
                OperationRootState.USER_ATTESTED_DELIVERY,
                OperationRootState.UNKNOWN_ACKNOWLEDGED,
                OperationRootState.REJECTED_TERMINAL -> {
                    clearPendingAction()
                    recordEvent(System.currentTimeMillis(), "OPERATION_LEDGER_TERMINAL_RECONCILED", "",
                        "id=" + legacyPending.requestId + " state=" + snapshot.rootState.name +
                            " stale_pending_slot_cleared=true")
                }
                OperationRootState.QUARANTINED_UNKNOWN -> {
                    val archiveDigest = snapshot.resultDigest
                    val archive = if (archiveDigest == null) {
                        QuarantineArchiveResult.STORAGE_ERROR
                    } else {
                        QuarantinedPayloadStore(prefs).archive(
                            legacyPending.requestId, legacyPending.result,
                            archiveDigest, snapshot.resultBytes
                        )
                    }
                    if (archive == QuarantineArchiveResult.STORED ||
                        archive == QuarantineArchiveResult.ALREADY_STORED
                    ) {
                        clearPendingAction()
                    } else {
                        prefs.edit()
                            .putString("pending_action_stage", "QUARANTINED_UNKNOWN")
                            .putString("pending_action_verification_state", "ARCHIVE_PENDING")
                            .commit()
                    }
                    recordEvent(System.currentTimeMillis(), "OPERATION_LEDGER_TERMINAL_RECONCILED", "",
                        "id=" + legacyPending.requestId + " state=QUARANTINED_UNKNOWN archive=" +
                            archive.name + " active_payload_retained=" +
                            (archive != QuarantineArchiveResult.STORED &&
                                archive != QuarantineArchiveResult.ALREADY_STORED))
                }
                OperationRootState.ACTIVE -> {
                    if (snapshot.attemptState == SendAttemptState.DISPATCH_INTENT ||
                        snapshot.attemptState == SendAttemptState.AWAITING_USER_CONFIRMATION
                    ) {
                        // The immutable SQLite dispatch timestamp is authoritative.
                        // Never replace it with service-restart time: doing so would
                        // silently extend the user's attestation window after a crash.
                        val durableDispatchAt = snapshot.dispatchIntentAt ?: 0L
                        val awaitingConfirmation =
                            snapshot.attemptState == SendAttemptState.AWAITING_USER_CONFIRMATION
                        val recoveredAt = System.currentTimeMillis()
                        val trustedDispatchTime =
                            !requiresFailClosedUntimedDispatchRecovery(snapshot, recoveredAt)
                        val edit = prefs.edit()
                            .putString("pending_action_stage", "SEND_ATTEMPTED")
                            .putString(
                                "pending_action_verification_state",
                                if (trustedDispatchTime && awaitingConfirmation)
                                    "AWAITING_USER_CONFIRMATION" else "UNCERTAIN"
                            )
                        if (trustedDispatchTime) {
                            edit.putLong("pending_action_submit_time", durableDispatchAt)
                        } else {
                            // No trustworthy T0 means no attestation deadline can be
                            // proven. Quarantine immediately after ledger readiness.
                            edit.remove("pending_action_submit_time")
                            if (requiresFailClosedUntimedDispatchRecovery(snapshot, recoveredAt)) {
                                untimedDispatchRecovery = legacyPending.requestId to legacyPending.toolName
                            }
                        }
                        if (!edit.commit()) {
                            recordEvent(recoveredAt, "OPERATION_LEDGER_BOOTSTRAP_BLOCKED", "",
                                "reason=DISPATCH_INTENT_RECONCILIATION_FAILED")
                            ledger.close()
                            return
                        }
                    }
                }
                OperationRootState.RESERVED -> Unit
            }
        }
        operationLedger = ledger
        operationLedgerReady = true
        untimedDispatchRecovery?.let { (requestId, tool) ->
            val quarantinedAt = System.currentTimeMillis()
            quarantineUncertainPendingAction(
                requestId, tool, "SEND_ATTEMPTED", 0L, quarantinedAt
            )
            if (prefs.getString("pending_action_id", null) == requestId) {
                recordEvent(quarantinedAt, "ACTION_UNTIMED_DISPATCH_QUARANTINE_PENDING",
                    CHATGPT_PACKAGE,
                    "id=" + requestId + " archive_pending=true active_payload_retained=true resend=false")
            }
        }
        if (!heartbeatSettingReceiverRegistered) {
            val receiverFilter = IntentFilter(ACTION_HEARTBEAT_SETTING_CHANGED).apply {
                addAction(ACTION_QUARANTINE_ARCHIVE_CHANGED)
            }
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                registerReceiver(heartbeatSettingReceiver, receiverFilter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(heartbeatSettingReceiver, receiverFilter)
            }
            heartbeatSettingReceiverRegistered = true
        }
        heartbeatRunnable?.let(mainHandler::removeCallbacks)
        heartbeatRunnable = null
        // Safety migration: each newly installed build starts with heartbeat OFF.
        // This prevents an older persisted ON preference from resuming unsolicited
        // messages after an update. The user can explicitly enable it in the UI.
        val installedVersionCode = try {
            val packageInfo = packageManager.getPackageInfo(packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) packageInfo.longVersionCode.toInt()
            else @Suppress("DEPRECATION") packageInfo.versionCode
        } catch (_: Exception) {
            0
        }
        val heartbeatSafetyVersion = prefs.getInt("heartbeat_safety_migration_version", 0)
        if (installedVersionCode > 0 && heartbeatSafetyVersion < installedVersionCode) {
            prefs.edit()
                .putBoolean("heartbeat_enabled", false)
                .putBoolean("heartbeat_due", false)
                .putInt("heartbeat_safety_migration_version", installedVersionCode)
                .apply()
            recordEvent(System.currentTimeMillis(), "HEARTBEAT_FORCED_OFF_AFTER_UPDATE", "",
                "version_code=" + installedVersionCode + " explicit_user_opt_in_required=true")
        }
        // Privacy migration: older builds stored ordinary ChatGPT text and node dumps.
        // New builds retain only explicit Odin markers and bounded operational metadata.
        prefs.edit().remove("latest_text").remove("latest_nodes").apply()
        // Pause must freeze every diagnostic write, including lifecycle timestamps.
        if (!prefs.getBoolean(KEY_MONITORING_PAUSED, false)) {
            val now = System.currentTimeMillis()
            prefs.edit().putLong("service_connected_time", now).apply()
            recordEvent(now, "SERVICE_CONNECTED", "", "ACCESSIBILITY_SERVICE_CONNECTED")
            recoverPendingDraft(350L)
            if (prefs.getBoolean("heartbeat_enabled", false)) scheduleHeartbeatCheck()
            if (isPendingSendStageClickEligible(prefs.getString("pending_action_stage", ""))) {
                schedulePendingSend(350L)
            } else if (prefs.getString("pending_action_stage", "") == "SEND_ATTEMPTED") {
                val pendingId = prefs.getString("pending_action_id", null)
                if (prefs.getString("pending_action_verification_state", "") == "UNCERTAIN") {
                    val now = System.currentTimeMillis()
                    val startupSnapshot = pendingId?.let { operationLedger?.snapshot(it) }
                    if (pendingId != null &&
                        isActiveDispatchVerificationScheduleEligible(startupSnapshot, now)
                    ) {
                        val durableDispatchAt = startupSnapshot?.dispatchIntentAt ?: 0L
                        if (prefs.getLong("pending_action_submit_time", 0L) != durableDispatchAt) {
                            val projected = prefs.edit()
                                .putLong("pending_action_submit_time", durableDispatchAt)
                                .commit()
                            if (!projected) {
                                recordEvent(now, "ACTION_DISPATCH_T0_PROJECTION_FAILED", CHATGPT_PACKAGE,
                                    "id=" + pendingId + " ledger_t0_authoritative=true startup=true")
                            }
                        }
                        val elapsed = (now - durableDispatchAt).coerceAtLeast(0L)
                        val remaining = if (elapsed >= UNCERTAIN_ACTION_TTL_MS) 60_000L
                            else (UNCERTAIN_ACTION_TTL_MS - elapsed).coerceAtLeast(1000L)
                        scheduleUncertainPendingReview(pendingId, remaining)
                    } else {
                        // No trustworthy durable T0 means no deadline can be established.
                        // Retain the payload and stop timer-driven verification/attestation.
                        recordEvent(now, "ACTION_UNTIMED_DISPATCH_REVIEW_BLOCKED",
                            CHATGPT_PACKAGE,
                            "id=" + (pendingId ?: "") +
                                " reason=LEDGER_DISPATCH_AUTHORITY_UNAVAILABLE timer_scheduled=false resend=false attestation=false")
                    }
                } else {
                    // A legacy SEND_ATTEMPTED record may have crossed the click boundary.
                    // Verify it, but never route it back through the send scheduler.
                    pendingId?.let { schedulePendingVerification(it, 350L) }
                }
            }
            UpdateManager.resumeWaitingInstall(applicationContext)?.let { installStatus ->
                prefs.edit().putString("updater_status", installStatus).apply()
            }
            val recoveryStatus = UpdateManager.recoverAfterUpdate(applicationContext)
            prefs.edit().putString("updater_recovery_status", recoveryStatus).apply()
        }
    }

    private fun markerOperationIdentity(
        requestId: String,
        toolName: String,
        targetId: String? = null
    ): OperationIdentity? = runCatching {
        OperationIdentity(
            requestId = requestId,
            origin = OperationOrigin.MARKER,
            operationType = if (toolName == OdinTool.CONFIRM_NOT_SENT.name) "RECOVERY_COMMAND" else "MARKER_ACTION",
            toolName = toolName,
            targetId = targetId
        )
    }.getOrNull()

    private fun updaterPostReportOperationIdentity(
        requestId: String,
        parentRequestId: String,
        parentIdentityDigest: String
    ): OperationIdentity? = runCatching {
        OperationIdentity(
            requestId = requestId,
            origin = OperationOrigin.UPDATER,
            operationType = "UPDATE_REPORT",
            toolName = "UPDATE_SELF_POST",
            semanticReference = "parent:$parentRequestId:$parentIdentityDigest"
        )
    }.getOrNull()

    private fun heartbeatOperationIdentity(requestId: String): OperationIdentity {
        val dueAt = requestId.removePrefix("heartbeat-").toLongOrNull()
            ?: throw IllegalArgumentException("Heartbeat request ID has no due-slot generation")
        require(dueAt > 0L)
        return OperationIdentity(
            requestId = requestId,
            origin = OperationOrigin.HEARTBEAT,
            operationType = "HEARTBEAT",
            toolName = "HEARTBEAT",
            semanticReference = "due-slot:$dueAt"
        )
    }

    private fun contextResumeOperationIdentity(
        requestId: String,
        snapshot: String
    ): OperationIdentity = OperationIdentity(
        requestId = requestId,
        origin = OperationOrigin.CONTEXT_HANDOFF,
        operationType = "CONTEXT_RESUME",
        toolName = "CONTEXT_RESUME",
        semanticReference = "snapshot-sha256:" + sha256Hex(snapshot)
    )

    private fun sha256Hex(value: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

    private fun reserveLedgerOperation(identity: OperationIdentity): Boolean {
        if (!operationLedgerReady) return false
        val ledger = operationLedger ?: return false
        val now = System.currentTimeMillis()
        val admission = if (identity.origin == OperationOrigin.UPDATER) {
            val parts = identity.semanticReference?.split(':') ?: return false
            if (parts.size != 3 || parts[0] != "parent") return false
            ledger.reserveUpdaterChildOperation(identity, parts[1], parts[2], now)
        } else {
            ledger.reserveOperation(identity, now)
        }
        return when (admission) {
            LedgerAdmission.CREATED, LedgerAdmission.ALREADY_EXISTS -> {
                val snapshot = ledger.snapshot(identity.requestId) ?: return false
                snapshot.identityDigest == identity.digestHex() &&
                    when (snapshot.rootState) {
                        OperationRootState.RESERVED -> true
                        OperationRootState.ACTIVE ->
                            snapshot.attemptState == null ||
                                snapshot.attemptState == SendAttemptState.AUTHORIZED_NOT_STAGED ||
                                snapshot.attemptState == SendAttemptState.STAGED_NOT_DISPATCHED
                        OperationRootState.VERIFIED_TERMINAL,
                        OperationRootState.USER_ATTESTED_DELIVERY,
                        OperationRootState.QUARANTINED_UNKNOWN,
                        OperationRootState.UNKNOWN_ACKNOWLEDGED,
                        OperationRootState.REJECTED_TERMINAL -> false
                    }
            }
            else -> false
        }
    }

    private fun reserveAndStageLedgerOperation(
        identity: OperationIdentity,
        result: String
    ): Boolean {
        if (!reserveLedgerOperation(identity)) return false
        val transition = operationLedger?.stageInitialAttempt(
            identity, result, System.currentTimeMillis()
        ) ?: return false
        val staged = transition == LedgerTransition.APPLIED ||
            transition == LedgerTransition.ALREADY_APPLIED
        return staged && bindLedgerPending(
            identity.requestId, getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        )
    }

    private fun stagePendingLedgerForSend(
        requestId: String,
        toolName: String,
        result: String,
        prefs: android.content.SharedPreferences
    ): Boolean {
        if (!operationLedgerReady) return false
        val ledger = operationLedger ?: return false
        val snapshot = ledger.snapshot(requestId) ?: return false
        val now = System.currentTimeMillis()
        val transition = when {
            snapshot.identityDigest == "LEGACY_UNVERIFIED" &&
                snapshot.attemptState == SendAttemptState.AUTHORIZED_NOT_STAGED -> {
                if (ledger.matchesSavedResult(requestId, result)) {
                    ledger.stageLegacyAttempt(requestId, result, now)
                } else {
                    val generation = snapshot.attemptGeneration ?: return false
                    ledger.stageContinuationAttempt(
                        requestId, snapshot.identityDigest, generation, result, now
                    ).first
                }
            }
            snapshot.attemptGeneration != null -> {
                ledger.stageContinuationAttempt(
                    requestId,
                    snapshot.identityDigest,
                    snapshot.attemptGeneration,
                    result,
                    now
                ).first
            }
            snapshot.identityDigest == "LEGACY_UNVERIFIED" -> return false
            else -> {
                val identity = when (toolName) {
                    "HEARTBEAT" -> heartbeatOperationIdentity(requestId)
                    "CONTEXT_RESUME" -> {
                        val reference = prefs.getString("pending_action_semantic_reference", null)
                            ?: return false
                        OperationIdentity(
                            requestId = requestId,
                            origin = OperationOrigin.CONTEXT_HANDOFF,
                            operationType = "CONTEXT_RESUME",
                            toolName = "CONTEXT_RESUME",
                            semanticReference = reference
                        )
                    }
                    "UPDATE_SELF_POST" -> {
                        val reference = prefs.getString("pending_action_semantic_reference", null)
                            ?: return false
                        OperationIdentity(
                            requestId = requestId,
                            origin = OperationOrigin.UPDATER,
                            operationType = "UPDATE_REPORT",
                            toolName = "UPDATE_SELF_POST",
                            semanticReference = reference
                        )
                    }
                    else -> markerOperationIdentity(requestId, toolName) ?: return false
                }
                if (identity.digestHex() != snapshot.identityDigest) return false
                ledger.stageInitialAttempt(identity, result, now)
            }
        }
        val staged = transition == LedgerTransition.APPLIED ||
            transition == LedgerTransition.ALREADY_APPLIED
        return staged && ledger.matchesSavedResult(requestId, result) &&
            bindLedgerPending(requestId, prefs)
    }

    private fun bindLedgerPending(
        requestId: String,
        prefs: android.content.SharedPreferences
    ): Boolean {
        val snapshot = operationLedger?.snapshot(requestId) ?: return false
        val generation = snapshot.attemptGeneration ?: return false
        return prefs.edit()
            .putString("pending_action_identity_digest", snapshot.identityDigest)
            .putInt("pending_action_attempt_generation", generation)
            .commit()
    }

    private fun canResumeLedgerPending(requestId: String, result: String): Boolean {
        if (!operationLedgerReady) return false
        val ledger = operationLedger ?: return false
        val snapshot = ledger.snapshot(requestId) ?: return false
        val generation = snapshot.attemptGeneration ?: return false
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        if (prefs.getString("pending_action_identity_digest", null) != snapshot.identityDigest ||
            prefs.getInt("pending_action_attempt_generation", -1) != generation
        ) return false
        return ledger.canResumeStagedAttempt(
            requestId, snapshot.identityDigest, generation, result
        )
    }

    private fun retryQuarantinedPayloadArchive() {
        if (!operationLedgerReady) return
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val stage = prefs.getString("pending_action_stage", null)
        val requestId = prefs.getString("pending_action_id", null) ?: return
        val result = prefs.getString("pending_action_result", null) ?: return
        val ledger = operationLedger ?: return
        val snapshot = ledger.snapshot(requestId) ?: return
        if (stage == "SEND_ATTEMPTED" &&
            snapshot.rootState == OperationRootState.USER_ATTESTED_DELIVERY &&
            ledger.matchesSavedResult(requestId, result)
        ) {
            val completedTool = prefs.getString("pending_action_tool", "")
            clearPendingAction()
            recordEvent(System.currentTimeMillis(), "ACTION_USER_ATTESTED_DELIVERY_RECONCILED",
                CHATGPT_PACKAGE, "id=" + requestId +
                    " attestation_recorded=true active_slot_cleared=true")
            if (completedTool == "HEARTBEAT" &&
                prefs.getBoolean("heartbeat_enabled", false)
            ) scheduleHeartbeatCheck(1000L)
            return
        }
        if (stage != "QUARANTINED_UNKNOWN") return
        if (snapshot.rootState == OperationRootState.UNKNOWN_ACKNOWLEDGED) {
            clearPendingAction()
            recordEvent(System.currentTimeMillis(), "ACTION_QUARANTINE_ACKNOWLEDGED", CHATGPT_PACKAGE,
                "id=" + requestId + " replay_tombstone_retained=true")
            return
        }
        if (snapshot.rootState != OperationRootState.QUARANTINED_UNKNOWN ||
            !ledger.matchesSavedResult(requestId, result)
        ) return
        val archiveDigest = snapshot.resultDigest ?: return
        val archive = QuarantinedPayloadStore(prefs).archive(
            requestId, result, archiveDigest, snapshot.resultBytes
        )
        if (archive == QuarantineArchiveResult.STORED ||
            archive == QuarantineArchiveResult.ALREADY_STORED
        ) {
            clearPendingAction()
            recordEvent(System.currentTimeMillis(), "ACTION_QUARANTINE_ARCHIVED", CHATGPT_PACKAGE,
                "id=" + requestId + " archive=" + archive.name + " active_slot_released=true")
        } else {
            val now = System.currentTimeMillis()
            val lastLog = prefs.getLong("quarantine_archive_blocked_log_time", 0L)
            if (now - lastLog >= 60_000L) {
                prefs.edit().putLong("quarantine_archive_blocked_log_time", now).apply()
                recordEvent(now, "ACTION_QUARANTINE_ARCHIVE_BLOCKED", CHATGPT_PACKAGE,
                    "id=" + requestId + " archive=" + archive.name +
                        " exact_result_retained_in_active_slot=true")
            }
        }
    }

    private fun completeLedgerUnknown(requestId: String, result: String): Boolean {
        if (!operationLedgerReady) return false
        val ledger = operationLedger ?: return false
        val snapshot = ledger.snapshot(requestId) ?: return false
        if (!ledger.matchesSavedResult(requestId, result)) return false
        if (snapshot.rootState == OperationRootState.QUARANTINED_UNKNOWN) return true
        if (snapshot.rootState != OperationRootState.ACTIVE) return false
        val generation = snapshot.attemptGeneration ?: return false
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        if (prefs.getString("pending_action_identity_digest", null) != snapshot.identityDigest ||
            prefs.getInt("pending_action_attempt_generation", -1) != generation
        ) return false
        val transition = ledger.markUnknown(
            requestId, generation, result, System.currentTimeMillis()
        )
        return transition == LedgerTransition.APPLIED ||
            transition == LedgerTransition.ALREADY_APPLIED
    }

    private fun markLedgerAwaitingUserConfirmation(requestId: String, result: String): Boolean {
        if (!operationLedgerReady) return false
        val ledger = operationLedger ?: return false
        val snapshot = ledger.snapshot(requestId) ?: return false
        if (snapshot.rootState != OperationRootState.ACTIVE ||
            !ledger.matchesSavedResult(requestId, result)
        ) return false
        val generation = snapshot.attemptGeneration ?: return false
        val transitionAt = System.currentTimeMillis()
        if (!isActiveDispatchVerificationScheduleEligible(snapshot, transitionAt)) return false
        val dispatchIntentAt = snapshot.dispatchIntentAt ?: return false
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        if (prefs.getString("pending_action_identity_digest", null) != snapshot.identityDigest ||
            prefs.getInt("pending_action_attempt_generation", -1) != generation
        ) return false
        val transition = ledger.markAwaitingUserConfirmation(
            requestId, snapshot.identityDigest, generation, result, transitionAt
        )
        if (transition != LedgerTransition.APPLIED &&
            transition != LedgerTransition.ALREADY_APPLIED
        ) return false
        val projectionSaved = prefs.edit()
            .putLong("pending_action_submit_time", dispatchIntentAt)
            .putString("pending_action_verification_state", "AWAITING_USER_CONFIRMATION")
            .commit()
        val awaitingAt = System.currentTimeMillis()
        recordEvent(awaitingAt, "ACTION_VISIBLE_RESULT_AWAITING_USER_CONFIRMATION",
            CHATGPT_PACKAGE, "id=" + requestId +
                " exact_result_visible=true composer_empty=true destination_attestation_required=true" +
                " preference_projection_saved=" + projectionSaved)
        val elapsed = (awaitingAt - dispatchIntentAt).coerceAtLeast(0L)
        if (!projectionSaved) {
            recordEvent(awaitingAt, "ACTION_USER_ATTESTATION_PROJECTION_FAILED", CHATGPT_PACKAGE,
                "id=" + requestId + " ledger_state_authoritative=true pending_preserved=true")
        }
        schedulePendingVerification(
            requestId, (UNCERTAIN_ACTION_TTL_MS - elapsed).coerceAtLeast(1000L)
        )
        return projectionSaved
    }

    // Accessibility can emit many content-change callbacks for one visual update.
    // Coalesce them into one bounded scan instead of traversing the UI tree per callback.
    private var pendingAccessibilityPackage = ""
    private var pendingAccessibilityType = 0
    private var pendingAccessibilityCount = 0
    private var pendingOtherEventCount = 0
    private var pendingDuplicateCaptureCount = 0
    private var pendingAccessibilityRunnable: Runnable? = null

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!operationLedgerReady || event == null) return
        val eventPackage = event.packageName?.toString().orEmpty()
        if (eventPackage != CHATGPT_PACKAGE) {
            // Other apps are deliberately ignored. Do not query the active window or
            // write diagnostic history for every unrelated system callback.
            pendingOtherEventCount++
            if (pendingOtherEventCount >= 20) {
                val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                prefs.edit().putInt(
                    "other_event_count",
                    prefs.getInt("other_event_count", 0) + pendingOtherEventCount
                ).apply()
                pendingOtherEventCount = 0
            }
            return
        }

        pendingAccessibilityPackage = eventPackage
        pendingAccessibilityType = event.eventType
        pendingAccessibilityCount++
        if (pendingAccessibilityRunnable != null) return

        val task = Runnable {
            pendingAccessibilityRunnable = null
            if (!operationLedgerReady) return@Runnable
            val packageName = pendingAccessibilityPackage
            val eventType = pendingAccessibilityType
            val batchCount = pendingAccessibilityCount
            pendingAccessibilityCount = 0
            processAccessibilityUpdate(packageName, eventType, batchCount)
        }
        pendingAccessibilityRunnable = task
        mainHandler.postDelayed(task, ACCESSIBILITY_BATCH_DELAY_MS)
    }

    private fun processAccessibilityUpdate(
        eventPackage: String,
        eventType: Int,
        eventBatchCount: Int
    ) {
        if (!operationLedgerReady) return
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        // Pausing stops all diagnostic processing and event-history collection.
        if (prefs.getBoolean(KEY_MONITORING_PAUSED, false)) return
        retryQuarantinedPayloadArchive()

        UpdateManager.resumeWaitingInstall(applicationContext)?.let { installStatus ->
            prefs.edit().putString("updater_status", installStatus).apply()
            recordEvent(System.currentTimeMillis(), "UPDATER_INSTALL_RESUMED", CHATGPT_PACKAGE,
                "reason=INSTALL_SOURCE_PERMISSION_GRANTED")
        }

        val eventTime = System.currentTimeMillis()
        prefs.edit()
            .putInt("chatgpt_event_count", prefs.getInt("chatgpt_event_count", 0) + eventBatchCount)
            .putInt("coalesced_event_count", prefs.getInt("coalesced_event_count", 0) +
                (eventBatchCount - 1).coerceAtLeast(0))
            .apply()
        val root = findChatGptRoot()
        if (root == null) {
            val lastLog = prefs.getLong("last_no_active_root_log_time", 0L)
            if (eventTime - lastLog >= 5000L) {
                prefs.edit().putLong("last_no_active_root_log_time", eventTime).apply()
                recordEvent(eventTime, eventTypeName(eventType), eventPackage, "NO_ACTIVE_ROOT")
            }
            return
        }
        val rootPackage = root.packageName?.toString().orEmpty()
        if (rootPackage != CHATGPT_PACKAGE) {
            root.recycle()
            val lastLog = prefs.getLong("last_rejected_root_log_time", 0L)
            if (eventTime - lastLog >= 5000L) {
                prefs.edit().putLong("last_rejected_root_log_time", eventTime).apply()
                recordEvent(eventTime, eventTypeName(eventType), eventPackage, "REJECTED_ROOT_NOT_CHATGPT: " + rootPackage)
            }
            return
        }

        // Privacy-minimized scan: traverse only ChatGPT's accessibility tree, but do
        // not collect, persist, or expose ordinary conversation text. Retain only
        // explicit Odin markers, the exact context handoff phrase, or a pending
        // result that must be verified.
        val relevantOutput = StringBuilder()
        val pendingResult = prefs.getString("pending_action_result", null).orEmpty()
        // Keep a transient, bounded-order view of visible non-composer fragments.
        // ChatGPT may expose one action marker across several accessibility nodes.
        val actionFragments = ArrayList<String>()
        val seenRelevant = HashSet<String>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        var textNodes = 0
        var clickableNodes = 0
        var editableNodes = 0

        fun inspectCandidate(value: String) {
            val candidate = value.trim()
            if (candidate.isEmpty()) return
            val relevant = candidate.contains("ODIN_ACTION:", ignoreCase = true) ||
                candidate.contains("HERMES_ACTION:", ignoreCase = true) ||
                candidate.contains("[[ODIN_ACTION:", ignoreCase = true) ||
                candidate.contains("Continue in a new chat", ignoreCase = true) ||
                (pendingResult.isNotBlank() && candidate.contains(pendingResult))
            if (relevant && seenRelevant.add(candidate) &&
                relevantOutput.length < MAX_CHARS
            ) {
                relevantOutput.append(candidate).append('\n')
            }
        }

        while (queue.isNotEmpty() && visited < MAX_NODES) {
            val node = queue.removeFirst()
            visited++
            try {
                if (node.packageName?.toString() != CHATGPT_PACKAGE) continue
                val text = node.text?.toString().orEmpty()
                val description = node.contentDescription?.toString().orEmpty()
                if (text.isNotBlank() || description.isNotBlank()) textNodes++
                if (node.isVisibleToUser && !node.isEditable) {
                    if (text.isNotBlank()) actionFragments.add(text)
                    if (description.isNotBlank()) actionFragments.add(description)
                }
                inspectCandidate(text)
                inspectCandidate(description)
                if (node.isClickable) clickableNodes++
                if (node.isEditable) editableNodes++
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i)
                    if (child != null) {
                        if (child.packageName?.toString() == CHATGPT_PACKAGE) queue.add(child)
                        else child.recycle()
                    }
                }
            } finally {
                node.recycle()
            }
        }
        while (queue.isNotEmpty()) queue.removeFirst().recycle()

        // Preserve the existing fast path for complete-node markers, and add a
        // bounded fallback for markers split across adjacent accessibility fragments.
        findActionMarkerAcrossFragments(actionFragments, MAX_CHARS)?.let { marker ->
            if (seenRelevant.add(marker) && relevantOutput.length < MAX_CHARS) {
                relevantOutput.append(marker).append('\n')
            }
        }

        val captured = relevantOutput.toString().take(MAX_CHARS)
        val timestamp = System.currentTimeMillis()
        val eventName = eventTypeName(eventType)
        // Store metadata only. No transcript text or full accessibility-node dump.
        val metadata = buildString {
            append("Captured: ").append(formatTimestamp(timestamp)).append('\n')
            append("Event: ").append(eventName).append(" (").append(eventType).append(")\n")
            append("Event package: ").append(eventPackage).append('\n')
            append("Active root package: ").append(rootPackage).append('\n')
            append("Visited nodes: ").append(visited).append(" / ").append(MAX_NODES).append('\n')
            append("Nodes containing text/description: ").append(textNodes).append('\n')
            append("Clickable nodes: ").append(clickableNodes).append('\n')
            append("Editable nodes: ").append(editableNodes).append('\n')
            append("Relevant marker characters: ").append(captured.length)
        }
        if (captured.isNotBlank()) {
            prefs.edit()
                .putString("latest_meta", metadata)
                .putString("latest_nodes", "")
                .putLong("latest_capture_time", timestamp)
                .apply()
            incrementCounter("capture_count")
        }

        // Context handoff and action detection now see only explicitly relevant text.
        val contextHandoffPending = prefs.getBoolean("context_handoff_pending", false)
        if (captured.contains("continue in a new chat", ignoreCase = true) || contextHandoffPending) {
            processContextLimitContinuation(captured)
        }
        // Retry the initial UPDATE_SELF status until it is safely staged in the
        // normal pending-action pipeline. A missing root or occupied composer must
        // not silently discard the report.
        if (prefs.getBoolean("updater_initial_report_pending", false) &&
            prefs.getString("pending_action_id", null) == null
        ) {
            val reportId = prefs.getString("updater_initial_report_id", null)
            val reportText = prefs.getString("updater_initial_report_text", null)
            if (!reportId.isNullOrBlank() && !reportText.isNullOrBlank()) {
                queueUpdaterResult(reportId, reportText)
                if (prefs.getString("pending_action_id", null) == reportId) {
                    prefs.edit().putBoolean("updater_initial_report_pending", false).apply()
                    recordEvent(System.currentTimeMillis(), "UPDATER_INITIAL_REPORT_QUEUED",
                        CHATGPT_PACKAGE, "id=" + reportId)
                }
            }
        }
        // Deliver a durable post-install or failure report only after the initial
        // update status has entered the send pipeline.
        if (prefs.getBoolean("updater_post_update_report_pending", false) &&
            !prefs.getBoolean("updater_initial_report_pending", false) &&
            prefs.getString("pending_action_id", null) == null
        ) {
            val reportId = prefs.getString("updater_post_update_report_id", null)
            val reportText = prefs.getString("updater_post_update_report_text", null)
            if (!reportId.isNullOrBlank() && !reportText.isNullOrBlank()) {
                queueUpdaterResult(reportId, reportText)
                if (prefs.getString("pending_action_id", null) == reportId) {
                    prefs.edit().putBoolean("updater_post_update_report_pending", false).apply()
                    recordEvent(System.currentTimeMillis(), "UPDATER_POST_UPDATE_REPORT_QUEUED",
                        CHATGPT_PACKAGE, "id=" + reportId)
                }
            }
        }
        // Process context/action state before draft recovery or send verification.
        // This prevents a saved result from being pasted into the exhausted chat.
        processHermesAction(captured)
        val handoffBarrierActive = prefs.getBoolean("context_handoff_pending", false)
        if (!handoffBarrierActive) {
            verifyPendingAction(captured)
            recoverPendingDraft(350L)
            recoverBlockedPendingDraft()
        }
        trySendHeartbeatIfDue()
        schedulePendingSend(350L)
    }


    // Detect ChatGPT's visible stop-generation control. This prevents HERMES from
    // submitting an action or switching conversations while the assistant is still
    // composing its answer. A promotional banner is deliberately not a generation
    // or context-limit signal.
    private fun isAssistantGenerating(): Boolean {
        val root = findChatGptRoot() ?: return false
        if (root.packageName?.toString() != CHATGPT_PACKAGE) {
            root.recycle()
            return false
        }
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var generating = false
        while (queue.isNotEmpty() && !generating) {
            val node = queue.removeFirst()
            if (node.packageName?.toString() == CHATGPT_PACKAGE) {
                val label = ((node.text?.toString() ?: "") + " " +
                    (node.contentDescription?.toString() ?: "")).trim().lowercase(Locale.ROOT)
                val viewId = node.viewIdResourceName.orEmpty().lowercase(Locale.ROOT)
                val stopLabel = label in setOf(
                    "stop", "stop generating", "stop streaming", "stop response",
                    "stop answering", "cancel response"
                )
                val stopId = viewId.contains("stop") &&
                    (viewId.contains("generat") || viewId.contains("stream") ||
                        viewId.contains("response") || viewId.contains("message"))
                if (node.isVisibleToUser && node.isClickable && (stopLabel || stopId)) {
                    generating = true
                }
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i)
                    if (child != null) {
                        if (child.packageName?.toString() == CHATGPT_PACKAGE) queue.add(child)
                        else child.recycle()
                    }
                }
            }
            node.recycle()
        }
        while (queue.isNotEmpty()) queue.removeFirst().recycle()
        return generating
    }

    // Build a compact handoff from Odin's structured operational state. Never copy
    // ordinary ChatGPT conversation text into persistent storage or a new chat.
    private fun buildContextSnapshot(prefs: android.content.SharedPreferences): String {
        val history = prefs.getString("action_history", "").orEmpty()
            .lines().filter { it.isNotBlank() }.takeLast(12)
        val pendingId = prefs.getString("pending_action_id", "none").orEmpty()
        val pendingTool = prefs.getString("pending_action_tool", "none").orEmpty()
        val pendingStage = prefs.getString("pending_action_stage", "none").orEmpty()
        val pendingResult = prefs.getString("pending_action_result", "").orEmpty().take(1800)
        return buildString {
            append("ACTIVE TASK / OBJECTIVE\n")
            append("Continue work on the Odin Android bridge in this same ChatGPT project. ")
            append("The existing ChatGPT conversation is the primary reasoning interface; Odin ")
            append("executes only explicitly allowlisted Android actions.\n\n")
            append("COMPLETED WORK / RECENT ACTIONS\n")
            append(history.joinToString("\n").ifBlank { "(No recent action records.)" })
            append("\n\nDECISIONS AND CONSTRAINTS\n")
            append("- Target device: Samsung Galaxy Tab A7 SM-T505N, Android 12.\n")
            append("- Package: org.hermes.bridge.v2.\n")
            append("- No unrestricted shell, root, or background polling.\n")
            append("- Treat AI output as untrusted; deterministic validation controls execution.\n")
            append("- Wait for every GitHub Actions build to finish, then verify release and APK metadata.\n")
            append("\nPENDING OPERATIONS / RESULTS\n")
            append("Action id: ").append(pendingId).append('\n')
            append("Tool: ").append(pendingTool).append('\n')
            append("Stage: ").append(pendingStage).append('\n')
            if (pendingResult.isNotBlank()) append("Saved result: ").append(pendingResult).append('\n')
            append("Updater phase: ").append(prefs.getString("updater_phase", "unknown")).append('\n')
            append("Updater status: ").append(prefs.getString("updater_status", "none")).append('\n')
            append("Initial update report pending: ").append(prefs.getBoolean("updater_initial_report_pending", false)).append('\n')
            append("Post-update report pending: ").append(prefs.getBoolean("updater_post_update_report_pending", false)).append('\n')
            append("\nCURRENT BUILD / TEST STATUS\n")
            append("Installed app version must be checked from the current Android package; ")
            append("the latest repository workflow/release must be queried before claiming a build is current.\n")
            append("\nBLOCKERS / NEXT TASKS\n")
            append("Resume any saved pending action without overwriting an occupied composer. ")
            append("Verify the next build, updater recovery, privacy behavior, and real device round-trips.")
        }.take(6500)
    }

    // Click only ChatGPT's exact context-limit action. This is intentionally not
    // a generic dialog/button clicker: unrelated prompts and buttons are ignored.
    // Context-limit navigation is user-controlled. Odin never clicks, gesture-taps,
    // clears the composer, or automatically switches conversations.
    private fun processContextLimitContinuation(captured: String) {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val visible = captured.contains("continue in a new chat", ignoreCase = true)
        if (!visible) {
            prefs.edit().putBoolean("context_limit_notice_logged", false).apply()
            return
        }
        if (!prefs.getBoolean("context_limit_notice_logged", false)) {
            recordEvent(System.currentTimeMillis(), "CONTEXT_CONTINUE_USER_ACTION_REQUIRED",
                CHATGPT_PACKAGE, "exact_control_detected=true auto_navigation=false composer_modified=false")
            prefs.edit().putBoolean("context_limit_notice_logged", true).apply()
        }
    }

    // ChatGPT sometimes exposes the button label on a non-clickable child.
    // Walk a short, bounded parent chain and return an owned copy of the clickable control.
    private fun findClickableAncestor(
        node: AccessibilityNodeInfo,
        maxDepth: Int,
        expectedLabel: String? = null
    ): AccessibilityNodeInfo? {
        var current = node.parent ?: return null
        repeat(maxDepth) {
            val currentLabel = ((current.text?.toString() ?: "") + " " +
                (current.contentDescription?.toString() ?: "")).trim().lowercase(Locale.ROOT)
            val labelMatches = expectedLabel == null || currentLabel.isBlank() || currentLabel.contains(expectedLabel)
            val clickable = current.isClickable && current.isVisibleToUser && labelMatches &&
                current.packageName?.toString() == CHATGPT_PACKAGE
            if (clickable) return current
            val parent = current.parent
            current.recycle()
            current = parent ?: return null
        }
        current.recycle()
        return null
    }

    // A click is only an attempt. Verify by independently checking both the
    // composer and the rendered conversation tree for this exact result.
    private fun verifyPendingAction(captured: String) {
        if (!operationLedgerReady) return
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val requestId = prefs.getString("pending_action_id", null) ?: return
        val result = prefs.getString("pending_action_result", null) ?: return
        val stage = prefs.getString("pending_action_stage", "") ?: ""
        var submittedAt = prefs.getLong("pending_action_submit_time", 0L)
        val currentAttempt = operationLedger?.snapshot(requestId)
        val now = System.currentTimeMillis()
        if (currentAttempt == null) {
            // SharedPreferences cannot authorize verification when the durable
            // operation snapshot is unavailable. This may mean a missing root or
            // a transient database read failure; either way, do not infer state.
            recordEvent(now, "ACTION_VERIFICATION_BLOCKED", CHATGPT_PACKAGE,
                "id=" + requestId +
                    " reason=LEDGER_SNAPSHOT_UNAVAILABLE pending_preserved=true timer_scheduled=false resend=false attestation=false")
            return
        }
        if (currentAttempt != null &&
            requiresFailClosedUntimedDispatchRecovery(currentAttempt, now)
        ) {
            // Apply the untimed-dispatch rule to both durable dispatched states.
            // DISPATCH_INTENT must not fall through to the legacy preference-timed
            // review loop while awaiting the confirmation transition.
            val markedUncertain = prefs.edit()
                .remove("pending_action_submit_time")
                .putString("pending_action_verification_state", "UNCERTAIN")
                .commit()
            if (markedUncertain) {
                quarantineUncertainPendingAction(
                    requestId,
                    prefs.getString("pending_action_tool", "DEVICE_TIME") ?: "DEVICE_TIME",
                    stage,
                    0L,
                    now
                )
            } else {
                recordEvent(now, "ACTION_UNTIMED_DISPATCH_REVIEW_BLOCKED",
                    CHATGPT_PACKAGE,
                    "id=" + requestId +
                        " reason=UNCERTAIN_STATE_COMMIT_FAILED timer_scheduled=false resend=false attestation=false")
            }
            return
        }
        if (!isActiveDispatchVerificationScheduleEligible(currentAttempt, now)) {
            // The timer may have been admitted before a concurrent terminal or
            // pre-dispatch transition. Revalidate durable state at execution time.
            recordEvent(now, "ACTION_VERIFICATION_BLOCKED", CHATGPT_PACKAGE,
                "id=" + requestId +
                    " reason=LEDGER_NOT_ACTIVE_DISPATCHED pending_preserved=true timer_scheduled=false resend=false attestation=false")
            return
        }
        if (currentAttempt != null &&
            (currentAttempt.attemptState == SendAttemptState.DISPATCH_INTENT ||
                currentAttempt.attemptState == SendAttemptState.AWAITING_USER_CONFIRMATION) &&
            currentAttempt.dispatchIntentAt != null && currentAttempt.dispatchIntentAt > 0L
        ) {
            val durableDispatchAt = currentAttempt.dispatchIntentAt
            if (submittedAt != durableDispatchAt) {
                if (prefs.edit().putLong("pending_action_submit_time", durableDispatchAt).commit()) {
                    submittedAt = durableDispatchAt
                } else {
                    recordEvent(now, "ACTION_DISPATCH_T0_PROJECTION_FAILED", CHATGPT_PACKAGE,
                        "id=" + requestId + " ledger_t0_authoritative=true review_uses_ledger=true")
                }
                // SQLite remains authoritative even if the preference projection
                // cannot be repaired. Keep the local value aligned with durable T0
                // so this pass can schedule a review without trusting stale prefs.
                submittedAt = durableDispatchAt
            }
        }
        if (currentAttempt?.attemptState == SendAttemptState.AWAITING_USER_CONFIRMATION) {
            val durableDispatchAt = currentAttempt.dispatchIntentAt ?: 0L
            val elapsed = (now - durableDispatchAt).coerceAtLeast(0L)
            if (elapsed >= UNCERTAIN_ACTION_TTL_MS) {
                val markedUncertain = prefs.edit()
                    .putString("pending_action_verification_state", "UNCERTAIN")
                    .commit()
                if (markedUncertain) {
                    quarantineUncertainPendingAction(
                        requestId,
                        prefs.getString("pending_action_tool", "DEVICE_TIME") ?: "DEVICE_TIME",
                        stage,
                        durableDispatchAt,
                        now
                    )
                    if (prefs.getString("pending_action_id", null) == requestId &&
                        prefs.getString("pending_action_stage", null) == "SEND_ATTEMPTED" &&
                        operationLedger?.snapshot(requestId)?.attemptState ==
                            SendAttemptState.AWAITING_USER_CONFIRMATION
                    ) {
                        schedulePendingVerification(requestId, 60_000L)
                    }
                } else {
                    schedulePendingVerification(requestId, 60_000L)
                }
            } else {
                schedulePendingVerification(
                    requestId, (UNCERTAIN_ACTION_TTL_MS - elapsed).coerceAtLeast(1000L)
                )
            }
            return
        }

        val composerRoot = findChatGptRoot() ?: return
        if (composerRoot.packageName?.toString() != CHATGPT_PACKAGE) {
            composerRoot.recycle()
            return
        }
        val composer = findNode(composerRoot) { it.isEditable }
        val composerFound = composer != null
        val composerText = try {
            composer?.text?.toString().orEmpty()
        } finally {
            composer?.recycle()
        }

        // Search a fresh tree. The captured summary alone is not enough because it
        // may contain the draft text even when the message was never submitted.
        val resultRoot = findChatGptRoot()
        val visibleResultFragments = ArrayList<String>()
        var resultScanComplete = false
        if (resultRoot != null && resultRoot.packageName?.toString() == CHATGPT_PACKAGE) {
            val resultQueue = ArrayDeque<AccessibilityNodeInfo>()
            resultQueue.add(resultRoot)
            var resultNodesVisited = 0
            while (resultQueue.isNotEmpty() && resultNodesVisited < MAX_NODES) {
                val node = resultQueue.removeFirst()
                resultNodesVisited++
                try {
                    if (node.packageName?.toString() != CHATGPT_PACKAGE) continue
                    // Never count composer text as proof of delivery.
                    if (node.isVisibleToUser && !node.isEditable) {
                        node.text?.toString()?.takeIf { it.isNotBlank() }?.let(visibleResultFragments::add)
                        node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let(visibleResultFragments::add)
                    }
                    for (i in 0 until node.childCount) {
                        val child = node.getChild(i)
                        if (child != null) {
                            if (child.packageName?.toString() == CHATGPT_PACKAGE) resultQueue.add(child)
                            else child.recycle()
                        }
                    }
                } finally {
                    node.recycle()
                }
            }
            resultScanComplete = resultQueue.isEmpty()
            while (resultQueue.isNotEmpty()) resultQueue.removeFirst().recycle()
        } else {
            resultRoot?.recycle()
        }
        // ChatGPT may split one rendered message across multiple accessibility nodes.
        // Match only a bounded adjacent window of visible, non-composer fragments.
        val exactResultVisible = containsNormalizedResultAcrossFragments(visibleResultFragments, result)
        val tool = prefs.getString("pending_action_tool", "DEVICE_TIME") ?: "DEVICE_TIME"
        val verificationState = prefs.getString("pending_action_verification_state", "") ?: ""
        if (shouldRunReadOnlyDiagnosticsDeliveryRecovery(
                tool, stage, verificationState, result
            )
        ) {
            if (isPositiveDeliveryEvidence(
                    composerFound, resultScanComplete, composerText.isBlank(), exactResultVisible
                )) {
                val awaitingAt = System.currentTimeMillis()
                if (!markLedgerAwaitingUserConfirmation(requestId, result)) {
                    recordEvent(awaitingAt, "ACTION_VERIFICATION_BLOCKED", CHATGPT_PACKAGE,
                        "id=" + requestId + " reason=USER_CONFIRMATION_STATE_COMMIT_FAILED pending_preserved=true")
                }
                return
            }
            if (!prefs.getBoolean("pending_action_diagnostics_recovery_checked", false)) {
                prefs.edit().putBoolean("pending_action_diagnostics_recovery_checked", true).apply()
                recordEvent(System.currentTimeMillis(), "ACTION_DIAGNOSTICS_DELIVERY_RECOVERY_CHECK",
                    CHATGPT_PACKAGE, "id=" + requestId +
                        " exact_result_visible=" + exactResultVisible +
                        " composer_empty=" + composerText.isBlank() +
                        " pending_preserved=true resend=false")
            }
            // A completed full-tree check with an empty composer and no exact result
            // may eventually release the queue, but the action is archived as
            // UNKNOWN, never marked delivered and never automatically replayed.
            val checkedAt = System.currentTimeMillis()
            if (resultScanComplete && composerFound && composerText.isBlank() && !exactResultVisible &&
                shouldQuarantineUncertainPendingAction(
                    stage, verificationState, submittedAt, checkedAt, UNCERTAIN_ACTION_TTL_MS
                )
            ) {
                quarantineUncertainPendingAction(requestId, tool, stage, submittedAt, checkedAt)
            } else {
                scheduleUncertainPendingReview(
                    requestId,
                    if (checkedAt - submittedAt >= UNCERTAIN_ACTION_TTL_MS) 60_000L
                    else (UNCERTAIN_ACTION_TTL_MS - (checkedAt - submittedAt)).coerceAtLeast(1000L)
                )
            }
            // Absence or ambiguity is not proof of non-delivery. Never replay this result.
            return
        }

        if (isPositiveDeliveryEvidence(
                composerFound, resultScanComplete, composerText.isBlank(), exactResultVisible
            )) {
            val awaitingAt = System.currentTimeMillis()
            if (!markLedgerAwaitingUserConfirmation(requestId, result)) {
                recordEvent(awaitingAt, "ACTION_VERIFICATION_BLOCKED", CHATGPT_PACKAGE,
                    "id=" + requestId + " reason=USER_CONFIRMATION_STATE_COMMIT_FAILED pending_preserved=true")
            }
            return
        }

        // Older builds may have persisted SEND_ATTEMPTED without a reliable
        // submission timestamp. Preserve the lock as uncertain; never infer a
        // fresh pre-dispatch state or re-arm a click from legacy preferences.
        if (stage == "SEND_ATTEMPTED" && submittedAt <= 0L) {
            if (verificationState != "UNCERTAIN") {
                prefs.edit().putString("pending_action_verification_state", "UNCERTAIN").apply()
                recordEvent(System.currentTimeMillis(), "ACTION_SEND_LEGACY_INTENT_UNTIMED",
                    CHATGPT_PACKAGE, "id=" + requestId + " retry_blocked=true manual_review_required=true")
            }
            scheduleUncertainPendingReview(requestId, 60_000L)
            return
        }

        // A visible composer draft after the click boundary is not proof that
        // ACTION_CLICK was never invoked or that ChatGPT did not accept the action.
        // Preserve the attempt as uncertain and keep verification read-only.
        if (stage == "SEND_ATTEMPTED" && submittedAt > 0L &&
            System.currentTimeMillis() - submittedAt > 10000L &&
            composerText.filterNot { it.isWhitespace() } ==
                result.filterNot { it.isWhitespace() }) {
            if (verificationState != "UNCERTAIN") {
                prefs.edit().putString("pending_action_verification_state", "UNCERTAIN").apply()
                recordEvent(System.currentTimeMillis(), "ACTION_SEND_DRAFT_STILL_VISIBLE",
                    CHATGPT_PACKAGE, "id=" + requestId +
                        " dispatch_may_have_occurred=true retry_blocked=true")
            }
            scheduleUncertainPendingReview(requestId, 60_000L)
            return
        }

        // Empty composer without the exact message in the conversation is
        // ambiguous. Preserve the pending record and never replay automatically.
        if (stage == "SEND_ATTEMPTED" && submittedAt > 0L &&
            System.currentTimeMillis() - submittedAt > 10000L &&
            composerText.isBlank()) {
            if (prefs.getString("pending_action_verification_state", "") != "UNCERTAIN") {
                prefs.edit().putString("pending_action_verification_state", "UNCERTAIN").apply()
                recordEvent(System.currentTimeMillis(), "ACTION_SEND_STATE_UNCERTAIN",
                    CHATGPT_PACKAGE, "id=" + requestId +
                        " composer_empty=true exact_result_visible=false retry_blocked=true")
            }
            val checkedAt = System.currentTimeMillis()
            if (resultScanComplete && composerFound && shouldQuarantineUncertainPendingAction(
                    stage, "UNCERTAIN", submittedAt, checkedAt, UNCERTAIN_ACTION_TTL_MS
                )
            ) {
                quarantineUncertainPendingAction(requestId, tool, stage, submittedAt, checkedAt)
            } else {
                scheduleUncertainPendingReview(
                    requestId,
                    if (checkedAt - submittedAt >= UNCERTAIN_ACTION_TTL_MS) 60_000L
                    else (UNCERTAIN_ACTION_TTL_MS - (checkedAt - submittedAt)).coerceAtLeast(1000L)
                )
            }
        }
    }

    // Return a privacy-minimized diagnostic bundle directly to the current ChatGPT
    // conversation. Never include captured conversation text or accessibility node text.
    private fun buildDeviceStatusResult(requestId: String): String {
        val battery = registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val batteryPercent = if (level >= 0 && scale > 0) (level * 100 / scale) else {
            val manager = getSystemService(BATTERY_SERVICE) as BatteryManager
            manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        }
        val batteryStatus = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = batteryStatus == BatteryManager.BATTERY_STATUS_CHARGING ||
            batteryStatus == BatteryManager.BATTERY_STATUS_FULL
        val interactive = (getSystemService(POWER_SERVICE) as PowerManager).isInteractive
        return buildString {
            append("ODIN_RESULT id=").append(requestId).append(" tool=DEVICE_STATUS")
            append(" model=").append(Build.MODEL.replace(Regex("\\s+"), "_"))
            append(" android=").append(Build.VERSION.RELEASE)
            append(" api=").append(Build.VERSION.SDK_INT)
            append(" battery_pct=").append(batteryPercent)
            append(" charging=").append(charging)
            append(" screen_interactive=").append(interactive)
            append(" uptime_seconds=").append(SystemClock.elapsedRealtime() / 1000L)
        }
    }


    // Read only network health snapshot. Never expose SSID, BSSID, IP addresses,
    // carrier identity, or other network identifiers to the conversation.
    private fun buildDeviceNetworkResult(requestId: String): String {
        val connectivity = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = connectivity.activeNetwork
        val capabilities = network?.let { connectivity.getNetworkCapabilities(it) }
        val transports = buildSet {
            if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) add("WIFI")
            if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) add("CELLULAR")
            if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true) add("ETHERNET")
            if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) add("VPN")
            if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) == true) add("BLUETOOTH")
        }
        return formatDeviceNetworkResult(
            requestId,
            DeviceNetworkSnapshot(
                networkAvailable = network != null,
                capabilitiesAvailable = capabilities != null,
                internetCapability = capabilities?.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_INTERNET
                ) == true,
                validated = capabilities?.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_VALIDATED
                ) == true,
                captivePortal = capabilities?.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL
                ) == true,
                transports = transports
            )
        )
    }

    private fun buildDiagnosticsResult(requestId: String): String {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val actionHistory = prefs.getString("action_history", "").orEmpty()
            .lines().filter { it.isNotBlank() }.takeLast(40).joinToString("\n")
        val payloadBytes = listOf("latest_text", "latest_meta", "latest_nodes")
            .sumOf { key -> prefs.getString(key, "").orEmpty().toByteArray(Charsets.UTF_8).size }
        val pendingId = prefs.getString("pending_action_id", null)
        val report = buildString {
            append(installedOdinVersionLabel(this@ChatGptAccessibilityService)).append(" diagnostics\n")
            append("Snapshot note: this report is assembled before its own message is delivered; its own delivery events appear in the next report.\n")
            append(UpdateManager.stagedUpdateDiagnostics(this@ChatGptAccessibilityService)).append('\n')
            append("Updater status: ").append(prefs.getString("updater_status", "No update request yet")).append('\n')
            append("Updater phase: ").append(prefs.getString("updater_phase", "IDLE")).append('\n')
            append("Heartbeat enabled: ").append(prefs.getBoolean("heartbeat_enabled", false)).append('\n')
            append("Heartbeat due: ").append(prefs.getBoolean("heartbeat_due", false)).append('\n')
            append("Heartbeat last verified: ").append(
                if (prefs.getLong("heartbeat_last_verified_time", 0L) > 0L)
                    formatTimestamp(prefs.getLong("heartbeat_last_verified_time", 0L)) else "never"
            ).append('\n')
            append("Heartbeat next due: ").append(
                if (prefs.getLong("heartbeat_next_due_time", 0L) > 0L)
                    formatTimestamp(prefs.getLong("heartbeat_next_due_time", 0L)) else "not scheduled"
            ).append('\n')
            append("Context handoff pending: ").append(prefs.getBoolean("context_handoff_pending", false)).append('\n')
            append("Context handoff retries: ").append(prefs.getInt("context_handoff_retry_count", 0)).append('\n')
            append("Monitoring: ").append(if (prefs.getBoolean(KEY_MONITORING_PAUSED, false)) "PAUSED" else "RUNNING").append('\n')
            append("Service enabled: ").append(isEnabled(this@ChatGptAccessibilityService)).append('\n')
            append("ChatGPT events: ").append(prefs.getInt("chatgpt_event_count", 0)).append('\n')
            append("Coalesced callbacks: ").append(prefs.getInt("coalesced_event_count", 0)).append('\n')
            append("Other-app events: ").append(prefs.getInt("other_event_count", 0)).append('\n')
            append("Unique captures: ").append(prefs.getInt("capture_count", 0)).append('\n')
            append("Duplicate captures skipped: ").append(prefs.getInt("duplicate_capture_count", 0)).append('\n')
            append("No active root: ").append(prefs.getInt("no_active_root_count", 0)).append('\n')
            append("Rejected non-ChatGPT roots: ").append(prefs.getInt("rejected_root_count", 0)).append('\n')
            append("Capture payload storage bytes (size only): ").append(payloadBytes).append('\n')
            append("Pending action id: ").append(pendingId ?: "none").append('\n')
            append("Pending action tool: ").append(if (pendingId != null) prefs.getString("pending_action_tool", "unknown") else "none").append('\n')
            append("Pending action stage: ").append(if (pendingId != null) prefs.getString("pending_action_stage", "unknown") else "none").append('\n')
            append("Pending action age ms: ").append(
                if (pendingId != null && prefs.getLong("pending_action_detected_time", 0L) > 0L)
                    System.currentTimeMillis() - prefs.getLong("pending_action_detected_time", 0L) else -1L
            ).append('\n')
            append("Pending action verification state: ").append(
                if (pendingId != null) prefs.getString("pending_action_verification_state", "unset") else "none"
            ).append('\n')
            append("Pending action submit age ms: ").append(
                if (pendingId != null && prefs.getLong("pending_action_submit_time", 0L) > 0L)
                    System.currentTimeMillis() - prefs.getLong("pending_action_submit_time", 0L) else -1L
            ).append('\n')
            append("Pending action retry count: ").append(
                if (pendingId != null) prefs.getInt("pending_action_retry_count", 0) else 0
            ).append('\n')
            append("Pending result saved: ").append(
                pendingId != null && prefs.getString("pending_action_result", null) != null
            ).append(" (chars=").append(
                if (pendingId != null) prefs.getString("pending_action_result", null)?.length ?: 0 else 0
            ).append(")").append('\n')
            append("Last send attempt age ms: ").append(
                if (pendingId != null && prefs.getLong("pending_action_last_attempt", 0L) > 0L)
                    System.currentTimeMillis() - prefs.getLong("pending_action_last_attempt", 0L) else -1L
            ).append('\n')
            append("Send callback currently queued: ").append(pendingSendRunnable != null).append('\n')
            append("Recent action history (no captured conversation text):\n")
            append(actionHistory.ifBlank { "(empty)" })
        }
        return ("ODIN_RESULT id=" + requestId + " tool=DIAGNOSTICS\n" + report).take(10000)
    }


    // Deliver updater status through the guarded composer/send pipeline.
    // Installation is deferred until the status message is verified as sent.
    private fun queueUpdaterResult(requestId: String, result: String) {
        if (!operationLedgerReady) return
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val firstResultLine = result.lineSequence().firstOrNull().orEmpty()
        val expectedPostReportId = prefs.getString("updater_post_update_report_id", null)
        val isPostUpdateReport = isPostUpdateReportHeader(
            requestId, firstResultLine, expectedPostReportId
        )
        if (isPostUpdateReportIdentityMismatch(requestId, firstResultLine, expectedPostReportId)) {
            recordEvent(System.currentTimeMillis(), "UPDATER_RESULT_BLOCKED", CHATGPT_PACKAGE,
                "id=" + requestId + " reason=POST_UPDATE_HEADER_IDENTITY_MISMATCH")
            return
        }
        val identity = if (isPostUpdateReport) {
            val parentId = prefs.getString("updater_post_update_parent_id", null)
                ?: requestId.removeSuffix("_post")
            if (!requestId.endsWith("_post") || requestId != parentId.take(48) + "_post") {
                recordEvent(System.currentTimeMillis(), "UPDATER_RESULT_BLOCKED", CHATGPT_PACKAGE,
                    "id=" + requestId + " reason=POST_UPDATE_PARENT_BINDING_MISMATCH")
                return
            }
            val parent = operationLedger?.snapshot(parentId)
            if (parent == null || parent.rootState !in setOf(
                    OperationRootState.VERIFIED_TERMINAL,
                    OperationRootState.USER_ATTESTED_DELIVERY
                )
            ) {
                recordEvent(System.currentTimeMillis(), "UPDATER_RESULT_BLOCKED", CHATGPT_PACKAGE,
                    "id=" + requestId + " reason=PARENT_UPDATE_NOT_TERMINAL parent_id=" + parentId)
                return
            }
            updaterPostReportOperationIdentity(requestId, parentId, parent.identityDigest)
        } else {
            markerOperationIdentity(requestId, "UPDATE_SELF")
        } ?: return
        if (!reserveLedgerOperation(identity)) {
            recordEvent(System.currentTimeMillis(), "UPDATER_RESULT_BLOCKED", CHATGPT_PACKAGE,
                "id=" + requestId + " reason=LEDGER_ADMISSION_DENIED")
            return
        }
        if (prefs.getString("pending_action_id", null) != null) {
            prefs.edit().putString("updater_status_delivery", "WAITING_FOR_EXISTING_ACTION").apply()
            recordEvent(System.currentTimeMillis(), "UPDATER_RESULT_WAITING", CHATGPT_PACKAGE,
                "id=" + requestId + " reason=ANOTHER_ACTION_PENDING")
            return
        }
        if (prefs.getBoolean("context_handoff_pending", false)) {
            if (!reserveLedgerOperation(identity)) {
                recordEvent(System.currentTimeMillis(), "UPDATER_RESULT_BLOCKED", CHATGPT_PACKAGE,
                    "id=" + requestId + " reason=LEDGER_RESERVATION_FAILED_CONTEXT_HANDOFF")
                return
            }
            val saved = prefs.edit()
                .putString("pending_action_id", requestId)
                .putString("pending_action_result", result)
                .putString("pending_action_tool", identity.toolName)
                .putString("pending_action_semantic_reference", identity.semanticReference)
                .putString("pending_action_stage", "WAITING_NEW_CHAT")
                .putString("updater_status_delivery", "WAITING_NEW_CHAT")
                .commit()
            if (!saved) recordEvent(System.currentTimeMillis(), "UPDATER_RESULT_BLOCKED",
                CHATGPT_PACKAGE, "id=" + requestId + " reason=PENDING_PREFERENCE_COMMIT_FAILED")
            return
        }
        val root = findChatGptRoot()
        if (root == null || root.packageName?.toString() != CHATGPT_PACKAGE) {
            root?.recycle()
            prefs.edit().putString("updater_status_delivery", "WAITING_FOR_CHATGPT_ROOT").apply()
            recordEvent(System.currentTimeMillis(), "UPDATER_RESULT_WAITING", CHATGPT_PACKAGE,
                "id=" + requestId + " reason=CHATGPT_ROOT_UNAVAILABLE")
            return
        }
        val composer = findNode(root) { it.isEditable }
        if (composer == null) {
            prefs.edit().putString("updater_status_delivery", "WAITING_FOR_COMPOSER").apply()
            recordEvent(System.currentTimeMillis(), "UPDATER_RESULT_WAITING", CHATGPT_PACKAGE,
                "id=" + requestId + " reason=COMPOSER_NOT_FOUND")
            return
        }
        val draft = try { composer.text?.toString().orEmpty() } finally { composer.recycle() }
        if (draft.isNotBlank()) {
            prefs.edit().putString("updater_status_delivery", "BLOCKED_COMPOSER_NOT_EMPTY").apply()
            recordEvent(System.currentTimeMillis(), "UPDATER_RESULT_BLOCKED", CHATGPT_PACKAGE,
                "id=" + requestId + " reason=COMPOSER_NOT_EMPTY pending_report_preserved=true")
            return
        }
        val pendingSaved = prefs.edit()
            .putString("pending_action_id", requestId)
            .putString("pending_action_result", result)
            .putString("pending_action_tool", identity.toolName)
            .putString("pending_action_semantic_reference", identity.semanticReference)
            .putString("pending_action_stage", "SETTING_DRAFT")
            .putLong("pending_action_detected_time", System.currentTimeMillis())
            .commit()
        if (!pendingSaved || !stagePendingLedgerForSend(requestId, identity.toolName, result, prefs)) {
            recordEvent(System.currentTimeMillis(), "UPDATER_RESULT_BLOCKED", CHATGPT_PACKAGE,
                "id=" + requestId + " reason=PENDING_OR_LEDGER_STAGE_FAILED")
            return
        }
        val freshRoot = findChatGptRoot()
        if (freshRoot == null || freshRoot.packageName?.toString() != CHATGPT_PACKAGE) {
            freshRoot?.recycle()
            prefs.edit().putString("pending_action_stage", "SETTING_DRAFT").apply()
            return
        }
        val freshComposer = findNode(freshRoot) { it.isEditable }
        if (freshComposer == null) {
            prefs.edit().putString("pending_action_stage", "SETTING_DRAFT").apply()
            return
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, result)
        }
        val inserted = try { freshComposer.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }
            finally { freshComposer.recycle() }
        if (!inserted) {
            prefs.edit().putString("pending_action_stage", "SETTING_DRAFT")
                .putString("updater_status_delivery", "INSERT_FAILED").apply()
            recordEvent(System.currentTimeMillis(), "UPDATER_RESULT_BLOCKED", CHATGPT_PACKAGE,
                "id=" + requestId + " reason=SET_TEXT_FAILED")
            return
        }
        prefs.edit()
            .putString("pending_action_stage", "DRAFT_SET")
            .putString("updater_status_delivery", "DRAFT_SET")
            .apply()
        recordEvent(System.currentTimeMillis(), "ACTION_RESULT_INSERTED", CHATGPT_PACKAGE,
            "id=" + requestId + " tool=" + identity.toolName)
        schedulePendingSend(350L)
    }

    private fun processHermesAction(captured: String) {
        if (!operationLedgerReady) return
        val action = OdinToolRegistry.parse(captured) ?: return
        val tool = action.tool.name
        val requestId = action.requestId
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        if (tool == OdinTool.CONFIRM_NOT_SENT.name) {
            val identity = markerOperationIdentity(requestId, tool, action.targetId) ?: return
            val outcome = operationLedger?.recordRejectedCommand(identity, System.currentTimeMillis())
                ?: LedgerTransition.STORAGE_ERROR
            recordEvent(System.currentTimeMillis(), "ACTION_RECOVERY_REJECTED",
                CHATGPT_PACKAGE, "id=" + requestId + " target=" + action.targetId.orEmpty() +
                    " reason=ONE_SHOT_RECOVERY_NOT_ENABLED ledger=" + outcome.name)
            return
        }
        if (tool == "UPDATE_SELF") {
            val identity = markerOperationIdentity(requestId, tool) ?: return
            val processedIds = prefs.getString("processed_action_ids", "").orEmpty()
                .split(",").filter { it.isNotBlank() }.toMutableSet()
            val existingRoot = operationLedger?.snapshot(requestId)
            val alreadyKnownToPreferences =
                requestId in processedIds ||
                    prefs.getString("updater_request_id", null) == requestId
            if (alreadyKnownToPreferences && existingRoot == null) {
                val rejected = operationLedger?.recordRejectedCommand(
                    identity, System.currentTimeMillis()
                )
                recordEvent(System.currentTimeMillis(), "UPDATER_CHECK_BLOCKED", CHATGPT_PACKAGE,
                    "id=" + requestId + " reason=LEGACY_UPDATER_ID_WITHOUT_LEDGER_ROOT outcome=" +
                        rejected?.name)
                return
            }
            if (!reserveLedgerOperation(identity)) {
                recordEvent(System.currentTimeMillis(), "UPDATER_CHECK_BLOCKED", CHATGPT_PACKAGE,
                    "id=" + requestId + " reason=LEDGER_ADMISSION_DENIED")
                return
            }
            if (requestId in processedIds ||
                prefs.getString("updater_request_id", null) == requestId) return
            if (isAssistantGenerating()) return
            prefs.edit()
                .putString("updater_request_id", requestId)
                .putString("updater_phase", "CHECKING_RELEASE")
                .putLong("updater_request_time", System.currentTimeMillis())
                .apply()
            recordEvent(System.currentTimeMillis(), "UPDATER_CHECK_REQUESTED", CHATGPT_PACKAGE,
                "id=" + requestId + " source=explicit_chat_action")
            UpdateManager.checkForUpdate(applicationContext) { result ->
                if (!operationLedgerReady) return@checkForUpdate
                val latest = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                val phase = if (result.updateReady) "DOWNLOADED_AND_VERIFIED" else
                    if (result.message.contains("up to date", true)) "UP_TO_DATE" else "CHECK_FAILED"
                val response = buildString {
                    append("ODIN_RESULT id=").append(requestId).append(" tool=UPDATE_SELF\n")
                    append("Check status: ").append(phase).append('\n')
                    append(result.message)
                    if (result.updateReady) {
                        append("\nInstallation: Odin will open Android's installer after this status is sent. ")
                        append("You must confirm installation in Android.")
                    }
                }
                val callbackEvent = operationLedger?.recordCallbackEvent(
                    requestId, phase, 1, response, System.currentTimeMillis()
                ) ?: LedgerTransition.STORAGE_ERROR
                val rootState = operationLedger?.snapshot(requestId)?.rootState
                if ((callbackEvent != LedgerTransition.APPLIED &&
                        callbackEvent != LedgerTransition.ALREADY_APPLIED) ||
                    (rootState != OperationRootState.RESERVED && rootState != OperationRootState.ACTIVE)
                ) {
                    recordEvent(System.currentTimeMillis(), "UPDATER_CALLBACK_REJECTED", CHATGPT_PACKAGE,
                        "id=" + requestId + " phase=" + phase + " reason=LEDGER_ROOT_NOT_LIVE")
                    return@checkForUpdate
                }
                latest.edit()
                    .putString("updater_status", result.message)
                    .putString("updater_phase", phase)
                    .putLong("updater_last_check_time", System.currentTimeMillis())
                    .putBoolean("updater_install_after_report", result.updateReady)
                    .putString("updater_initial_report_id", requestId)
                    .putString("updater_initial_report_text", response)
                    .putBoolean("updater_initial_report_pending", true)
                    .apply()
                mainHandler.post {
                    if (latest.getString("pending_action_id", null) == null) {
                        queueUpdaterResult(requestId, response)
                        if (latest.getString("pending_action_id", null) == requestId) {
                            latest.edit().putBoolean("updater_initial_report_pending", false).apply()
                        }
                    }
                }
                recordEvent(System.currentTimeMillis(), "UPDATER_CHECK_FINISHED", CHATGPT_PACKAGE,
                    "id=" + requestId + " update_ready=" + result.updateReady + " response_queued=true")
            }
            rememberProcessedAction(requestId)
            return
        }
        val processed = prefs.getString("processed_action_ids", "").orEmpty()
            .split(",").filter { it.isNotBlank() }.toMutableSet()
        if (requestId in processed ||
            prefs.getString("pending_action_id", null) == requestId
        ) return
        val existingPendingId = prefs.getString("pending_action_id", null)
        if (!existingPendingId.isNullOrBlank()) {
            recordEvent(System.currentTimeMillis(), "ACTION_WAITING_FOR_PENDING_ACTION",
                CHATGPT_PACKAGE, "id=" + requestId + " pending_id=" + existingPendingId)
            return
        }

        // The action marker can become visible before ChatGPT finishes streaming.
        // Leave it unconsumed; later accessibility events will retry after Stop disappears.
        if (isAssistantGenerating()) {
            if (prefs.getString("last_action_waiting_generation_id", null) != requestId) {
                prefs.edit().putString("last_action_waiting_generation_id", requestId).apply()
                recordEvent(System.currentTimeMillis(), "ACTION_WAITING_FOR_ASSISTANT_COMPLETE",
                    CHATGPT_PACKAGE, "id=" + requestId + " reason=ASSISTANT_STILL_GENERATING")
            }
            return
        }
        prefs.edit().remove("last_action_waiting_generation_id").apply()

        // Record the first moment this action becomes visible to Accessibility.
        // This is the practical start point for latency measurement; it may be
        // slightly later than the assistant's message-emission time.
        val detectedAt = System.currentTimeMillis()
        prefs.edit().putLong("pending_action_detected_time", detectedAt).apply()
        recordEvent(detectedAt, "ACTION_DETECTED", CHATGPT_PACKAGE,
            "id=" + requestId + " tool=" + tool)

        // If ChatGPT has reached its context limit, do not write into the old
        // conversation. Persist the exact result and wait for the new-chat handoff.
        val result = when (tool) {
            "DEVICE_TIME" -> "ODIN_RESULT id=" + requestId +
                " tool=DEVICE_TIME value=" + formatTimestamp(System.currentTimeMillis())
            "DEVICE_STATUS" -> buildDeviceStatusResult(requestId)
            "DEVICE_NETWORK" -> buildDeviceNetworkResult(requestId)
            "DIAGNOSTICS" -> buildDiagnosticsResult(requestId)
            else -> return
        }
        // Once the exact context-limit UI has been identified, never paste an
        // action result into the old conversation, even while the click is pending
        // or ChatGPT has not completed the transition yet.
        val operationIdentity = markerOperationIdentity(requestId, tool) ?: return
        if (prefs.getBoolean("context_handoff_pending", false)) {
            if (!reserveLedgerOperation(operationIdentity)) {
                recordEvent(System.currentTimeMillis(), "ACTION_BLOCKED", CHATGPT_PACKAGE,
                    "id=" + requestId + " reason=LEDGER_RESERVATION_FAILED")
                return
            }
            val saved = prefs.edit()
                .putString("pending_action_id", requestId)
                .putString("pending_action_result", result)
                .putString("pending_action_tool", tool)
                .putString("pending_action_stage", "WAITING_NEW_CHAT")
                .commit()
            if (!saved) {
                recordEvent(System.currentTimeMillis(), "ACTION_BLOCKED", CHATGPT_PACKAGE,
                    "id=" + requestId + " reason=PENDING_PREFERENCE_COMMIT_FAILED")
                return
            }
            recordEvent(System.currentTimeMillis(), "ACTION_WAITING_NEW_CHAT", CHATGPT_PACKAGE,
                "id=" + requestId + " result_saved=true ledger_reserved=true")
            return
        } else if (prefs.getBoolean("context_handoff_pending", false)) {
            prefs.edit()
                .putBoolean("context_handoff_pending", false)
                .putBoolean("context_handoff_action_clicked", false)
                .remove("context_handoff_click_time")
                .apply()
        }

        val activeRootForComposer = findChatGptRoot()
        if (activeRootForComposer == null) {
            recordEvent(System.currentTimeMillis(), "ACTION_RETRY_PENDING", CHATGPT_PACKAGE,
                "id=" + requestId + " reason=ACTIVE_ROOT_MISSING")
            return
        }
        val composer = findNode(activeRootForComposer) { it.isEditable }
        if (composer == null) {
            // Do not consume the request. Later accessibility events can retry it.
            recordEvent(System.currentTimeMillis(), "ACTION_RETRY_PENDING", CHATGPT_PACKAGE,
                "id=" + requestId + " reason=COMPOSER_NOT_FOUND")
            return
        }

        val existingDraft = composer.text?.toString().orEmpty()
        val composerLayoutDirection = resources.configuration.layoutDirection
        if (existingDraft.isNotBlank()) {
            composer.recycle()
            val rejected = operationLedger?.recordRejectedCommand(
                operationIdentity, System.currentTimeMillis()
            )
            rememberProcessedAction(requestId)
            recordEvent(System.currentTimeMillis(), "ACTION_BLOCKED", CHATGPT_PACKAGE,
                "id=" + requestId + " reason=COMPOSER_NOT_EMPTY ledger=" + rejected?.name)
            return
        }

        // Reserve identity first, then durably stage the exact pending envelope
        // before touching the composer. Startup can finish staging if the process
        // dies between the preference commit and the SQLite transaction.
        if (!reserveLedgerOperation(operationIdentity)) {
            composer.recycle()
            recordEvent(System.currentTimeMillis(), "ACTION_BLOCKED", CHATGPT_PACKAGE,
                "id=" + requestId + " reason=LEDGER_RESERVATION_FAILED")
            return
        }
        val pendingSaved = prefs.edit().putString("pending_action_id", requestId)
            .putString("pending_action_result", result)
            .putString("pending_action_tool", tool)
            .putString("pending_action_stage", "SETTING_DRAFT").commit()
        if (!pendingSaved || !stagePendingLedgerForSend(requestId, tool, result, prefs)) {
            composer.recycle()
            recordEvent(System.currentTimeMillis(), "ACTION_BLOCKED", CHATGPT_PACKAGE,
                "id=" + requestId + " reason=PENDING_OR_LEDGER_STAGE_FAILED")
            return
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, result)
        }
        val textSet = try {
            composer.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } finally {
            composer.recycle()
        }
        if (!textSet) {
            prefs.edit().putString("pending_action_stage", "SETTING_DRAFT").apply()
            // Keep the request ID and exact result reserved for a later recovery.
            recordEvent(System.currentTimeMillis(), "ACTION_RETRY_PENDING", CHATGPT_PACKAGE,
                "id=" + requestId + " reason=SET_TEXT_FAILED")
            return
        }

        prefs.edit().putString("pending_action_stage", "DRAFT_SET").apply()
        recordEvent(System.currentTimeMillis(), "ACTION_RESULT_INSERTED", CHATGPT_PACKAGE,
            "id=" + requestId + " tool=" + tool + " draft_saved=true")
        schedulePendingSend(350L)

    }


    // Restore a saved action result into the new conversation after ChatGPT's
    // exact context-limit transition. Never paste into the old transcript.
    private fun resumePendingContextHandoff(captured: String) {
        if (!operationLedgerReady) return
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        if (!prefs.getBoolean("context_handoff_pending", false) ||
            !prefs.getBoolean("context_handoff_action_clicked", false)) return

        // If no tool result was waiting when the context barrier appeared, create
        // a generic continuation job so the new chat still receives resume-odin.
        if (prefs.getString("pending_action_stage", "") != "WAITING_NEW_CHAT") {
            val existingPendingId = prefs.getString("pending_action_id", null)
            if (!existingPendingId.isNullOrBlank()) {
                val existingStage = prefs.getString("pending_action_stage", "")
                if (existingStage !in setOf("SETTING_DRAFT", "DRAFT_SET", "BLOCKED_USER_DRAFT")) {
                    // A dispatch-intent operation cannot be transformed into a new-chat retry.
                    return
                }
            } else {
                val snapshot = prefs.getString("context_handoff_snapshot", "").orEmpty()
            val existingContextRequestId = prefs.getString("context_handoff_request_id", null)
            val requestId = existingContextRequestId ?: ("resume-odin-" + System.currentTimeMillis())
            if (existingContextRequestId == null &&
                !prefs.edit().putString("context_handoff_request_id", requestId).commit()
            ) {
                recordEvent(System.currentTimeMillis(), "CONTEXT_RESUME_BLOCKED", CHATGPT_PACKAGE,
                    "reason=CONTEXT_REQUEST_ID_COMMIT_FAILED")
                return
            }
            val continuation = buildString {
                append("resume-odin\n\n")
                append("The previous ChatGPT conversation reached its context limit. Continue the user's active task using this partial snapshot of the visible conversation. Older messages may be missing.\n\n")
                append("ODIN_CONTEXT_SNAPSHOT\n")
                append(snapshot)
            }
            val identity = contextResumeOperationIdentity(requestId, snapshot)
            if (!reserveLedgerOperation(identity)) {
                recordEvent(System.currentTimeMillis(), "CONTEXT_RESUME_BLOCKED", CHATGPT_PACKAGE,
                    "id=" + requestId + " reason=LEDGER_ADMISSION_DENIED")
                return
            }
            val saved = prefs.edit()
                .putString("pending_action_id", requestId)
                .putString("pending_action_result", continuation)
                .putString("pending_action_tool", "CONTEXT_RESUME")
                .putString("pending_action_semantic_reference", identity.semanticReference)
                .putString("context_handoff_request_id", requestId)
                .putString("pending_action_stage", "WAITING_NEW_CHAT")
                .putLong("pending_action_detected_time", System.currentTimeMillis())
                .commit()
            if (!saved) return
            recordEvent(System.currentTimeMillis(), "CONTEXT_RESUME_QUEUED", CHATGPT_PACKAGE,
                "id=" + requestId + " snapshot_chars=" + snapshot.length)
            }
        }

        val id = prefs.getString("pending_action_id", null) ?: return
        val result = prefs.getString("pending_action_result", null) ?: return
        val tool = prefs.getString("pending_action_tool", "DEVICE_TIME").orEmpty()
        val clickedAt = prefs.getLong("context_handoff_click_time", 0L)
        if (clickedAt <= 0L || System.currentTimeMillis() - clickedAt < 1200L) return
        if (isAssistantGenerating()) {
            recordEvent(System.currentTimeMillis(), "CONTEXT_HANDOFF_WAITING", CHATGPT_PACKAGE,
                "id=" + id + " reason=NEW_CHAT_ASSISTANT_STILL_GENERATING")
            return
        }

        val oldActionId = prefs.getString("context_handoff_old_action_id", "").orEmpty()
        if (oldActionId.isNotBlank() &&
            Regex("(?:HERMES|ODIN)_ACTION: (?:DEVICE_TIME|DEVICE_STATUS|DIAGNOSTICS|UPDATE_SELF)\\s+id=" +
                Regex.escape(oldActionId)).containsMatchIn(captured)) return
        if (captured.contains("continue in a new chat", ignoreCase = true)) return

        val continuationDraft = prefs.getString("context_handoff_prepared_result", null)
            ?: if (tool == "CONTEXT_RESUME") {
                result
            } else {
                val snapshotBudget = (12000 - result.length - 600).coerceAtLeast(0)
                val snapshot = prefs.getString("context_handoff_snapshot", "").orEmpty().takeLast(snapshotBudget)
                buildString {
                    append("resume-odin\n\n")
                    append("The previous ChatGPT conversation reached its context limit. Continue the user's active task using this partial snapshot of the visible conversation. Older messages may be missing.\n\n")
                    append("ODIN_CONTEXT_SNAPSHOT\n")
                    append(snapshot)
                    append("\n\nPending Odin operation result:\n")
                    append(result)
                }
            }

        val root = findChatGptRoot() ?: return
        if (root.packageName?.toString() != CHATGPT_PACKAGE) {
            root.recycle()
            return
        }
        val composer = findNode(root) { it.isEditable } ?: return
        val existingDraft = try { composer.text?.toString().orEmpty() } finally { composer.recycle() }
        if (existingDraft.isNotBlank() &&
            existingDraft.filterNot { it.isWhitespace() } !=
                continuationDraft.filterNot { it.isWhitespace() }
        ) {
            recordEvent(System.currentTimeMillis(), "CONTEXT_HANDOFF_WAITING", CHATGPT_PACKAGE,
                "id=" + id + " reason=NEW_CHAT_COMPOSER_NOT_EMPTY")
            return
        }

        // Bind prepared bytes to the exact root, identity, and source attempt
        // generation before changing SQLite. Startup accepts only this generation
        // or its single pre-dispatch staged successor.
        val preparedSource = operationLedger?.snapshot(id)
        val preparedSourceGeneration = preparedSource?.attemptGeneration ?: -1
        if (preparedSource == null ||
            !isPreparedContextAttemptEligible(
                preparedSource.rootState,
                preparedSource.attemptState,
                preparedSource.attemptGeneration,
                preparedSource.attemptGeneration ?: -1
            )
        ) {
            recordEvent(System.currentTimeMillis(), "CONTEXT_HANDOFF_BLOCKED", CHATGPT_PACKAGE,
                "id=" + id + " reason=PREPARED_SOURCE_NOT_LIVE")
            return
        }
        val preparedBytes = continuationDraft.toByteArray(Charsets.UTF_8).size
        val preparedDigest = sha256Utf8Hex(continuationDraft)
        val preparedSaved = prefs.edit()
            .putString("context_handoff_prepared_result", continuationDraft)
            .putString("context_handoff_prepared_request_id", id)
            .putString("context_handoff_prepared_identity_digest", preparedSource.identityDigest)
            .putInt("context_handoff_prepared_source_generation", preparedSourceGeneration)
            .putString("context_handoff_prepared_result_digest", preparedDigest)
            .putInt("context_handoff_prepared_result_bytes", preparedBytes)
            .commit()
        if (!preparedSaved) {
            recordEvent(System.currentTimeMillis(), "CONTEXT_HANDOFF_BLOCKED", CHATGPT_PACKAGE,
                "id=" + id + " reason=PREPARED_RESULT_COMMIT_FAILED")
            return
        }
        if (!stagePendingLedgerForSend(id, tool, continuationDraft, prefs)) {
            recordEvent(System.currentTimeMillis(), "CONTEXT_HANDOFF_BLOCKED", CHATGPT_PACKAGE,
                "id=" + id + " reason=LEDGER_STAGE_OR_BINDING_FAILED")
            return
        }

        val existingMatches = existingDraft.isNotBlank() &&
            existingDraft.filterNot { it.isWhitespace() } ==
                continuationDraft.filterNot { it.isWhitespace() }
        val stageToPersist = if (existingMatches) "DRAFT_SET" else "SETTING_DRAFT"
        val stagedPreferences = prefs.edit()
            .putString("pending_action_result", continuationDraft)
            .putString("pending_action_stage", stageToPersist)
            .putBoolean("context_handoff_pending", false)
            .remove("context_handoff_snapshot")
            .remove("context_handoff_old_action_id")
            .remove("context_handoff_prepared_result")
            .remove("context_handoff_prepared_request_id")
            .remove("context_handoff_prepared_identity_digest")
            .remove("context_handoff_prepared_source_generation")
            .remove("context_handoff_prepared_result_digest")
            .remove("context_handoff_prepared_result_bytes")
            .commit()
        if (!stagedPreferences) {
            recordEvent(System.currentTimeMillis(), "CONTEXT_HANDOFF_BLOCKED", CHATGPT_PACKAGE,
                "id=" + id + " reason=PENDING_ENVELOPE_COMMIT_FAILED")
            return
        }

        if (existingMatches) {
            recordEvent(System.currentTimeMillis(), "CONTEXT_HANDOFF_DRAFT_RECOVERED", CHATGPT_PACKAGE,
                "id=" + id + " existing_draft_matches_saved_continuation=true")
            schedulePendingSend(350L)
            return
        }

        val freshRoot = findChatGptRoot() ?: return
        if (freshRoot.packageName?.toString() != CHATGPT_PACKAGE) {
            freshRoot.recycle()
            return
        }
        val freshComposer = findNode(freshRoot) { it.isEditable } ?: return
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, continuationDraft)
        }
        val inserted = try {
            freshComposer.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } finally {
            freshComposer.recycle()
        }
        if (inserted) {
            val draftBound = prefs.edit().putString("pending_action_stage", "DRAFT_SET").commit()
            if (!draftBound) {
                recordEvent(System.currentTimeMillis(), "CONTEXT_HANDOFF_BLOCKED", CHATGPT_PACKAGE,
                    "id=" + id + " reason=DRAFT_STAGE_COMMIT_FAILED")
                return
            }
            recordEvent(System.currentTimeMillis(), "CONTEXT_HANDOFF_NEW_CHAT_READY", CHATGPT_PACKAGE,
                "id=" + id + " old_marker_absent=true continuation=resume-odin")
            recordEvent(System.currentTimeMillis(), "ACTION_RESULT_INSERTED", CHATGPT_PACKAGE,
                "id=" + id + " tool=" + tool + " destination=new_chat continuation=resume-odin")
            schedulePendingSend(350L)
        } else {
            recordEvent(System.currentTimeMillis(), "CONTEXT_HANDOFF_WAITING", CHATGPT_PACKAGE,
                "id=" + id + " reason=RESULT_INSERT_FAILED")
        }
    }

    // Resolve an interrupted SET_TEXT operation before any send attempt.
    private fun recoverPendingDraft(delayMs: Long) {
        if (!operationLedgerReady) return
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        if (prefs.getString("pending_action_stage", "") != "SETTING_DRAFT") return
        val id = prefs.getString("pending_action_id", null) ?: return
        val result = prefs.getString("pending_action_result", null) ?: return
        if (!canResumeLedgerPending(id, result)) return
        val root = findChatGptRoot() ?: return
        if (root.packageName?.toString() != CHATGPT_PACKAGE) {
            root.recycle()
            return
        }
        val composer = findNode(root) { it.isEditable } ?: return
        val draft = try { composer.text?.toString().orEmpty() } finally { composer.recycle() }
        val compactDraft = draft.filterNot { it.isWhitespace() }
        val compactResult = result.filterNot { it.isWhitespace() }
        when {
            compactDraft == compactResult -> {
                prefs.edit().putString("pending_action_stage", "DRAFT_SET").apply()
                recordEvent(System.currentTimeMillis(), "ACTION_DRAFT_RECOVERED", CHATGPT_PACKAGE,
                    "id=$id result_matches_composer=true")
                schedulePendingSend(delayMs)
            }
            draft.isBlank() -> {
                // Keep the result durable. A transiently empty composer does not
                // prove the result was inserted, and must never erase the pending job.
                prefs.edit().putString("pending_action_stage", "BLOCKED_USER_DRAFT").apply()
                recordEvent(System.currentTimeMillis(), "ACTION_DRAFT_RECOVERY_WAITING", CHATGPT_PACKAGE,
                    "id=$id reason=RESULT_NOT_PRESENT pending_result_preserved=true")
            }
            else -> {
                // The composer belongs to the user. Preserve both their draft and
                // Odin's result; resume only after the composer is empty or matches.
                prefs.edit().putString("pending_action_stage", "BLOCKED_USER_DRAFT").apply()
                recordEvent(System.currentTimeMillis(), "ACTION_BLOCKED", CHATGPT_PACKAGE,
                    "id=$id reason=RECOVERY_FOUND_DIFFERENT_DRAFT pending_result_preserved=true user_draft_untouched=true")
            }
        }
    }

    // Keep an Odin result durable when the user has another draft in the composer.
    // Resume only after the composer becomes empty or already contains this exact result.
    private fun recoverBlockedPendingDraft() {
        if (!operationLedgerReady) return
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        if (prefs.getString("pending_action_stage", "") != "BLOCKED_USER_DRAFT") return
        val id = prefs.getString("pending_action_id", null) ?: return
        val result = prefs.getString("pending_action_result", null) ?: return
        if (!canResumeLedgerPending(id, result)) return
        val root = findChatGptRoot() ?: return
        if (root.packageName?.toString() != CHATGPT_PACKAGE) {
            root.recycle()
            return
        }
        val composer = findNode(root) { it.isEditable } ?: return
        val draft = try { composer.text?.toString().orEmpty() } finally { composer.recycle() }
        val compactDraft = draft.filterNot { it.isWhitespace() }
        val compactResult = result.filterNot { it.isWhitespace() }
        if (compactDraft == compactResult) {
            prefs.edit().putString("pending_action_stage", "DRAFT_SET").apply()
            schedulePendingSend(350L)
        } else if (draft.isBlank()) {
            val freshRoot = findChatGptRoot() ?: return
            if (freshRoot.packageName?.toString() != CHATGPT_PACKAGE) {
                freshRoot.recycle()
                return
            }
            val freshComposer = findNode(freshRoot) { it.isEditable } ?: return
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, result)
            }
            val inserted = try { freshComposer.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }
                finally { freshComposer.recycle() }
            if (inserted) {
                prefs.edit().putString("pending_action_stage", "DRAFT_SET").apply()
                recordEvent(System.currentTimeMillis(), "ACTION_DRAFT_RECOVERED", CHATGPT_PACKAGE,
                    "id=" + id + " reason=COMPOSER_BECAME_EMPTY saved_result_restored=true")
                schedulePendingSend(350L)
            }
        }
    }

    private fun deferPendingSend(id: String, reason: String) {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val result = prefs.getString("pending_action_result", null) ?: return
        if (!operationLedgerReady || !isCapturedPendingSendCurrent(
                id, result,
                prefs.getString("pending_action_id", null),
                prefs.getString("pending_action_result", null),
                prefs.getString("pending_action_stage", "DRAFT_SET")
            )
        ) {
            recordEvent(System.currentTimeMillis(), "ACTION_SEND_ATTEMPT_SKIPPED", CHATGPT_PACKAGE,
                "id=" + id + " reason=CAPTURED_RESULT_STALE")
            return
        }
        val attempts = (prefs.getInt("pending_action_retry_count", 0) + 1).coerceAtMost(10)
        prefs.edit().putInt("pending_action_retry_count", attempts).apply()
        // Back off from 2s to at most 30s. Accessibility events can wake the
        // pipeline sooner; do not hammer a missing ChatGPT root/control every second.
        val delay = (1000L shl attempts.coerceAtMost(5)).coerceAtMost(30_000L)
        recordEvent(System.currentTimeMillis(), "ACTION_SEND_RETRY_WAITING", CHATGPT_PACKAGE,
            "id=$id reason=$reason retry=$attempts next_delay_ms=$delay")
        schedulePendingSend(delay)
    }

    // Re-schedule a saved draft after a service reconnect or a fresh ChatGPT event.
    // SEND_ATTEMPTED is never replayed automatically, preventing duplicate messages.
    private fun schedulePendingSend(delayMs: Long) {
        if (!operationLedgerReady) return
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val id = prefs.getString("pending_action_id", null) ?: return
        val result = prefs.getString("pending_action_result", null) ?: return
        val stage = prefs.getString("pending_action_stage", "DRAFT_SET")
        if (prefs.getBoolean("context_handoff_pending", false) ||
            !isPendingSendStageClickEligible(stage) || !canResumeLedgerPending(id, result)
        ) return
        val scheduledSnapshot = operationLedger?.snapshot(id) ?: return
        val capturedGeneration = scheduledSnapshot.attemptGeneration ?: return
        if (!isCapturedAttemptGenerationCurrent(
                capturedGeneration, prefs.getInt("pending_action_attempt_generation", -1)
            )
        ) return
        if (prefs.getString("pending_action_tool", "") == "HEARTBEAT" &&
            !prefs.getBoolean("heartbeat_enabled", false)) return

        // Accessibility events arrive in bursts. Keep one queued send callback
        // per pending action instead of stacking one callback per event.
        if (scheduledPendingSendId == id &&
            scheduledPendingSendGeneration == capturedGeneration &&
            pendingSendRunnable != null
        ) return
        pendingSendRunnable?.let(mainHandler::removeCallbacks)
        pendingSendRunnable = null
        scheduledPendingSendId = id
        scheduledPendingSendGeneration = capturedGeneration
        recordEvent(System.currentTimeMillis(), "ACTION_SEND_SCHEDULED", CHATGPT_PACKAGE,
            "id=" + id + " delay_ms=" + delayMs)

        lateinit var task: Runnable
        task = Runnable {
            if (pendingSendRunnable === task) {
                pendingSendRunnable = null
                scheduledPendingSendId = null
                scheduledPendingSendGeneration = null
            }
            if (!prefs.getBoolean(KEY_MONITORING_PAUSED, false) &&
                isCapturedPendingSendCurrent(
                    id, result,
                    prefs.getString("pending_action_id", null),
                    prefs.getString("pending_action_result", null),
                    prefs.getString("pending_action_stage", "DRAFT_SET")
                ) &&
                isCapturedAttemptGenerationCurrent(
                    capturedGeneration, prefs.getInt("pending_action_attempt_generation", -1)
                ) &&
                operationLedger?.snapshot(id)?.attemptGeneration == capturedGeneration
            ) {
                recordEvent(System.currentTimeMillis(), "ACTION_SEND_CALLBACK_STARTED", CHATGPT_PACKAGE,
                    "id=" + id + " generation=" + capturedGeneration)
                attemptPendingSend(id, result, capturedGeneration)
            } else {
                recordEvent(System.currentTimeMillis(), "ACTION_SEND_CALLBACK_SKIPPED", CHATGPT_PACKAGE,
                    "id=" + id + " reason=STATE_CHANGED_OR_PAUSED")
            }
        }
        pendingSendRunnable = task
        mainHandler.postDelayed(task, delayMs)
    }

    private fun scheduleHeartbeatCheck(delayMs: Long? = null) {
        if (!operationLedgerReady) return
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        if (!prefs.getBoolean("heartbeat_enabled", false)) return
        heartbeatRunnable?.let(mainHandler::removeCallbacks)
        val now = System.currentTimeMillis()
        var dueAt = prefs.getLong("heartbeat_next_due_time", 0L)
        if (dueAt <= 0L) {
            dueAt = now + HEARTBEAT_INTERVAL_MS
            prefs.edit().putLong("heartbeat_next_due_time", dueAt).apply()
        }
        val delay = delayMs ?: (dueAt - now).coerceAtLeast(1000L)
        lateinit var task: Runnable
        task = Runnable {
            if (heartbeatRunnable === task) heartbeatRunnable = null
            if (prefs.getBoolean(KEY_MONITORING_PAUSED, false)) {
                scheduleHeartbeatCheck(60_000L)
                return@Runnable
            }
            trySendHeartbeatIfDue()
            val pendingTool = prefs.getString("pending_action_tool", "")
            val nextDue = prefs.getLong("heartbeat_next_due_time", 0L)
            val nextDelay = if (pendingTool == "HEARTBEAT" || nextDue <= System.currentTimeMillis()) {
                60_000L
            } else {
                (nextDue - System.currentTimeMillis()).coerceAtLeast(1000L)
            }
            scheduleHeartbeatCheck(nextDelay)
        }
        heartbeatRunnable = task
        mainHandler.postDelayed(task, delay.coerceAtLeast(1000L))
    }

    private fun trySendHeartbeatIfDue() {
        if (!operationLedgerReady) return
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        if (prefs.getBoolean(KEY_MONITORING_PAUSED, false) ||
            prefs.getBoolean("context_handoff_pending", false) ||
            !prefs.getBoolean("heartbeat_enabled", false)) return
        val now = System.currentTimeMillis()
        var dueAt = prefs.getLong("heartbeat_next_due_time", 0L)
        if (dueAt <= 0L) {
            dueAt = now + HEARTBEAT_INTERVAL_MS
            prefs.edit().putLong("heartbeat_next_due_time", dueAt).apply()
            return
        }
        if (now < dueAt) return
        val heartbeatInFlight = prefs.getString("heartbeat_in_flight_id", null)
        if (!heartbeatInFlight.isNullOrBlank()) {
            if (prefs.getString("heartbeat_last_defer_reason", "") != "HEARTBEAT_UNCONFIRMED") {
                prefs.edit().putString("heartbeat_last_defer_reason", "HEARTBEAT_UNCONFIRMED").apply()
                recordEvent(now, "HEARTBEAT_DEFERRED", CHATGPT_PACKAGE,
                    "reason=HEARTBEAT_UNCONFIRMED id=" + heartbeatInFlight)
            }
            return
        }
        prefs.edit().putBoolean("heartbeat_due", true).apply()
        fun defer(reason: String) {
            if (prefs.getString("heartbeat_last_defer_reason", "") != reason) {
                prefs.edit().putString("heartbeat_last_defer_reason", reason).apply()
                recordEvent(System.currentTimeMillis(), "HEARTBEAT_DEFERRED", CHATGPT_PACKAGE,
                    "reason=" + reason)
            }
        }
        if (prefs.getString("pending_action_id", null) != null) {
            defer("ANOTHER_ACTION_PENDING")
            return
        }
        if (prefs.getBoolean("context_handoff_pending", false)) {
            defer("CONTEXT_HANDOFF_PENDING")
            return
        }
        if (isAssistantGenerating()) {
            defer("ASSISTANT_STILL_GENERATING")
            return
        }
        val root = findChatGptRoot()
        if (root == null || root.packageName?.toString() != CHATGPT_PACKAGE) {
            root?.recycle()
            defer("CHATGPT_NOT_FOREGROUND")
            return
        }
        val composer = findNode(root) { it.isEditable }
        if (composer == null) {
            defer("COMPOSER_NOT_FOUND")
            return
        }
        val draft = try { composer.text?.toString().orEmpty() } finally { composer.recycle() }
        if (draft.isNotBlank()) {
            defer("COMPOSER_NOT_EMPTY")
            return
        }
        val requestId = "heartbeat-" + dueAt
        val message = "ODIN_HEARTBEAT id=" + requestId +
            " status=RUNNING time=" + formatTimestamp(dueAt) + " monitoring=ACTIVE"
        val heartbeatIdentity = heartbeatOperationIdentity(requestId)
        if (!reserveLedgerOperation(heartbeatIdentity)) {
            defer("LEDGER_RESERVATION_FAILED")
            return
        }
        val pendingSaved = prefs.edit()
            .putString("heartbeat_in_flight_id", requestId)
            .putString("pending_action_id", requestId)
            .putString("pending_action_result", message)
            .putString("pending_action_tool", "HEARTBEAT")
            .putString("pending_action_stage", "SETTING_DRAFT")
            .putLong("pending_action_detected_time", now)
            .commit()
        if (!pendingSaved || !stagePendingLedgerForSend(requestId, "HEARTBEAT", message, prefs)) {
            defer("PENDING_OR_LEDGER_STAGE_FAILED")
            return
        }
        val freshRoot = findChatGptRoot()
        if (freshRoot == null || freshRoot.packageName?.toString() != CHATGPT_PACKAGE) {
            freshRoot?.recycle()
            prefs.edit().putString("pending_action_stage", "SETTING_DRAFT").apply()
            defer("CHATGPT_ROOT_LOST")
            return
        }
        val freshComposer = findNode(freshRoot) { it.isEditable }
        if (freshComposer == null) {
            prefs.edit().putString("pending_action_stage", "SETTING_DRAFT").apply()
            defer("COMPOSER_DISAPPEARED")
            return
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, message)
        }
        val inserted = try { freshComposer.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }
            finally { freshComposer.recycle() }
        if (!inserted) {
            prefs.edit().putString("pending_action_stage", "SETTING_DRAFT").apply()
            defer("SET_TEXT_FAILED")
            return
        }
        prefs.edit().putString("pending_action_stage", "DRAFT_SET").apply()
        recordEvent(System.currentTimeMillis(), "HEARTBEAT_DRAFT_INSERTED", CHATGPT_PACKAGE,
            "id=" + requestId + " interval_ms=" + HEARTBEAT_INTERVAL_MS)
        schedulePendingSend(350L)
    }

    private fun scheduleContextHandoffRetry() {
        if (!operationLedgerReady) return
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        if (!prefs.getBoolean("context_handoff_pending", false) ||
            prefs.getBoolean(KEY_MONITORING_PAUSED, false)) {
            contextHandoffRetryRunnable?.let(mainHandler::removeCallbacks)
            contextHandoffRetryRunnable = null
            return
        }
        if (contextHandoffRetryRunnable != null) return
        lateinit var task: Runnable
        task = Runnable {
            if (contextHandoffRetryRunnable === task) contextHandoffRetryRunnable = null
            if (!prefs.getBoolean("context_handoff_pending", false) ||
                prefs.getBoolean(KEY_MONITORING_PAUSED, false)) return@Runnable
            val attempts = prefs.getInt("context_handoff_retry_count", 0)
            if (attempts >= MAX_CONTEXT_HANDOFF_RETRIES) {
                recordEvent(System.currentTimeMillis(), "CONTEXT_CONTINUE_RETRY_LIMIT",
                    CHATGPT_PACKAGE, "attempts=" + attempts)
                return@Runnable
            }
            prefs.edit().putInt("context_handoff_retry_count", attempts + 1).apply()
            processContextLimitContinuation("")
            scheduleContextHandoffRetry()
        }
        contextHandoffRetryRunnable = task
        mainHandler.postDelayed(task, CONTEXT_HANDOFF_RETRY_DELAY_MS)
    }

    override fun onDestroy() {
        operationLedgerReady = false
        operationLedger?.close()
        operationLedger = null
        pendingSendRunnable?.let(mainHandler::removeCallbacks)
        pendingVerificationRunnable?.let(mainHandler::removeCallbacks)
        heartbeatRunnable?.let(mainHandler::removeCallbacks)
        if (heartbeatSettingReceiverRegistered) {
            unregisterReceiver(heartbeatSettingReceiver)
            heartbeatSettingReceiverRegistered = false
        }
        contextHandoffRetryRunnable?.let(mainHandler::removeCallbacks)
        pendingSendRunnable = null
        pendingVerificationRunnable = null
        scheduledPendingVerificationId = null
        heartbeatRunnable = null
        contextHandoffRetryRunnable = null
        scheduledPendingSendId = null
        scheduledPendingSendGeneration = null
        super.onDestroy()
    }

    private fun attemptPendingSend(id: String, result: String, capturedGeneration: Int) {
        if (!operationLedgerReady) return
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        if (prefs.getBoolean("context_handoff_pending", false) ||
            !isCapturedPendingSendCurrent(
                id, result,
                prefs.getString("pending_action_id", null),
                prefs.getString("pending_action_result", null),
                prefs.getString("pending_action_stage", "DRAFT_SET")
            ) ||
            !isCapturedAttemptGenerationCurrent(
                capturedGeneration, prefs.getInt("pending_action_attempt_generation", -1)
            ) ||
            operationLedger?.snapshot(id)?.attemptGeneration != capturedGeneration ||
            !canResumeLedgerPending(id, result)
        ) {
            recordEvent(System.currentTimeMillis(), "ACTION_SEND_BLOCKED", CHATGPT_PACKAGE,
                "id=" + id + " reason=LEDGER_OR_PENDING_BINDING_REJECTED")
            return
        }
        if (prefs.getString("pending_action_tool", "") == "HEARTBEAT" &&
            !prefs.getBoolean("heartbeat_enabled", false)) {
            recordEvent(System.currentTimeMillis(), "HEARTBEAT_SEND_BLOCKED", CHATGPT_PACKAGE,
                "id=" + id + " reason=HEARTBEAT_DISABLED")
            return
        }
        val now = System.currentTimeMillis()
        if (now - prefs.getLong("pending_action_last_attempt", 0L) < 1000L) {
            recordEvent(now, "ACTION_SEND_ATTEMPT_SKIPPED", CHATGPT_PACKAGE,
                "id=" + id + " reason=THROTTLED")
            return
        }
        prefs.edit().putLong("pending_action_last_attempt", now).apply()
        recordEvent(now, "ACTION_SEND_ATTEMPT_STARTED", CHATGPT_PACKAGE,
            "id=" + id + " stage=" + prefs.getString("pending_action_stage", "unknown"))

        if (isAssistantGenerating()) {
            deferPendingSend(id, "ASSISTANT_STILL_GENERATING")
            return
        }
        val root = findChatGptRoot()
        if (root == null || root.packageName?.toString() != CHATGPT_PACKAGE) {
            root?.recycle()
            deferPendingSend(id, "CHATGPT_ROOT_UNAVAILABLE")
            return
        }
        val composer = findNode(root) { it.isEditable }
        if (composer == null) {
            deferPendingSend(id, "COMPOSER_NOT_FOUND")
            return
        }
        val bounds = Rect()
        val draft = try {
            composer.getBoundsInScreen(bounds)
            composer.text?.toString().orEmpty()
        } finally {
            composer.recycle()
        }

        val normalizedDraft = draft.filterNot { it.isWhitespace() }
        val normalizedResult = result.filterNot { it.isWhitespace() }
        if (normalizedDraft != normalizedResult) {
            if (draft.isBlank()) {
                deferPendingSend(id, "COMPOSER_EMPTY_AWAITING_VERIFICATION")
            } else {
                prefs.edit()
                    .putString("pending_action_stage", "BLOCKED_USER_DRAFT")
                    .putString("pending_action_verification_state", "BLOCKED_BY_USER_DRAFT")
                    .apply()
                recordEvent(now, "ACTION_BLOCKED", CHATGPT_PACKAGE,
                    "id=$id reason=DRAFT_MODIFIED_BY_USER saved_result_preserved=true")
            }
            return
        }

        val sendRoot = findChatGptRoot()
        if (sendRoot == null || sendRoot.packageName?.toString() != CHATGPT_PACKAGE) {
            sendRoot?.recycle()
            deferPendingSend(id, "SEND_ROOT_UNAVAILABLE")
            return
        }
        val density = resources.displayMetrics.density
        val candidates = ArrayList<Pair<AccessibilityNodeInfo, Rect>>()
        var disabledSendControlVisible = false
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(sendRoot)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (node.packageName?.toString() == CHATGPT_PACKAGE) {
                val label = (node.contentDescription?.toString().orEmpty() + " " +
                    node.text?.toString().orEmpty()).trim().lowercase(Locale.ROOT)
                val viewId = node.viewIdResourceName.orEmpty().lowercase(Locale.ROOT)
                val labelled = Regex("\\b(send|submit)(?:\\s+(?:message|prompt))?\\b").containsMatchIn(label) ||
                    ((viewId.contains("send") || viewId.contains("submit")) && !viewId.contains("resend"))
                val promotional = label.contains("upgrade") || label.contains("try pro") ||
                    label.contains("bring astra") || label.contains("full access")
                if (labelled && !promotional) {
                    // Keep the check simple: use the labeled control, or its clickable parent.
                    val target = if (node.isClickable && node.isVisibleToUser && !node.isEditable) {
                        AccessibilityNodeInfo.obtain(node)
                    } else {
                        findClickableAncestor(node, 4)
                    }
                    if (target != null && target.isVisibleToUser && target.isEnabled &&
                        target.packageName?.toString() == CHATGPT_PACKAGE) {
                        val b = Rect()
                        target.getBoundsInScreen(b)
                        if (candidates.none { it.first == target }) {
                            candidates.add(Pair(target, b))
                        } else {
                            target.recycle()
                        }
                    } else {
                        target?.recycle()
                    }
                }
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i)
                    if (child != null) {
                        if (child.packageName?.toString() == CHATGPT_PACKAGE) queue.add(child)
                        else child.recycle()
                    }
                }
            }
            node.recycle()
        }

        // Candidates are added only after a Send/Submit label is found on the
        // control or one of its descendants, so no geometric guessing is needed.
        val selected = candidates.firstOrNull()
        if (selected == null) {
            deferPendingSend(id, if (disabledSendControlVisible) "SEND_CONTROL_DISABLED" else
                "NO_SEND_CONTROL composerBounds=" + bounds.flattenToString())
            return
        }

        // Revalidate the captured operation tuple after the full accessibility
        // traversal. The SQLite transaction is the final authorization immediately
        // before the preference marker and the only ACTION_CLICK invocation.
        val dispatchIntentAt = System.currentTimeMillis()
        if (!isCapturedPendingSendCurrent(
                id, result,
                prefs.getString("pending_action_id", null),
                prefs.getString("pending_action_result", null),
                prefs.getString("pending_action_stage", null)
            )
        ) {
            candidates.forEach { it.first.recycle() }
            recordEvent(dispatchIntentAt, "ACTION_SEND_BLOCKED", CHATGPT_PACKAGE,
                "id=" + id + " reason=FINAL_PENDING_TUPLE_CHANGED click_invoked=false")
            return
        }
        val snapshot = operationLedger?.snapshot(id)
        val identityDigest = snapshot?.identityDigest
        val currentGeneration = snapshot?.attemptGeneration
        if (snapshot == null || identityDigest == null || currentGeneration == null ||
            currentGeneration != capturedGeneration ||
            !isCapturedAttemptGenerationCurrent(
                capturedGeneration, prefs.getInt("pending_action_attempt_generation", -1)
            ) ||
            prefs.getString("pending_action_identity_digest", null) != identityDigest
        ) {
            candidates.forEach { it.first.recycle() }
            recordEvent(dispatchIntentAt, "ACTION_SEND_BLOCKED", CHATGPT_PACKAGE,
                "id=" + id + " reason=LEDGER_BINDING_MISSING click_invoked=false")
            return
        }
        val dispatchAuthorized = operationLedger?.beginDispatch(
            id, identityDigest, currentGeneration, result, dispatchIntentAt
        ) == LedgerTransition.APPLIED
        if (!dispatchAuthorized) {
            candidates.forEach { it.first.recycle() }
            recordEvent(dispatchIntentAt, "ACTION_SEND_BLOCKED", CHATGPT_PACKAGE,
                "id=" + id + " reason=DURABLE_DISPATCH_GATE_REJECTED click_invoked=false")
            return
        }
        val intentPersisted = prefs.edit()
            .putString("pending_action_stage", "SEND_ATTEMPTED")
            .putLong("pending_action_submit_time", dispatchIntentAt)
            .remove("pending_action_verification_state")
            .commit()
        if (!intentPersisted) {
            candidates.forEach { it.first.recycle() }
            recordEvent(dispatchIntentAt, "ACTION_SEND_BLOCKED", CHATGPT_PACKAGE,
                "id=" + id + " reason=DISPATCH_PREFERENCE_COMMIT_FAILED click_invoked=false ledger_intent_committed=true")
            return
        }
        // Final post-commit fence: if any preference/binding changed after the
        // SQLite dispatch intent, do not invoke the click. The durable intent stays
        // unresolved and therefore cannot be replayed.
        if (prefs.getString("pending_action_id", null) != id ||
            prefs.getString("pending_action_result", null) != result ||
            prefs.getString("pending_action_stage", null) != "SEND_ATTEMPTED" ||
            prefs.getString("pending_action_identity_digest", null) != identityDigest ||
            prefs.getInt("pending_action_attempt_generation", -1) != currentGeneration ||
            prefs.getBoolean(KEY_MONITORING_PAUSED, false) ||
            prefs.getBoolean("context_handoff_pending", false)
        ) {
            candidates.forEach { it.first.recycle() }
            recordEvent(dispatchIntentAt, "ACTION_SEND_BLOCKED", CHATGPT_PACKAGE,
                "id=" + id + " reason=POST_COMMIT_FENCE_CHANGED click_invoked=false")
            schedulePendingVerification(id, 900L)
            return
        }

        var clickException = false
        val click = try {
            selected.first.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } catch (_: Exception) {
            clickException = true
            false
        } finally {
            candidates.forEach { it.first.recycle() }
        }
        // A false return or exception occurs after the invocation boundary. Treat it
        // as unresolved; never reset DRAFT_SET or schedule a second click.
        val gesture = false
        val submitted = click
        recordEvent(System.currentTimeMillis(), "ACTION_SEND_CLICK_RESULT", CHATGPT_PACKAGE,
            "id=" + id + " accessibility_click=" + click + " click_exception=" + clickException +
                " gesture_dispatched=" + gesture + " submitted=" + submitted +
                " dispatch_intent_persisted=true candidate_count=" + candidates.size)
        if (!submitted) {
            recordEvent(System.currentTimeMillis(), "ACTION_SEND_CLICK_UNCONFIRMED", CHATGPT_PACKAGE,
                "id=" + id + " reason=INVOCATION_OUTCOME_UNKNOWN retry_blocked=true")
        } else {
            recordEvent(System.currentTimeMillis(), "ACTION_SUBMIT_TRIGGERED_WAITING_VERIFY",
                CHATGPT_PACKAGE, "id=$id method=ACCESSIBILITY_CLICK bounds=" +
                    selected.second.flattenToString())
        }
        schedulePendingVerification(id, 900L)
    }

    // Verify a successful click on a timer as well as on accessibility events.
    // This closes the gap where ChatGPT updates the composer/conversation without
    // emitting a callback Odin happens to observe. A timeout never causes a blind
    // resend: verifyPendingAction decides VERIFIED or UNCERTAIN, never a retry.
    private fun schedulePendingVerification(id: String, delayMs: Long) {
        if (!operationLedgerReady) return
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val scheduledAt = System.currentTimeMillis()
        val snapshot = operationLedger?.snapshot(id)
        if (!isActiveDispatchVerificationScheduleEligible(snapshot, scheduledAt)) {
            recordEvent(scheduledAt, "ACTION_SEND_VERIFY_BLOCKED", CHATGPT_PACKAGE,
                "id=" + id +
                    " reason=LEDGER_DISPATCH_AUTHORITY_UNAVAILABLE timer_scheduled=false")
            return
        }
        val awaitingInLedger =
            snapshot?.attemptState == SendAttemptState.AWAITING_USER_CONFIRMATION
        if (prefs.getString("pending_action_id", null) != id ||
            prefs.getString("pending_action_stage", "") != "SEND_ATTEMPTED" ||
            (prefs.getString("pending_action_verification_state", "") == "UNCERTAIN" &&
                !awaitingInLedger)
        ) return

        if (scheduledPendingVerificationId == id && pendingVerificationRunnable != null) return
        pendingVerificationRunnable?.let(mainHandler::removeCallbacks)
        scheduledPendingVerificationId = id
        recordEvent(System.currentTimeMillis(), "ACTION_SEND_VERIFY_SCHEDULED", CHATGPT_PACKAGE,
            "id=$id delay_ms=$delayMs")

        lateinit var task: Runnable
        task = Runnable {
            if (pendingVerificationRunnable === task) {
                pendingVerificationRunnable = null
                scheduledPendingVerificationId = null
            }
            if (prefs.getBoolean(KEY_MONITORING_PAUSED, false) ||
                prefs.getString("pending_action_id", null) != id ||
                prefs.getString("pending_action_stage", "") != "SEND_ATTEMPTED") return@Runnable
            if (prefs.getString("pending_action_verification_state", "") == "UNCERTAIN") {
                val reviewAt = System.currentTimeMillis()
                val durableSnapshot = operationLedger?.snapshot(id)
                if (!isActiveDispatchVerificationScheduleEligible(durableSnapshot, reviewAt)) {
                    recordEvent(reviewAt, "ACTION_UNCERTAIN_REVIEW_BLOCKED", CHATGPT_PACKAGE,
                        "id=" + id +
                            " reason=LEDGER_DISPATCH_AUTHORITY_UNAVAILABLE timer_scheduled=false")
                    return@Runnable
                }
                val durableDispatchAt = durableSnapshot?.dispatchIntentAt ?: return@Runnable
                val elapsed = (reviewAt - durableDispatchAt).coerceAtLeast(0L)
                val delay = if (elapsed >= UNCERTAIN_ACTION_TTL_MS) 60_000L
                    else (UNCERTAIN_ACTION_TTL_MS - elapsed).coerceAtLeast(1000L)
                scheduleUncertainPendingReview(id, delay)
                return@Runnable
            }

            verifyPendingAction("")
            if (prefs.getString("pending_action_id", null) == id &&
                prefs.getString("pending_action_stage", "") == "SEND_ATTEMPTED" &&
                prefs.getString("pending_action_verification_state", "") != "UNCERTAIN") {
                val submittedAt = prefs.getLong("pending_action_submit_time", 0L)
                val elapsed = if (submittedAt > 0L) System.currentTimeMillis() - submittedAt else 0L
                val nextDelay = if (elapsed < 10_000L) 1_500L else 3_000L
                schedulePendingVerification(id, nextDelay)
            }
        }
        pendingVerificationRunnable = task
        mainHandler.postDelayed(task, delayMs.coerceAtLeast(250L))
    }

    /**
     * Keep a timer alive for an uncertain send even when ChatGPT emits no more
     * accessibility events. The timer performs another full verification pass;
     * it does not submit or edit anything.
     */
    private fun scheduleUncertainPendingReview(id: String, delayMs: Long) {
        if (!operationLedgerReady) return
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val scheduledAt = System.currentTimeMillis()
        if (!isActiveDispatchVerificationScheduleEligible(
                operationLedger?.snapshot(id), scheduledAt
            )
        ) {
            recordEvent(scheduledAt, "ACTION_UNCERTAIN_REVIEW_BLOCKED", CHATGPT_PACKAGE,
                "id=" + id +
                    " reason=LEDGER_DISPATCH_AUTHORITY_UNAVAILABLE timer_scheduled=false")
            return
        }
        if (prefs.getString("pending_action_id", null) != id ||
            prefs.getString("pending_action_stage", "") != "SEND_ATTEMPTED" ||
            prefs.getString("pending_action_verification_state", "") != "UNCERTAIN"
        ) return
        if (scheduledPendingVerificationId == id && pendingVerificationRunnable != null) return

        pendingVerificationRunnable?.let(mainHandler::removeCallbacks)
        scheduledPendingVerificationId = id
        lateinit var task: Runnable
        task = Runnable {
            if (pendingVerificationRunnable === task) {
                pendingVerificationRunnable = null
                scheduledPendingVerificationId = null
            }
            if (prefs.getBoolean(KEY_MONITORING_PAUSED, false) ||
                prefs.getString("pending_action_id", null) != id ||
                prefs.getString("pending_action_verification_state", "") != "UNCERTAIN"
            ) return@Runnable
            verifyPendingAction("")
            if (prefs.getString("pending_action_id", null) == id &&
                prefs.getString("pending_action_verification_state", "") == "UNCERTAIN"
            ) {
                scheduleUncertainPendingReview(id, 60_000L)
            }
        }
        pendingVerificationRunnable = task
        mainHandler.postDelayed(task, delayMs.coerceAtLeast(1000L))
    }

    /**
     * Move a long-unresolved submission out of the single active queue slot.
     * Keep a bounded metadata-only audit trail. Never mark it processed/delivered,
     * and never retry it: the original delivery outcome remains UNKNOWN.
     */
    private fun quarantineUncertainPendingAction(
        requestId: String,
        tool: String,
        stage: String,
        submittedAt: Long,
        quarantinedAt: Long
    ) {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        if (!operationLedgerReady ||
            prefs.getString("pending_action_id", null) != requestId ||
            prefs.getString("pending_action_stage", "") != stage ||
            prefs.getString("pending_action_verification_state", "") != "UNCERTAIN"
        ) return
        val result = prefs.getString("pending_action_result", null) ?: return
        if (!completeLedgerUnknown(requestId, result)) {
            recordEvent(quarantinedAt, "ACTION_QUARANTINE_BLOCKED", CHATGPT_PACKAGE,
                "id=" + requestId + " reason=DURABLE_UNKNOWN_COMMIT_FAILED active_slot_retained=true")
            return
        }
        val ledger = operationLedger ?: return
        val unknownSnapshot = ledger.snapshot(requestId)
        val archiveDigest = unknownSnapshot?.resultDigest
        if (unknownSnapshot?.rootState != OperationRootState.QUARANTINED_UNKNOWN ||
            archiveDigest == null || !ledger.matchesSavedResult(requestId, result)
        ) {
            recordEvent(quarantinedAt, "ACTION_QUARANTINE_BLOCKED", CHATGPT_PACKAGE,
                "id=" + requestId + " reason=UNKNOWN_LEDGER_RESULT_BINDING_FAILED active_slot_retained=true")
            return
        }
        val archive = QuarantinedPayloadStore(prefs).archive(
            requestId, result, archiveDigest, unknownSnapshot.resultBytes
        )
        if (archive != QuarantineArchiveResult.STORED &&
            archive != QuarantineArchiveResult.ALREADY_STORED
        ) {
            prefs.edit()
                .putString("pending_action_stage", "QUARANTINED_UNKNOWN")
                .putString("pending_action_verification_state", "ARCHIVE_PENDING")
                .commit()
            recordEvent(quarantinedAt, "ACTION_QUARANTINE_ARCHIVE_BLOCKED", CHATGPT_PACKAGE,
                "id=" + requestId + " archive=" + archive.name +
                    " exact_result_retained_in_active_slot=true automatic_replay=false")
            return
        }

        val detectedAt = prefs.getLong("pending_action_detected_time", 0L)
        val entry = listOf(
            quarantinedAt.toString(),
            requestId.replace('|', '_').take(120),
            tool.replace('|', '_').take(40),
            stage,
            detectedAt.toString(),
            submittedAt.toString(),
            "UNKNOWN_NOT_REPLAYED"
        ).joinToString("|")
        val history = prefs.getString("quarantined_pending_actions", "").orEmpty()
            .lines().filter { it.isNotBlank() }.toMutableList()
        history.add(entry)

        pendingSendRunnable?.let(mainHandler::removeCallbacks)
        pendingSendRunnable = null
        scheduledPendingSendId = null
        scheduledPendingSendGeneration = null
        pendingVerificationRunnable?.let(mainHandler::removeCallbacks)
        pendingVerificationRunnable = null
        scheduledPendingVerificationId = null

        val edit = prefs.edit()
            .putString("quarantined_pending_actions", history.takeLast(MAX_QUARANTINED_ACTIONS).joinToString("\n"))
            .remove("pending_action_id")
            .remove("pending_action_result")
            .remove("pending_action_tool")
            .remove("pending_action_stage")
            .remove("pending_action_submit_time")
            .remove("pending_action_identity_digest")
            .remove("pending_action_attempt_generation")
            .remove("pending_action_semantic_reference")
            .remove("pending_action_detected_time")
            .remove("pending_action_verification_state")
            .remove("pending_action_retry_count")
            .remove("pending_action_last_attempt")
            .remove("pending_action_diagnostics_recovery_checked")
            .remove("context_handoff_prepared_result")
            .remove("context_handoff_prepared_request_id")
            .remove("context_handoff_prepared_identity_digest")
            .remove("context_handoff_prepared_source_generation")
            .remove("context_handoff_prepared_result_digest")
            .remove("context_handoff_prepared_result_bytes")
            .remove("context_handoff_request_id")
            .remove("context_handoff_snapshot")
            .remove("context_handoff_old_action_id")
            .remove("context_handoff_click_time")
            .putBoolean("context_handoff_pending", false)
            .putBoolean("context_handoff_action_clicked", false)
            .putBoolean("context_continue_clicked", false)
        if (tool == "HEARTBEAT") {
            edit.remove("heartbeat_in_flight_id")
                .putBoolean("heartbeat_due", false)
                .putString("heartbeat_last_defer_reason", "UNCERTAIN_ACTION_QUARANTINED")
        }
        edit.apply()
        recordEvent(quarantinedAt, "ACTION_PENDING_QUARANTINED", CHATGPT_PACKAGE,
            "id=" + requestId + " tool=" + tool +
                " stage=" + stage + " outcome=UNKNOWN active_slot_released=true resend=false")
    }

    private fun clearPendingAction() {
        pendingVerificationRunnable?.let(mainHandler::removeCallbacks)
        pendingVerificationRunnable = null
        scheduledPendingVerificationId = null
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val edit = prefs.edit()
        if (prefs.getString("pending_action_tool", "") == "HEARTBEAT") {
            edit.remove("heartbeat_in_flight_id")
        }
        edit.remove("pending_action_id").remove("pending_action_result")
            .remove("pending_action_tool").remove("pending_action_stage").remove("pending_action_submit_time")
            .remove("pending_action_identity_digest").remove("pending_action_attempt_generation")
            .remove("pending_action_semantic_reference")
            .remove("pending_action_diagnostics_recovery_checked")
            .remove("pending_action_verification_state").remove("pending_action_retry_count")
            .remove("pending_action_last_attempt")
            .remove("pending_action_detected_time")
            .remove("context_handoff_prepared_result")
            .remove("context_handoff_prepared_request_id")
            .remove("context_handoff_prepared_identity_digest")
            .remove("context_handoff_prepared_source_generation")
            .remove("context_handoff_prepared_result_digest")
            .remove("context_handoff_prepared_result_bytes")
            .remove("context_handoff_snapshot")
            .remove("context_handoff_old_action_id")
            .putBoolean("context_handoff_pending", false)
            .putBoolean("context_handoff_action_clicked", false)
            .putBoolean("context_continue_clicked", false)
            .remove("context_handoff_click_time")
            .remove("context_handoff_request_id")
            .apply()
    }

    private fun dispatchTap(bounds: Rect): Boolean {
        if (bounds.isEmpty) return false
        val path = android.graphics.Path().apply {
            moveTo(bounds.exactCenterX(), bounds.exactCenterY())
        }
        val gesture = android.accessibilityservice.GestureDescription.Builder()
            .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(path, 0L, 80L))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    // Consumes the supplied root and returns the matching node, if any.
    // ChatGPT can expose its composer in a non-active application window
    // (for example while the keyboard/IME owns the active window). Prefer the
    // active ChatGPT root, then inspect accessible windows for ChatGPT itself.
    // Returned roots are owned by the caller and must be recycled.
    private fun findChatGptRoot(): AccessibilityNodeInfo? {
        val active = rootInActiveWindow
        if (active != null) {
            if (active.packageName?.toString() == CHATGPT_PACKAGE) return active
            active.recycle()
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return null
        for (window in windows) {
            val candidate = try { window.root } catch (_: Exception) { null } ?: continue
            if (candidate.packageName?.toString() == CHATGPT_PACKAGE) return candidate
            candidate.recycle()
        }
        return null
    }

    private fun findNode(
        root: AccessibilityNodeInfo,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (node.packageName?.toString() == CHATGPT_PACKAGE && predicate(node)) {
                while (queue.isNotEmpty()) queue.removeFirst().recycle()
                return node
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i)
                if (child != null) {
                    if (child.packageName?.toString() == CHATGPT_PACKAGE) queue.add(child)
                    else child.recycle()
                }
            }
            node.recycle()
        }
        return null
    }

    private fun rememberProcessedAction(requestId: String) {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val ids = prefs.getString("processed_action_ids", "").orEmpty()
            .split(",").filter { it.isNotBlank() }.toMutableList()
        if (!ids.contains(requestId)) ids.add(requestId)
        prefs.edit().putString("processed_action_ids", ids.takeLast(50).joinToString(",")).apply()
    }

    override fun onInterrupt() {
        if (!getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getBoolean(KEY_MONITORING_PAUSED, false)) {
            recordEvent(System.currentTimeMillis(), "SERVICE_INTERRUPTED", "", "SERVICE_INTERRUPTED")
        }
    }

    private fun incrementCounter(key: String) {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        prefs.edit().putInt(key, prefs.getInt(key, 0) + 1).apply()
    }

    private fun recordEvent(time: Long, type: String, eventPackage: String, result: String) {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date(time))
        val entry = stamp + " | " + type + " | package=" + eventPackage + " | " + result
        val record = time.toString() + "\t" + entry
        val retentionCutoff = time - ROUTINE_RETENTION_MS
        val importantCutoff = time - IMPORTANT_RETENTION_MS

        fun isImportant(value: String): Boolean {
            val upper = value.uppercase(Locale.ROOT)
            return upper.contains("FAILED") || upper.contains("ERROR") ||
                upper.contains("UNCONFIRMED") || upper.contains("INTERRUPTED") ||
                upper.contains("NO_ACTIVE_ROOT") || upper.contains("REJECTED_ROOT")
        }
        fun loadRecords(key: String, legacyKey: String, limit: Int): MutableList<String> {
            val saved = prefs.getString(key, "").orEmpty()
            val records = saved.lines().filter { it.contains('\t') }.toMutableList()
            if (records.isEmpty()) {
                records.addAll(prefs.getString(legacyKey, "").orEmpty().lines()
                    .filter { it.isNotBlank() }
                    .map { time.toString() + "\t" + it })
            }
            val retained = records.filter { item ->
                val split = item.indexOf('\t')
                val timestamp = item.substring(0, split).toLongOrNull() ?: time
                val text = item.substring(split + 1)
                timestamp >= if (isImportant(text)) importantCutoff else retentionCutoff
            }.takeLast(limit).toMutableList()
            return retained
        }

        val eventRecords = loadRecords("event_history_records", "event_history", MAX_EVENT_RECORDS)
        val actionRecords = loadRecords("action_history_records", "action_history", MAX_ACTION_RECORDS)
        if (type.startsWith("ACTION_") || type.startsWith("CONTEXT_CONTINUE_") ||
            type.startsWith("CONTEXT_HANDOFF_") || type.startsWith("HEARTBEAT_")) {
            actionRecords.add(record)
        }
        eventRecords.add(record)

        fun removeOldestRoutine(records: MutableList<String>): Boolean {
            val index = records.indexOfFirst { item ->
                !isImportant(item.substringAfter('\t', item))
            }
            val removeIndex = if (index >= 0) index else if (records.isNotEmpty()) 0 else -1
            if (removeIndex < 0) return false
            records.removeAt(removeIndex)
            return true
        }
        while (eventRecords.size > MAX_EVENT_RECORDS) removeOldestRoutine(eventRecords)
        while (actionRecords.size > MAX_ACTION_RECORDS) removeOldestRoutine(actionRecords)

        // Enforce the storage budget on the diagnostic payload only. Pending actions,
        // processed IDs, monitoring state, and other operational state are never pruned.
        fun diagnosticBytes(): Int {
            val values = listOf(
                eventRecords.joinToString("\n"),
                actionRecords.joinToString("\n"),
                eventRecords.map { it.substringAfter('\t', it) }.joinToString("\n"),
                actionRecords.map { it.substringAfter('\t', it) }.joinToString("\n"),
                prefs.getString("latest_text", "").orEmpty(),
                prefs.getString("latest_meta", "").orEmpty(),
                prefs.getString("latest_nodes", "").orEmpty()
            )
            return values.sumOf { it.toByteArray(Charsets.UTF_8).size }
        }
        while (diagnosticBytes() > MAX_DIAGNOSTIC_STORAGE_BYTES &&
            (eventRecords.isNotEmpty() || actionRecords.isNotEmpty())) {
            val eventRoutine = eventRecords.indexOfFirst { !isImportant(it.substringAfter('\t', it)) }
            val actionRoutine = actionRecords.indexOfFirst { !isImportant(it.substringAfter('\t', it)) }
            when {
                eventRoutine >= 0 -> eventRecords.removeAt(eventRoutine)
                actionRoutine >= 0 -> actionRecords.removeAt(actionRoutine)
                eventRecords.isNotEmpty() -> eventRecords.removeAt(0)
                else -> actionRecords.removeAt(0)
            }
        }

        val eventDisplay = eventRecords.map { it.substringAfter('\t', it) }
        val actionDisplay = actionRecords.map { it.substringAfter('\t', it) }
        val edit = prefs.edit()
            .putString("event_history_records", eventRecords.joinToString("\n"))
            .putString("action_history_records", actionRecords.joinToString("\n"))
            .putString("event_history", eventDisplay.joinToString("\n"))
            .putString("action_history", actionDisplay.joinToString("\n"))
            .putLong("last_service_event_time", time)
        if (eventPackage == CHATGPT_PACKAGE) edit.putLong("last_chatgpt_event_time", time)
        if (eventPackage.isNotEmpty() && eventPackage != CHATGPT_PACKAGE) {
            edit.putLong("last_other_event_time", time)
        }
        if (result == "NO_ACTIVE_ROOT") edit.putInt("no_active_root_count", prefs.getInt("no_active_root_count", 0) + 1)
        if (result.startsWith("REJECTED_ROOT_NOT_CHATGPT")) {
            edit.putInt("rejected_root_count", prefs.getInt("rejected_root_count", 0) + 1)
        }
        edit.apply()
    }

    private fun eventTypeName(type: Int): String = when (type) {
        AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> "WINDOW_STATE_CHANGED"
        AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> "WINDOW_CONTENT_CHANGED"
        AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> "VIEW_TEXT_CHANGED"
        else -> "OTHER"
    }

    companion object {
        private const val ACCESSIBILITY_BATCH_DELAY_MS = 180L
        internal const val HEARTBEAT_INTERVAL_MS = 10L * 60L * 1000L
        internal const val UNCERTAIN_ACTION_TTL_MS = 10L * 60L * 1000L
        private const val MAX_QUARANTINED_ACTIONS = 20
        private const val CONTEXT_HANDOFF_RETRY_DELAY_MS = 2000L
        private const val MAX_CONTEXT_HANDOFF_RETRIES = 20
        const val PREFS_NAME = "diagnostic"
        const val KEY_MONITORING_PAUSED = "monitoring_paused"
        const val ACTION_HEARTBEAT_SETTING_CHANGED = "org.hermes.bridge.ACTION_HEARTBEAT_SETTING_CHANGED"
        const val ACTION_QUARANTINE_ARCHIVE_CHANGED = "org.hermes.bridge.ACTION_QUARANTINE_ARCHIVE_CHANGED"
        private const val CHATGPT_PACKAGE = "com.openai.chatgpt"
        private const val MAX_NODES = 600
        private const val MAX_CHARS = 16000
        private const val MAX_NODE_REPORT_CHARS = 12000
        private const val MAX_EVENT_RECORDS = 200
        private const val MAX_ACTION_RECORDS = 100
        private const val MAX_DIAGNOSTIC_STORAGE_BYTES = 1024 * 1024
        private const val ROUTINE_RETENTION_MS = 7L * 24L * 60L * 60L * 1000L
        private const val IMPORTANT_RETENTION_MS = 30L * 24L * 60L * 60L * 1000L

        private fun appendValue(output: StringBuilder, seen: MutableSet<String>, value: String) {
            if (value.isEmpty() || !seen.add(value)) return
            if (output.isNotEmpty()) output.append('\n')
            output.append(value)
        }

        fun formatTimestamp(time: Long): String =
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(time))

        fun isEnabled(context: Context): Boolean {
            val expected = ComponentName(context, ChatGptAccessibilityService::class.java)
            val enabled = Settings.Secure.getString(
                context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            return enabled.split(':').any {
                it.equals(expected.flattenToString(), ignoreCase = true)
            }
        }
    }
}
