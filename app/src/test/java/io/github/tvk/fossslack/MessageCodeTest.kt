package io.github.tvk.fossslack

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class MessageCodeTest {
    @Test fun fencedCodeStaysLiteralAndLaterLinkOffsetsAreRebased() {
        val raw = "Intro `inline`\n```\n  a &lt; b\n:wave: *bold*\n```\n<https://example.org|Details>"
        val markup = slackMarkup(buildJsonObject { put("text", raw) }, "U1", emptyMap(), emptyMap())
        val parts = markup.parts()
        assertEquals(listOf(false, true, false), parts.map { it.block })
        assertEquals("Intro inline", parts.first().content.text)
        assertEquals(SlackMarkup.Kind.CODE, parts.first().content.spans.single().kind)
        assertEquals("  a < b\n:wave: *bold*", parts[1].content.text)
        assertEquals("Details", parts.last().content.text)
        val link = parts.last().content.spans.single()
        assertEquals(SlackMarkup.Kind.LINK, link.kind)
        assertEquals(0, link.start)
        assertEquals(7, link.end)
    }

    @Test fun richTextPreformattedBlocksAreSeparateEvenWhenTheyContainOneLine() {
        val data = Json.parseToJsonElement("""{"text":"fallback","blocks":[{"type":"rich_text","elements":[
            {"type":"rich_text_preformatted","elements":[{"type":"text","text":"  x"}]},
            {"type":"rich_text_preformatted","elements":[{"type":"text","text":"*y*"}]}]}]}""").jsonObject
        val parts = slackMarkup(data, "U1", emptyMap(), emptyMap()).parts()
        assertTrue(parts.all { it.block })
        assertEquals(listOf("  x", "*y*"), parts.map { it.content.text })
    }
}
