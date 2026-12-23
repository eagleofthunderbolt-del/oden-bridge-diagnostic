package org.hermes.bridge

private const val MAX_RESULT_VERIFICATION_FRAGMENTS = 128
private const val MAX_RESULT_VERIFICATION_CHARS = 32_768

internal enum class PendingRecoveryDraftState {
    INSERT,
    ALREADY_PRESENT,
    BLOCKED
}

internal fun isPendingSendStageClickEligible(stage: String?): Boolean = stage == "DRAFT_SET"

internal fun isPositiveDeliveryEvidence(
    composerFound: Boolean,
    resultScanComplete: Boolean,
    composerEmpty: Boolean,
    exactResultVisible: Boolean
): Boolean =
    composerFound && resultScanComplete && composerEmpty && exactResultVisible

internal fun isCapturedPendingSendCurrent(
    capturedId: String,
    capturedResult: String,
    currentId: String?,
    currentResult: String?,
    currentStage: String?
): Boolean =
    currentId == capturedId &&
        currentResult == capturedResult &&
        isPendingSendStageClickEligible(currentStage)

/** A byte-identical result from a replacement attempt is not the captured attempt. */
internal fun isCapturedAttemptGenerationCurrent(
    capturedGeneration: Int,
    currentGeneration: Int?
): Boolean = currentGeneration == capturedGeneration

internal fun isUserAttestationWithinTtl(
    submittedAt: Long,
    now: Long,
    ttlMs: Long
): Boolean = submittedAt > 0L && ttlMs > 0L && now >= submittedAt &&
    now - submittedAt < ttlMs

/** A timer must never be based on a missing or future-dated dispatch timestamp. */
internal fun isUncertainReviewScheduleEligible(
    submittedAt: Long,
    now: Long
): Boolean = submittedAt > 0L && submittedAt <= now

/**
 * A prepared context result may reconcile only against the exact source generation
 * or its single staged successor. Any dispatch/terminal state is irreversible.
 */
internal fun isPreparedContextProvenanceValid(
    preparedRequestId: String?,
    expectedRequestId: String,
    preparedIdentityDigest: String?,
    expectedIdentityDigest: String,
    preparedSourceGeneration: Int,
    preparedResult: String,
    preparedResultDigest: String?,
    preparedResultBytes: Int
): Boolean =
    preparedRequestId == expectedRequestId &&
        preparedIdentityDigest == expectedIdentityDigest &&
        preparedSourceGeneration >= -1 &&
        preparedResultDigest == sha256Utf8Hex(preparedResult) &&
        preparedResultBytes == preparedResult.toByteArray(Charsets.UTF_8).size

internal fun isQuarantineArchiveRepairEligible(
    rootState: OperationRootState,
    activeMatchesLedger: Boolean,
    archiveMatchesLedger: Boolean,
    activeResult: String?,
    archiveResult: String?
): Boolean =
    rootState == OperationRootState.QUARANTINED_UNKNOWN &&
        activeMatchesLedger &&
        !archiveMatchesLedger &&
        !activeResult.isNullOrBlank() &&
        activeResult != archiveResult

internal fun isPreparedContextAttemptEligible(
    rootState: OperationRootState,
    attemptState: SendAttemptState?,
    currentGeneration: Int?,
    sourceGeneration: Int
): Boolean {
    if (sourceGeneration < -1) return false
    if (rootState == OperationRootState.RESERVED) {
        return sourceGeneration == -1 && currentGeneration == null && attemptState == null
    }
    if (rootState != OperationRootState.ACTIVE) return false
    return when (currentGeneration) {
        sourceGeneration -> attemptState == SendAttemptState.AUTHORIZED_NOT_STAGED ||
            attemptState == SendAttemptState.STAGED_NOT_DISPATCHED
        (if (sourceGeneration == -1) 1 else sourceGeneration + 1) ->
            attemptState == SendAttemptState.STAGED_NOT_DISPATCHED
        else -> false
    }
}

/**
 * Legacy SharedPreferences fields cannot prove that an attempt stayed before the
 * dispatch boundary. Confirmation remains disabled until the durable ledger owns
 * the target identity and attempt history.
 */
@Suppress("UNUSED_PARAMETER")
internal fun canConfirmNotSentRecovery(
    targetId: String,
    pendingId: String?,
    pendingTool: String?,
    pendingStage: String?,
    verificationState: String?
): Boolean = false

internal fun classifyPendingRecoveryDraft(
    draft: String,
    savedResult: String
): PendingRecoveryDraftState {
    if (draft.isBlank()) return PendingRecoveryDraftState.INSERT
    return if (draft.filterNot { it.isWhitespace() } ==
        savedResult.filterNot { it.isWhitespace() }
    ) PendingRecoveryDraftState.ALREADY_PRESENT else PendingRecoveryDraftState.BLOCKED
}

/**
 * Only this exact uncertain state may use the read-only DIAGNOSTICS delivery check.
 * It never authorizes composer edits or another send attempt.
 */
internal fun shouldRunReadOnlyDiagnosticsDeliveryRecovery(
    tool: String?,
    stage: String?,
    verificationState: String?,
    savedResult: String?
): Boolean = tool == "DIAGNOSTICS" &&
    stage == "SEND_ATTEMPTED" &&
    verificationState == "UNCERTAIN" &&
    !savedResult.isNullOrBlank()

/**
 * Search bounded adjacent visible fragments. Oversized trees fail closed rather than
 * joining unrelated distant conversation text into a possible false match.
 */
internal fun containsNormalizedResultAcrossFragments(
    fragments: Iterable<String>,
    savedResult: String
): Boolean {
    val expected = savedResult.filterNot { it.isWhitespace() }
    if (expected.isBlank() || expected.length > MAX_RESULT_VERIFICATION_CHARS) return false

    val visibleFragments = fragments.take(MAX_RESULT_VERIFICATION_FRAGMENTS + 1)
        .map { it.filterNot { char -> char.isWhitespace() } }
    if (visibleFragments.size > MAX_RESULT_VERIFICATION_FRAGMENTS) return false

    for (start in visibleFragments.indices) {
        val candidate = StringBuilder()
        for (index in start until minOf(
            visibleFragments.size,
            start + MAX_RESULT_VERIFICATION_FRAGMENTS
        )) {
            val fragment = visibleFragments[index]
            if (candidate.length + fragment.length > MAX_RESULT_VERIFICATION_CHARS) break
            candidate.append(fragment)
            if (candidate.contains(expected)) return true
        }
    }
    return false
}


/**
 * An uncertain submission may be released from the active queue only after a
 * full verification pass has observed an empty composer and failed to find the
 * exact result. It is quarantined, never marked delivered and never replayed.
 */
internal fun shouldQuarantineUncertainPendingAction(
    stage: String?,
    verificationState: String?,
    submittedAt: Long,
    now: Long,
    ttlMs: Long
): Boolean = stage == "SEND_ATTEMPTED" &&
    verificationState == "UNCERTAIN" &&
    submittedAt > 0L &&
    now >= submittedAt &&
    now - submittedAt >= ttlMs
