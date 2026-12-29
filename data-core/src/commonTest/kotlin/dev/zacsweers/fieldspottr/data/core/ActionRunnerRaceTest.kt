// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import dev.zacsweers.fieldspottr.data.core.impl.RealActionRunner
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred

/** Commands that replace a queued one while its turn comes, in every order of their threads. */
@OptIn(ExperimentalAtomicApi::class)
class ActionRunnerRaceTest {
  @Test
  fun `a command replaced as its turn comes either runs whole or never starts`() = raceTest {
    val failures = TestFailures()
    val actions = RealActionRunner(scope, onFailure = failures)
    val ordering = Ordering.Keyed("search", OnPrevious.Supersede)
    val release = CompletableDeferred<Unit>()
    val running = actions.run(ordering) { release.await() }
    // Started before the next command joins the key, which would replace it while it's queued
    idle()
    val ran = AtomicBoolean(false)
    val queued = actions.run(ordering) { ran.store(true) }

    // The queued command's turn comes when the running one ends
    val replaced = AtomicBoolean(false)
    val replacedFirst = AtomicBoolean(false)
    val _ = actor {
      // True when the replacement was in place before the running command ends
      replacedFirst.store(replaced.load())
      release.complete(Unit)
    }
    val replacer = actor {
      val replacement = actions.run(ordering) {}
      replaced.store(true)
      replacement
    }

    after {
      if (replacedFirst.load()) {
        // Replaced while it was still queued, so it never starts
        assertThat(ran.load()).isFalse()
      }
      val expected =
        if (ran.load()) {
          OperationState.Succeeded
        } else {
          OperationState.Cancelled
        }
      assertThat(queued.state.value).isEqualTo(expected)
      assertThat(running.state.value).isEqualTo(OperationState.Succeeded)
      assertThat(replacer.result.state.value).isEqualTo(OperationState.Succeeded)
      assertThat(actions.keysHeld).isEqualTo(0)
      failures.assertNone()
    }
  }
}
