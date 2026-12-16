/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.logsubmit.howl

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.flags.CollieFlags
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * UI helpers for TrailBlazer Beta's opt-in Collie Howl encrypted debug-log upload dialog,
 * error mapping, and receipt formatting.
 */
object HowlUploadUi {

  private val LOCAL_EXPIRY_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.US)

  /**
   * Opens an explicit opt-in configuration dialog for uploading an encrypted debug log to a
   * Collie Howl drop box. Returns null if [CollieFlags.howlEncryptedDebugLogs] is disabled.
   */
  @JvmStatic
  fun showUploadDialog(
    context: Context,
    initialConfig: HowlDropBoxConfig?,
    onConfirmed: (HowlDropBoxConfig) -> Unit
  ): AlertDialog? {
    if (!CollieFlags.howlEncryptedDebugLogs) return null

    val view = LayoutInflater.from(context).inflate(R.layout.howl_upload_dialog, null)
    val endpointInput = view.findViewById<TextInputEditText>(R.id.howl_endpoint_input)
    val recipientInput = view.findViewById<TextInputEditText>(R.id.howl_recipient_input)
    val keyIdInput = view.findViewById<TextInputEditText>(R.id.howl_key_id_input)
    val errorView = view.findViewById<TextView>(R.id.howl_upload_validation_error)

    if (initialConfig != null) {
      endpointInput.setText(initialConfig.endpointUrl.toString())
      recipientInput.setText(initialConfig.recipient)
      if (initialConfig.keyId != initialConfig.recipient) {
        keyIdInput.setText(initialConfig.keyId)
      }
    }

    val dialog = MaterialAlertDialogBuilder(context)
      .setTitle(R.string.CollieHowlDebugLog__dialog_title)
      .setView(view)
      .setNegativeButton(android.R.string.cancel, null)
      .setPositiveButton(R.string.CollieHowlDebugLog__upload_confirm, null)
      .create()

    dialog.setOnShowListener {
      dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val rawUrl = endpointInput.text?.toString().orEmpty().trim()
        val rawRecipient = recipientInput.text?.toString().orEmpty().trim()
        val rawKeyId = keyIdInput.text?.toString().orEmpty().trim()
        try {
          val validated = HowlDebugLogContract.validateConfig(
            endpointUrl = rawUrl,
            recipient = rawRecipient,
            keyId = rawKeyId.ifBlank { null },
            allowLoopbackHttp = BuildConfig.DEBUG
          )
          errorView.visibility = View.GONE
          dialog.dismiss()
          onConfirmed(validated)
        } catch (_: HowlUploadException) {
          errorView.setText(R.string.CollieHowlDebugLog__error_invalid_config)
          errorView.visibility = View.VISIBLE
        }
      }
    }

    dialog.show()
    return dialog
  }

  @JvmStatic
  @StringRes
  fun errorMessageRes(error: HowlUploadError?): Int = when (error) {
    HowlUploadError.INVALID_CONFIG -> R.string.CollieHowlDebugLog__error_invalid_config
    HowlUploadError.PAYLOAD_TOO_LARGE -> R.string.CollieHowlDebugLog__error_too_large
    HowlUploadError.REDIRECT_REJECTED -> R.string.CollieHowlDebugLog__error_redirect
    HowlUploadError.RATE_LIMITED -> R.string.CollieHowlDebugLog__error_rate_limited
    HowlUploadError.SERVER_QUOTA_EXCEEDED -> R.string.CollieHowlDebugLog__error_quota
    HowlUploadError.NETWORK_ERROR -> R.string.CollieHowlDebugLog__error_network
    HowlUploadError.FEATURE_DISABLED,
    HowlUploadError.INVALID_REQUEST,
    HowlUploadError.HTTP_ERROR,
    HowlUploadError.INVALID_RECEIPT,
    HowlUploadError.SEALING_ERROR,
    HowlUploadError.CANCELLED,
    null -> R.string.CollieHowlDebugLog__error_upload
  }

  @JvmStatic
  @JvmOverloads
  fun formatExpiryLocal(expiresAtSeconds: Long, zoneId: ZoneId = ZoneId.systemDefault()): String {
    return LOCAL_EXPIRY_FORMATTER.format(Instant.ofEpochSecond(expiresAtSeconds).atZone(zoneId))
  }

  @JvmStatic
  fun formatReceiptForClipboard(receipt: HowlUploadReceipt): String {
    val isoUtc = DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochSecond(receipt.expiresAtSeconds).atOffset(ZoneOffset.UTC))
    return "ID: ${receipt.id}\nExpires: $isoUtc"
  }
}
