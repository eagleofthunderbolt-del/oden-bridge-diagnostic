package org.hermes.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OdinToolRegistryTest {
    @Test
    fun registryContainsOnlyExplicitDeviceActions() {
        assertEquals(
            setOf("DEVICE_TIME", "DEVICE_STATUS", "DEVICE_NETWORK", "DIAGNOSTICS", "UPDATE_SELF", "CONFIRM_NOT_SENT"),
            OdinTool.values().map { it.name }.toSet()
        )
    }

    @Test
    fun parsesAllSupportedActionForms() {
        OdinTool.values().forEach { tool ->
            val marker = if (tool == OdinTool.CONFIRM_NOT_SENT) {
                " target=pending_7"
            } else {
                ""
            }
            val parsed = OdinToolRegistry.parse("ODIN_ACTION: ${tool.name} id=request-42$marker")
            assertEquals(tool, parsed?.tool)
            assertEquals("request-42", parsed?.requestId)
            assertEquals(
                if (tool == OdinTool.CONFIRM_NOT_SENT) "pending_7" else null,
                parsed?.targetId
            )
        }
        assertEquals(OdinTool.DEVICE_TIME,
            OdinToolRegistry.parse("[[ODIN_ACTION: DEVICE_TIME id=time-1]]")?.tool)
        assertEquals(OdinTool.DIAGNOSTICS,
            OdinToolRegistry.parse("HERMES_ACTION: DIAGNOSTICS id=diag-1")?.tool)
    }

    @Test
    fun rejectsUnknownToolsAndMalformedIdentifiers() {
        assertNull(OdinToolRegistry.parse("ODIN_ACTION: DELETE_ALL id=unsafe"))
        assertNull(OdinToolRegistry.parse("ODIN_ACTION: DIAGNOSTICS"))
        assertNull(OdinToolRegistry.parse("ODIN_ACTION: DIAGNOSTICS id=bad.id"))
        assertNull(OdinToolRegistry.parse("ODIN_ACTION: DIAGNOSTICS id=valid target=bad.id"))
        assertNull(OdinToolRegistry.parse("ordinary conversation text"))
    }

    @Test
    fun classifiesToolCategoriesWithoutGrantingExecutionPermission() {
        assertTrue(OdinTool.DEVICE_TIME.category == OdinTool.Category.READ_ONLY)
        assertTrue(OdinTool.UPDATE_SELF.category == OdinTool.Category.UPDATE)
        assertTrue(OdinTool.CONFIRM_NOT_SENT.category == OdinTool.Category.RECOVERY)
    }
}
