package me.rerere.rikkahub.data.files

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import io.pebbletemplates.pebble.PebbleEngine
import java.security.MessageDigest
import javax.crypto.KeyGenerator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider
import me.rerere.rikkahub.data.model.Assistant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The demo skills left the bundle, but the copies earlier versions seeded into the skills
 * folder would have stayed in his list. At start the seeder removes a copy it wrote and he
 * never changed (and unticks it in every assistant); a copy he edited or made himself stays.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RetiredBundledSkillsTest {

    private class Memory : DataStore<Preferences> {
        val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            transform(state.value).also { state.value = it }
    }

    private val context get() = RuntimeEnvironment.getApplication()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val scope = AppScope(Dispatchers.IO)
    private val skillsRoot get() = context.filesDir.resolve("skills")

    @Before
    fun setUp() {
        startKoin { modules(module { single { PebbleEngine.Builder().build() } }) }
        skillsRoot.deleteRecursively()
    }

    @After
    fun tearDown() {
        scope.cancel()
        stopKoin()
    }

    private val pianoSkill = "---\nname: virtual-piano\ndescription: A piano.\n---\nPlay a tune.\n"
    private val pianoUi = "<html>keys</html>"
    private val pianoScript = "function play() {}"

    /**
     * The hash the seeder stores for a bundle, written out by hand: the asset walk takes each
     * folder's children in sorted name order (capitals first), walks sub-folders in place and
     * feeds each file's name and then its bytes.
     */
    private fun bundleHash(vararg filesInWalkOrder: Pair<String, String>): String {
        val md = MessageDigest.getInstance("SHA-256")
        for ((name, body) in filesInWalkOrder) {
            md.update(name.toByteArray())
            md.update(body.toByteArray())
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** SKILL.md, then assets/ui.html, then scripts/index.js. */
    private val pianoHash
        get() = bundleHash("SKILL.md" to pianoSkill, "ui.html" to pianoUi, "index.js" to pianoScript)

    /** A copy as the seeder leaves it: the bundle's files plus the two markers. */
    private fun seededCopy(name: String, files: Map<String, String>, storedHash: String?) {
        val dir = skillsRoot.resolve(name)
        for ((rel, body) in files) {
            dir.resolve(rel).apply { parentFile?.mkdirs() }.writeText(body)
        }
        dir.resolve(".seeded").writeText("1765000000000")
        if (storedHash != null) dir.resolve(".core-bundled-hash").writeText(storedHash)
    }

    private fun pianoCopy(storedHash: String?) = seededCopy(
        "virtual-piano",
        mapOf("SKILL.md" to pianoSkill, "assets/ui.html" to pianoUi, "scripts/index.js" to pianoScript),
        storedHash,
    )

    private val sam = Assistant(name = "Sam")
    private val dana = Assistant(name = "Dana")

    /** Ticks the given skills for Sam and Dana, runs the start-up seed pass, returns what they have ticked after. */
    private fun runSeed(samSkills: Set<String>, danaSkills: Set<String>): Pair<Set<String>, Set<String>> = runBlocking {
        val memory = Memory()
        val store = SettingsStore(context, scope, memory, SecretKeyProvider { key })
        store.update(
            Settings(
                assistants = listOf(sam.copy(enabledSkills = samSkills), dana.copy(enabledSkills = danaSkills)),
            ),
        )
        SkillManager(context, store).seedDefaultSkillsIfNeeded()
        val after = SettingsStore(context, scope, memory, SecretKeyProvider { key }).settingsFlowRaw.first().assistants
        after.first { it.id == sam.id }.enabledSkills to after.first { it.id == dana.id }.enabledSkills
    }

    @Test
    fun `an unchanged seeded copy is removed and unticked in every assistant`() {
        pianoCopy(pianoHash)
        val adventure = "---\nname: kitchen-adventure\ndescription: A game.\n---\nThe toaster speaks.\n"
        seededCopy("kitchen-adventure", mapOf("SKILL.md" to adventure), bundleHash("SKILL.md" to adventure))

        val (samAfter, danaAfter) = runSeed(
            samSkills = setOf("agent-core", "virtual-piano", "kitchen-adventure"),
            danaSkills = setOf("virtual-piano"),
        )

        assertFalse(skillsRoot.resolve("virtual-piano").exists())
        assertFalse(skillsRoot.resolve("kitchen-adventure").exists())
        assertEquals(setOf("agent-core"), samAfter)
        assertEquals(emptySet<String>(), danaAfter)
    }

    @Test
    fun `piano samples an older bundle left behind do not count as his changes`() {
        pianoCopy(pianoHash)
        skillsRoot.resolve("virtual-piano/assets/assets").mkdirs()
        skillsRoot.resolve("virtual-piano/assets/assets/1.mp3").writeBytes(byteArrayOf(1, 2, 3))
        skillsRoot.resolve("virtual-piano/assets/assets/88.mp3").writeBytes(byteArrayOf(4, 5, 6))

        runSeed(samSkills = setOf("virtual-piano"), danaSkills = emptySet())

        assertFalse(skillsRoot.resolve("virtual-piano").exists())
    }

    @Test
    fun `an edited copy, a copy with his own file and a folder he made stay, without the markers`() {
        val qr = "---\nname: qr-code\ndescription: QR codes.\n---\nMake a code.\n"
        seededCopy("qr-code", mapOf("SKILL.md" to "---\nname: qr-code\ndescription: Mine now.\n---\nMy way.\n"), bundleHash("SKILL.md" to qr))
        val spinner = "---\nname: text-spinner\ndescription: Spins text.\n---\nSpin.\n"
        seededCopy("text-spinner", mapOf("SKILL.md" to spinner, "notes.md" to "Leonie's notes"), bundleHash("SKILL.md" to spinner))
        val wiki = "---\nname: query-wikipedia\ndescription: Looks things up.\n---\nSearch.\n"
        seededCopy("query-wikipedia", mapOf("SKILL.md" to wiki), storedHash = null)
        skillsRoot.resolve("calculate-hash").mkdirs()
        skillsRoot.resolve("calculate-hash/SKILL.md").writeText("---\nname: calculate-hash\ndescription: Dana's hasher.\n---\nHash it.\n")

        val ticked = setOf("qr-code", "text-spinner", "query-wikipedia", "calculate-hash")
        val (samAfter, _) = runSeed(samSkills = ticked, danaSkills = emptySet())

        for (name in ticked) {
            val dir = skillsRoot.resolve(name)
            assertTrue("$name stays", dir.resolve("SKILL.md").exists())
            assertFalse("$name loses .seeded", dir.resolve(".seeded").exists())
            assertFalse("$name loses the stored hash", dir.resolve(".core-bundled-hash").exists())
        }
        assertTrue(skillsRoot.resolve("text-spinner/notes.md").exists())
        assertTrue(skillsRoot.resolve("qr-code/SKILL.md").readLines().contains("description: Mine now."))
        assertEquals(ticked, samAfter)
    }

    @Test
    fun `a skill that was never bundled is left alone, markers and all`() {
        seededCopy("leonie-recipes", mapOf("SKILL.md" to "---\nname: leonie-recipes\ndescription: Recipes.\n---\nCook.\n"), "not-its-hash")

        val (samAfter, _) = runSeed(samSkills = setOf("leonie-recipes"), danaSkills = emptySet())

        val dir = skillsRoot.resolve("leonie-recipes")
        assertTrue(dir.resolve("SKILL.md").exists())
        assertTrue(dir.resolve(".seeded").exists())
        assertTrue(dir.resolve(".core-bundled-hash").exists())
        assertEquals(setOf("leonie-recipes"), samAfter)
    }
}
