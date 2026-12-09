package dev.jbport.robothub.repl

import dev.jbport.robothub.bridge.BridgeEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HubConsoleIoTest {
    @Test
    fun historyNavigation() {
        val h = InputHistory(3)
        assertNull(h.previous("draft"))
        listOf("a", "b", "b", "", "c", "d").forEach { h.add(it) }
        assertEquals(3, h.size) // repeat and blank skipped, oldest ("a") dropped
        assertNull(h.next())
        assertEquals("d", h.previous("typing"))
        assertEquals("c", h.previous("d"))
        assertEquals("b", h.previous("c"))
        assertNull(h.previous("b")) // oldest
        assertEquals("c", h.next())
        assertEquals("d", h.next())
        assertEquals("typing", h.next()) // back to the draft
        assertNull(h.next())
        h.add("e")
        assertEquals("e", h.previous(""))
    }

    @Test
    fun stdinStreamBuffersLines() {
        val sent = mutableListOf<String>()
        val s = LineBufferingOutputStream { sent += it }
        s.write("hel".toByteArray()); s.flush()
        assertTrue(sent.isEmpty())
        s.write("lo\nwor".toByteArray()); s.flush()
        assertEquals(listOf("hello\n"), sent)
        s.write("ld\nsecond\nthird".toByteArray())
        assertEquals(listOf("hello\n", "world\n", "second\n"), sent)
        // UTF-8 split across writes
        val bytes = "ü\n".toByteArray()
        s.write(bytes, 0, 1); s.write(bytes, 1, bytes.size - 1)
        assertEquals("thirdü\n", sent.last())
    }

    @Test
    fun stdinStreamPassesControlCharacters() {
        val sent = mutableListOf<String>()
        val s = LineBufferingOutputStream { sent += it }
        s.write(3)
        assertEquals(listOf("\u0003"), sent)
        s.write("ab\u0004".toByteArray())
        assertEquals(listOf("\u0003", "ab\u0004"), sent)
        s.close()
        s.write("x\n".toByteArray())
        assertEquals(2, sent.size)
    }

    @Test
    fun routerSeparatesReplAndProgramOutput() {
        val r = OutputRouter()
        val out = BridgeEvent.Stdout(null, "x")
        assertEquals(OutputRouter.Target.PROGRAM, r.route(out))
        assertNull(r.route(BridgeEvent.ProgramState(null, "running", null, null, "repl")))
        assertTrue(r.replActive)
        assertEquals(OutputRouter.Target.REPL, r.route(out))
        assertEquals(OutputRouter.Target.REPL, r.route(BridgeEvent.Stderr(null, "e")))
        r.route(BridgeEvent.ProgramState(null, "finished", null, null, "repl"))
        assertEquals(OutputRouter.Target.PROGRAM, r.route(out))
        // Missing mode = program; a program start ends REPL routing; so does a disconnect.
        assertEquals("program", BridgeEvent.parse("programState", kotlinx.serialization.json.buildJsonObject {
            put("state", kotlinx.serialization.json.JsonPrimitive("running"))
        }).let { (it as BridgeEvent.ProgramState).mode })
        val r2 = OutputRouter(replActive = true)
        r2.route(BridgeEvent.ProgramState(null, "running", "a.py", null))
        assertFalse(r2.replActive)
        val r3 = OutputRouter(replActive = true)
        r3.route(BridgeEvent.ConnectionState(null, "disconnected", null))
        assertEquals(OutputRouter.Target.PROGRAM, r3.route(out))
    }

    @Test
    fun echoFilterDropsHubEcho() {
        val f = EchoFilter()
        assertEquals(">>> ", f.filter(">>> "))
        f.expect("1+1")
        assertEquals("", f.filter("1+"))
        assertEquals("2\r\n>>> ", f.filter("1\r\n2\r\n>>> "))
        // Prompt before the echo passes; two queued lines.
        f.expect("for i in x:")
        f.expect("pass")
        assertEquals("...     ", f.filter("for i in x:\r\n...     pass\r\n"))
        // Output that is not the echo passes unchanged and clears the expectation.
        f.expect("abc")
        assertEquals("ab!\nabc\n", f.filter("ab!\nabc\n"))
        assertEquals("plain", f.filter("plain"))
    }
}
