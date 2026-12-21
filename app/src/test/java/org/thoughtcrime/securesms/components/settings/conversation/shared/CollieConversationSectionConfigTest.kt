/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.conversation.shared

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CollieConversationSectionConfigTest {

  @Test
  fun `section is hidden on stable when starred messages are disabled`() {
    val config = CollieConversationSectionConfig.resolve(
      starredMessagesEnabled = false,
      canConfigureCollieOverrides = true,
      hasInlineTranslation = true,
      hasCallPermission = true,
      canOpenGroupHub = true,
      hasGroupHubAction = true,
      textOnlyModeFlag = false,
      textFiltersFlag = false,
      eventRetentionFlag = false,
      inlineTranslationFlag = false,
      callSafetyFlag = false,
      groupHubsFlag = false
    )

    assertFalse(config.isVisible)
    assertFalse(config.showStarredMessages)
    assertFalse(config.showTextOnlyMode)
    assertFalse(config.showTextFilters)
    assertFalse(config.showTimerNoticeRetention)
    assertFalse(config.showInlineTranslation)
    assertFalse(config.showCallPermission)
    assertFalse(config.showGroupHub)
  }

  @Test
  fun `section shows only starred messages on stable when labs toggle is enabled`() {
    val config = CollieConversationSectionConfig.resolve(
      starredMessagesEnabled = true,
      canConfigureCollieOverrides = true,
      hasInlineTranslation = true,
      hasCallPermission = true,
      canOpenGroupHub = true,
      hasGroupHubAction = true,
      textFiltersFlag = false,
      eventRetentionFlag = false,
      inlineTranslationFlag = false,
      callSafetyFlag = false,
      groupHubsFlag = false
    )

    assertTrue(config.isVisible)
    assertTrue(config.showStarredMessages)
    assertFalse(config.showTextOnlyMode)
    assertFalse(config.showTextFilters)
    assertFalse(config.showTimerNoticeRetention)
    assertFalse(config.showInlineTranslation)
    assertFalse(config.showCallPermission)
    assertFalse(config.showGroupHub)
  }

  @Test
  fun `section shows all rows in beta for an eligible active group v2 chat`() {
    val config = CollieConversationSectionConfig.resolve(
      starredMessagesEnabled = true,
      canConfigureCollieOverrides = true,
      isDeprecatedOrUnregistered = false,
      hasInlineTranslation = true,
      hasCallPermission = true,
      canOpenGroupHub = true,
      hasGroupHubAction = true,
      textOnlyModeFlag = true,
      textFiltersFlag = true,
      eventRetentionFlag = true,
      inlineTranslationFlag = true,
      callSafetyFlag = true,
      groupHubsFlag = true
    )

    assertTrue(config.isVisible)
    assertTrue(config.showStarredMessages)
    assertTrue(config.showTextOnlyMode)
    assertTrue(config.showTextFilters)
    assertTrue(config.showTimerNoticeRetention)
    assertTrue(config.showInlineTranslation)
    assertTrue(config.showCallPermission)
    assertTrue(config.showGroupHub)
  }

  @Test
  fun `blocked or ended chat hides per-chat overrides while keeping starred messages`() {
    val configWithStarred = CollieConversationSectionConfig.resolve(
      starredMessagesEnabled = true,
      canConfigureCollieOverrides = false,
      hasInlineTranslation = true,
      hasCallPermission = true,
      canOpenGroupHub = false,
      hasGroupHubAction = true,
      textOnlyModeFlag = true,
      textFiltersFlag = true,
      eventRetentionFlag = true,
      inlineTranslationFlag = true,
      callSafetyFlag = true,
      groupHubsFlag = true
    )

    assertTrue(configWithStarred.isVisible)
    assertTrue(configWithStarred.showStarredMessages)
    assertFalse(configWithStarred.showTextOnlyMode)
    assertFalse(configWithStarred.showTextFilters)
    assertFalse(configWithStarred.showTimerNoticeRetention)
    assertFalse(configWithStarred.showInlineTranslation)
    assertFalse(configWithStarred.showCallPermission)
    assertFalse(configWithStarred.showGroupHub)

    val configWithoutStarred = configWithStarred.copy(showStarredMessages = false)
    assertFalse(configWithoutStarred.isVisible)
  }

  @Test
  fun `deprecated or unregistered chat hides inline translation while keeping other overrides`() {
    val config = CollieConversationSectionConfig.resolve(
      starredMessagesEnabled = false,
      canConfigureCollieOverrides = true,
      isDeprecatedOrUnregistered = true,
      hasInlineTranslation = true,
      hasCallPermission = true,
      canOpenGroupHub = false,
      hasGroupHubAction = false,
      textOnlyModeFlag = true,
      textFiltersFlag = true,
      eventRetentionFlag = true,
      inlineTranslationFlag = true,
      callSafetyFlag = true,
      groupHubsFlag = true
    )

    assertTrue(config.isVisible)
    assertTrue(config.showTextOnlyMode)
    assertTrue(config.showTextFilters)
    assertTrue(config.showTimerNoticeRetention)
    assertFalse(config.showInlineTranslation)
    assertTrue(config.showCallPermission)
    assertFalse(config.showGroupHub)
  }

  @Test
  fun `note to self shows starred, text filters, and timer notice retention when enabled`() {
    val config = CollieConversationSectionConfig.resolve(
      starredMessagesEnabled = true,
      canConfigureCollieOverrides = true,
      textOnlyModeFlag = true,
      textFiltersFlag = true,
      eventRetentionFlag = true,
      inlineTranslationFlag = true,
      callSafetyFlag = true,
      groupHubsFlag = true
    )

    assertTrue(config.isVisible)
    assertTrue(config.showStarredMessages)
    assertTrue(config.showTextOnlyMode)
    assertTrue(config.showTextFilters)
    assertTrue(config.showTimerNoticeRetention)
    assertFalse(config.showInlineTranslation)
    assertFalse(config.showCallPermission)
    assertFalse(config.showGroupHub)
  }
}
