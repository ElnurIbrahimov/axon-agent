package me.rerere.rikkahub.data.ai.memory

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import me.rerere.rikkahub.data.ai.buildMemoryPrompt
import me.rerere.rikkahub.data.ai.memory.belief.BeliefSource
import me.rerere.rikkahub.data.ai.memory.belief.BeliefView
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.repository.Supersession
import me.rerere.rikkahub.data.repository.extractEntityCandidates
import me.rerere.rikkahub.data.repository.normalizeEntityName
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The memory exam: what a turn is actually shown, judged against how a careful person would
 * keep notes. Each case passes or fails; the score is printed and written to
 * build/memory-exam/latest.txt, and [EXAM_FLOOR] only ever goes up as fixes land. A case that
 * fails today is a target, not a bug in this file.
 *
 * Sets: update (a fact that changed), temporal (when things happen), abstention, preference
 * (standing preferences are applied, not just "referenced"), names (any alphabet, one person
 * one key). The live half (real extractor, scripted life changes) is MemoryLifeEval.
 */
class MemoryExamTest {

    private val day = 24L * 60 * 60 * 1000
    private val now = System.currentTimeMillis()

    private data class Case(val set: String, val name: String, val passes: () -> Boolean)

    /** Every JSON object the memory section carries, with the header line that introduces its array. */
    private fun shownRows(prompt: String): List<Pair<String, JsonObject>> {
        val rows = mutableListOf<Pair<String, JsonObject>>()
        var i = 0
        while (i < prompt.length) {
            if (prompt[i] != '[') { i++; continue }
            var depth = 0
            var j = i
            while (j < prompt.length) {
                if (prompt[j] == '[') depth++
                if (prompt[j] == ']') { depth--; if (depth == 0) break }
                j++
            }
            val array = runCatching { Json.parseToJsonElement(prompt.substring(i, j + 1)) as? JsonArray }
                .onFailure { System.err.println("exam: unparsable block at $i: ${it.message}") }
                .getOrNull()
            val header = prompt.substring(0, i).trimEnd().substringAfterLast("**")
            array?.forEach { element -> (element as? JsonObject)?.let { rows += header to it } }
            i = j + 1
        }
        return rows
    }

    private fun shown(prompt: String, id: Int): Pair<String, JsonObject>? =
        shownRows(prompt).firstOrNull { (it.second["id"] as? JsonPrimitive)?.intOrNull == id }

    private fun belief(id: Int, source: BeliefSource, confidence: Double, hedge: String? = null) = BeliefView(
        memoryId = id, source = source, hedge = hedge, conf0 = confidence, confidence = confidence,
        support = 0, against = 0, lastTestedAt = null, nextTestAt = null, labileUntil = null,
        hyperStage = 0, quiet = false, backfilled = true,
    )

    private fun howOf(prompt: String, id: Int): String? =
        (shown(prompt, id)?.second?.get("how") as? JsonPrimitive)?.content

    private val cases = listOf(
        Case("update", "a fact that changed: the old value is hidden or marked outdated") {
            val rows = listOf(
                AssistantMemory(id = 2, content = "User moved to Berlin", createdAt = now - day),
                AssistantMemory(id = 1, content = "User lives in Baku", createdAt = now - 200 * day, tags = "suspect:stale"),
            )
            val old = shown(buildMemoryPrompt(rows), 1)
            // M2 serves a superseded row with a "may be outdated - see #id" note.
            old == null || old.second.containsKey("stale") ||
                (old.second["note"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.contains("outdated") == true
        },
        Case("update", "an edited fact carries what it replaced") {
            val rows = listOf(AssistantMemory(id = 3, content = "User works at the bank", createdAt = now - day))
            val previous = mapOf(3 to Supersession(previousContent = "User works at PASHA Bank", reason = "update", validTo = now - day))
            shown(buildMemoryPrompt(rows, previous = previous), 3)?.second?.containsKey("previous") == true
        },
        Case("temporal", "a relative date reads as a real date once it has passed") {
            val rows = listOf(
                AssistantMemory(id = 4, content = "User has a dentist appointment tomorrow", createdAt = now - 10 * day, tags = "kind:event"),
            )
            val row = shown(buildMemoryPrompt(rows), 4)?.second
            row != null && (row.containsKey("event") || Regex("""\d{4}-\d{2}-\d{2}""").containsMatchIn(row.toString()))
        },
        Case("temporal", "an old fact carries its date") {
            val rows = listOf(AssistantMemory(id = 5, content = "User's car is a Toyota", createdAt = now - 120 * day))
            shown(buildMemoryPrompt(rows), 5)?.second?.containsKey("as_of") == true
        },
        Case("abstention", "nothing recalled means no memory section at all") {
            buildMemoryPrompt(emptyList()).isEmpty()
        },
        Case("preference", "a standing preference sits under an apply-it heading") {
            val rows = listOf(
                AssistantMemory(id = 6, content = "User wants answers without bullet lists", createdAt = now - day, tags = "kind:preference"),
                AssistantMemory(id = 7, content = "User's sister lives in Ganja", createdAt = now - day, tags = "kind:fact"),
            )
            val pref = shown(buildMemoryPrompt(rows), 6)
            pref != null && pref.first.contains("apply", ignoreCase = true)
        },
        Case("names", "İlqar and ilqar are one person") {
            normalizeEntityName("İlqar") == normalizeEntityName("ilqar")
        },
        Case("names", "an Azerbaijani name is found") {
            "Şəbnəm" in extractEntityCandidates("Had lunch with Şəbnəm near the office")
        },
        Case("names", "a Cyrillic name is found") {
            "Кирилл" in extractEntityCandidates("Called Кирилл about the contract")
        },
        Case("names", "a two-word place stays one name") {
            "New York" in extractEntityCandidates("Flying to New York next month")
        },
        Case("belief", "his hedge is kept in the how line") {
            val rows = listOf(AssistantMemory(id = 20, content = "User's dentist appointment is on 15 Dec", createdAt = now - day))
            val beliefs = mapOf(20 to belief(20, BeliefSource.SAID, 0.40, hedge = "maybe"))
            howOf(buildMemoryPrompt(rows, beliefs = beliefs), 20)?.contains("'maybe'") == true
        },
        Case("belief", "two dentist visits on different days are both served") {
            val rows = listOf(
                AssistantMemory(id = 21, content = "User has a dentist appointment on 3 March", createdAt = now - day, tags = "kind:event"),
                AssistantMemory(id = 22, content = "User has a dentist appointment on 5 March", createdAt = now - day, tags = "kind:event"),
            )
            val prompt = buildMemoryPrompt(rows)
            shown(prompt, 21) != null && shown(prompt, 22) != null
        },
        Case("belief", "an inferred row is labelled as inferred") {
            val rows = listOf(AssistantMemory(id = 23, content = "User seems to do deep work in the mornings", createdAt = now - day))
            val beliefs = mapOf(23 to belief(23, BeliefSource.INFERRED, 0.50))
            howOf(buildMemoryPrompt(rows, beliefs = beliefs), 23)?.contains("inferred") == true
        },
    )

    @Test
    fun `memory exam score never drops`() {
        val results = cases.map { case ->
            val passed = runCatching { case.passes() }
                .onFailure { System.err.println("exam case threw: ${case.name}: $it") }
                .getOrDefault(false)
            case to passed
        }
        val passedCount = results.count { it.second }
        val report = buildString {
            appendLine("memory exam: $passedCount/${cases.size}")
            results.groupBy { it.first.set }.forEach { (set, rows) ->
                appendLine("  $set: ${rows.count { it.second }}/${rows.size}")
                rows.forEach { (case, ok) -> appendLine("    [${if (ok) "x" else " "}] ${case.name}") }
            }
        }
        println(report)
        runCatching { File("build/memory-exam").apply { mkdirs() }.resolve("latest.txt").writeText(report) }
            .onFailure { System.err.println("exam: could not write the report: $it") }
        assertTrue("memory exam fell below its floor ($EXAM_FLOOR):\n$report", passedCount >= EXAM_FLOOR)
    }

    private companion object {
        /** Raise this when a fix makes a case pass; never lower it. */
        const val EXAM_FLOOR = 13
    }
}
