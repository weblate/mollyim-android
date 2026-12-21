/*
 * Copyright 2023 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation

import android.content.Context
import android.text.SpannableString
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import androidx.annotation.IdRes
import androidx.core.view.MenuItemCompat
import androidx.core.view.MenuProvider
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.kotlin.subscribeBy
import org.signal.core.util.concurrent.LifecycleDisposable
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.messagerequests.MessageRequestState
import org.thoughtcrime.securesms.recipients.Recipient

/**
 * Delegate object for managing the conversation options menu
 */
internal object ConversationOptionsMenu {

  private val TAG = Log.tag(ConversationOptionsMenu::class.java)
  internal const val ENABLED_MENU_ICON_ALPHA = 255
  internal const val DISABLED_MENU_ICON_ALPHA = 97

  /**
   * MenuProvider implementation for the conversation options menu.
   */
  class Provider(
    private val context: Context,
    private val callback: Callback,
    private val lifecycleDisposable: LifecycleDisposable,
    var afterFirstRenderMode: Boolean = false
  ) : MenuProvider {

    private var createdPreRenderMenu = false
    private var displayedConsentToken: String? = null

    override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
      if (createdPreRenderMenu && !afterFirstRenderMode) {
        return
      }

      menu.clear()

      val (
        recipient,
        isPushAvailable,
        canShowAsBubble,
        isActiveGroup,
        isActiveV2Group,
        isInactiveGroup,
        hasActiveGroupCall,
        distributionType,
        threadId,
        messageRequestState,
        isInBubble,
        isCallingDisabled,
        showInlineTranslationToggle,
        isInlineTranslationActive
      ) = callback.getSnapshot()
      displayedConsentToken = messageRequestState.consentToken

      if (recipient == null) {
        Log.w(TAG, "Recipient is null, no menu")
        return
      }

      if (!messageRequestState.isAccepted) {
        menuInflater.inflate(R.menu.conversation_message_request, menu)

        if (messageRequestState.isBlocked) {
          hideMenuItem(menu, R.id.menu_block)
          hideMenuItem(menu, R.id.menu_accept)
        } else {
          hideMenuItem(menu, R.id.menu_unblock)
          if (messageRequestState.isGroupAdmissionChecking) {
            hideMenuItem(menu, R.id.menu_accept)
          }
        }

        if (messageRequestState.reportedAsSpam) {
          hideMenuItem(menu, R.id.menu_report_spam)
        }

        return
      }

      if (!afterFirstRenderMode) {
        createdPreRenderMenu = true
        if (recipient.isSelf) {
          return
        }

        menuInflater.inflate(R.menu.conversation_first_render, menu)

        if (recipient.isGroup) {
          hideMenuItem(menu, R.id.menu_call_secure)
          if (!isActiveV2Group) {
            hideMenuItem(menu, R.id.menu_video_secure)
          }
        } else if (!isPushAvailable) {
          hideMenuItem(menu, R.id.menu_call_secure)
          hideMenuItem(menu, R.id.menu_video_secure)
        }

        applyCallMenuState(menu, isCallingDisabled)

        return
      }

      if (isPushAvailable) {
        if (recipient.expiresInSeconds > 0) {
          if (!isInactiveGroup) {
            menuInflater.inflate(R.menu.conversation_expiring_on, menu)
          }
          callback.showExpiring(recipient)
        } else {
          if (!isInactiveGroup) {
            menuInflater.inflate(R.menu.conversation_expiring_off, menu)
          }
          callback.clearExpiring()
        }
      }

      if (!recipient.isGroup) {
        if (isPushAvailable) {
          menuInflater.inflate(R.menu.conversation_callable_secure, menu)
        }
      } else if (recipient.isGroup) {
        if (isActiveV2Group) {
          menuInflater.inflate(R.menu.conversation_callable_groupv2, menu)
          if (hasActiveGroupCall) {
            hideMenuItem(menu, R.id.menu_video_secure)
          }
        }
        menuInflater.inflate(R.menu.conversation_active_group_options, menu)
      }

      menuInflater.inflate(R.menu.conversation, menu)

      if (CollieFlags.inlineTranslation && showInlineTranslationToggle) {
        menuInflater.inflate(R.menu.collie_conversation_translation, menu)
        menu.findItem(R.id.menu_inline_translation)?.apply {
          setTitle(
            if (isInlineTranslationActive) {
              R.string.InlineTranslation__menu_options
            } else {
              R.string.InlineTranslation__menu_translate
            }
          )
          applyTitleSpan(MessageStyler.italicStyle())
        }
      }

      if (!recipient.isGroup && !isPushAvailable && !recipient.isReleaseNotes) {
        menuInflater.inflate(R.menu.conversation_insecure, menu)
      }

      if (recipient.isMuted) menuInflater.inflate(R.menu.conversation_muted, menu) else menuInflater.inflate(R.menu.conversation_unmuted, menu)

      if (!recipient.isGroup && recipient.contactUri == null && !recipient.isReleaseNotes && !recipient.isSelf && recipient.hasE164 && recipient.shouldShowE164) {
        menuInflater.inflate(R.menu.conversation_add_to_contacts, menu)
      }

      if (recipient.isSelf) {
        if (isPushAvailable) {
          hideMenuItem(menu, R.id.menu_call_secure)
          hideMenuItem(menu, R.id.menu_video_secure)
        }
        hideMenuItem(menu, R.id.menu_mute_notifications)
      }

      if (recipient.isGroup && isInactiveGroup) {
        hideMenuItem(menu, R.id.menu_mute_notifications)
        hideMenuItem(menu, R.id.menu_unmute_notifications)
      }

      if (recipient.isBlocked) {
        if (isPushAvailable) {
          hideMenuItem(menu, R.id.menu_call_secure)
          hideMenuItem(menu, R.id.menu_video_secure)
          hideMenuItem(menu, R.id.menu_expiring_messages)
          hideMenuItem(menu, R.id.menu_expiring_messages_off)
        }
        hideMenuItem(menu, R.id.menu_mute_notifications)
      }

      if (recipient.isReleaseNotes) {
        hideMenuItem(menu, R.id.menu_add_shortcut)
        menu.findItem(R.id.menu_mute_notifications)?.apply {
          setIcon(R.drawable.symbol_bell_24)
          setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        }
        menu.findItem(R.id.menu_unmute_notifications)?.apply {
          setIcon(R.drawable.symbol_bell_slash_24)
          setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        }
      }

      if (!SignalStore.labs.starredMessages || recipient.isReleaseNotes) {
        hideMenuItem(menu, R.id.menu_starred_messages)
      }

      if (!SignalStore.labs.individualChatPlaintextExport) {
        hideMenuItem(menu, R.id.menu_export)
      }

      if (isActiveV2Group) {
        hideMenuItem(menu, R.id.menu_mute_notifications)
        hideMenuItem(menu, R.id.menu_conversation_settings)
      } else if (recipient.isGroup) {
        hideMenuItem(menu, R.id.menu_conversation_settings)
      }

      hideMenuItem(menu, R.id.menu_create_bubble)
      lifecycleDisposable += canShowAsBubble.subscribeBy(onNext = { yes: Boolean ->
        val item = menu.findItem(R.id.menu_create_bubble)
        if (item != null) {
          item.isVisible = yes && !isInBubble
        }
      })

      menu.findItem(R.id.menu_format_text_submenu).subMenu?.clearHeader()
      menu.findItem(R.id.edittext_bold).applyTitleSpan(MessageStyler.boldStyle())
      menu.findItem(R.id.edittext_italic).applyTitleSpan(MessageStyler.italicStyle())
      menu.findItem(R.id.edittext_strikethrough).applyTitleSpan(MessageStyler.strikethroughStyle())
      menu.findItem(R.id.edittext_monospace).applyTitleSpan(MessageStyler.monoStyle())

      applyCallMenuState(menu, isCallingDisabled)

      callback.onOptionsMenuCreated(menu)
    }

    override fun onPrepareMenu(menu: Menu) {
      super.onPrepareMenu(menu)
      val formatText = menu.findItem(R.id.menu_format_text_submenu)
      if (formatText != null) {
        formatText.isVisible = callback.isTextHighlighted()
      }
    }

    override fun onMenuItemSelected(menuItem: MenuItem): Boolean {
      when (menuItem.itemId) {
        R.id.menu_call_secure -> callback.handleDial()
        R.id.menu_video_secure -> callback.handleVideo()
        R.id.menu_view_media -> callback.handleViewMedia()
        R.id.menu_starred_messages -> callback.onStarredMessages()
        R.id.menu_add_shortcut -> callback.handleAddShortcut()
        R.id.menu_search -> callback.handleSearch()
        R.id.menu_add_to_contacts -> callback.handleAddToContacts()
        R.id.menu_group_settings -> callback.handleManageGroup()
        R.id.menu_leave -> callback.handleLeavePushGroup()
        R.id.menu_invite -> callback.handleInviteLink()
        R.id.menu_mute_notifications -> callback.handleMuteNotifications()
        R.id.menu_unmute_notifications -> callback.handleUnmuteNotifications()
        R.id.menu_conversation_settings -> callback.handleConversationSettings()
        R.id.menu_expiring_messages_off, R.id.menu_expiring_messages -> callback.handleSelectMessageExpiration()
        R.id.menu_export -> callback.handleExportChat()
        R.id.menu_inline_translation -> callback.handleInlineTranslationToggle()
        R.id.menu_create_bubble -> callback.handleCreateBubble()
        androidx.appcompat.R.id.home -> callback.handleGoHome()
        R.id.menu_block -> callback.handleBlock()
        R.id.menu_unblock -> callback.handleUnblock()
        R.id.menu_report_spam -> callback.handleReportSpam()
        R.id.menu_accept -> callback.handleMessageRequestAccept(displayedConsentToken)
        R.id.menu_delete_chat -> callback.handleDeleteConversation()
        R.id.edittext_bold,
        R.id.edittext_italic,
        R.id.edittext_strikethrough,
        R.id.edittext_monospace,
        R.id.edittext_spoiler,
        R.id.edittext_clear_formatting -> callback.handleFormatText(menuItem.itemId)
        else -> return false
      }

      return true
    }

    private fun applyCallMenuState(menu: Menu, isCallingDisabled: Boolean) {
      applyCallMenuItemState(menu, R.id.menu_video_secure, isCallingDisabled)
      applyCallMenuItemState(menu, R.id.menu_call_secure, isCallingDisabled)
    }

    private fun applyCallMenuItemState(menu: Menu, @IdRes menuItemId: Int, isCallingDisabled: Boolean) {
      val item = menu.findItem(menuItemId) ?: return
      val enabled = !isCallingDisabled
      item.isEnabled = enabled
      item.icon?.mutate()?.alpha = if (enabled) ENABLED_MENU_ICON_ALPHA else DISABLED_MENU_ICON_ALPHA
      if (!enabled) {
        val reason = context.getString(R.string.CallPermissions__calling_disabled_on_device)
        MenuItemCompat.setTooltipText(item, reason)
        val contentDescription = item.title?.takeIf { it.isNotBlank() }?.let { "$it, $reason" } ?: reason
        MenuItemCompat.setContentDescription(item, contentDescription)
      } else {
        MenuItemCompat.setTooltipText(item, null)
        MenuItemCompat.setContentDescription(item, null)
      }
    }

    private fun hideMenuItem(menu: Menu, @IdRes menuItem: Int) {
      if (menu.findItem(menuItem) != null) {
        menu.findItem(menuItem).isVisible = false
      }
    }

    private fun MenuItem.applyTitleSpan(span: Any) {
      title = SpannableString(title).apply { setSpan(span, 0, length, MessageStyler.SPAN_FLAGS) }
    }
  }

  /**
   * Data snapshot for building out menu state.
   */
  data class Snapshot(
    val recipient: Recipient?,
    val isPushAvailable: Boolean,
    val canShowAsBubble: Observable<Boolean>,
    val isActiveGroup: Boolean,
    val isActiveV2Group: Boolean,
    val isInActiveGroup: Boolean,
    val hasActiveGroupCall: Boolean,
    val distributionType: Int,
    val threadId: Long,
    val messageRequestState: MessageRequestState,
    val isInBubble: Boolean,
    val isCallingDisabled: Boolean = false,
    val showInlineTranslationToggle: Boolean = false,
    val isInlineTranslationActive: Boolean = false
  )

  /**
   * Callbacks abstraction for the converstaion options menu
   */
  interface Callback {
    fun getSnapshot(): Snapshot
    fun isTextHighlighted(): Boolean

    fun onOptionsMenuCreated(menu: Menu)

    fun handleVideo()
    fun handleDial()
    fun handleViewMedia()
    fun onStarredMessages()
    fun handleAddShortcut()
    fun handleSearch()
    fun handleAddToContacts()
    fun handleManageGroup()
    fun handleLeavePushGroup()
    fun handleInviteLink()
    fun handleMuteNotifications()
    fun handleUnmuteNotifications()
    fun handleConversationSettings()
    fun handleSelectMessageExpiration()
    fun handleCreateBubble()
    fun handleGoHome()
    fun showExpiring(recipient: Recipient)
    fun clearExpiring()
    fun handleFormatText(@IdRes id: Int)
    fun handleBlock()
    fun handleUnblock()
    fun handleReportSpam()
    fun handleMessageRequestAccept(expectedGroupEpisode: String?)
    fun handleDeleteConversation()
    fun handleExportChat()
    fun handleInlineTranslationToggle()
  }
}
