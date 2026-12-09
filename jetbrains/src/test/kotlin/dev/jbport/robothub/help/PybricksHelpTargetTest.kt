package dev.jbport.robothub.help

import com.intellij.testFramework.fixtures.BasePlatformTestCase

class PybricksHelpTargetTest : BasePlatformTestCase() {
    override fun setUp() {
        super.setUp()
        myFixture.addFileToProject("pybricks/__init__.py", "")
        myFixture.addFileToProject("pybricks/hubs.py", "class PrimeHub:\n    def __init__(self):\n        pass\n")
    }

    private fun nameAtCaret(text: String): String? {
        val file = myFixture.configureByText("main.py", text)
        return PybricksHelpTarget.qualifiedClassName(file, myFixture.caretOffset)
    }

    fun testClassReference() {
        assertEquals("pybricks.hubs.PrimeHub", nameAtCaret("from pybricks.hubs import PrimeHub\nhub = Prime<caret>Hub()\n"))
    }

    fun testInstanceVariable() {
        assertEquals("pybricks.hubs.PrimeHub", nameAtCaret("from pybricks.hubs import PrimeHub\nhub = PrimeHub()\nprint(h<caret>ub)\n"))
    }

    fun testNothingUnderCaret() {
        assertNull(nameAtCaret("x = 1\n<caret>\n"))
    }
}
