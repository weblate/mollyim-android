/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.donate

import android.app.Application
import assertk.assertThat
import assertk.assertions.isEqualTo
import io.mockk.verify
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.megaphone.Megaphone
import org.thoughtcrime.securesms.megaphone.Megaphones
import org.thoughtcrime.securesms.testutil.MockAppDependenciesRule

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class DonateMegaphoneTest {
  @get:Rule val appDependencies = MockAppDependenciesRule()

  @Test
  fun `finishing the donation reminder hides late copies and preserves a replacement`() {
    val donation = reminder(Megaphones.Event.DONATE_MOLLY)
    val replacement = reminder(Megaphones.Event.PINS_FOR_ALL)
    assertThat(DonateMegaphone.visibleReminder(donation)).isEqualTo(donation)

    DonateMegaphone.finishReminder()
    assertThat(DonateMegaphone.visibleReminder(donation)).isEqualTo(Megaphone.NONE)
    assertThat(DonateMegaphone.visibleReminder(replacement)).isEqualTo(replacement)
    assertThat(DonateMegaphone.visibleReminder(reminder(Megaphones.Event.DONATE_MOLLY))).isEqualTo(Megaphone.NONE)
    assertThat(DonateMegaphone.visibleReminder(Megaphone.NONE)).isEqualTo(Megaphone.NONE)

    DonateMegaphone.finishReminder()
    verify(exactly = 1) { AppDependencies.megaphoneRepository.markFinished(Megaphones.Event.DONATE_MOLLY) }
  }

  private fun reminder(event: Megaphones.Event) = Megaphone.Builder(event, Megaphone.Style.BASIC).build()
}
