// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import dev.zacsweers.fieldspottr.data.core.impl.RealActionRunner
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred

/** A queued command cancelled while its key changes, in every order of the threads involved. */
@OptIn(ExperimentalAtomicApi::class)
class CancellableOperationRaceTest {
  @Test
  fun `a queued command cancelled as another joins its key keeps the key in order`() = raceTest {
    val failures = TestFailures()
    val actions = RealActionRunner(scope, onFailure = failures)
    val ordering = Ordering.Keyed("k")
    val releaseFirst = CompletableDeferred<Unit>()
    val releaseJoined = CompletableDeferred<Unit>()
    val first = actions.run(ordering) { releaseFirst.await() }
    // Started before the next command joins the key, so that one queues behind it
    idle()
    val queued = actions.runCancellable(ordering) {}

    // The cancelled command gives up the key while the new one links itself behind it
    val _ = actor { queued.cancel() }
    val joiner = actor { actions.run(ordering) { releaseJoined.await() } }

    after {
      val joined = joiner.result
      assertThat(queued.state.value).isEqualTo(OperationState.Cancelled)
      assertThat(joined.state.value).isEqualTo(OperationState.Queued)

      val _ = releaseFirst.complete(Unit)
      idle()
      assertThat(first.state.value).isEqualTo(OperationState.Succeeded)
      assertThat(joined.state.value).isEqualTo(OperationState.Running)
      // The key still knows the joined command, so the next one waits for it
      val next = actions.run(ordering) {}
      idle()
      assertThat(next.state.value).isEqualTo(OperationState.Queued)

      val _ = releaseJoined.complete(Unit)
      idle()
      assertThat(joined.state.value).isEqualTo(OperationState.Succeeded)
      assertThat(next.state.value).isEqualTo(OperationState.Succeeded)
      assertThat(actions.keysHeld).isEqualTo(0)
      failures.assertNone()
    }
  }

  @Test
  fun `a command cancelled as its turn comes settles Cancelled unless it ran`() = raceTest {
    val failures = TestFailures()
    val actions = RealActionRunner(scope, onFailure = failures)
    val ordering = Ordering.Keyed("k")
    val release = CompletableDeferred<Unit>()
    val running = actions.run(ordering) { release.await() }
    // Started before the others join the key, so they queue behind it
    idle()
    val ran = AtomicBoolean(false)
    val target = actions.runCancellable(ordering) { ran.store(true) }
    val next = actions.run(ordering) {}

    // The running command ends, which starts the target, as the cancel lands
    val cancelled = AtomicBoolean(false)
    val cancelledFirst = AtomicBoolean(false)
    val _ = actor {
      // True when the cancel had returned before the running command ends
      cancelledFirst.store(cancelled.load())
      release.complete(Unit)
    }
    val _ = actor {
      target.cancel()
      cancelled.store(true)
    }

    after {
      idle()
      assertThat(running.state.value).isEqualTo(OperationState.Succeeded)
      if (cancelledFirst.load()) {
        // Cancelled while it was still queued, so it never starts
        assertThat(ran.load()).isFalse()
      }
      if (ran.load()) {
        // The cancel came after the start, in time to cancel the run or too late for it
        assertThat(target.state.value is OperationState.Terminal).isTrue()
        assertThat(target.state.value is OperationState.Failed).isFalse()
      } else {
        assertThat(target.state.value).isEqualTo(OperationState.Cancelled)
      }
      // Either way the key moved on to the command behind it
      assertThat(next.state.value).isEqualTo(OperationState.Succeeded)
      assertThat(actions.keysHeld).isEqualTo(0)
      failures.assertNone()
    }
  }
}
