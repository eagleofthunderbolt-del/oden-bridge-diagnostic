package org.hermes.bridge

/**
 * Explicit allowlist and parser for device-side ODIN actions.
 * This registry is not an authorization layer; execution paths retain their
 * lifecycle, pending-action, permission, and user-draft safeguards.
 */
internal enum class OdinTool(val category: Category) {
    DEVICE_TIME(Category.READ_ONLY),
    DEVICE_STATUS(Category.READ_ONLY),
    DEVICE_NETWORK(Category.READ_ONLY),
    DIAGNOSTICS(Category.READ_ONLY),
    UPDATE_SELF(Category.UPDATE),
    CONFIRM_NOT_SENT(Category.RECOVERY);

    internal enum class Category { READ_ONLY, UPDATE, RECOVERY }
}

internal data class OdinToolCall(
    val tool: OdinTool,
    val requestId: String,
    val targetId: String?
)

internal object OdinToolRegistry {
    fun isValidMarkerTarget(toolName: String, targetId: String?): Boolean {
        val tool = runCatching { OdinTool.valueOf(toolName) }.getOrNull() ?: return false
        return if (tool == OdinTool.CONFIRM_NOT_SENT) {
            targetId != null && targetId.matches(Regex("[A-Za-z0-9_-]{1,64}"))
        } else {
            targetId == null
        }
    }

    private val actionPattern = Regex(
        """(?:\[\[ODIN_ACTION:\s*|(?:HERMES|ODIN)_ACTION:\s*)""" +
            """(${OdinTool.values().joinToString("|") { it.name }})""" +
            """\s+id=([A-Za-z0-9_-]{1,64})(?:\s+target=([A-Za-z0-9_-]{1,64}))?(?!\s+target=)(?=$|\s|\]\])"""
    )

    fun parse(text: String): OdinToolCall? {
        val match = actionPattern.find(text) ?: return null
        val tool = runCatching { OdinTool.valueOf(match.groupValues[1]) }.getOrNull()
            ?: return null
        val requestId = match.groupValues[2]
        if (requestId.isBlank()) return null
        val targetId = match.groupValues.getOrNull(3)?.ifBlank { null }
        if ((tool == OdinTool.CONFIRM_NOT_SENT) != (targetId != null)) return null
        return OdinToolCall(tool, requestId, targetId)
    }

    /** Regex fragment that tolerates accessibility text split inside tool names. */
    fun spacedToolPattern(): String = OdinTool.values().joinToString("|") { token ->
        token.name.map { Regex.escape(it.toString()) }.joinToString("\\s*")
    }
}
