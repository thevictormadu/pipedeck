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
}
