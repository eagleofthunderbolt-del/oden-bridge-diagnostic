package org.hermes.bridge

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest

/**
 * Stable producer namespace for operations entering the shared pending/send pipeline.
 *
 * Callback phases are deliberately not origins: an UPDATE_SELF callback continues
 * the marker operation that created it, and a context handoff that transfers an
 * existing result preserves that result's original identity.
 */
internal enum class OperationOrigin(val wireValue: String) {
    MARKER("marker"),
    HEARTBEAT("heartbeat"),
    CONTEXT_HANDOFF("context_handoff"),
    UPDATER("updater")
}

/**
 * Immutable semantic identity for one operation root.
 *
 * requestId is the primary key and is intentionally excluded from the digest.
 * Nullable fields are encoded with a presence byte, so null and empty are distinct.
 * All strings are UTF-8 length-prefixed to avoid delimiter ambiguity.
 */
internal data class OperationIdentity(
    val requestId: String,
    val origin: OperationOrigin,
    val operationType: String,
    val toolName: String,
    val targetId: String? = null,
    val semanticReference: String? = null,
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION
) {
    init {
        require(REQUEST_ID_PATTERN.matches(requestId)) { "Invalid operation request ID" }
        require(STABLE_TOKEN_PATTERN.matches(operationType)) { "Invalid operation type" }
        require(STABLE_TOKEN_PATTERN.matches(toolName)) { "Invalid tool name" }
        require(targetId == null || targetId.isEmpty() || REQUEST_ID_PATTERN.matches(targetId)) {
            "Invalid target ID"
        }
        require(semanticReference == null || semanticReference.toByteArray(Charsets.UTF_8).size <= MAX_REFERENCE_BYTES) {
            "Semantic reference exceeds its byte limit"
        }
        require(schemaVersion > 0) { "Identity schema version must be positive" }
        val validPair = when (origin) {
            OperationOrigin.MARKER -> when (operationType) {
                "MARKER_ACTION" -> toolName in OdinTool.values()
                    .filter { it != OdinTool.CONFIRM_NOT_SENT }.map { it.name }
                    .toSet() && targetId == null && semanticReference == null
                "RECOVERY_COMMAND" -> toolName == OdinTool.CONFIRM_NOT_SENT.name &&
                    targetId != null && targetId.isNotEmpty() && semanticReference == null
                else -> false
            }
            OperationOrigin.HEARTBEAT ->
                operationType == "HEARTBEAT" && toolName == "HEARTBEAT" &&
                    targetId == null && semanticReference?.matches(HEARTBEAT_REFERENCE_PATTERN) == true
            OperationOrigin.UPDATER ->
                operationType == "UPDATE_REPORT" && toolName == "UPDATE_SELF_POST" &&
                    targetId == null && semanticReference?.matches(UPDATER_PARENT_PATTERN) == true
            OperationOrigin.CONTEXT_HANDOFF ->
                operationType == "CONTEXT_RESUME" && toolName == "CONTEXT_RESUME" &&
                    targetId == null && !semanticReference.isNullOrBlank()
        }
        require(validPair) { "Operation origin/type/tool pairing is not registered" }
    }

    fun digestHex(): String {
        val encoded = ByteArrayOutputStream().use { bytes ->
            DataOutputStream(bytes).use { output ->
                output.write(DOMAIN_SEPARATOR)
                output.writeInt(schemaVersion)
                output.writeUtf8(origin.wireValue)
                output.writeUtf8(operationType)
                output.writeUtf8(toolName)
                output.writeNullableUtf8(targetId)
                output.writeNullableUtf8(semanticReference)
            }
            bytes.toByteArray()
        }
        return MessageDigest.getInstance("SHA-256")
            .digest(encoded)
            .joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }

    private companion object {
        const val CURRENT_SCHEMA_VERSION = 1
        const val MAX_REFERENCE_BYTES = 512
        val REQUEST_ID_PATTERN = Regex("[A-Za-z0-9_-]{1,64}")
        val STABLE_TOKEN_PATTERN = Regex("[A-Z0-9_]{1,40}")
        val HEARTBEAT_REFERENCE_PATTERN = Regex("due-slot:[0-9]{1,20}")
        val UPDATER_PARENT_PATTERN = Regex("parent:[A-Za-z0-9_-]{1,64}:[a-f0-9]{64}")
        val DOMAIN_SEPARATOR = "ODIN_OPERATION_IDENTITY".toByteArray(Charsets.US_ASCII)
    }
}

private fun DataOutputStream.writeUtf8(value: String) {
    val bytes = value.toByteArray(Charsets.UTF_8)
    writeInt(bytes.size)
    write(bytes)
}

internal fun DataOutputStream.writeNullableUtf8(value: String?) {
    writeBoolean(value != null)
    if (value != null) writeUtf8(value)
}


internal fun sha256Utf8Hex(value: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xff) }

internal fun isPostUpdateReportHeader(
    requestId: String,
    firstLine: String,
    expectedPostReportId: String?
): Boolean {
    val exactHeader = firstLine == "ODIN_RESULT id=$requestId tool=UPDATE_SELF_POST"
    return exactHeader && (expectedPostReportId == null || expectedPostReportId == requestId)
}

internal fun isPostUpdateReportIdentityMismatch(
    requestId: String,
    firstLine: String,
    expectedPostReportId: String?
): Boolean {
    val exactHeader = firstLine == "ODIN_RESULT id=$requestId tool=UPDATE_SELF_POST"
    return (expectedPostReportId == requestId && !exactHeader) ||
        (exactHeader && expectedPostReportId != null && expectedPostReportId != requestId) ||
        (firstLine.contains("tool=UPDATE_SELF_POST") && !exactHeader)
}
