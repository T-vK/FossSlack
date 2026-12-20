package io.github.tvk.fossslack

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import io.github.tvk.fossslack.MessageFormat.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class FormattingTest {
    private fun draft(text: String, start: Int = 0, end: Int = text.length) =
        TextFieldValue(text, TextRange(start, end))

    @Test fun inlineStylesKeepSelectedContentAndDirectionAndToggleOff() {
        for (format in listOf(BOLD, ITALIC, STRIKE, INLINE_CODE, CODE_BLOCK)) {
            val value = draft("a word!", 6, 2)
            val added = value.formatSelection(format)
            val marker = format.marker
            assertEquals("a " + marker + "word" + marker + "!", added.text)
            assertEquals(TextRange(6 + marker.length, 2 + marker.length), added.selection)
            assertEquals(value, added.formatSelection(format))
        }
        assertEquals(draft(" *word*  ", 2, 6), draft(" word  ").formatSelection(BOLD))
        assertEquals(draft("word"), draft("~word~").formatSelection(STRIKE))
        assertEquals(draft("```A\nB```", 3, 6), draft("A\nB").formatSelection(INLINE_CODE))
        assertEquals(draft("word"), draft("`word`").formatSelection(INLINE_CODE))
        val block = draft("word").formatSelection(CODE_BLOCK)
        assertEquals(draft("`word`", 1, 5), block.formatSelection(INLINE_CODE))
    }

    @Test fun collapsedCaretSitsInsideEmptyDelimitersAndNeverSplitsEmoji() {
        val caret = draft("a b", 2, 2)
        assertEquals(draft("a **b", 3, 3), caret.formatSelection(BOLD))
        assertEquals(caret, caret.formatSelection(BOLD).formatSelection(BOLD))
        assertEquals(draft("``````", 3, 3), draft("").formatSelection(CODE_BLOCK))
        assertEquals(draft("_🚀_!", 1, 3), draft("🚀!", 0, 1).formatSelection(ITALIC))
        assertEquals(draft("🚀~~!", 3, 3), draft("🚀!", 1, 1).formatSelection(STRIKE))
    }

    @Test fun wholeLinesIncludePartialFirstButExcludeUnselectedNextLine() {
        val value = draft("hi\none\ntwo\nend", 11, 4)
        val quoted = value.formatSelection(QUOTE)
        assertEquals(draft("hi\n> one\n> two\nend", 15, 6), quoted)
        assertEquals(value, quoted.formatSelection(QUOTE))
        assertEquals(draft("> ", 2, 2), draft("").formatSelection(QUOTE))
        assertEquals(draft("x\n• ", 4, 4), draft("x\n", 2, 2).formatSelection(BULLETS))
    }

    @Test fun listsCanBeConvertedOrRemovedWithoutDuplicatingPrefixes() {
        val value = draft("x\ny")
        val bullets = value.formatSelection(BULLETS)
        assertEquals(draft("• x\n• y", 2, 7), bullets)
        assertEquals(value, bullets.formatSelection(BULLETS))
        val numbers = bullets.formatSelection(NUMBERS)
        assertEquals(draft("1. x\n2. y", 3, 9), numbers)
        assertEquals(value, numbers.formatSelection(NUMBERS))
        val many = draft((1..11).joinToString("\n") { "line" })
        val list = many.formatSelection(NUMBERS)
        assertTrue(list.text.endsWith("10. line\n11. line"))
        assertEquals(many, list.formatSelection(NUMBERS))
    }

    @Test fun webLinksReplaceOnlyTheSelectionAndHaveSafeDestinations() {
        val value = draft("See site.", 8, 4)
        val url = "https://example.org/a?b=c&d=e"
        val linked = value.insertLink(url, "A & B")
        assertEquals("See <$url|A & B>.", linked.text)
        assertEquals(TextRange(linked.text.length - 1), linked.selection)
        assertEquals("See <$url|$url>.", value.insertLink(url, "").text)
        for (invalid in listOf(
            "javascript:alert(1)", "data:text/html,x", "file:///x", "https:///x", "https://@x",
            "https://user:pass@x", "https://x/ a", "http://x\\y", "$url|@user", "$url><!channel>",
        )) assertEquals(invalid, value, value.insertLink(invalid, "x"))
        for (invalid in listOf("two\nlines", "a|b", "<@W1>", "><!here>")) {
            assertEquals(invalid, value, value.insertLink(url, invalid))
        }
    }

    @Test fun mentionsAndCodeExamplesRemainLiteral() {
        assertEquals(
            "&lt;@U3&gt; &amp; &lt;!here&gt; &lt;#C2&gt; &lt;https://a@b|link&gt; &lt;javascript:a|link&gt;",
            messageMrkdwn("<@U3> & <!here> <#C2> <https://a@b|link> <javascript:a|link>"),
        )
        assertEquals(
            "`&lt;https://example.org|URL&gt;`\n```\n&gt; &lt;@U3&gt; &amp; a &gt; b\n```\n> a &gt; b",
            messageMrkdwn("`<https://example.org|URL>`\n```\n> <@U3> & a > b\n```\n> a > b"),
        )
    }

    @Test fun threadPayloadRoundTripsThroughSlackRendererWithoutMentions() = runBlocking {
        var sent: Map<String, String>? = null
        val client = SlackClient(Rpc { method, args ->
            assertEquals("chat.postMessage", method)
            sent = args
            buildJsonObject { put("ok", true) }
        })
        client.send("C1", "> *Bold* <https://example.org/x?a=1&b=2|A & B> <@U3>", "10.1")
        val payload = checkNotNull(sent)
        assertEquals("C1", payload["channel"])
        assertEquals("10.1", payload["thread_ts"])
        assertEquals("false", payload["unfurl_links"])
        val raw = payload.getValue("text")
        assertEquals("> *Bold* <https://example.org/x?a=1&amp;b=2|A &amp; B> &lt;@U3&gt;", raw)
        val result = slackMarkup(buildJsonObject { put("text", raw) }, "U3", emptyMap(), emptyMap())
        assertFalse(result.mentionsMe)
        assertEquals("│ Bold A & B <@U3>", result.text)
        assertEquals(
            listOf(SlackMarkup.Kind.QUOTE, SlackMarkup.Kind.BOLD, SlackMarkup.Kind.LINK),
            result.spans.map { it.kind },
        )
        assertEquals("https://example.org/x?a=1&b=2", result.spans.last().value)
    }
}
