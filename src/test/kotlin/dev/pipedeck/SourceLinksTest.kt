package dev.pipedeck

import dev.pipedeck.application.correlation.SourceLinks
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class SourceLinksTest {
    private fun refs(s: String) = SourceLinks.find(s).map { s.substring(it.start, it.end) to it.line }

    @Test fun findsDotNetPythonAndCompilerLocationsButNotUrlsOrBareNames() {
        assertEquals(listOf("/tmp/build/1a/repo/src/App/Svc.cs:line 42" to 42),
            refs("   at App.Svc.Run() in /tmp/build/1a/repo/src/App/Svc.cs:line 42").map { ("/" + it.first.substringAfter("/")) to it.second })
        assertEquals(listOf("/app/pkg/mod.py" to 12), SourceLinks.find("""  File "/app/pkg/mod.py", line 12, in run""").map { it.path to it.line })
        assertEquals(listOf("src/App/File.cs" to 7), SourceLinks.find("src/App/File.cs(7,13): error CS1002: ; expected").map { it.path to it.line })
        assertEquals(listOf("pkg/x_test.go" to 31), SourceLinks.find("    pkg/x_test.go:31:5: want 1").map { it.path to it.line })
        assertEquals(listOf("/w/src/Main.kt" to 3), SourceLinks.find("e: file:///w/src/Main.kt:3:9 Unresolved").map { it.path to it.line })
        assertTrue(SourceLinks.find("see https://github.com/org/repo/blob/main/a.cs:12 and host.example.com:443").isEmpty())
        assertTrue("bare file name", SourceLinks.find("at Foo.bar(Foo.kt:12)").isEmpty())
        assertTrue("line too long", SourceLinks.find("x".repeat(SourceLinks.MAX_LINE_LENGTH) + " a/b.cs:1").isEmpty())
    }

    @Test fun resolvesOnlyAnUnambiguousExistingFileUnderAProjectRoot() {
        val a = File("/proj/app"); val b = File("/proj/lib")
        val files = setOf(File(a, "src/App/Svc.cs"), File(a, "src/Util.cs"), File(b, "src/Util.cs"), File(b, "x/Only.cs"))
        val exists = { f: File -> f in files }
        val roots = listOf(a, b)
        assertEquals(File(a, "src/App/Svc.cs"), SourceLinks.resolve("/tmp/build/1a/repo/src/App/Svc.cs", roots, exists))
        assertNull("same relative path in two roots", SourceLinks.resolve("/tmp/build/src/Util.cs", roots, exists))
        assertEquals(File(b, "x/Only.cs"), SourceLinks.resolve("C:\\agent\\_work\\x\\Only.cs", roots, exists))
        assertEquals(File(a, "src/App/Svc.cs"), SourceLinks.resolve("/proj/app/src/App/Svc.cs", roots, exists))
        assertNull("no folder", SourceLinks.resolve("Svc.cs", roots, exists))
        assertNull("parent segments", SourceLinks.resolve("../app/src/App/Svc.cs", roots, exists))
        assertNull("missing locally", SourceLinks.resolve("/build/src/Gone.cs", roots, exists))
    }
}
