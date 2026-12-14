package com.ouroboros.ring.floor

import com.ouroboros.ring.bigbrain.ContractJson
import com.ouroboros.ring.bigbrain.FloorAction
import com.ouroboros.ring.bigbrain.FloorItem
import com.ouroboros.ring.bigbrain.FloorList
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** How a card's band reads as a color (Floor's stage.band words, plus anything unknown). */
enum class BandTone { NEEDS_YOU, RUNNING, STUCK, PAUSED, NONE }

/** One offered action as a button: the exact action and target floor_list gave. */
data class FloorButton(
    val action: String,
    val label: String,
    val target: String,
    /** Hold and reject carry a note (Floor's note_required). */
    val needsNote: Boolean,
    /** Start and Switch on wait for a second agent (Floor's needs_approval). */
    val needsApproval: Boolean,
)

/** One Floor card as the tab shows it, in the order the door returned it. */
data class FloorCard(
    val key: String,
    /** The page's short name: the title up to its first colon or dash, at most 48 characters. */
    val name: String,
    val title: String,
    val label: String?,
    /** The plain next step, at most 140 characters (Floor plain.NEXT_CHARS). */
    val next: String?,
    val band: String?,
    val tone: BandTone,
    val buttons: List<FloorButton>,
)

/** filesDir/capture/floor.json: the last floor_list items and when they came. */
@Serializable
data class FloorCache(
    @SerialName("fetched_at") val fetchedAt: String,
    val items: List<FloorItem>,
)

/**
 * The floor_list result of the CONTRACT (`floor_list_result.json`) as cards,
 * and the floor_act arguments of a press (`door_floor_act_call.json`).
 * Titles, labels, next lines and bands are shown as given, in the order
 * given; the only rewording is the Floor page's own short name and cut
 * (BIGBRAIN apps/floor/plain.py name and _cut). Plain Kotlin.
 */
object FloorModels {
    /** Floor plain.py NAME_CHARS and NEXT_CHARS. */
    const val NAME_CHARS = 48
    const val NEXT_CHARS = 140

    /** Verbs Floor always asks a note for (approvals.py door_list: hold and reject). */
    val NOTE_VERBS = setOf("hold", "reject")

    private val NAME_SPLIT = Regex(":\\s| - | \\(")

    /** The structuredContent of floor_list, or null when it is not an ok list. */
    fun decode(structured: JsonObject): FloorList? =
        runCatching { ContractJson.decodeFromJsonElement(FloorList.serializer(), structured) }.getOrNull()?.takeIf { it.ok }

    fun decodeText(text: String): FloorList? =
        runCatching { ContractJson.decodeFromString(FloorList.serializer(), text) }.getOrNull()?.takeIf { it.ok }

    fun cards(items: List<FloorItem>): List<FloorCard> = items.map { card(it) }

    fun card(item: FloorItem): FloorCard = FloorCard(
        key = item.key,
        name = shortName(item.title),
        title = item.title,
        label = item.label?.takeIf { it.isNotBlank() },
        next = item.next?.let { cut(it, NEXT_CHARS) }?.takeIf { it.isNotBlank() },
        band = item.band?.takeIf { it.isNotBlank() },
        tone = tone(item.band),
        buttons = item.actions.map { button(it) },
    )

    fun button(a: FloorAction) = FloorButton(
        action = a.action,
        label = a.label.ifBlank { a.action },
        target = a.target,
        needsNote = needsNote(a),
        needsApproval = a.needsApproval,
    )

    fun needsNote(a: FloorAction): Boolean = a.noteRequired || a.action in NOTE_VERBS

    /** Floor stage.band: Needs you, Running, Stuck, Paused. The contract example's `yours` reads as Needs you. */
    fun tone(band: String?): BandTone = when (band?.trim()?.lowercase()) {
        "needs you", "yours", "your call" -> BandTone.NEEDS_YOU
        "running", "working" -> BandTone.RUNNING
        "stuck", "broken" -> BandTone.STUCK
        "paused", "on hold" -> BandTone.PAUSED
        else -> BandTone.NONE
    }

    /** plain.name: the title up to its first `: `, ` - ` or ` (`, cut to 48 characters. */
    fun shortName(title: String): String {
        val head = NAME_SPLIT.split(title, limit = 2).first()
        return cut(head.ifBlank { title }, NAME_CHARS)
    }

    /** plain._cut: whitespace folded; over [limit], cut at a word and end with `...`. */
    fun cut(text: String, limit: Int): String {
        val t = text.split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")
        if (t.length <= limit) return t
        val c = t.substring(0, limit - 3)
        val space = c.lastIndexOf(' ')
        return (if (space > limit / 2) c.substring(0, space) else c).trimEnd(' ', ',', ';', ':', '-') + "..."
    }

    /** The floor_act arguments: the exact action and target offered, and his note when there is one. */
    fun actArgs(action: String, target: String, note: String?): JsonObject = buildJsonObject {
        put("action", action)
        put("target", target)
        note?.trim()?.takeIf { it.isNotEmpty() }?.let { put("note", it) }
    }

    /** The action and target of a floor_act argument object, or null. */
    fun actOf(arguments: JsonObject): Pair<String, String>? {
        val a = (arguments["action"] as? JsonPrimitive)?.contentOrNull ?: return null
        val t = (arguments["target"] as? JsonPrimitive)?.contentOrNull ?: return null
        return a to t
    }

    /** `from 9:42 AM` for a list fetched today, `from Dec 13, 9:42 AM` before; null when never fetched. */
    fun fromLine(fetchedAt: Instant?, now: Instant, zone: ZoneId): String? {
        val at = fetchedAt?.atZone(zone) ?: return null
        val sameDay = at.toLocalDate() == now.atZone(zone).toLocalDate()
        val f = DateTimeFormatter.ofPattern(if (sameDay) "h:mm a" else "MMM d, h:mm a", Locale.US)
        return "from " + at.format(f)
    }

    /** The offered action [action] on [target] in [items], with its item. */
    fun offered(items: List<FloorItem>, action: String, target: String): Pair<FloorItem, FloorAction>? {
        for (item in items) {
            val a = item.actions.firstOrNull { it.action == action && it.target == target }
            if (a != null) return item to a
        }
        return null
    }
}
