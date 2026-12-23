package org.hermes.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OperationIdentityTest {
    private fun marker(requestId: String = "request-1") = OperationIdentity(
        requestId = requestId,
        origin = OperationOrigin.MARKER,
        operationType = "MARKER_ACTION",
        toolName = "DEVICE_TIME"
    )

    private fun recovery(targetId: String, requestId: String = "recovery-1") = OperationIdentity(
        requestId = requestId,
        origin = OperationOrigin.MARKER,
        operationType = "RECOVERY_COMMAND",
        toolName = "CONFIRM_NOT_SENT",
        targetId = targetId
    )

    @Test
    fun digestIsStableSha256Hex() {
        val digest = marker().digestHex()
        assertEquals(64, digest.length)
        assertTrue(digest.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals(digest, marker().digestHex())
        assertEquals(
            "dcae5ce0ffd16f41872e099bfa1c8756591fe045499b8d7d14f34d80a00d7f38",
            digest
        )
    }

    @Test
    fun requestIdIsPrimaryKeyAndExcludedFromSemanticDigest() {
        assertEquals(
            marker(requestId = "request-1").digestHex(),
            marker(requestId = "request-2").digestHex()
        )
    }

    @Test
    fun nullableEncodingDistinguishesNullFromEmpty() {
        fun encode(value: String?): ByteArray {
            val bytes = java.io.ByteArrayOutputStream()
            java.io.DataOutputStream(bytes).use { it.writeNullableUtf8(value) }
            return bytes.toByteArray()
        }
        assertNotEquals(encode(null).toList(), encode("").toList())
    }

    @Test
    fun semanticIdentityChangesDigest() {
        val baseline = marker().digestHex()
        assertNotEquals(baseline, marker().copy(toolName = "DEVICE_STATUS").digestHex())
        assertNotEquals(recovery("pending-1").digestHex(), recovery("pending-2").digestHex())
        assertThrows(IllegalArgumentException::class.java) {
            marker().copy(operationType = "CONTEXT_RESUME")
        }
        assertThrows(IllegalArgumentException::class.java) {
            marker().copy(origin = OperationOrigin.CONTEXT_HANDOFF)
        }
        assertThrows(IllegalArgumentException::class.java) {
            marker().copy(semanticReference = "generation-2:snapshot-sha256")
        }
    }

    @Test
    fun contextResumeRequiresItsRegisteredOriginAndSnapshotReference() {
        val contextIdentity = OperationIdentity(
            requestId = "context-1",
            origin = OperationOrigin.CONTEXT_HANDOFF,
            operationType = "CONTEXT_RESUME",
            toolName = "CONTEXT_RESUME",
            semanticReference = "generation:1:snapshot-sha256"
        )
        assertEquals(64, contextIdentity.digestHex().length)
        assertThrows(IllegalArgumentException::class.java) {
            contextIdentity.copy(semanticReference = null)
        }
    }

    @Test
    fun heartbeatIdentityUsesItsOwnRegisteredNamespace() {
        val heartbeat = OperationIdentity(
            requestId = "heartbeat-1",
            origin = OperationOrigin.HEARTBEAT,
            operationType = "HEARTBEAT",
            toolName = "HEARTBEAT",
            semanticReference = "due-slot:123"
        )
        assertEquals(64, heartbeat.digestHex().length)
        assertThrows(IllegalArgumentException::class.java) {
            heartbeat.copy(toolName = "DEVICE_TIME")
        }
    }

    @Test
    fun heartbeatDueSlotIsStableAcrossRetriesAndDistinctAcrossIntervals() {
        val first = OperationIdentity(
            requestId = "heartbeat-1000",
            origin = OperationOrigin.HEARTBEAT,
            operationType = "HEARTBEAT",
            toolName = "HEARTBEAT",
            semanticReference = "due-slot:1000"
        )
        val retry = first.copy()
        val next = OperationIdentity(
            requestId = "heartbeat-2000",
            origin = OperationOrigin.HEARTBEAT,
            operationType = "HEARTBEAT",
            toolName = "HEARTBEAT",
            semanticReference = "due-slot:2000"
        )
        assertEquals(first.digestHex(), retry.digestHex())
        assertNotEquals(first.digestHex(), next.digestHex())
    }

    @Test
    fun postUpdateReportHeaderMustMatchExpectedRequestIdExactly() {
        val expected = "post-report-1"
        val exact = "ODIN_RESULT id=$expected tool=UPDATE_SELF_POST"
        assertTrue(isPostUpdateReportHeader(expected, exact, expected))
        assertFalse(isPostUpdateReportHeader(expected, exact + " altered", expected))
        assertTrue(isPostUpdateReportIdentityMismatch(expected, exact + " altered", expected))
        assertTrue(isPostUpdateReportIdentityMismatch(expected, exact + " extra", null))
        assertFalse(isPostUpdateReportHeader("other-id", exact, expected))
        assertTrue(isPostUpdateReportIdentityMismatch("other-id", exact, expected))
        assertTrue(isPostUpdateReportHeader(expected, exact, null))
        assertFalse(isPostUpdateReportIdentityMismatch(expected, exact, null))
    }

    @Test
    fun updaterPostInstallReportIsAChildIdentityBoundToItsParent() {
        val child = OperationIdentity(
            requestId = "update-1_post",
            origin = OperationOrigin.UPDATER,
            operationType = "UPDATE_REPORT",
            toolName = "UPDATE_SELF_POST",
            semanticReference = "parent:update-1:" + "a".repeat(64)
        )
        assertEquals(64, child.digestHex().length)
        assertNotEquals(
            child.digestHex(),
            child.copy(semanticReference = "parent:update-2:" + "a".repeat(64)).digestHex()
        )
        assertThrows(IllegalArgumentException::class.java) {
            child.copy(origin = OperationOrigin.MARKER)
        }
        assertThrows(IllegalArgumentException::class.java) {
            child.copy(toolName = "UPDATE_SELF")
        }
    }

    @Test
    fun postUpdateReportHasSeparateChildIdentityBoundToParentDigest() {
        val parentDigest = OperationIdentity(
            requestId = "update-parent-1",
            origin = OperationOrigin.MARKER,
            operationType = "MARKER_ACTION",
            toolName = "UPDATE_SELF"
        ).digestHex()
        val child = OperationIdentity(
            requestId = "update-parent-1_post",
            origin = OperationOrigin.UPDATER,
            operationType = "UPDATE_REPORT",
            toolName = "UPDATE_SELF_POST",
            semanticReference = "parent:update-parent-1:$parentDigest"
        )
        assertEquals(64, child.digestHex().length)
        assertThrows(IllegalArgumentException::class.java) {
            child.copy(semanticReference = "parent:update-parent-1")
        }
        assertThrows(IllegalArgumentException::class.java) {
            child.copy(toolName = "UPDATE_SELF")
        }
    }

    @Test
    fun schemaVersionChangesDigest() {
        assertNotEquals(
            marker().digestHex(),
            marker().copy(schemaVersion = 2).digestHex()
        )
    }

    @Test
    fun invalidRequestIdAndIncompleteIdentityAreRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            marker(requestId = "bad request id")
        }
        assertThrows(IllegalArgumentException::class.java) {
            marker().copy(operationType = " ")
        }
        assertThrows(IllegalArgumentException::class.java) {
            marker().copy(schemaVersion = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            marker().copy(toolName = "device-time")
        }
        assertThrows(IllegalArgumentException::class.java) {
            recovery("invalid target")
        }
        assertThrows(IllegalArgumentException::class.java) {
            OperationIdentity(
                requestId = "context-long",
                origin = OperationOrigin.CONTEXT_HANDOFF,
                operationType = "CONTEXT_RESUME",
                toolName = "CONTEXT_RESUME",
                semanticReference = "x".repeat(513)
            )
        }
    }
}
