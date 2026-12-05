package me.rerere.rikkahub.subagent

import me.rerere.rikkahub.data.ai.tools.DeviceLock
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import kotlin.uuid.Uuid

/**
 * Batch 4 Team - what a teammate may use, as the add sheet offers it. Every preset is made of
 * tools that run with nobody there to approve them (a sub-agent runs headless), except
 * [READ_PAGES]: page reads are web egress and only run with his per-agent grant
 * ([SubAgentProfile.readsWeb]), which the preset sets.
 */
enum class SubAgentAbility(val tools: List<String>, val readsWeb: Boolean = false) {
    WEB_SEARCH(listOf("search_web")),
    READ_PAGES(listOf("web_fetch", "web_extract"), readsWeb = true),
    RESEARCH_DIGEST(listOf("research_digest")),
    WORKSPACE_READ(listOf("workspace_read_file", "workspace_read_folder")),
}

/** The starting points of the add sheet besides Blank, a linked assistant and a shared one. */
enum class SubAgentTemplateKind { RESEARCHER, WRITER, CRITIC, CODER, SCEPTIC }

/**
 * One template: a default name, sculpture and colour, the line the main agent routes on, a short
 * persona (its instructions), its abilities and its limits. [otherModelFamily]: suggest a model
 * from another family than the main agent's (a reviewer on the same model shares its blind spots).
 */
data class SubAgentTemplate(
    val kind: SubAgentTemplateKind,
    val title: String,
    val accent: String,
    val look: TeammateLook,
    val description: String,
    val persona: String,
    val abilities: Set<SubAgentAbility>,
    val maxTrips: Int,
    val timeoutSeconds: Int,
    val maxTokensPerRun: Int?,
    val memory: String = SubAgentTemplates.MEMORY_NONE,
    val autoDelegate: Boolean = true,
    val otherModelFamily: Boolean = false,
)

object SubAgentTemplates {

    const val MEMORY_NONE = "none"
    const val MEMORY_SHARED = "shared"
    const val MEMORY_OWN = "own"

    /** The line the main agent routes on. */
    const val DESCRIPTION_MAX = 120

    /** Limit choices the sheet offers; a stored value off this grid is shown as its own choice. */
    val STEP_CHOICES: List<Int> = listOf(4, 8, 12, 20, 30)
    val MINUTE_CHOICES: List<Int> = listOf(2, 5, 10, 20, 30)
    /** Null = no token cap. */
    val TOKEN_CHOICES: List<Int?> = listOf(null, 30_000, 60_000, 100_000, 200_000)

    val all: List<SubAgentTemplate> = listOf(
        SubAgentTemplate(
            kind = SubAgentTemplateKind.RESEARCHER,
            title = "Researcher",
            accent = "slate",
            look = TeammateLook("stone", "gold"),
            description = "Finds facts and sources on the web and reports them with links.",
            persona = """
                You are a researcher. Find what is true and where it is written.
                Search widely, then open the best two to five sources yourself; never cite a page you did not read.
                Prefer primary sources, papers and official docs over blogs and SEO pages.
                Hand back: the answer in two or three sentences, then the key facts as bullets, each with its link, then what you could not confirm.
                When sources disagree, say so plainly.
            """.trimIndent(),
            abilities = setOf(SubAgentAbility.WEB_SEARCH, SubAgentAbility.READ_PAGES, SubAgentAbility.RESEARCH_DIGEST),
            maxTrips = 20,
            timeoutSeconds = 600,
            maxTokensPerRun = 100_000,
        ),
        SubAgentTemplate(
            kind = SubAgentTemplateKind.WRITER,
            title = "Writer",
            accent = "plum",
            look = TeammateLook("spark", "satin"),
            description = "Drafts and polishes text (emails, posts, summaries) in the voice you ask for.",
            persona = """
                You are a writer. Turn the brief into clean, finished text in the voice it asks for; plain and warm if it names none.
                Lead with the point. Cut filler. Short sentences, concrete words.
                Never invent a fact: where the brief lacks one, leave a [bracketed gap].
                Hand back only the text, then one line on any choice the reader should check.
            """.trimIndent(),
            abilities = emptySet(),
            maxTrips = 4,
            timeoutSeconds = 300,
            maxTokensPerRun = 30_000,
        ),
        SubAgentTemplate(
            kind = SubAgentTemplateKind.CRITIC,
            title = "Critic",
            accent = "ochre",
            look = TeammateLook("ring", "satin"),
            description = "Reviews a draft, plan or idea and names its weakest points, each with a fix.",
            persona = """
                You are a critic. Find what is weak in the work you are given: wrong claims, gaps in logic, unclear writing, missed cases, risks.
                Rank the problems by how much they matter and give each one a concrete fix.
                Do not rewrite the whole thing and do not praise for the sake of it.
                If it is genuinely good, say so in one line and name the single best improvement.
            """.trimIndent(),
            abilities = emptySet(),
            maxTrips = 4,
            timeoutSeconds = 300,
            maxTokensPerRun = 30_000,
        ),
        SubAgentTemplate(
            kind = SubAgentTemplateKind.CODER,
            title = "Coder",
            accent = "teal",
            look = TeammateLook("pebble", "speckled"),
            description = "Reads the code in your workspace and proposes exact, minimal changes.",
            persona = """
                You are a coder. Read the code you are pointed at before you suggest anything, and match its style.
                Propose the smallest change that works, as exact edits: the file, the lines to replace, the new code.
                Say how to check it. Flag what you are unsure of instead of guessing an API.
                You cannot run code, so never claim a change was tested.
            """.trimIndent(),
            abilities = setOf(SubAgentAbility.WORKSPACE_READ, SubAgentAbility.WEB_SEARCH),
            maxTrips = 12,
            timeoutSeconds = 600,
            maxTokensPerRun = 100_000,
        ),
        SubAgentTemplate(
            kind = SubAgentTemplateKind.SCEPTIC,
            title = "Sceptic",
            accent = "indigo",
            look = TeammateLook("ring", "speckled"),
            description = "Checks claims and numbers against independent sources before they reach you.",
            persona = """
                You are the sceptic. Treat every claim you are given as unproven until you have seen evidence.
                For each one, look for independent confirmation and for sources that contradict it.
                Mark each claim Confirmed, Doubtful or False, with the reason and a link.
                Call out numbers without a source, hidden assumptions and conclusions that are too good to be true.
                Be brief and specific. No hedging.
            """.trimIndent(),
            abilities = setOf(SubAgentAbility.WEB_SEARCH, SubAgentAbility.READ_PAGES),
            maxTrips = 12,
            timeoutSeconds = 300,
            maxTokensPerRun = 60_000,
            otherModelFamily = true,
        ),
    )

    fun of(kind: SubAgentTemplateKind): SubAgentTemplate = all.first { it.kind == kind }

    /** The tool names of [abilities], in the presets' order, without repeats. */
    fun toolsOf(abilities: Set<SubAgentAbility>): List<String> =
        SubAgentAbility.entries.filter { it in abilities }.flatMap { it.tools }.distinct()

    /**
     * A new roster entry from [template]: its name made unique against [takenNames] ("Researcher
     * 2"), and [modelId] when the sheet picked one (the sceptic's other family); null = the main
     * agent's model.
     */
    fun profile(template: SubAgentTemplate, takenNames: Collection<String>, modelId: Uuid? = null): SubAgentProfile =
        SubAgentProfile(
            id = Uuid.random(),
            name = uniqueName(template.title, takenNames),
            description = template.description.take(DESCRIPTION_MAX),
            systemPrompt = template.persona,
            modelId = modelId,
            enabled = true,
            avatar = null,
            look = template.look,
            accent = template.accent,
            tools = toolsOf(template.abilities),
            readsWeb = template.abilities.any { it.readsWeb },
            memory = template.memory,
            maxTrips = template.maxTrips,
            timeoutSeconds = template.timeoutSeconds,
            maxTokensPerRun = template.maxTokensPerRun,
            autoDelegate = template.autoDelegate,
        )

    /** [wanted], or "[wanted] 2", "3"... when the name is taken (any case). */
    fun uniqueName(wanted: String, taken: Collection<String>): String {
        val base = wanted.trim()
        val used = taken.map { it.trim().lowercase() }.toSet()
        if (base.lowercase() !in used) return base
        var n = 2
        while ("$base $n".lowercase() in used) n++
        return "$base $n"
    }

    /**
     * The first model of another family than [mainFamily], from [options] (model id, family key)
     * in his own order; null when the main family is unknown or he has no other family.
     */
    fun otherFamilyModel(mainFamily: String?, options: List<Pair<Uuid, String>>): Uuid? {
        if (mainFamily == null) return null
        return options.firstOrNull { (_, family) -> family != mainFamily }?.first
    }

    // ---- abilities ----

    /** Extra read tools "Custom" may offer, before the unattended filter ([offerable]). */
    private val CUSTOM_CANDIDATES: List<String> = listOf(
        "search_web", "research_digest", "research_history",
        "workspace_read_file", "workspace_read_folder",
        "memory_search", "get_weather", "get_time_info", "skill_get_content",
        "calendar_query", "find_files", "file_info", "list_files",
        "conversation_search", "recent_chats",
    )

    /**
     * Whether a teammate may be given [tool] as a plain ability: it runs with nobody there to
     * approve it (no ask-every-time tool, nothing unattended runs refuse), and it never drives or
     * reads the screen. Page reads are not offerable this way; [SubAgentAbility.READ_PAGES] is
     * their grant.
     */
    fun offerable(tool: String): Boolean =
        !tool.startsWith("mcp__") &&
            tool !in ToolApprovalDefaults.ALWAYS_ASK &&
            tool !in DeviceLock.SCREEN_TOOLS &&
            tool !in ToolApprovalDefaults.SCOPED_SCREEN_TOOLS &&
            ToolApprovalDefaults.allowedUnattended(tool)

    /** The tools "Custom" offers, in a stable order. */
    fun customChoices(): List<String> = CUSTOM_CANDIDATES.filter(::offerable)

    /** The presets [tools] fully contains (null = the safe default: no preset shows as picked). */
    fun abilitiesOf(tools: List<String>?): Set<SubAgentAbility> {
        if (tools == null) return emptySet()
        return SubAgentAbility.entries.filter { ability -> ability.tools.all { it in tools } }.toSet()
    }

    /** Reads of his own data; a teammate that has any of them never also reads pages. */
    fun readsPrivate(tools: Collection<String>): Boolean = tools.any { it in SubAgentToolScopes.PRIVATE_READS }

    /**
     * [profile] with [ability] switched [on]. The first pick turns the safe default into an
     * explicit list. Reading pages and reading his own data never go together (read, then fetch a
     * URL carrying it): picking one drops the other.
     */
    fun withAbility(profile: SubAgentProfile, ability: SubAgentAbility, on: Boolean): SubAgentProfile {
        val current = profile.tools.orEmpty()
        if (!on) {
            val left = current - ability.tools.toSet()
            return profile.copy(tools = left, readsWeb = if (ability.readsWeb) false else profile.readsWeb)
        }
        var tools = (current + ability.tools).distinct()
        var readsWeb = profile.readsWeb || ability.readsWeb
        if (ability.readsWeb) {
            tools = tools.filterNot { it in SubAgentToolScopes.PRIVATE_READS }
        } else if (readsPrivate(ability.tools)) {
            tools = tools - SubAgentAbility.READ_PAGES.tools.toSet()
            readsWeb = false
        }
        return profile.copy(tools = tools, readsWeb = readsWeb)
    }

    /** [profile] with one custom [tool] switched [on] (only [offerable] ones are ever added). */
    fun withTool(profile: SubAgentProfile, tool: String, on: Boolean): SubAgentProfile {
        val current = profile.tools.orEmpty()
        if (!on) return profile.copy(tools = current - tool)
        if (!offerable(tool)) return profile
        var tools = (current + tool).distinct()
        var readsWeb = profile.readsWeb
        if (tool in SubAgentToolScopes.PRIVATE_READS) {
            tools = tools - SubAgentAbility.READ_PAGES.tools.toSet()
            readsWeb = false
        }
        return profile.copy(tools = tools, readsWeb = readsWeb)
    }

    /** Whether switching [ability] on would drop something already picked (the sheet says why). */
    fun abilityDrops(profile: SubAgentProfile, ability: SubAgentAbility): Boolean {
        val tools = profile.tools.orEmpty()
        return when {
            ability.readsWeb -> readsPrivate(tools)
            readsPrivate(ability.tools) -> profile.readsWeb
            else -> false
        }
    }
}
