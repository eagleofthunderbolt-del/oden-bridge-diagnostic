package org.hermes.bridge

import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ContextHandoffLedgerRecoveryTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val databaseNames = mutableListOf<String>()

    @After
    fun cleanUp() {
        databaseNames.forEach { context.deleteDatabase(it) }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun newLedger(name: String): OperationLedger {
        databaseNames += name
        context.deleteDatabase(name)
        return OperationLedger(context, name).also {
            assertTrue(it.bootstrapLegacyState("", "", null, 1_000L))
        }
    }

    private fun identity(requestId: String, snapshot: String): OperationIdentity =
        OperationIdentity(
            requestId = requestId,
            origin = OperationOrigin.CONTEXT_HANDOFF,
            operationType = "CONTEXT_RESUME",
            toolName = "CONTEXT_RESUME",
            semanticReference = "snapshot-sha256:" + sha256Utf8Hex(snapshot)
        )

    @Test
    fun preparedResultWrittenBeforeLedgerStageCanResumeAfterProcessDeath() {
        val name = "context_prepare_before_ledger.db"
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val ledger = newLedger(name)
        val snapshot = "visible context snapshot"
        val operation = identity("resume-odin-1", snapshot)
        val original = "ODIN_RESULT id=resume-odin-1"
        val prepared = "resume-odin\n\n$snapshot\n\nPending result:\n$original"

        assertEquals(LedgerAdmission.CREATED, ledger.reserveOperation(operation, 10L))
        assertEquals(LedgerTransition.APPLIED, ledger.stageInitialAttempt(operation, original, 11L))
        assertTrue(prefs.edit()
            .putString("pending_action_id", operation.requestId)
            .putString("pending_action_result", original)
            .putString("pending_action_identity_digest", operation.digestHex())
            .putInt("pending_action_attempt_generation", 1)
            .putBoolean("context_handoff_pending", true)
            .putString("context_handoff_snapshot", snapshot)
            .commit())

        // Crash boundary A: prepared bytes are durable, SQLite still describes original.
        assertTrue(prefs.edit().putString("context_handoff_prepared_result", prepared).commit())
        ledger.close()
        val reopened = OperationLedger(context, name)
        databaseNames += name
        assertTrue(reopened.bootstrapLegacyState("", "", null, 2_000L))
        assertTrue(reopened.matchesSavedResult(operation.requestId, original))
        assertFalse(reopened.matchesSavedResult(operation.requestId, prepared))

        val restaged = reopened.stageContinuationAttempt(
            operation.requestId, operation.digestHex(), 1, prepared, 2_001L
        )
        assertEquals(LedgerTransition.APPLIED, restaged.first)
        assertEquals(2, restaged.second)
        assertTrue(reopened.matchesSavedResult(operation.requestId, prepared))
        assertTrue(prefs.edit()
            .putString("pending_action_result", prepared)
            .putInt("pending_action_attempt_generation", 2)
            .putString("pending_action_stage", "SETTING_DRAFT")
            .putBoolean("context_handoff_pending", false)
            .remove("context_handoff_snapshot")
            .remove("context_handoff_prepared_result")
            .commit())
        assertTrue(reopened.matchesSavedResult(operation.requestId, prefs.getString("pending_action_result", "")!!))
        assertEquals(2, reopened.snapshot(operation.requestId)?.attemptGeneration)
        reopened.close()
    }

    @Test
    fun processDeathAfterLedgerStageBeforePreferenceBindingIsReconciledFromPreparedBytes() {
        val name = "context_ledger_before_prefs.db"
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val ledger = newLedger(name)
        val snapshot = "visible context snapshot"
        val operation = identity("resume-odin-2", snapshot)
        val original = "ODIN_RESULT id=resume-odin-2"
        val prepared = "resume-odin\n\n$snapshot\n\nPending result:\n$original"

        assertEquals(LedgerAdmission.CREATED, ledger.reserveOperation(operation, 10L))
        assertEquals(LedgerTransition.APPLIED, ledger.stageInitialAttempt(operation, original, 11L))
        assertTrue(prefs.edit()
            .putString("pending_action_id", operation.requestId)
            .putString("pending_action_result", original)
            .putString("pending_action_identity_digest", operation.digestHex())
            .putInt("pending_action_attempt_generation", 1)
            .putBoolean("context_handoff_pending", true)
            .putString("context_handoff_snapshot", snapshot)
            .putString("context_handoff_prepared_result", prepared)
            .commit())

        // Crash boundary B: SQLite has generation 2, active preference still generation 1.
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.stageContinuationAttempt(
                operation.requestId, operation.digestHex(), 1, prepared, 12L
            ).first
        )
        ledger.close()

        val reopened = OperationLedger(context, name)
        databaseNames += name
        assertTrue(reopened.bootstrapLegacyState("", "", null, 3_000L))
        assertFalse(reopened.matchesSavedResult(operation.requestId, original))
        assertTrue(reopened.matchesSavedResult(operation.requestId, prepared))
        val latest = reopened.snapshot(operation.requestId)
        assertNotNull(latest)
        assertEquals(2, latest?.attemptGeneration)

        // Startup's prepared-result reconciliation completes the preference binding.
        assertTrue(prefs.edit()
            .putString("pending_action_result", prepared)
            .putInt("pending_action_attempt_generation", latest!!.attemptGeneration!!)
            .putString("pending_action_stage", "SETTING_DRAFT")
            .putBoolean("context_handoff_pending", false)
            .remove("context_handoff_snapshot")
            .remove("context_handoff_prepared_result")
            .commit())
        assertTrue(reopened.matchesSavedResult(operation.requestId, prepared))
        reopened.close()
    }

    @Test
    fun preparedBytesMatchingDispatchIntentCannotDowngradePendingStage() {
        val name = "context_prepared_dispatch_intent.db"
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val ledger = newLedger(name)
        val snapshotText = "source conversation snapshot"
        val operation = identity("resume-dispatch-guard", snapshotText)
        val prepared = "prepared continuation with exact bytes"

        assertEquals(LedgerAdmission.CREATED, ledger.reserveOperation(operation, 10L))
        assertEquals(LedgerTransition.APPLIED, ledger.stageInitialAttempt(operation, prepared, 11L))
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.beginDispatch(operation.requestId, operation.digestHex(), 1, prepared, 12L)
        )
        assertTrue(prefs.edit()
            .putString("pending_action_id", operation.requestId)
            .putString("pending_action_result", prepared)
            .putString("pending_action_identity_digest", operation.digestHex())
            .putInt("pending_action_attempt_generation", 1)
            .putString("pending_action_stage", "SEND_ATTEMPTED")
            .putBoolean("context_handoff_pending", true)
            .putString("context_handoff_prepared_result", prepared)
            .putString("context_handoff_prepared_request_id", operation.requestId)
            .putString("context_handoff_prepared_identity_digest", operation.digestHex())
            .putInt("context_handoff_prepared_source_generation", 1)
            .putString("context_handoff_prepared_result_digest", sha256Utf8Hex(prepared))
            .putInt("context_handoff_prepared_result_bytes", prepared.toByteArray(Charsets.UTF_8).size)
            .commit())
        ledger.close()

        val reopened = OperationLedger(context, name)
        databaseNames += name
        assertTrue(reopened.bootstrapLegacyState("", "", null, 20L))
        val current = reopened.snapshot(operation.requestId)!!
        assertTrue(reopened.matchesSavedResult(operation.requestId, prepared))
        assertEquals(SendAttemptState.DISPATCH_INTENT, current.attemptState)
        assertFalse(isPreparedContextAttemptEligible(
            current.rootState, current.attemptState,
            current.attemptGeneration,
            prefs.getInt("context_handoff_prepared_source_generation", Int.MIN_VALUE)
        ))
        // The rejected startup reconciliation must leave both dispatch evidence
        // and prepared bytes intact rather than rewriting the slot to SETTING_DRAFT.
        assertEquals("SEND_ATTEMPTED", prefs.getString("pending_action_stage", null))
        assertEquals(prepared, prefs.getString("context_handoff_prepared_result", null))
        reopened.close()
    }

    @Test
    fun orphanGenericContextRequestIdRecoversReservationAndPendingEnvelope() {
        val name = "context_orphan_request.db"
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val ledger = newLedger(name)
        val snapshot = "visible context snapshot"
        val requestId = "resume-odin-3"
        val operation = identity(requestId, snapshot)
        val continuation = "resume-odin\n\n$snapshot"

        // The request ID is committed before the ledger reservation.
        assertTrue(prefs.edit()
            .putBoolean("context_handoff_pending", true)
            .putBoolean("context_handoff_action_clicked", true)
            .putString("context_handoff_request_id", requestId)
            .putString("context_handoff_snapshot", snapshot)
            .commit())
        ledger.close()

        val reopened = OperationLedger(context, name)
        databaseNames += name
        assertTrue(reopened.bootstrapLegacyState("", "", null, 4_000L))
        assertEquals(LedgerAdmission.CREATED, reopened.reserveOperation(operation, 4_001L))
        assertEquals(LedgerTransition.APPLIED, reopened.stageInitialAttempt(operation, continuation, 4_002L))
        val root = reopened.snapshot(requestId)!!
        assertTrue(reopened.matchesSavedResult(requestId, continuation))
        assertTrue(prefs.edit()
            .putString("pending_action_id", requestId)
            .putString("pending_action_result", continuation)
            .putString("pending_action_tool", "CONTEXT_RESUME")
            .putString("pending_action_semantic_reference", operation.semanticReference)
            .putString("pending_action_identity_digest", root.identityDigest)
            .putInt("pending_action_attempt_generation", root.attemptGeneration!!)
            .putString("pending_action_stage", "WAITING_NEW_CHAT")
            .commit())
        assertEquals(OperationRootState.ACTIVE, reopened.snapshot(requestId)?.rootState)
        reopened.close()
    }

    @Test
    fun orphanContextWithCommittedLedgerButNoPendingEnvelopeCanRebindAfterRestart() {
        val name = "context_orphan_after_ledger.db"
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val ledger = newLedger(name)
        val snapshot = "visible context snapshot"
        val requestId = "resume-odin-4"
        val operation = identity(requestId, snapshot)
        val continuation = "resume-odin\n\n$snapshot"

        assertTrue(prefs.edit()
            .putBoolean("context_handoff_pending", true)
            .putBoolean("context_handoff_action_clicked", true)
            .putString("context_handoff_request_id", requestId)
            .putString("context_handoff_snapshot", snapshot)
            .commit())
        assertEquals(LedgerAdmission.CREATED, ledger.reserveOperation(operation, 10L))
        assertEquals(LedgerTransition.APPLIED, ledger.stageInitialAttempt(operation, continuation, 11L))
        ledger.close()

        // Startup sees the stable request ID and must idempotently bind the already
        // committed ledger operation rather than creating a second root or attempt.
        val reopened = OperationLedger(context, name)
        databaseNames += name
        assertTrue(reopened.bootstrapLegacyState("", "", null, 12L))
        assertEquals(LedgerAdmission.ALREADY_EXISTS, reopened.reserveOperation(operation, 13L))
        assertEquals(
            LedgerTransition.ALREADY_APPLIED,
            reopened.stageInitialAttempt(operation, continuation, 14L)
        )
        val root = reopened.snapshot(requestId)!!
        assertTrue(reopened.matchesSavedResult(requestId, continuation))
        assertEquals(1, root.attemptGeneration)
        assertTrue(prefs.edit()
            .putString("pending_action_id", requestId)
            .putString("pending_action_result", continuation)
            .putString("pending_action_tool", "CONTEXT_RESUME")
            .putString("pending_action_semantic_reference", operation.semanticReference)
            .putString("pending_action_identity_digest", root.identityDigest)
            .putInt("pending_action_attempt_generation", root.attemptGeneration!!)
            .putString("pending_action_stage", "WAITING_NEW_CHAT")
            .commit())
        reopened.close()
    }

    private companion object {
        const val PREFS = "context_handoff_ledger_test"
    }
}
