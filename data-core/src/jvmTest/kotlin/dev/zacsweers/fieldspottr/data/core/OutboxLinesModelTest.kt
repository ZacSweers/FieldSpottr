// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import dev.zacsweers.fieldspottr.data.core.testing.EntrySpec
import dev.zacsweers.fieldspottr.data.core.testing.ModelFile
import dev.zacsweers.fieldspottr.data.core.testing.ModelGraph
import dev.zacsweers.fieldspottr.data.core.testing.OutboxConfig
import dev.zacsweers.fieldspottr.data.core.testing.OutboxWorld
import dev.zacsweers.fieldspottr.data.core.testing.ScheduleExplorer
import dev.zacsweers.fieldspottr.data.core.testing.outboxActions
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.runTest

/**
 * Runs the engine through every state of the outbox lines model in `lean/outbox_lines.txt`.
 *
 * The Lean model in `data-core/lean/DataCore/OutboxLines.lean` lists, for small worlds, every state
 * an outbox can reach and where each step leads. This test takes every step from every state on the
 * real engine, through the steps of [OutboxWorld], as [ModelGraph.follow] describes. After each
 * step the engine must show what the model shows: each entry's row, counts and handles, how many
 * lines hold a superseding entry, and the same steps on offer.
 *
 * A failure means the engine and the model disagree after the printed steps. Either can be the
 * wrong one. `data-core/lean/DataCore/OutboxLinesGraph.lean` builds the file. After a change to the
 * model, run `lake exe gen-schedules` in `data-core/lean` to write the file again.
 *
 * [OutboxLinesSchedulesTest] runs every order of steps in the smaller worlds, without a model.
 */
class OutboxLinesModelTest {
  private val file = ModelFile.read("/lean/outbox_lines.txt")

  @Test
  fun `the engine stays within the model in every world`() =
    runTest(timeout = 5.minutes) {
      for (graph in file.graphs) {
        val config = graph.config()
        val explorer =
          ScheduleExplorer(this, outboxActions(config), closeWorld = OutboxWorld::close) { scope ->
            OutboxWorld(this, scope, config)
          }
        graph.follow(
          explorer,
          observe = OutboxWorld::observe,
          offered = OutboxWorld::enabled,
          checkStep = OutboxWorld::checkStep,
          checkEnd = OutboxWorld::checkEnd,
        )
      }
    }

  @Test
  fun `the file reaches every case it names`() {
    file.assertComplete()
  }

  private fun ModelGraph.config(): OutboxConfig =
    OutboxConfig(
      entries = bound("entries").split(",").map(EntrySpec::parse),
      discards = bound("discards").toInt(),
      drops = bound("drops").toInt(),
      restarts = bound("restarts").toInt(),
      online = bound("online").toBoolean(),
    )
}
