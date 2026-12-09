package dev.jbport.robothub.pip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PybricksPipTest {
    @Test
    fun commandsMatchUpstream() {
        assertEquals(listOf("/v/bin/python", "-m", "pip", "install", "--upgrade", "pybricks"), PybricksPip.installCommand("/v/bin/python"))
        val v = PybricksPip.versionCommand("/v/bin/python")
        assertEquals(listOf("/v/bin/python", "-c"), v.take(2))
        assertTrue(v[2].contains("importlib.metadata"))
    }

    @Test
    fun parsesVersionOutput() {
        assertEquals(PybricksStatus.Installed("3.6.1"), PybricksPip.parseVersionOutput(0, "noise\nPYBRICKS_VERSION=3.6.1\n"))
        assertEquals(PybricksStatus.Missing, PybricksPip.parseVersionOutput(0, "PYBRICKS_VERSION=\r\n"))
        val broken = PybricksPip.parseVersionOutput(1, "", "Traceback…\nModuleNotFoundError: No module named 'importlib.metadata'\n")
        assertEquals(PybricksStatus.Unknown("ModuleNotFoundError: No module named 'importlib.metadata'"), broken)
        assertTrue(PybricksPip.parseVersionOutput(0, "no marker") is PybricksStatus.Unknown)
    }

    @Test
    fun promptIsInstallOrUpgrade() {
        val install = PybricksPip.prompt(null)
        assertEquals("Install", install.button)
        assertTrue(install.message.contains("not found"))
        val upgrade = PybricksPip.prompt("3.5.0")
        assertEquals("Upgrade", upgrade.button)
        assertTrue(upgrade.message.contains("3.5.0"))
    }

    @Test
    fun ensureOnceDecision() {
        assertEquals(EnsureDecision.SKIP, PybricksPip.ensureDecision(true, PybricksStatus.Missing))
        assertEquals(EnsureDecision.MARK_SILENTLY, PybricksPip.ensureDecision(false, PybricksStatus.Installed("3.6.1")))
        assertEquals(EnsureDecision.ASK, PybricksPip.ensureDecision(false, PybricksStatus.Missing))
        assertEquals(EnsureDecision.SKIP, PybricksPip.ensureDecision(false, PybricksStatus.Unknown("x")))
        assertEquals(EnsureDecision.SKIP, PybricksPip.ensureDecision(false, null))
    }

    @Test
    fun resultMessages() {
        assertEquals("Installed pybricks 3.6.1 in venv.", PybricksPip.resultMessage(PybricksStatus.Missing, PybricksStatus.Installed("3.6.1"), "venv"))
        assertEquals("Upgraded pybricks from 3.5.0 to 3.6.1 in venv.",
            PybricksPip.resultMessage(PybricksStatus.Installed("3.5.0"), PybricksStatus.Installed("3.6.1"), "venv"))
        assertTrue(PybricksPip.resultMessage(PybricksStatus.Installed("3.6.1"), PybricksStatus.Installed("3.6.1"), "venv")!!.contains("already"))
        assertNull(PybricksPip.resultMessage(PybricksStatus.Missing, PybricksStatus.Missing, "venv"))
    }

    @Test
    fun errorSummaryPrefersPipErrors() {
        assertEquals("ERROR: No matching distribution found for pybricks",
            PybricksPip.errorSummary("Collecting pybricks\nERROR: No matching distribution found for pybricks\n\nnotice: x\n"))
        assertEquals("/v/bin/python: No module named pip", PybricksPip.errorSummary("/v/bin/python: No module named pip\n"))
        assertNull(PybricksPip.errorSummary("  \n"))
    }

    @Test
    fun detectsPybricksImports() {
        assertTrue(PybricksPip.importsPybricks("from pybricks.hubs import PrimeHub\n"))
        assertTrue(PybricksPip.importsPybricks("\"\"\"doc\"\"\"\nimport pybricks\n"))
        assertTrue(PybricksPip.importsPybricks("import os, pybricks.tools\n"))
        assertTrue(PybricksPip.importsPybricks("    from pybricks import version\n"))
        assertFalse(PybricksPip.importsPybricks("from pybricks_extra import x\n"))
        assertFalse(PybricksPip.importsPybricks("# from pybricks.hubs import PrimeHub\nprint('pybricks')\n"))
        assertFalse(PybricksPip.importsPybricks("import pybricksdev\n"))
    }
}
