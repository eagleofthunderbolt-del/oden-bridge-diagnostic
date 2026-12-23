package org.hermes.bridge

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.security.MessageDigest

internal enum class LedgerAdmission {
    CREATED,
    ALREADY_EXISTS,
    IDENTITY_CONFLICT,
    PARENT_NOT_VERIFIED,
    LEGACY_BLOCKED,
    CAPACITY_EXHAUSTED,
    MIGRATION_BLOCKED,
    STORAGE_ERROR
}

internal enum class LedgerTransition {
    APPLIED,
    ALREADY_APPLIED,
    REJECTED,
    IDENTITY_CONFLICT,
    STORAGE_ERROR
}

internal enum class OperationRootState {
    RESERVED,
    ACTIVE,
    VERIFIED_TERMINAL,
    QUARANTINED_UNKNOWN,
    UNKNOWN_ACKNOWLEDGED,
    USER_ATTESTED_DELIVERY,
    REJECTED_TERMINAL
}

internal enum class SendAttemptState {
    AUTHORIZED_NOT_STAGED,
    STAGED_NOT_DISPATCHED,
    SUPERSEDED_PRE_DISPATCH,
    DISPATCH_INTENT,
    AWAITING_USER_CONFIRMATION,
    VERIFIED,
    USER_ATTESTED_DELIVERY,
    UNKNOWN
}

internal data class LegacyPendingOperation(
    val requestId: String,
    val toolName: String,
    val stage: String,
    val result: String
)

internal data class OperationLedgerSnapshot(
    val requestId: String,
    val identityDigest: String,
    val rootState: OperationRootState,
    val resultDigest: String?,
    val resultBytes: Int,
    val attemptGeneration: Int?,
    val attemptState: SendAttemptState?,
    val dispatchIntentAt: Long? = null
)

/** Missing T0 makes the original attestation deadline unknowable; recovery must fail closed. */
internal fun requiresFailClosedUntimedDispatchRecovery(
    snapshot: OperationLedgerSnapshot,
    now: Long
): Boolean {
    val dispatchIntentAt = snapshot.dispatchIntentAt ?: 0L
    return snapshot.rootState == OperationRootState.ACTIVE &&
        (snapshot.attemptState == SendAttemptState.DISPATCH_INTENT ||
            snapshot.attemptState == SendAttemptState.AWAITING_USER_CONFIRMATION) &&
        (dispatchIntentAt <= 0L || dispatchIntentAt > now)
}

/**
 * Timer-driven verification is allowed only while the durable ledger proves an
 * active dispatched attempt with a trustworthy, non-future dispatch timestamp.
 * A null snapshot is never replaced by the mutable preference projection.
 */
internal fun isActiveDispatchVerificationScheduleEligible(
    snapshot: OperationLedgerSnapshot?,
    now: Long
): Boolean {
    if (snapshot == null || snapshot.rootState != OperationRootState.ACTIVE) return false
    if (snapshot.attemptState != SendAttemptState.DISPATCH_INTENT &&
        snapshot.attemptState != SendAttemptState.AWAITING_USER_CONFIRMATION
    ) return false
    val dispatchIntentAt = snapshot.dispatchIntentAt ?: return false
    return dispatchIntentAt > 0L && dispatchIntentAt <= now
}

/**
 * Durable identity and dispatch ledger for the shared pending/send pipeline.
 *
 * The database stores digests and bounded metadata, never the raw result payload.
 * The exact result remains in the existing protected app-private pending store and
 * is checked against the digest at every stage/dispatch/verification boundary.
 */
internal class OperationLedger(
    context: Context,
    private val databaseName: String = DATABASE_NAME,
    private val maxPermanentIdentities: Int = MAX_PERMANENT_IDENTITIES,
    private val maxIdentityBytes: Long = MAX_IDENTITY_BYTES,
    private val maxUnresolvedRoots: Int = MAX_UNRESOLVED_ROOTS
) : SQLiteOpenHelper(context.applicationContext, databaseName, null, DATABASE_VERSION) {

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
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
        db.execSQL(
            """
            CREATE TABLE send_attempts (
                request_id TEXT NOT NULL,
                generation INTEGER NOT NULL,
                state TEXT NOT NULL,
                result_digest TEXT NOT NULL,
                result_bytes INTEGER NOT NULL,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                dispatch_intent_at INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(request_id, generation),
                FOREIGN KEY(request_id) REFERENCES operations(request_id) ON DELETE RESTRICT
            )
            """.trimIndent()
        )
        db.execSQL(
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
        db.execSQL("CREATE INDEX operations_state_idx ON operations(state)")
        db.execSQL("CREATE INDEX attempts_state_idx ON send_attempts(request_id, state)")
        db.execSQL(
            """
            CREATE TABLE ledger_meta (
                meta_key TEXT PRIMARY KEY NOT NULL,
                meta_value TEXT NOT NULL
            )
            """.trimIndent()
        )
        putMeta(db, META_MIGRATION_STATUS, MIGRATION_PENDING)
        putMeta(db, META_STATE_SCHEMA_VERSION, STATE_SCHEMA_VERSION.toString())
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion in 1..3 && newVersion == 4) {
            // Version 4 preserves the original dispatch-intent wall-clock timestamp
            // independently of mutable attempt.updated_at. For v1-v3 rows still at
            // DISPATCH_INTENT, updated_at is the original beginDispatch timestamp.
            db.execSQL(
                "ALTER TABLE send_attempts ADD COLUMN dispatch_intent_at INTEGER NOT NULL DEFAULT 0"
            )
            db.execSQL(
                "UPDATE send_attempts SET dispatch_intent_at=updated_at WHERE state='DISPATCH_INTENT'"
            )
            putMeta(db, META_STATE_SCHEMA_VERSION, STATE_SCHEMA_VERSION.toString())
            return
        }
        throw IllegalStateException("Unsupported operation ledger migration: $oldVersion->$newVersion")
    }

    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        throw IllegalStateException("Operation ledger downgrade is not supported")
    }

    /**
     * Import the legacy bounded quarantine list, rolling processed-ID list, and
     * currently active pending operation before any service work is admitted.
     *
     * A malformed retained record blocks the ledger globally. Importing only a
     * valid subset would silently lose an unknown request identity.
     */
    @Synchronized
    fun bootstrapLegacyState(
        quarantineHistory: String,
        processedIds: String,
        pending: LegacyPendingOperation?,
        now: Long,
        protectedProcessedIds: Set<String> = emptySet()
    ): Boolean {
        val db = try {
            writableDatabase
        } catch (_: Exception) {
            return false
        }

        val status = try {
            getMeta(db, META_MIGRATION_STATUS)
        } catch (_: Exception) {
            return false
        }
        if (status == MIGRATION_COMPLETE) return true
        if (status == MIGRATION_BLOCKED) return false

        val legacyQuarantine = ArrayList<Triple<String, String, String>>()
        val seenQuarantineIds = HashSet<String>()
        for (line in quarantineHistory.lineSequence().filter { it.isNotBlank() }) {
            val fields = line.split('|')
            if (fields.size != 7 || !REQUEST_ID_PATTERN.matches(fields[1])) {
                setMigrationBlocked(db, "MALFORMED_QUARANTINE_HISTORY", now)
                return false
            }
            if (!seenQuarantineIds.add(fields[1])) {
                setMigrationBlocked(db, "DUPLICATE_LEGACY_QUARANTINE_ID", now)
                return false
            }
            legacyQuarantine += Triple(fields[1], fields[2].take(40), fields[3].take(40))
        }

        if (quarantineHistory.toByteArray(Charsets.UTF_8).size > MAX_LEGACY_HISTORY_BYTES ||
            processedIds.toByteArray(Charsets.UTF_8).size > MAX_LEGACY_HISTORY_BYTES
        ) {
            setMigrationBlocked(db, "LEGACY_HISTORY_BYTE_LIMIT_EXCEEDED", now)
            return false
        }
        val processedTokens = processedIds.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (processedTokens.size != processedTokens.toSet().size) {
            setMigrationBlocked(db, "DUPLICATE_LEGACY_PROCESSED_ID", now)
            return false
        }
        if (processedTokens.any { !REQUEST_ID_PATTERN.matches(it) }) {
            setMigrationBlocked(db, "MALFORMED_PROCESSED_ID_LIST", now)
            return false
        }
        val quarantineIds = legacyQuarantine.map { it.first }.toSet()
        if (processedTokens.any { it in quarantineIds }) {
            setMigrationBlocked(db, "LEGACY_PROCESSED_ID_CONFLICT", now)
            return false
        }
        val legacyProcessed = processedTokens.filter { it !in protectedProcessedIds }
        if (pending != null && (!REQUEST_ID_PATTERN.matches(pending.requestId) ||
                !CALLBACK_TOKEN_PATTERN.matches(pending.toolName) || pending.result.isBlank() ||
                pending.result.toByteArray(Charsets.UTF_8).size > MAX_RESULT_BYTES ||
                pending.stage !in LEGACY_PENDING_STAGES)
        ) {
            setMigrationBlocked(db, "MALFORMED_ACTIVE_PENDING_OPERATION", now)
            return false
        }

        val legacyIds = HashSet<String>()
        for ((id, _, _) in legacyQuarantine) {
            if (!legacyIds.add(id)) {
                setMigrationBlocked(db, "DUPLICATE_LEGACY_QUARANTINE_ID", now)
                return false
            }
        }
        for (id in legacyProcessed) {
            if (!legacyIds.add(id)) {
                setMigrationBlocked(db, "LEGACY_PROCESSED_ID_CONFLICT", now)
                return false
            }
        }
        if (pending != null && !legacyIds.add(pending.requestId)) {
            setMigrationBlocked(db, "ACTIVE_PENDING_ID_CONFLICTS_WITH_LEGACY_HISTORY", now)
            return false
        }
        val legacyBytes = legacyQuarantine.sumOf { identityByteCount(it.first, it.second) } +
            legacyProcessed.sumOf { identityByteCount(it, "LEGACY") } +
            (pending?.let { identityByteCount(it.requestId, it.toolName) } ?: 0)
        val legacyUnresolvedCount = legacyQuarantine.size + if (pending != null) 1 else 0
        if (legacyIds.size > maxPermanentIdentities ||
            legacyBytes > maxIdentityBytes ||
            legacyUnresolvedCount > maxUnresolvedRoots
        ) {
            setMigrationBlocked(db, "LEGACY_IDENTITY_CAPACITY_EXCEEDED", now)
            return false
        }

        return try {
            db.beginTransaction()
            val currentStatus = getMeta(db, META_MIGRATION_STATUS)
            if (currentStatus == MIGRATION_COMPLETE) {
                db.setTransactionSuccessful()
                true
            } else if (currentStatus == MIGRATION_BLOCKED) {
                false
            } else {
                legacyQuarantine.forEach { (id, tool, _) ->
                    insertLegacyRoot(
                        db, id, tool, "LEGACY_QUARANTINE", OperationRootState.QUARANTINED_UNKNOWN,
                        now, identityByteCount(id, tool)
                    )
                }
                legacyProcessed.forEach { id ->
                    insertLegacyRoot(
                        db, id, "LEGACY", "LEGACY_PROCESSED", OperationRootState.REJECTED_TERMINAL,
                        now, identityByteCount(id, "LEGACY")
                    )
                }
                pending?.let { active ->
                    val state = when (active.stage) {
                        "WAITING_NEW_CHAT", "CONTEXT_TRANSFORM_PREPARED" -> OperationRootState.RESERVED
                        "QUARANTINED_UNKNOWN" -> OperationRootState.QUARANTINED_UNKNOWN
                        else -> OperationRootState.ACTIVE
                    }
                    val rootValues = ContentValues().apply {
                        put("request_id", active.requestId)
                        put("identity_digest", LEGACY_UNVERIFIED_DIGEST)
                        put("identity_schema", 0)
                        put("origin", "LEGACY")
                        put("operation_type", "LEGACY_ACTIVE_PENDING")
                        put("tool_name", active.toolName.take(40))
                        putNull("target_id")
                        putNull("semantic_reference")
                        put("state", state.name)
                        put("result_digest", sha256(active.result))
                        put("result_bytes", active.result.toByteArray(Charsets.UTF_8).size)
                        put("identity_bytes", identityByteCount(active.requestId, active.toolName))
                        put("created_at", now)
                        put("updated_at", now)
                    }
                    db.insertOrThrow(TABLE_OPERATIONS, null, rootValues)

                    val attemptState = when (active.stage) {
                        "SEND_ATTEMPTED" -> SendAttemptState.DISPATCH_INTENT
                        "QUARANTINED_UNKNOWN" -> SendAttemptState.UNKNOWN
                        "WAITING_NEW_CHAT", "CONTEXT_TRANSFORM_PREPARED",
                        "SETTING_DRAFT", "BLOCKED_USER_DRAFT" ->
                            SendAttemptState.AUTHORIZED_NOT_STAGED
                        else -> SendAttemptState.STAGED_NOT_DISPATCHED
                    }
                    val attemptValues = ContentValues().apply {
                        put("request_id", active.requestId)
                        put("generation", 1)
                        put("state", attemptState.name)
                        put("result_digest", sha256(active.result))
                        put("result_bytes", active.result.toByteArray(Charsets.UTF_8).size)
                        put("created_at", now)
                        put("updated_at", now)
                    }
                    db.insertOrThrow(TABLE_ATTEMPTS, null, attemptValues)
                }
                putMeta(db, META_MIGRATION_STATUS, MIGRATION_COMPLETE)
                putMeta(db, META_MIGRATION_COMPLETED_AT, now.toString())
                db.setTransactionSuccessful()
                true
            }
        } catch (_: Exception) {
            false
        } finally {
            if (db.inTransaction()) db.endTransaction()
        }
    }

    @Synchronized
    fun reserveOperation(identity: OperationIdentity, now: Long): LedgerAdmission {
        val db = try {
            writableDatabase
        } catch (_: Exception) {
            return LedgerAdmission.STORAGE_ERROR
        }
        return try {
            db.beginTransaction()
            val admission = reserveOperationInTransaction(db, identity, now)
            db.setTransactionSuccessful()
            admission
        } catch (_: Exception) {
            LedgerAdmission.STORAGE_ERROR
        } finally {
            if (db.inTransaction()) db.endTransaction()
        }
    }

    /**
     * Validate the verified UPDATE_SELF parent and reserve its post-install
     * child under the same SQLite write transaction. The parent proof and
     * capacity/identity admission therefore share one serialization boundary.
     */
    @Synchronized
    fun reserveUpdaterChildOperation(
        identity: OperationIdentity,
        parentRequestId: String,
        parentIdentityDigest: String,
        now: Long
    ): LedgerAdmission {
        if (identity.origin != OperationOrigin.UPDATER ||
            identity.operationType != "UPDATE_REPORT" ||
            identity.toolName != "UPDATE_SELF_POST" ||
            identity.requestId != parentRequestId.take(48) + "_post" ||
            identity.semanticReference != "parent:$parentRequestId:$parentIdentityDigest"
        ) return LedgerAdmission.IDENTITY_CONFLICT
        val db = try {
            writableDatabase
        } catch (_: Exception) {
            return LedgerAdmission.STORAGE_ERROR
        }
        return try {
            db.beginTransaction()
            if (getMeta(db, META_MIGRATION_STATUS) != MIGRATION_COMPLETE) {
                return LedgerAdmission.MIGRATION_BLOCKED
            }
            val parent = db.query(
                TABLE_OPERATIONS,
                arrayOf("identity_digest", "state", "origin", "operation_type", "tool_name"),
                "request_id=?",
                arrayOf(parentRequestId),
                null, null, null
            ).use { cursor ->
                if (!cursor.moveToFirst()) null else listOf(
                    cursor.getString(0), cursor.getString(1),
                    cursor.getString(2), cursor.getString(3), cursor.getString(4)
                )
            } ?: return LedgerAdmission.PARENT_NOT_VERIFIED
            if (parent[0] != parentIdentityDigest ||
                (parent[1] != OperationRootState.VERIFIED_TERMINAL.name &&
                    parent[1] != OperationRootState.USER_ATTESTED_DELIVERY.name) ||
                parent[2] != OperationOrigin.MARKER.wireValue ||
                parent[3] != "MARKER_ACTION" ||
                parent[4] != "UPDATE_SELF"
            ) return LedgerAdmission.PARENT_NOT_VERIFIED

            val admission = reserveOperationInTransaction(db, identity, now)
            db.setTransactionSuccessful()
            admission
        } catch (_: Exception) {
            LedgerAdmission.STORAGE_ERROR
        } finally {
            if (db.inTransaction()) db.endTransaction()
        }
    }

    /**
     * Shared reservation primitive. The caller owns the SQLite transaction;
     * this method must never open another connection or commit independently.
     */
    private fun reserveOperationInTransaction(
        db: SQLiteDatabase,
        identity: OperationIdentity,
        now: Long
    ): LedgerAdmission {
        if (getMeta(db, META_MIGRATION_STATUS) != MIGRATION_COMPLETE) {
            return LedgerAdmission.MIGRATION_BLOCKED
        }
        val existing = readRoot(db, identity.requestId)
        if (existing != null) {
            return when {
                existing.identityDigest == LEGACY_UNVERIFIED_DIGEST -> LedgerAdmission.LEGACY_BLOCKED
                existing.identityDigest == identity.digestHex() -> LedgerAdmission.ALREADY_EXISTS
                else -> LedgerAdmission.IDENTITY_CONFLICT
            }
        }

        val identityBytes = identityByteCount(identity)
        val identityCount = scalarLong(db, "SELECT COUNT(*) FROM operations")
        val storedBytes = scalarLong(db, "SELECT COALESCE(SUM(identity_bytes), 0) FROM operations")
        val unresolvedCount = scalarLong(
            db,
            "SELECT COUNT(*) FROM operations WHERE state IN ('RESERVED','ACTIVE','QUARANTINED_UNKNOWN')"
        )
        if (identityCount >= maxPermanentIdentities ||
            storedBytes + identityBytes > maxIdentityBytes ||
            unresolvedCount >= maxUnresolvedRoots
        ) return LedgerAdmission.CAPACITY_EXHAUSTED

        val values = ContentValues().apply {
            put("request_id", identity.requestId)
            put("identity_digest", identity.digestHex())
            put("identity_schema", identity.schemaVersion)
            put("origin", identity.origin.wireValue)
            put("operation_type", identity.operationType)
            put("tool_name", identity.toolName)
            if (identity.targetId == null) putNull("target_id") else put("target_id", identity.targetId)
            if (identity.semanticReference == null) putNull("semantic_reference")
            else put("semantic_reference", identity.semanticReference)
            put("state", OperationRootState.RESERVED.name)
            putNull("result_digest")
            put("result_bytes", 0)
            put("identity_bytes", identityBytes)
            put("created_at", now)
            put("updated_at", now)
        }
        db.insertOrThrow(TABLE_OPERATIONS, null, values)
        return LedgerAdmission.CREATED
    }

    @Synchronized
    fun stageInitialAttempt(
        identity: OperationIdentity,
        result: String,
        now: Long
    ): LedgerTransition {
        val db = try {
            writableDatabase
        } catch (_: Exception) {
            return LedgerTransition.STORAGE_ERROR
        }
        val digest = identity.digestHex()
        val resultBytes = result.toByteArray(Charsets.UTF_8).size
        if (resultBytes > MAX_RESULT_BYTES) return LedgerTransition.REJECTED
        val resultDigest = sha256(result)
        return try {
            db.beginTransaction()
            if (getMeta(db, META_MIGRATION_STATUS) != MIGRATION_COMPLETE) {
                return LedgerTransition.REJECTED
            }
            val root = readRoot(db, identity.requestId) ?: return LedgerTransition.REJECTED
            if (root.identityDigest != digest) return LedgerTransition.IDENTITY_CONFLICT
            if (root.state != OperationRootState.RESERVED && root.state != OperationRootState.ACTIVE) {
                return LedgerTransition.REJECTED
            }

            val existingAttempt = readAttempt(db, identity.requestId, 1)
            if (existingAttempt != null) {
                if (existingAttempt.state == SendAttemptState.STAGED_NOT_DISPATCHED &&
                    existingAttempt.resultDigest == resultDigest
                ) {
                    db.setTransactionSuccessful()
                    return LedgerTransition.ALREADY_APPLIED
                }
                if (existingAttempt.state != SendAttemptState.AUTHORIZED_NOT_STAGED ||
                    existingAttempt.resultDigest != resultDigest
                ) return LedgerTransition.REJECTED
                val staged = ContentValues().apply {
                    put("state", SendAttemptState.STAGED_NOT_DISPATCHED.name)
                    put("updated_at", now)
                }
                db.update(
                    TABLE_ATTEMPTS, staged,
                    "request_id=? AND generation=? AND state=? AND result_digest=?",
                    arrayOf(
                        identity.requestId, "1", SendAttemptState.AUTHORIZED_NOT_STAGED.name, resultDigest
                    )
                )
                val active = ContentValues().apply {
                    put("state", OperationRootState.ACTIVE.name)
                    put("result_digest", resultDigest)
                    put("result_bytes", resultBytes)
                    put("updated_at", now)
                }
                db.update(TABLE_OPERATIONS, active, "request_id=?", arrayOf(identity.requestId))
                db.setTransactionSuccessful()
                return LedgerTransition.APPLIED
            }

            val values = ContentValues().apply {
                put("request_id", identity.requestId)
                put("generation", 1)
                put("state", SendAttemptState.STAGED_NOT_DISPATCHED.name)
                put("result_digest", resultDigest)
                put("result_bytes", resultBytes)
                put("created_at", now)
                put("updated_at", now)
            }
            db.insertOrThrow(TABLE_ATTEMPTS, null, values)
            val update = ContentValues().apply {
                put("state", OperationRootState.ACTIVE.name)
                put("result_digest", resultDigest)
                put("result_bytes", resultBytes)
                put("updated_at", now)
            }
            db.update(
                TABLE_OPERATIONS, update,
                "request_id=? AND identity_digest=? AND state IN (?,?)",
                arrayOf(identity.requestId, digest, OperationRootState.RESERVED.name, OperationRootState.ACTIVE.name)
            )
            db.setTransactionSuccessful()
            LedgerTransition.APPLIED
        } catch (_: Exception) {
            LedgerTransition.STORAGE_ERROR
        } finally {
            if (db.inTransaction()) db.endTransaction()
        }
    }

    @Synchronized
    fun stageLegacyAttempt(
        requestId: String,
        result: String,
        now: Long
    ): LedgerTransition {
        val db = try {
            writableDatabase
        } catch (_: Exception) {
            return LedgerTransition.STORAGE_ERROR
        }
        val bytes = result.toByteArray(Charsets.UTF_8).size
        if (bytes > MAX_RESULT_BYTES) return LedgerTransition.REJECTED
        val digest = sha256(result)
        return try {
            db.beginTransaction()
            if (getMeta(db, META_MIGRATION_STATUS) != MIGRATION_COMPLETE) {
                return LedgerTransition.REJECTED
            }
            val root = readRoot(db, requestId) ?: return LedgerTransition.REJECTED
            if (root.identityDigest != LEGACY_UNVERIFIED_DIGEST ||
                (root.state != OperationRootState.RESERVED && root.state != OperationRootState.ACTIVE)
            ) return LedgerTransition.REJECTED
            val attempt = readAttempt(db, requestId, 1) ?: return LedgerTransition.REJECTED
            if (attempt.state == SendAttemptState.STAGED_NOT_DISPATCHED) {
                if (attempt.resultDigest != digest || attempt.resultBytes != bytes) {
                    return LedgerTransition.IDENTITY_CONFLICT
                }
                db.setTransactionSuccessful()
                return LedgerTransition.ALREADY_APPLIED
            }
            if (attempt.state != SendAttemptState.AUTHORIZED_NOT_STAGED) return LedgerTransition.REJECTED
            // WAITING_NEW_CHAT legacy records have not crossed the staging or dispatch
            // boundary. The final continuation envelope may legitimately add the
            // bounded context snapshot before first staging.
            val attemptUpdate = ContentValues().apply {
                put("state", SendAttemptState.STAGED_NOT_DISPATCHED.name)
                put("result_digest", digest)
                put("result_bytes", bytes)
                put("updated_at", now)
            }
            db.update(
                TABLE_ATTEMPTS, attemptUpdate,
                "request_id=? AND generation=? AND state=?",
                arrayOf(requestId, "1", SendAttemptState.AUTHORIZED_NOT_STAGED.name)
            )
            val rootUpdate = ContentValues().apply {
                put("state", OperationRootState.ACTIVE.name)
                put("updated_at", now)
            }
            db.update(TABLE_OPERATIONS, rootUpdate, "request_id=?", arrayOf(requestId))
            db.setTransactionSuccessful()
            LedgerTransition.APPLIED
        } catch (_: Exception) {
            LedgerTransition.STORAGE_ERROR
        } finally {
            if (db.inTransaction()) db.endTransaction()
        }
    }

    @Synchronized
    fun stageContinuationAttempt(
        requestId: String,
        identityDigest: String,
        currentGeneration: Int,
        newResult: String,
        now: Long
    ): Pair<LedgerTransition, Int?> {
        val db = try {
            writableDatabase
        } catch (_: Exception) {
            return LedgerTransition.STORAGE_ERROR to null
        }
        val newBytes = newResult.toByteArray(Charsets.UTF_8).size
        if (newBytes > MAX_RESULT_BYTES) return LedgerTransition.REJECTED to null
        val newDigest = sha256(newResult)
        return try {
            db.beginTransaction()
            if (getMeta(db, META_MIGRATION_STATUS) != MIGRATION_COMPLETE) {
                return LedgerTransition.REJECTED to null
            }
            val root = readRoot(db, requestId) ?: return LedgerTransition.REJECTED to null
            if (root.identityDigest != identityDigest ||
                (root.state != OperationRootState.RESERVED && root.state != OperationRootState.ACTIVE)
            ) {
                return LedgerTransition.IDENTITY_CONFLICT to null
            }
            val current = readAttempt(db, requestId, currentGeneration)
                ?: return LedgerTransition.REJECTED to null
            if (current.resultDigest == newDigest && current.resultBytes == newBytes &&
                current.state == SendAttemptState.STAGED_NOT_DISPATCHED
            ) {
                db.setTransactionSuccessful()
                return LedgerTransition.ALREADY_APPLIED to currentGeneration
            }
            if (current.state != SendAttemptState.AUTHORIZED_NOT_STAGED &&
                current.state != SendAttemptState.STAGED_NOT_DISPATCHED
            ) return LedgerTransition.REJECTED to null

            val priorDispatch = scalarLong(
                db,
                "SELECT COUNT(*) FROM send_attempts WHERE request_id=? AND state IN (?,?,?)",
                arrayOf(
                    requestId,
                    SendAttemptState.DISPATCH_INTENT.name,
                    SendAttemptState.UNKNOWN.name,
                    SendAttemptState.VERIFIED.name
                )
            )
            if (priorDispatch > 0L) return LedgerTransition.REJECTED to null

            val nextGeneration = scalarLong(
                db,
                "SELECT COALESCE(MAX(generation),0)+1 FROM send_attempts WHERE request_id=?",
                arrayOf(requestId)
            ).toInt()
            val superseded = ContentValues().apply {
                put("state", SendAttemptState.SUPERSEDED_PRE_DISPATCH.name)
                put("updated_at", now)
            }
            val changed = db.update(
                TABLE_ATTEMPTS, superseded,
                "request_id=? AND generation=? AND state=?",
                arrayOf(requestId, currentGeneration.toString(), current.state.name)
            )
            if (changed != 1) return LedgerTransition.REJECTED to null

            val next = ContentValues().apply {
                put("request_id", requestId)
                put("generation", nextGeneration)
                put("state", SendAttemptState.STAGED_NOT_DISPATCHED.name)
                put("result_digest", newDigest)
                put("result_bytes", newBytes)
                put("created_at", now)
                put("updated_at", now)
            }
            db.insertOrThrow(TABLE_ATTEMPTS, null, next)
            val rootUpdate = ContentValues().apply {
                put("state", OperationRootState.ACTIVE.name)
                put("result_digest", newDigest)
                put("result_bytes", newBytes)
                put("updated_at", now)
            }
            db.update(TABLE_OPERATIONS, rootUpdate, "request_id=?", arrayOf(requestId))
            db.setTransactionSuccessful()
            LedgerTransition.APPLIED to nextGeneration
        } catch (_: Exception) {
            LedgerTransition.STORAGE_ERROR to null
        } finally {
            if (db.inTransaction()) db.endTransaction()
        }
    }

    @Synchronized
    fun beginDispatch(
        requestId: String,
        identityDigest: String,
        generation: Int,
        result: String,
        now: Long
    ): LedgerTransition {
        val db = try {
            writableDatabase
        } catch (_: Exception) {
            return LedgerTransition.STORAGE_ERROR
        }
        val resultBytes = result.toByteArray(Charsets.UTF_8).size
        if (resultBytes > MAX_RESULT_BYTES) return LedgerTransition.REJECTED
        val resultDigest = sha256(result)
        return try {
            db.beginTransaction()
            if (getMeta(db, META_MIGRATION_STATUS) != MIGRATION_COMPLETE) {
                return LedgerTransition.REJECTED
            }
            val root = readRoot(db, requestId) ?: return LedgerTransition.REJECTED
            if (root.identityDigest != identityDigest) return LedgerTransition.IDENTITY_CONFLICT
            if (root.state != OperationRootState.ACTIVE) return LedgerTransition.REJECTED
            val attempt = readAttempt(db, requestId, generation) ?: return LedgerTransition.REJECTED
            if (attempt.state != SendAttemptState.STAGED_NOT_DISPATCHED ||
                attempt.resultDigest != resultDigest || attempt.resultBytes != resultBytes
            ) return LedgerTransition.REJECTED

            val priorDispatch = scalarLong(
                db,
                "SELECT COUNT(*) FROM send_attempts WHERE request_id=? AND state IN (?,?,?)",
                arrayOf(
                    requestId,
                    SendAttemptState.DISPATCH_INTENT.name,
                    SendAttemptState.UNKNOWN.name,
                    SendAttemptState.VERIFIED.name
                )
            )
            if (priorDispatch > 0L) return LedgerTransition.REJECTED

            val update = ContentValues().apply {
                put("state", SendAttemptState.DISPATCH_INTENT.name)
                put("updated_at", now)
                put("dispatch_intent_at", now)
            }
            val changed = db.update(
                TABLE_ATTEMPTS, update,
                "request_id=? AND generation=? AND state=? AND result_digest=?",
                arrayOf(
                    requestId, generation.toString(),
                    SendAttemptState.STAGED_NOT_DISPATCHED.name, resultDigest
                )
            )
            if (changed != 1) return LedgerTransition.REJECTED
            db.setTransactionSuccessful()
            LedgerTransition.APPLIED
        } catch (_: Exception) {
            LedgerTransition.STORAGE_ERROR
        } finally {
            if (db.inTransaction()) db.endTransaction()
        }
    }

    @Synchronized
    fun acknowledgeUnknown(
        requestId: String,
        identityDigest: String,
        now: Long
    ): LedgerTransition {
        val db = try {
            writableDatabase
        } catch (_: Exception) {
            return LedgerTransition.STORAGE_ERROR
        }
        return try {
            db.beginTransaction()
            if (getMeta(db, META_MIGRATION_STATUS) != MIGRATION_COMPLETE) {
                return LedgerTransition.REJECTED
            }
            val root = readRoot(db, requestId) ?: return LedgerTransition.REJECTED
            if (root.identityDigest != identityDigest) return LedgerTransition.IDENTITY_CONFLICT
            if (root.state == OperationRootState.UNKNOWN_ACKNOWLEDGED) {
                db.setTransactionSuccessful()
                return LedgerTransition.ALREADY_APPLIED
            }
            if (root.state != OperationRootState.QUARANTINED_UNKNOWN) {
                return LedgerTransition.REJECTED
            }
            val values = ContentValues().apply {
                put("state", OperationRootState.UNKNOWN_ACKNOWLEDGED.name)
                put("updated_at", now)
            }
            val changed = db.update(
                TABLE_OPERATIONS,
                values,
                "request_id=? AND identity_digest=? AND state=?",
                arrayOf(
                    requestId,
                    identityDigest,
                    OperationRootState.QUARANTINED_UNKNOWN.name
                )
            )
            if (changed != 1) return LedgerTransition.REJECTED
            db.setTransactionSuccessful()
            LedgerTransition.APPLIED
        } catch (_: Exception) {
            LedgerTransition.STORAGE_ERROR
        } finally {
            if (db.inTransaction()) db.endTransaction()
        }
    }

    @Synchronized
    fun markVerified(
        requestId: String,
        generation: Int,
        result: String,
        now: Long
    ): LedgerTransition = finishAttempt(
        requestId, generation, result, now,
        SendAttemptState.VERIFIED, OperationRootState.VERIFIED_TERMINAL
    )

    @Synchronized
    fun markUnknown(
        requestId: String,
        generation: Int,
        result: String,
        now: Long
    ): LedgerTransition = finishAttempt(
        requestId, generation, result, now,
        SendAttemptState.UNKNOWN, OperationRootState.QUARANTINED_UNKNOWN
    )

    /**
     * Accessibility visibility is not destination-bound. Record it only as a
     * request for user confirmation; the root remains ACTIVE and capacity held.
     */
    @Synchronized
    fun markAwaitingUserConfirmation(
        requestId: String,
        identityDigest: String,
        generation: Int,
        result: String,
        now: Long
    ): LedgerTransition {
        val db = try { writableDatabase } catch (_: Exception) {
            return LedgerTransition.STORAGE_ERROR
        }
        val bytes = result.toByteArray(Charsets.UTF_8).size
        if (bytes > MAX_RESULT_BYTES) return LedgerTransition.REJECTED
        val digest = sha256(result)
        return try {
            db.beginTransaction()
            if (getMeta(db, META_MIGRATION_STATUS) != MIGRATION_COMPLETE) return LedgerTransition.REJECTED
            val root = readRoot(db, requestId) ?: return LedgerTransition.REJECTED
            if (root.identityDigest != identityDigest) return LedgerTransition.IDENTITY_CONFLICT
            val attempt = readAttempt(db, requestId, generation) ?: return LedgerTransition.REJECTED
            if (root.state != OperationRootState.ACTIVE ||
                attempt.resultDigest != digest || attempt.resultBytes != bytes
            ) return LedgerTransition.REJECTED
            if (attempt.state == SendAttemptState.AWAITING_USER_CONFIRMATION) {
                db.setTransactionSuccessful()
                return LedgerTransition.ALREADY_APPLIED
            }
            if (attempt.state != SendAttemptState.DISPATCH_INTENT) return LedgerTransition.REJECTED
            val update = ContentValues().apply {
                put("state", SendAttemptState.AWAITING_USER_CONFIRMATION.name)
                put("updated_at", now)
            }
            val changed = db.update(
                TABLE_ATTEMPTS, update,
                "request_id=? AND generation=? AND state=? AND result_digest=? AND result_bytes=?",
                arrayOf(requestId, generation.toString(), SendAttemptState.DISPATCH_INTENT.name,
                    digest, bytes.toString())
            )
            if (changed != 1) return LedgerTransition.REJECTED
            db.setTransactionSuccessful()
            LedgerTransition.APPLIED
        } catch (_: Exception) {
            LedgerTransition.STORAGE_ERROR
        } finally {
            if (db.inTransaction()) db.endTransaction()
        }
    }

    /**
     * Dedicated, atomic user-attestation terminal transition. This is not a
     * machine delivery receipt and cannot revive an UNKNOWN/terminal operation.
     */
    @Synchronized
    fun markUserAttestedDelivery(
        requestId: String,
        identityDigest: String,
        generation: Int,
        result: String,
        now: Long
    ): LedgerTransition {
        val db = try { writableDatabase } catch (_: Exception) {
            return LedgerTransition.STORAGE_ERROR
        }
        val bytes = result.toByteArray(Charsets.UTF_8).size
        if (bytes > MAX_RESULT_BYTES) return LedgerTransition.REJECTED
        val digest = sha256(result)
        return try {
            db.beginTransaction()
            if (getMeta(db, META_MIGRATION_STATUS) != MIGRATION_COMPLETE) return LedgerTransition.REJECTED
            val root = readRoot(db, requestId) ?: return LedgerTransition.REJECTED
            if (root.identityDigest != identityDigest) return LedgerTransition.IDENTITY_CONFLICT
            val attempt = readAttempt(db, requestId, generation) ?: return LedgerTransition.REJECTED
            if (root.state == OperationRootState.USER_ATTESTED_DELIVERY &&
                attempt.state == SendAttemptState.USER_ATTESTED_DELIVERY &&
                attempt.resultDigest == digest && attempt.resultBytes == bytes
            ) {
                db.setTransactionSuccessful()
                return LedgerTransition.ALREADY_APPLIED
            }
            if (root.state != OperationRootState.ACTIVE ||
                attempt.state != SendAttemptState.AWAITING_USER_CONFIRMATION ||
                attempt.resultDigest != digest || attempt.resultBytes != bytes
            ) return LedgerTransition.REJECTED

            val event = ContentValues().apply {
                put("root_request_id", requestId)
                put("phase", USER_ATTESTED_DELIVERY_EVENT)
                put("generation", generation)
                put("result_digest", digest)
                put("result_bytes", bytes)
                put("accepted", 1)
                put("created_at", now)
            }
            db.insertOrThrow(TABLE_CALLBACK_EVENTS, null, event)
            val attemptUpdate = ContentValues().apply {
                put("state", SendAttemptState.USER_ATTESTED_DELIVERY.name)
                put("updated_at", now)
            }
            val attemptChanged = db.update(
                TABLE_ATTEMPTS, attemptUpdate,
                "request_id=? AND generation=? AND state=? AND result_digest=? AND result_bytes=?",
                arrayOf(requestId, generation.toString(),
                    SendAttemptState.AWAITING_USER_CONFIRMATION.name, digest, bytes.toString())
            )
            if (attemptChanged != 1) return LedgerTransition.REJECTED
            val rootUpdate = ContentValues().apply {
                put("state", OperationRootState.USER_ATTESTED_DELIVERY.name)
                put("updated_at", now)
            }
            val rootChanged = db.update(
                TABLE_OPERATIONS, rootUpdate,
                "request_id=? AND state=?",
                arrayOf(requestId, OperationRootState.ACTIVE.name)
            )
            if (rootChanged != 1) return LedgerTransition.REJECTED
            db.setTransactionSuccessful()
            LedgerTransition.APPLIED
        } catch (_: Exception) {
            LedgerTransition.STORAGE_ERROR
        } finally {
            if (db.inTransaction()) db.endTransaction()
        }
    }

    @Synchronized
    fun recordRejectedCommand(identity: OperationIdentity, now: Long): LedgerTransition {
        val admission = reserveOperation(identity, now)
        if (admission == LedgerAdmission.IDENTITY_CONFLICT) return LedgerTransition.IDENTITY_CONFLICT
        if (admission == LedgerAdmission.LEGACY_BLOCKED ||
            admission == LedgerAdmission.CAPACITY_EXHAUSTED ||
            admission == LedgerAdmission.MIGRATION_BLOCKED ||
            admission == LedgerAdmission.STORAGE_ERROR
        ) return LedgerTransition.REJECTED
        val db = try {
            writableDatabase
        } catch (_: Exception) {
            return LedgerTransition.STORAGE_ERROR
        }
        return try {
            db.beginTransaction()
            val root = readRoot(db, identity.requestId) ?: return LedgerTransition.REJECTED
            if (root.identityDigest != identity.digestHex()) return LedgerTransition.IDENTITY_CONFLICT
            if (root.state == OperationRootState.REJECTED_TERMINAL) {
                db.setTransactionSuccessful()
                return LedgerTransition.ALREADY_APPLIED
            }
            if (root.state != OperationRootState.RESERVED) return LedgerTransition.REJECTED
            val update = ContentValues().apply {
                put("state", OperationRootState.REJECTED_TERMINAL.name)
                put("updated_at", now)
            }
            db.update(TABLE_OPERATIONS, update, "request_id=?", arrayOf(identity.requestId))
            db.setTransactionSuccessful()
            LedgerTransition.APPLIED
        } catch (_: Exception) {
            LedgerTransition.STORAGE_ERROR
        } finally {
            if (db.inTransaction()) db.endTransaction()
        }
    }

    @Synchronized
    fun recordCallbackEvent(
        rootRequestId: String,
        phase: String,
        generation: Int,
        result: String,
        now: Long
    ): LedgerTransition {
        if (!CALLBACK_TOKEN_PATTERN.matches(phase) ||
            phase == USER_ATTESTED_DELIVERY_EVENT || generation <= 0
        ) return LedgerTransition.REJECTED
        val db = try {
            writableDatabase
        } catch (_: Exception) {
            return LedgerTransition.STORAGE_ERROR
        }
        val resultBytes = result.toByteArray(Charsets.UTF_8).size
        if (resultBytes > MAX_RESULT_BYTES) return LedgerTransition.REJECTED
        val digest = sha256(result)
        return try {
            db.beginTransaction()
            val root = readRoot(db, rootRequestId) ?: return LedgerTransition.REJECTED
            if (root.state != OperationRootState.RESERVED && root.state != OperationRootState.ACTIVE) {
                return LedgerTransition.REJECTED
            }
            val existing = db.query(
                TABLE_CALLBACK_EVENTS,
                arrayOf("result_digest", "result_bytes"),
                "root_request_id=? AND phase=? AND generation=?",
                arrayOf(rootRequestId, phase, generation.toString()),
                null, null, null
            ).use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) to cursor.getInt(1) else null
            }
            if (existing != null) {
                db.setTransactionSuccessful()
                return if (existing.first == digest && existing.second == resultBytes) {
                    LedgerTransition.ALREADY_APPLIED
                } else {
                    LedgerTransition.IDENTITY_CONFLICT
                }
            }
            val newestGeneration = scalarLong(
                db,
                "SELECT COALESCE(MAX(generation),0) FROM callback_events WHERE root_request_id=?",
                arrayOf(rootRequestId)
            )
            if (generation <= newestGeneration) return LedgerTransition.REJECTED
            val values = ContentValues().apply {
                put("root_request_id", rootRequestId)
                put("phase", phase)
                put("generation", generation)
                put("result_digest", digest)
                put("result_bytes", resultBytes)
                put("accepted", 1)
                put("created_at", now)
            }
            db.insertOrThrow(TABLE_CALLBACK_EVENTS, null, values)
            db.setTransactionSuccessful()
            LedgerTransition.APPLIED
        } catch (_: Exception) {
            LedgerTransition.STORAGE_ERROR
        } finally {
            if (db.inTransaction()) db.endTransaction()
        }
    }

    @Synchronized
    fun canResumeStagedAttempt(
        requestId: String,
        identityDigest: String,
        generation: Int,
        result: String
    ): Boolean {
        val db = try {
            readableDatabase
        } catch (_: Exception) {
            return false
        }
        return try {
            if (getMeta(db, META_MIGRATION_STATUS) != MIGRATION_COMPLETE) return false
            val root = readRoot(db, requestId) ?: return false
            if (root.identityDigest != identityDigest || root.state != OperationRootState.ACTIVE) return false
            val attempt = readAttempt(db, requestId, generation) ?: return false
            if (attempt.state != SendAttemptState.STAGED_NOT_DISPATCHED ||
                attempt.resultDigest != sha256(result) ||
                attempt.resultBytes != result.toByteArray(Charsets.UTF_8).size
            ) return false
            scalarLong(
                db,
                "SELECT COUNT(*) FROM send_attempts WHERE request_id=? AND state IN (?,?,?)",
                arrayOf(
                    requestId,
                    SendAttemptState.DISPATCH_INTENT.name,
                    SendAttemptState.UNKNOWN.name,
                    SendAttemptState.VERIFIED.name
                )
            ) == 0L
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    fun matchesSavedResult(requestId: String, result: String): Boolean {
        val db = try {
            readableDatabase
        } catch (_: Exception) {
            return false
        }
        val bytes = result.toByteArray(Charsets.UTF_8).size
        if (bytes > MAX_RESULT_BYTES) return false
        val digest = sha256(result)
        return try {
            if (getMeta(db, META_MIGRATION_STATUS) != MIGRATION_COMPLETE) return false
            val root = readRoot(db, requestId) ?: return false
            val attempt = db.query(
                TABLE_ATTEMPTS,
                arrayOf("result_digest", "result_bytes"),
                "request_id=?",
                arrayOf(requestId),
                null, null, "generation DESC", "1"
            ).use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) to cursor.getInt(1) else null
            } ?: return false
            root.resultDigest == digest && root.resultBytes == bytes &&
                attempt.first == digest && attempt.second == bytes
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    fun snapshot(requestId: String): OperationLedgerSnapshot? {
        val db = try {
            readableDatabase
        } catch (_: Exception) {
            return null
        }
        return try {
            val root = readRoot(db, requestId) ?: return null
            val attempt = db.query(
                TABLE_ATTEMPTS,
                arrayOf("generation", "state", "dispatch_intent_at"),
                "request_id=?",
                arrayOf(requestId),
                null, null, "generation DESC", "1"
            ).use { cursor ->
                if (cursor.moveToFirst()) Triple(
                    cursor.getInt(0),
                    SendAttemptState.valueOf(cursor.getString(1)),
                    cursor.getLong(2)
                ) else null
            }
            OperationLedgerSnapshot(
                requestId = requestId,
                identityDigest = root.identityDigest,
                rootState = root.state,
                resultDigest = root.resultDigest,
                resultBytes = root.resultBytes,
                attemptGeneration = attempt?.first,
                attemptState = attempt?.second,
                dispatchIntentAt = attempt?.third?.takeIf { it > 0L }
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Detect an in-flight dispatch whose payload envelope is no longer available.
     * The ledger intentionally stores only payload digests, so callers must fail
     * closed rather than attempt to reconstruct or resend the original bytes.
     */
    @Synchronized
    fun hasActiveDispatchedAttemptWithoutEnvelope(
        recoveredRequestId: String? = null,
        recoveredResult: String? = null,
        recoveredGeneration: Int? = null
    ): Boolean {
        // An ID alone is not proof that the SharedPreferences envelope still
        // represents the latest durable attempt. Exempt only an exact digest/size match.
        val recoveredDigest = recoveredResult?.let(::sha256)
        val recoveredBytes = recoveredResult?.toByteArray(Charsets.UTF_8)?.size
        val db = try {
            readableDatabase
        } catch (_: Exception) {
            return true
        }
        return try {
            if (getMeta(db, META_MIGRATION_STATUS) != MIGRATION_COMPLETE) return true
            db.rawQuery(
                """
                SELECT 1
                FROM operations o
                INNER JOIN send_attempts a ON a.request_id=o.request_id
                WHERE o.state=?
                  AND a.generation=(
                    SELECT MAX(a2.generation) FROM send_attempts a2
                    WHERE a2.request_id=o.request_id
                  )
                  AND a.state IN (?,?)
                  AND NOT (
                    o.request_id=?
                    AND a.generation=?
                    AND a.result_digest=?
                    AND a.result_bytes=?
                  )
                LIMIT 1
                """.trimIndent(),
                arrayOf(
                    OperationRootState.ACTIVE.name,
                    SendAttemptState.DISPATCH_INTENT.name,
                    SendAttemptState.AWAITING_USER_CONFIRMATION.name,
                    recoveredRequestId ?: "",
                    recoveredGeneration?.toString() ?: "-1",
                    recoveredDigest ?: "",
                    recoveredBytes?.toString() ?: "-1"
                )
            ).use { cursor -> cursor.moveToFirst() }
        } catch (_: Exception) {
            // A failed safety query must never admit service work.
            true
        }
    }

    private fun finishAttempt(
        requestId: String,
        generation: Int,
        result: String,
        now: Long,
        attemptState: SendAttemptState,
        rootState: OperationRootState
    ): LedgerTransition {
        val db = try {
            writableDatabase
        } catch (_: Exception) {
            return LedgerTransition.STORAGE_ERROR
        }
        val resultBytes = result.toByteArray(Charsets.UTF_8).size
        if (resultBytes > MAX_RESULT_BYTES) return LedgerTransition.REJECTED
        val digest = sha256(result)
        return try {
            db.beginTransaction()
            val root = readRoot(db, requestId) ?: return LedgerTransition.REJECTED
            val attempt = readAttempt(db, requestId, generation) ?: return LedgerTransition.REJECTED
            if (root.state == rootState &&
                attempt.state == attemptState &&
                attempt.resultDigest == digest &&
                attempt.resultBytes == resultBytes
            ) {
                db.setTransactionSuccessful()
                return LedgerTransition.ALREADY_APPLIED
            }
            if (root.state != OperationRootState.ACTIVE) return LedgerTransition.REJECTED
            val allowedAttemptSource = attempt.state == SendAttemptState.DISPATCH_INTENT ||
                (attemptState == SendAttemptState.UNKNOWN &&
                    attempt.state == SendAttemptState.AWAITING_USER_CONFIRMATION)
            if (!allowedAttemptSource ||
                attempt.resultDigest != digest ||
                attempt.resultBytes != resultBytes
            ) {
                return LedgerTransition.REJECTED
            }
            val attemptValues = ContentValues().apply {
                put("state", attemptState.name)
                put("updated_at", now)
            }
            db.update(
                TABLE_ATTEMPTS, attemptValues,
                "request_id=? AND generation=? AND state=? AND result_digest=?",
                arrayOf(requestId, generation.toString(), attempt.state.name, digest)
            )
            val rootValues = ContentValues().apply {
                put("state", rootState.name)
                put("updated_at", now)
            }
            db.update(
                TABLE_OPERATIONS, rootValues,
                "request_id=? AND state=?",
                arrayOf(requestId, OperationRootState.ACTIVE.name)
            )
            db.setTransactionSuccessful()
            LedgerTransition.APPLIED
        } catch (_: Exception) {
            LedgerTransition.STORAGE_ERROR
        } finally {
            if (db.inTransaction()) db.endTransaction()
        }
    }

    private data class RootRow(
        val identityDigest: String,
        val state: OperationRootState,
        val resultDigest: String?,
        val resultBytes: Int
    )

    private data class AttemptRow(
        val state: SendAttemptState,
        val resultDigest: String,
        val resultBytes: Int
    )

    private fun readRoot(db: SQLiteDatabase, requestId: String): RootRow? =
        db.query(
            TABLE_OPERATIONS,
            arrayOf("identity_digest", "state", "result_digest", "result_bytes"),
            "request_id=?",
            arrayOf(requestId),
            null, null, null
        ).use { cursor ->
            if (!cursor.moveToFirst()) null else RootRow(
                identityDigest = cursor.getString(0),
                state = OperationRootState.valueOf(cursor.getString(1)),
                resultDigest = cursor.getString(2),
                resultBytes = cursor.getInt(3)
            )
        }

    private fun readAttempt(db: SQLiteDatabase, requestId: String, generation: Int): AttemptRow? =
        db.query(
            TABLE_ATTEMPTS,
            arrayOf("state", "result_digest", "result_bytes"),
            "request_id=? AND generation=?",
            arrayOf(requestId, generation.toString()),
            null, null, null
        ).use { cursor ->
            if (!cursor.moveToFirst()) null else AttemptRow(
                state = SendAttemptState.valueOf(cursor.getString(0)),
                resultDigest = cursor.getString(1),
                resultBytes = cursor.getInt(2)
            )
        }

    private fun insertLegacyRoot(
        db: SQLiteDatabase,
        requestId: String,
        toolName: String,
        operationType: String,
        state: OperationRootState,
        now: Long,
        identityBytes: Int
    ) {
        val values = ContentValues().apply {
            put("request_id", requestId)
            put("identity_digest", LEGACY_UNVERIFIED_DIGEST)
            put("identity_schema", 0)
            put("origin", "LEGACY")
            put("operation_type", operationType)
            put("tool_name", toolName)
            putNull("target_id")
            putNull("semantic_reference")
            put("state", state.name)
            putNull("result_digest")
            put("result_bytes", 0)
            put("identity_bytes", identityBytes)
            put("created_at", now)
            put("updated_at", now)
        }
        db.insertOrThrow(TABLE_OPERATIONS, null, values)
    }

    private fun setMigrationBlocked(db: SQLiteDatabase, reason: String, now: Long) {
        try {
            db.beginTransaction()
            putMeta(db, META_MIGRATION_STATUS, MIGRATION_BLOCKED)
            putMeta(db, META_MIGRATION_ERROR, reason)
            putMeta(db, META_MIGRATION_BLOCKED_AT, now.toString())
            db.setTransactionSuccessful()
        } catch (_: Exception) {
            // Bootstrap still returns false. A failed diagnostic write must not
            // turn malformed legacy state into an admitted operation.
        } finally {
            if (db.inTransaction()) db.endTransaction()
        }
    }

    private fun getMeta(db: SQLiteDatabase, key: String): String? =
        db.query(
            TABLE_META,
            arrayOf("meta_value"),
            "meta_key=?",
            arrayOf(key),
            null, null, null
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }

    private fun putMeta(db: SQLiteDatabase, key: String, value: String) {
        val values = ContentValues().apply {
            put("meta_key", key)
            put("meta_value", value)
        }
        db.insertWithOnConflict(TABLE_META, null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun scalarLong(
        db: SQLiteDatabase,
        sql: String,
        args: Array<String>? = null
    ): Long = db.rawQuery(sql, args).use { cursor ->
        if (cursor.moveToFirst()) cursor.getLong(0) else 0L
    }

    private fun identityByteCount(identity: OperationIdentity): Int =
        identityByteCount(
            identity.requestId,
            identity.origin.wireValue + identity.operationType + identity.toolName +
                identity.targetId.orEmpty() + identity.semanticReference.orEmpty()
        )

    private fun identityByteCount(requestId: String, metadata: String): Int =
        requestId.toByteArray(Charsets.UTF_8).size +
            metadata.toByteArray(Charsets.UTF_8).size + IDENTITY_ROW_OVERHEAD_BYTES

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xff) }

    companion object {
        private const val DATABASE_NAME = "odin_operation_ledger.db"
        private const val DATABASE_VERSION = 4
        private const val TABLE_OPERATIONS = "operations"
        private const val TABLE_ATTEMPTS = "send_attempts"
        private const val TABLE_CALLBACK_EVENTS = "callback_events"
        private const val TABLE_META = "ledger_meta"
        private const val META_MIGRATION_STATUS = "legacy_migration_status"
        private const val META_MIGRATION_COMPLETED_AT = "legacy_migration_completed_at"
        private const val META_MIGRATION_ERROR = "legacy_migration_error"
        private const val META_STATE_SCHEMA_VERSION = "operation_state_schema_version"
        private const val STATE_SCHEMA_VERSION = 4
        private const val USER_ATTESTED_DELIVERY_EVENT = "USER_ATTESTED_DELIVERY"
        private const val META_MIGRATION_BLOCKED_AT = "legacy_migration_blocked_at"
        private const val MIGRATION_PENDING = "PENDING"
        private const val MIGRATION_COMPLETE = "COMPLETE"
        private const val MIGRATION_BLOCKED = "BLOCKED"
        private const val LEGACY_UNVERIFIED_DIGEST = "LEGACY_UNVERIFIED"
        private const val MAX_PERMANENT_IDENTITIES = 4096
        private const val MAX_IDENTITY_BYTES = 1_048_576L
        private const val MAX_UNRESOLVED_ROOTS = 64
        private const val MAX_RESULT_BYTES = 32_768
        private const val MAX_LEGACY_HISTORY_BYTES = 65_536
        private const val IDENTITY_ROW_OVERHEAD_BYTES = 96
        private val REQUEST_ID_PATTERN = Regex("[A-Za-z0-9_-]{1,64}")
        private val CALLBACK_TOKEN_PATTERN = Regex("[A-Z0-9_]{1,40}")
        private val LEGACY_PENDING_STAGES = setOf(
            "WAITING_NEW_CHAT", "CONTEXT_TRANSFORM_PREPARED",
            "SETTING_DRAFT", "DRAFT_SET", "BLOCKED_USER_DRAFT", "SEND_ATTEMPTED",
            "QUARANTINED_UNKNOWN"
        )
    }
}
