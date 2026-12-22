package org.hermes.bridge

import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class UpdateManagerIdentityTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val prefs = context.getSharedPreferences(
        ChatGptAccessibilityService.PREFS_NAME,
        Context.MODE_PRIVATE
    )

    @After
    fun cleanUp() {
        prefs.edit().clear().commit()
    }

    @Test
    fun postUpdateReportPersistsFullParentAndBoundsChildRequestId() {
        val parentId = "parent_" + "x".repeat(55)
        assertTrue(parentId.length <= 64)
        prefs.edit().putString("updater_request_id", parentId).commit()

        UpdateManager.stagePostUpdateReport(prefs, "Update installed")

        assertEquals(parentId, prefs.getString("updater_post_update_parent_id", null))
        val childId = prefs.getString("updater_post_update_report_id", null)!!
        assertEquals(parentId.take(48) + "_post", childId)
        assertTrue(childId.length <= 64)
        assertTrue(prefs.getString("updater_post_update_report_text", "").orEmpty()
            .contains("id=$childId tool=UPDATE_SELF_POST"))
    }
}
