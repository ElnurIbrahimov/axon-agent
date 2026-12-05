package me.rerere.rikkahub.data.ai.tools.local

import android.app.Application
import androidx.room.Room
import javax.crypto.KeyGenerator
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.SshHostEntity
import me.rerere.rikkahub.data.repository.SshHostRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * SSH passwords and keys never pass through the chat: the model-facing SSH tools have no secret
 * fields, an old-style call that still carries one is refused (and the value is not stored), and
 * the reply sends him to Settings › SSH hosts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SshSecretSchemaTest {

    private lateinit var db: AppDatabase
    private lateinit var repo: SshHostRepository
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val secretFields = setOf("password", "private_key", "passphrase")

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = SshHostRepository(db.sshHostDao(), SecretKeyProvider { key })
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun Tool.fields(): Set<String> = (parameters() as InputSchema.Obj).properties.keys

    private fun Tool.run(args: String): String = runBlocking {
        execute(Json.parseToJsonElement(args)).filterIsInstance<UIMessagePart.Text>().joinToString { it.text }
    }

    @Test
    fun `no secret field appears in either schema`() {
        val save = saveSshHostTool(repo)
        val exec = sshExecTool(RuntimeEnvironment.getApplication())

        assertTrue(save.fields().intersect(secretFields).isEmpty())
        assertTrue(exec.fields().intersect(secretFields).isEmpty())
        assertTrue("save_ssh_host still takes the address", save.fields().containsAll(listOf("name", "host", "port", "user")))
        assertTrue("ssh_exec points at the saved-host tool", exec.description.contains("ssh_exec_saved"))
    }

    @Test
    fun `a save carrying a password is refused and nothing is saved`() {
        val reply = saveSshHostTool(repo).run("""{"name":"prod","host":"10.0.0.5","user":"sam","password":"hunter2"}""")

        assertTrue(reply, reply.contains("Settings › SSH hosts"))
        assertFalse("the refused value is not echoed back", reply.contains("hunter2"))
        assertNull(runBlocking { repo.getByName("prod") })
    }

    @Test
    fun `a save carrying a key or passphrase is refused too`() {
        val tool = saveSshHostTool(repo)

        tool.run("""{"name":"a","host":"h","user":"u","private_key":"-----BEGIN KEY-----"}""")
        tool.run("""{"name":"b","host":"h","user":"u","passphrase":"pp"}""")

        assertTrue(runBlocking { repo.getAll() }.isEmpty())
    }

    @Test
    fun `a save without secrets keeps the address and says where the password goes`() {
        val reply = saveSshHostTool(repo).run("""{"name":"prod","host":"10.0.0.5","port":2222,"user":"sam"}""")

        val saved = runBlocking { repo.getByName("prod") }!!
        assertEquals("10.0.0.5", saved.host)
        assertEquals(2222, saved.port)
        assertNull(saved.password)
        assertTrue(reply, reply.contains("Settings › SSH hosts"))
    }

    @Test
    fun `a host with a saved password cannot be repointed from the chat`() {
        runBlocking {
            repo.upsert(SshHostEntity(name = "prod", host = "10.0.0.5", user = "sam", password = "pw", createdAtMs = 1L))
        }

        val reply = saveSshHostTool(repo).run("""{"name":"prod","host":"203.0.113.9","user":"sam","replace":true}""")

        assertTrue(reply, reply.contains("Settings › SSH hosts"))
        val saved = runBlocking { repo.getByName("prod") }!!
        assertEquals("10.0.0.5", saved.host)
        assertEquals("pw", saved.password)
    }

    @Test
    fun `ssh_exec carrying a password is refused before it connects`() {
        val reply = sshExecTool(RuntimeEnvironment.getApplication())
            .run("""{"host":"203.0.113.9","user":"root","password":"hunter2","command":"id"}""")

        assertTrue(reply, reply.contains("Settings › SSH hosts"))
        assertFalse(reply.contains("hunter2"))
    }
}
