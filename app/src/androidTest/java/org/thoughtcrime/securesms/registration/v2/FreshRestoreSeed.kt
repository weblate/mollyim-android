/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.registration.v2

import org.json.JSONObject

/** The synthetic account and message that one installation uploads and a later, empty one must restore. */
internal class FreshRestoreSeed(
  val aci: String,
  val pni: String,
  val e164: String,
  val aep: String,
  val body: String,
  val sentTimestamp: Long,
  val attachmentSha256: String,
  val attachmentSize: Long,
  val attachmentContentType: String,
  val seedPid: Int
) {
  fun toJson(): String = JSONObject()
    .put("aci", aci)
    .put("pni", pni)
    .put("e164", e164)
    .put("aep", aep)
    .put("body", body)
    .put("sentTimestamp", sentTimestamp)
    .put("attachmentSha256", attachmentSha256)
    .put("attachmentSize", attachmentSize)
    .put("attachmentContentType", attachmentContentType)
    .put("seedPid", seedPid)
    .toString()

  companion object {
    fun parse(text: String): FreshRestoreSeed {
      val json = JSONObject(text)
      return FreshRestoreSeed(
        aci = json.getString("aci"),
        pni = json.getString("pni"),
        e164 = json.getString("e164"),
        aep = json.getString("aep"),
        body = json.getString("body"),
        sentTimestamp = json.getLong("sentTimestamp"),
        attachmentSha256 = json.getString("attachmentSha256"),
        attachmentSize = json.getLong("attachmentSize"),
        attachmentContentType = json.getString("attachmentContentType"),
        seedPid = json.getInt("seedPid")
      )
    }
  }
}
