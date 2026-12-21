/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.settings

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.signal.core.models.recipients.RecipientId
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.conversation.translation.CollieglotIdentity
import org.thoughtcrime.securesms.conversation.translation.InlineTranslationCapabilities
import org.thoughtcrime.securesms.conversation.translation.InlineTranslationPreferences
import org.thoughtcrime.securesms.conversation.translation.TranslationDirection
import org.thoughtcrime.securesms.conversation.translation.TranslationMode
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore

/** Keep the same provider approval boundary as InlineTranslationPreferences. */
@Serializable
internal data class DeviceTranslation(val source: String, val target: String, val mode: TranslationMode, val provider: String) {
  fun encode(): String = Json.encodeToString(serializer(), this)

  fun write(context: Context, id: RecipientId) {
    InlineTranslationPreferences(context, id).write(TranslationDirection(source, target, mode))
  }

  companion object {
    fun parse(value: String): DeviceTranslation? {
      if (value.length > 512) return null
      val route = try {
        Json.decodeFromString(serializer(), value)
      } catch (_: IllegalArgumentException) {
        return null
      }
      return route.takeIf {
        it.provider == BuildConfig.COLLIEGLOT_SIGNER_SHA256 && it.provider.isNotEmpty() &&
          InlineTranslationCapabilities.validTag(it.source) && InlineTranslationCapabilities.validTag(it.target) &&
          it.source != it.target && (it.mode == TranslationMode.DIRECT || (it.source != "en" && it.target != "en"))
      }
    }
  }
}

internal object DeviceChatSettings {
  const val TIMER = "settings.storage.expire_timer_notices.per_chat"
  const val TRANSLATION = "inline_translation"
  const val TEXT_ONLY = "collie.chat.text_only_mode"

  fun capture(context: Context, result: MutableMap<String, String>) {
    if (CollieFlags.eventRetention) {
      StableRecipientKeys.forEachRecipient { id, _ ->
        val override = SignalStore.settings.getExpireTimerNoticesOverride(id) ?: return@forEachRecipient
        val identity = StableRecipientKeys.key(RecipientId.from(id)) ?: return@forEachRecipient
        result["$TIMER/$identity"] = override.toString()
      }
    }
    if (CollieFlags.textOnlyMode) {
      StableRecipientKeys.forEachRecipient { id, _ ->
        if (!SignalStore.settings.isChatTextOnlyModeEnabled(id)) return@forEachRecipient
        val identity = StableRecipientKeys.key(RecipientId.from(id)) ?: return@forEachRecipient
        result["$TEXT_ONLY/$identity"] = "true"
      }
    }
    if (CollieglotIdentity.configured) {
      for (key in context.getSharedPreferences(TRANSLATION, Context.MODE_PRIVATE).all.keys) {
        val id = RecipientId.from(key.toLongOrNull()?.takeIf { it > 0 } ?: continue)
        val route = InlineTranslationPreferences(context, id).read() ?: continue
        val identity = StableRecipientKeys.key(id) ?: continue
        result["$TRANSLATION/$identity"] = DeviceTranslation(route.source, route.target, route.mode, BuildConfig.COLLIEGLOT_SIGNER_SHA256).encode()
      }
    }
  }

  /**
   * Verifying the provider checks its package and current signing certificate. Create one per
   * preview or commit batch, so each batch checks once and a commit never reuses the preview's result.
   */
  class ProviderCheck(private val context: Context) {
    val approved: Boolean by lazy { CollieglotIdentity(context).service() != null }
  }

  fun validate(key: String, value: String, provider: ProviderCheck): String? {
    val normalized = when (key.substringBefore('/')) {
      TIMER -> value.toBooleanStrictOrNull()?.takeIf { CollieFlags.eventRetention }?.toString()
      TRANSLATION -> DeviceTranslation.parse(value)?.takeIf { provider.approved }?.encode()
      TEXT_ONLY -> value.toBooleanStrictOrNull()?.takeIf { CollieFlags.textOnlyMode }?.toString()
      else -> null
    }
    return normalized?.takeIf { StableRecipientKeys.resolve(key.substringAfter('/')) != null }
  }

  fun apply(context: Context, key: String, value: String): Boolean = SignalDatabase.runInTransaction {
    val id = StableRecipientKeys.resolve(key.substringAfter('/')) ?: return@runInTransaction false
    when (key.substringBefore('/')) {
      TIMER -> SignalStore.settings.setExpireTimerNoticesOverride(id.toLong(), value.toBooleanStrict())
      TRANSLATION -> (DeviceTranslation.parse(value) ?: return@runInTransaction false).write(context, id)
      TEXT_ONLY -> SignalStore.settings.setChatTextOnlyModeEnabled(id.toLong(), value.toBooleanStrict())
      else -> return@runInTransaction false
    }
    true
  }
}
