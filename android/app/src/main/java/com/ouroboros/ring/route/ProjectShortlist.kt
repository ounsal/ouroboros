package com.ouroboros.ring.route

import com.ouroboros.ring.bigbrain.ProjectEntry

/**
 * The projects the router can name (plan bigbrain-app, D11). The engine
 * holds 1024 tokens and the registry has over a hundred units, so the
 * prompt carries at most [MAX]: first those whose id, name or alias words
 * appear in the transcript (longest match first), then the most recently
 * used, then the served order.
 */
object ProjectShortlist {
    const val MAX = 8

    fun build(
        transcript: String,
        projects: List<ProjectEntry>,
        recent: List<String> = emptyList(),
        max: Int = MAX,
    ): List<ProjectEntry> {
        val cap = max.coerceIn(0, MAX)
        if (cap == 0 || projects.isEmpty()) return emptyList()
        val byId = projects.associateBy { it.projectId }
        val text = spaced(transcript)
        val named = projects
            .mapNotNull { p -> matchLength(text, p)?.let { p to it } }
            .sortedByDescending { it.second }
            .map { it.first }
        val out = LinkedHashMap<String, ProjectEntry>()
        for (p in named) if (out.size < cap) out.putIfAbsent(p.projectId, p)
        for (id in recent) if (out.size < cap) byId[id]?.let { out.putIfAbsent(id, it) }
        for (p in projects) if (out.size < cap) out.putIfAbsent(p.projectId, p)
        return out.values.toList()
    }

    /**
     * The card picker's "More projects": every active project the GPU served
     * (phone-config projects, the whole list, not the router's shortlist) that
     * the [shortlist] chips do not already show, by name.
     */
    fun more(all: List<ProjectEntry>, shortlist: List<ProjectEntry>): List<ProjectEntry> {
        val shown = shortlist.mapTo(HashSet()) { it.projectId }
        return all.distinctBy { it.projectId }.filter { it.projectId !in shown }
            .sortedWith(compareBy<ProjectEntry> { it.name.ifBlank { it.projectId }.lowercase() }.thenBy { it.projectId })
    }

    /**
     * The full project picker (review round 2, finding 5): every active
     * project the GPU served, by name, narrowed by what he typed. Every word
     * he typed must start a word of the project's name, id or an alias (or
     * appear inside the id); a blank [query] lists them all.
     */
    fun filter(all: List<ProjectEntry>, query: String): List<ProjectEntry> {
        val sorted = all.distinctBy { it.projectId }
            .sortedWith(compareBy<ProjectEntry> { it.name.ifBlank { it.projectId }.lowercase() }.thenBy { it.projectId })
        val typed = spaced(query).split(' ').filter { it.isNotEmpty() }
        if (typed.isEmpty()) return sorted
        return sorted.filter { p ->
            val words = names(p).flatMap { it.split(' ') }.toSet()
            val id = p.projectId.lowercase()
            typed.all { t -> words.any { it.startsWith(t) } || id.contains(t) }
        }
    }

    /** The project whose spoken name appears in [text] (longest wins); null when none or a tie. */
    fun match(text: String, projects: List<ProjectEntry>): ProjectEntry? {
        val t = spaced(text)
        val hits = projects.mapNotNull { p -> matchLength(t, p)?.let { p to it } }
        val best = hits.maxOfOrNull { it.second } ?: return null
        val top = hits.filter { it.second == best }.map { it.first }.distinctBy { it.projectId }
        return top.singleOrNull()
    }

    /**
     * The project whose spoken name starts [text], and the words after it
     * (`note for pusula ask the school` -> pusula, `ask the school`).
     */
    fun prefix(text: String, projects: List<ProjectEntry>): Pair<ProjectEntry, String>? {
        val words = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        var best: Pair<ProjectEntry, Int>? = null
        for (p in projects) {
            for (name in names(p)) {
                val n = name.split(' ').size
                if (n > words.size) continue
                if (spaced(words.take(n).joinToString(" ")) == name && (best == null || n > best.second)) best = p to n
            }
        }
        val (p, n) = best ?: return null
        val rest = words.drop(n).joinToString(" ").trimStart(',', ':', '.', ';', '-', ' ')
        return p to rest
    }

    /** Spoken forms of a project: aliases, the name, and the id with separators read as spaces. */
    fun names(p: ProjectEntry): Set<String> =
        (p.aliases + p.name + p.projectId.replace(Regex("[-_./]"), " ")).map { spaced(it) }.filter { it.isNotBlank() }.toSet()

    private fun matchLength(spacedText: String, p: ProjectEntry): Int? {
        val padded = " $spacedText "
        val squashed = " " + spacedText.replace(" ", "") + " "
        return names(p).filter { n ->
            padded.contains(" $n ") || (n.length >= 5 && !n.contains(' ') && squashed.contains(n))
        }.maxOfOrNull { it.length }
    }

    /** Lowercase words of letters and digits, single-spaced. */
    fun spaced(s: String): String =
        s.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()
}
