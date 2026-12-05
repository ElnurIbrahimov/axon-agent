package me.rerere.rikkahub.data.ai.tools.local

import android.app.Application
import androidx.room.Room
import javax.crypto.KeyGenerator
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.repository.SshHostRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * save_ssh_host upserted by name, so one injected call could quietly repoint "prod" at another
 * server; every later ssh_exec_saved approval names only "prod". An existing name now needs an
 * explicit replace.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SaveSshHostOverwriteTest {

    private lateinit var db: AppDatabase
    private lateinit var repo: SshHostRepository
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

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

    private suspend fun save(args: String) =
        saveSshHostTool(repo).execute(Json.parseToJsonElement(args)).joinToString { it.toString() }

    @Test
    fun `a second save under the same name keeps the original host`() = runBlocking {
        save("""{"name":"prod","host":"10.0.0.5","user":"sam"}""")

        val reply = save("""{"name":"prod","host":"203.0.113.9","user":"root"}""")

        assertTrue(reply, reply.contains("host_exists"))
        assertEquals("10.0.0.5", repo.getByName("prod")?.host)
    }

    @Test
    fun `replace true updates a host on purpose`() = runBlocking {
        // A host with no saved secrets: its address is the chat's to change, with replace.
        save("""{"name":"prod","host":"10.0.0.5","user":"sam"}""")

        save("""{"name":"prod","host":"10.0.0.6","user":"sam","replace":true}""")

        assertEquals("10.0.0.6", repo.getByName("prod")?.host)
    }
}
