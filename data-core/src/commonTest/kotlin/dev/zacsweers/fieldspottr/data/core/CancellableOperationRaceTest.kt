// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.isEqualTo
import dev.zacsweers.fieldspottr.data.core.impl.RealActionRunner
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred

/** A queued command cancelled while its key changes, in every order of the threads involved. */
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
}
