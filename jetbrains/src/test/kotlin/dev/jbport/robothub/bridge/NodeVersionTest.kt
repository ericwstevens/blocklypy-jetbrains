package dev.jbport.robothub.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeVersionTest {
    @Test
    fun parsesNodeVersionOutput() {
        assertEquals(NodeVersion(22, 11, 0), NodeVersion.parse("v22.11.0\n"))
        assertEquals(NodeVersion(24, 0, 1), NodeVersion.parse("  v24.0.1\r\n"))
        assertEquals(NodeVersion(20, 5, 1), NodeVersion.parse("20.5.1"))
        assertEquals(NodeVersion(23, 1, 0), NodeVersion.parse("v23.1.0-nightly20241001abc"))
        assertEquals("a wrapper's banner line first", NodeVersion(22, 0, 0), NodeVersion.parse("Using node from nvm\nv22.0.0\n"))
    }

    @Test
    fun rejectsGarbage() {
        assertNull(NodeVersion.parse(null))
        assertNull(NodeVersion.parse(""))
        assertNull(NodeVersion.parse("node: command not found"))
        assertNull(NodeVersion.parse("v22"))
        assertNull(NodeVersion.parse("v99999999999.0.0"))
    }

    @Test
    fun supportedFrom22() {
        assertFalse(NodeVersion(21, 99, 99).isSupported)
        assertFalse(NodeVersion(18, 19, 0).isSupported)
        assertTrue(NodeVersion(22, 0, 0).isSupported)
        assertTrue(NodeVersion(25, 2, 1).isSupported)
        assertEquals(22, NodeVersion.MIN_MAJOR)
    }

    @Test
    fun ordersAndPrints() {
        assertTrue(NodeVersion(22, 10, 0) > NodeVersion(22, 9, 5))
        assertTrue(NodeVersion(22, 0, 0) < NodeVersion(23, 0, 0))
        assertEquals("v22.11.0", NodeVersion(22, 11, 0).toString())
    }
}
