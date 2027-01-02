// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.testing

import assertk.assertThat
import assertk.assertions.contains
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertFails

/**
 * A race whose property holds when its actors run in the order they're listed and fails in another
 * order. [raceTest] runs the listed order itself before it starts Lincheck, so only Lincheck can
 * find this failure. It shows on every run that the model checker runs the race's `after` block and
 * that a failure there reaches the test.
 *
 * Only the `lincheckTest` Gradle task runs it, and `jvmTest` leaves it out. It takes the same
 * switch as every other race, so it fails if that task ever runs its races as rounds.
 */
class ModelCheckedRaceTest {
  @Test
  fun `a model-checked race fails when its property fails in one order only`() {
    val failure = assertFails {
      raceTest {
        val secondRan = AtomicBoolean(false)
        val firstRanLast = AtomicBoolean(false)
        val _ = actor { firstRanLast.set(secondRan.get()) }
        val _ = actor { secondRan.set(true) }
        after { check(!firstRanLast.get()) { "the first actor ran after the second" } }
      }
    }

    // Lincheck's own report, which names the validation function and what it threw. The run in
    // listed order never produces it, and neither does a failure of the log check.
    val report = failure.message.orEmpty()
    assertThat(report).contains("property()")
    assertThat(report).contains("the first actor ran after the second")
  }
}
