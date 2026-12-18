package io.github.tvk.fossslack

import io.github.tvk.fossslack.SlackMarkup.Kind
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SlackMarkupTest {
    private val users = mapOf("U2" to "Maya", "U3" to "A *literal* name")
    private val rooms = mapOf("C1" to Room("C1", "design", false))

    private fun render(message: JsonObject) = slackMarkup(message, "U2", users, rooms)
    private fun raw(text: String) = render(buildJsonObject { put("text", text) })
    private fun rich(parts: String) = render(Json.parseToJsonElement(
        """{"text":"ignore fallback <!here>","blocks":[{"type":"rich_text","elements":[$parts]}]}"""
    ).jsonObject)

    private fun SlackMarkup.ranges(kind: Kind) = spans.filter { it.kind == kind }.map { text.substring(it.start, it.end) }

    @Test fun nestedFormattingUsesDecodedOffsetsAndReadableNotificationText() {
        val message = raw(":wave: *Hello _there_* ~old~ <@U2> <#C1|stale> &amp; <@U3>")
        assertEquals("👋 Hello there old @Maya #design & @A *literal* name", message.text)
        assertTrue(message.mentionsMe)
        assertEquals(listOf("Hello there"), message.ranges(Kind.BOLD))
        assertEquals(listOf("there"), message.ranges(Kind.ITALIC))
        assertEquals(listOf("old"), message.ranges(Kind.STRIKE))
        assertEquals(listOf("@Maya", "#design", "@A *literal* name"), message.ranges(Kind.MENTION))
        assertEquals("snake_case_id 2 * 3 and *unclosed", raw("snake_case_id 2 * 3 and *unclosed").text)
    }

    @Test fun codeAndEscapesDoNotIntroduceLinksMentionsOrEmoji() {
        val result = raw("`<@U2> :wave:`\n```*bold*\n<!here> &lt;x&gt; https://example.org```\n&lt;@U2&gt; &amp;lt;")
        assertFalse(result.mentionsMe)
        assertEquals(listOf("<@U2> :wave:", "*bold*\n<!here> <x> https://example.org"), result.ranges(Kind.CODE))
        assertTrue(result.text.endsWith("<@U2> &lt;"))
        assertTrue(result.spans.all { it.kind == Kind.CODE })
        val plain = render(buildJsonObject { put("mrkdwn", false); put("text", "*a* <@U2>") })
        assertEquals(SlackMarkup("*a* <@U2>", false, emptyList()), plain)
    }

    @Test fun onlySafeLinksAreActionableAndDestinationsStaySeparateFromLabels() {
        val message = raw(
            "<https://example.org/a?x=1&amp;y=2|Read &amp; reply> <mailto:x@example.org> " +
                "<javascript:alert(1)|bad> <https://user:pass@bad.example|credentials> " +
                "https://example.org/a_b_c. <mailto:x@example.org?bcc=z@example.org|mail>"
        )
        assertEquals(listOf("Read & reply", "x@example.org", "https://example.org/a_b_c"), message.ranges(Kind.LINK))
        assertEquals(
            listOf("https://example.org/a?x=1&y=2", "mailto:x@example.org", "https://example.org/a_b_c"),
            message.spans.filter { it.kind == Kind.LINK }.map { it.value },
        )
        assertTrue(message.text.contains("credentials"))
    }

    @Test fun packagedEmojiIncludeAliasesAndSkinTonesInsideJoinedSequences() {
        assertTrue(standardEmojiNames.size > 4000)
        assertEquals(standardEmoji("+1"), standardEmoji("thumbsup"))
        assertEquals(standardEmoji("laughing"), standardEmoji("satisfied"))
        assertEquals("👩🏿‍💻", standardEmoji("female-technologist::skin-tone-6"))
        assertNull(standardEmoji("unlisted_company_logo"))
        val result = raw(":+1::skin-tone-3::rocket: :flag-de: :heart: :unlisted_company_logo:")
        assertEquals("👍🏼🚀 🇩🇪 ❤️ :unlisted_company_logo:", result.text)
        assertEquals(listOf(":unlisted_company_logo:"), result.ranges(Kind.EMOJI))
        assertEquals("unlisted_company_logo", result.spans.single().value)
    }

    @Test fun richTextRetainsExplicitStylesAndNeverReparsesLiteralTextOrFallback() {
        val result = rich(
            """{"type":"rich_text_section","elements":[
                {"type":"text","text":"*literal* <@U2> ","style":{"bold":true,"italic":true}},
                {"type":"emoji","name":"wave","skin_tone":2},
                {"type":"emoji","name":"+1","unicode":"1f44d-1f3fc"},
                {"type":"emoji","name":"teamcat"},
                {"type":"link","url":"https://example.org/","text":"open"},
                {"type":"link","url":"intent://example.org/","text":"inert"}
            ]}"""
        )
        assertEquals("*literal* <@U2> 👋🏻👍🏼:teamcat:openinert", result.text)
        assertFalse(result.mentionsMe)
        assertEquals(listOf("*literal* <@U2> "), result.ranges(Kind.BOLD))
        assertEquals(result.ranges(Kind.BOLD), result.ranges(Kind.ITALIC))
        assertEquals(listOf("open"), result.ranges(Kind.LINK))
        assertEquals(listOf(":teamcat:"), result.ranges(Kind.EMOJI))
    }

    @Test fun listsQuotesAndPreformattedBlocksStayDistinct() {
        val result = rich(
            """{"type":"rich_text_list","style":"ordered","indent":1,"offset":2,"elements":[
                {"type":"rich_text_section","elements":[{"type":"user","user_id":"U2"}]},
                {"type":"rich_text_section","elements":[{"type":"channel","channel_id":"C1"}]}
            ]},
            {"type":"rich_text_quote","elements":[{"type":"text","text":"quote"}]},
            {"type":"rich_text_preformatted","elements":[{"type":"text","text":"*keep* :wave:"}]}"""
        )
        assertEquals("  3. @Maya\n  4. #design\n│ quote\n*keep* :wave:", result.text)
        assertEquals(listOf("*keep* :wave:"), result.ranges(Kind.CODE))
        assertTrue(result.mentionsMe)
        assertEquals("│ quoted\n• point\n• two", raw("&gt; quoted\n- point\n* two").text)
    }

    @Test fun integrationBlocksRespectPlainTextAndMrkdwn() {
        val message = render(Json.parseToJsonElement(
            """{"blocks":[
                {"type":"header","text":{"type":"plain_text","text":"Deploy <@U2>"}},
                {"type":"section","text":{"type":"mrkdwn","text":"*Done* :rocket:"}},
                {"type":"context","elements":[{"type":"plain_text","text":"A &amp; B"}]}
            ]}"""
        ).jsonObject)
        assertEquals("Deploy <@U2>\nDone 🚀\nA & B", message.text)
        assertFalse(message.mentionsMe)
        assertEquals(listOf("Deploy <@U2>", "Done"), message.ranges(Kind.BOLD))
    }
}
