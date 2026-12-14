package com.ouroboros.ring.bigbrain

import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Android backup never copies the capture folder (recordings, transcripts,
 * the outbox, whose restore would replay a task) or the Floor cache (review
 * round 1, finding 3): both rule files, every section.
 */
class BackupRulesTest {

    private fun xml(name: String): File =
        listOf("src/main/res/xml/$name", "app/src/main/res/xml/$name").map { File(it) }.firstOrNull { it.exists() }
            ?: error("$name not found from ${File(".").absolutePath}")

    private fun excludes(section: Element): Set<String> {
        val nodes = section.getElementsByTagName("exclude")
        return (0 until nodes.length).map { nodes.item(it) as Element }
            .filter { it.getAttribute("domain") == "file" }
            .map { it.getAttribute("path").trim().trimEnd('/') }
            .toSet()
    }

    private fun root(name: String): Element =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml(name)).documentElement

    private fun assertCaptureExcluded(where: String, paths: Set<String>) {
        assertTrue("$where must exclude the capture folder: $paths", CaptureStore.DIR in paths)
        assertTrue("$where must exclude the Floor cache: $paths", "${CaptureStore.DIR}/floor.json" in paths)
    }

    @Test fun full_backup_content_excludes_the_capture_folder_and_the_floor_cache() {
        val r = root("backup_rules.xml")
        assertTrue(r.tagName == "full-backup-content")
        assertCaptureExcluded("full-backup-content", excludes(r))
    }

    @Test fun cloud_backup_and_device_transfer_exclude_the_capture_folder_and_the_floor_cache() {
        val r = root("data_extraction_rules.xml")
        for (tag in listOf("cloud-backup", "device-transfer")) {
            val sections = r.getElementsByTagName(tag)
            assertTrue("$tag section present", sections.length == 1)
            assertCaptureExcluded(tag, excludes(sections.item(0) as Element))
        }
    }
}
