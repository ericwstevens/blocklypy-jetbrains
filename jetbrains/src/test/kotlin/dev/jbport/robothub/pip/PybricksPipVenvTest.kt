package dev.jbport.robothub.pip

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Opt-in: runs the real install path against a venv.
 * `./gradlew test --tests '*PybricksPipVenvTest*' -Djbport.pipTest.venv=/path/to/venv` (needs network).
 */
class PybricksPipVenvTest {
    @Test
    fun installsPybricksIntoVenv() = runBlocking {
        val venv = System.getProperty("jbport.pipTest.venv")
        assumeTrue("set -Djbport.pipTest.venv=/path/to/venv to run", !venv.isNullOrBlank())
        val python = listOf("bin/python", "bin/python3", "Scripts/python.exe").map { File(venv!!, it) }.firstOrNull { it.isFile }
        assertNotNull("no python in $venv", python)
        val exe = python!!.path

        val before = PybricksPip.detect(exe)
        assertTrue("check before install: $before", before !is PybricksStatus.Unknown)
        val out = PybricksPip.run(PybricksPip.installCommand(exe), 10 * 60_000)
        assertEquals("pip output:\n${out.stdout}\n${out.stderr}", 0, out.exitCode)
        val after = PybricksPip.detect(exe)
        assertTrue("after install: $after", after is PybricksStatus.Installed)
        println("pip test: ${PybricksPip.resultMessage(before, after, venv!!)}")

        val import = PybricksPip.run(listOf(exe, "-c", "import pybricks.hubs; print('OK')"), 60_000)
        assertEquals(import.stderr, "OK", import.stdout.trim())
    }
}
