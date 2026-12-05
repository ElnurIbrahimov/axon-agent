package me.rerere.rikkahub.subagent

import kotlinx.serialization.Serializable

/** A teammate's sculpture: which form, which finish, and which version of its name's form. */
@Serializable
data class TeammateLook(
    /** [SculptForm] wire; a String for decode safety. */
    val form: String = SculptForm.STONE.wire,
    /** [SculptFinish] wire. */
    val finish: String = SculptFinish.SATIN.wire,
    /** "Another one": a different version of the same name's form. */
    val variant: Int = 0,
)

enum class SculptForm(val wire: String) {
    SPARK("spark"), PEBBLE("pebble"), RING("ring"), STONE("stone");

    companion object {
        fun fromWire(wire: String?): SculptForm = entries.firstOrNull { it.wire == wire } ?: STONE
    }
}

enum class SculptFinish(val wire: String) {
    SATIN("satin"), SPECKLED("speckled"), GOLD("gold");

    companion object {
        fun fromWire(wire: String?): SculptFinish = entries.firstOrNull { it.wire == wire } ?: SATIN
    }
}

/** What a teammate's face shows: his picture or its sculpture. Emoji faces are gone. */
sealed interface TeammateFaceSource {
    /** His picture; [fallback] shows instead if the file is gone or will not load. */
    data class Image(val uri: String, val fallback: Sculpture) : TeammateFaceSource
    data class Sculpture(val form: SculptForm, val finish: SculptFinish, val variant: Int) : TeammateFaceSource
}

/** An uploaded image first, else the sculpture of [teammateLook]. A stored emoji is never drawn. */
fun teammateFaceSource(name: String, look: TeammateLook?, image: String?, avatar: String?): TeammateFaceSource {
    val chosen = teammateLook(name, look, avatar)
    val sculpture = TeammateFaceSource.Sculpture(SculptForm.fromWire(chosen.form), SculptFinish.fromWire(chosen.finish), chosen.variant)
    val picture = image?.trim()?.takeIf { it.isNotEmpty() } ?: return sculpture
    return TeammateFaceSource.Image(picture, sculpture)
}

/**
 * The look a teammate wears: his pick; else, for one made from an old template that still
 * carries its emoji ([avatar]), that template's look; else the one its name grows.
 */
fun teammateLook(name: String, look: TeammateLook?, avatar: String?): TeammateLook =
    look ?: avatar?.trim()?.let(LEGACY_TEMPLATE_EMOJI::get)?.let { SubAgentTemplates.of(it).look } ?: defaultLook(name)

/** The emoji the templates gave before sculptures. */
private val LEGACY_TEMPLATE_EMOJI = mapOf(
    "🔎" to SubAgentTemplateKind.RESEARCHER,
    "✍️" to SubAgentTemplateKind.WRITER,
    "🧐" to SubAgentTemplateKind.CRITIC,
    "💻" to SubAgentTemplateKind.CODER,
    "🤨" to SubAgentTemplateKind.SCEPTIC,
)

/** The look a name grows when none was picked: a stable form; stones get gold seams, pebbles speckle. */
fun defaultLook(name: String): TeammateLook {
    val form = SculptForm.entries[Math.floorMod(nameHash(name), SculptForm.entries.size)]
    val finish = when (form) {
        SculptForm.STONE -> SculptFinish.GOLD
        SculptForm.PEBBLE -> SculptFinish.SPECKLED
        else -> SculptFinish.SATIN
    }
    return TeammateLook(form.wire, finish.wire, 0)
}

/**
 * The shader's four shape numbers for [name] + [variant]: ray count / twist (5..9), a phase
 * (0..2π), a seed (0..10) and a width (0..1). Stable across runs and devices.
 */
fun sculptParams(name: String, variant: Int): FloatArray {
    var state = nameHash(name) + variant * 1013
    fun next(): Float {
        // mulberry32: the same generator the approved mock used.
        state += 0x6D2B79F5
        var t = state
        t = (t xor (t ushr 15)) * (t or 1)
        t = t xor (t + (t xor (t ushr 7)) * (t or 61))
        return ((t xor (t ushr 14)).toLong() and 0xFFFFFFFFL).toFloat() / 4294967296f
    }
    return floatArrayOf(5f + kotlin.math.floor(next() * 5f), next() * 6.2831855f, next() * 10f, next())
}

/** FNV-1a over the trimmed, lowercased name. */
private fun nameHash(name: String): Int {
    var h = 0x811C9DC5.toInt()
    for (c in name.trim().lowercase()) {
        h = h xor c.code
        h *= 16777619
    }
    return h
}
