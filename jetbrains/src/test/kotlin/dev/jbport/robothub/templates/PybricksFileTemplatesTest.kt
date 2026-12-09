package dev.jbport.robothub.templates

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The `.ft` files must follow upstream `template-creation.ts` / `const.ts`, read at test time to catch drift. */
class PybricksFileTemplatesTest {
    private val root = File(System.getProperty("jbport.repo.root") ?: "..")

    private fun upstreamBaseTemplate(): String {
        val ts = File(root, "src/pybricks/autodetect/template-creation.ts").readText()
        val m = Regex("""const PYBRICKS_BASE_TEMPLATE = `([\s\S]*?)`;""").find(ts)
        assertNotNull("PYBRICKS_BASE_TEMPLATE not found in template-creation.ts", m)
        return m!!.groupValues[1].replace("\r\n", "\n")
    }

    private fun template(hub: PybricksHub): String {
        val res = javaClass.getResource("/fileTemplates/internal/${hub.templateName}.py.ft")
        assertNotNull("missing template for ${hub.hubType}", res)
        return res!!.readText().replace("\r\n", "\n")
    }

    @Test
    fun hubsMatchUpstreamDescriptors() {
        val ts = File(root, "src/pybricks/autodetect/const.ts").readText()
        val upstream = Regex("""hubType:\s*'(\w+)',\s*label:\s*'([^']+)'""").findAll(ts).associate { it.groupValues[1] to it.groupValues[2] }
        assertEquals(upstream, PybricksHub.entries.associate { it.hubType to it.label })
    }

    @Test
    fun importBlockEqualsUpstreamBaseTemplate() {
        val base = upstreamBaseTemplate()
        assertTrue(base.contains("\${HUB_TYPE_PLACEHOLDER}"))
        for (hub in PybricksHub.entries) {
            val expectedImports = base.replace("\${HUB_TYPE_PLACEHOLDER}", hub.hubType)
            val text = template(hub)
            assertTrue("${hub.hubType}: import block differs from upstream\n$text", text.contains(expectedImports + "hub = ${hub.hubType}()  # ${hub.label}\n"))
        }
    }

    @Test
    fun headerFollowsUpstreamFileHeader() {
        for (hub in PybricksHub.entries) {
            val header = "\"\"\"\n\${NAME}.py\n\nAuthor: \${USER}\nDate: \${YEAR}-\${MONTH}-\${DAY}\nProject: \${PROJECT_NAME}\nHub: ${hub.label}\n\"\"\"\n"
            val text = template(hub)
            assertTrue("${hub.hubType} header:\n$text", text.startsWith(header + "from pybricks.hubs import ${hub.hubType}\n"))
            assertTrue("${hub.hubType}: motor-safe body", text.trimEnd().endsWith("print(\"Hello from\", hub.system.name())"))
            assertTrue("${hub.hubType}: description", javaClass.getResource("/fileTemplates/internal/${hub.templateName}.py.html") != null)
        }
    }
}
