// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import dev.zacsweers.fieldspottr.data.core.testing.ModelFile
import dev.zacsweers.fieldspottr.data.core.testing.ModelGraph
import dev.zacsweers.fieldspottr.data.core.testing.QueryConfig
import dev.zacsweers.fieldspottr.data.core.testing.QueryWorld
import dev.zacsweers.fieldspottr.data.core.testing.ScheduleExplorer
import dev.zacsweers.fieldspottr.data.core.testing.StartRow
import dev.zacsweers.fieldspottr.data.core.testing.queryActions
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.runTest

/**
 * Runs one query through every state of the fetch model in `lean/query_fetch.txt`.
 *
 * The Lean model in `data-core/lean/DataCore/QueryFetch.lean` lists, for small worlds, every state
 * a query can rest in and where each step leads. This test takes every step from every state on the
 * real query, through the steps of [QueryWorld], as [ModelGraph.follow] describes. After each step
 * the query must show what the model shows: the server's count, the stored count and whether it's
 * marked stale, the status, whether a save is in progress, each call's handle and which calls share
 * one, how many times the query called its fetch, how many follow-ups started, and the same steps
 * on offer.
 *
 * Each world runs on two dispatchers, and the model has one answer for both. On the test dispatcher
 * a resumed coroutine waits for the step to end. On the eager one it runs inside the call that
 * resumed it.
 *
 * A failure means the query and the model disagree after the printed steps. Either can be the wrong
 * one. `data-core/lean/DataCore/QueryFetchGraph.lean` builds the file. After a change to the model,
 * run `lake exe gen-schedules` in `data-core/lean` to write the file again.
 *
 * [QueryFetchSchedulesTest] runs every order of steps in the same worlds, without a model.
 */
class QueryFetchModelTest {
  private val file = ModelFile.read("/lean/query_fetch.txt")

  @Test fun `the query stays within the model on the test dispatcher`() = follow(eager = false)

  @Test fun `the query stays within the model on an eager dispatcher`() = follow(eager = true)

  @Test
  fun `the file reaches every case it names`() {
    file.assertComplete()
  }

  private fun follow(eager: Boolean) =
    runTest(timeout = 5.minutes) {
      for (graph in file.graphs) {
        val config =
          if (eager) {
            graph.config().eagerly()
          } else {
            graph.config()
          }
        val explorer =
          ScheduleExplorer(this, queryActions(config), closeWorld = QueryWorld::close) { scope ->
            QueryWorld(this, scope, config)
          }
        graph.follow(
          explorer,
          observe = QueryWorld::observe,
          offered = QueryWorld::enabled,
          checkStep = QueryWorld::checkStep,
          checkEnd = QueryWorld::checkEnd,
        )
      }
    }

  private fun ModelGraph.config(): QueryConfig =
    QueryConfig(
      start = StartRow.entries.first { it.letter.toString() == bound("start") },
      requests = bound("requests").toInt(),
      forces = bound("forces").toInt(),
      invalidates = bound("invalidates").toInt(),
      saves = bound("saves").toInt(),
      followed = bound("followed").toInt(),
      fails = bound("fails").toInt(),
      writeFails = bound("writeFails").toInt(),
      changes = bound("changes").toInt(),
      stops = bound("stops").toInt(),
      holdsReads = bound("holds").toBoolean(),
    )
}
