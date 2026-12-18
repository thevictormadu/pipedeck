package dev.pipedeck

import dev.pipedeck.application.logs.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant

/** Decision 101: the whole log on disk once lines are dropped, and the step outline. */
class FullLogTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun buffer(max: Int = 3): Pair<LogBuffer, LogSpill> {
        val spill = LogSpill(tmp.root.toPath().resolve("logs"))
        return LogBuffer(maxLines = max).also { it.spillTo(spill) } to spill
    }

    @Test fun shortLogsNeverTouchTheDisk() {
        val (b, _) = buffer()
        b.append("a\nb\nc\n")
        assertNull(b.fullLog())
        assertFalse(Files.exists(tmp.root.toPath().resolve("logs")))
    }

    @Test fun droppedLinesAreKeptInTheFullLogAndDrainsNumberLinesFromTheStart() {
        val (b, _) = buffer()
        b.append("1\n2\n3\n")
        assertEquals(0L, b.drain().firstLine)
        b.append("4\n5\n")
        val d = b.drain()
        assertEquals(3L, d.firstLine)
        assertEquals(listOf("3", "4", "5"), b.snapshot())
        val full = b.fullLog()!!
        assertEquals(listOf("1", "2", "3", "4", "5"), Files.readAllLines(full.path))
        assertEquals(5L, full.lines)
        assertEquals(2L, b.resync().firstLine)
        if ("posix" in full.path.fileSystem.supportedFileAttributeViews())
            assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(full.path)))
    }

    @Test fun clearStartsAgainAndDiscardDeletesForGood() {
        val (b, _) = buffer()
        b.append("1\n2\n3\n4\n")
        val first = b.fullLog()!!.path
        b.clear()
        assertFalse(Files.exists(first))
        assertNull(b.fullLog())
        b.append("x\n")
        assertEquals(0L, b.drain().firstLine)
        b.append("y\nz\nw\n")
        assertEquals(listOf("x", "y", "z", "w"), Files.readAllLines(b.fullLog()!!.path))
        val second = b.fullLog()!!.path
        b.discardSpill()
        assertFalse(Files.exists(second))
        b.append("more\nlines\nstill\narriving\n")
        assertNull("a stopping stream does not start a new file", b.fullLog())
    }

    @Test fun sizeCapStopsTheCopy() {
        val spill = LogSpill(tmp.root.toPath(), maxBytes = 10)
        val b = LogBuffer(maxLines = 1).also { it.spillTo(spill) }
        b.append("aaaa\nbbbb\ncccc\n")
        val full = b.fullLog()!!
        assertTrue(full.capped)
        assertEquals(2L, full.lines)
    }

    @Test fun cleanUpRemovesOnlyOldFiles() {
        val dir = tmp.root.toPath()
        val old = Files.createFile(dir.resolve("log-old.log"))
        val fresh = Files.createFile(dir.resolve("log-new.log"))
        val other = Files.createFile(dir.resolve("keep.txt"))
        Files.setLastModifiedTime(old, FileTime.from(Instant.now().minus(Duration.ofDays(2))))
        Files.setLastModifiedTime(other, FileTime.from(Instant.now().minus(Duration.ofDays(2))))
        LogSpill.cleanUp(dir)
        assertFalse(Files.exists(old)); assertTrue(Files.exists(fresh)); assertTrue(Files.exists(other))
    }

    private fun outlineOf(text: String, max: Int = 10_000): List<LogOutline.Entry> {
        val b = LogBuffer(maxLines = max)
        b.append(text); b.flush()
        val d = b.drain()
        return LogOutline().apply { d.added.forEachIndexed { i, l -> add(l, d.stylesOf(i), d.firstLine + i) } }.entries()
    }

    @Test fun outlineOfAFailedFlyWatch() {
        val text = javaClass.getResource("/fly/8.3/watch-failed.txt")!!.readText()
        val e = outlineOf(text)
        // "FAIL" alone is not an error-looking line (same rule as the editor's error marks).
        assertEquals(listOf(LogOutline.Kind.STEP, LogOutline.Kind.RESULT), e.map { it.kind })
        assertEquals("running tests", e[0].text)
        assertEquals("worker-1", e[0].worker)
        assertEquals(0L, e[0].line)
        assertEquals("failed", e[1].text); assertTrue(e[1].problem); assertEquals(7L, e[1].line)
    }

    @Test fun outlineSplitsStepsAndNamesChecksAndUnnamedSteps() {
        val b = "\u001B[1m"; val r = "\u001B[0m"
        val e = outlineOf(
            "${b}initializing check: repo$r\nfind or create container\n" +
                "${b}initializing$r\n${b}selected worker:$r w2\nfetching image\nplain output\n" +
                "${b}selected worker:$r w3\n12:00:01  ${b}running make$r\nerror: one\nerror: two\n${b}succeeded$r\n" +
                "initializing\n", // not bold: just output
        )
        assertEquals(listOf("check repo", "fetching image", "running make", "error: one", "succeeded"), e.map { it.text })
        assertEquals(listOf(0L, 2L, 6L, 8L, 10L), e.map { it.line })
        assertEquals("w3", e[2].worker)
        assertEquals(2, e[2].errors)
        assertEquals(LogOutline.Kind.ERROR, e[3].kind)
        assertFalse(e[4].problem)
    }
}
