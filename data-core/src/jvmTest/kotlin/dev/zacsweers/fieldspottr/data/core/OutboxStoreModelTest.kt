// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import dev.zacsweers.fieldspottr.data.core.testing.ModelFile
import dev.zacsweers.fieldspottr.data.core.testing.ModelGraph
import dev.zacsweers.fieldspottr.data.core.testing.OutboxStoreWorld
import dev.zacsweers.fieldspottr.data.core.testing.ScheduleExplorer
import dev.zacsweers.fieldspottr.data.core.testing.StoreConfig
import dev.zacsweers.fieldspottr.data.core.testing.storeActions
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest

/**
 * Runs the engine through every state of the outbox store model in `lean/outbox_store.txt`.
 *
 * The Lean model in `data-core/lean/DataCore/OutboxStore.lean` states what a caller can rely on
 * when the owner stops and a new one starts, when the handle attaches late and when the store fails
 * an insert or a commit's write. It lists every state those rules allow in small worlds. Its rules
 * come from the README and the public KDoc, with no copy of the engine. This test takes every step
 * from every state on the real engine, through the steps of [OutboxStoreWorld], as
 * [ModelGraph.follow] describes. After each step the engine must show what the rules say: the
 * owner, the backlog, each entry's row, the requests the server got, the apply and revert calls,
 * the commit reports, the handles, and the same steps on offer.
 *
 * A failure means the engine and the rules disagree after the printed steps. Change a rule only
 * with the owner's word. `data-core/lean/DataCore/OutboxStoreGraph.lean` builds the file. After a
 * change to the model, run `lake exe gen-schedules` in `data-core/lean` to write the file again.
 *
 * The model has no retry delay that the store failed to write, since the docs give such an entry no
 * time it must send by. [OutboxStoreSchedulesTest] covers that, and runs every order of steps in
 * larger worlds without a model.
 */
class OutboxStoreModelTest {
  private val file = ModelFile.read("/lean/outbox_store.txt")

  @Test
  fun `the engine stays within the rules in every world`() =
    runTest(timeout = 10.minutes) {
      for (graph in file.graphs) {
        val config = graph.config()
        val explorer =
          ScheduleExplorer(this, storeActions(config)) { scope ->
            OutboxStoreWorld(this, scope, config)
          }
        graph.follow(
          explorer,
          observe = OutboxStoreWorld::observe,
          offered = OutboxStoreWorld::enabled,
          checkStep = OutboxStoreWorld::checkStep,
          checkEnd = OutboxStoreWorld::checkEnd,
        )
      }
    }

  @Test
  fun `the file reaches every case it names`() {
    file.assertComplete()
  }

  private fun ModelGraph.config(): StoreConfig =
    StoreConfig(
      entries = bound("entries").toInt(),
      maxAttempts = bound("maxAttempts").toInt(),
      delay = bound("delay").toInt().seconds,
      tick = bound("tick").toInt().seconds,
      fails = bound("fails").toInt(),
      rejects = bound("rejects").toInt(),
      lostInserts = bound("lostInserts").toInt(),
      lostApplies = bound("lostApplies").toInt(),
      lostWaits = bound("lostWaits").toInt(),
      lostCommits = bound("lostCommits").toInt(),
      stops = bound("stops").toInt(),
      retries = bound("retries").toInt(),
      discards = bound("discards").toInt(),
      reattaches = bound("reattaches").toInt(),
    )
}
