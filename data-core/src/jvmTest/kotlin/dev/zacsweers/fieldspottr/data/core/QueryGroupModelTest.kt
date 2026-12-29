// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import dev.zacsweers.fieldspottr.data.core.testing.GroupConfig
import dev.zacsweers.fieldspottr.data.core.testing.GroupWorld
import dev.zacsweers.fieldspottr.data.core.testing.ModelFile
import dev.zacsweers.fieldspottr.data.core.testing.ModelGraph
import dev.zacsweers.fieldspottr.data.core.testing.ScheduleExplorer
import dev.zacsweers.fieldspottr.data.core.testing.groupActions
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.runTest

/**
 * Runs the engine through every state of the query group model in `lean/query_group.txt`.
 *
 * The Lean model in `data-core/lean/DataCore/QueryGroup.lean` lists, for small worlds, every state
 * a group can rest in and where each step leads. This test takes every step from every state it
 * reaches on the real engine, through the steps of [GroupWorld], as [ModelGraph.follow] describes.
 * After each step the engine must show what the model shows: the same counts, versions, handles and
 * requests, and the same steps on offer.
 *
 * A failure means the engine and the model disagree after the printed steps. Either can be the
 * wrong one. `data-core/lean/DataCore/QueryGroupGraph.lean` builds the file. After a change to the
 * model, run `lake exe gen-schedules` in `data-core/lean` to write the file again.
 *
 * [QueryGroupSchedulesTest] runs every order of steps in the smaller worlds, without a model.
 */
class QueryGroupModelTest {
  private val file = ModelFile.read("/lean/query_group.txt")

  @Test
  fun `the engine stays within the model in every world`() =
    runTest(timeout = 5.minutes) {
      for (graph in file.graphs) {
        val config = graph.config()
        val explorer =
          ScheduleExplorer(this, groupActions(config)) { scope -> GroupWorld(this, scope, config) }
        graph.follow(
          explorer,
          observe = GroupWorld::observe,
          offered = GroupWorld::enabled,
          checkStep = GroupWorld::checkStep,
          checkEnd = GroupWorld::checkEnd,
        )
      }
    }

  @Test
  fun `the file reaches every case it names`() {
    file.assertComplete()
  }

  private fun ModelGraph.config(): GroupConfig =
    GroupConfig(
      queries = bound("queries").toInt(),
      refreshes = bound("refreshes").toInt(),
      writes = bound("writes").toInt(),
      saves = bound("saves").toInt(),
      failures = bound("failures").toInt(),
      waits = bound("waits").toBoolean(),
      needs = bound("needs").toBoolean(),
      shares = bound("shares").toBoolean(),
    )
}
