package dev.catchdev

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The 10-attachment cap — the backend's `MAX_ATTACHMENTS`, which counts the auto screenshot — at
 * the reporter-model level. Pure JVM: no Android types involved.
 */
class AttachmentCapTest {
    private data class Item(val name: String, val screenshot: Boolean = false)

    @Test
    fun theCapIsTheBackendsLimit() {
        assertEquals(10, AttachmentCap.MAX)
        assertEquals("Up to 10 attachments", AttachmentCap.LIMIT_HINT)
    }

    @Test
    fun keepsTheFirstTenWithTheScreenshotFirst() {
        val files = (1..11).map { Item("file$it") }
        val shot = Item("shot", screenshot = true)

        val (kept, dropped) = AttachmentCap.split(files + shot) { it.screenshot }

        assertEquals(10, kept.size)
        assertEquals("the screenshot is kept even when it came last", shot, kept.first())
        assertEquals((1..9).map { Item("file$it") }, kept.drop(1))
        assertEquals(listOf(Item("file10"), Item("file11")), dropped)
    }

    @Test
    fun underTheCapNothingIsDroppedOrReordered() {
        val items = listOf(Item("shot", screenshot = true)) + (1..9).map { Item("file$it") }

        val (kept, dropped) = AttachmentCap.split(items) { it.screenshot }

        assertEquals(items, kept)
        assertTrue(dropped.isEmpty())
    }

    @Test
    fun referencesAlreadyListedShrinkTheRoom() {
        val items = (1..5).map { Item("file$it") }
        assertEquals(3, AttachmentCap.split(items, limit = 3) { it.screenshot }.first.size)
        assertEquals("a full report takes nothing more", 0, AttachmentCap.split(items, limit = -2) { it.screenshot }.first.size)
    }

    @Test
    fun belowTheLimitEveryToolWorks() {
        assertEquals(
            AttachmentCap.Tools(attach = true, record = true, screenshot = true, limitReached = false),
            AttachmentCap.tools(count = 9, hasScreenshot = false),
        )
    }

    @Test
    fun atTheLimitTheToolsThatWouldAddAreDisabled() {
        assertEquals(
            "marking up the attached screenshot stays possible — it adds nothing",
            AttachmentCap.Tools(attach = false, record = false, screenshot = true, limitReached = true),
            AttachmentCap.tools(count = 10, hasScreenshot = true),
        )
        assertEquals(
            "re-adding a removed screenshot would be an 11th attachment",
            AttachmentCap.Tools(attach = false, record = false, screenshot = false, limitReached = true),
            AttachmentCap.tools(count = 10, hasScreenshot = false),
        )
    }
}
