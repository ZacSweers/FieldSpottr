// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import dev.zacsweers.fieldspottr.data.core.testing.CommitConfig
import dev.zacsweers.fieldspottr.data.core.testing.ModelFile
import dev.zacsweers.fieldspottr.data.core.testing.ModelGraph
import dev.zacsweers.fieldspottr.data.core.testing.OutboxCommitWorld
import dev.zacsweers.fieldspottr.data.core.testing.ScheduleExplorer
import dev.zacsweers.fieldspottr.data.core.testing.commitActions
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest

/**
 * Runs the engine through every state of the outbox commit model in `lean/outbox_commit.txt`.
 *
 * The Lean model in `data-core/lean/DataCore/OutboxCommit.lean` states what a caller of an
 * optimistic store can rely on between the server taking a change and the store writing it into the
 * base, also when that write throws or the owner stops first. It lists every state those rules
 * allow in small worlds. Its rules come from the README and the public KDoc, with no copy of the
 * engine. This test takes every step from every state on the real engine, through the steps of
 * [OutboxCommitWorld], as [ModelGraph.follow] describes. After each step the engine must show what
 * the rules say: the owner, what the base holds, what the store shows, what `pending` lists, the
 * requests the server got, the commit reports, the handles, and the same steps on offer.
 *
 * A failure means the engine and the rules disagree after the printed steps. Change a rule only
 * with the owner's word. `data-core/lean/DataCore/OutboxCommitGraph.lean` builds the file. After a
 * change to the model, run `lake exe gen-schedules` in `data-core/lean` to write the file again.
 *
 * [OutboxCommitSchedulesTest] runs every order of steps in the same kind of world without a model.
 */
class OutboxCommitModelTest {
  private val file = ModelFile.read("/lean/outbox_commit.txt")

  @Test
  fun `the engine stays within the rules in every world`() =
    runTest(timeout = 10.minutes) {
      for (graph in file.graphs) {
        val config = graph.config()
        val explorer =
          ScheduleExplorer(this, commitActions(config)) { scope ->
            OutboxCommitWorld(this, scope, config)
          }
        graph.follow(
          explorer,
          observe = OutboxCommitWorld::observe,
          offered = OutboxCommitWorld::enabled,
          checkStep = OutboxCommitWorld::checkStep,
          checkEnd = OutboxCommitWorld::checkEnd,
        )
      }
    }

  @Test
  fun `the file reaches every case it names`() {
    file.assertComplete()
  }

  private fun ModelGraph.config(): CommitConfig =
    CommitConfig(
      entries = bound("entries").toInt(),
      tick = bound("tick").toInt().seconds,
      rejects = bound("rejects").toInt(),
      lostCommits = bound("lostCommits").toInt(),
      stops = bound("stops").toInt(),
      retries = bound("retries").toInt(),
    )
}
