package dev.jbport.robothub.help

import org.junit.Assert.assertEquals
import org.junit.Test

class PybricksHelpUrlsTest {
    private val base = "https://docs.pybricks.com/en/latest"

    @Test
    fun pybricksClassGetsModuleClassAndHome() {
        assertEquals(listOf("$base/hubs/primehub.html", "$base/primehub.html", base), PybricksHelpUrls.candidates("pybricks.hubs.PrimeHub"))
        assertEquals(listOf("$base/pupdevices/motor.html", "$base/motor.html", base), PybricksHelpUrls.candidates("pybricks.pupdevices.Motor"))
    }

    @Test
    fun commonMapsToPupdevices() {
        assertEquals("$base/pupdevices/system.html", PybricksHelpUrls.candidates("pybricks._common.System").first())
    }

    @Test
    fun otherNamesGetDocsHome() {
        assertEquals(listOf(base), PybricksHelpUrls.candidates(null))
        assertEquals(listOf(base), PybricksHelpUrls.candidates("builtins.int"))
        assertEquals(listOf(base), PybricksHelpUrls.candidates("pybricks.robotics.drivebase.DriveBase"))
        assertEquals(listOf(base), PybricksHelpUrls.candidates("numpy.linalg.Foo"))
    }
}
