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
import androidx.core.net.toUri
import com.dokar.sonner.rememberToasterState
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.dao.ManagedFileDAO
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.repository.FilesRepository
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.subagent.defaultLook
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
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
import java.io.File
import java.lang.reflect.Proxy

/** The New teammate sheet: a sculpture's form and finish are picked and saved; the emoji faces are gone. */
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
        compose.onNodeWithText("Add Atlas to team").performScrollTo().performClick()
        assertEquals("ring", saved?.look?.form)
        assertEquals("gold", saved?.look?.finish)
    }

    @Test
    fun `a template brings its look`() {
        open()
        compose.onNodeWithText("Researcher").performClick()
        compose.onNodeWithText("Add Researcher to team", substring = true).performScrollTo().performClick()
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
    fun `an assistant's photo comes along as the teammate's own copy, and is not carried on to the next start point`() {
        val photo = File(RuntimeEnvironment.getApplication().cacheDir, "assistant_photo.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val url = photo.toUri().toString()
        open(others = listOf(Assistant(name = "Photo", avatar = Avatar.Image(url))))
        compose.onNodeWithText("One of my assistants").performClick()
        compose.onNodeWithText("Photo").performClick()
        compose.onNodeWithText("Add Photo to team").performScrollTo().performClick()
        val copy = saved?.image
        assertNotNull(copy)
        // Its own file: the assistant's next avatar, its deletion or a clean-up cannot take it.
        assertNotEquals(url, copy)
        assertArrayEquals(byteArrayOf(1, 2, 3), File(copy!!.toUri().path!!).readBytes())
        compose.onNodeWithText("Researcher").performScrollTo().performClick()
        compose.onNodeWithText("Add Researcher to team").performScrollTo().performClick()
        assertNull(saved?.image)
    }

    @Test
    fun `an assistant's photo that cannot be copied is not shared - the teammate shows its sculpture`() {
        open(others = listOf(Assistant(name = "Photo", avatar = Avatar.Image("file:///gone/a.png"))))
        compose.onNodeWithText("One of my assistants").performClick()
        compose.onNodeWithText("Photo").performClick()
        compose.onNodeWithText("Add Photo to team").performScrollTo().performClick()
        assertNull(saved?.image)
    }
}
