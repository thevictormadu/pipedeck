package dev.pipedeck

import dev.pipedeck.application.logs.*
import org.junit.Assert.*
import org.junit.Test

class LogTest {
    @Test fun stripsAnsiOscAndControls() {
        val b = LogBuffer()
        b.append("\u001B[31mred\u001B[0m \u001B]0;title\u0007ok\u0000\u0008x\n")
        assertEquals(listOf("red okx"), b.snapshot())
    }

    @Test fun handlesPartialChunksAndCrLfSplit() {
        val b = LogBuffer()
        b.append("hel"); b.append("lo\r"); b.append("\nworld\n")
        assertEquals(listOf("hello", "world"), b.snapshot())
    }

    @Test fun flushEmitsTrailingLine() {
        val b = LogBuffer()
        b.append("tail"); assertEquals(0, b.lineCount)
        b.flush(); assertEquals(listOf("tail"), b.snapshot())
    }

    @Test fun longLinesAreCut() {
        val b = LogBuffer(maxLineLength = 10)
        b.append("x".repeat(50) + "\n")
        assertTrue(b.snapshot().single().length <= 40)
        assertTrue(b.truncated)
    }

    @Test fun lineCapEvictsOldestAndReportsDrops() {
        val b = LogBuffer(maxLines = 3)
        b.append((1..5).joinToString("") { "l$it\n" })
        assertEquals(listOf("l3", "l4", "l5"), b.snapshot())
        assertTrue(b.truncated)
        val d = b.drain()
        assertEquals(2, d.droppedFromHead)
        assertEquals(5, d.added.size)
    }

    @Test fun drainIsIncrementalAndClearBumpsEpoch() {
        val b = LogBuffer()
        b.append("a\n"); val d1 = b.drain()
        b.append("b\n"); val d2 = b.drain()
        assertEquals(listOf("b"), d2.added)
        b.clear()
        assertNotEquals(d1.epoch, b.drain().epoch)
        assertEquals(0, b.lineCount)
    }

    @Test fun resyncReturnsAllLinesEvenAfterTheyWereDrained() {
        val b = LogBuffer()
        b.append("a\nb\n"); b.drain()
        assertEquals(listOf("a", "b"), b.resync().added)
        b.append("c\n")
        assertEquals(listOf("c"), b.drain().added)
    }

    @Test fun utf8SplitAcrossChunks() {
        val bytes = "héllo €".toByteArray()
        val dec = Utf8ChunkDecoder()
        val s = dec.decode(bytes.copyOfRange(0, 2)) + dec.decode(bytes.copyOfRange(2, bytes.size), true)
        assertEquals("héllo €", s)
    }

    @Test fun searchCaseAndRegex() {
        assertEquals(2, LogSearch.find("Foo foo", "foo", false, false).matches.size)
        assertEquals(1, LogSearch.find("Foo foo", "foo", true, false).matches.size)
        assertEquals(1, LogSearch.find("a.b axb", "a.b", false, false).matches.size)
        assertEquals(2, LogSearch.find("a.b axb", "a.b", false, true).matches.size)
    }

    @Test fun invalidRegexReportsError() {
        val r = LogSearch.find("abc", "(", false, true)
        assertNotNull(r.error); assertTrue(r.matches.isEmpty())
    }

    @Test fun catastrophicRegexIsBounded() {
        val text = "a".repeat(40) + "!"
        val t0 = System.nanoTime()
        LogSearch.find(text, "(a+)+$", false, true, budgetMs = 100)
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 3_000)
    }

    @Test fun errorLinesFound() {
        assertEquals(listOf(1), LogSearch.errorLines(listOf("fine", "Connection refused")))
    }

    @Test fun jsonLinesAreDetectedAndPrettyPrintedWithoutChangingOtherLines() {
        val json = """{"@timestamp":"2026-12-17T09:50:04Z","message":"Accepted <TaskAck> for workflow","log":{"level":"INFO","line":36}}"""
        val stamped = "2026-12-17T09:50:04.446868700Z $json"
        val plain = listOf("[INFO] starting {name}", "{name} started", "Connection refused", "[1, abc]")
        assertEquals(LogFormat.Kind.JSON, LogFormat.detect(listOf(json, stamped, "plain line", "")))
        assertEquals(LogFormat.Kind.PLAIN, LogFormat.detect(plain + json))
        plain.forEach { assertEquals(it, listOf(it), LogFormat.pretty(it)) }
        assertEquals(listOf("{truncated"), LogFormat.pretty("{truncated"))

        // kubectl --prefix (all-pods logs) keeps the pod label on the first line and still formats the JSON.
        val prefixed = LogFormat.pretty("[pod/web-7d9-abc/app] $stamped")
        assertEquals("[pod/web-7d9-abc/app] 2026-12-17T09:50:04.446868700Z {", prefixed.first())
        assertEquals(LogFormat.Kind.JSON, LogFormat.detect(listOf("[pod/web-a/app] $json", "[pod/web-b/app] $json")))
        assertEquals(listOf("[pod/web-a/app] plain [1, abc]"), LogFormat.pretty("[pod/web-a/app] plain [1, abc]"))

        val p = LogFormat.pretty(stamped)
        assertEquals("2026-12-17T09:50:04.446868700Z {", p.first())
        assertTrue(p.contains("  \"message\": \"Accepted <TaskAck> for workflow\","))
        assertTrue(p.contains("    \"line\": 36"))
        assertEquals("}", p.last())
        assertEquals(listOf("[", "  1,", "  2", "]"), LogFormat.pretty("[1, 2]"))
    }

    @Test fun prettyJsonTokensForColouring() {
        val json = LogFormat.pretty("""{"msg":"a \"q\": b","n":-1.5e3,"ok":true,"none":null,"list":[false, 2]}""").joinToString("\n")
        val found = LogFormat.tokens(json).map { json.substring(it.start, it.end) to it.kind }
        assertEquals(listOf(
            "\"msg\"" to LogFormat.TokenKind.KEY, "\"a \\\"q\\\": b\"" to LogFormat.TokenKind.STRING,
            "\"n\"" to LogFormat.TokenKind.KEY, "-1.5e3" to LogFormat.TokenKind.NUMBER,
            "\"ok\"" to LogFormat.TokenKind.KEY, "true" to LogFormat.TokenKind.KEYWORD,
            "\"none\"" to LogFormat.TokenKind.KEY, "null" to LogFormat.TokenKind.KEYWORD,
            "\"list\"" to LogFormat.TokenKind.KEY, "false" to LogFormat.TokenKind.KEYWORD, "2" to LogFormat.TokenKind.NUMBER,
        ), found)
    }

    @Test fun followSurvivesLayoutChangesAndStopsOnlyOnUserScrollUp() {
        fun r(y: Int, h: Int = 500) = java.awt.Rectangle(0, y, 800, h)
        fun decide(following: Boolean, old: java.awt.Rectangle?, new: java.awt.Rectangle, content: Int = 2000, user: Boolean = false) =
            dev.pipedeck.ui.editor.TailFollow.decide(following, old, new, content, user, 4)
        // Header row or find bar appears: the viewport gets shorter, its top stays, so the end goes out of view.
        assertEquals(dev.pipedeck.ui.editor.TailFollow.Step.RESCROLL, decide(true, r(1500), r(1500, 450)))
        // Lines dropped from the head at the memory limit pull the view up, with or without the content shrinking (regression).
        assertEquals(dev.pipedeck.ui.editor.TailFollow.Step.RESCROLL, decide(true, r(1500), r(1400), content = 2100))
        assertEquals(dev.pipedeck.ui.editor.TailFollow.Step.RESCROLL, decide(true, r(1500), r(1200)))
        // Late soft-wrap layout makes the content taller without any scroll.
        assertEquals(dev.pipedeck.ui.editor.TailFollow.Step.RESCROLL, decide(true, r(1500), r(1500), content = 2100))
        // The user scrolls up (wheel, scrollbar, keys, find match).
        assertEquals(dev.pipedeck.ui.editor.TailFollow.Step.STOP, decide(true, r(1500), r(1200), user = true))
        assertEquals(dev.pipedeck.ui.editor.TailFollow.Step.NONE, decide(true, r(1400), r(1500)))
        // Not following: the user scrolling down to the end follows again; layout changes and resizes do not.
        assertEquals(dev.pipedeck.ui.editor.TailFollow.Step.START, decide(false, r(1200), r(1500), user = true))
        assertEquals(dev.pipedeck.ui.editor.TailFollow.Step.NONE, decide(false, r(1200), r(1500)))
        assertEquals(dev.pipedeck.ui.editor.TailFollow.Step.NONE, decide(false, r(1500), r(1500, 450), content = 1950))
        assertEquals(dev.pipedeck.ui.editor.TailFollow.Step.NONE, decide(false, r(1500), r(1000), user = true))
    }

    @Test fun keepsAnsiColoursAsSpansBesideThePlainText() {
        val p = Ansi.parse("10:34:50  \u001B[1mselected worker:\u001B[0m aws \u001B[1;36mINFO\u001B[0m \u001B[38;5;208mx\u001B[38;2;1;2;3my")
        assertEquals("10:34:50  selected worker: aws INFO xy", p.text)
        assertEquals(listOf(
            StyleSpan(10, 26, AnsiStyle(bold = true)),
            StyleSpan(31, 35, AnsiStyle(fg = 6, bold = true)),
            StyleSpan(36, 37, AnsiStyle(fg = 208)),
            StyleSpan(37, 38, AnsiStyle(fg = AnsiStyle.rgb(1, 2, 3))),
        ), p.spans)
        // Other sequences and controls are still removed, never interpreted; bad SGR parameters change nothing.
        val q = Ansi.parse("\u001B]0;title\u0007a\u001B[2Kb\u001B[?25lc\u0000\u001B[31;<md\u001B[91;42me")
        assertEquals("abcde", q.text)
        assertEquals(listOf(StyleSpan(4, 5, AnsiStyle(fg = 9, bg = 2))), q.spans)
        assertEquals(0x080808, AnsiStyle.xtermRgb(232)); assertEquals(0xFF0000, AnsiStyle.xtermRgb(196))
    }

    @Test fun bufferCarriesColourAcrossLinesAndClampsCutLines() {
        val b = LogBuffer(maxLineLength = 5)
        b.append("\u001B[32mgreen\nstill green\u001B[0m plain\nplain\n")
        val d = b.drain()
        assertEquals(listOf("green", "still" + LogBuffer.TRUNCATION_MARK, "plain"), d.added)
        assertEquals(listOf(StyleSpan(0, 5, AnsiStyle(fg = 2))), d.stylesOf(0))
        assertEquals(listOf(StyleSpan(0, 5, AnsiStyle(fg = 2))), d.stylesOf(1))
        assertTrue(d.stylesOf(2).isEmpty())
        assertEquals(d.styles, b.resync().styles)
        b.clear(); b.append("after clear\n")
        assertTrue("clear resets the colour", b.drain().stylesOf(0).isEmpty())
    }
}
