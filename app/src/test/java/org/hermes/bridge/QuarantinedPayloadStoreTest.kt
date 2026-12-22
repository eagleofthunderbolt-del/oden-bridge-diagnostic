package org.hermes.bridge

import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class QuarantinedPayloadStoreTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val prefs = context.getSharedPreferences("quarantine_payload_store_test", Context.MODE_PRIVATE)
    private val databaseName = "quarantine_payload_tombstone.db"

    @After
    fun cleanUp() {
        prefs.edit().clear().commit()
        context.deleteDatabase(databaseName)
    }

    @Test
    fun archiveIsExactIdempotentAndNeverChangesReplayIdentity() {
        val store = QuarantinedPayloadStore(prefs)
        val result = "ODIN_RESULT id=uncertain-1 tool=DEVICE_TIME\nThe saved result."
        assertEquals(QuarantineArchiveResult.STORED, store.archive("uncertain-1", result))
        assertEquals(QuarantineArchiveResult.ALREADY_STORED, store.archive("uncertain-1", result))
        assertEquals(QuarantineArchiveResult.IDENTITY_CONFLICT,
            store.archive("uncertain-1", result + " changed"))
        assertEquals(result, store.read("uncertain-1"))
        assertEquals(result.toByteArray(Charsets.UTF_8).size, store.totalBytes())
        assertEquals(1, store.list().size)
    }

    @Test
    fun capacityExhaustionDoesNotEvictOrOverwriteExistingPayloads() {
        val store = QuarantinedPayloadStore(prefs, maxEntries = 1, maxBytes = 1024)
        val first = "ODIN_RESULT id=first"
        assertEquals(QuarantineArchiveResult.STORED, store.archive("first", first))
        assertEquals(
            QuarantineArchiveResult.CAPACITY_EXCEEDED,
            store.archive("second", "ODIN_RESULT id=second")
        )
        assertEquals(setOf("first"), prefs.getStringSet(QuarantinedPayloadStore.KEY_IDS, emptySet()))
        assertEquals(first, store.read("first"))
        assertNull(store.read("second"))
    }

    @Test
    fun byteLimitIsEnforcedWithoutPartialArchive() {
        val store = QuarantinedPayloadStore(prefs, maxEntries = 10, maxBytes = 8)
        assertEquals(
            QuarantineArchiveResult.CAPACITY_EXCEEDED,
            store.archive("too-large-for-archive", "0123456789")
        )
        assertTrue(store.list().isEmpty())
        assertEquals(0, store.totalBytes())
    }

    @Test
    fun explicitExportDeletionRemovesPayloadButLeavesSeparateTombstoneUntouched() {
        val store = QuarantinedPayloadStore(prefs)
        val result = "ODIN_RESULT id=export-1"
        assertEquals(QuarantineArchiveResult.STORED, store.archive("export-1", result))
        assertFalse(store.deleteAfterExport("export-1"))
        assertTrue(store.markExported("export-1"))
        assertFalse(store.deleteAfterExport("export-1"))
        assertTrue(store.markAcknowledged("export-1"))
        assertTrue(store.deleteAfterExport("export-1"))
        assertFalse(store.deleteAfterExport("export-1"))
        assertNull(store.read("export-1"))
        assertTrue(store.list().isEmpty())
        // The archive has no API capable of deleting the independent SQLite ledger.
    }

    @Test
    fun deletingExportedPayloadNeverDeletesPermanentUnknownReplayTombstone() {
        val ledger = OperationLedger(context, databaseName)
        assertTrue(ledger.bootstrapLegacyState("", "", null, 1L))
        val identity = OperationIdentity(
            requestId = "unknown-export-1",
            origin = OperationOrigin.MARKER,
            operationType = "MARKER_ACTION",
            toolName = "DEVICE_TIME"
        )
        val result = "ODIN_RESULT id=unknown-export-1 tool=DEVICE_TIME"
        assertEquals(LedgerAdmission.CREATED, ledger.reserveOperation(identity, 2L))
        assertEquals(LedgerTransition.APPLIED, ledger.stageInitialAttempt(identity, result, 3L))
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.beginDispatch(identity.requestId, identity.digestHex(), 1, result, 4L)
        )
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.markUnknown(identity.requestId, 1, result, 5L)
        )

        val store = QuarantinedPayloadStore(prefs)
        assertEquals(QuarantineArchiveResult.STORED, store.archive(identity.requestId, result))
        assertTrue(store.markExported(identity.requestId))
        val unknown = ledger.snapshot(identity.requestId)!!
        assertEquals(
            LedgerTransition.APPLIED,
            ledger.acknowledgeUnknown(identity.requestId, unknown.identityDigest, 6L)
        )
        assertTrue(store.markAcknowledged(identity.requestId))
        assertTrue(store.deleteAfterExport(identity.requestId))
        assertNull(store.read(identity.requestId))

        assertEquals(
            LedgerAdmission.ALREADY_EXISTS,
            ledger.reserveOperation(identity, 7L)
        )
        assertFalse(ledger.canResumeStagedAttempt(
            identity.requestId, identity.digestHex(), 1, result
        ))
        assertEquals(
            OperationRootState.UNKNOWN_ACKNOWLEDGED,
            ledger.snapshot(identity.requestId)?.rootState
        )
        ledger.close()
    }

    @Test
    fun archiveDigestMetadataMustMatchAndCanOnlyBeReboundFromExactBytes() {
        val store = QuarantinedPayloadStore(prefs)
        val result = "ledger-bound-result"
        assertEquals(QuarantineArchiveResult.STORED, store.archive("digest-bound", result))
        prefs.edit()
            .putString("quarantined_payload_digest_digest-bound", "0".repeat(64))
            .commit()
        assertTrue(store.hasIntegrityError())
        assertFalse(store.list().single().integrityValid)
        assertFalse(store.markExported("digest-bound"))
        assertFalse(store.bindExpectedLedgerResult(
            "digest-bound", sha256Utf8Hex(result + " different"),
            result.toByteArray(Charsets.UTF_8).size
        ))
        assertTrue(store.bindExpectedLedgerResult(
            "digest-bound", sha256Utf8Hex(result),
            result.toByteArray(Charsets.UTF_8).size
        ))
        assertFalse(store.hasIntegrityError())
        assertTrue(store.list().single().integrityValid)
        assertTrue(store.markExported("digest-bound"))
    }

    @Test
    fun indexedMissingPayloadRemainsVisibleAsIntegrityError() {
        prefs.edit()
            .putStringSet(QuarantinedPayloadStore.KEY_IDS, setOf("orphan-index"))
            .commit()
        val store = QuarantinedPayloadStore(prefs)
        assertTrue(store.hasIntegrityError())
        assertEquals(1, store.list().size)
        assertNull(store.list().single().result)
        assertEquals(QuarantineArchiveResult.STORAGE_ERROR,
            store.archive("orphan-index", "active-authoritative"))
    }

    @Test
    fun malformedArchiveIndexIsReportedAsIntegrityError() {
        prefs.edit()
            .putStringSet(QuarantinedPayloadStore.KEY_IDS, setOf("bad|id"))
            .commit()
        val store = QuarantinedPayloadStore(prefs)
        assertTrue(store.hasIntegrityError())
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun compareDeleteRemovesOnlyMismatchedArchiveAndPreservesActiveBytes() {
        val store = QuarantinedPayloadStore(prefs)
        val active = "ledger-matching-active-result"
        val corrupt = "different-corrupt-archive"
        assertEquals(QuarantineArchiveResult.STORED, store.archive("repair-active-wins", corrupt))
        assertTrue(prefs.edit().putString("pending_action_result", active).commit())

        assertTrue(store.deleteConflictingPayloadIfUnchanged(
            "repair-active-wins", corrupt, active
        ))
        assertEquals(active, prefs.getString("pending_action_result", null))
        assertNull(store.read("repair-active-wins"))
        assertNull(prefs.getString("quarantined_payload_digest_repair-active-wins", null))
        assertFalse(prefs.contains("quarantined_payload_bytes_repair-active-wins"))
    }

    @Test
    fun compareDeleteRejectsMatchingArchiveOrChangedArchiveBytes() {
        val store = QuarantinedPayloadStore(prefs)
        val exact = "exact-ledger-result"
        assertEquals(QuarantineArchiveResult.STORED, store.archive("repair-exact", exact))
        assertFalse(store.deleteConflictingPayloadIfUnchanged("repair-exact", exact, exact))
        assertEquals(exact, store.read("repair-exact"))

        assertFalse(store.deleteConflictingPayloadIfUnchanged(
            "repair-exact", "stale-observed-bytes", "active-authoritative"
        ))
        assertEquals(exact, store.read("repair-exact"))
    }

    @Test
    fun missingPayloadIndexCanBeRepairedWithoutTouchingActiveCopy() {
        prefs.edit()
            .putStringSet(QuarantinedPayloadStore.KEY_IDS, setOf("repair-orphan"))
            .putString("pending_action_result", "verified-active")
            .commit()
        val store = QuarantinedPayloadStore(prefs)
        assertTrue(store.deleteConflictingPayloadIfUnchanged(
            "repair-orphan", null, "verified-active"
        ))
        assertEquals("verified-active", prefs.getString("pending_action_result", null))
        assertFalse(store.hasIntegrityError())
        assertEquals(QuarantineArchiveResult.STORED,
            store.archive("repair-orphan", "verified-active"))
    }

    @Test
    fun crashAfterDiscardCanRearchiveFromStillRetainedActiveBytes() {
        val store = QuarantinedPayloadStore(prefs)
        val active = "durable-active-result"
        assertTrue(prefs.edit().putString("pending_action_result", active).commit())
        assertEquals(QuarantineArchiveResult.STORED,
            store.archive("crash-rearchive", "corrupt-old-copy"))
        assertTrue(store.deleteConflictingPayloadIfUnchanged(
            "crash-rearchive", "corrupt-old-copy", active
        ))

        // Simulate process death here: the active result remains the recovery source.
        assertEquals(active, prefs.getString("pending_action_result", null))
        assertEquals(QuarantineArchiveResult.STORED, store.archive("crash-rearchive", active))
        assertEquals(active, store.read("crash-rearchive"))
    }

    @Test
    fun archiveAcknowledgementRequiresPriorCopy() {
        val store = QuarantinedPayloadStore(prefs)
        assertEquals(QuarantineArchiveResult.STORED, store.archive("ack-before-copy", "result"))
        assertFalse(store.markAcknowledged("ack-before-copy"))
        assertFalse(store.deleteAfterExport("ack-before-copy"))
        assertTrue(store.markExported("ack-before-copy"))
        assertTrue(store.markAcknowledged("ack-before-copy"))
        assertTrue(store.list().single().acknowledged)
    }

    @Test
    fun archiveSurvivesSharedPreferencesReopen() {
        val store = QuarantinedPayloadStore(prefs)
        val result = "ODIN_RESULT id=reopen-1"
        assertEquals(QuarantineArchiveResult.STORED, store.archive("reopen-1", result))
        val reopened = QuarantinedPayloadStore(
            context.getSharedPreferences("quarantine_payload_store_test", Context.MODE_PRIVATE)
        )
        assertEquals(result, reopened.read("reopen-1"))
    }
}
