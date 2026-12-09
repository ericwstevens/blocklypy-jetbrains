package dev.jbport.robothub.debug

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path

class HubSourcesTest {
    @Test
    fun breakpointLinesNeedCode() {
        assertTrue(HubSources.mayHaveCode("    motor.run(500)"))
        assertTrue(HubSources.mayHaveCode("x = 1  # comment"))
        assertFalse(HubSources.mayHaveCode("   "))
        assertFalse(HubSources.mayHaveCode("  # just a comment"))
    }

    @Test
    fun modulesUnderTheProgramFolderAreHubSources() {
        val folders = listOf(Path.of("/proj/robot"))
        assertTrue(HubSources.isUnderAny(Path.of("/proj/robot/helper.py"), folders))
        assertTrue(HubSources.isUnderAny(Path.of("/proj/robot/pkg/util.py"), folders))
        assertFalse(HubSources.isUnderAny(Path.of("/proj/tools/build.py"), folders))
        assertFalse(HubSources.isUnderAny(Path.of("/proj/robotics.py"), folders))
    }
}
