package org.hermes.bridge

import android.content.SharedPreferences

internal enum class QuarantineArchiveResult {
    STORED,
    ALREADY_STORED,
    IDENTITY_CONFLICT,
    CAPACITY_EXCEEDED,
    INVALID_INPUT,
    STORAGE_ERROR
}

internal data class QuarantinedPayload(
    val requestId: String,
    val result: String?,
    val byteLength: Int,
    val exported: Boolean,
    val acknowledged: Boolean,
    val expectedDigest: String?,
    val expectedByteLength: Int?,
    val integrityValid: Boolean
)

/**
 * User-recoverable, app-private archive for uncertain operation results.
 *
 * This archive never participates in send scheduling. Entries are not evicted:
 * when either hard cap is reached, callers must retain the active pending slot.
 * Deleting an exported payload never deletes its permanent SQLite replay tombstone.
 */
internal class QuarantinedPayloadStore(
    private val preferences: SharedPreferences,
    private val maxEntries: Int = MAX_ENTRIES,
    private val maxBytes: Int = MAX_TOTAL_BYTES
) {
    init {
        require(maxEntries > 0)
        require(maxBytes > 0)
    }

    @Synchronized
    fun archive(
        requestId: String,
        result: String,
        expectedDigest: String = sha256Utf8Hex(result),
        expectedByteLength: Int = result.toByteArray(Charsets.UTF_8).size
    ): QuarantineArchiveResult {
        if (!REQUEST_ID_PATTERN.matches(requestId)) return QuarantineArchiveResult.INVALID_INPUT
        val bytes = result.toByteArray(Charsets.UTF_8).size
        if (expectedDigest != sha256Utf8Hex(result) || expectedByteLength != bytes) {
            return QuarantineArchiveResult.INVALID_INPUT
        }
        if (result.isBlank() || bytes > MAX_RESULT_BYTES) return QuarantineArchiveResult.INVALID_INPUT

        return try {
            val ids = storedIds()
            val key = payloadKey(requestId)
            val existing = preferences.getString(key, null)
            if (existing != null) {
                if (requestId !in ids || existing != result) {
                    return QuarantineArchiveResult.IDENTITY_CONFLICT
                }
                val storedDigest = preferences.getString(digestKey(requestId), null)
                val storedBytes = preferences.getInt(byteLengthKey(requestId), -1)
                if (storedDigest != expectedDigest || storedBytes != expectedByteLength) {
                    val rebound = preferences.edit()
                        .putString(digestKey(requestId), expectedDigest)
                        .putInt(byteLengthKey(requestId), expectedByteLength)
                        .commit()
                    return if (rebound) QuarantineArchiveResult.ALREADY_STORED
                    else QuarantineArchiveResult.STORAGE_ERROR
                }
                return QuarantineArchiveResult.ALREADY_STORED
            }
            if (requestId in ids) return QuarantineArchiveResult.STORAGE_ERROR

            var totalBytes = 0
            for (id in ids) {
                val payload = preferences.getString(payloadKey(id), null)
                    ?: return QuarantineArchiveResult.STORAGE_ERROR
                totalBytes += payload.toByteArray(Charsets.UTF_8).size
            }
            if (ids.size >= maxEntries || totalBytes + bytes > maxBytes) {
                return QuarantineArchiveResult.CAPACITY_EXCEEDED
            }

            val updatedIds = ids.toMutableSet().apply { add(requestId) }
            val committed = preferences.edit()
                .putString(key, result)
                .putString(digestKey(requestId), expectedDigest)
                .putInt(byteLengthKey(requestId), expectedByteLength)
                .putStringSet(KEY_IDS, updatedIds)
                .commit()
            if (committed) QuarantineArchiveResult.STORED else QuarantineArchiveResult.STORAGE_ERROR
        } catch (_: Exception) {
            QuarantineArchiveResult.STORAGE_ERROR
        }
    }

    @Synchronized
    fun list(): List<QuarantinedPayload> = try {
        storedIds().sorted().map { id ->
            val result = preferences.getString(payloadKey(id), null)
            val actualBytes = result?.toByteArray(Charsets.UTF_8)?.size ?: 0
            val expectedDigest = preferences.getString(digestKey(id), null)
            val expectedBytes = if (preferences.contains(byteLengthKey(id))) {
                preferences.getInt(byteLengthKey(id), -1)
            } else null
            QuarantinedPayload(
                requestId = id,
                result = result,
                byteLength = actualBytes,
                exported = preferences.getBoolean(exportedKey(id), false),
                acknowledged = preferences.getBoolean(acknowledgedKey(id), false),
                expectedDigest = expectedDigest,
                expectedByteLength = expectedBytes,
                integrityValid = result != null &&
                    expectedDigest == sha256Utf8Hex(result) && expectedBytes == actualBytes
            )
        }
    } catch (_: Exception) {
        emptyList()
    }

    @Synchronized
    fun read(requestId: String): String? {
        if (!REQUEST_ID_PATTERN.matches(requestId)) return null
        return try {
            if (requestId !in storedIds()) null
            else preferences.getString(payloadKey(requestId), null)
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    fun isExported(requestId: String): Boolean {
        if (!REQUEST_ID_PATTERN.matches(requestId)) return false
        return try {
            requestId in storedIds() &&
                preferences.getBoolean(exportedKey(requestId), false)
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    fun markExported(requestId: String): Boolean {
        if (!REQUEST_ID_PATTERN.matches(requestId)) return false
        return try {
            if (!payloadIntegrityValid(requestId)) return false
            preferences.edit().putBoolean(exportedKey(requestId), true).commit()
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    fun markAcknowledged(requestId: String): Boolean {
        if (!REQUEST_ID_PATTERN.matches(requestId)) return false
        return try {
            if (!payloadIntegrityValid(requestId) ||
                !preferences.getBoolean(exportedKey(requestId), false)
            ) return false
            preferences.edit().putBoolean(acknowledgedKey(requestId), true).commit()
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Removes only the user-exportable payload. The SQLite operation tombstone
     * remains permanent and still vetoes every future replay of this request ID.
     */
    @Synchronized
    fun deleteAfterExport(requestId: String): Boolean {
        if (!REQUEST_ID_PATTERN.matches(requestId)) return false
        return try {
            val ids = storedIds()
            if (requestId !in ids || !payloadIntegrityValid(requestId) ||
                !preferences.getBoolean(exportedKey(requestId), false) ||
                !preferences.getBoolean(acknowledgedKey(requestId), false)
            ) {
                return false
            }
            val updatedIds = ids.toMutableSet().apply { remove(requestId) }
            preferences.edit()
                .remove(payloadKey(requestId))
                .remove(digestKey(requestId))
                .remove(byteLengthKey(requestId))
                .remove(exportedKey(requestId))
                .remove(acknowledgedKey(requestId))
                .putStringSet(KEY_IDS, updatedIds)
                .commit()
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Rebind an existing payload to ledger metadata only when its exact bytes
     * independently match the ledger-provided digest and length.
     */
    @Synchronized
    fun bindExpectedLedgerResult(
        requestId: String,
        expectedDigest: String,
        expectedByteLength: Int
    ): Boolean {
        if (!REQUEST_ID_PATTERN.matches(requestId) || expectedByteLength < 0) return false
        return try {
            if (requestId !in storedIds()) return false
            val payload = preferences.getString(payloadKey(requestId), null) ?: return false
            if (payload.toByteArray(Charsets.UTF_8).size != expectedByteLength ||
                sha256Utf8Hex(payload) != expectedDigest
            ) return false
            preferences.edit()
                .putString(digestKey(requestId), expectedDigest)
                .putInt(byteLengthKey(requestId), expectedByteLength)
                .commit()
        } catch (_: Exception) {
            false
        }
    }

    /** True when the index is malformed or any indexed payload is missing. */
    @Synchronized
    fun hasIntegrityError(): Boolean = try {
        storedIds().any { id ->
            val payload = preferences.getString(payloadKey(id), null)
            payload == null ||
                preferences.getString(digestKey(id), null) != sha256Utf8Hex(payload) ||
                preferences.getInt(byteLengthKey(id), -1) != payload.toByteArray(Charsets.UTF_8).size
        }
    } catch (_: Exception) {
        true
    }

    /**
     * Compare-and-delete an archive payload that the caller has independently
     * proven is not the authoritative active result. A null expectedArchive means
     * the index exists but its payload key is missing. This never touches SQLite.
     */
    @Synchronized
    fun deleteConflictingPayloadIfUnchanged(
        requestId: String,
        expectedArchive: String?,
        activeAuthoritativeResult: String
    ): Boolean {
        if (!REQUEST_ID_PATTERN.matches(requestId) ||
            activeAuthoritativeResult.isBlank() ||
            expectedArchive == activeAuthoritativeResult
        ) return false
        return try {
            val ids = storedIds()
            if (requestId !in ids) return false
            val current = preferences.getString(payloadKey(requestId), null)
            if (current != expectedArchive || current == activeAuthoritativeResult) return false
            val updatedIds = ids.toMutableSet().apply { remove(requestId) }
            preferences.edit()
                .remove(payloadKey(requestId))
                .remove(digestKey(requestId))
                .remove(byteLengthKey(requestId))
                .remove(exportedKey(requestId))
                .remove(acknowledgedKey(requestId))
                .putStringSet(KEY_IDS, updatedIds)
                .commit()
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    fun totalBytes(): Int = try {
        var total = 0
        for (id in storedIds()) {
            val payload = preferences.getString(payloadKey(id), null) ?: return 0
            total += payload.toByteArray(Charsets.UTF_8).size
        }
        total
    } catch (_: Exception) {
        0
    }

    private fun payloadIntegrityValid(requestId: String): Boolean {
        if (requestId !in storedIds()) return false
        val payload = preferences.getString(payloadKey(requestId), null) ?: return false
        return preferences.getString(digestKey(requestId), null) == sha256Utf8Hex(payload) &&
            preferences.getInt(byteLengthKey(requestId), -1) == payload.toByteArray(Charsets.UTF_8).size
    }

    private fun storedIds(): Set<String> {
        val ids = preferences.getStringSet(KEY_IDS, emptySet())?.toSet() ?: emptySet()
        if (ids.any { !REQUEST_ID_PATTERN.matches(it) }) {
            throw IllegalStateException("Quarantine archive contains an invalid request ID")
        }
        return ids
    }

    private fun payloadKey(requestId: String): String = KEY_PREFIX + requestId
    private fun digestKey(requestId: String): String = KEY_DIGEST_PREFIX + requestId
    private fun byteLengthKey(requestId: String): String = KEY_BYTE_LENGTH_PREFIX + requestId
    private fun exportedKey(requestId: String): String = KEY_EXPORTED_PREFIX + requestId
    private fun acknowledgedKey(requestId: String): String = KEY_ACKNOWLEDGED_PREFIX + requestId

    companion object {
        const val KEY_IDS = "quarantined_payload_ids"
        private const val KEY_PREFIX = "quarantined_payload_"
        private const val KEY_DIGEST_PREFIX = "quarantined_payload_digest_"
        private const val KEY_BYTE_LENGTH_PREFIX = "quarantined_payload_bytes_"
        private const val KEY_EXPORTED_PREFIX = "quarantined_payload_exported_"
        private const val KEY_ACKNOWLEDGED_PREFIX = "quarantined_payload_acknowledged_"
        private const val MAX_ENTRIES = 64
        private const val MAX_TOTAL_BYTES = 1_048_576
        private const val MAX_RESULT_BYTES = 32_768
        private val REQUEST_ID_PATTERN = Regex("[A-Za-z0-9_-]{1,64}")
    }
}
