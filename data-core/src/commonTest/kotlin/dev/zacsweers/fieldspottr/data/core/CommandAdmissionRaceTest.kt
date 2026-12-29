// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isTrue
import dev.zacsweers.fieldspottr.data.core.impl.RealActionRunner
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred

/** Reject keys while callers submit at once, in every order of their threads. */
@OptIn(ExperimentalAtomicApi::class)
class CommandAdmissionRaceTest {
  @Test
  fun `of two callers that submit one reject key at once exactly one is accepted`() = raceTest {
    val failures = TestFailures()
    val actions = RealActionRunner(scope, onFailure = failures)
    val release = CompletableDeferred<Unit>()
    val entered = AtomicInt(0)
    val callers =
      List(2) {
        actor {
          actions.run(admission = Admission.Reject("sync")) {
            val _ = entered.incrementAndFetch()
            release.await()
          }
        }
      }

    after {
      val handles = callers.map { it.result }
      assertThat(handles.count { it.isRejected }).isEqualTo(1)

      val _ = release.complete(Unit)
      idle()
      assertThat(handles.count { it.state.value == OperationState.Succeeded }).isEqualTo(1)
      // The rejected call started nothing
      assertThat(entered.load()).isEqualTo(1)
      assertThat(actions.keysHeld).isEqualTo(0)
      failures.assertNone()
    }
  }

  @Test
  fun `a reject key taken as its holder settles never has two holders`() = raceTest {
    val failures = TestFailures()
    val actions = RealActionRunner(scope, onFailure = failures)
    val admission = Admission.Reject("sync")
    val releaseFirst = CompletableDeferred<Unit>()
    val releaseSecond = CompletableDeferred<Unit>()
    // Each command has an ordering key of its own, so only the reject key stands between them
    val first = actions.run(Ordering.Keyed("a"), admission) { releaseFirst.await() }
    idle()

    val _ = actor { releaseFirst.complete(Unit) }
    val firstWhenAccepted = AtomicReference<OperationState?>(null)
    val second = actor {
      val handle = actions.run(Ordering.Keyed("b"), admission) { releaseSecond.await() }
      if (!handle.isRejected) {
        firstWhenAccepted.store(first.state.value)
      }
      handle
    }

    after {
      assertThat(first.state.value).isEqualTo(OperationState.Succeeded)
      val third = actions.run(Ordering.Keyed("c"), admission) {}
      idle()
      if (second.result.isRejected) {
        // The first holder settled and nothing took the key since
        assertThat(third.state.value).isEqualTo(OperationState.Succeeded)
      } else {
        // The second took the key once the first settled, and the first's cleanup left it there
        assertThat(firstWhenAccepted.load()).isEqualTo(OperationState.Succeeded)
        assertThat(second.result.state.value).isEqualTo(OperationState.Running)
        assertThat(third.isRejected).isTrue()
      }

      val _ = releaseSecond.complete(Unit)
      idle()
      assertThat(actions.keysHeld).isEqualTo(0)
      failures.assertNone()
    }
  }

  private val Operation.isRejected: Boolean
    get() = (state.value as? OperationState.Failed)?.cause is CommandRejectedException
}
