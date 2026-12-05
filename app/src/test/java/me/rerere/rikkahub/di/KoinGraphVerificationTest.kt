package me.rerere.rikkahub.di

import android.app.Application
import android.content.Context
import org.junit.Test
import org.koin.dsl.module
import org.koin.test.verify.verify

/**
 * Static DI-graph verification (crash-class guard, 2026-10-10 program Phase 1).
 *
 * The Timeline crash on 2026-10-08 was a Koin `NoDefinitionFoundException`
 * (ScheduledJobRunDao) that compiled cleanly and passed every JVM test - it only fired
 * when the user opened the screen. `Module.verify()` walks every registered definition
 * on the JVM and fails here instead, before any install.
 *
 * The [platformTypes] list declares types that are provided OUTSIDE the Koin graph or
 * passed inline by their definitions (verify() cannot see lambda bodies). It was
 * produced by an auto-discovery probe (one gradle run per type); keep additions
 * documented. A failure that is NOT in this list means a screen or service WILL crash on
 * open/resolve.
 *
 * There is no carve-out: the old one returned on the first erased-`List` miss, which ended
 * the walk about two-thirds of the way through the graph, so the definitions after it were
 * never checked. A collection a definition needs is wrapped in a named holder instead
 * (TimelineSourceList); a `List` parameter with a default value is skipped by verify().
 */
class KoinGraphVerificationTest {

    private val platformTypes = listOf(
        Context::class,
        Application::class,
        // Lambdas injected as constructor params (e.g. TelegramBotClient.tokenProvider,
        // codex token providers): definitions supply them inline.
        Function0::class,
        Function1::class,
        // A one-argument suspend lambda (TelegramOwnerDelivery.send / sentSince) compiles to Function2.
        Function2::class,
        // Inline-defaulted collaborator (object expression as a ctor default).
        me.rerere.rikkahub.skills.SkillTestRunner.Driver::class,
        // Built inline by their consumer's definition (McpManager self-constructs the
        // coordinator/status store; File/CoroutineScope are ambient call-site values).
        java.io.File::class,
        me.rerere.rikkahub.data.ai.mcp.McpOAuthCoordinator::class,
        me.rerere.rikkahub.data.ai.mcp.McpStatusStore::class,
        kotlinx.coroutines.CoroutineScope::class,
        // Built inline by the TimelineRepository definition from the TimelineSources factories.
        me.rerere.rikkahub.data.timeline.TimelineSourceList::class,
        // Ktor's HttpClient is built by the HttpClient(OkHttp) { } factory function inside its
        // definition; verify() only sees the class constructor, which takes an engine.
        io.ktor.client.engine.HttpClientEngine::class,
        // Supplied by Koin's ViewModel factory from the navigation entry at resolve time.
        androidx.lifecycle.SavedStateHandle::class,
    )

    /** The full production graph, verified as one unit so cross-module refs resolve. */
    private val allModules = module {
        includes(appModule, dataSourceModule, repositoryModule, viewModelModule)
    }

    @Test
    fun `the full koin graph resolves`() {
        allModules.verify(extraTypes = platformTypes)
    }
}
