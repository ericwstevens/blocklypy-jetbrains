package dev.jbport.robothub.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Path

class BridgeLocatorTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun script(name: String): File = tmp.newFolder(name).resolve("bridge.js").apply { writeText("") }

    private fun fakeNode(dir: String): File =
        tmp.newFolder(dir).resolve("node").apply { writeText("#!/bin/sh\n"); setExecutable(true) }

    private val missing get() = File(tmp.root, "does-not-exist/bridge.js").path

    // --- bridge.js lookup order ------------------------------------------------------------------

    @Test
    fun settingsOverrideWinsAndIsTheOnlyOneTriedWhenSet() {
        val override = script("override")
        val prop = script("prop")
        assertEquals(override, BridgeLocator.findBridgeScript(override.path, prop.path, prop.path) { prop })
        assertNull(BridgeLocator.findBridgeScript(missing, prop.path, prop.path) { prop })
    }

    @Test
    fun propertyThenEnvThenPackaged() {
        val prop = script("prop")
        val env = script("env")
        val packaged = script("packaged")
        assertEquals(prop, BridgeLocator.findBridgeScript("", prop.path, env.path) { packaged })
        assertEquals(env, BridgeLocator.findBridgeScript("  ", null, env.path) { packaged })
        assertEquals(env, BridgeLocator.findBridgeScript(null, missing, env.path) { packaged })
        assertEquals(packaged, BridgeLocator.findBridgeScript(null, null, null) { packaged })
        assertEquals(packaged, BridgeLocator.findBridgeScript(null, "", missing) { packaged })
        assertNull(BridgeLocator.findBridgeScript(null, null, null) { File(missing) })
        assertNull(BridgeLocator.findBridgeScript(null, null, null) { null })
    }

    @Test
    fun pluginDirectoryIsTheParentOfLib() {
        val root = Path.of("/ide/plugins/robothub-jetbrains")
        assertEquals(root, BridgeLocator.pluginDirectory(root.resolve("lib/robothub-jetbrains-0.0.1.jar")))
        assertEquals(root, BridgeLocator.pluginDirectory(root.resolve("lib/modules/part.jar")))
        assertNull(BridgeLocator.pluginDirectory(Path.of("/repo/jetbrains/build/classes/kotlin/main")))
        assertNull(BridgeLocator.pluginDirectory(null))
    }

    @Test
    fun packagedBridgePathMatchesGradleLayout() {
        assertEquals("bridge/dist/bridge.js", BridgeLocator.PACKAGED_BRIDGE)
    }

    // --- Node resolution ----------------------------------------------------------------------------

    @Test
    fun autoDetectSkipsOldNodeAndPicksFirstSupported() {
        val old = fakeNode("old")
        val good = fakeNode("good")
        val newer = fakeNode("newer")
        val versions = mapOf(old to "v18.19.0", good to "v22.11.0", newer to "v24.1.0")
        val probed = mutableListOf<File>()
        val r = BridgeLocator.resolveNode(
            null,
            sequenceOf(File(tmp.root, "nope/node"), old, old, good, newer),
        ) { probed += it; NodeVersion.parse(versions[it]) }
        assertEquals(NodeResolution.Found(good, NodeVersion(22, 11, 0)), r)
        assertEquals("duplicates are probed once, later candidates not at all", listOf(old, good), probed)
    }

    @Test
    fun autoDetectReportsFirstUnsupportedOrMissing() {
        val old = fakeNode("old")
        val broken = fakeNode("broken")
        assertEquals(
            NodeResolution.Unsupported(old, NodeVersion(20, 5, 1)),
            BridgeLocator.resolveNode("", sequenceOf(old, broken)) { if (it == old) NodeVersion(20, 5, 1) else null },
        )
        assertEquals(
            NodeResolution.Unsupported(broken, null),
            BridgeLocator.resolveNode(null, sequenceOf(broken)) { null },
        )
        assertEquals(
            NodeResolution.Missing(null),
            BridgeLocator.resolveNode(null, sequenceOf(File(tmp.root, "nope/node"))) { error("not probed") },
        )
    }

    @Test
    fun overrideIsTheOnlyNodeTried() {
        val custom = fakeNode("custom")
        val good = fakeNode("good")
        assertEquals(
            NodeResolution.Found(custom, NodeVersion(23, 0, 0)),
            BridgeLocator.resolveNode(" ${custom.path} ", sequenceOf(good)) { NodeVersion(23, 0, 0) },
        )
        assertEquals(
            NodeResolution.Unsupported(custom, NodeVersion(16, 20, 2)),
            BridgeLocator.resolveNode(custom.path, sequenceOf(good)) { if (it == custom) NodeVersion(16, 20, 2) else NodeVersion(22, 0, 0) },
        )
        val absent = File(tmp.root, "absent/node").path
        assertEquals(NodeResolution.Missing(absent), BridgeLocator.resolveNode(absent, sequenceOf(good)) { NodeVersion(22, 0, 0) })
    }

    @Test
    fun probeRunsVersionOncePerExecutable() {
        val node = fakeNode("probe")
        var runs = 0
        val probe = NodeVersionProbe { runs++; "v22.3.0\n" }
        assertEquals(NodeVersion(22, 3, 0), probe.version(node))
        assertEquals(NodeVersion(22, 3, 0), probe.version(node))
        assertEquals(1, runs)
        val failing = NodeVersionProbe { runs++; null }
        assertNull(failing.version(node))
        assertNull(failing.version(node))
        assertEquals(2, runs)
    }

    @Test
    fun describeMentionsPathAndVersion() {
        val node = File("/usr/local/bin/node")
        assertTrue(NodeResolution.Unsupported(node, NodeVersion(18, 0, 0)).describe().contains("v18.0.0 at /usr/local/bin/node"))
        assertTrue(NodeResolution.Missing("/x/node").describe().contains("/x/node"))
    }
}
