package org.hermes.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OperationIdentityTest {
    private fun marker(
        requestId: String = "request-1",
        targetId: String? = "pending-1"
    ) = OperationIdentity(
        requestId = requestId,
        origin = OperationOrigin.MARKER,
        operationType = "MARKER_ACTION",
        toolName = "DEVICE_TIME",
        targetId = targetId
    )

    @Test
    fun digestIsStableSha256Hex() {
        val digest = marker().digestHex()
        assertEquals(64, digest.length)
        assertTrue(digest.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals(digest, marker().digestHex())
        assertEquals(
            "1582cc3be53b282beb5734f2c4b7c9edab8a0aa437acc3728eac7390229e4828",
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
    fun nullableTargetIsDistinctFromEmptyTarget() {
        assertNotEquals(marker(targetId = null).digestHex(), marker(targetId = "").digestHex())
    }

    @Test
    fun semanticIdentityChangesDigest() {
        val baseline = marker().digestHex()
        assertNotEquals(baseline, marker(targetId = "pending-2").digestHex())
        assertNotEquals(
            baseline,
            marker().copy(toolName = "DEVICE_STATUS").digestHex()
        )
        assertThrows(IllegalArgumentException::class.java) {
            marker().copy(operationType = "CONTEXT_RESUME")
        }
        assertThrows(IllegalArgumentException::class.java) {
            marker().copy(origin = OperationOrigin.CONTEXT_HANDOFF)
        }
        assertNotEquals(
            baseline,
            marker().copy(semanticReference = "generation-2:snapshot-sha256").digestHex()
        )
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
            toolName = "HEARTBEAT"
        )
        assertEquals(64, heartbeat.digestHex().length)
        assertThrows(IllegalArgumentException::class.java) {
            heartbeat.copy(toolName = "DEVICE_TIME")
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
            marker().copy(targetId = "invalid target")
        }
        assertThrows(IllegalArgumentException::class.java) {
            marker().copy(semanticReference = "x".repeat(513))
        }
    }
}
