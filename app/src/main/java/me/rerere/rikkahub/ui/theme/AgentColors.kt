package me.rerere.rikkahub.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import kotlin.uuid.Uuid

/**
 * The eight agent colours ("kiln" tones that sit on paper and on the dark surface).
 *
 * Each ink was checked for contrast: light at least 5.0:1 on paper `#F4F1EA` and raised `#EDE8DD`,
 * dark at least 6.1:1 on `#262624` and the dark card. Terracotta is not here on purpose: it stays
 * Axon's own colour, for actions.
 *
 * Colour goes only on an agent's name, its avatar ring and its mention pills, never on reply
 * text.
 */
enum class Kiln(val wire: String, val light: Color, val dark: Color) {
    OCHRE("ochre", Color(0xFF7A581B), Color(0xFFE2C27E)),
    SAGE("sage", Color(0xFF3F6549), Color(0xFF8CC09A)),
    SLATE("slate", Color(0xFF43607E), Color(0xFF9DB7D3)),
    PLUM("plum", Color(0xFF7A4A6E), Color(0xFFD1A3C5)),
    TEAL("teal", Color(0xFF2F6B67), Color(0xFF86C7C0)),
    ROSE("rose", Color(0xFF9A4552), Color(0xFFE8A3AC)),
    MOSS("moss", Color(0xFF5A672B), Color(0xFFBFCB8A)),
    INDIGO("indigo", Color(0xFF4D4F8C), Color(0xFFAEB0E6));

    companion object {
        fun fromWire(wire: String?): Kiln? = entries.firstOrNull { it.wire == wire }
    }
}

/** An agent's colour in the current theme. [wash] is a faint fill for pills only. */
@Immutable
data class AgentInk(val kiln: Kiln, val ink: Color, val wash: Color)

object AgentColors {

    /**
     * Collisions move to the next free colour in this order. Rose is last: it sits closest to
     * terracotta.
     */
    private val PREFERENCE = listOf(
        Kiln.SAGE, Kiln.SLATE, Kiln.OCHRE, Kiln.PLUM, Kiln.TEAL, Kiln.INDIGO, Kiln.MOSS, Kiln.ROSE,
    )

    /** The colour an agent gets when nobody picked one: stable for its id (FNV-1a). */
    fun autoKiln(id: Uuid): Kiln {
        var hash = 0x811C9DC5.toInt()
        id.toByteArray().forEach { byte ->
            hash = hash xor (byte.toInt() and 0xFF)
            hash *= 0x01000193
        }
        return Kiln.entries[Math.floorMod(hash, Kiln.entries.size)]
    }

    /**
     * One colour per member. A picked accent wins; otherwise the automatic colour, and when two
     * members would share one, the later member (roster order) takes the next free colour.
     */
    fun assign(roster: List<Pair<Uuid, String?>>): Map<Uuid, Kiln> {
        val taken = mutableSetOf<Kiln>()
        val result = LinkedHashMap<Uuid, Kiln>()
        // Picked accents first, so an automatic colour never steals one.
        roster.forEach { (id, accent) ->
            Kiln.fromWire(accent)?.let { kiln ->
                result[id] = kiln
                taken += kiln
            }
        }
        roster.forEach { (id, _) ->
            if (id in result) return@forEach
            val wanted = autoKiln(id)
            val kiln = if (wanted !in taken) wanted else PREFERENCE.firstOrNull { it !in taken } ?: wanted
            result[id] = kiln
            taken += kiln
        }
        return roster.associate { (id, _) -> id to result.getValue(id) }
    }

    fun ink(kiln: Kiln, dark: Boolean): AgentInk {
        val ink = if (dark) kiln.dark else kiln.light
        return AgentInk(kiln = kiln, ink = ink, wash = ink.copy(alpha = if (dark) 0.16f else 0.10f))
    }
}
