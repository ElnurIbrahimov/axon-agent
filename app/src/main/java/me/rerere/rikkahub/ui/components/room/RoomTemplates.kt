package me.rerere.rikkahub.ui.components.room

import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.isUsable
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.subagent.CrewMemberTemplate
import me.rerere.rikkahub.subagent.CrewPreset
import me.rerere.rikkahub.subagent.SubAgentAbility
import me.rerere.rikkahub.subagent.SubAgentTemplates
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

/** The one-tap crew chats on "New crew chat", each made of a [CrewPreset]'s member templates. */
enum class RoomTemplate(val preset: CrewPreset) {
    BOARD(CrewPreset.BOARD),
    SPARRING(CrewPreset.SPARRING),
    RESEARCH(CrewPreset.RESEARCH),
}

object RoomTemplates {

    /** The members [template] makes, the first leading (one list with the add sheet's: [SubAgentTemplates]). */
    fun agents(template: RoomTemplate): List<CrewMemberTemplate> = template.preset.members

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
                roomRole = spec.description,
                accent = spec.accent,
                systemPrompt = spec.persona,
                // "Its own memory": the assistant keeps its own memories.
                enableMemory = spec.memory == SubAgentTemplates.MEMORY_OWN,
                enableWebSearch = SubAgentAbility.WEB_SEARCH in spec.abilities,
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
