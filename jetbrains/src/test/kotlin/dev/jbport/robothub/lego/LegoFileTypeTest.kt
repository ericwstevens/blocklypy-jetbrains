package dev.jbport.robothub.lego

import com.intellij.openapi.fileEditor.ex.FileEditorProviderManager
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.testFramework.LightVirtualFile
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class LegoFileTypeTest : BasePlatformTestCase() {
    override fun getTestDataPath() = "src/test/testData"

    fun testExtensionsMapToLegoFileType() {
        for (ext in LegoProjectFileType.EXTENSIONS) {
            assertSame(ext, LegoProjectFileType, FileTypeManager.getInstance().getFileTypeByFileName("robot.$ext"))
        }
        assertTrue(LegoProjectFileType.isBinary)
    }

    fun testFixturesOpenInLegoViewer() {
        for (name in listOf("hello.llsp3", "hello.ev3")) {
            val file = myFixture.copyFileToProject(name)
            assertSame(LegoProjectFileType, file.fileType)
            val providers = FileEditorProviderManager.getInstance().getProviderList(project, file)
            assertTrue("providers for $name: $providers", providers.any { it is LegoViewerEditorProvider })
        }
        assertFalse(LegoProjectFileType.isLegoFile(LightVirtualFile("main.py")))
    }
}
