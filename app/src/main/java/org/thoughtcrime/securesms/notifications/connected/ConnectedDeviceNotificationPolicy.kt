/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.notifications.connected

/**
 * Device-local visibility choice while Android Auto projection is connected (or indeterminate).
 * Default is [HIDE_DETAILS] so connected devices never receive names or message text unasked.
 */
enum class ConnectedDeviceExposureMode(val storageKey: String) {
  HIDE_DETAILS("hide_details"),
  SENDER_ONLY("sender_only"),
  NAME_AND_MESSAGE("name_and_message");

  companion object {
    @JvmStatic
    fun fromStorageKey(key: String?): ConnectedDeviceExposureMode {
      return entries.firstOrNull { it.storageKey == key } ?: HIDE_DETAILS
    }
  }
}

/**
 * Projection state returned by the Android Auto host connection provider.
 *
 * - [DISCONNECTED]: Host is present and explicitly reports no active projection.
 * - [CONNECTED]: Host is present and reports active projection.
 * - [UNAVAILABLE]: Host is confirmed absent (e.g. pure FOSS device without Android Auto); ordinary
 *   notifications are left alone.
 * - [INDETERMINATE]: Host is present (or resolution failed/timed out/failed verification).
 *   Fail closed: apply connected restrictions.
 */
enum class ProjectionState {
  DISCONNECTED,
  CONNECTED,
  UNAVAILABLE,
  INDETERMINATE;

  val requiresConnectedRestriction: Boolean
    get() = this == CONNECTED || this == INDETERMINATE
}

/**
 * Mirrors global Notification Privacy preference without depending on Android classes so the
 * policy evaluator stays pure and JVM-testable.
 */
enum class GlobalNotificationPrivacy {
  ALL,
  CONTACT_ONLY,
  MESSAGE_ONLY,
  NOTHING
}

enum class VisibleFields(val showsSender: Boolean, val showsMessage: Boolean) {
  NONE(showsSender = false, showsMessage = false),
  SENDER_ONLY(showsSender = true, showsMessage = false),
  MESSAGE_ONLY(showsSender = false, showsMessage = true),
  NAME_AND_MESSAGE(showsSender = true, showsMessage = true);

  fun intersect(other: VisibleFields): VisibleFields {
    val sender = this.showsSender && other.showsSender
    val message = this.showsMessage && other.showsMessage
    return when {
      sender && message -> NAME_AND_MESSAGE
      sender -> SENDER_ONLY
      message -> MESSAGE_ONLY
      else -> NONE
    }
  }
}

data class ConnectedDevicePolicySettings(
  val connectedMode: ConnectedDeviceExposureMode = ConnectedDeviceExposureMode.HIDE_DETAILS,
  val allowVoiceReplies: Boolean = true,
  val hasLinkedDevices: Boolean = false,
  val alwaysWithholdExcluded: Boolean = false,
  val suppressWatchBridgingForExcluded: Boolean = true,
  val excludeDisappearing: Boolean = true,
  val excludeViewOnce: Boolean = true,
  val excludeArchived: Boolean = true,
  val excludeMessageRequests: Boolean = true,
  val accountDisclosureConsent: Boolean = false
)

data class ConversationPolicyContext(
  val threadId: Long,
  val isArchived: Boolean = false,
  val isMessageRequestUnaccepted: Boolean = false,
  val isBlocked: Boolean = false,
  val isPushV1Group: Boolean = false,
  val isAnnouncementNonAdmin: Boolean = false,
  val isGroupStory: Boolean = false,
  val chatDisappearingTimerSeconds: Int = 0
)

data class MessagePolicyContext(
  val id: Long,
  val isDisappearingMessage: Boolean = false,
  val hasDisappearingExpiry: Boolean = false,
  val isViewOnce: Boolean = false,
  val isEphemeralEvent: Boolean = false,
  val hasQuotedSensitiveContent: Boolean = false,
  val canReply: Boolean = true
)

data class ConversationExposureDecision(
  val threadId: Long,
  val visibility: VisibleFields,
  val localOnly: Boolean,
  val allowMarkAsRead: Boolean,
  val allowReply: Boolean,
  val eligibleItemIds: List<Long>,
  val excludedItemIds: Set<Long>,
  val requireCompleteReplyOffer: Boolean,
  val suppressCompletely: Boolean,
  val policyApplied: Boolean
) {
  val hasExclusions: Boolean
    get() = excludedItemIds.isNotEmpty()
}

data class SummaryExposureDecision(
  val visibility: VisibleFields,
  val localOnly: Boolean,
  val allowMarkAllAsRead: Boolean,
  val suppressCompletely: Boolean,
  val policyApplied: Boolean
)

enum class NotificationActionKind {
  REPLY,
  MARK_READ
}

enum class ActionRejectionReason {
  ACCOUNT_REVOKED,
  PASSPHRASE_LOCKED,
  SCREEN_LOCKED,
  POLICY_CHANGED,
  TOKEN_UNKNOWN_OR_EXPIRED,
  DUPLICATE_ACTION,
  ACTION_NOT_ALLOWED,
  NO_ELIGIBLE_MESSAGES
}

sealed interface ActionExecutionDecision {
  data class Allow(val allowedMessageIds: List<Long>) : ActionExecutionDecision
  data class Reject(val reason: ActionRejectionReason) : ActionExecutionDecision
}

/**
 * Pure, deterministic evaluator for connected-device notification exposure, summary aggregation,
 * and action re-validation.
 */
object ConnectedDeviceNotificationPolicy {

  fun evaluateConversation(
    flagEnabled: Boolean,
    projectionState: ProjectionState,
    passphraseLocked: Boolean,
    screenLocked: Boolean,
    globalPrivacy: GlobalNotificationPrivacy,
    settings: ConnectedDevicePolicySettings,
    accountRevoked: Boolean,
    conversation: ConversationPolicyContext,
    items: List<MessagePolicyContext>
  ): ConversationExposureDecision {
    if (!flagEnabled) {
      val globalVis = globalPrivacy.toVisibleFields()
      val unlocked = !passphraseLocked
      val canAct = unlocked && globalVis.showsMessage &&
        !conversation.isPushV1Group &&
        !conversation.isMessageRequestUnaccepted &&
        !conversation.isBlocked
      val canReply = canAct && !conversation.isAnnouncementNonAdmin && items.lastOrNull()?.canReply == true
      return ConversationExposureDecision(
        threadId = conversation.threadId,
        visibility = globalVis,
        localOnly = false,
        allowMarkAsRead = canAct,
        allowReply = canReply,
        eligibleItemIds = items.map { it.id },
        excludedItemIds = emptySet(),
        requireCompleteReplyOffer = false,
        suppressCompletely = false,
        policyApplied = false
      )
    }

    if (accountRevoked) {
      return ConversationExposureDecision(
        threadId = conversation.threadId,
        visibility = VisibleFields.NONE,
        localOnly = true,
        allowMarkAsRead = false,
        allowReply = false,
        eligibleItemIds = emptyList(),
        excludedItemIds = items.map { it.id }.toSet(),
        requireCompleteReplyOffer = false,
        suppressCompletely = true,
        policyApplied = true
      )
    }

    val excludedIds = computeExcludedItemIds(settings, conversation, items)
    val eligibleItems = items.filterNot { it.id in excludedIds }
    val hasAnyExcluded = excludedIds.isNotEmpty()
    val allExcluded = items.isNotEmpty() && eligibleItems.isEmpty()

    val connectedRestrictionActive = projectionState.requiresConnectedRestriction
    val withholdExcludedNow = connectedRestrictionActive || settings.alwaysWithholdExcluded
    val localOnly = hasAnyExcluded && settings.suppressWatchBridgingForExcluded

    val globalCap = globalPrivacy.toVisibleFields()

    // Intersect global privacy with connected mode (so MESSAGE_ONLY + SENDER_ONLY => NONE).
    var visibility = globalCap
    if (connectedRestrictionActive) {
      val modeCap = when {
        !settings.accountDisclosureConsent -> VisibleFields.NONE
        settings.connectedMode == ConnectedDeviceExposureMode.HIDE_DETAILS -> VisibleFields.NONE
        settings.connectedMode == ConnectedDeviceExposureMode.SENDER_ONLY -> VisibleFields.SENDER_ONLY
        else -> VisibleFields.NAME_AND_MESSAGE
      }
      visibility = visibility.intersect(modeCap)
    }

    // Locks always tighten exposure: passphrase lock hides details and actions;
    // biometric screen lock prevents message preview/actions while connected.
    if (passphraseLocked) {
      visibility = visibility.intersect(if (connectedRestrictionActive) VisibleFields.NONE else globalCap)
    } else if (screenLocked && connectedRestrictionActive) {
      visibility = visibility.intersect(VisibleFields.NONE)
    }

    // If all items are excluded and withholding is active, drop to generic NONE.
    if (allExcluded && withholdExcludedNow) {
      visibility = VisibleFields.NONE
    }

    val exposedItems = if (withholdExcludedNow) eligibleItems else items

    val canMutate = !passphraseLocked &&
      !screenLocked &&
      visibility.showsMessage &&
      !conversation.isBlocked &&
      !conversation.isMessageRequestUnaccepted &&
      !conversation.isPushV1Group &&
      exposedItems.isNotEmpty()

    // A bounded read does not forward the timestamp-based linked read update. Older hidden
    // messages therefore do not veto reading an offered message. Group stories lack exact reads.
    val allowMarkAsRead = canMutate && !conversation.isGroupStory

    // A linked Android receiver can read the entire chat on a sent transcript. In protected
    // modes, also check unread rows outside the displayed window before offering or sending.
    val requireCompleteReplyOffer = settings.hasLinkedDevices && withholdExcludedNow
    val requireVoiceConsent = connectedRestrictionActive || requireCompleteReplyOffer
    val allowReply = canMutate &&
      !(withholdExcludedNow && hasAnyExcluded) &&
      !conversation.isAnnouncementNonAdmin &&
      exposedItems.lastOrNull()?.canReply == true &&
      (!requireVoiceConsent || settings.allowVoiceReplies)

    val policyApplied = connectedRestrictionActive ||
      (withholdExcludedNow && hasAnyExcluded) ||
      localOnly

    return ConversationExposureDecision(
      threadId = conversation.threadId,
      visibility = visibility,
      localOnly = localOnly,
      allowMarkAsRead = allowMarkAsRead,
      allowReply = allowReply,
      eligibleItemIds = if (allowMarkAsRead || allowReply || visibility.showsMessage) exposedItems.map { it.id } else emptyList(),
      excludedItemIds = excludedIds,
      requireCompleteReplyOffer = requireCompleteReplyOffer,
      suppressCompletely = false,
      policyApplied = policyApplied
    )
  }

  fun evaluateSummary(
    flagEnabled: Boolean,
    decisions: List<ConversationExposureDecision>
  ): SummaryExposureDecision {
    val active = decisions.filterNot { it.suppressCompletely }
    val visibility = active.fold(VisibleFields.NAME_AND_MESSAGE) { acc, d -> acc.intersect(d.visibility) }
    return SummaryExposureDecision(
      visibility = if (active.isEmpty()) VisibleFields.NONE else visibility,
      localOnly = active.any { it.localOnly } || (decisions.isNotEmpty() && active.isEmpty()),
      allowMarkAllAsRead = visibility.showsMessage && active.any { it.allowMarkAsRead && it.eligibleItemIds.isNotEmpty() },
      suppressCompletely = active.isEmpty(),
      policyApplied = flagEnabled && (active.isEmpty() || active.any { it.policyApplied })
    )
  }

  fun evaluateActionExecution(
    kind: NotificationActionKind,
    passphraseLocked: Boolean,
    screenLocked: Boolean,
    accountRevoked: Boolean,
    tokenKnown: Boolean,
    alreadyConsumed: Boolean,
    actionPolicyRevision: Long,
    currentPolicyRevision: Long,
    currentDecision: ConversationExposureDecision,
    offeredMessageIds: List<Long>,
    accountIdentityMatches: Boolean = true,
    tokenExpired: Boolean = false
  ): ActionExecutionDecision {
    if (accountRevoked || !accountIdentityMatches) {
      return ActionExecutionDecision.Reject(ActionRejectionReason.ACCOUNT_REVOKED)
    }
    if (passphraseLocked) {
      return ActionExecutionDecision.Reject(ActionRejectionReason.PASSPHRASE_LOCKED)
    }
    if (screenLocked) {
      return ActionExecutionDecision.Reject(ActionRejectionReason.SCREEN_LOCKED)
    }
    if (!tokenKnown || tokenExpired) {
      return ActionExecutionDecision.Reject(ActionRejectionReason.TOKEN_UNKNOWN_OR_EXPIRED)
    }
    if (alreadyConsumed) {
      return ActionExecutionDecision.Reject(ActionRejectionReason.DUPLICATE_ACTION)
    }
    if (actionPolicyRevision != currentPolicyRevision) {
      return ActionExecutionDecision.Reject(ActionRejectionReason.POLICY_CHANGED)
    }

    val allowed = when (kind) {
      NotificationActionKind.REPLY -> currentDecision.allowReply
      NotificationActionKind.MARK_READ -> currentDecision.allowMarkAsRead
    }
    if (!allowed) {
      return ActionExecutionDecision.Reject(ActionRejectionReason.ACTION_NOT_ALLOWED)
    }

    // Intersect the originally offered message IDs with currently eligible IDs so newly excluded
    // messages or later arrivals are never marked read by a stale action.
    val currentlyEligible = currentDecision.eligibleItemIds.toSet()
    val bounded = offeredMessageIds.filter { it in currentlyEligible }
    if (bounded.isEmpty()) {
      return ActionExecutionDecision.Reject(ActionRejectionReason.NO_ELIGIBLE_MESSAGES)
    }

    return ActionExecutionDecision.Allow(bounded)
  }

  private fun computeExcludedItemIds(
    settings: ConnectedDevicePolicySettings,
    conversation: ConversationPolicyContext,
    items: List<MessagePolicyContext>
  ): Set<Long> {
    if (items.isEmpty()) return emptySet()

    val conversationExcluded = (settings.excludeArchived && conversation.isArchived) ||
      (settings.excludeMessageRequests && conversation.isMessageRequestUnaccepted) ||
      (settings.excludeDisappearing && conversation.chatDisappearingTimerSeconds > 0) ||
      conversation.isBlocked

    if (conversationExcluded) {
      return items.map { it.id }.toSet()
    }

    val excluded = mutableSetOf<Long>()
    for (item in items) {
      val isExcluded = (settings.excludeDisappearing && (item.isDisappearingMessage || item.hasDisappearingExpiry)) ||
        (settings.excludeViewOnce && item.isViewOnce) ||
        item.isEphemeralEvent ||
        ((settings.excludeDisappearing || settings.excludeViewOnce) && item.hasQuotedSensitiveContent)
      if (isExcluded) {
        excluded += item.id
      }
    }
    return excluded
  }

  private fun GlobalNotificationPrivacy.toVisibleFields(): VisibleFields {
    return when (this) {
      GlobalNotificationPrivacy.ALL -> VisibleFields.NAME_AND_MESSAGE
      GlobalNotificationPrivacy.CONTACT_ONLY -> VisibleFields.SENDER_ONLY
      GlobalNotificationPrivacy.MESSAGE_ONLY -> VisibleFields.MESSAGE_ONLY
      GlobalNotificationPrivacy.NOTHING -> VisibleFields.NONE
    }
  }
}
