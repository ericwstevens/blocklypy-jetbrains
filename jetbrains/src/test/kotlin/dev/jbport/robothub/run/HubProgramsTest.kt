package dev.jbport.robothub.run

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path

class HubProgramsTest {
    @Test
    fun magicHeaderMatchesUpstream() {
        assertEquals(MagicHeader(autostart = true, slot = 0), MagicHeader.parseLine("# LEGO slot:0 autostart"))
        assertEquals(MagicHeader(autostart = false, slot = 12), MagicHeader.parseLine("  #lego Slot: 12"))
        assertEquals(MagicHeader(autostart = true, slot = null), MagicHeader.parseLine("# LEGO AUTOSTART"))
        assertEquals(MagicHeader(autostart = false, slot = null), MagicHeader.parseLine("# LEGO autostarted"))
        assertNull(MagicHeader.parseLine("print('# LEGO autostart')"))
        assertNull(MagicHeader.parseLine("## not LEGO"))
    }

    @Test
    fun magicHeaderOnlyInFirstLines() {
        assertEquals(true, MagicHeader.find("#!/usr/bin/env pybricks\n\n# LEGO slot:3 autostart\nprint(1)\n")?.autostart)
        assertNull(MagicHeader.find("a\nb\nc\nd\ne\n# LEGO autostart\n"))
    }

    @Test
    fun detectsHubPrograms() {
        assertTrue(HubProgramDetector.looksLikeHubProgram("from pybricks.hubs import PrimeHub\n"))
        assertTrue(HubProgramDetector.looksLikeHubProgram("import os\nimport pybricks\n"))
        assertTrue(HubProgramDetector.looksLikeHubProgram("# LEGO slot:1\nprint('x')\n"))
        assertTrue(HubProgramDetector.looksLikeHubProgram("import runloop\nfrom hub import light_matrix\n"))
        assertFalse(HubProgramDetector.looksLikeHubProgram("import os\nprint('pybricks')\n"))
        assertFalse(HubProgramDetector.looksLikeHubProgram("from pybricksdev import x\n"))
    }

    @Test
    fun parsesTracebackFrames() {
        val line = "  File \"robot/drive.py\", line 12, in turn"
        val f = TracebackLinks.parse(line)!!
        assertEquals("robot/drive.py", f.name)
        assertEquals(12, f.line)
        assertEquals("File \"robot/drive.py\", line 12", line.substring(f.start, f.end))
        assertNull(TracebackLinks.parse("NameError: name 'x' isn't defined"))
    }

    @Test
    fun resolvesNamesRunDirFirstThenRootsThenModules() {
        val run = Path.of("/proj/tools/multi/main.py")
        val roots = listOf(Path.of("/proj"))
        val existing = setOf(
            run,
            Path.of("/proj/tools/multi/helper.py"),
            Path.of("/proj/lib/util.py"),
            Path.of("/proj/tools/multi/pkg/__init__.py"),
            Path.of("/proj/tools/multi/pkg/mod.py"),
        )
        fun r(name: String) = TracebackLinks.resolve(name, run, roots) { it in existing }
        assertEquals(run, r("__main__.py"))
        assertEquals(run, r("__main__"))
        assertEquals(run, r("main.py"))
        assertEquals(Path.of("/proj/tools/multi/helper.py"), r("helper.py"))
        assertEquals(Path.of("/proj/tools/multi/helper.py"), r("helper"))
        assertEquals(Path.of("/proj/lib/util.py"), r("lib/util.py"))
        assertEquals(Path.of("/proj/tools/multi/pkg/mod.py"), r("pkg.mod"))
        assertEquals(Path.of("/proj/tools/multi/pkg/__init__.py"), r("pkg"))
        assertEquals(Path.of("/proj/tools/multi/helper.py"), r("/flash/helper.py"))
        assertEquals(Path.of("/proj/lib/util.py"), r("/proj/lib/util.py"))
        assertNull(r("missing.py"))
    }

    @Test
    fun runPathsAreProjectRelative() {
        assertEquals("tools/hw-tests/hello.py", RunPaths.toStored("/proj", "/proj/tools/hw-tests/hello.py"))
        assertEquals("/elsewhere/a.py", RunPaths.toStored("/proj", "/elsewhere/a.py"))
        assertEquals(Path.of("/proj/tools/hw-tests/hello.py"), RunPaths.resolve("/proj", "tools/hw-tests/hello.py"))
        assertEquals(Path.of("/elsewhere/a.py"), RunPaths.resolve("/proj", "/elsewhere/a.py"))
        assertNull(RunPaths.resolve("/proj", " "))
    }
}
