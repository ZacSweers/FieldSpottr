// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.lincheck

import dev.zacsweers.fieldspottr.data.core.testing.TestOperation
import kotlin.test.Test
import org.jetbrains.lincheck.datastructures.Operation

/**
 * Checks that each move of a [TestOperation] acts as one step in every thread order. A move that
 * loses throws, and Lincheck counts that exception as the call's result. So two moves that both
 * return, where one of them has to throw when they run one after another, fail the test.
 *
 * Lincheck compares the handle with itself run one call at a time, so this can't tell when a move
 * is wrong in that order too. `TestFixturesTest` covers those rules, like that a settled handle
 * rejects a late `start()` or `fail()`.
 */
class TestOperationLincheckTest {
  private val handle = TestOperation()

  @Operation fun start() = handle.start()

  @Operation fun succeed() = handle.succeed()

  @Operation fun fail() = handle.fail(IllegalStateException("failed"))

  @Operation fun cancel() = handle.cancel()

  @Operation fun state(): String = handle.state.value.toString()

  @Test
  fun `every move of a test operation is one step`() {
    checkStructure(this::class) {
      // Nothing runs before the threads start, since most calls there would move the handle and
      // leave no first move to race
      operationsBefore = 0
      val moves =
        listOf(
          TestOperationLincheckTest::start,
          TestOperationLincheckTest::succeed,
          TestOperationLincheckTest::fail,
          TestOperationLincheckTest::cancel,
        )
      // Each pair of first moves on a queued handle, a move against itself included
      moves.forEachIndexed { index, first ->
        moves.drop(index).forEach { second ->
          addCustomScenario {
            parallel {
              thread { actor(first) }
              thread { actor(second) }
            }
            post { actor(TestOperationLincheckTest::state) }
          }
        }
      }
    }
  }
}
