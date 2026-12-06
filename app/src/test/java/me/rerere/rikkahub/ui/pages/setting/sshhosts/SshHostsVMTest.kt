package me.rerere.rikkahub.ui.pages.setting.sshhosts

import android.app.Application
import android.os.Looper
import androidx.room.Room
import javax.crypto.KeyGenerator
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider
import me.rerere.rikkahub.data.db.AppDatabase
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Settings › SSH hosts: passwords and keys are typed on this page, never in the chat. The page
 * adds, edits and deletes hosts through the repository; an empty secret field on edit keeps the
 * saved secret, and the page's state only ever says whether a secret is set.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SshHostsVMTest {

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

    private fun loadedVm(repository: SshHostRepository = repo): SshHostsVM {
        val vm = SshHostsVM(repository)
        waitUntil { !vm.state.value.loading }
        return vm
    }

    private fun draft(
        name: String = "pi",
        host: String = "10.0.0.5",
        port: String = "22",
        user: String = "sam",
        password: String = "",
        privateKey: String = "",
        passphrase: String = "",
        originalName: String? = null,
    ) = SshHostDraft(
        originalName = originalName, name = name, host = host, port = port, user = user,
        password = password, privateKey = privateKey, passphrase = passphrase,
    )

    @Test
    fun `save adds a host and the list says the password is set`() {
        val vm = loadedVm()

        val error = runBlocking { vm.save(draft(password = "hunter2")) }

        assertNull(error)
        val row = vm.state.value.hosts.single()
        assertEquals(SshHostRow("pi", "10.0.0.5", 22, "sam", hasPassword = true, hasPrivateKey = false, hasPassphrase = false), row)
        assertEquals("hunter2", runBlocking { repo.getByName("pi") }?.password)
    }

    @Test
    fun `an edit with the secret fields left empty keeps the saved secrets`() {
        val vm = loadedVm()
        runBlocking { vm.save(draft(password = "hunter2", privateKey = "-----BEGIN KEY-----", passphrase = "pp")) }

        val error = runBlocking { vm.save(draft(host = "10.0.0.6", port = "2222", originalName = "pi")) }

        assertNull(error)
        val saved = runBlocking { repo.getByName("pi") }!!
        assertEquals("10.0.0.6", saved.host)
        assertEquals(2222, saved.port)
        assertEquals("hunter2", saved.password)
        assertEquals("-----BEGIN KEY-----", saved.privateKey)
        assertEquals("pp", saved.passphrase)
    }

    @Test
    fun `an edit replaces a secret he types and removes one he clears`() {
        val vm = loadedVm()
        runBlocking { vm.save(draft(password = "old", privateKey = "KEY")) }

        runBlocking { vm.save(draft(password = "new", originalName = "pi").copy(clearPrivateKey = true)) }

        val saved = runBlocking { repo.getByName("pi") }!!
        assertEquals("new", saved.password)
        assertNull(saved.privateKey)
        assertFalse(vm.state.value.hosts.single().hasPrivateKey)
    }

    @Test
    fun `a rename moves the host and its secrets, and a taken name is refused`() {
        val vm = loadedVm()
        runBlocking { vm.save(draft(name = "pi", password = "pw")) }
        runBlocking { vm.save(draft(name = "nas", host = "10.0.0.9")) }

        assertEquals(SshHostSaveError.NAME_TAKEN, runBlocking { vm.save(draft(name = "nas")) })
        assertEquals(SshHostSaveError.NAME_TAKEN, runBlocking { vm.save(draft(name = "nas", originalName = "pi")) })

        assertNull(runBlocking { vm.save(draft(name = "box", originalName = "pi")) })
        assertNull(runBlocking { repo.getByName("pi") })
        assertEquals("pw", runBlocking { repo.getByName("box") }?.password)
        assertEquals(listOf("box", "nas"), vm.state.value.hosts.map { it.name })
    }

    @Test
    fun `missing fields and a bad port are refused before anything is saved`() {
        val vm = loadedVm()

        assertEquals(SshHostSaveError.NAME_REQUIRED, runBlocking { vm.save(draft(name = " ")) })
        assertEquals(SshHostSaveError.HOST_REQUIRED, runBlocking { vm.save(draft(host = "")) })
        assertEquals(SshHostSaveError.USER_REQUIRED, runBlocking { vm.save(draft(user = "")) })
        assertEquals(SshHostSaveError.BAD_PORT, runBlocking { vm.save(draft(port = "70000")) })
        assertEquals(SshHostSaveError.BAD_PORT, runBlocking { vm.save(draft(port = "ssh")) })
        assertTrue(runBlocking { repo.getAll() }.isEmpty())
    }

    @Test
    fun `delete removes the host`() {
        val vm = loadedVm()
        runBlocking { vm.save(draft(password = "pw")) }

        runBlocking { vm.delete("pi") }

        assertNull(runBlocking { repo.getByName("pi") })
        assertTrue(vm.state.value.hosts.isEmpty())
    }

    @Test
    fun `a secret typed after Remove wins over the Remove`() {
        val vm = loadedVm()
        runBlocking { vm.save(draft(password = "old-password")) }

        // He tapped Remove, then typed a new password before saving.
        runBlocking { vm.save(draft(password = "new-password", originalName = "pi").copy(clearPassword = true)) }

        assertEquals("new-password", runBlocking { repo.getByName("pi") }?.password)
    }

    @Test
    fun `an edit while the saved secrets can't be opened saves nothing`() {
        // Sealed under a key this repository can't use: what a Keystore hiccup looks like.
        val elsewhere = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        runBlocking {
            SshHostRepository(db.sshHostDao(), SecretKeyProvider { elsewhere })
                .upsert(me.rerere.rikkahub.data.db.entity.SshHostEntity(name = "pi", host = "10.0.0.5", user = "sam", password = "pw", createdAtMs = 1L))
        }
        val sealedBefore = runBlocking { db.sshHostDao().getByName("pi") }!!
        val vm = loadedVm()

        val error = runBlocking { vm.save(draft(port = "2222", originalName = "pi")) }

        assertEquals(SshHostSaveError.STORE_UNAVAILABLE, error)
        assertEquals("the row is untouched, sealed password included", sealedBefore, runBlocking { db.sshHostDao().getByName("pi") })
    }

    @Test
    fun `an unopenable secret he retypes or removes no longer blocks the edit`() {
        // Sealed under a key this phone will never have again (a reset Keystore, another phone).
        val elsewhere = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        runBlocking {
            SshHostRepository(db.sshHostDao(), SecretKeyProvider { elsewhere }).upsert(
                me.rerere.rikkahub.data.db.entity.SshHostEntity(
                    name = "pi", host = "10.0.0.5", user = "sam", password = "pw", privateKey = "OLD-KEY", createdAtMs = 1L,
                ),
            )
        }
        val vm = loadedVm()

        // A partial edit still needs the private key it can't open.
        assertEquals(SshHostSaveError.STORE_UNAVAILABLE, runBlocking { vm.save(draft(password = "new-pw", originalName = "pi")) })

        val error = runBlocking { vm.save(draft(password = "new-pw", originalName = "pi").copy(clearPrivateKey = true)) }

        assertNull(error)
        val saved = runBlocking { repo.getByName("pi") }!!
        assertEquals("new-pw", saved.password)
        assertNull(saved.privateKey)
        assertEquals("the host keeps its first-saved time", 1L, saved.createdAtMs)
    }

    @Test
    fun `a keystore outage refuses the save and stores nothing`() {
        val broken = SshHostRepository(db.sshHostDao(), SecretKeyProvider { error("keystore unavailable") })
        val vm = loadedVm(broken)

        val error = runBlocking { vm.save(draft(password = "hunter2")) }

        assertEquals(SshHostSaveError.STORE_UNAVAILABLE, error)
        assertTrue(runBlocking { repo.getAll() }.isEmpty())
    }

    @Test
    fun `secrets are never exposed in the page state`() {
        val vm = loadedVm()
        runBlocking { vm.save(draft(password = "hunter2", privateKey = "PRIVATE-KEY-BODY", passphrase = "pass-phrase")) }

        val shown = vm.state.value.toString()
        listOf("hunter2", "PRIVATE-KEY-BODY", "pass-phrase").forEach { secret ->
            assertFalse("$secret leaked into the page state: $shown", shown.contains(secret))
        }
        val fields = SshHostRow::class.java.declaredFields.map { it.name.lowercase() }
        assertFalse(fields.any { it == "password" || it == "privatekey" || it == "passphrase" })
        val row = vm.state.value.hosts.single()
        assertTrue(row.hasPassword && row.hasPrivateKey && row.hasPassphrase)
    }

    private fun waitUntil(condition: suspend () -> Boolean) = runBlocking {
        val deadline = System.currentTimeMillis() + 20_000
        while (!condition()) {
            assertTrue("timed out", System.currentTimeMillis() < deadline)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }
}
