package dev.jbport.robothub.help

import com.intellij.ide.BrowserUtil
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.fileEditor.impl.HTMLEditorProvider
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.ui.jcef.JBCefApp
import com.intellij.util.io.HttpRequests
import com.jetbrains.python.psi.PyClass
import com.jetbrains.python.psi.PyFile
import com.jetbrains.python.psi.PyFunction
import com.jetbrains.python.psi.PyReferenceExpression
import com.jetbrains.python.psi.PyTargetExpression
import com.jetbrains.python.psi.PyTypedElement
import com.jetbrains.python.psi.types.PyClassType
import com.jetbrains.python.psi.types.TypeEvalContext
import dev.jbport.robothub.pip.PybricksPackageService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Upstream `src/commands/open-help-portal.ts`: URL candidates for a class's qualified name. */
object PybricksHelpUrls {
    const val BASE = "https://docs.pybricks.com/en/latest"

    /**
     * `pybricks.<module>.<Class>` (`_common` → `pupdevices`) → `BASE/<module>/<class>.html`, `BASE/<class>.html`,
     * then [BASE]. Anything else → just [BASE].
     */
    fun candidates(qualifiedName: String?): List<String> {
        val parts = qualifiedName?.split('.') ?: return listOf(BASE)
        if (parts.size != 3 || parts[0] != "pybricks" || parts.any { it.isBlank() }) return listOf(BASE)
        val module = parts[1].lowercase().let { if (it == "_common") "pupdevices" else it }
        val cls = parts[2].lowercase()
        return listOf("$BASE/$module/$cls.html", "$BASE/$cls.html", BASE)
    }
}

/** Finds the Python class under the caret (PSI): a reference to a class, or the class of an expression's type. */
object PybricksHelpTarget {
    /** Call inside a read action, not in dumb mode. */
    fun qualifiedClassName(file: PsiFile, offset: Int): String? {
        if (file !is PyFile) return null
        val leaf = file.findElementAt(offset)?.takeUnless { it.textLength == 0 || it.text.isBlank() }
            ?: file.findElementAt(offset - 1)
            ?: return null
        val context = TypeEvalContext.codeAnalysis(file.project, file)
        var element: PsiElement? = leaf
        while (element != null && element !is PyFile) {
            classOf(element, context)?.qualifiedName?.let { return it }
            if (element is PyReferenceExpression || element is PyTargetExpression || element is PyClass) break
            element = element.parent
        }
        return null
    }

    private fun classOf(element: PsiElement, context: TypeEvalContext): PyClass? = when (element) {
        is PyClass -> element
        is PyReferenceExpression -> {
            when (val resolved = element.reference.resolve()) {
                is PyClass -> resolved
                is PyFunction -> typeClass(element, context) ?: resolved.containingClass
                else -> typeClass(element, context)
            }
        }
        is PyTargetExpression -> typeClass(element, context)
        else -> null
    }

    private fun typeClass(element: PyTypedElement, context: TypeEvalContext): PyClass? =
        (context.getType(element) as? PyClassType)?.pyClass
}

/** Resolves the best help URL in the background and opens it in an editor tab (JCEF) or the browser. */
@Service(Service.Level.PROJECT)
class PybricksHelpService(private val project: Project, private val cs: CoroutineScope) {
    /** Resolves the class at [offset] in a background smart-mode read action, then [open]s its page. */
    fun openForCaret(pointer: SmartPsiElementPointer<PyFile>, offset: Int) {
        cs.launch {
            val name = try {
                smartReadAction(project) { pointer.element?.let { PybricksHelpTarget.qualifiedClassName(it, offset) } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                thisLogger().info("Pybricks Help: could not resolve the class under the caret", e)
                null
            }
            open(name)
        }
    }

    fun open(qualifiedName: String?) {
        PybricksPackageService.getInstance(project).ensurePybricksOnce()
        cs.launch(Dispatchers.IO) {
            val candidates = PybricksHelpUrls.candidates(qualifiedName)
            val url = candidates.dropLast(1).firstOrNull { reachable(it) } ?: candidates.last()
            withContext(Dispatchers.EDT) {
                if (project.isDisposed) return@withContext
                if (JBCefApp.isSupported()) {
                    HTMLEditorProvider.openEditor(project, "Pybricks Help", url, null)
                } else {
                    BrowserUtil.browse(url)
                }
            }
        }
    }

    private fun reachable(url: String): Boolean = try {
        HttpRequests.head(url).connectTimeout(TIMEOUT_MS).readTimeout(TIMEOUT_MS).throwStatusCodeException(false).tryConnect() in 200..399
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        thisLogger().debug("HEAD $url failed: $e")
        false
    }

    companion object {
        private const val TIMEOUT_MS = 4_000
        fun getInstance(project: Project): PybricksHelpService = project.service()
    }
}

/**
 * *Pybricks Help* (Help menu, editor popup of Python files; no default shortcut: Shift+F1 is PyCharm's
 * External Documentation). Opens the docs page of the Pybricks class under the caret, else the docs home.
 */
class PybricksHelpAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        val isPython = e.getData(CommonDataKeys.PSI_FILE) is PyFile
        e.presentation.isEnabled = project != null
        e.presentation.isVisible = project != null && (isPython || e.place != ActionPlaces.EDITOR_POPUP)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val file = e.getData(CommonDataKeys.PSI_FILE) as? PyFile
        val offset = e.getData(CommonDataKeys.CARET)?.offset ?: e.getData(CommonDataKeys.EDITOR)?.caretModel?.offset
        val service = PybricksHelpService.getInstance(project)
        if (file == null || offset == null) {
            service.open(null)
            return
        }
        service.openForCaret(SmartPointerManager.createPointer(file), offset)
    }
}
