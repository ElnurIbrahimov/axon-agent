package me.rerere.rikkahub.ui.components.subagent

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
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
import me.rerere.rikkahub.data.model.CREW_MEMBERS_TAG_ID
import me.rerere.rikkahub.data.repository.FilesRepository
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.subagent.defaultLook
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
import kotlin.uuid.Uuid

/** The New crew member sheet: a sculpture's form and finish are picked and saved; the emoji faces are gone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SubAgentEditSheetLookTest {
    @get:Rule val compose = createComposeRule()

    private var saved: SubAgentProfile? = null

    @Before
    fun startDependencies() {
        // "Use your own image instead" keeps a copy through FilesManager; nothing here picks an image.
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

    private fun open(initial: SubAgentProfile? = null, others: List<Assistant> = emptyList()) {
        val owner = Assistant(name = "Marianne")
        val settings = Settings.dummy().let { it.copy(assistants = listOf(owner) + others) }
        compose.setContent {
            CompositionLocalProvider(
                LocalSettings provides settings,
                LocalNavController provides Navigator(mutableListOf()),
                LocalToaster provides rememberToasterState(),
            ) {
                SubAgentEditSheet(owner = owner, initial = initial, settings = settings, onDismiss = {}, onSave = { saved = it })
            }
        }
    }

    @Test
    fun `the look controls are there and the old emoji faces are gone`() {
        open()
        for (label in listOf("Spark", "Pebble", "Ring", "Stone", "Satin", "Speckled", "Gold seams", "Use your own image instead")) {
            compose.onNodeWithText(label).performScrollTo()
        }
        compose.onNodeWithText("More emoji").assertDoesNotExist()
    }

    @Test
    fun `a picked form and finish are saved`() {
        open()
        compose.onNodeWithTag("teammate_name").performTextInput("Atlas")
        compose.onNodeWithText("Ring").performScrollTo().performClick()
        compose.onNodeWithText("Gold seams").performScrollTo().performClick()
        compose.onNodeWithText("Add Atlas to the crew").performScrollTo().performClick()
        assertEquals("ring", saved?.look?.form)
        assertEquals("gold", saved?.look?.finish)
    }

    @Test
    fun `a template brings its look`() {
        open()
        compose.onNodeWithText("Researcher").performClick()
        compose.onNodeWithText("Add Researcher to the crew", substring = true).performScrollTo().performClick()
        assertEquals("stone", saved?.look?.form)
    }

    @Test
    fun `an old template's emoji teammate shows that template's sculpture picked, and picking a form drops the emoji`() {
        open(initial = SubAgentProfile(name = "Atlas", avatar = "🔎"))
        compose.onNodeWithText("Stone").performScrollTo().assertIsSelected()
        compose.onNodeWithText("Gold seams").performScrollTo().assertIsSelected()
        for (label in listOf("Spark", "Pebble", "Ring", "Satin", "Speckled")) {
            compose.onNodeWithText(label).performScrollTo().assertIsNotSelected()
        }
        compose.onNodeWithText("Ring").performScrollTo().performClick()
        compose.onNodeWithText("Ring").assertIsSelected()
        compose.onNodeWithText("Save").performScrollTo().performClick()
        assertNull(saved?.avatar)
        assertEquals("ring", saved?.look?.form)
        assertEquals("gold", saved?.look?.finish)
    }

    @Test
    fun `any other emoji teammate shows the sculpture its name grows, picked`() {
        open(initial = SubAgentProfile(name = "Atlas", avatar = "🐱"))
        val grown = defaultLook("Atlas")
        val forms = mapOf("spark" to "Spark", "pebble" to "Pebble", "ring" to "Ring", "stone" to "Stone")
        val finishes = mapOf("satin" to "Satin", "speckled" to "Speckled", "gold" to "Gold seams")
        compose.onNodeWithText(forms.getValue(grown.form)).performScrollTo().assertIsSelected()
        compose.onNodeWithText(finishes.getValue(grown.finish)).performScrollTo().assertIsSelected()
        compose.onNodeWithText("Speckled").performScrollTo().performClick()
        compose.onNodeWithText("Save").performScrollTo().performClick()
        assertNull(saved?.avatar)
        assertEquals(grown.form, saved?.look?.form)
        assertEquals("speckled", saved?.look?.finish)
    }

    @Test
    fun `a new crew member starts blank or from a template, never from another assistant or a shared library`() {
        open(others = listOf(Assistant(name = "Photo")))
        compose.onNodeWithText("Researcher").assertExists()
        compose.onNodeWithText("One of my assistants").assertDoesNotExist()
        compose.onNodeWithText("Shared").assertDoesNotExist()
    }

    @Test
    fun `a crew member's instructions and model are the ones its assistant uses, and they are what is saved`() {
        val model = Uuid.random()
        val member = Assistant(name = "Scout", systemPrompt = "Find sources.", chatModelId = model, tags = listOf(CREW_MEMBERS_TAG_ID))
        open(initial = SubAgentProfile(name = "Scout", systemPrompt = "", linkedAssistantId = member.id), others = listOf(member))
        compose.onNodeWithText("Find sources.").performScrollTo().assertExists()
        compose.onNodeWithText("Save").performScrollTo().performClick()
        assertEquals("Find sources.", saved?.systemPrompt)
        assertEquals(model, saved?.modelId)
    }

    @Test
    fun `a crew member with no model says it runs on the app's default, a new one on the lead's`() {
        val member = Assistant(name = "Scout", tags = listOf(CREW_MEMBERS_TAG_ID))
        open(initial = SubAgentProfile(name = "Scout", linkedAssistantId = member.id), others = listOf(member))
        compose.onNodeWithText("The app's default chat model").performScrollTo().assertExists()
    }

    @Test
    fun `a new crew member with no model picked runs on the lead's`() {
        open()
        compose.onNodeWithText("Same as Marianne").performScrollTo().assertExists()
    }

    @Test
    fun `a seat whose assistant was deleted says to remove it or add it again`() {
        open(initial = SubAgentProfile(name = "Ghost", linkedAssistantId = Uuid.random()))
        compose.onNodeWithText("Its assistant was deleted", substring = true).performScrollTo().assertExists()
    }
}

