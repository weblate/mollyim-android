/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.collie.criteria

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

class CriteriaParseException(message: String) : IllegalArgumentException(message)

/** Reads and writes the shared schema version 1 JSON used by Android and Desktop. */
object CollieCriteriaJson {

  fun parse(json: String): CollieCriteriaSpec = parse(Json.parseToJsonElement(json))

  fun parse(element: JsonElement): CollieCriteriaSpec {
    val obj = element as? JsonObject ?: throw CriteriaParseException("Criteria must be a JSON object")
    val version = (obj["schemaVersion"] as? JsonPrimitive)?.intOrNull
    if (version != CollieCriteriaSpec.SCHEMA_VERSION) throw CriteriaParseException("Unsupported schemaVersion: $version")
    val domain = obj.string("domain")?.let { CriteriaDomain.fromWire(it) } ?: throw CriteriaParseException("Unknown domain")

    return CollieCriteriaSpec(
      domain = domain,
      matchGroups = obj.array("matchGroups").mapIndexed { i, g -> parseGroup(g, i) },
      except = obj.array("except").map { parseCondition(it) },
      alwaysIncludeIds = obj.array("alwaysIncludeIds").map { it.requireString("alwaysIncludeIds") },
      alwaysExcludeIds = obj.array("alwaysExcludeIds").map { it.requireString("alwaysExcludeIds") },
      sort = (obj["sort"] as? JsonObject)?.let { parseSort(it, domain) } ?: SortSpec.defaultFor(domain)
    )
  }

  fun toJson(spec: CollieCriteriaSpec): JsonObject = buildJsonObject {
    put("schemaVersion", spec.schemaVersion)
    put("domain", spec.domain.wire)
    put("matchGroups", JsonArray(spec.matchGroups.map { groupJson(it) }))
    put("except", JsonArray(spec.except.map { conditionJson(it) }))
    put("alwaysIncludeIds", stringArray(spec.alwaysIncludeIds))
    put("alwaysExcludeIds", stringArray(spec.alwaysExcludeIds))
    put(
      "sort",
      buildJsonObject {
        put("primary", spec.sort.primary)
        put("direction", spec.sort.direction.wire)
        put("pinnedFirst", spec.sort.pinnedFirst)
        spec.sort.anchor?.let { anchor -> put("anchor", buildJsonObject { put("lat", anchor.lat); put("lng", anchor.lng) }) }
      }
    )
  }

  fun toJsonString(spec: CollieCriteriaSpec): String = toJson(spec).toString()

  fun parseCondition(element: JsonElement): CriteriaCondition {
    val obj = element as? JsonObject ?: throw CriteriaParseException("Condition must be an object")
    return CriteriaCondition(
      field = obj.string("field") ?: throw CriteriaParseException("Condition is missing field"),
      op = obj.string("op") ?: throw CriteriaParseException("Condition is missing op"),
      value = parseValue(obj["value"]),
      scope = obj.string("scope")?.let { TagScope.fromWire(it) ?: throw CriteriaParseException("Unknown tag scope: $it") }
    )
  }

  fun conditionJson(condition: CriteriaCondition): JsonObject = buildJsonObject {
    put("field", condition.field)
    put("op", condition.op)
    valueJson(condition.value)?.let { put("value", it) }
    condition.scope?.let { put("scope", it.wire) }
  }

  private fun parseGroup(element: JsonElement, index: Int): MatchGroup {
    val obj = element as? JsonObject ?: throw CriteriaParseException("Match group must be an object")
    val conditions = obj["conditions"] as? JsonArray ?: throw CriteriaParseException("conditions must be an array")
    return MatchGroup(
      id = obj.string("id") ?: "group-${index + 1}",
      conditions = conditions.map { parseCondition(it) }
    )
  }

  private fun groupJson(group: MatchGroup): JsonObject = buildJsonObject {
    put("id", group.id)
    put("conditions", JsonArray(group.conditions.map { conditionJson(it) }))
  }

  private fun parseSort(obj: JsonObject, domain: CriteriaDomain): SortSpec {
    val fallback = SortSpec.defaultFor(domain)
    val anchor = (obj["anchor"] as? JsonObject)?.let { a ->
      val lat = a.double("lat")
      val lng = a.double("lng")
      if (lat != null && lng != null) GeoPoint(lat, lng) else null
    }
    return SortSpec(
      primary = obj.string("primary") ?: fallback.primary,
      direction = SortDirection.fromWire(obj.string("direction")) ?: fallback.direction,
      pinnedFirst = (obj["pinnedFirst"] as? JsonPrimitive)?.booleanOrNull ?: fallback.pinnedFirst,
      anchor = anchor
    )
  }

  private fun parseValue(element: JsonElement?): CriteriaValue = when (element) {
    null, JsonNull -> CriteriaValue.None
    is JsonPrimitive -> when {
      element.isString -> CriteriaValue.Text(element.content)
      element.booleanOrNull != null -> CriteriaValue.Bool(element.booleanOrNull!!)
      element.doubleOrNull != null -> CriteriaValue.Number(element.doubleOrNull!!)
      else -> CriteriaValue.Unknown(element.toString())
    }

    is JsonArray -> if (element.all { it is JsonPrimitive && it.isString }) {
      CriteriaValue.TextList(element.map { (it as JsonPrimitive).content })
    } else {
      CriteriaValue.Unknown(element.toString())
    }

    is JsonObject -> parseObjectValue(element)
  }

  private fun parseObjectValue(obj: JsonObject): CriteriaValue {
    val lat = obj.double("lat")
    val lng = obj.double("lng")
    val radius = obj.double("radiusMeters")
    if (lat != null && lng != null && radius != null) {
      val mode = obj.string("approximateMode")
      val parsedMode = if (mode == null) ApproximateMode.INTERSECTS else ApproximateMode.fromWire(mode)
      if (parsedMode != null) return CriteriaValue.Area(lat, lng, radius, parsedMode)
    }
    // Only numbers make a range. Anything else is kept verbatim, so saving it doesn't change what it means.
    if (obj.isNotEmpty() && obj.keys.all { (it == "min" || it == "max") && obj.double(it) != null }) {
      return CriteriaValue.Range(obj.double("min"), obj.double("max"))
    }
    return CriteriaValue.Unknown(obj.toString())
  }

  private fun valueJson(value: CriteriaValue): JsonElement? = when (value) {
    CriteriaValue.None -> null
    is CriteriaValue.Text -> JsonPrimitive(value.value)
    is CriteriaValue.TextList -> stringArray(value.values)
    is CriteriaValue.Number -> number(value.value)
    is CriteriaValue.Bool -> JsonPrimitive(value.value)
    is CriteriaValue.Range -> buildJsonObject {
      value.min?.let { put("min", number(it)) }
      value.max?.let { put("max", number(it)) }
    }

    is CriteriaValue.Area -> buildJsonObject {
      put("lat", number(value.lat))
      put("lng", number(value.lng))
      put("radiusMeters", number(value.radiusMeters))
      put("approximateMode", value.approximateMode.wire)
    }

    is CriteriaValue.Unknown -> Json.parseToJsonElement(value.json)
  }

  /** Whole numbers are written without a fraction so Desktop and Android emit the same text. */
  private fun number(value: Double): JsonPrimitive =
    if (value.isFinite() && value == Math.rint(value) && kotlin.math.abs(value) < 1e15) JsonPrimitive(value.toLong()) else JsonPrimitive(value)

  private fun stringArray(values: List<String>) = buildJsonArray { values.forEach { add(JsonPrimitive(it)) } }

  private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
  private fun JsonObject.double(key: String): Double? = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull
  private fun JsonObject.array(key: String): JsonArray = when (val value = this[key]) {
    null, JsonNull -> JsonArray(emptyList())
    is JsonArray -> value
    else -> throw CriteriaParseException("$key must be an array")
  }

  private fun JsonElement.requireString(key: String): String =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw CriteriaParseException("$key must contain strings")
}
