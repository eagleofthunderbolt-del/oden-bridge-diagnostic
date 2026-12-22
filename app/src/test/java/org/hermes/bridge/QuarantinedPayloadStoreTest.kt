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

    @After
    fun cleanUp() {
        prefs.edit().clear().commit()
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
        assertTrue(store.deleteAfterExport("export-1"))
        assertFalse(store.deleteAfterExport("export-1"))
        assertNull(store.read("export-1"))
        assertTrue(store.list().isEmpty())
        // The archive has no API capable of deleting the independent SQLite ledger.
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
