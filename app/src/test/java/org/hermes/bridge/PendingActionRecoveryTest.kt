package org.hermes.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingActionRecoveryTest {
    @Test
    fun queuedSendCannotUseReplacedResultOrChangedStage() {
        assertTrue(isCapturedPendingSendCurrent(
            "root-1", "payload-A", "root-1", "payload-A", "DRAFT_SET"
        ))
        assertFalse(isCapturedPendingSendCurrent(
            "root-1", "payload-A", "root-1", "payload-B", "DRAFT_SET"
        ))
        assertFalse(isCapturedPendingSendCurrent(
            "root-1", "payload-A", "root-1", "payload-A", "SEND_ATTEMPTED"
        ))
        assertFalse(isCapturedPendingSendCurrent(
            "root-1", "payload-A", "root-2", "payload-A", "DRAFT_SET"
        ))
        // Byte-identical payloads are still only valid for the captured root/stage tuple.
        assertTrue(isCapturedPendingSendCurrent(
            "root-1", "payload-A", "root-1", "payload-A", "DRAFT_SET"
        ))
    }

    @Test
    fun uncertainReviewTimerRequiresPositiveNonFutureDispatchTimestamp() {
        assertTrue(isUncertainReviewScheduleEligible(1_000L, 1_000L))
        assertTrue(isUncertainReviewScheduleEligible(1_000L, 1_001L))
        assertFalse(isUncertainReviewScheduleEligible(0L, 1_001L))
        assertFalse(isUncertainReviewScheduleEligible(-1L, 1_001L))
        assertFalse(isUncertainReviewScheduleEligible(1_002L, 1_001L))
    }

    @Test
    fun userAttestationExpiresAtOriginalDispatchDeadline() {
        assertTrue(isUserAttestationWithinTtl(1_000L, 1_500L, 1_000L))
        assertFalse(isUserAttestationWithinTtl(1_000L, 2_000L, 1_000L))
        assertFalse(isUserAttestationWithinTtl(0L, 1_500L, 1_000L))
        assertFalse(isUserAttestationWithinTtl(2_000L, 1_500L, 1_000L))
    }

    @Test
    fun archiveRepairRequiresOnlyActiveCopyToMatchUnknownLedgerRoot() {
        val active = "ledger-exact-result"
        val corrupt = "corrupt-archive"
        assertTrue(isQuarantineArchiveRepairEligible(
            OperationRootState.QUARANTINED_UNKNOWN, true, false, active, corrupt
        ))
        assertTrue(isQuarantineArchiveRepairEligible(
            OperationRootState.QUARANTINED_UNKNOWN, true, false, active, null
        ))
        assertFalse(isQuarantineArchiveRepairEligible(
            OperationRootState.QUARANTINED_UNKNOWN, false, true, corrupt, active
        ))
        assertFalse(isQuarantineArchiveRepairEligible(
            OperationRootState.QUARANTINED_UNKNOWN, false, false, corrupt, "other-corrupt"
        ))
        assertFalse(isQuarantineArchiveRepairEligible(
            OperationRootState.QUARANTINED_UNKNOWN, true, true, active, active
        ))
        assertFalse(isQuarantineArchiveRepairEligible(
            OperationRootState.UNKNOWN_ACKNOWLEDGED, true, false, active, corrupt
        ))
        assertFalse(isQuarantineArchiveRepairEligible(
            OperationRootState.USER_ATTESTED_DELIVERY, true, false, active, corrupt
        ))
    }

    @Test
    fun preparedContextProvenanceBindsRequestIdentityBytesAndSourceGeneration() {
        val requestId = "resume-context-1"
        val identityDigest = "a".repeat(64)
        val result = "prepared continuation"
        val resultDigest = sha256Utf8Hex(result)
        val resultBytes = result.toByteArray(Charsets.UTF_8).size
        assertTrue(isPreparedContextProvenanceValid(
            requestId, requestId, identityDigest, identityDigest,
            3, result, resultDigest, resultBytes
        ))
        assertFalse(isPreparedContextProvenanceValid(
            "other-request", requestId, identityDigest, identityDigest,
            3, result, resultDigest, resultBytes
        ))
        assertFalse(isPreparedContextProvenanceValid(
            requestId, requestId, "b".repeat(64), identityDigest,
            3, result, resultDigest, resultBytes
        ))
        assertFalse(isPreparedContextProvenanceValid(
            requestId, requestId, identityDigest, identityDigest,
            3, result + " changed", resultDigest, resultBytes
        ))
        assertFalse(isPreparedContextProvenanceValid(
            requestId, requestId, identityDigest, identityDigest,
            -2, result, resultDigest, resultBytes
        ))
    }

    @Test
    fun preparedContextCannotRewindDispatchOrTerminalAttempt() {
        assertTrue(isPreparedContextAttemptEligible(
            OperationRootState.ACTIVE, SendAttemptState.STAGED_NOT_DISPATCHED, 2, 1
        ))
        assertTrue(isPreparedContextAttemptEligible(
            OperationRootState.ACTIVE, SendAttemptState.STAGED_NOT_DISPATCHED, 1, 1
        ))
        assertTrue(isPreparedContextAttemptEligible(
            OperationRootState.RESERVED, null, null, -1
        ))
        assertFalse(isPreparedContextAttemptEligible(
            OperationRootState.ACTIVE, SendAttemptState.DISPATCH_INTENT, 2, 1
        ))
        assertFalse(isPreparedContextAttemptEligible(
            OperationRootState.ACTIVE, SendAttemptState.UNKNOWN, 2, 1
        ))
        assertFalse(isPreparedContextAttemptEligible(
            OperationRootState.ACTIVE, SendAttemptState.VERIFIED, 2, 1
        ))
        assertFalse(isPreparedContextAttemptEligible(
            OperationRootState.VERIFIED_TERMINAL, SendAttemptState.VERIFIED, 2, 1
        ))
        assertFalse(isPreparedContextAttemptEligible(
            OperationRootState.ACTIVE, SendAttemptState.STAGED_NOT_DISPATCHED, 3, 1
        ))
    }

    @Test
    fun byteIdenticalReplacementAttemptCannotReuseQueuedGeneration() {
        assertTrue(isCapturedAttemptGenerationCurrent(4, 4))
        assertFalse(isCapturedAttemptGenerationCurrent(4, 5))
        assertFalse(isCapturedAttemptGenerationCurrent(4, null))
    }

    @Test
    fun positiveDeliveryRequiresComposerAndCompleteVisibleResultScan() {
        assertTrue(isPositiveDeliveryEvidence(true, true, true, true))
        assertFalse(isPositiveDeliveryEvidence(false, true, true, true))
        assertFalse(isPositiveDeliveryEvidence(true, false, true, true))
        assertFalse(isPositiveDeliveryEvidence(true, true, false, true))
        assertFalse(isPositiveDeliveryEvidence(true, true, true, false))
    }

    @Test
    fun onlyPreDispatchDraftStageCanEnterSendScheduler() {
        assertTrue(isPendingSendStageClickEligible("DRAFT_SET"))
        assertFalse(isPendingSendStageClickEligible("SEND_ATTEMPTED"))
        assertFalse(isPendingSendStageClickEligible("UNCERTAIN"))
        assertFalse(isPendingSendStageClickEligible("BLOCKED_USER_DRAFT"))
        assertFalse(isPendingSendStageClickEligible("STAGED_NOT_DISPATCHED"))
        assertFalse(isPendingSendStageClickEligible(null))
    }

    @Test
    fun uncertainSubmissionIsQuarantinedOnlyAfterVerificationTtl() {
        val submittedAt = 1_000L
        val ttl = 600_000L
        assertFalse(shouldQuarantineUncertainPendingAction(
            "SEND_ATTEMPTED", "UNCERTAIN", submittedAt, submittedAt + ttl - 1, ttl
        ))
        assertTrue(shouldQuarantineUncertainPendingAction(
            "SEND_ATTEMPTED", "UNCERTAIN", submittedAt, submittedAt + ttl, ttl
        ))
        assertFalse(shouldQuarantineUncertainPendingAction(
            "DRAFT_SET", "UNCERTAIN", submittedAt, submittedAt + ttl, ttl
        ))
        assertFalse(shouldQuarantineUncertainPendingAction(
            "SEND_ATTEMPTED", "NOT_SENT", submittedAt, submittedAt + ttl, ttl
        ))
        assertFalse(shouldQuarantineUncertainPendingAction(
            "SEND_ATTEMPTED", "UNCERTAIN", 0L, submittedAt + ttl, ttl
        ))
        assertFalse(shouldQuarantineUncertainPendingAction(
            "SEND_ATTEMPTED", "UNCERTAIN", submittedAt, submittedAt - 1, ttl
        ))
    }

    @Test
    fun readOnlyDiagnosticsRecoveryRequiresExactUncertainPendingAction() {
        assertTrue(shouldRunReadOnlyDiagnosticsDeliveryRecovery(
            "DIAGNOSTICS", "SEND_ATTEMPTED", "UNCERTAIN", "saved result"
        ))
        assertFalse(shouldRunReadOnlyDiagnosticsDeliveryRecovery(
            "DEVICE_TIME", "SEND_ATTEMPTED", "UNCERTAIN", "saved result"
        ))
        assertFalse(shouldRunReadOnlyDiagnosticsDeliveryRecovery(
            "DIAGNOSTICS", "DRAFT_SET", "UNCERTAIN", "saved result"
        ))
        assertFalse(shouldRunReadOnlyDiagnosticsDeliveryRecovery(
            "DIAGNOSTICS", "SEND_ATTEMPTED", "SENT", "saved result"
        ))
        assertFalse(shouldRunReadOnlyDiagnosticsDeliveryRecovery(
            "DIAGNOSTICS", "SEND_ATTEMPTED", "UNCERTAIN", ""
        ))
    }

    @Test
    fun legacyPreferenceStateNeverAuthorizesNotSentRecovery() {
        assertFalse(canConfirmNotSentRecovery(
            "pending-1", "pending-1", "DEVICE_TIME", "STAGED_NOT_DISPATCHED", "PRE_DISPATCH"
        ))
        assertFalse(canConfirmNotSentRecovery(
            "pending-1", "pending-1", "DIAGNOSTICS", "STAGED_NOT_DISPATCHED", "PRE_DISPATCH"
        ))
        assertFalse(canConfirmNotSentRecovery(
            "pending-1", "pending-1", "DEVICE_TIME", "SEND_ATTEMPTED", "UNCERTAIN"
        ))
        assertFalse(canConfirmNotSentRecovery(
            "pending-1", "pending-1", "DIAGNOSTICS", "SEND_ATTEMPTED", "UNCERTAIN"
        ))
        assertFalse(canConfirmNotSentRecovery(
            "other-id", "pending-1", "DEVICE_TIME", "SEND_ATTEMPTED", "UNCERTAIN"
        ))
        assertFalse(canConfirmNotSentRecovery(
            "pending-1", "pending-1", "UPDATE_SELF", "SEND_ATTEMPTED", "UNCERTAIN"
        ))
        assertFalse(canConfirmNotSentRecovery(
            "", "pending-1", "DIAGNOSTICS", "SEND_ATTEMPTED", "UNCERTAIN"
        ))
    }

    @Test
    fun recoveryOnlyInsertsIntoAnEmptyComposerOrAcceptsExactDraft() {
        assertEquals(
            PendingRecoveryDraftState.INSERT,
            classifyPendingRecoveryDraft("", "ODIN_RESULT id=pending-1")
        )
        assertEquals(
            PendingRecoveryDraftState.INSERT,
            classifyPendingRecoveryDraft("  \n", "ODIN_RESULT id=pending-1")
        )
        assertEquals(
            PendingRecoveryDraftState.ALREADY_PRESENT,
            classifyPendingRecoveryDraft("ODIN_RESULT  id=pending-1", "ODIN_RESULT id=pending-1")
        )
        assertEquals(
            PendingRecoveryDraftState.BLOCKED,
            classifyPendingRecoveryDraft("User's own draft", "ODIN_RESULT id=pending-1")
        )
    }

    @Test
    fun deliveryVerificationMatchesResultSplitAcrossAccessibilityFragments() {
        val result = "ODIN_RESULT id=send-123 tool=DEVICE_TIME value=2026-12-11 07:49:56.435"
        assertTrue(containsNormalizedResultAcrossFragments(
            listOf("ODIN_RESULT id=send-", "123 tool=DEVICE_", "TIME value=2026-12-11", " 07:49:56.435"),
            result
        ))
        assertTrue(containsNormalizedResultAcrossFragments(
            listOf("older message", result, "newer message"),
            result
        ))
    }

    @Test
    fun actionDetectionReconstructsMarkersSplitAcrossAccessibilityFragments() {
        assertEquals(
            "ODIN_ACTION: DIAGNOSTICS id=split-42",
            findActionMarkerAcrossFragments(
                listOf("older message", "ODIN_ACT", "ION:", " DIAG", "NOSTICS", " id=", "split-42"),
                16000
            )
        )
        assertEquals(
            "ODIN_ACTION: DEVICE_TIME id=split-time",
            findActionMarkerAcrossFragments(
                listOf("[[ODIN_", "ACTION: DEVICE_", "TIME id=split-", "time]]"),
                16000
            )
        )
        assertEquals(
            "ODIN_ACTION: CONFIRM_NOT_SENT id=recover-1 target=pending-9",
            findActionMarkerAcrossFragments(
                listOf("ODIN_ACTION: CONFIRM_NOT_SENT", " id=recover-", "1", " target=pending-", "9"),
                16000
            )
        )
    }

    @Test
    fun actionDetectionRejectsUnsupportedOrIncompleteMarkers() {
        assertEquals(null, findActionMarkerAcrossFragments(listOf("ODIN_ACTION: DELETE_ALL id=unsafe"), 16000))
        assertEquals(null, findActionMarkerAcrossFragments(listOf("ODIN_ACTION: DIAGNOSTICS"), 16000))
        assertEquals(null, findActionMarkerAcrossFragments(listOf("ODIN_ACTION: DIAGNOSTICS id=partial"), 12))
    }

    @Test
    fun deliveryVerificationFailsClosedWhenAccessibilityFragmentCountExceedsBound() {
        val result = "ODIN_RESULT id=bounded-123 tool=DIAGNOSTICS payload=complete"
        val fragments = List(129) { if (it == 128) result else "unrelated" }
        assertFalse(containsNormalizedResultAcrossFragments(fragments, result))
    }

    @Test
    fun deliveryVerificationFailsClosedWhenSavedPayloadExceedsBound() {
        assertFalse(containsNormalizedResultAcrossFragments(
            listOf("x".repeat(32769)),
            "x".repeat(32769)
        ))
    }

    @Test
    fun deliveryVerificationRejectsMissingOrEmptyPayload() {
        assertFalse(containsNormalizedResultAcrossFragments(
            listOf("ODIN_RESULT id=send-123", "tool=DEVICE_STATUS"),
            "ODIN_RESULT id=send-123 tool=DEVICE_TIME value=now"
        ))
        assertFalse(containsNormalizedResultAcrossFragments(listOf("anything"), "  "))
    }

}
