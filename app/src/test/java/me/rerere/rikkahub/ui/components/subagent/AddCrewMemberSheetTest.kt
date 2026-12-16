package me.rerere.rikkahub.ui.components.subagent

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import com.dokar.sonner.rememberToasterState
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.dao.ManagedFileDAO
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.FilesRepository
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/**
 * B7c - "Add a crew member" from the chat's options: the chat page shows this sheet itself (it
 * never waits for the side panel), saves on the chat's assistant, closes once saved, and stays
 * open when the save fails.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AddCrewMemberSheetTest {
    @get:Rule val compose = createComposeRule()

    @Before
    fun startDependencies() {
        val noFiles = Proxy.newProxyInstance(ManagedFileDAO::class.java.classLoader, arrayOf(ManagedFileDAO::class.java)) { _, _, _ ->
            null
        } as ManagedFileDAO
        startKoin {
            modules(module { single { FilesManager(RuntimeEnvironment.getApplication(), FilesRepository(noFiles), AppScope()) } })
        }
    }

    @After
    fun stopDependencies() {
        stopKoin()
    }

    private val lead = Assistant(name = "Marianne")

    private class Calls {
        val saved = mutableListOf<Pair<Assistant, SubAgentProfile>>()
        var closed = 0
    }

    private fun open(saves: Boolean): Calls {
        val calls = Calls()
        val settings = Settings.dummy().copy(assistants = listOf(lead))
        compose.setContent {
            CompositionLocalProvider(
                LocalSettings provides settings,
                LocalNavController provides Navigator(mutableListOf()),
                LocalToaster provides rememberToasterState(),
            ) {
                AddCrewMemberSheet(
                    lead = lead,
                    settings = settings,
                    onDismiss = { calls.closed++ },
                    onSave = { lead, member ->
                        calls.saved += lead to member
                        saves
                    },
                )
            }
        }
        compose.onNodeWithTag("teammate_name").performTextInput("Atlas")
        compose.onNodeWithText("Add Atlas to the crew").performScrollTo().performClick()
        compose.waitForIdle()
        return calls
    }

    @Test
    fun `a crew member added from the chat's options is saved on the chat's assistant and the sheet closes`() {
        val calls = open(saves = true)
        assertEquals(listOf(lead.id to "Atlas"), calls.saved.map { (lead, member) -> lead.id to member.name })
        assertEquals(1, calls.closed)
    }

    @Test
    fun `a save that fails keeps the sheet open`() {
        val calls = open(saves = false)
        assertEquals(1, calls.saved.size)
        assertEquals(0, calls.closed)
    }
}
