package me.rerere.rikkahub.workflow

import android.app.Application
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import me.rerere.rikkahub.workflow.ui.WorkflowShortcutActivity
import me.rerere.rikkahub.workflow.ui.WorkflowShortcuts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** P9e - a pinned workflow opens an activity no other app can start. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WorkflowShortcutsTest {

    @Test
    fun `each workflow gets its own stable shortcut id`() {
        assertEquals("workflow-abc", WorkflowShortcuts.shortcutId("abc"))
    }

    @Test
    fun `the run-from-home-screen activity is not exported`() {
        val app = RuntimeEnvironment.getApplication()
        val info: ActivityInfo = app.packageManager.getActivityInfo(
            android.content.ComponentName(app, WorkflowShortcutActivity::class.java),
            PackageManager.MATCH_ALL,
        )
        assertFalse("another app must not start a workflow through it", info.exported)
    }
}
