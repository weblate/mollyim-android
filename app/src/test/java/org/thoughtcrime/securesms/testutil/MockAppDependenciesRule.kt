/*
 * Copyright 2024 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.testutil

import androidx.test.core.app.ApplicationProvider
import im.molly.app.base.ApplicationInstance
import io.mockk.clearMocks
import io.mockk.isMockKMock
import org.junit.rules.ExternalResource
import org.signal.core.util.PartAuthorityUris
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.dependencies.MockApplicationDependencyProvider
import kotlin.reflect.KVisibility
import kotlin.reflect.full.memberProperties

/**
 * Facilitates mocking and clearing components of [AppDependencies]. Clearing is particularly important as the
 * mocks will be reused since [AppDependencies] is scoped to the entire test suite and stays initialized with prior
 * test runs leading to unpredictable results based on how tests are run.
 */
class MockAppDependenciesRule : ExternalResource() {

  companion object {
    private val skipList = setOf(
      "application",
      "databaseObserver",
      "groupsV2Authorization",
      "isInitialized",
      "networkProxyState",
      "okHttpClient",
      "signalOkHttpClient",
      "webSocketObserver"
    )

    private val properties by lazy {
      AppDependencies::class
        .memberProperties
        .filter { it.visibility == KVisibility.PUBLIC }
        .filterNot { skipList.contains(it.name) }
    }
  }

  override fun before() {
    ApplicationInstance.setForTests(ApplicationProvider.getApplicationContext())
    PartAuthorityUris.init(BuildConfig.APPLICATION_ID)

    if (!AppDependencies.isInitialized) {
      AppDependencies.init(MockApplicationDependencyProvider())
      // Materialize lazy properties once while ApplicationInstance is set and outside MockK verify/every blocks.
      properties.forEach { it.get(AppDependencies) }
    }
  }

  override fun after() {
    val mocksToClear = properties.mapNotNull { property ->
      val dependency = property.get(AppDependencies)
      // Other rules can replace a dependency with a real instance, such as a recipient cache.
      if (dependency != null && isMockKMock(dependency)) dependency else null
    }
    if (mocksToClear.isNotEmpty()) {
      clearMocks(mocksToClear.first(), *mocksToClear.drop(1).toTypedArray())
    }
    ApplicationInstance.clearForTests()
  }
}
