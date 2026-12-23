package org.hermes.bridge

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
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
class OperationLedgerTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val databaseNames = mutableListOf<String>()

    @After
    fun cleanUp() {
        databaseNames.forEach { context.deleteDatabase(it) }
    }

    private fun newLedger(
        name: String,
        maxRoots: Int = 4096,
        maxBytes: Long = 1_048_576L,
        maxUnresolved: Int = 64,
        clock: () -> Long = { System.currentTimeMillis() }
    ): OperationLedger {
        databaseNames += name
        context.deleteDatabase(name)
        return OperationLedger(context, name, maxRoots, maxBytes, maxUnresolved, clock).also {
            assertTrue(it.bootstrapLegacyState("", "", null, 1_000L))
        }
    }

    private fun identity(
        requestId: String,
        toolName: String = "DEVICE_TIME",
        targetId: String? = null
    ) = OperationIdentity(
        requestId = requestId,
        origin = OperationOrigin.MARKER,
        operationType = "MARKER_ACTION",
        toolName = toolName,
        targetId = targetId
    )

    private fun stageAndBegin(
        ledger: OperationLedger,
        operation: OperationIdentity,
        result: String,
        now: Long = 2_000L
    ) {
        assertEquals(LedgerAdmission.CREATED, ledger.reserveOperation(operation, now))
        assertEquals(LedgerTransition.APPLIED, ledger.stageInitialAttempt(operation, result, now + 1))
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.beginDispatch(operation.requestId, operation.digestHex(), 1, result, now + 2)
        )
    }

    @Test
    fun userAttestationIsDistinctTerminalAndAtomicallyBoundToExactAttempt() {
        val ledger = newLedger("ledger_user_attested.db", clock = { 23L })
        val operation = identity("user-attested-1")
        val result = "ODIN_RESULT id=user-attested-1 tool=DEVICE_TIME"
        stageAndBegin(ledger, operation, result, 10L)

        assertEquals(
            LedgerTransition.APPLIED,
            ledger.markAwaitingUserConfirmation(
                operation.requestId, operation.digestHex(), 1, result, 20L
            )
        )
        val awaiting = ledger.snapshot(operation.requestId)!!
        assertEquals(OperationRootState.ACTIVE, awaiting.rootState)
        assertEquals(SendAttemptState.AWAITING_USER_CONFIRMATION, awaiting.attemptState)
        // Moving from dispatch intent to confirmation may update updated_at,
        // but must never rewrite the immutable original dispatch T0.
        assertEquals(12L, awaiting.dispatchIntentAt)
        assertEquals(
            LedgerTransition.REJECTED,
            ledger.markVerified(operation.requestId, 1, result, 20L)
        )

        assertEquals(
            LedgerTransition.REJECTED,
            ledger.markUserAttestedDelivery(
                operation.requestId, operation.digestHex(), 1, result + " changed", Long.MAX_VALUE
            )
        )
        assertEquals(
            LedgerTransition.IDENTITY_CONFLICT,
            ledger.markUserAttestedDelivery(
                operation.requestId, "f".repeat(64), 1, result, Long.MAX_VALUE
            )
        )
        // Callback phase tokens share the historical event table, so the
        // attestation phase must be reserved against callback pre-emption.
        assertEquals(
            LedgerTransition.REJECTED,
            ledger.recordCallbackEvent(
                operation.requestId, "USER_ATTESTED_DELIVERY", 1, result, 22L
            )
        )
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.markUserAttestedDelivery(
                operation.requestId, operation.digestHex(), 1, result, Long.MAX_VALUE
            )
        )
        assertEquals(
            LedgerTransition.ALREADY_APPLIED,
            ledger.markUserAttestedDelivery(
                operation.requestId, operation.digestHex(), 1, result, Long.MAX_VALUE
            )
        )
        val terminal = ledger.snapshot(operation.requestId)!!
        assertEquals(OperationRootState.USER_ATTESTED_DELIVERY, terminal.rootState)
        assertEquals(SendAttemptState.USER_ATTESTED_DELIVERY, terminal.attemptState)
        val eventCount = ledger.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM callback_events WHERE root_request_id=? AND phase=? AND generation=? AND result_digest=? AND result_bytes=? AND accepted=1 AND created_at=?",
            arrayOf(
                operation.requestId, "USER_ATTESTED_DELIVERY", "1",
                sha256Utf8Hex(result), result.toByteArray(Charsets.UTF_8).size.toString(), "23"
            )
        ).use { cursor -> cursor.moveToFirst(); cursor.getLong(0) }
        assertEquals(1L, eventCount)
        assertEquals(LedgerAdmission.ALREADY_EXISTS, ledger.reserveOperation(operation, 25L))
        assertFalse(ledger.canResumeStagedAttempt(
            operation.requestId, operation.digestHex(), 1, result
        ))
    }

    @Test
    fun userAttestationDeadlineUsesImmutableDispatchT0InsideTransaction() {
        var sampledTime = 1_001L
        lateinit var beforeLedger: OperationLedger
        beforeLedger = newLedger(
            "ledger_attestation_durable_t0_before.db",
            clock = {
                assertTrue(beforeLedger.writableDatabase.inTransaction())
                sampledTime
            }
        )
        val beforeOperation = identity("durable-t0-before")
        val beforeResult = "ODIN_RESULT id=durable-t0-before"
        stageAndBegin(beforeLedger, beforeOperation, beforeResult, 100L)
        assertEquals(
            LedgerTransition.APPLIED,
            beforeLedger.markAwaitingUserConfirmation(
                beforeOperation.requestId, beforeOperation.digestHex(), 1, beforeResult, 103L
            )
        )
        // T0 is 102; a 900ms TTL expires at 1002. The deadline is derived
        // only from SQLite T0 and the transaction-local clock.
        assertEquals(
            LedgerTransition.APPLIED,
            beforeLedger.markUserAttestedDelivery(
                beforeOperation.requestId, beforeOperation.digestHex(), 1,
                beforeResult, 900L
            )
        )
        val attestedEventTime = beforeLedger.readableDatabase.rawQuery(
            "SELECT created_at FROM callback_events WHERE root_request_id=? AND phase=?",
            arrayOf(beforeOperation.requestId, "USER_ATTESTED_DELIVERY")
        ).use { cursor -> cursor.moveToFirst(); cursor.getLong(0) }
        assertEquals(1_001L, attestedEventTime)
        sampledTime = 1_003L
        assertEquals(
            LedgerTransition.ALREADY_APPLIED,
            beforeLedger.markUserAttestedDelivery(
                beforeOperation.requestId, beforeOperation.digestHex(), 1,
                beforeResult, 900L
            )
        )

        var boundaryTime = 1_002L
        lateinit var boundaryLedger: OperationLedger
        boundaryLedger = newLedger(
            "ledger_attestation_durable_t0_boundary.db",
            clock = {
                assertTrue(boundaryLedger.writableDatabase.inTransaction())
                boundaryTime
            }
        )
        val boundaryOperation = identity("durable-t0-boundary")
        val boundaryResult = "ODIN_RESULT id=durable-t0-boundary"
        stageAndBegin(boundaryLedger, boundaryOperation, boundaryResult, 100L)
        assertEquals(
            LedgerTransition.APPLIED,
            boundaryLedger.markAwaitingUserConfirmation(
                boundaryOperation.requestId, boundaryOperation.digestHex(), 1,
                boundaryResult, 103L
            )
        )
        assertEquals(
            LedgerTransition.REJECTED,
            boundaryLedger.markUserAttestedDelivery(
                boundaryOperation.requestId, boundaryOperation.digestHex(), 1,
                boundaryResult, 900L
            )
        )
        val unchanged = boundaryLedger.snapshot(boundaryOperation.requestId)!!
        assertEquals(OperationRootState.ACTIVE, unchanged.rootState)
        assertEquals(SendAttemptState.AWAITING_USER_CONFIRMATION, unchanged.attemptState)
        val eventCount = boundaryLedger.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM callback_events WHERE root_request_id=? AND phase=?",
            arrayOf(boundaryOperation.requestId, "USER_ATTESTED_DELIVERY")
        ).use { cursor -> cursor.moveToFirst(); cursor.getLong(0) }
        assertEquals(0L, eventCount)
        boundaryTime = 1_003L
        assertEquals(
            LedgerTransition.REJECTED,
            boundaryLedger.markUserAttestedDelivery(
                boundaryOperation.requestId, boundaryOperation.digestHex(), 1,
                boundaryResult, 900L
            )
        )
        assertEquals(0L, boundaryLedger.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM callback_events WHERE root_request_id=? AND phase=?",
            arrayOf(boundaryOperation.requestId, "USER_ATTESTED_DELIVERY")
        ).use { cursor -> cursor.moveToFirst(); cursor.getLong(0) })
    }

    @Test
    fun userAttestationRejectsMissingAndFutureDurableDispatchT0() {
        val ledger = newLedger(
            "ledger_attestation_invalid_durable_t0.db",
            clock = { 1_001L }
        )
        val operation = identity("invalid-durable-t0")
        val result = "ODIN_RESULT id=invalid-durable-t0"
        stageAndBegin(ledger, operation, result, 100L)
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.markAwaitingUserConfirmation(
                operation.requestId, operation.digestHex(), 1, result, 103L
            )
        )

        // A non-positive TTL is invalid independently of the durable T0.
        assertEquals(
            LedgerTransition.REJECTED,
            ledger.markUserAttestedDelivery(
                operation.requestId, operation.digestHex(), 1, result, 0L
            )
        )
        assertEquals(
            LedgerTransition.REJECTED,
            ledger.markUserAttestedDelivery(
                operation.requestId, operation.digestHex(), 1, result, -1L
            )
        )

        ledger.writableDatabase.execSQL(
            "UPDATE send_attempts SET dispatch_intent_at=0 WHERE request_id=? AND generation=1",
            arrayOf(operation.requestId)
        )
        assertEquals(
            LedgerTransition.REJECTED,
            ledger.markUserAttestedDelivery(
                operation.requestId, operation.digestHex(), 1, result, 900L
            )
        )

        ledger.writableDatabase.execSQL(
            "UPDATE send_attempts SET dispatch_intent_at=2000 WHERE request_id=? AND generation=1",
            arrayOf(operation.requestId)
        )
        assertEquals(
            LedgerTransition.REJECTED,
            ledger.markUserAttestedDelivery(
                operation.requestId, operation.digestHex(), 1, result, 900L
            )
        )
        val unchanged = ledger.snapshot(operation.requestId)!!
        assertEquals(OperationRootState.ACTIVE, unchanged.rootState)
        assertEquals(SendAttemptState.AWAITING_USER_CONFIRMATION, unchanged.attemptState)
        val eventCount = ledger.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM callback_events WHERE root_request_id=? AND phase=?",
            arrayOf(operation.requestId, "USER_ATTESTED_DELIVERY")
        ).use { cursor -> cursor.moveToFirst(); cursor.getLong(0) }
        assertEquals(0L, eventCount)
    }

    @Test
    fun updaterPostInstallChildAcceptsExplicitlyUserAttestedParent() {
        val ledger = newLedger("ledger_updater_user_attested_parent.db", maxUnresolved = 1)
        val parent = identity("update-user-parent", "UPDATE_SELF")
        val parentResult = "ODIN_RESULT id=update-user-parent tool=UPDATE_SELF"
        stageAndBegin(ledger, parent, parentResult, 100L)
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.markAwaitingUserConfirmation(
                parent.requestId, parent.digestHex(), 1, parentResult, 103L
            )
        )
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.markUserAttestedDelivery(
                parent.requestId, parent.digestHex(), 1, parentResult, Long.MAX_VALUE
            )
        )
        val child = OperationIdentity(
            requestId = "update-user-parent_post",
            origin = OperationOrigin.UPDATER,
            operationType = "UPDATE_REPORT",
            toolName = "UPDATE_SELF_POST",
            semanticReference = "parent:update-user-parent:" + parent.digestHex()
        )
        assertEquals(
            LedgerAdmission.CREATED,
            ledger.reserveUpdaterChildOperation(
                child, parent.requestId, parent.digestHex(), 105L
            )
        )
    }

    @Test
    fun unknownOperationCannotBeRevivedByUserAttestation() {
        val ledger = newLedger("ledger_user_attested_unknown.db")
        val operation = identity("user-attested-unknown")
        val result = "ODIN_RESULT id=user-attested-unknown"
        stageAndBegin(ledger, operation, result, 30L)
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.markUnknown(operation.requestId, 1, result, 33L)
        )
        assertEquals(
            LedgerTransition.REJECTED,
            ledger.markUserAttestedDelivery(
                operation.requestId, operation.digestHex(), 1, result, Long.MAX_VALUE
            )
        )
        assertEquals(
            OperationRootState.QUARANTINED_UNKNOWN,
            ledger.snapshot(operation.requestId)?.rootState
        )
    }

    @Test
    fun awaitingUserConfirmationCanExpireToUnknownWithoutResend() {
        val ledger = newLedger("ledger_user_attested_timeout.db")
        val operation = identity("user-attested-timeout")
        val result = "ODIN_RESULT id=user-attested-timeout"
        stageAndBegin(ledger, operation, result, 40L)
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.markAwaitingUserConfirmation(
                operation.requestId, operation.digestHex(), 1, result, 43L
            )
        )
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.markUnknown(operation.requestId, 1, result, 44L)
        )
        val terminal = ledger.snapshot(operation.requestId)!!
        assertEquals(OperationRootState.QUARANTINED_UNKNOWN, terminal.rootState)
        assertEquals(SendAttemptState.UNKNOWN, terminal.attemptState)
        assertFalse(ledger.canResumeStagedAttempt(
            operation.requestId, operation.digestHex(), 1, result
        ))
    }

    @Test
    fun requestIdentityIsPermanentAndChangedDigestConflicts() {
        val ledger = newLedger("ledger_identity.db")
        val original = identity("identity-1")
        assertEquals(LedgerAdmission.CREATED, ledger.reserveOperation(original, 10L))
        assertEquals(LedgerAdmission.ALREADY_EXISTS, ledger.reserveOperation(original, 11L))
        assertEquals(
            LedgerAdmission.IDENTITY_CONFLICT,
            ledger.reserveOperation(original.copy(toolName = "DEVICE_STATUS"), 12L)
        )
    }

    @Test
    fun dispatchIntentIsOneWayAndUnknownRemainsPermanent() {
        val ledger = newLedger("ledger_dispatch.db")
        val operation = identity("dispatch-1")
        val result = "ODIN_RESULT id=dispatch-1 tool=DEVICE_TIME value=now"
        stageAndBegin(ledger, operation, result)

        assertFalse(ledger.canResumeStagedAttempt(
            operation.requestId, operation.digestHex(), 1, result
        ))
        assertEquals(
            LedgerTransition.REJECTED,
            ledger.beginDispatch(operation.requestId, operation.digestHex(), 1, result, 3_000L)
        )
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.markUnknown(operation.requestId, 1, result, 4_000L)
        )
        assertEquals(
            LedgerTransition.ALREADY_APPLIED,
            ledger.markUnknown(operation.requestId, 1, result, 4_001L)
        )
        assertEquals(
            LedgerAdmission.ALREADY_EXISTS,
            ledger.reserveOperation(operation, 5_000L)
        )
        val snapshot = ledger.snapshot(operation.requestId)
        assertNotNull(snapshot)
        assertEquals(OperationRootState.QUARANTINED_UNKNOWN, snapshot?.rootState)
        assertEquals(SendAttemptState.UNKNOWN, snapshot?.attemptState)
        assertEquals(2_002L, snapshot?.dispatchIntentAt)
    }

    @Test
    fun missingDispatchTimestampRequiresFailClosedRecovery() {
        val dispatchIntent = OperationLedgerSnapshot(
            requestId = "untimed-dispatch",
            identityDigest = "a".repeat(64),
            rootState = OperationRootState.ACTIVE,
            resultDigest = "b".repeat(64),
            resultBytes = 10,
            attemptGeneration = 1,
            attemptState = SendAttemptState.DISPATCH_INTENT
        )
        assertTrue(requiresFailClosedUntimedDispatchRecovery(dispatchIntent, 1000L))
        assertTrue(requiresFailClosedUntimedDispatchRecovery(
            dispatchIntent.copy(attemptState = SendAttemptState.AWAITING_USER_CONFIRMATION), 1000L
        ))
        assertFalse(requiresFailClosedUntimedDispatchRecovery(
            dispatchIntent.copy(dispatchIntentAt = 999L), 1000L
        ))
        assertTrue(requiresFailClosedUntimedDispatchRecovery(
            dispatchIntent.copy(dispatchIntentAt = 1001L), 1000L
        ))
        assertFalse(requiresFailClosedUntimedDispatchRecovery(
            dispatchIntent.copy(rootState = OperationRootState.QUARANTINED_UNKNOWN), 1000L
        ))
    }

    @Test
    fun versionOneSqliteLedgerUpgradesNonDestructivelyToVersionFour() {
        val name = "ledger_v1_to_v4_migration.db"
        context.deleteDatabase(name)
        val file = context.getDatabasePath(name)
        file.parentFile?.mkdirs()
        val oldDb = SQLiteDatabase.openOrCreateDatabase(file, null)
        oldDb.execSQL(
            """
            CREATE TABLE operations (
                request_id TEXT PRIMARY KEY NOT NULL,
                identity_digest TEXT NOT NULL,
                identity_schema INTEGER NOT NULL,
                origin TEXT NOT NULL,
                operation_type TEXT NOT NULL,
                tool_name TEXT NOT NULL,
                target_id TEXT,
                semantic_reference TEXT,
                state TEXT NOT NULL,
                result_digest TEXT,
                result_bytes INTEGER NOT NULL DEFAULT 0,
                identity_bytes INTEGER NOT NULL,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        oldDb.execSQL(
            """
            CREATE TABLE send_attempts (
                request_id TEXT NOT NULL,
                generation INTEGER NOT NULL,
                state TEXT NOT NULL,
                result_digest TEXT NOT NULL,
                result_bytes INTEGER NOT NULL,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY(request_id, generation),
                FOREIGN KEY(request_id) REFERENCES operations(request_id) ON DELETE RESTRICT
            )
            """.trimIndent()
        )
        oldDb.execSQL(
            """
            CREATE TABLE callback_events (
                root_request_id TEXT NOT NULL,
                phase TEXT NOT NULL,
                generation INTEGER NOT NULL,
                result_digest TEXT NOT NULL,
                result_bytes INTEGER NOT NULL,
                accepted INTEGER NOT NULL,
                created_at INTEGER NOT NULL,
                PRIMARY KEY(root_request_id, phase, generation),
                FOREIGN KEY(root_request_id) REFERENCES operations(request_id) ON DELETE RESTRICT
            )
            """.trimIndent()
        )
        oldDb.execSQL("CREATE TABLE ledger_meta (meta_key TEXT PRIMARY KEY NOT NULL, meta_value TEXT NOT NULL)")
        oldDb.execSQL("CREATE INDEX operations_state_idx ON operations(state)")
        oldDb.execSQL("CREATE INDEX attempts_state_idx ON send_attempts(request_id, state)")
        oldDb.insertOrThrow("ledger_meta", null, ContentValues().apply {
            put("meta_key", "legacy_migration_status")
            put("meta_value", "COMPLETE")
        })
        val identityDigest = "a".repeat(64)
        val resultDigest = "b".repeat(64)
        oldDb.insertOrThrow("operations", null, ContentValues().apply {
            put("request_id", "migration-root")
            put("identity_digest", identityDigest)
            put("identity_schema", 1)
            put("origin", "marker")
            put("operation_type", "MARKER_ACTION")
            put("tool_name", "DEVICE_TIME")
            putNull("target_id")
            putNull("semantic_reference")
            put("state", OperationRootState.QUARANTINED_UNKNOWN.name)
            put("result_digest", resultDigest)
            put("result_bytes", 10)
            put("identity_bytes", 128)
            put("created_at", 100L)
            put("updated_at", 101L)
        })
        oldDb.insertOrThrow("send_attempts", null, ContentValues().apply {
            put("request_id", "migration-root")
            put("generation", 1)
            put("state", SendAttemptState.UNKNOWN.name)
            put("result_digest", resultDigest)
            put("result_bytes", 10)
            put("created_at", 100L)
            put("updated_at", 101L)
        })
        oldDb.insertOrThrow("operations", null, ContentValues().apply {
            put("request_id", "migration-dispatch-root")
            put("identity_digest", identityDigest)
            put("identity_schema", 1)
            put("origin", "marker")
            put("operation_type", "MARKER_ACTION")
            put("tool_name", "DEVICE_TIME")
            putNull("target_id")
            putNull("semantic_reference")
            put("state", OperationRootState.ACTIVE.name)
            put("result_digest", resultDigest)
            put("result_bytes", 10)
            put("identity_bytes", 128)
            put("created_at", 200L)
            put("updated_at", 201L)
        })
        oldDb.insertOrThrow("send_attempts", null, ContentValues().apply {
            put("request_id", "migration-dispatch-root")
            put("generation", 1)
            put("state", SendAttemptState.DISPATCH_INTENT.name)
            put("result_digest", resultDigest)
            put("result_bytes", 10)
            put("created_at", 200L)
            put("updated_at", 201L)
        })
        oldDb.insertOrThrow("operations", null, ContentValues().apply {
            put("request_id", "migration-awaiting-root")
            put("identity_digest", identityDigest)
            put("identity_schema", 1)
            put("origin", "marker")
            put("operation_type", "MARKER_ACTION")
            put("tool_name", "DEVICE_TIME")
            putNull("target_id")
            putNull("semantic_reference")
            put("state", OperationRootState.ACTIVE.name)
            put("result_digest", resultDigest)
            put("result_bytes", 10)
            put("identity_bytes", 128)
            put("created_at", 300L)
            put("updated_at", 301L)
        })
        oldDb.insertOrThrow("send_attempts", null, ContentValues().apply {
            put("request_id", "migration-awaiting-root")
            put("generation", 1)
            put("state", SendAttemptState.AWAITING_USER_CONFIRMATION.name)
            put("result_digest", resultDigest)
            put("result_bytes", 10)
            put("created_at", 300L)
            put("updated_at", 301L)
        })
        oldDb.version = 1
        oldDb.close()

        val upgraded = OperationLedger(context, name)
        val db = upgraded.writableDatabase
        assertEquals(4, db.version)
        val schemaVersion = db.query(
            "ledger_meta", arrayOf("meta_value"), "meta_key=?",
            arrayOf("operation_state_schema_version"), null, null, null
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        assertEquals("4", schemaVersion)
        assertEquals(
            OperationRootState.QUARANTINED_UNKNOWN,
            upgraded.snapshot("migration-root")?.rootState
        )
        assertEquals(
            SendAttemptState.UNKNOWN,
            upgraded.snapshot("migration-root")?.attemptState
        )
        assertEquals(identityDigest, upgraded.snapshot("migration-root")?.identityDigest)
        val migratedDispatch = upgraded.snapshot("migration-dispatch-root")
        assertEquals(SendAttemptState.DISPATCH_INTENT, migratedDispatch?.attemptState)
        assertEquals(201L, migratedDispatch?.dispatchIntentAt)
        val migratedAwaiting = upgraded.snapshot("migration-awaiting-root")
        assertEquals(SendAttemptState.AWAITING_USER_CONFIRMATION, migratedAwaiting?.attemptState)
        assertEquals(null, migratedAwaiting?.dispatchIntentAt)
        assertTrue(requiresFailClosedUntimedDispatchRecovery(migratedAwaiting!!, 1_000L))
        upgraded.close()
    }

    @Test
    fun explicitUnknownAcknowledgementReleasesOnlyUnresolvedCapacityNotReplayIdentity() {
        val name = "ledger_unknown_acknowledgement.db"
        context.deleteDatabase(name)
        val ledger = OperationLedger(context, name, maxUnresolvedRoots = 1)
        databaseNames += name
        assertTrue(ledger.bootstrapLegacyState("", "", null, 1L))
        val first = identity("unknown-ack-1")
        val firstResult = "ODIN_RESULT id=unknown-ack-1"
        assertEquals(LedgerAdmission.CREATED, ledger.reserveOperation(first, 2L))
        assertEquals(LedgerTransition.APPLIED, ledger.stageInitialAttempt(first, firstResult, 3L))
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.beginDispatch(first.requestId, first.digestHex(), 1, firstResult, 4L)
        )
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.markUnknown(first.requestId, 1, firstResult, 5L)
        )
        assertEquals(
            LedgerAdmission.CAPACITY_EXHAUSTED,
            ledger.reserveOperation(identity("blocked-by-unknown"), 6L)
        )
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.acknowledgeUnknown(first.requestId, first.digestHex(), 7L)
        )
        assertEquals(
            OperationRootState.UNKNOWN_ACKNOWLEDGED,
            ledger.snapshot(first.requestId)?.rootState
        )
        assertEquals(
            LedgerAdmission.CREATED,
            ledger.reserveOperation(identity("admitted-after-ack"), 8L)
        )
        assertEquals(
            LedgerAdmission.ALREADY_EXISTS,
            ledger.reserveOperation(first, 9L)
        )
        assertFalse(ledger.canResumeStagedAttempt(
            first.requestId, first.digestHex(), 1, firstResult
        ))
        assertEquals(
            LedgerTransition.ALREADY_APPLIED,
            ledger.acknowledgeUnknown(first.requestId, first.digestHex(), 10L)
        )
        ledger.close()
    }

    @Test
    fun postUpdateChildRequiresVerifiedUpdateSelfParentAndGetsIndependentRoot() {
        val ledger = newLedger("ledger_update_child.db")
        val parent = OperationIdentity(
            requestId = "update-parent",
            origin = OperationOrigin.MARKER,
            operationType = "MARKER_ACTION",
            toolName = "UPDATE_SELF"
        )
        val parentResult = "ODIN_RESULT id=update-parent tool=UPDATE_SELF"
        assertEquals(LedgerAdmission.CREATED, ledger.reserveOperation(parent, 10L))
        assertEquals(LedgerTransition.APPLIED, ledger.stageInitialAttempt(parent, parentResult, 11L))
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.beginDispatch(parent.requestId, parent.digestHex(), 1, parentResult, 12L)
        )
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.markVerified(parent.requestId, 1, parentResult, 13L)
        )
        val child = OperationIdentity(
            requestId = "update-parent_post",
            origin = OperationOrigin.UPDATER,
            operationType = "UPDATE_REPORT",
            toolName = "UPDATE_SELF_POST",
            semanticReference = "parent:" + parent.requestId + ":" + parent.digestHex()
        )
        assertEquals(
            LedgerAdmission.CREATED,
            ledger.reserveUpdaterChildOperation(
                child, parent.requestId, parent.digestHex(), 14L
            )
        )
        assertEquals(OperationRootState.RESERVED, ledger.snapshot(child.requestId)?.rootState)
        assertEquals(
            LedgerAdmission.ALREADY_EXISTS,
            ledger.reserveUpdaterChildOperation(
                child, parent.requestId, parent.digestHex(), 15L
            )
        )
    }

    @Test
    fun postUpdateChildIsRejectedWhenParentIsUnknownOrDigestDoesNotMatch() {
        val ledger = newLedger("ledger_update_child_parent_unknown.db")
        val parent = OperationIdentity(
            requestId = "update-parent-unknown",
            origin = OperationOrigin.MARKER,
            operationType = "MARKER_ACTION",
            toolName = "UPDATE_SELF"
        )
        val parentResult = "ODIN_RESULT id=update-parent-unknown tool=UPDATE_SELF"
        assertEquals(LedgerAdmission.CREATED, ledger.reserveOperation(parent, 10L))
        assertEquals(LedgerTransition.APPLIED, ledger.stageInitialAttempt(parent, parentResult, 11L))
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.beginDispatch(parent.requestId, parent.digestHex(), 1, parentResult, 12L)
        )
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.markUnknown(parent.requestId, 1, parentResult, 13L)
        )
        val child = OperationIdentity(
            requestId = "update-parent-unknown_post",
            origin = OperationOrigin.UPDATER,
            operationType = "UPDATE_REPORT",
            toolName = "UPDATE_SELF_POST",
            semanticReference = "parent:" + parent.requestId + ":" + parent.digestHex()
        )
        assertEquals(
            LedgerAdmission.PARENT_NOT_VERIFIED,
            ledger.reserveUpdaterChildOperation(
                child, parent.requestId, parent.digestHex(), 14L
            )
        )
        assertEquals(
            LedgerAdmission.IDENTITY_CONFLICT,
            ledger.reserveUpdaterChildOperation(
                child, parent.requestId, "0".repeat(64), 15L
            )
        )
    }

    @Test
    fun contextContinuationCreatesNewAttemptGenerationWithoutChangingRootIdentity() {
        val ledger = newLedger("ledger_context_generation.db")
        val operation = identity("context-transfer-1")
        val original = "ODIN_RESULT id=context-transfer-1"
        val continuation = "resume-odin snapshot plus exact pending result"
        assertEquals(LedgerAdmission.CREATED, ledger.reserveOperation(operation, 10L))
        assertEquals(LedgerTransition.APPLIED, ledger.stageInitialAttempt(operation, original, 11L))
        val before = ledger.snapshot(operation.requestId)!!

        val restaged = ledger.stageContinuationAttempt(
            operation.requestId, operation.digestHex(), 1, continuation, 12L
        )
        assertEquals(LedgerTransition.APPLIED, restaged.first)
        assertEquals(2, restaged.second)
        val after = ledger.snapshot(operation.requestId)!!
        assertEquals(before.identityDigest, after.identityDigest)
        assertEquals(2, after.attemptGeneration)
        assertEquals(SendAttemptState.STAGED_NOT_DISPATCHED, after.attemptState)
        assertFalse(ledger.canResumeStagedAttempt(
            operation.requestId, operation.digestHex(), 1, original
        ))
        assertTrue(ledger.canResumeStagedAttempt(
            operation.requestId, operation.digestHex(), 2, continuation
        ))
        assertEquals(
            LedgerTransition.REJECTED,
            ledger.beginDispatch(operation.requestId, operation.digestHex(), 1, original, 13L)
        )
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.beginDispatch(operation.requestId, operation.digestHex(), 2, continuation, 14L)
        )
    }

    @Test
    fun contextContinuationCannotRestageAfterDispatchIntent() {
        val ledger = newLedger("ledger_context_after_intent.db")
        val operation = identity("context-transfer-after-intent")
        val original = "ODIN_RESULT id=context-transfer-after-intent"
        stageAndBegin(ledger, operation, original)
        val result = ledger.stageContinuationAttempt(
            operation.requestId, operation.digestHex(), 1, "changed continuation", 4_000L
        )
        assertEquals(LedgerTransition.REJECTED, result.first)
        assertEquals(null, result.second)
        assertEquals(SendAttemptState.DISPATCH_INTENT, ledger.snapshot(operation.requestId)?.attemptState)
    }

    @Test
    fun exactResultDigestIsRequiredAtStageAndDispatchBoundaries() {
        val ledger = newLedger("ledger_digest.db")
        val operation = identity("digest-1")
        val result = "ODIN_RESULT id=digest-1 tool=DEVICE_TIME value=one"
        assertEquals(LedgerAdmission.CREATED, ledger.reserveOperation(operation, 10L))
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.stageInitialAttempt(operation, result, 11L)
        )
        assertEquals(
            LedgerTransition.REJECTED,
            ledger.beginDispatch(operation.requestId, operation.digestHex(), 1, "$result changed", 12L)
        )
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.beginDispatch(operation.requestId, operation.digestHex(), 1, result, 13L)
        )
    }

    @Test
    fun verifiedTerminalReleasesOnlyUnresolvedCapacity() {
        val ledger = newLedger(
            "ledger_capacity_verified.db",
            maxRoots = 2,
            maxUnresolved = 1
        )
        val first = identity("capacity-1")
        val second = identity("capacity-2")
        val third = identity("capacity-3")
        val firstResult = "ODIN_RESULT id=capacity-1"
        val secondResult = "ODIN_RESULT id=capacity-2"

        stageAndBegin(ledger, first, firstResult)
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.markVerified(first.requestId, 1, firstResult, 3_000L)
        )
        assertEquals(
            LedgerTransition.ALREADY_APPLIED,
            ledger.markVerified(first.requestId, 1, firstResult, 3_001L)
        )
        stageAndBegin(ledger, second, secondResult, 4_000L)
        assertEquals(
            LedgerAdmission.CAPACITY_EXHAUSTED,
            ledger.reserveOperation(third, 5_000L)
        )
        assertEquals(
            OperationRootState.VERIFIED_TERMINAL,
            ledger.snapshot(first.requestId)?.rootState
        )
    }

    @Test
    fun unknownRootsConsumeUnresolvedCapacity() {
        val ledger = newLedger(
            "ledger_capacity_unknown.db",
            maxRoots = 10,
            maxUnresolved = 1
        )
        val first = identity("unknown-capacity-1")
        val second = identity("unknown-capacity-2")
        val result = "ODIN_RESULT id=unknown-capacity-1"
        stageAndBegin(ledger, first, result)
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.markUnknown(first.requestId, 1, result, 3_000L)
        )
        assertEquals(
            LedgerAdmission.CAPACITY_EXHAUSTED,
            ledger.reserveOperation(second, 4_000L)
        )
    }

    @Test
    fun oldestQuarantineTombstoneSurvivesMoreThanTwentyLaterQuarantines() {
        val ledger = newLedger("ledger_over_twenty.db", maxUnresolved = 32)
        val first = identity("quarantine-1")
        repeat(21) { index ->
            val operation = identity("quarantine-${index + 1}")
            val result = "ODIN_RESULT id=${operation.requestId}"
            stageAndBegin(ledger, operation, result, 10_000L + index * 10L)
            assertEquals(
                LedgerTransition.APPLIED,
                ledger.markUnknown(operation.requestId, 1, result, 10_003L + index * 10L)
            )
        }
        assertEquals(LedgerAdmission.ALREADY_EXISTS, ledger.reserveOperation(first, 99_000L))
        assertEquals(
            OperationRootState.QUARANTINED_UNKNOWN,
            ledger.snapshot(first.requestId)?.rootState
        )
    }

    @Test
    fun ledgerSurvivesCloseAndReopen() {
        val name = "ledger_restart.db"
        val operation = identity("restart-1")
        val result = "ODIN_RESULT id=restart-1"
        val first = newLedger(name)
        stageAndBegin(first, operation, result)
        first.close()

        val reopened = OperationLedger(context, name)
        databaseNames += name
        assertTrue(reopened.bootstrapLegacyState("", "", null, 9_000L))
        assertEquals(
            OperationRootState.ACTIVE,
            reopened.snapshot(operation.requestId)?.rootState
        )
        assertEquals(
            SendAttemptState.DISPATCH_INTENT,
            reopened.snapshot(operation.requestId)?.attemptState
        )
        assertFalse(reopened.canResumeStagedAttempt(
            operation.requestId, operation.digestHex(), 1, result
        ))
        reopened.close()
    }

    @Test
    fun legacyQuarantineAndProcessedIdsBecomeUnverifiedPermanentTombstones() {
        val ledger = newLedgerWithoutBootstrap("ledger_legacy.db")
        val history = "100|old-unknown|DEVICE_TIME|SEND_ATTEMPTED|0|90|UNKNOWN_NOT_REPLAYED"
        assertTrue(ledger.bootstrapLegacyState(history, "old-done-1,old-done-2", null, 200L))
        assertEquals(
            LedgerAdmission.LEGACY_BLOCKED,
            ledger.reserveOperation(identity("old-unknown"), 201L)
        )
        assertEquals(
            LedgerAdmission.LEGACY_BLOCKED,
            ledger.reserveOperation(identity("old-done-1"), 202L)
        )
        assertEquals(
            OperationRootState.QUARANTINED_UNKNOWN,
            ledger.snapshot("old-unknown")?.rootState
        )
        assertEquals(
            OperationRootState.REJECTED_TERMINAL,
            ledger.snapshot("old-done-1")?.rootState
        )
    }

    @Test
    fun activeUpdaterAndPendingIdsAreNotMisclassifiedAsProcessed() {
        val ledger = newLedgerWithoutBootstrap("ledger_legacy_protected_ids.db")
        assertTrue(ledger.bootstrapLegacyState(
            "",
            "updater-active,already-done,pending-active",
            LegacyPendingOperation(
                "pending-active",
                "DEVICE_TIME",
                "SEND_ATTEMPTED",
                "ODIN_RESULT id=pending-active"
            ),
            100L,
            protectedProcessedIds = setOf("updater-active", "pending-active")
        ))
        assertEquals(
            LedgerAdmission.CREATED,
            ledger.reserveOperation(identity("updater-active", "UPDATE_SELF"), 101L)
        )
        assertEquals(
            LedgerAdmission.LEGACY_BLOCKED,
            ledger.reserveOperation(identity("already-done"), 102L)
        )
        assertEquals(
            SendAttemptState.DISPATCH_INTENT,
            ledger.snapshot("pending-active")?.attemptState
        )
    }

    @Test
    fun malformedLegacyHistoryBlocksAllNewAdmissions() {
        val ledger = newLedgerWithoutBootstrap("ledger_malformed_legacy.db")
        assertFalse(ledger.bootstrapLegacyState("malformed-without-fields", "", null, 100L))
        assertEquals(
            LedgerAdmission.MIGRATION_BLOCKED,
            ledger.reserveOperation(identity("new-action"), 101L)
        )
    }

    @Test
    fun duplicateLegacyQuarantineIdsPersistentlyBlockMigration() {
        val name = "ledger_duplicate_quarantine.db"
        val ledger = newLedgerWithoutBootstrap(name)
        val line = "100|duplicate-id|DEVICE_TIME|SEND_ATTEMPTED|0|90|UNKNOWN_NOT_REPLAYED"
        assertFalse(ledger.bootstrapLegacyState("$line\n$line", "", null, 200L))
        ledger.close()

        val reopened = OperationLedger(context, name)
        databaseNames += name
        assertFalse(reopened.bootstrapLegacyState("", "", null, 201L))
        assertEquals(
            LedgerAdmission.MIGRATION_BLOCKED,
            reopened.reserveOperation(identity("new-after-duplicate"), 202L)
        )
        reopened.close()
    }

    @Test
    fun duplicateLegacyProcessedIdsPersistentlyBlockMigration() {
        val name = "ledger_duplicate_processed.db"
        val ledger = newLedgerWithoutBootstrap(name)
        assertFalse(ledger.bootstrapLegacyState("", "done-id,done-id", null, 200L))
        ledger.close()

        val reopened = OperationLedger(context, name)
        databaseNames += name
        assertFalse(reopened.bootstrapLegacyState("", "", null, 201L))
        assertEquals(
            LedgerAdmission.MIGRATION_BLOCKED,
            reopened.reserveOperation(identity("new-after-duplicate"), 202L)
        )
        reopened.close()
    }

    @Test
    fun crossListAndActivePendingIdentityCollisionsBlockMigration() {
        val crossList = newLedgerWithoutBootstrap("ledger_cross_list_collision.db")
        val line = "100|same-id|DEVICE_TIME|SEND_ATTEMPTED|0|90|UNKNOWN_NOT_REPLAYED"
        assertFalse(crossList.bootstrapLegacyState(line, "same-id", null, 200L))
        assertEquals(
            LedgerAdmission.MIGRATION_BLOCKED,
            crossList.reserveOperation(identity("another-id"), 201L)
        )

        val activeCollision = newLedgerWithoutBootstrap("ledger_active_collision.db")
        assertFalse(activeCollision.bootstrapLegacyState(
            line,
            "",
            LegacyPendingOperation("same-id", "DEVICE_TIME", "SEND_ATTEMPTED", "ODIN_RESULT id=same-id"),
            300L
        ))
        assertEquals(
            LedgerAdmission.MIGRATION_BLOCKED,
            activeCollision.reserveOperation(identity("another-id"), 301L)
        )
    }

    @Test
    fun legacyStagedDraftCanOnlyResumeSameAttemptGeneration() {
        val ledger = newLedgerWithoutBootstrap("ledger_legacy_pending.db")
        val result = "ODIN_RESULT id=legacy-active tool=DEVICE_TIME"
        assertTrue(ledger.bootstrapLegacyState(
            "",
            "",
            LegacyPendingOperation("legacy-active", "DEVICE_TIME", "SETTING_DRAFT", result),
            100L
        ))
        val snapshot = ledger.snapshot("legacy-active")!!
        assertEquals(SendAttemptState.AUTHORIZED_NOT_STAGED, snapshot.attemptState)
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.stageLegacyAttempt("legacy-active", result, 101L)
        )
        val staged = ledger.snapshot("legacy-active")!!
        assertEquals(SendAttemptState.STAGED_NOT_DISPATCHED, staged.attemptState)
        assertTrue(ledger.canResumeStagedAttempt(
            "legacy-active", staged.identityDigest, 1, result
        ))
    }

    @Test
    fun legacyWaitingNewChatCanCreateContinuationGenerationWithoutRootRewind() {
        val ledger = newLedgerWithoutBootstrap("ledger_legacy_context_generation.db")
        val original = "ODIN_RESULT id=legacy-context tool=DEVICE_TIME"
        val continuation = "resume-odin snapshot plus pending result"
        assertTrue(ledger.bootstrapLegacyState(
            "",
            "",
            LegacyPendingOperation(
                "legacy-context",
                "DEVICE_TIME",
                "WAITING_NEW_CHAT",
                original
            ),
            100L
        ))
        val before = ledger.snapshot("legacy-context")!!
        assertEquals(OperationRootState.RESERVED, before.rootState)
        assertEquals(SendAttemptState.AUTHORIZED_NOT_STAGED, before.attemptState)
        val result = ledger.stageContinuationAttempt(
            "legacy-context", before.identityDigest, 1, continuation, 101L
        )
        assertEquals(LedgerTransition.APPLIED, result.first)
        assertEquals(2, result.second)
        val after = ledger.snapshot("legacy-context")!!
        assertEquals(before.identityDigest, after.identityDigest)
        assertEquals(OperationRootState.ACTIVE, after.rootState)
        assertEquals(SendAttemptState.STAGED_NOT_DISPATCHED, after.attemptState)
        assertTrue(ledger.canResumeStagedAttempt(
            "legacy-context", after.identityDigest, 2, continuation
        ))
    }

    @Test
    fun legacySendAttemptedIsNeverResumable() {
        val ledger = newLedgerWithoutBootstrap("ledger_legacy_dispatch.db")
        val result = "ODIN_RESULT id=legacy-sent tool=DEVICE_TIME"
        assertTrue(ledger.bootstrapLegacyState(
            "",
            "",
            LegacyPendingOperation("legacy-sent", "DEVICE_TIME", "SEND_ATTEMPTED", result),
            100L
        ))
        val snapshot = ledger.snapshot("legacy-sent")!!
        assertEquals(SendAttemptState.DISPATCH_INTENT, snapshot.attemptState)
        assertFalse(ledger.canResumeStagedAttempt(
            "legacy-sent", snapshot.identityDigest, 1, result
        ))
    }

    @Test
    fun updaterPostInstallChildHasIndependentPermanentLifecycle() {
        val ledger = newLedger("ledger_updater_child.db")
        val parent = identity("update-child", "UPDATE_SELF")
        val parentResult = "ODIN_RESULT id=update-child tool=UPDATE_SELF"
        assertEquals(LedgerAdmission.CREATED, ledger.reserveOperation(parent, 1L))
        assertEquals(LedgerTransition.APPLIED, ledger.stageInitialAttempt(parent, parentResult, 2L))
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.beginDispatch(parent.requestId, parent.digestHex(), 1, parentResult, 3L)
        )
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.markVerified(parent.requestId, 1, parentResult, 4L)
        )
        val child = OperationIdentity(
            requestId = "update-child_post",
            origin = OperationOrigin.UPDATER,
            operationType = "UPDATE_REPORT",
            toolName = "UPDATE_SELF_POST",
            semanticReference = "parent:update-child:" + parent.digestHex()
        )
        val result = "ODIN_RESULT id=update-child_post tool=UPDATE_SELF_POST"
        val wrongIdChild = child.copy(requestId = "unrelated-post")
        assertEquals(
            LedgerAdmission.IDENTITY_CONFLICT,
            ledger.reserveUpdaterChildOperation(
                wrongIdChild, parent.requestId, parent.digestHex(), 8L
            )
        )
        val wrongParentDigest = "0".repeat(64)
        val wrongChild = child.copy(
            semanticReference = "parent:update-child:$wrongParentDigest"
        )
        assertEquals(
            LedgerAdmission.PARENT_NOT_VERIFIED,
            ledger.reserveUpdaterChildOperation(
                wrongChild, parent.requestId, wrongParentDigest, 9L
            )
        )
        assertEquals(
            LedgerAdmission.CREATED,
            ledger.reserveUpdaterChildOperation(
                child, parent.requestId, parent.digestHex(), 10L
            )
        )
        assertEquals(LedgerTransition.APPLIED, ledger.stageInitialAttempt(child, result, 11L))
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.beginDispatch(child.requestId, child.digestHex(), 1, result, 12L)
        )
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.markVerified(child.requestId, 1, result, 13L)
        )
        assertEquals(
            OperationRootState.VERIFIED_TERMINAL,
            ledger.snapshot(child.requestId)?.rootState
        )
    }

    @Test
    fun updaterChildInsertFailureRollsBackTheParentValidationTransaction() {
        val ledger = newLedger("ledger_updater_child_insert_failure.db")
        val parent = identity("update-child-insert-failure", "UPDATE_SELF")
        val parentResult = "ODIN_RESULT id=update-child-insert-failure tool=UPDATE_SELF"
        stageAndBegin(ledger, parent, parentResult, 10L)
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.markAwaitingUserConfirmation(
                parent.requestId, parent.digestHex(), 1, parentResult, 13L
            )
        )
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.markUserAttestedDelivery(
                parent.requestId, parent.digestHex(), 1, parentResult, Long.MAX_VALUE
            )
        )
        val child = OperationIdentity(
            requestId = "update-child-insert-failure_post",
            origin = OperationOrigin.UPDATER,
            operationType = "UPDATE_REPORT",
            toolName = "UPDATE_SELF_POST",
            semanticReference = "parent:" + parent.requestId + ":" + parent.digestHex()
        )
        ledger.writableDatabase.execSQL(
            "CREATE TRIGGER reject_test_child BEFORE INSERT ON operations " +
                "WHEN NEW.request_id='update-child-insert-failure_post' " +
                "BEGIN SELECT RAISE(ABORT, 'injected child insert failure'); END"
        )

        assertEquals(
            LedgerAdmission.STORAGE_ERROR,
            ledger.reserveUpdaterChildOperation(
                child, parent.requestId, parent.digestHex(), 15L
            )
        )
        assertEquals(null, ledger.snapshot(child.requestId))
        assertEquals(
            OperationRootState.USER_ATTESTED_DELIVERY,
            ledger.snapshot(parent.requestId)?.rootState
        )
    }

    @Test
    fun updaterPostInstallChildIsRejectedUntilParentIsVerified() {
        val ledger = newLedger("ledger_updater_child_parent_gate.db")
        val parent = identity("update-parent-not-ready", "UPDATE_SELF")
        val child = OperationIdentity(
            requestId = "update-parent-not-ready_post",
            origin = OperationOrigin.UPDATER,
            operationType = "UPDATE_REPORT",
            toolName = "UPDATE_SELF_POST",
            semanticReference = "parent:update-parent-not-ready:" + parent.digestHex()
        )
        assertEquals(LedgerAdmission.CREATED, ledger.reserveOperation(parent, 10L))
        assertEquals(
            LedgerAdmission.PARENT_NOT_VERIFIED,
            ledger.reserveUpdaterChildOperation(
                child, parent.requestId, parent.digestHex(), 11L
            )
        )
    }

    @Test
    fun updaterCallbackEventsAreIdempotentAndRejectConflictsOrStaleGenerations() {
        val ledger = newLedger("ledger_callbacks.db")
        val operation = identity("updater-root", "UPDATE_SELF")
        assertEquals(LedgerAdmission.CREATED, ledger.reserveOperation(operation, 10L))
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.recordCallbackEvent(operation.requestId, "INITIAL_REPORT", 1, "report-1", 11L)
        )
        assertEquals(
            LedgerTransition.ALREADY_APPLIED,
            ledger.recordCallbackEvent(operation.requestId, "INITIAL_REPORT", 1, "report-1", 12L)
        )
        assertEquals(
            LedgerTransition.IDENTITY_CONFLICT,
            ledger.recordCallbackEvent(operation.requestId, "INITIAL_REPORT", 1, "changed-report", 13L)
        )
        assertEquals(
            LedgerTransition.REJECTED,
            ledger.recordCallbackEvent(operation.requestId, "INITIAL_REPORT", 0, "report-0", 14L)
        )
    }

    @Test
    fun dispatchTransactionFailureRollsBackAndRemainsPreDispatchAfterReopen() {
        val name = "ledger_dispatch_rollback.db"
        val operation = identity("dispatch-rollback-1")
        val result = "ODIN_RESULT id=dispatch-rollback-1"
        val ledger = newLedger(name)
        assertEquals(LedgerAdmission.CREATED, ledger.reserveOperation(operation, 10L))
        assertEquals(LedgerTransition.APPLIED, ledger.stageInitialAttempt(operation, result, 11L))
        ledger.writableDatabase.execSQL(
            """
            CREATE TRIGGER fail_dispatch_intent
            BEFORE UPDATE ON send_attempts
            WHEN NEW.state = 'DISPATCH_INTENT'
            BEGIN
                SELECT RAISE(ABORT, 'injected dispatch transaction failure');
            END
            """.trimIndent()
        )
        assertEquals(
            LedgerTransition.STORAGE_ERROR,
            ledger.beginDispatch(operation.requestId, operation.digestHex(), 1, result, 12L)
        )
        ledger.writableDatabase.execSQL("DROP TRIGGER fail_dispatch_intent")
        ledger.close()

        val reopened = OperationLedger(context, name)
        databaseNames += name
        assertTrue(reopened.bootstrapLegacyState("", "", null, 20L))
        assertTrue(reopened.canResumeStagedAttempt(
            operation.requestId, operation.digestHex(), 1, result
        ))
        assertEquals(
            LedgerTransition.APPLIED,
            reopened.beginDispatch(operation.requestId, operation.digestHex(), 1, result, 21L)
        )
        reopened.close()
    }

    @Test
    fun legacyImportFailureRollsBackAllRowsAndCanRetryAfterRepair() {
        val name = "ledger_legacy_import_rollback.db"
        val ledger = newLedgerWithoutBootstrap(name)
        ledger.writableDatabase.execSQL(
            """
            CREATE TRIGGER fail_legacy_import
            BEFORE INSERT ON operations
            WHEN NEW.request_id = 'legacy-import-2'
            BEGIN
                SELECT RAISE(ABORT, 'injected legacy import failure');
            END
            """.trimIndent()
        )
        val history = listOf(
            "100|legacy-import-1|DEVICE_TIME|SEND_ATTEMPTED|0|90|UNKNOWN_NOT_REPLAYED",
            "101|legacy-import-2|DEVICE_STATUS|SEND_ATTEMPTED|0|91|UNKNOWN_NOT_REPLAYED"
        ).joinToString("\\n")
        assertFalse(ledger.bootstrapLegacyState(history, "", null, 200L))
        assertEquals(null, ledger.snapshot("legacy-import-1"))
        ledger.writableDatabase.execSQL("DROP TRIGGER fail_legacy_import")
        assertTrue(ledger.bootstrapLegacyState(history, "", null, 201L))
        assertEquals(
            OperationRootState.QUARANTINED_UNKNOWN,
            ledger.snapshot("legacy-import-1")?.rootState
        )
        assertEquals(
            OperationRootState.QUARANTINED_UNKNOWN,
            ledger.snapshot("legacy-import-2")?.rootState
        )
        ledger.close()
    }

    @Test
    fun continuationGenerationSurvivesCloseAndReopen() {
        val name = "ledger_context_generation_restart.db"
        val operation = identity("context-generation-restart")
        val original = "ODIN_RESULT id=context-generation-restart"
        val continuation = "resume-odin snapshot plus result"
        val ledger = newLedger(name)
        assertEquals(LedgerAdmission.CREATED, ledger.reserveOperation(operation, 10L))
        assertEquals(LedgerTransition.APPLIED, ledger.stageInitialAttempt(operation, original, 11L))
        assertEquals(
            LedgerTransition.APPLIED to 2,
            ledger.stageContinuationAttempt(operation.requestId, operation.digestHex(), 1, continuation, 12L)
        )
        ledger.close()

        val reopened = OperationLedger(context, name)
        databaseNames += name
        assertTrue(reopened.bootstrapLegacyState("", "", null, 20L))
        assertEquals(2, reopened.snapshot(operation.requestId)?.attemptGeneration)
        assertTrue(reopened.canResumeStagedAttempt(
            operation.requestId, operation.digestHex(), 2, continuation
        ))
        assertEquals(
            LedgerTransition.ALREADY_APPLIED to 2,
            reopened.stageContinuationAttempt(operation.requestId, operation.digestHex(), 2, continuation, 21L)
        )
        reopened.close()
    }

    @Test
    fun reservedRootCanBeStagedAfterRestartWhenPreferenceCommitWonRace() {
        val name = "ledger_reserved_restart_stage.db"
        val operation = identity("reserved-restart-1")
        val result = "ODIN_RESULT id=reserved-restart-1"
        val first = newLedger(name)
        assertEquals(LedgerAdmission.CREATED, first.reserveOperation(operation, 10L))
        first.close()

        val reopened = OperationLedger(context, name)
        databaseNames += name
        assertTrue(reopened.bootstrapLegacyState("", "", null, 20L))
        assertEquals(OperationRootState.RESERVED, reopened.snapshot(operation.requestId)?.rootState)
        assertEquals(
            LedgerTransition.APPLIED,
            reopened.stageInitialAttempt(operation, result, 21L)
        )
        assertTrue(reopened.canResumeStagedAttempt(
            operation.requestId, operation.digestHex(), 1, result
        ))
        reopened.close()
    }

    @Test
    fun legacyWaitingNewChatCanBindFinalContinuationEnvelopeBeforeFirstStage() {
        val ledger = newLedgerWithoutBootstrap("ledger_legacy_handoff_final_envelope.db")
        val original = "ODIN_RESULT id=legacy-handoff tool=DEVICE_TIME"
        val continuation = "resume-odin\\nODIN_CONTEXT_SNAPSHOT\\nPending result: $original"
        assertTrue(ledger.bootstrapLegacyState(
            "",
            "",
            LegacyPendingOperation(
                "legacy-handoff", "DEVICE_TIME", "WAITING_NEW_CHAT", original
            ),
            100L
        ))
        assertEquals(
            SendAttemptState.AUTHORIZED_NOT_STAGED,
            ledger.snapshot("legacy-handoff")?.attemptState
        )
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.stageLegacyAttempt("legacy-handoff", continuation, 101L)
        )
        val snapshot = ledger.snapshot("legacy-handoff")!!
        assertEquals(SendAttemptState.STAGED_NOT_DISPATCHED, snapshot.attemptState)
        assertTrue(ledger.canResumeStagedAttempt(
            "legacy-handoff", snapshot.identityDigest, 1, continuation
        ))
    }

    @Test
    fun duplicateQuarantineIdsPersistMigrationBlockedAcrossRestart() {
        val name = "ledger_duplicate_quarantine.db"
        val ledger = newLedgerWithoutBootstrap(name)
        val row = "100|duplicate-q|DEVICE_TIME|SEND_ATTEMPTED|0|90|UNKNOWN_NOT_REPLAYED"
        assertFalse(ledger.bootstrapLegacyState("$row\n$row", "", null, 200L))
        assertEquals(
            LedgerAdmission.MIGRATION_BLOCKED,
            ledger.reserveOperation(identity("new-after-duplicate-q"), 201L)
        )
        ledger.close()

        val reopened = OperationLedger(context, name)
        assertFalse(reopened.bootstrapLegacyState("$row\n$row", "", null, 202L))
        assertEquals(
            LedgerAdmission.MIGRATION_BLOCKED,
            reopened.reserveOperation(identity("new-after-restart-q"), 203L)
        )
        reopened.close()
    }

    @Test
    fun duplicateProcessedIdsPersistMigrationBlockedAcrossRestart() {
        val name = "ledger_duplicate_processed.db"
        val ledger = newLedgerWithoutBootstrap(name)
        assertFalse(ledger.bootstrapLegacyState("", "duplicate-p,duplicate-p", null, 200L))
        assertEquals(
            LedgerAdmission.MIGRATION_BLOCKED,
            ledger.reserveOperation(identity("new-after-duplicate-p"), 201L)
        )
        ledger.close()

        val reopened = OperationLedger(context, name)
        assertFalse(reopened.bootstrapLegacyState("", "duplicate-p,duplicate-p", null, 202L))
        assertEquals(
            LedgerAdmission.MIGRATION_BLOCKED,
            reopened.reserveOperation(identity("new-after-restart-p"), 203L)
        )
        reopened.close()
    }

    @Test
    fun quarantineAndProcessedNamespaceCollisionPersistsMigrationBlocked() {
        val name = "ledger_cross_namespace_collision.db"
        val ledger = newLedgerWithoutBootstrap(name)
        val row = "100|collision-id|DEVICE_TIME|SEND_ATTEMPTED|0|90|UNKNOWN_NOT_REPLAYED"
        assertFalse(ledger.bootstrapLegacyState(row, "collision-id", null, 200L))
        assertEquals(
            LedgerAdmission.MIGRATION_BLOCKED,
            ledger.reserveOperation(identity("new-after-cross-collision"), 201L)
        )
        ledger.close()

        val reopened = OperationLedger(context, name)
        assertFalse(reopened.bootstrapLegacyState(row, "collision-id", null, 202L))
        assertEquals(
            LedgerAdmission.MIGRATION_BLOCKED,
            reopened.reserveOperation(identity("new-after-cross-restart"), 203L)
        )
        reopened.close()
    }

    private fun newLedgerWithoutBootstrap(name: String): OperationLedger {
        databaseNames += name
        context.deleteDatabase(name)
        return OperationLedger(context, name)
    }
}
