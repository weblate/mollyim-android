package org.signal.fastlint.rules

import com.intellij.psi.PsiImportStatementBase
import com.intellij.psi.PsiReferenceExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtSimpleNameExpression
import org.signal.fastlint.JavaFileContext
import org.signal.fastlint.JavaReferenceRule
import org.signal.fastlint.KotlinFileContext
import org.signal.fastlint.KtNameRule
import org.signal.fastlint.Reporter

/**
 * Flags direct reads of BuildConfig.TRAILBLAZER_BETA outside CollieFlags.kt and ProjectLogUi.kt.
 * Feature gating belongs in CollieFlags so TrailBlazer Beta features stay centrally cataloged.
 */
object CollieAdhocEditionRule : KtNameRule, JavaReferenceRule {

  private const val CHECK_ID = "CollieAdhocEditionCheck"
  private const val MESSAGE = "Read CollieFlags.<prop> instead of BuildConfig.TRAILBLAZER_BETA directly"

  private val ALLOWED_SUFFIXES = listOf(
    "/flags/CollieFlags.kt",
    "/main/setup/ProjectLogUi.kt"
  )

  private fun isAllowed(path: String): Boolean {
    return ALLOWED_SUFFIXES.any { path.endsWith(it) }
  }

  private fun isBuildConfigQualifier(qualifier: String?): Boolean {
    return qualifier == "BuildConfig" || (qualifier != null && qualifier.endsWith(".BuildConfig"))
  }

  private fun isInsideImport(element: com.intellij.psi.PsiElement): Boolean {
    var current = element.parent
    while (current != null) {
      if (current is KtImportDirective || current is PsiImportStatementBase) {
        return true
      }
      current = current.parent
    }
    return false
  }

  override fun onName(name: KtSimpleNameExpression, context: KotlinFileContext, reporter: Reporter) {
    if (name.getReferencedName() != "TRAILBLAZER_BETA" || isAllowed(context.file.invariantSeparatorsPath) || isInsideImport(name)) {
      return
    }
    val parent = name.parent
    val isQualifiedBuildConfig = parent is KtDotQualifiedExpression &&
      parent.selectorExpression == name &&
      isBuildConfigQualifier(parent.receiverExpression.text)
    val isImportedBuildConfig = parent !is KtDotQualifiedExpression &&
      context.imports["TRAILBLAZER_BETA"]?.endsWith(".BuildConfig.TRAILBLAZER_BETA") == true
    if (isQualifiedBuildConfig || isImportedBuildConfig) {
      reporter.report(CHECK_ID, name, context.lineOf(name.textOffset), MESSAGE)
    }
  }

  override fun onReference(reference: PsiReferenceExpression, context: JavaFileContext, reporter: Reporter) {
    if (reference.referenceName != "TRAILBLAZER_BETA" || isAllowed(context.file.invariantSeparatorsPath) || isInsideImport(reference)) {
      return
    }
    val qualifier = reference.qualifierExpression?.text
    val isQualifiedBuildConfig = isBuildConfigQualifier(qualifier)
    val isStaticImport = qualifier == null &&
      context.imports["TRAILBLAZER_BETA"]?.endsWith(".BuildConfig.TRAILBLAZER_BETA") == true
    if (isQualifiedBuildConfig || isStaticImport) {
      reporter.report(CHECK_ID, reference, context.lineOf(reference.textOffset), MESSAGE)
    }
  }
}
