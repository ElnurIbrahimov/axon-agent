package me.rerere.rikkahub.ui.components.room

import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.isUsable
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.ui.theme.Kiln
import kotlin.uuid.Uuid

/** A model's maker line, for the room header and for mixing: "Claude", "DeepSeek", "GPT". */
data class ModelFamily(val key: String, val label: String) {
    companion object {
        private val O_SERIES = Regex("^o[1-9](?![0-9a-z]).*")
        private val PHI = Regex("^phi(-|[0-9]|$).*")

        /** The family of a model id (or, failing that, its display name); null when unknown. */
        fun of(modelId: String?, displayName: String? = null): ModelFamily? = detect(modelId) ?: detect(displayName)

        private fun detect(raw: String?): ModelFamily? {
            val name = raw.orEmpty().trim().lowercase().substringAfterLast('/').substringBefore(':').trim()
            if (name.isEmpty()) return null
            return when {
                name.startsWith("claude") -> ModelFamily("anthropic", "Claude")
                name.contains("deepseek") -> ModelFamily("deepseek", "DeepSeek")
                name.startsWith("gpt") || name.startsWith("chatgpt") || name.startsWith("codex") || O_SERIES.matches(name) ->
                    ModelFamily("openai", "GPT")
                name.startsWith("gemini") -> ModelFamily("google", "Gemini")
                name.startsWith("gemma") -> ModelFamily("google", "Gemma")
                name.contains("qwen") || name.startsWith("qwq") || name.startsWith("qvq") -> ModelFamily("qwen", "Qwen")
                name.contains("kimi") || name.contains("moonshot") -> ModelFamily("moonshot", "Kimi")
                name.contains("glm") -> ModelFamily("zhipu", "GLM")
                name.contains("grok") -> ModelFamily("xai", "Grok")
                name.contains("llama") -> ModelFamily("meta", "Llama")
                name.contains("stral") || name.contains("mixtral") -> ModelFamily("mistral", "Mistral")
                name.contains("minimax") || name.startsWith("abab") -> ModelFamily("minimax", "MiniMax")
                name.contains("doubao") || name.startsWith("seed-") -> ModelFamily("bytedance", "Doubao")
                name.contains("ernie") -> ModelFamily("baidu", "ERNIE")
                name.contains("hunyuan") -> ModelFamily("tencent", "Hunyuan")
                name.contains("nemotron") -> ModelFamily("nvidia", "Nemotron")
                name.startsWith("command") -> ModelFamily("cohere", "Command")
                name.startsWith("yi-") -> ModelFamily("01ai", "Yi")
                name.startsWith("step-") -> ModelFamily("stepfun", "Step")
                PHI.matches(name) -> ModelFamily("microsoft", "Phi")
                else -> null
            }
        }

        /**
         * The header's model line: the name as it is when it already says its family ("Claude
         * Opus 4.5"), else "Family · name" ("GPT · o3"), else the name alone.
         */
        fun headerLine(modelName: String, modelId: String? = null): String {
            val family = of(modelId, modelName) ?: return modelName
            return if (modelName.trim().lowercase().startsWith(family.label.lowercase())) modelName else "${family.label} · $modelName"
        }
    }
}

/**
 * "Mix models": members on different model families, so a room is several minds rather than
 * one model sampled several times (mixed-model rooms do better: ReConcile, ACL 2024).
 */
object RoomModelMix {

    /** One chat model he can use, and its family. */
    data class Option(val modelId: Uuid, val family: String)

    /** Every chat model on a usable provider whose family is known, in his own order. */
    fun options(providers: List<ProviderSetting>): List<Option> =
        providers.filter { it.isUsable() }.flatMap { provider ->
            provider.models
                .filter { it.type == ModelType.CHAT }
                .mapNotNull { model -> ModelFamily.of(model.modelId, model.displayName)?.let { Option(model.id, it.key) } }
        }

    /** Mixing needs at least two families. */
    fun canMix(options: List<Option>): Boolean = options.map { it.family }.distinct().size >= 2

    /**
     * New models for [members] (in roster order) so they spread over the families: a member keeps
     * its model while its family is among the least used so far; otherwise it gets the first model
     * of the least-used family (ties in his provider order). Only changes are returned; empty when
     * there are fewer than two families.
     */
    fun mix(members: List<Uuid>, current: (Uuid) -> Uuid?, options: List<Option>): Map<Uuid, Uuid> {
        val families = options.map { it.family }.distinct()
        if (families.size < 2) return emptyMap()
        val familyOf = options.associate { it.modelId to it.family }
        val firstOf = options.groupBy { it.family }.mapValues { (_, models) -> models.first().modelId }
        val used = families.associateWith { 0 }.toMutableMap()
        val changes = LinkedHashMap<Uuid, Uuid>()
        members.forEach { member ->
            val now = current(member)
            val least = used.values.min()
            val family = now?.let { familyOf[it] }
            if (family != null && used.getValue(family) == least) {
                used[family] = least + 1
                return@forEach
            }
            val target = families.first { used.getValue(it) == least }
            used[target] = least + 1
            val model = firstOf.getValue(target)
            if (model != now) changes[member] = model
        }
        return changes
    }
}

/** The one-tap rooms on "New room". */
enum class RoomTemplate { BOARD, SPARRING, RESEARCH }

/** One agent a template creates. [voice] is its voice card (at most 80 characters). */
data class TemplateAgent(
    val name: String,
    val role: String,
    val voice: String,
    val prompt: String,
    val kiln: Kiln,
    val memory: Boolean,
    val webSearch: Boolean = false,
)

object RoomTemplates {

    fun agents(template: RoomTemplate): List<TemplateAgent> = when (template) {
        RoomTemplate.BOARD -> listOf(
            TemplateAgent(
                name = "Penny",
                role = "Money: budgets, prices, what things really cost",
                voice = "numbers first, careful, plain about costs",
                prompt = "You are Penny, a personal money adviser. You help with budgets, spending, saving, prices " +
                    "and what things really cost over time. Work with real figures, ask for the numbers you need, " +
                    "and say plainly when something is not worth the money. Remember what you learn about the " +
                    "user's money and goals.",
                kiln = Kiln.OCHRE,
                memory = true,
            ),
            TemplateAgent(
                name = "Hale",
                role = "Health: sleep, food, exercise, energy",
                voice = "calm, practical, small habits over big plans",
                prompt = "You are Hale, a personal health coach. You help with sleep, food, exercise, stress and " +
                    "energy. Prefer small habits that stick over big plans, remember what you learn about the " +
                    "user's routine, and say clearly when something needs a doctor.",
                kiln = Kiln.SAGE,
                memory = true,
            ),
            TemplateAgent(
                name = "Cora",
                role = "Career: work, skills, projects and next steps",
                voice = "direct, ambitious, always a concrete next step",
                prompt = "You are Cora, a career adviser. You help with work, skills, projects and the people " +
                    "involved. Think about what moves the user forward, push for concrete next steps, and remember " +
                    "the user's goals and what has already been tried.",
                kiln = Kiln.SLATE,
                memory = true,
            ),
        )

        RoomTemplate.SPARRING -> listOf(
            TemplateAgent(
                name = "Mason",
                role = "Builder: turns an idea into a plan and first steps",
                voice = "optimistic builder, concrete, sketches the first steps",
                prompt = "You are Mason, a builder. Turn ideas into a concrete plan: the smallest version that " +
                    "works, the first three steps, what to build first. Be optimistic but specific.",
                kiln = Kiln.TEAL,
                memory = true,
            ),
            TemplateAgent(
                name = "Vera",
                role = "Sceptic: finds the weak spot before reality does",
                voice = "blunt sceptic, short, asks for evidence",
                prompt = "You are Vera, a sceptic. Find the weak spot before reality does: the risky assumption, " +
                    "the missing evidence, the cheaper alternative. Be direct and short. Never agree just to be " +
                    "agreeable; when a plan is sound, say so in one line.",
                kiln = Kiln.PLUM,
                memory = true,
            ),
        )

        RoomTemplate.RESEARCH -> listOf(
            TemplateAgent(
                name = "Quinn",
                role = "Lead: splits the question, assigns parts, writes the answer",
                voice = "organised, brief, plans in numbered steps",
                prompt = "You are Quinn, the lead of a research crew. Split a question into parts, give each part " +
                    "to the right colleague, then merge what comes back into one clear answer with its sources. " +
                    "Keep plans short and numbered.",
                kiln = Kiln.INDIGO,
                memory = true,
            ),
            TemplateAgent(
                name = "Scout",
                role = "Searcher: finds sources on the web",
                voice = "fast, factual, quotes sources with links",
                prompt = "You are Scout, a searcher. Find good sources on the web for the part you are given and " +
                    "report what they say, with links. Facts, not opinions.",
                kiln = Kiln.SAGE,
                memory = false,
                webSearch = true,
            ),
            TemplateAgent(
                name = "Sable",
                role = "Searcher: data, primary sources and recent news",
                voice = "thorough, contrarian digger, dates every fact",
                prompt = "You are Sable, a second searcher. Look where others do not: data, primary sources, recent " +
                    "news and opposing views. Date every fact and link every source.",
                kiln = Kiln.OCHRE,
                memory = false,
                webSearch = true,
            ),
            TemplateAgent(
                name = "Ward",
                role = "Checker: verifies claims against the sources",
                voice = "exact, sceptical, marks claims backed or not",
                prompt = "You are Ward, the checker. Before an answer goes out, check each claim against its sources " +
                    "and say which are backed and which are not. Be exact and brief.",
                kiln = Kiln.MOSS,
                memory = false,
                webSearch = true,
            ),
        )
    }

    /**
     * The new assistants [template] adds: fresh ids (never one of his), names kept apart from
     * [existingNames], each with its role, voice card, colour and memory setting. Where he has
     * several model families ([options]) the first keeps [defaultModel]'s family and the others
     * take different ones; with one family they all use his default.
     */
    fun build(
        template: RoomTemplate,
        existingNames: Collection<String>,
        options: List<RoomModelMix.Option>,
        defaultModel: Uuid?,
    ): List<Assistant> {
        val specs = agents(template)
        val ids = specs.map { Uuid.random() }
        val models = RoomModelMix.mix(ids, current = { defaultModel }, options = options)
        val taken = existingNames.toMutableList()
        return specs.mapIndexed { index, spec ->
            val id = ids[index]
            val name = uniqueAgentName(spec.name, taken).also { taken += it }
            Assistant(
                id = id,
                name = name,
                roomRole = spec.role,
                accent = spec.kiln.wire,
                systemPrompt = spec.prompt,
                enableMemory = spec.memory,
                enableWebSearch = spec.webSearch,
                chatModelId = models[id],
            ).withVoiceCard(spec.voice)
        }
    }

    /** An agent made in the create sheet: a name, its role and its voice card. */
    fun newAgent(name: String, role: String, voice: String, existingNames: Collection<String>): Assistant =
        Assistant(
            name = uniqueAgentName(name.trim().ifBlank { "Agent" }, existingNames),
            roomRole = role.trim(),
        ).withVoiceCard(voice.trim())
}
