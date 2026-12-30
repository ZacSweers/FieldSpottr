// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import dev.zacsweers.fieldspottr.data.core.testing.EntrySpec
import dev.zacsweers.fieldspottr.data.core.testing.ModelFile
import dev.zacsweers.fieldspottr.data.core.testing.ModelGraph
import dev.zacsweers.fieldspottr.data.core.testing.OutboxRetryWorld
import dev.zacsweers.fieldspottr.data.core.testing.RetryConfig
import dev.zacsweers.fieldspottr.data.core.testing.ScheduleExplorer
import dev.zacsweers.fieldspottr.data.core.testing.retryActions
import kotlin.test.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest

/**
 * Runs the engine through every state of the outbox retries model in `lean/outbox_retries.txt`.
 *
 * The Lean model in `data-core/lean/DataCore/OutboxRetries.lean` states what a caller can rely on
 * when a send fails, and lists every state those rules allow in small worlds. Its rules come from
 * the README, the public KDoc and the owner's answers, with no copy of the engine. This test takes
 * every step from every state on the real engine, through the steps of [OutboxRetryWorld], as
 * [ModelGraph.follow] describes. After each step the engine must show what the rules say: each
 * entry's row with its failed sends and deadline, the requests the server got, the apply and revert
 * calls, the handles, the backlog, and the same steps on offer.
 *
 * A failure means the engine and the rules disagree after the printed steps. Change a rule only
 * with the owner's word. `data-core/lean/DataCore/OutboxRetriesGraph.lean` builds the file. After a
 * change to the model, run `lake exe gen-schedules` in `data-core/lean` to write the file again.
 *
 * [OutboxRetrySchedulesTest] runs every order of steps in larger worlds, without a model.
 */
class OutboxRetriesModelTest {
  private val file = ModelFile.read("/lean/outbox_retries.txt")

  @Test
  fun `the engine stays within the rules in every world`() =
    runTest(timeout = 10.minutes) {
      for (graph in file.graphs) {
        val config = graph.config()
        val explorer =
          ScheduleExplorer(this, retryActions(config)) { scope ->
            OutboxRetryWorld(this, scope, config)
          }
        graph.follow(
          explorer,
          observe = OutboxRetryWorld::observe,
          offered = OutboxRetryWorld::enabled,
          checkStep = OutboxRetryWorld::checkStep,
          checkEnd = OutboxRetryWorld::checkEnd,
        )
      }
    }

  @Test
  fun `the file reaches every case it names`() {
    file.assertComplete()
  }

  private fun ModelGraph.config(): RetryConfig =
    RetryConfig(
      entries = bound("entries").split(",").map(EntrySpec::parse),
      maxAttempts = bound("maxAttempts").toInt(),
      delay = bound("delay").toInt().seconds,
      maxDelay =
        if (bound("maxDelay") == "-") {
          Duration.INFINITE
        } else {
          bound("maxDelay").toInt().seconds
        },
      tick = bound("tick").toInt().seconds,
      fails = bound("fails").toInt(),
      rejects = bound("rejects").toInt(),
      drops = bound("drops").toInt(),
      offlineFails = bound("offlineFails").toInt(),
      retriesOfWaits = bound("retriesOfWaits").toInt(),
      retriesOfFailed = bound("retriesOfFailed").toInt(),
      discards = bound("discards").toInt(),
      discardsInFlight = bound("discardsInFlight").toInt(),
      online = bound("online").toBoolean(),
    )
}
