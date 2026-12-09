package dev.jbport.robothub.debug

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path

class BreakpointRegistryTest {
    private val main = Path.of("/proj/main.py")
    private val helper = Path.of("/proj/helper.py")

    @Test
    fun linesAndSnapshotPerFile() {
        val r = BreakpointRegistry<String>()
        assertNull(r.add("a", main, 4))
        r.add("b", main, 2)
        r.add("c", helper, 7)
        r.add("d", main, 4) // two IDE breakpoints on one line → sent once
        assertEquals(listOf(2, 4), r.lines(main))
        assertEquals(mapOf(main to listOf(2, 4), helper to listOf(7)), r.snapshot())
        assertEquals(main, r.remove("b"))
        assertNull(r.remove("unknown"))
        assertEquals(listOf(4), r.lines(main))
    }

    @Test
    fun eligibleLinesDecideVerdicts() {
        val r = BreakpointRegistry<String>()
        r.add("ok", main, 4)
        r.add("bad", main, 3)
        r.add("other", helper, 1)
        val verdicts = r.setEligible(main, setOf(1, 2, 4, 5)).toMap()
        assertEquals(mapOf("ok" to true, "bad" to false), verdicts)
        // Added after compile: decided at once.
        assertEquals(true, r.add("late", main, 5))
        assertEquals(false, r.add("late2", main, 6))
        assertNull(r.add("late3", helper, 2))
    }

    @Test
    fun unverifiedBeforeCompileIsNotInvalid() {
        val r = BreakpointRegistry<String>()
        r.add("a", main, 4)
        r.add("b", main, 9)
        assertTrue(r.applyStates(main, listOf(BreakpointState(4, false))).isEmpty())
        assertEquals(listOf("a" to true), r.applyStates(main, listOf(BreakpointState(4, true))))
        r.setEligible(main, setOf(4))
        assertEquals(listOf("b" to false), r.applyStates(main, listOf(BreakpointState(9, false))))
    }

    @Test
    fun runToLineIsSentUntilCleared() {
        val r = BreakpointRegistry<String>()
        r.add("a", main, 4)
        assertEquals(setOf(helper), r.setRunTo(helper, 3))
        assertEquals(listOf(3), r.lines(helper))
        assertEquals(mapOf(main to listOf(4), helper to listOf(3)), r.snapshot())
        assertNull(r.find(helper, 3)) // not a user breakpoint
        assertEquals("a", r.find(main, 4))
        assertEquals(setOf(helper), r.setRunTo(null, 0))
        assertTrue(r.lines(helper).isEmpty())
    }
}
