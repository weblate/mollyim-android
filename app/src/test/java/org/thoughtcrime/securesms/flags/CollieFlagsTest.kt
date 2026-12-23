/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.flags

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isTrue
import org.junit.Test
import org.thoughtcrime.securesms.BuildConfig

class CollieFlagsTest {
  @Test
  fun `settings and project log are available in both editions`() {
    assertThat(CollieFlags.appUpdatesInCollieSettings).isTrue()
    assertThat(CollieFlags.setupChecklist).isTrue()
    assertThat(CollieFlags.projectLog).isTrue()
    assertThat(CollieFlags.hardeningSettings).isTrue()
  }

  @Test
  fun `group admission and attachment removal remain Beta-only`() {
    assertThat(CollieFlags.groupAdmission).isEqualTo(BuildConfig.TRAILBLAZER_BETA)
    assertThat(CollieFlags.attachmentRemoval).isEqualTo(BuildConfig.TRAILBLAZER_BETA)
  }

  @Test
  fun `user theming is enabled in both editions`() {
    assertThat(CollieFlags.userTheming).isTrue()
  }

  @Test
  fun `search filter chips are enabled in both editions`() {
    assertThat(CollieFlags.searchFilterChips).isTrue()
  }

  @Test
  fun `voice-note recording pause is enabled in both editions`() {
    assertThat(CollieFlags.voiceNoteRecordingPause).isTrue()
  }

  @Test
  fun `expanded message reactions are enabled in both editions`() {
    assertThat(CollieFlags.expandedMessageReactions).isTrue()
  }

  @Test
  fun `all unpromoted Collie features are gated by TRAILBLAZER_BETA`() {
    val betaFlags = listOf(
      CollieFlags.groupAdmission,
      CollieFlags.attachmentRemoval,
      CollieFlags.barkupRemoteBackup,
      CollieFlags.inlineTranslation,
      CollieFlags.systemChatColor,
      CollieFlags.bluetoothVoiceNoteInput,
      CollieFlags.callSafety,
      CollieFlags.smartChatTabs,
      CollieFlags.criteriaRuleBuilder,
      CollieFlags.textFilters,
      CollieFlags.generateUsernameNickname,
      CollieFlags.stillStickerPackImport,
      CollieFlags.eventRetention,
      CollieFlags.usbLock,
      CollieFlags.deletedMessageCleanup,
      CollieFlags.backupMediaSelection,
      CollieFlags.backupFolderChange,
      CollieFlags.voiceNoteAudioFocus,
      CollieFlags.externalChatGallery,
      CollieFlags.shareSelectedStorageMedia,
      CollieFlags.conversationHistoryScrubber,
      CollieFlags.externalAvatarPicker,
      CollieFlags.groupHubs,
      CollieFlags.configurableReplySwipe,
      CollieFlags.customMessageRetention,
      CollieFlags.customAppearanceColor,
      CollieFlags.disableSwipeToArchive,
      CollieFlags.howlEncryptedDebugLogs,
      CollieFlags.remoteRecovery
    )

    betaFlags.forEach { flag ->
      assertThat(flag).isEqualTo(BuildConfig.TRAILBLAZER_BETA)
    }
  }
}
