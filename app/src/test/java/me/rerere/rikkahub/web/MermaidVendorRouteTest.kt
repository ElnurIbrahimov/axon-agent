package me.rerere.rikkahub.web

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsBytes
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The web workbench's preview page draws Mermaid with the copy the APK already ships for the
 * app's own diagram view, instead of importing it from a CDN. The phone serves that file at
 * /vendor/mermaid.min.js without a sign-in (the sandboxed preview page has no token), typed as a
 * script so the browser runs it under nosniff.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MermaidVendorRouteTest {
    @get:Rule val temporary = TemporaryFolder()

    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun `the bundled mermaid is served as a script with no sign-in`() = testApplication {
        val sessions = WebSessions(temporary.root.resolve(WebSessions.FILE_NAME))
        application {
            // The gate answers a refusal as JSON, as the real server's content negotiation does.
            install(ContentNegotiation) { json(JsonInstant) }
            installWebAuthGate(
                filesDir = temporary.root,
                webSessions = sessions,
                passwordProvider = { "Leonie-7-river" },
            )
            routing { mermaidVendorRoute(context) }
        }

        val response = client.get(MERMAID_VENDOR_PATH)

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(ContentType.Text.JavaScript, response.contentType()?.withoutParameters())
        val bundled = context.assets.open("html/mermaid.min.js").use { it.readBytes() }
        val served = response.bodyAsBytes()
        assertEquals("the APK's own file is served whole", bundled.size, served.size)
        assertTrue("the APK's own file is served unchanged", served.contentEquals(bundled))
        assertTrue("it defines the global the preview page reads", served.decodeToString().contains("globalThis[\"mermaid\"]"))
    }

    @Test
    fun `the api next to it still needs a sign-in`() = testApplication {
        val sessions = WebSessions(temporary.root.resolve(WebSessions.FILE_NAME))
        application {
            // The gate answers a refusal as JSON, as the real server's content negotiation does.
            install(ContentNegotiation) { json(JsonInstant) }
            installWebAuthGate(
                filesDir = temporary.root,
                webSessions = sessions,
                passwordProvider = { "Leonie-7-river" },
            )
            routing { mermaidVendorRoute(context) }
        }

        // The same file asked for under /api is behind the gate like every other API path.
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api$MERMAID_VENDOR_PATH").status)
    }
}
