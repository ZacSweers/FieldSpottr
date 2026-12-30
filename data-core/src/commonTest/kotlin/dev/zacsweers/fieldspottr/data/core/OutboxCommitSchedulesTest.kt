// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import dev.zacsweers.fieldspottr.data.core.testing.CommitConfig
import dev.zacsweers.fieldspottr.data.core.testing.OutboxCommitWorld
import dev.zacsweers.fieldspottr.data.core.testing.ScheduleExplorer
import dev.zacsweers.fieldspottr.data.core.testing.commitActions
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/**
 * Every order of a few commits that fail, owner stops and restarts of one optimistic store, run on
 * the real engine by a [ScheduleExplorer].
 *
 * An [OutboxCommitWorld] declares the steps, like "the server takes the change and the base's write
 * throws". After each step it checks the rules its KDoc lists through what a caller can see: the
 * base store, the visible value, `pending`, the handles, the requests the server got, the failure
 * handlers and the listener. Those rules come from the README and the public KDoc, so a test that
 * fails here means the engine and its documented behavior differ.
 *
 * [OutboxStoreSchedulesTest] covers a plain outbox over a store that fails a write.
 */
class OutboxCommitSchedulesTest {
  @Test
  fun `a commit that fails runs again and sends nothing in every order`() = runTest {
    explore(
      CommitConfig(entries = 2, lostCommits = 1),
      "a commit failed to write the base",
      "the server took a change in the instant a commit before it failed",
      "time passed after a commit failed",
      "the server took a change while a commit before it had failed",
    )
  }

  @Test
  fun `a rejected change stops showing beside a commit that fails in every order`() = runTest {
    explore(
      CommitConfig(entries = 3, rejects = 1, lostCommits = 1),
      "a commit failed to write the base",
      "the server rejected a change",
    )
  }

  @Test
  fun `a retry of a change whose commit failed sends nothing in every order`() = runTest {
    explore(
      CommitConfig(entries = 2, lostCommits = 1, retries = 1),
      "a change whose commit failed was retried",
    )
  }

  @Test
  fun `a new owner's store commits what the last one left in every order`() =
    runTest(timeout = 5.minutes) {
      explore(
        CommitConfig(entries = 2, lostCommits = 1, stops = 2),
        "the owner stopped during a send",
        "a change that a stop cut off sent again",
        "the server took a change with no store attached",
        "a store attached with a commit owed",
        "a store attached with a change still to send",
        "the owner stopped in the instant a commit failed",
        "the owner stopped after a failed commit may have run again",
        "a later owner took a new change",
        "a new owner's commit failed to write the base",
        "a store committed a change that an earlier owner made",
        "a later owner's store was attached when the server took an earlier owner's change",
      )
    }

  private fun TestScope.explore(config: CommitConfig, vararg covers: String) {
    ScheduleExplorer(
        test = this,
        actions = commitActions(config),
        afterStep = OutboxCommitWorld::checkStep,
        atEnd = OutboxCommitWorld::checkEnd,
        covers = covers.associateWith { name -> { name in it.seen } },
      ) { scope ->
        OutboxCommitWorld(this, scope, config)
      }
      .explore()
      .assertPassed()
  }
}
