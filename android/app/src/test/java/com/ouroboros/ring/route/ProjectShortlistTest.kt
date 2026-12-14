package com.ouroboros.ring.route

import com.ouroboros.ring.bigbrain.ProjectEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectShortlistTest {

    @Test fun more_projects_lists_every_served_project_the_shortlist_left_out() {
        val all = (1..12).map { com.ouroboros.ring.bigbrain.ProjectEntry("p$it", "Project %02d".format(13 - it)) }
        val short = ProjectShortlist.build("nothing named", all)
        assertEquals(ProjectShortlist.MAX, short.size)
        val more = ProjectShortlist.more(all, short)
        assertEquals(all.size - short.size, more.size)
        assertTrue(more.none { m -> short.any { it.projectId == m.projectId } })
        assertEquals(more.sortedBy { it.name }, more)
        // Together the picker reaches every project, not only eight.
        assertEquals(all.map { it.projectId }.toSet(), (short + more).map { it.projectId }.toSet())
    }


    @Test fun the_full_picker_lists_every_active_project_and_filters_as_he_types() {
        // Review round 2, finding 5: a 76-project registry, Pusula far down the list.
        val registry = (1..75).map { ProjectEntry("unit-%02d".format(it), "Unit %02d".format(it)) } +
            ProjectEntry("pusula", "Pusula", listOf("compass"))
        val all = ProjectShortlist.filter(registry, "")
        assertEquals(76, all.size)
        assertEquals(registry.map { it.projectId }.toSet(), all.map { it.projectId }.toSet())
        assertEquals(all.sortedBy { it.name.lowercase() }, all)
        assertEquals(listOf("pusula"), ProjectShortlist.filter(registry, "pus").map { it.projectId })
        assertEquals(listOf("pusula"), ProjectShortlist.filter(registry, "  PUSULA ").map { it.projectId })
        assertEquals(listOf("pusula"), ProjectShortlist.filter(registry, "comp").map { it.projectId })
        assertEquals(listOf("unit-46"), ProjectShortlist.filter(registry, "unit 46").map { it.projectId })
        assertTrue(ProjectShortlist.filter(registry, "zzz").isEmpty())
        // The dialog lists the whole served list, so the shortlist chips are reachable there too.
        val short = ProjectShortlist.build("nothing named", registry)
        assertTrue(short.all { s -> all.any { it.projectId == s.projectId } })
    }

    private val many = (1..114).map { ProjectEntry("unit-$it", "Unit $it", listOf("alias $it")) }

    @Test fun the_shortlist_never_exceeds_eight() {
        val said = (1..30).joinToString(" ") { "unit $it" }
        val recent = (40..60).map { "unit-$it" }
        for (max in listOf(0, 1, 8, 9, 50)) {
            val list = ProjectShortlist.build(said, many, recent, max)
            assertTrue("max $max gave ${list.size}", list.size <= ProjectShortlist.MAX)
            assertEquals(list.size, list.map { it.projectId }.toSet().size)
        }
        assertEquals(8, ProjectShortlist.build("nothing named", many, emptyList()).size)
        assertTrue(ProjectShortlist.build("x", emptyList(), listOf("a")).isEmpty())
    }

    @Test fun named_projects_first_then_recent_then_served_order() {
        val list = ProjectShortlist.build("a note for alias 77 and unit 5", many, listOf("unit-9", "unit-77", "nosuch"))
        assertEquals(listOf("unit-77", "unit-5", "unit-9", "unit-1", "unit-2", "unit-3", "unit-4", "unit-6"),
            list.map { it.projectId })
    }

    @Test fun spoken_names_match_ids_names_and_aliases() {
        val p = RouteKit.config.projects
        assertEquals("bigbrain", ProjectShortlist.match("for big brain please", p)?.projectId)
        assertEquals("bigbrain", ProjectShortlist.match("the bigbrain thing", p)?.projectId)
        assertEquals("pusula", ProjectShortlist.match("Pusula: ask them", p)?.projectId)
        assertNull(ProjectShortlist.match("nothing here", p))
        val (proj, rest) = ProjectShortlist.prefix("the brain, the floor page is slow", p)!!
        assertEquals("bigbrain", proj.projectId)
        assertEquals("the floor page is slow", rest)
        assertNull(ProjectShortlist.prefix("garden shed: seeds", p))
    }
}
