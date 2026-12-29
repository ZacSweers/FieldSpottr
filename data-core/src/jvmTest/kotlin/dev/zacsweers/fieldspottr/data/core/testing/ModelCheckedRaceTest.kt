// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.testing

import assertk.assertThat
import assertk.assertions.contains
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertFails

/**
 * A race that passes when its actors run in the order they're listed and fails in another order.
 * [raceTest] runs the listed order itself before it starts Lincheck, so only Lincheck can find this
 * failure. It shows on every run that the model checker runs the race's property and that a failure
 * there reaches the test.
 */
class ModelCheckedRaceTest {
  @Test
  fun `a model-checked race fails when an actor throws in one order only`() {
    val failure = assertFails {
      raceTest {
        val second = AtomicBoolean(false)
        val _ = actor { check(!second.get()) { "thrown after the other actor" } }
        val _ = actor { second.set(true) }
        after {}
      }
    }

    val messages = failure.messages()
    assertThat(messages).contains("thrown after the other actor")
    // Lincheck's own report, which the run in listed order never produces
    assertThat(messages).contains("property()")
  }
}
