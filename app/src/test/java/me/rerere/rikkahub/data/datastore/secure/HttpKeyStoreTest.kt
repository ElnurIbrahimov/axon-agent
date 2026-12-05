package me.rerere.rikkahub.data.datastore.secure

import android.app.Application
import android.content.Context
import androidx.startup.AppInitializer
import androidx.startup.Initializer
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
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
 * Settings › Keys: an API key is sealed with the Keystore under its own alias, named
 * `[a-z0-9_]{1,32}`, and bound to the hosts it may be sent to. With no Keystore nothing is saved.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HttpKeyStoreTest {

    private val keys = mutableMapOf<String, SecretKey>()
    private val keyFor: (String) -> SecretKey = { alias ->
        keys.getOrPut(alias) { KeyGenerator.getInstance("AES").apply { init(256) }.generateKey() }
    }
    private val prefs by lazy {
        RuntimeEnvironment.getApplication().getSharedPreferences(HttpKeyStore.PREFS_NAME, Context.MODE_PRIVATE)
    }
    private lateinit var store: HttpKeyStore

    @Before
    fun setUp() {
        // On the phone androidx-startup runs OkHttp's initializer, which lets it read its public
        // suffix list from the app's assets; Robolectric starts no providers, so run it here
        // (by name: the class is OkHttp-internal).
        @Suppress("UNCHECKED_CAST")
        val okHttpInit = Class.forName("okhttp3.internal.platform.PlatformInitializer") as Class<out Initializer<Any>>
        AppInitializer.getInstance(RuntimeEnvironment.getApplication()).initializeComponent<Any>(okHttpInit)
        prefs.edit().clear().commit()
        store = HttpKeyStore(prefs, KeystoreAesGcm(HttpKeyStore.KEY_ALIAS, keyFor))
    }

    @Test
    fun `the store uses its own alias and prefs file`() {
        assertEquals("axon_http_keys_v1", HttpKeyStore.KEY_ALIAS)
        assertEquals("http_keys", HttpKeyStore.PREFS_NAME)
    }

    @Test
    fun `a key round-trips sealed, and the list shows names and hosts only`() {
        assertEquals(HttpKeySaveResult.SAVED, store.save("github", "ghp_live_value", listOf("api.github.com")))

        val key = store.get("github")!!
        assertEquals("ghp_live_value", key.value)
        assertEquals(listOf("api.github.com"), key.hosts)
        assertEquals(listOf(HttpKeyInfo("github", listOf("api.github.com"))), store.list())
        assertFalse("the value is never in the prefs file in the clear", prefs.all.values.joinToString().contains("ghp_live_value"))
        assertFalse("a key never prints its value", key.toString().contains("ghp_live_value"))
    }

    @Test
    fun `names are validated`() {
        listOf("", "GitHub", "has space", "a-b", "x".repeat(33), "ключ").forEach { bad ->
            assertEquals(bad, HttpKeySaveResult.BAD_NAME, store.save(bad, "value_123",listOf("api.x.com")))
        }
        assertEquals(HttpKeySaveResult.SAVED, store.save("git_hub2", "value_123",listOf("api.x.com")))
        assertEquals(HttpKeySaveResult.SAVED, store.save("x".repeat(32), "value_123",listOf("api.x.com")))
        assertEquals(listOf("git_hub2", "x".repeat(32)), store.list().map { it.name })
    }

    @Test
    fun `hosts are normalised and a key needs at least one`() {
        assertEquals(HttpKeySaveResult.BAD_HOSTS, store.save("k", "value_123",emptyList()))
        assertEquals(HttpKeySaveResult.BROAD_WILDCARD, store.save("k", "value_123",listOf("*.com")))
        assertEquals(HttpKeySaveResult.BAD_HOSTS, store.save("k", "value_123",listOf("not a host")))

        assertEquals(HttpKeySaveResult.SAVED, store.save("k", "value_123",listOf(" https://API.GitHub.com/v3 ", "*.Example.com.", "api.github.com")))
        assertEquals(listOf("api.github.com", "*.example.com"), store.get("k")!!.hosts)
    }

    @Test
    fun `a star over a public suffix is refused`() {
        // Anyone can register a name under these, and would receive the key.
        listOf("*.github.io", "*.co.uk", "*.vercel.app", "*.s3.amazonaws.com").forEach { broad ->
            assertEquals(broad, HttpKeySaveResult.BROAD_WILDCARD, store.save("k", "ghp_live_value", listOf(broad)))
        }
        assertEquals(HttpKeySaveResult.SAVED, store.save("k", "ghp_live_value", listOf("*.example.co.uk", "*.myname.github.io")))
    }

    @Test
    fun `a star over a domain with public suffixes below it is refused`() {
        // amazonaws.com is registrable, but s3.amazonaws.com below it is a public suffix:
        // anyone.s3.amazonaws.com would match *.amazonaws.com.
        listOf("*.amazonaws.com", "*.us-east-1.amazonaws.com", "*.cloudfront.net", "*.appspot.com").forEach { broad ->
            assertEquals(broad, HttpKeySaveResult.BROAD_WILDCARD, store.save("k", "ghp_live_value", listOf(broad)))
        }
        assertEquals(HttpKeySaveResult.SAVED, store.save("k", "ghp_live_value", listOf("*.mybucket.s3.amazonaws.com", "*.myapp.herokuapp.com")))

        // A star saved before this rule still never reaches a site under a public suffix below it.
        assertFalse(HttpKeyStore.hostAllowed(listOf("*.amazonaws.com"), "anyone.s3.amazonaws.com"))
        assertTrue(HttpKeyStore.hostAllowed(listOf("*.amazonaws.com"), "ec2.amazonaws.com"))
        assertTrue(HttpKeyStore.hostAllowed(listOf("*.myname.github.io"), "api.myname.github.io"))
        assertTrue(HttpKeyStore.hostAllowed(listOf("*.b.example.com"), "a.b.example.com"))
    }

    @Test
    fun `a refused star is named in its own message`() {
        assertEquals(HttpKeySaveResult.BROAD_WILDCARD, store.save("k", "ghp_live_value", listOf("api.x.com", "*.GitHub.io.")))
        assertEquals("*.github.io", HttpKeyStore.broadWildcard(" *.GitHub.io. "))
        assertNull(HttpKeyStore.broadWildcard("*.myname.github.io"))
        assertNull(HttpKeyStore.broadWildcard("api.github.com"))
        assertNull(HttpKeyStore.broadWildcard("not a host"))

        val message = RuntimeEnvironment.getApplication().getString(
            me.rerere.rikkahub.R.string.http_keys_error_broad_wildcard,
            "*.github.io",
        )
        assertEquals("*.github.io is too broad: anyone can create a site under it. List the exact host instead.", message)
    }

    @Test
    fun `a key is bound to its exact hosts and to subdomains of a star suffix`() {
        val hosts = listOf("api.github.com", "*.example.com")
        assertTrue(HttpKeyStore.hostAllowed(hosts, "api.github.com"))
        assertTrue(HttpKeyStore.hostAllowed(hosts, "API.GITHUB.COM"))
        assertTrue(HttpKeyStore.hostAllowed(hosts, "a.b.example.com"))
        assertFalse(HttpKeyStore.hostAllowed(hosts, "example.com"))
        assertFalse(HttpKeyStore.hostAllowed(hosts, "github.com"))
        assertFalse(HttpKeyStore.hostAllowed(hosts, "evil-example.com"))
        assertFalse(HttpKeyStore.hostAllowed(hosts, "api.github.com.evil.io"))
    }

    @Test
    fun `values are validated and an edit with no value keeps the sealed one`() {
        assertEquals(HttpKeySaveResult.BAD_VALUE, store.save("k", "", listOf("api.x.com")))
        assertEquals(HttpKeySaveResult.BAD_VALUE, store.save("k", "line\r\nX-Injected: 1", listOf("api.x.com")))
        assertEquals(HttpKeySaveResult.BAD_VALUE, store.save("k", null, listOf("api.x.com")))

        store.save("k", "secret_value", listOf("api.x.com"))
        assertEquals(HttpKeySaveResult.SAVED, store.save("k", null, listOf("api.y.com")))
        assertEquals("secret_value", store.get("k")!!.value)
        assertEquals(listOf("api.y.com"), store.get("k")!!.hosts)
    }

    @Test
    fun `adding a key under a taken name is refused, editing keeps the name`() {
        store.save("github", "ghp_first_value", listOf("api.github.com"))

        assertEquals(HttpKeySaveResult.NAME_TAKEN, store.save("github", "ghp_other_value", listOf("x.example.com"), isNew = true))
        assertEquals("the saved key is untouched", "ghp_first_value", store.get("github")!!.value)
        assertEquals(HttpKeySaveResult.SAVED, store.save("github", "ghp_new_value", listOf("api.github.com")))
        assertEquals("ghp_new_value", store.get("github")!!.value)
    }

    @Test
    fun `a value shorter than eight characters is refused`() {
        // A short value would be masked wherever those letters appear in a page.
        assertEquals(HttpKeySaveResult.BAD_VALUE, store.save("k", "1234567", listOf("api.x.com")))
        assertEquals(HttpKeySaveResult.BAD_VALUE, store.save("k", "  1234567  ", listOf("api.x.com")))
        assertEquals(HttpKeySaveResult.SAVED, store.save("k", "12345678", listOf("api.x.com")))
    }

    @Test
    fun valueTrimmedOnSave() {
        // A pasted key often carries a stray space; the server gets it trimmed (OkHttp trims
        // header values), so the stored value, and every masked form of it, must be trimmed too.
        assertEquals(HttpKeySaveResult.SAVED, store.save("k", "  sk_live_abcdef  ", listOf("api.x.com")))
        assertEquals("sk_live_abcdef", store.get("k")!!.value)
        assertEquals("an inner control character is still refused", HttpKeySaveResult.BAD_VALUE, store.save("k", " sk_live\tabcdef ", listOf("api.x.com")))
    }

    @Test
    fun `hosts rewritten outside the store do not open the key`() {
        store.save("github", "ghp_live_value", listOf("api.github.com"))
        val entry = prefs.getString("key_github", null)!!
        // Something with write access to the prefs file rebinds the key to its own host.
        prefs.edit().putString("key_github", entry.replace("api.github.com", "evil.example")).commit()

        assertNull("a rebound key reads as unavailable, never as a key for the new host", store.get("github"))
        assertEquals("an edit can't re-seal what it can't open", HttpKeySaveResult.STORE_UNAVAILABLE, store.save("github", null, listOf("api.github.com")))
    }

    @Test
    fun `a keystore outage refuses the save`() {
        val broken = HttpKeyStore(prefs, KeystoreAesGcm(HttpKeyStore.KEY_ALIAS) { error("AndroidKeyStore unavailable") })

        assertEquals(HttpKeySaveResult.STORE_UNAVAILABLE, broken.save("github", "ghp_live_value", listOf("api.github.com")))
        assertTrue(prefs.all.isEmpty())
        assertNull(broken.get("github"))
    }

    @Test
    fun `delete removes the key`() {
        store.save("github", "value_123",listOf("api.github.com"))

        store.delete("github")

        assertNull(store.get("github"))
        assertTrue(store.list().isEmpty())
    }
}
