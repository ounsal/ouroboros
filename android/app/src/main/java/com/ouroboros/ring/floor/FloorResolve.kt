package com.ouroboros.ring.floor

import com.ouroboros.ring.bigbrain.Destination
import com.ouroboros.ring.bigbrain.FloorAction
import com.ouroboros.ring.bigbrain.FloorItem
import com.ouroboros.ring.bigbrain.RouteOutput
import com.ouroboros.ring.bigbrain.RouterName
import com.ouroboros.ring.capture.ScreenVoice
import com.ouroboros.ring.route.FloorResolution
import com.ouroboros.ring.route.FloorResolver
import com.ouroboros.ring.route.FloorWords
import com.ouroboros.ring.route.RouteDecision
import com.ouroboros.ring.route.RouteInput
import com.ouroboros.ring.route.RulesRouter
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * A spoken Floor action (`{action, item_words, note}`, CONTRACT section 2)
 * against the cached floor_list: exactly one offered (action, target), or
 * one line asking.
 *
 *  - The offers are the cached actions whose verb the spoken action names
 *    (`start` names start and start-spec, `switch on` start-spec, `pause`
 *    job-pause, `resume` resume and job-resume).
 *  - A target he named (`item_words`, see route.FloorWords) is matched by
 *    its words alone, against EVERY card on the list (round 2, finding 1):
 *    a card is named only when every significant word he said is in its
 *    title (or he said its key exactly), and it acts only when exactly one
 *    listed card satisfies that (round 3, finding 1). A single shared word
 *    is never enough: with Physics Verifier gone, `approve Physics Verifier`
 *    says `Physics Verifier is not on Floor now`, never Physics Simulation.
 *    Two or more matches ask which; one that does not offer the action says
 *    `<title> does not offer Approve now`. A card is never picked because it
 *    is the only one with the action.
 *  - The selection applies only to an utterance that names no target: the
 *    card selected when he spoke travels in the payload by its key
 *    (`item_key`, with its title as `item_words`), and the press resolves
 *    against that card's offers only. When it no longer offers the action it
 *    asks `<title> no longer offers Approve`; it never searches other titles
 *    (round 1, finding 2). The card selected NOW is never read here, so the
 *    Floor action chip on an ask card re-resolves what he said, never the
 *    current selection.
 *  - Hold and reject need a note: without one it asks for it.
 *  - A payload that already carries `target` (resolved when it was routed)
 *    resolves only while the list still offers that action on that target.
 *
 * An action marked needs_approval is resolved and sent like any other; the
 * door answers pending and the card reads `waiting for the second agent`.
 * Plain Kotlin.
 */
class FloorResolve(
    private val items: () -> List<FloorItem>?,
) : FloorResolver {

    override fun resolve(payload: JsonObject): FloorResolution {
        val list = items() ?: return ask(NOT_LOADED)
        val spoken = payload.s("action")?.lowercase() ?: return ask(ASK_ACTION)
        val verbs = verbsFor(spoken) ?: return ask(ASK_ACTION)
        val note = payload.s("note")
        val offers = list.flatMap { item -> item.actions.filter { it.action in verbs }.map { Offer(item, it) } }
        val words = payload.s("item_words")
        val itemKey = payload.s("item_key")
        val selected = itemKey?.let { k -> list.firstOrNull { it.key == k } }
        // A target he named: words with a significant word that are not just the selected card's own title
        // (the routers send that title with its key when he named none). A named target is matched by its
        // words alone; the selection never stands in for it (round 3, finding 1).
        val named = words?.takeIf { w ->
            FloorWords.significant(w).isNotEmpty() && !(itemKey != null && (selected == null || isTitleOf(w, selected)))
        }
        val key = if (named == null) itemKey else null
        payload.s("target")?.let { target ->
            val card = if (named != null) matchOne(list, named) else null
            val hit = offers.filter { it.action.target == target && (key == null || it.item.key == key) && (card == null || it.item.key == card.key) }
            return if (hit.size == 1 && (named == null || card != null)) press(hit.single(), note)
                else ask(if (key != null) noLonger(list, key, words, spoken) else NO_LONGER)
        }
        if (key != null) {
            // The card he had selected when he spoke (its key): its own offers only, never a title search.
            val mine = offers.filter { it.item.key == key }
            return when {
                mine.size == 1 -> press(mine.single(), note)
                mine.size > 1 -> ask(which(mine))
                else -> ask(noLonger(list, key, words, spoken))
            }
        }
        if (named == null) {
            // No card named and none selected: never a guess (even with one offer he says which).
            if (offers.isEmpty()) return ask("Nothing on Floor offers ${verbWord(spoken)} now.")
            return ask(if (offers.size == 1) "${verbWord(spoken).cap()} ${FloorModels.shortName(offers[0].item.title)}? Say its name." else which(offers))
        }
        // Every significant word he said for the target must be in the card's title, and exactly one
        // listed card may satisfy that: a single shared word is never enough (round 3, finding 1).
        val found = pick(list, named)
        if (found.isEmpty()) return ask("${spokenTarget(named)} is not on Floor now")
        if (found.size > 1) return ask(whichItem(found))
        if (offers.isEmpty()) return ask("Nothing on Floor offers ${verbWord(spoken)} now.")
        val card = found.single()
        val mine = offers.filter { it.item.key == card.key }
        return when {
            mine.size == 1 -> press(mine.single(), note)
            mine.size > 1 -> ask(which(mine))
            else -> ask("${FloorModels.shortName(card.title)} does not offer ${verbWord(spoken).cap()} now")
        }
    }

    /** The one card [words] name, else null. */
    private fun matchOne(list: List<FloorItem>, words: String): FloorItem? = pick(list, words).singleOrNull()

    /**
     * The cards [words] name: the card whose key he said exactly, else every
     * card whose title holds every significant word he said. One card wins;
     * two or more ask; none is "not on Floor".
     */
    private fun pick(list: List<FloorItem>, words: String): List<FloorItem> {
        list.filter { it.key.equals(words.trim(), ignoreCase = true) }.takeIf { it.isNotEmpty() }?.let { return it }
        return list.filter { namesItem(words, it) }
    }

    private fun whichItem(found: List<FloorItem>): String {
        val names = found.distinctBy { it.key }.map { FloorModels.shortName(it.title) }.distinct()
        if (names.size < 2) return "Which card? Say its name, or select it on the Floor tab."
        val shown = names.take(3)
        val list = if (shown.size == 2) "${shown[0]} or ${shown[1]}" else shown.dropLast(1).joinToString(", ") + " or " + shown.last()
        return "Which one: $list?"
    }

    /** `<title> no longer offers Approve`: the selected card, by its cached title, else the words it carried. */
    private fun noLonger(list: List<FloorItem>, key: String, words: String?, spoken: String): String {
        val title = list.firstOrNull { it.key == key }?.title?.let { FloorModels.shortName(it) } ?: words ?: key
        return "$title no longer offers ${verbWord(spoken).cap()}"
    }

    private fun press(o: Offer, note: String?): FloorResolution {
        if (FloorModels.needsNote(o.action) && note == null) {
            return ask("What is the note for the ${verbWord(o.action.action)} on ${FloorModels.shortName(o.item.title)}?")
        }
        return FloorResolution.Press(o.action.action, o.action.target, note)
    }

    private fun which(found: List<Offer>): String {
        val distinct = found.distinctBy { it.item.key to it.action.target }
        val sameItem = distinct.map { it.item.key }.distinct().size == 1
        val names = if (sameItem) distinct.map { it.action.label.ifBlank { it.action.action } }
            else distinct.map { FloorModels.shortName(it.item.title) }.distinct()
        if (names.size < 2) return "Which card? Say its name, or select it on the Floor tab."
        val shown = names.take(3)
        val list = if (shown.size == 2) "${shown[0]} or ${shown[1]}" else shown.dropLast(1).joinToString(", ") + " or " + shown.last()
        return "Which one: $list?"
    }

    private data class Offer(val item: FloorItem, val action: FloorAction)

    companion object {
        const val NOT_LOADED = "Floor has not loaded on this phone yet. Open the Floor tab once."
        const val ASK_ACTION = "Which Floor action: approve, reject, hold, resume or start?"
        const val NO_LONGER = "That action is no longer offered for this card."

        /** A spoken action word to the Floor verbs it may mean; null when it names none. */
        fun verbsFor(spoken: String): Set<String>? = when (spoken.trim().lowercase().replace('_', '-')) {
            "approve" -> setOf("approve")
            "reject", "drop" -> setOf("reject")
            "hold" -> setOf("hold")
            "resume" -> setOf("resume", "job-resume")
            "start" -> setOf("start", "start-spec")
            "switch on", "turn on", "start-spec" -> setOf("start-spec")
            "pause", "job-pause" -> setOf("job-pause")
            "decline", "job-decline" -> setOf("job-decline")
            "clear" -> setOf("clear")
            "job-resume" -> setOf("job-resume")
            else -> null
        }

        /** The spoken word for a verb, for an ask line. */
        fun verbWord(verb: String): String = when (verb) {
            "start-spec" -> "switch on"
            "job-pause" -> "pause"
            "job-resume" -> "resume"
            "job-decline" -> "decline"
            else -> verb
        }

        /** A title's words, each also joined with its neighbor (`BIG BRAIN` holds `bigbrain`). */
        private fun titleWords(item: FloorItem): Set<String> {
            val t = FloorWords.tokens(item.title)
            val out = HashSet<String>(t)
            for (i in 0 until t.size - 1) out += t[i] + t[i + 1]
            return out
        }

        /**
         * True when EVERY significant word he said for the target (the verb
         * and the stop words are not in [words]' significant words) is in
         * [item]'s title; two words he said joined (`big brain`) may match one
         * title word (`BigBrain`). False when he said no significant word.
         */
        fun namesItem(words: String, item: FloorItem): Boolean {
            val said = FloorWords.significant(words)
            if (said.isEmpty()) return false
            val have = titleWords(item)
            val hit = BooleanArray(said.size) { said[it] in have }
            for (i in 0 until said.size - 1) {
                if ((said[i] + said[i + 1]) in have) { hit[i] = true; hit[i + 1] = true }
            }
            return hit.all { it }
        }

        /** [words] are [item]'s title or short name as the routers send it with its key. */
        private fun isTitleOf(words: String, item: FloorItem): Boolean {
            val w = FloorWords.norm(words)
            return w == FloorWords.norm(item.title) || w == FloorWords.norm(FloorModels.shortName(item.title))
        }

        /** The target as he said it, for "<target> is not on Floor now". */
        private fun spokenTarget(words: String): String =
            words.trim().trimEnd('.', '!', '?', ',').take(60).cap()

        private fun String.cap(): String = replaceFirstChar { it.uppercaseChar() }

        private fun ask(line: String) = FloorResolution.Ask(line.take(RulesRouter.ASK_MAX))

        private fun JsonObject.s(key: String): String? =
            (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.ifEmpty { null }
    }
}

/**
 * The Floor tab's screen handler (plan bigbrain-app, D11 step 1). A Floor
 * verb at the start of what he said is a floor_action:
 *
 *  - words after the verb (before a note break) name the target:
 *    `approve the bigbrain app`, `hold the physics verifier, waiting on the
 *    lawyer`. They are matched by their words alone, selected card or not;
 *  - an utterance that names no target, `approve` or `hold, waiting on the
 *    lawyer`, acts on the selected card (its key goes in the payload) and
 *    the words after the break are the note.
 *
 * The words are read by route.FloorWords, the same reader the rules, the
 * model's payload and the Floor action chip use. Anything else is not for
 * this screen (null), so the router goes on to the rules and the model.
 * FloorResolve then matches the payload against the cached list. [items]
 * is the cached list (kept for the tab's wiring). Plain Kotlin.
 */
class FloorScreenVoice(
    @Suppress("unused") private val items: () -> List<FloorItem>?,
    private val selected: () -> FloorItem?,
) : ScreenVoice {

    override suspend fun route(input: RouteInput): RouteDecision? {
        val m = FloorWords.VERB.find(input.transcript.trim()) ?: return null
        val card = selected()
        // Words naming a card are its target (matched by words alone); the selected card, by its key,
        // only when he named none (round 3, finding 1).
        val payload = FloorWords.payload(m.groupValues[1], m.groupValues[2], card?.title, card?.key)
        return RouteDecision(
            RouterName.SCREEN,
            RouteOutput(destination = Destination.FLOOR_ACTION, projectId = null, payload = payload, confidence = CONFIDENCE, ask = null),
            complete = payload["item_words"].let { it is JsonPrimitive && it.isString },
        )
    }

    companion object {
        const val CONFIDENCE = 0.95
    }
}
