package dev.jbport.robothub.bridge

import com.intellij.testFramework.fixtures.BasePlatformTestCase

/** The test sandbox gets the same `<plugin dir>/bridge/` copy as the plugin zip (build.gradle.kts, PrepareSandboxTask). */
class PackagedBridgePlatformTest : BasePlatformTestCase() {
    fun testPackagedBridgeIsFoundNextToLib() {
        val script = BridgeLocator.packagedBridgeScript()
        assertNotNull("bridge/dist/bridge.js not found in the test sandbox's plugin directory", script)
        val bridgeDir = script!!.parentFile.parentFile
        assertEquals("bridge", bridgeDir.name)
        assertTrue(bridgeDir.resolveSibling("lib").isDirectory)
        assertTrue(bridgeDir.resolve("dist/mpy-cross-v6.wasm").isFile)
        assertTrue(bridgeDir.resolve("prebuilds").isDirectory)
        assertTrue(bridgeDir.resolve("package.json").isFile)
    }

    fun testPackagedBridgeIsTheLastFallback() {
        assertEquals(BridgeLocator.packagedBridgeScript(), BridgeLocator.findBridgeScript(null, null, null))
    }
}
