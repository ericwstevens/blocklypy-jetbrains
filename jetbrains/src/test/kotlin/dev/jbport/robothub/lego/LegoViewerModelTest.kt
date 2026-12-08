package dev.jbport.robothub.lego

import dev.jbport.robothub.bridge.ConvertResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LegoViewerModelTest {
    private val spike = ConvertResult("hello.llsp3", "print()", "pseudo", "<svg/>", "<svg>g</svg>", listOf("preview", "pseudo", "pycode", "graph"))
    private val ev3 = ConvertResult("hello.ev3", "print()", "pseudo", null, "<svg>g</svg>", listOf("pseudo", "pycode", "graph"))

    @Test
    fun firstConversionShowsFirstView() {
        val m = LegoViewerModel()
        assertEquals(LegoViewerModel.ShowView("loading", null), m.current())
        assertEquals(LegoViewerModel.ShowView("preview", "<svg/>"), m.converted(spike))
        assertEquals(LegoViewerModel.ShowView("pseudo", "pseudo"), LegoViewerModel().converted(ev3))
    }

    @Test
    fun restoredViewWinsWhenAvailable() {
        assertEquals("pycode", LegoViewerModel("pycode").converted(spike).view)
        assertEquals("pseudo", LegoViewerModel("preview").converted(ev3).view)
    }

    @Test
    fun reloadKeepsCurrentView() {
        val m = LegoViewerModel()
        m.converted(spike)
        m.select("graph")
        assertEquals("graph", m.converted(spike).view)
        m.select("preview")
        assertEquals("pseudo", m.converted(ev3).view) // preview gone → first available
    }

    @Test
    fun rotationSkipsMissingViewsBothWays() {
        val m = LegoViewerModel()
        m.converted(ev3)
        assertEquals("pycode", m.rotate(true)?.view)
        assertEquals("graph", m.rotate(true)?.view)
        assertEquals("pseudo", m.rotate(true)?.view) // wraps, skipping preview
        assertEquals("graph", m.rotate(false)?.view) // backwards also skips preview
        assertNull(m.select("preview"))
    }

    @Test
    fun errorReplacesContentAndRecovers() {
        val m = LegoViewerModel()
        m.converted(spike)
        m.select("pycode")
        val err = m.failed("hello.llsp3", "bad zip")
        assertEquals("preview", err.view)
        assertTrue(err.content!!.contains("bad zip"))
        assertNull(m.result)
        assertNull(m.rotate(true))
        assertEquals("pycode", m.converted(spike).view) // remembers the user's choice
    }

    @Test
    fun showViewJsonOmitsMissingContent() {
        assertEquals("""{"command":"showView","view":"loading"}""", LegoViewerModel.ShowView("loading", null).toJson().toString())
        assertEquals("""{"command":"showView","view":"pycode","content":"x"}""", LegoViewerModel.ShowView("pycode", "x").toJson().toString())
    }

    @Test
    fun nextViewWraps() {
        assertEquals("preview", LegoViews.next(null))
        assertEquals("preview", LegoViews.next("graph"))
        assertEquals("graph", LegoViews.next("preview", -1))
    }
}
