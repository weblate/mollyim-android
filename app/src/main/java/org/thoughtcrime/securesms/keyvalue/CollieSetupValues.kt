/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.keyvalue

import org.signal.storage.keyvalue.KeyValueStore
import org.signal.storage.keyvalue.SignalStoreValues
import org.signal.storage.keyvalue.booleanValue
import org.signal.storage.keyvalue.longValue
import org.signal.storage.keyvalue.stringValue
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.main.setup.CollieReleaseNotes
import org.thoughtcrime.securesms.main.setup.Problem
import org.thoughtcrime.securesms.main.setup.ProjectLogRepository
import org.thoughtcrime.securesms.main.setup.SetupChoice
import org.thoughtcrime.securesms.main.setup.SetupItem

/**
 * What the person did with the setup prompts and release notes on this phone. Kept out of backups: a restored account
 * gets fresh prompts for the phone it lands on.
 */
class CollieSetupValues(store: KeyValueStore) : SignalStoreValues(store) {

  companion object {
    /** Read only: the list "Hide for now" wrote before each item had its own [CHOICE_PREFIX] key. */
    private const val HIDDEN_ITEMS = "collie.setup.hidden_items"
    private const val CHOICE_PREFIX = "collie.setup.choice."
    private const val NOTES_SEEN_ID = "collie.whats_new.seen_id"
    private const val NOTES_PENDING_ID = "collie.whats_new.pending_id"
    private const val NOTES_PENDING_SINCE = "collie.whats_new.pending_since"
    private const val RELEASE_ACTION_DONE_ID = "collie.whats_new.action_done_id"
    private const val SNOOZED_PREFIX = "collie.setup.banner_snoozed_until."
    private const val NOTIFICATION_PRIVACY_CHOSEN = "collie.setup.notification_privacy_chosen"
  }

  /** A new install has nothing to catch up on: its first notes are the ones already bundled. */
  override fun onFirstEverAppLaunch() {
    val edition = CollieReleaseNotes.edition(ProjectLogRepository.load(AppDependencies.application).current.highlightsId)
    notesSeenId = edition?.id
    releaseActionDoneId = edition?.id
    notificationPrivacyChosen = false
  }

  override val keysToIncludeInBackup: List<String> = emptyList()

  /** What the person last said about [item]. Each item has its own key, because backups belong to an account and the rest to the phone. */
  fun choice(item: SetupItem): SetupChoice {
    val stored = getInteger(CHOICE_PREFIX + item.name, -1)
    if (stored >= 0) return SetupChoice.entries.getOrElse(stored) { SetupChoice.NONE }
    val hiddenBefore = getString(HIDDEN_ITEMS, "").orEmpty().split(',')
    return if (item.name in hiddenBefore) SetupChoice.HIDDEN else SetupChoice.NONE
  }

  fun setChoice(item: SetupItem, choice: SetupChoice) {
    putInteger(CHOICE_PREFIX + item.name, choice.ordinal)
  }

  fun isDeclined(item: SetupItem): Boolean = choice(item) == SetupChoice.DECLINED

  /** The ID of the release notes the person last opened. */
  var notesSeenId: String? by stringValue(NOTES_SEEN_ID, null)

  /** The unseen notes ID that [notesPendingSince] belongs to. */
  var notesPendingId: String? by stringValue(NOTES_PENDING_ID, null)

  /** When the unseen notes were first announced, so the announcement can retire on its own. */
  var notesPendingSince: Long by longValue(NOTES_PENDING_SINCE, 0)

  /** The ID of the release notes whose action the person took or dismissed. */
  var releaseActionDoneId: String? by stringValue(RELEASE_ACTION_DONE_ID, null)

  /** Until when the banner for [problem] stays hidden. The status line keeps showing the problem meanwhile. */
  fun bannerSnoozedUntil(problem: Problem): Long = getLong(SNOOZED_PREFIX + problem.name, 0)

  fun snoozeBanner(problem: Problem, untilMs: Long) {
    putLong(SNOOZED_PREFIX + problem.name, untilMs)
  }

  /**
   * Whether the person has confirmed what notifications show on this phone. Defaults to true when absent so existing
   * installs that already completed setup are not re-prompted; [onFirstEverAppLaunch] sets it to false for new installs.
   */
  var notificationPrivacyChosen: Boolean by booleanValue(NOTIFICATION_PRIVACY_CHOSEN, true)
}
