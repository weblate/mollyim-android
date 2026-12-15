/*
 * Copyright 2026 Collie
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.collie.criteria

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import org.thoughtcrime.securesms.testing.Property
import kotlin.random.Random

/**
 * Smart tab rules are saved as JSON and shared with Collie Desktop, so a rule must come back
 * unchanged after it is saved and read again, and reading must settle on one form.
 */
class CollieCriteriaJsonPropertyTest {

  @Test
  fun `a saved rule reads back unchanged`() = Property.check(::spec) { spec ->
    assertEquals(spec, CollieCriteriaJson.parse(CollieCriteriaJson.toJsonString(spec)))
  }

  @Test
  fun `any condition value reads the same after it is saved once`() = Property.check({ random ->
    JsonObject(mapOf("field" to JsonPrimitive("chat.title"), "op" to JsonPrimitive("contains"), "value" to json(random, depth = 0)))
  }) { condition ->
    val first = CollieCriteriaJson.parseCondition(condition)
    assertEquals(first, CollieCriteriaJson.parseCondition(CollieCriteriaJson.conditionJson(first)))
  }

  @Test
  fun `a range with a bound that is not a number is not read as a wider range`() {
    val condition = CollieCriteriaJson.parseCondition(kotlinx.serialization.json.Json.parseToJsonElement("""{"field":"chat.groupMemberCount","op":"between","value":{"min":5,"max":"10"}}"""))
    assertEquals(CriteriaValue.Unknown("""{"min":5,"max":"10"}"""), condition.value)
  }

  private fun spec(random: Random): CollieCriteriaSpec {
    val domain = CriteriaDomain.entries.random(random)
    return CollieCriteriaSpec(
      domain = domain,
      matchGroups = List(random.nextInt(0, 4)) { MatchGroup(id = "group-${random.nextInt(1, 100)}", conditions = List(random.nextInt(0, 4)) { condition(random, domain) }) },
      except = List(random.nextInt(0, 3)) { condition(random, domain) },
      alwaysIncludeIds = List(random.nextInt(0, 3)) { text(random) },
      alwaysExcludeIds = List(random.nextInt(0, 3)) { text(random) },
      sort = SortSpec(
        primary = SortKey.entries.random(random).wire,
        direction = SortDirection.entries.random(random),
        pinnedFirst = random.nextBoolean(),
        anchor = if (random.nextBoolean()) GeoPoint(number(random), number(random)) else null
      )
    )
  }

  private fun condition(random: Random, domain: CriteriaDomain): CriteriaCondition {
    val field = CriteriaField.forDomain(domain).random(random)
    val op = field.kind.operators.random(random)
    val value = when (field.kind) {
      ValueKind.SET -> if (op == CriteriaOperator.IS_EMPTY || op == CriteriaOperator.IS_NOT_EMPTY) CriteriaValue.None else texts(random)
      ValueKind.ENUM -> if (op == CriteriaOperator.IS_ANY_OF) texts(random) else CriteriaValue.Text(field.options.randomOrNull(random) ?: text(random))
      ValueKind.NUMBER -> if (op == CriteriaOperator.BETWEEN) range(random) else CriteriaValue.Number(number(random))
      ValueKind.BOOLEAN -> CriteriaValue.None
      ValueKind.GEO -> CriteriaValue.Area(number(random), number(random), number(random).let { if (it < 0) -it else it }, ApproximateMode.entries.random(random))
      ValueKind.TEXT -> CriteriaValue.Text(text(random))
    }
    val scope = if (field == CriteriaField.STORY_TAGS) TagScope.entries.random(random) else null
    return CriteriaCondition(field, op, value, scope)
  }

  private fun range(random: Random): CriteriaValue.Range {
    val min = number(random)
    return when (random.nextInt(3)) {
      0 -> CriteriaValue.Range(min, null)
      1 -> CriteriaValue.Range(null, min)
      else -> CriteriaValue.Range(min, min + random.nextInt(0, 100))
    }
  }

  private fun texts(random: Random) = CriteriaValue.TextList(List(random.nextInt(0, 4)) { text(random) })

  private fun text(random: Random): String = List(random.nextInt(0, 12)) { CHARACTERS.random(random) }.joinToString("")

  private fun number(random: Random): Double = when (random.nextInt(5)) {
    0 -> random.nextInt(-1000, 1000).toDouble()
    1 -> random.nextDouble(-180.0, 180.0)
    2 -> listOf(0.0, 0.5, 1e15, 1e16 + 2, 123456789.125, Long.MAX_VALUE.toDouble()).random(random)
    3 -> random.nextLong(-1L shl 52, 1L shl 52).toDouble()
    else -> random.nextDouble() * 10.0
  }

  private fun json(random: Random, depth: Int): JsonElement = when (if (depth > 2) random.nextInt(4) else random.nextInt(7)) {
    0 -> JsonNull
    1 -> JsonPrimitive(text(random))
    2 -> JsonPrimitive(random.nextBoolean())
    3 -> JsonPrimitive(number(random))
    4 -> JsonArray(List(random.nextInt(0, 4)) { json(random, depth + 1) })
    5 -> JsonObject(List(random.nextInt(0, 4)) { listOf("lat", "lng", "radiusMeters", "approximateMode", "min", "max", "x").random(random) to json(random, depth + 1) }.toMap())
    else -> JsonObject(mapOf("lat" to JsonPrimitive(number(random)), "lng" to JsonPrimitive(number(random)), "radiusMeters" to JsonPrimitive(number(random))))
  }

  private companion object {
    val CHARACTERS = "aZ0 _-.\"\\/é漢🐕\n\t\u0000".codePoints().toArray().map { String(Character.toChars(it)) }
  }
}
