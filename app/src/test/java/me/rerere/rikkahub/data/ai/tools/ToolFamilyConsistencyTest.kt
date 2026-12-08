package me.rerere.rikkahub.data.ai.tools

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R4.11: tools that do the same kind of thing carry the same grant rules. The rules live in
 * several name lists, and a new tool added to one family but not another list drifted
 * (write_text_file vs write_binary_file, browser_type vs its device twin). The families are listed
 * once, in [TOOL_FAMILIES]; a tool added to a family must match its siblings here.
 */
class ToolFamilyConsistencyTest {

    private data class Rules(val asks: Boolean, val always: Boolean, val unattended: Boolean)

    private fun rulesOf(name: String) = Rules(
        asks = ToolApprovalDefaults.requiresApproval(name),
        always = ToolApprovalDefaults.allowsAlwaysAllow(name),
        unattended = ToolApprovalDefaults.allowedUnattended(name),
    )

    @Test
    fun `every member of a family has the same grant rules`() {
        val drift = TOOL_FAMILIES.mapNotNull { (family, members) ->
            val byRules = members.groupBy(::rulesOf)
            if (byRules.size <= 1) null else "$family: " + byRules.entries.joinToString("; ") { (rules, names) -> "$names -> $rules" }
        }
        assertTrue(drift.joinToString("\n"), drift.isEmpty())
    }

    @Test
    fun `every family member is a classified tool`() {
        val unknown = TOOL_FAMILIES.values.flatten().filter { it !in TOOL_POLICY_CLASSES }
        assertTrue("unclassified: $unknown", unknown.isEmpty())
    }
}
