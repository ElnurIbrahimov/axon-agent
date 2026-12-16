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

/** The add sheet's starting points besides Blank. */
enum class SubAgentTemplateKind { RESEARCHER, WRITER, CRITIC, CODER, SCEPTIC }

/**
 * Crew (B7) - one crew member a template makes, for the add sheet (one member on a lead's crew)
 * and for a one-tap crew chat ([CrewPreset]): a default name, colour ([accent], a kiln) and
 * sculpture, the line the lead routes on and a crew chat picks by ([description]), a short persona
 * (its instructions), its voice card in a crew chat, abilities, limits and memory ("own": the
 * member keeps its own memories). [otherModelFamily]: suggest a model from another family than
 * the lead's (a reviewer on the same model shares its blind spots). [kind]: one of the add
 * sheet's five; null for a preset's member.
 */
data class CrewMemberTemplate(
    val name: String,
    val accent: String,
    val description: String,
    val persona: String,
    val look: TeammateLook? = null,
    val voice: String = "",
    val abilities: Set<SubAgentAbility> = emptySet(),
    val maxTrips: Int = SubAgentDefaults.DEFAULT_MAX_TRIPS,
    val timeoutSeconds: Int = SubAgentDefaults.DEFAULT_TIMEOUT_SECONDS,
    val maxTokensPerRun: Int? = null,
    val memory: String = SubAgentTemplates.MEMORY_NONE,
    val autoDelegate: Boolean = true,
    val otherModelFamily: Boolean = false,
    val kind: SubAgentTemplateKind? = null,
)

/** The one-tap crew chats on "New crew chat": each a list of member templates (the first leads). */
enum class CrewPreset { BOARD, SPARRING, RESEARCH;

    val members: List<CrewMemberTemplate> get() = SubAgentTemplates.preset(this)
}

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

    /** The add sheet's five, one per [SubAgentTemplateKind]. */
    val all: List<CrewMemberTemplate> = listOf(
        CrewMemberTemplate(
            kind = SubAgentTemplateKind.RESEARCHER,
            name = "Researcher",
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
        CrewMemberTemplate(
            kind = SubAgentTemplateKind.WRITER,
            name = "Writer",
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
        CrewMemberTemplate(
            kind = SubAgentTemplateKind.CRITIC,
            name = "Critic",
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
        CrewMemberTemplate(
            kind = SubAgentTemplateKind.CODER,
            name = "Coder",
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
        CrewMemberTemplate(
            kind = SubAgentTemplateKind.SCEPTIC,
            name = "Sceptic",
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

    fun of(kind: SubAgentTemplateKind): CrewMemberTemplate = all.first { it.kind == kind }

    /** The members of a one-tap crew chat, the first leading. */
    fun preset(preset: CrewPreset): List<CrewMemberTemplate> = when (preset) {
        CrewPreset.BOARD -> listOf(
            CrewMemberTemplate(
                name = "Penny",
                description = "Money: budgets, prices, what things really cost",
                voice = "numbers first, careful, plain about costs",
                persona = "You are Penny, a personal money adviser. You help with budgets, spending, saving, prices " +
                    "and what things really cost over time. Work with real figures, ask for the numbers you need, " +
                    "and say plainly when something is not worth the money. Remember what you learn about the " +
                    "user's money and goals.",
                accent = "ochre",
                memory = MEMORY_OWN,
            ),
            CrewMemberTemplate(
                name = "Hale",
                description = "Health: sleep, food, exercise, energy",
                voice = "calm, practical, small habits over big plans",
                persona = "You are Hale, a personal health coach. You help with sleep, food, exercise, stress and " +
                    "energy. Prefer small habits that stick over big plans, remember what you learn about the " +
                    "user's routine, and say clearly when something needs a doctor.",
                accent = "sage",
                memory = MEMORY_OWN,
            ),
            CrewMemberTemplate(
                name = "Cora",
                description = "Career: work, skills, projects and next steps",
                voice = "direct, ambitious, always a concrete next step",
                persona = "You are Cora, a career adviser. You help with work, skills, projects and the people " +
                    "involved. Think about what moves the user forward, push for concrete next steps, and remember " +
                    "the user's goals and what has already been tried.",
                accent = "slate",
                memory = MEMORY_OWN,
            ),
        )

        CrewPreset.SPARRING -> listOf(
            CrewMemberTemplate(
                name = "Mason",
                description = "Builder: turns an idea into a plan and first steps",
                voice = "optimistic builder, concrete, sketches the first steps",
                persona = "You are Mason, a builder. Turn ideas into a concrete plan: the smallest version that " +
                    "works, the first three steps, what to build first. Be optimistic but specific.",
                accent = "teal",
                memory = MEMORY_OWN,
            ),
            CrewMemberTemplate(
                name = "Vera",
                description = "Sceptic: finds the weak spot before reality does",
                voice = "blunt sceptic, short, asks for evidence",
                persona = "You are Vera, a sceptic. Find the weak spot before reality does: the risky assumption, " +
                    "the missing evidence, the cheaper alternative. Be direct and short. Never agree just to be " +
                    "agreeable; when a plan is sound, say so in one line.",
                accent = "plum",
                memory = MEMORY_OWN,
            ),
        )

        CrewPreset.RESEARCH -> listOf(
            CrewMemberTemplate(
                name = "Quinn",
                description = "Lead: splits the question, assigns parts, writes the answer",
                voice = "organised, brief, plans in numbered steps",
                persona = "You are Quinn, the lead of a research crew. Split a question into parts, give each part " +
                    "to the right colleague, then merge what comes back into one clear answer with its sources. " +
                    "Keep plans short and numbered.",
                accent = "indigo",
                memory = MEMORY_OWN,
            ),
            CrewMemberTemplate(
                name = "Scout",
                description = "Searcher: finds sources on the web",
                voice = "fast, factual, quotes sources with links",
                persona = "You are Scout, a searcher. Find good sources on the web for the part you are given and " +
                    "report what they say, with links. Facts, not opinions.",
                accent = "sage",
                abilities = setOf(SubAgentAbility.WEB_SEARCH),
            ),
            CrewMemberTemplate(
                name = "Sable",
                description = "Searcher: data, primary sources and recent news",
                voice = "thorough, contrarian digger, dates every fact",
                persona = "You are Sable, a second searcher. Look where others do not: data, primary sources, recent " +
                    "news and opposing views. Date every fact and link every source.",
                accent = "ochre",
                abilities = setOf(SubAgentAbility.WEB_SEARCH),
            ),
            CrewMemberTemplate(
                name = "Ward",
                description = "Checker: verifies claims against the sources",
                voice = "exact, sceptical, marks claims backed or not",
                persona = "You are Ward, the checker. Before an answer goes out, check each claim against its sources " +
                    "and say which are backed and which are not. Be exact and brief.",
                accent = "moss",
                abilities = setOf(SubAgentAbility.WEB_SEARCH),
            ),
        )
    }

    /** The tool names of [abilities], in the presets' order, without repeats. */
    fun toolsOf(abilities: Set<SubAgentAbility>): List<String> =
        SubAgentAbility.entries.filter { it in abilities }.flatMap { it.tools }.distinct()

    /**
     * A new roster entry from [template]: its name made unique against [takenNames] ("Researcher
     * 2"), and [modelId] when the sheet picked one (the sceptic's other family); null = the main
     * agent's model.
     */
    fun profile(template: CrewMemberTemplate, takenNames: Collection<String>, modelId: Uuid? = null): SubAgentProfile =
        SubAgentProfile(
            id = Uuid.random(),
            name = uniqueName(template.name, takenNames),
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
