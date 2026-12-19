/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.notifications

import androidx.annotation.WorkerThread
import org.thoughtcrime.securesms.notifications.DeviceSpecificNotificationConfig
import org.thoughtcrime.securesms.notifications.SlowNotificationHeuristics

object NotificationsSettingsRepository {
  @WorkerThread
  fun getTroubleshootReason(): TroubleshootReason? = when {
    SlowNotificationHeuristics.isDataSaverDelayingNotifications() -> TroubleshootReason.DATA_SAVER
    SlowNotificationHeuristics.isBatteryOptimizationsOn() && SlowNotificationHeuristics.isHavingDelayedNotifications() -> TroubleshootReason.BATTERY_OPTIMIZATION
    SlowNotificationHeuristics.getDeviceSpecificShowCondition() == DeviceSpecificNotificationConfig.ShowCondition.ALWAYS -> TroubleshootReason.DEVICE_SPECIFIC
    else -> null
  }

  enum class TroubleshootReason {
    DATA_SAVER,
    BATTERY_OPTIMIZATION,
    DEVICE_SPECIFIC
  }
}
