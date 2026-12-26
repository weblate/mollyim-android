/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.donate

import android.app.Application
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.thoughtcrime.securesms.megaphone.Megaphone
import org.thoughtcrime.securesms.megaphone.Megaphones
import org.thoughtcrime.securesms.testutil.MockAppDependenciesRule

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class DonateMegaphoneTest {
  @get:Rule val appDependencies = MockAppDependenciesRule()

  // One test, in order: what the person said is remembered for as long as the app runs.
  @Test
  fun `I donated drops a reminder already showing and one that arrives later, but no other reminder`() = runTest(UnconfinedTestDispatcher()) {
    val showing = MutableStateFlow(reminder(Megaphones.Event.DONATE_MOLLY))
    val dropped = mutableListOf<Megaphones.Event>()
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
      DonateMegaphone.remindersToDrop(showing).collect { dropped += it }
    }
    assertThat(dropped).isEmpty()

    DonateMegaphone.onDonated()
    assertThat(dropped).containsExactly(Megaphones.Event.DONATE_MOLLY)

    showing.value = Megaphone.NONE
    showing.value = reminder(Megaphones.Event.PINS_FOR_ALL)
    assertThat(dropped).containsExactly(Megaphones.Event.DONATE_MOLLY)

    showing.value = reminder(Megaphones.Event.DONATE_MOLLY)
    assertThat(dropped).containsExactly(Megaphones.Event.DONATE_MOLLY, Megaphones.Event.DONATE_MOLLY)
  }

  private fun reminder(event: Megaphones.Event) = Megaphone.Builder(event, Megaphone.Style.BASIC).build()
}
