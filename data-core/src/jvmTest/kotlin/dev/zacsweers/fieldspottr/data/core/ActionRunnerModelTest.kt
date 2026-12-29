// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import dev.zacsweers.fieldspottr.data.core.testing.Dispatch
import dev.zacsweers.fieldspottr.data.core.testing.ModelFile
import dev.zacsweers.fieldspottr.data.core.testing.ModelGraph
import dev.zacsweers.fieldspottr.data.core.testing.RunnerConfig
import dev.zacsweers.fieldspottr.data.core.testing.RunnerWorld
import dev.zacsweers.fieldspottr.data.core.testing.ScheduleExplorer
import dev.zacsweers.fieldspottr.data.core.testing.runnerActions
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.runTest

/**
 * Runs the action runner through every state of the runner model in `lean/runner.txt`.
 *
 * The Lean model in `data-core/lean/DataCore/Runner.lean` lists, for small worlds, every state a
 * runner can rest in and where each step leads. This test takes every step from every state on the
 * real runner, through the steps of [RunnerWorld], as [ModelGraph.follow] describes. After each
 * step the runner must show what the model shows: each call's handle, which calls joined a command,
 * the order the blocks started in, the keys held, the failures reported, and the same steps on
 * offer.
 *
 * Each world runs on two dispatchers, and the model has one answer for both. On the test dispatcher
 * a resumed coroutine waits for the step to end. On the inline one it runs inside the call that
 * resumed it.
 *
 * A failure means the runner and the model disagree after the printed steps. Either can be the
 * wrong one. `data-core/lean/DataCore/RunnerGraph.lean` builds the file. After a change to the
 * model, run `lake exe gen-schedules` in `data-core/lean` to write the file again.
 *
 * [ActionRunnerSchedulesTest] runs every order of steps in the same worlds, without a model.
 */
class ActionRunnerModelTest {
  private val file = ModelFile.read("/lean/runner.txt")

  @Test fun `the runner stays within the model on the test dispatcher`() = follow(Dispatch.Queued)

  @Test fun `the runner stays within the model on an inline dispatcher`() = follow(Dispatch.Inline)

  @Test
  fun `the file reaches every case it names`() {
    file.assertComplete()
  }

  private fun follow(dispatch: Dispatch) =
    runTest(timeout = 5.minutes) {
      for (graph in file.graphs) {
        val config = graph.config().on(dispatch)
        val explorer =
          ScheduleExplorer(this, runnerActions(config), closeWorld = RunnerWorld::close) { scope ->
            RunnerWorld(this, scope, config)
          }
        graph.follow(
          explorer,
          observe = RunnerWorld::observe,
          offered = RunnerWorld::enabled,
          checkStep = RunnerWorld::checkStep,
          checkEnd = RunnerWorld::checkEnd,
        )
      }
    }

  private fun ModelGraph.config(): RunnerConfig =
    RunnerConfig(
      commands = bound("commands"),
      fails = bound("fails").toInt(),
      cancels = bound("cancels").toInt(),
      stops = bound("stops").toInt(),
    )
}
