package me.rerere.rikkahub.service.chat.turn

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Keeps the chat turn split. It was one function of 1,520 lines in ChatService, and every new kind
 * of retry made it longer. A new step of a turn goes into its own file in service/chat/turn, a new
 * kind of retry is a new [TurnNext]. The limits only go down; lower one when its file shrinks.
 */
class TurnLineBudgetTest {

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return dir
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    private val app = File(repoRoot(), "app/src/main/java/me/rerere/rikkahub")

    @Test
    fun `the two big files do not grow back`() {
        for ((path, budget) in BUDGETS) {
            val lines = File(app, path).useLines { it.count() }
            assertTrue("$path has $lines lines, over its budget of $budget: put the new code in a class of its own.", lines <= budget)
        }
    }

    @Test
    fun `the turn's files and functions stay short`() {
        val files = File(app, "service/chat/turn").listFiles { f: File -> f.extension == "kt" }!!.sortedBy { it.name }
        assertTrue("the turn's files are found", files.size >= 10)
        val tooLong = files.flatMap { file ->
            val lines = file.readLines()
            val functions = functionLengths(lines)
                .filter { (_, length) -> length > FUNCTION_BUDGET }
                .map { (name, length) -> "${file.name}: $name has $length lines (limit $FUNCTION_BUDGET)" }
            if (lines.size > FILE_BUDGET) functions + "${file.name} has ${lines.size} lines (limit $FILE_BUDGET)" else functions
        }
        assertEquals("split these at a natural seam", emptyList<String>(), tooLong)
    }

    @Test
    fun `a function is measured to its end`() {
        val code = listOf(
            "class Sample {",
            "    fun block(",
            "        a: Int,",
            "    ): Int {",
            "withContext(IO) {",
            "        }",
            "",
            "        return a",
            "    }",
            "",
            "    // The next one's comment.",
            "    private suspend fun List<Int>.expression(): Int = call(",
            "        { it },",
            "    )",
            "    fun chained() = call {",
            "unindented()",
            "    }.let { x ->",
            "        x",
            "    }",
            "    fun short() = 1",
            "    fun declared(",
            "        a: Int,",
            "    )",
            "}",
        )
        assertEquals(listOf("block" to 8, "expression" to 3, "chained" to 5, "short" to 1, "declared" to 3), functionLengths(code))
    }

    /**
     * Each function with its length. When the line that ends the parameter list opens a bracket, the
     * function ends at the line that closes it, as far left as the function itself: a line further left
     * in between (a badly indented one) does not end it. Any other ends before the next declaration.
     */
    private fun functionLengths(lines: List<String>): List<Pair<String, Int>> = lines.mapIndexedNotNull { start, line ->
        val found = FUNCTION.find(line) ?: return@mapIndexedNotNull null
        val indent = indentOf(line)
        val head = parametersEnd(lines, start, found.range.last)
        val after = head + 1 until lines.size
        val end = if (opens(lines[head])) {
            after.firstOrNull { i -> closesAt(lines[i], indent) && !opens(lines[i]) } ?: lines.lastIndex
        } else {
            val next = after.firstOrNull { i -> lines[i].isNotBlank() && indentOf(lines[i]) <= indent && !closesAt(lines[i], indent) }
            (head until (next ?: lines.size)).last { i -> lines[i].isNotBlank() }
        }
        found.groupValues[1] to end - start + 1
    }

    private fun indentOf(line: String): Int = line.length - line.trimStart().length

    private fun closesAt(line: String, indent: Int): Boolean =
        line.isNotBlank() && indentOf(line) == indent && line.trimStart()[0] in ")}"

    private fun opens(line: String): Boolean = line.trimEnd().let { it.endsWith("{") || it.endsWith("(") || it.endsWith("->") }

    /** The line on which the parameter list closes that opens at [at] in line [start]. */
    private fun parametersEnd(lines: List<String>, start: Int, at: Int): Int {
        var depth = 0
        for (i in start until lines.size) {
            val text = if (i == start) lines[i].drop(at) else lines[i]
            for (c in text) {
                if (c == '(') depth++
                if (c == ')' && --depth == 0) return i
            }
        }
        return start
    }

    private companion object {
        /** Measured 2026-12-22, when the turn had moved out of ChatService (4,854 lines before). */
        val BUDGETS = mapOf(
            "service/ChatService.kt" to 3251,
            "data/ai/GenerationLoop.kt" to 5210,
        )
        const val FILE_BUDGET = 400
        const val FUNCTION_BUDGET = 150

        val FUNCTION = Regex("""^ *(?:[a-z]+ )*fun (?:<[^>]*> )?(?:[\w<>?., ]+\.)?(\w+)\(""")
    }
}
