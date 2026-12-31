/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package dev.davidv.translator.privacy

import androidx.test.platform.app.InstrumentationRegistry
import dev.davidv.translator.models.HardenedModels
import org.junit.Test
import java.io.File

/** Compiled into Collieglot's instrumentation APK only. Keep the provider's normal model validation. */
class ChatFixture {
  @Test fun install() {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val app = instrumentation.targetContext
    val models = HardenedModels(app)
    val root = File(app.noBackupFilesDir.canonicalFile, "model-imports").apply { mkdirs() }
    for ((pack, pair) in mapOf("mozilla-base-memory-es-en" to "esen", "catalog-en-es" to "enes")) {
      val assets = mapOf(
        "model" to "model.$pair.intgemm.alphas.bin",
        "shortlist" to "lex.50.50.$pair.s2t.bin",
        "vocabulary" to "vocab.$pair.spm"
      )
      val files = assets.mapValues { (role, _) -> File(root, role) }
      try {
        for ((role, name) in assets) {
          instrumentation.context.assets.open(name).use { input ->
            files.getValue(role).outputStream().use { input.copyTo(it) }
          }
        }
        val checked = models.copyLegacy(pack, files) { false }
        models.activate(checked, "slimt-intgemm-alpha-v1", { action -> action() }, { false })
        check(models.installedPacks().any { it.id == pack })
      } finally {
        files.values.forEach { it.delete() }
      }
    }
  }
}
