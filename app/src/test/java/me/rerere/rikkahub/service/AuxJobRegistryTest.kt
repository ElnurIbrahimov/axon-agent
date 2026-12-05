package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class AuxJobRegistryTest {
    @Test
    fun `launching the same key twice cancels the first`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val registry = AuxJobRegistry()
        val conversationId = Uuid.random()
        try {
            val first = registry.launch(scope, conversationId, AuxJobKind.TITLE) { awaitCancellation() }
            val second = registry.launch(scope, conversationId, AuxJobKind.TITLE) { awaitCancellation() }

            assertTrue(first.isCancelled)
            assertFalse(second.isCancelled)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `different conversations are independent`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val registry = AuxJobRegistry()
        val conversationA = Uuid.random()
        val conversationB = Uuid.random()
        try {
            val jobA = registry.launch(scope, conversationA, AuxJobKind.TITLE) { awaitCancellation() }
            val jobB = registry.launch(scope, conversationB, AuxJobKind.TITLE) { awaitCancellation() }

            registry.cancelAll(conversationA)

            assertTrue(jobA.isCancelled)
            assertFalse(jobB.isCancelled)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `a new turn stops the old helpers but not its memory work`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val registry = AuxJobRegistry()
        val conversationId = Uuid.random()
        val otherConversationId = Uuid.random()
        try {
            val title = registry.launch(scope, conversationId, AuxJobKind.TITLE) { awaitCancellation() }
            val companion = registry.launch(scope, conversationId, AuxJobKind.COMPANION) { awaitCancellation() }
            val extraction = registry.launch(scope, conversationId, AuxJobKind.EXTRACTION) { awaitCancellation() }
            val distill = registry.launch(scope, conversationId, AuxJobKind.COMPACTION_DISTILL) { awaitCancellation() }
            val otherTitle = registry.launch(scope, otherConversationId, AuxJobKind.TITLE) { awaitCancellation() }

            // Mirrors ChatService.beginMainGeneration right before a new main generation starts.
            registry.cancelForNewTurn(conversationId)

            assertTrue(title.isCancelled)
            assertTrue(companion.isCancelled)
            assertFalse(extraction.isCancelled)
            assertFalse(distill.isCancelled)
            assertFalse(otherTitle.isCancelled)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `two turns' extractions both run`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val registry = AuxJobRegistry()
        val conversationId = Uuid.random()
        try {
            val turnN = registry.launch(scope, conversationId, AuxJobKind.EXTRACTION) { awaitCancellation() }
            registry.cancelForNewTurn(conversationId)
            val turnNext = registry.launch(scope, conversationId, AuxJobKind.EXTRACTION) { awaitCancellation() }

            assertFalse(turnN.isCancelled)
            assertFalse(turnNext.isCancelled)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `the chat going away stops extraction too`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val registry = AuxJobRegistry()
        val conversationId = Uuid.random()
        val otherConversationId = Uuid.random()
        try {
            val title = registry.launch(scope, conversationId, AuxJobKind.TITLE) { awaitCancellation() }
            val extraction = registry.launch(scope, conversationId, AuxJobKind.EXTRACTION) { awaitCancellation() }
            val distill = registry.launch(scope, conversationId, AuxJobKind.COMPACTION_DISTILL) { awaitCancellation() }
            val otherExtraction = registry.launch(scope, otherConversationId, AuxJobKind.EXTRACTION) { awaitCancellation() }

            // Mirrors ChatService.markDeletedAndTearDown.
            registry.cancelAll(conversationId)

            assertTrue(title.isCancelled)
            assertTrue(extraction.isCancelled)
            assertTrue(distill.isCancelled)
            assertFalse(otherExtraction.isCancelled)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `a completed job deregisters itself instead of leaking`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val registry = AuxJobRegistry()
        val conversationId = Uuid.random()
        try {
            val done = CompletableDeferred<Unit>()
            val job = registry.launch(scope, conversationId, AuxJobKind.TITLE) { done.await() }
            assertTrue(registry.isTracked(conversationId, AuxJobKind.TITLE))

            done.complete(Unit)
            job.join()

            assertFalse(registry.isTracked(conversationId, AuxJobKind.TITLE))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `finished memory work leaves no entry for its chat`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val registry = AuxJobRegistry()
        val conversationId = Uuid.random()
        try {
            val first = CompletableDeferred<Unit>()
            val second = CompletableDeferred<Unit>()
            val extraction = registry.launch(scope, conversationId, AuxJobKind.EXTRACTION) { first.await() }
            val distill = registry.launch(scope, conversationId, AuxJobKind.COMPACTION_DISTILL) { second.await() }
            assertTrue(registry.hasMemoryWork(conversationId))

            first.complete(Unit)
            extraction.join()
            assertTrue("the distillation still runs", registry.hasMemoryWork(conversationId))

            second.complete(Unit)
            distill.join()
            assertFalse(registry.hasMemoryWork(conversationId))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `a cancelled job deregisters itself instead of leaking`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val registry = AuxJobRegistry()
        val conversationId = Uuid.random()
        try {
            val job = registry.launch(scope, conversationId, AuxJobKind.TITLE) { awaitCancellation() }
            registry.cancelAll(conversationId)
            job.join()

            assertFalse(registry.isTracked(conversationId, AuxJobKind.TITLE))
        } finally {
            scope.cancel()
        }
    }
}
