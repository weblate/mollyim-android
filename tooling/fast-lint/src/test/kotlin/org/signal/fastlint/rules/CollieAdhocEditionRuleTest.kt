package org.signal.fastlint.rules

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.signal.fastlint.ids
import org.signal.fastlint.lintJava
import org.signal.fastlint.lintKotlin

class CollieAdhocEditionRuleTest {

  @Test
  fun `kotlin BuildConfig TRAILBLAZER_BETA reference is flagged`() {
    val findings = lintKotlin(
      """
      import org.thoughtcrime.securesms.BuildConfig
      class Feature { fun enabled() = BuildConfig.TRAILBLAZER_BETA }
      """.trimIndent(),
      fileName = "Feature.kt"
    )
    assertEquals(listOf("CollieAdhocEditionCheck"), findings.ids())
  }

  @Test
  fun `kotlin imported BuildConfig TRAILBLAZER_BETA is flagged`() {
    val findings = lintKotlin(
      """
      import org.thoughtcrime.securesms.BuildConfig.TRAILBLAZER_BETA
      class Feature { fun enabled() = TRAILBLAZER_BETA }
      """.trimIndent(),
      fileName = "Feature.kt"
    )
    assertEquals(listOf("CollieAdhocEditionCheck"), findings.ids())
  }

  @Test
  fun `java BuildConfig TRAILBLAZER_BETA reference is flagged`() {
    val findings = lintJava(
      """
      import org.thoughtcrime.securesms.BuildConfig;
      class Feature { boolean enabled() { return BuildConfig.TRAILBLAZER_BETA; } }
      """.trimIndent(),
      fileName = "Feature.java"
    )
    assertEquals(listOf("CollieAdhocEditionCheck"), findings.ids())
  }

  @Test
  fun `CollieFlags is allowed to read TRAILBLAZER_BETA`() {
    val findings = lintKotlin(
      """
      import org.thoughtcrime.securesms.BuildConfig
      object CollieFlags { val example: Boolean get() = BuildConfig.TRAILBLAZER_BETA }
      """.trimIndent(),
      fileName = "flags/CollieFlags.kt"
    )
    assertTrue(findings.isEmpty())
  }

  @Test
  fun `unrelated enum entry named TRAILBLAZER_BETA is not flagged`() {
    val findings = lintKotlin(
      """
      enum class Profile { STABLE, TRAILBLAZER_BETA }
      fun f(p: Profile) = when (p) {
        Profile.STABLE -> 0
        Profile.TRAILBLAZER_BETA -> 1
      }
      """.trimIndent(),
      fileName = "CollieUpdateProfile.kt"
    )
    assertTrue(findings.isEmpty())
  }

  @Test
  fun `TRAILBLAZER_BETA inside a string literal is not flagged`() {
    val findings = lintKotlin("""class A { val s = "BuildConfig.TRAILBLAZER_BETA" }""")
    assertTrue(findings.isEmpty())
  }
}
