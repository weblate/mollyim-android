/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.profiles.manage.username

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import assertk.assertions.isTrue
import org.junit.Test
import org.signal.core.util.UsernameUtil

class MemorableNicknameTest {
  @Test
  fun `every word is distinct and fits all three slots with a zero padded suffix`() {
    val words = (0 until 512).map { index ->
      val nickname = generateMemorableNickname { bound ->
        when (bound) {
          512 -> index
          10_000 -> 7
          else -> error("Unexpected random bound $bound")
        }
      }
      val word = nickname.substringBefore('_')
      assertThat(word.matches(Regex("[a-z]{3,6}"))).isTrue()
      assertThat(nickname).isEqualTo("${word}_${word}_${word}0007")
      assertThat(UsernameUtil.checkNickname(nickname)).isNull()
      word
    }
    assertThat(words.distinct().size).isEqualTo(512)
  }

  @Test
  fun `draws each word separately and accepts the largest suffix`() {
    val draws = listOf(0, 1, 511, 9999).iterator()
    assertThat(generateMemorableNickname { draws.next() }).isEqualTo("acorn_alder_zinc9999")
  }
}
