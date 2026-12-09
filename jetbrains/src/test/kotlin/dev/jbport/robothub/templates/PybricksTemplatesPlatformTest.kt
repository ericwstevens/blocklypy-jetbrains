package dev.jbport.robothub.templates

import com.intellij.codeInsight.template.impl.TemplateManagerImpl
import com.intellij.codeInsight.template.impl.TemplateSettings
import com.intellij.ide.actions.CreateFileFromTemplateAction
import com.intellij.ide.fileTemplates.FileTemplateManager
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import javax.xml.parsers.DocumentBuilderFactory

class PybricksTemplatesPlatformTest : BasePlatformTestCase() {
    fun testInternalTemplatesAreRegistered() {
        val manager = FileTemplateManager.getInstance(project)
        for (hub in PybricksHub.entries) {
            val t = manager.getInternalTemplate(hub.templateName)
            assertNotNull(hub.templateName, t)
            assertEquals("py", t.extension)
            assertTrue(t.text.contains("hub = ${hub.hubType}()"))
        }
    }

    fun testCreateSpikePrimeFile() {
        val template = FileTemplateManager.getInstance(project).getInternalTemplate(PybricksHub.PRIME.templateName)
        val dir = myFixture.psiManager.findDirectory(myFixture.tempDirFixture.findOrCreateDir("robots"))!!
        val file = CreateFileFromTemplateAction.createFileFromTemplate("robot", template, dir, null, false)!!
        assertEquals("robot.py", file.name)
        val text = file.text
        assertTrue(text, text.startsWith("\"\"\"\nrobot.py\n\nAuthor: "))
        assertTrue(text, Regex("""\nDate: \d{4}-\d{2}-\d{2}\n""").containsMatchIn(text))
        assertTrue(text, text.contains("\nProject: ${project.name}\nHub: SPIKE Prime Hub\n\"\"\"\nfrom pybricks.hubs import PrimeHub\n"))
        assertTrue(text, text.contains("\n\nhub = PrimeHub()  # SPIKE Prime Hub\n\nprint(\"Hello from\", hub.system.name())"))
        assertFalse(text, text.contains("\${"))
    }

    fun testNewGroupHasOneActionPerHub() {
        val group = ActionManager.getInstance().getAction("dev.jbport.robothub.NewPybricksFile") as DefaultActionGroup
        val hubs = group.getChildActionsOrStubs().map { (it as NewPybricksFileAction).hub }
        assertEquals(PybricksHub.entries.toList(), hubs)
        assertEquals("SPIKE Prime", group.getChildActionsOrStubs()[0].templatePresentation.text)
    }

    fun testLiveTemplateResourceParses() {
        val stream = javaClass.getResourceAsStream("/liveTemplates/Pybricks.xml")
        assertNotNull("liveTemplates/Pybricks.xml missing", stream)
        val doc = stream!!.use { DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it) }
        assertEquals("Pybricks", doc.documentElement.getAttribute("group"))
        val names = (0 until doc.getElementsByTagName("template").length).map {
            (doc.getElementsByTagName("template").item(it) as org.w3c.dom.Element).getAttribute("name")
        }
        assertTrue(names.toString(), "initpybricks" in names)
    }

    fun testLiveTemplateIsLoadedAndExpandsInPython() {
        assertNotNull(TemplateSettings.getInstance().getTemplate("initpybricks", "Pybricks"))
        TemplateManagerImpl.setTemplateTesting(testRootDisposable)
        myFixture.configureByText("main.py", "initpybricks<caret>")
        myFixture.performEditorAction(IdeActions.ACTION_EXPAND_LIVE_TEMPLATE_BY_TAB)
        val text = myFixture.editor.document.text
        assertTrue(text, text.contains("from pybricks.pupdevices import Motor"))
        assertTrue(text, text.contains("from pybricks.hubs import PrimeHub"))
    }
}
