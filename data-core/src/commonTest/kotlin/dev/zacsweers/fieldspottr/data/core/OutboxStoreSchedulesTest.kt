// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import dev.zacsweers.fieldspottr.data.core.testing.OutboxStoreWorld
import dev.zacsweers.fieldspottr.data.core.testing.ScheduleExplorer
import dev.zacsweers.fieldspottr.data.core.testing.StoreConfig
import dev.zacsweers.fieldspottr.data.core.testing.storeActions
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/**
 * Every order of a few store failures, owner stops and restarts of one plain outbox, run on the
 * real engine by a [ScheduleExplorer].
 *
 * An [OutboxStoreWorld] declares the steps, like "the store fails to write the retry delay" or "a
 * new owner starts with no handle". After each step it checks the rules its KDoc lists through what
 * a caller can see. Those rules come from the README and the public KDoc, so a test that fails here
 * means the engine and its documented behavior differ.
 *
 * [OutboxRetrySchedulesTest] covers failed sends with a store that works and an owner that stays.
 */
class OutboxStoreSchedulesTest {
  @Test
  fun `an insert that throws stores nothing in every order`() = runTest {
    explore(StoreConfig(entries = 3, rejects = 1, lostInserts = 1), "an insert failed")
  }

  @Test
  fun `an apply that throws stores nothing in every order`() = runTest {
    explore(StoreConfig(entries = 3, rejects = 1, lostApplies = 1), "an apply threw")
  }

  @Test
  fun `a retry delay the store fails to write still holds in every order`() = runTest {
    explore(
      StoreConfig(entries = 2, maxAttempts = 3, fails = 3, rejects = 1, lostWaits = 2),
      "a retry delay couldn't be written",
      "an entry sent again after a retry delay that couldn't be written",
      "an entry ran out of attempts",
    )
  }

  @Test
  fun `a commit that fails sends nothing again in every order`() =
    runTest(timeout = 5.minutes) {
      explore(
        StoreConfig(entries = 3, lostCommits = 1, stops = 2),
        "a commit couldn't be written",
        "an entry was sent in the instant a commit before it failed",
        "time passed after a commit failed",
        "an entry was sent while a commit before it had failed",
      )
    }

  @Test
  fun `a stop leaves the stored entries to the next owner in every order`() =
    runTest(timeout = 5.minutes) {
      explore(
        StoreConfig(entries = 3, stops = 2),
        "the owner stopped during a send",
        "a stop cancelled a handle",
        "an entry that a stop cut off sent again",
        "an entry sent with no handle attached",
        "a handle attached with a commit owed",
        "a later owner took a new entry",
        "an attach was held back for the case left out of rule 39",
      )
    }

  @Test
  fun `a stored backoff outlives a restart in every order`() = runTest {
    explore(
      StoreConfig(entries = 2, fails = 2, stops = 2),
      "the owner stopped during a wait",
      "an owner started during a stored wait",
      "an owner started after a stored wait ended",
      "a stored wait ended while no owner ran",
    )
  }

  @Test
  fun `a new owner keeps the rest of a stored backoff in every order`() = runTest {
    explore(
      StoreConfig(entries = 1, tick = 4.seconds, fails = 2, stops = 2),
      "a tick stopped in the middle of a wait",
      "an owner started partway through a stored wait",
      "an owner started after a stored wait ended",
    )
  }

  @Test
  fun `an entry that fails with no handle is reverted once one attaches in every order`() =
    runTest(timeout = 5.minutes) {
      explore(
        StoreConfig(entries = 3, fails = 1, rejects = 2, stops = 1),
        "an entry failed with no handle attached",
        "a handle attached with a revert owed",
        "a handle attached with two reverts owed",
        "a handle attached with a revert and a commit owed",
      )
    }

  @Test
  fun `retry and discard reach a failed entry on a later owner in every order`() =
    runTest(timeout = 5.minutes) {
      explore(
        StoreConfig(entries = 2, fails = 1, rejects = 2, stops = 1, retries = 2, discards = 1),
        "a failed entry was retried on a later owner",
        "a failed entry was discarded on a later owner",
        "a retried entry was sent",
        "a retried entry failed again",
      )
    }

  @Test
  fun `retry and discard on a later owner only in every order`() = runTest {
    explore(
      StoreConfig(
        entries = 2,
        rejects = 2,
        stops = 1,
        retries = 1,
        discards = 1,
        callsOnLaterOwnerOnly = true,
      ),
      "a failed entry was retried on a later owner",
      "a failed entry was discarded on a later owner",
      "a retried entry was sent",
    )
  }

  @Test
  fun `a later owner's handle reattaches by id in every order`() =
    runTest(timeout = 5.minutes) {
      explore(
        StoreConfig(entries = 2, rejects = 1, lostInserts = 1, stops = 1, reattaches = 2),
        "a handle reattached to an entry that wasn't sent yet",
        "a handle reattached to a failed entry",
        "a handle reattached to an entry that failed under the same owner",
        "a handle reattached to an id that was never stored",
      )
    }

  @Test
  fun `the next handle finishes a commit that failed in every order`() =
    runTest(timeout = 5.minutes) {
      explore(
        StoreConfig(entries = 1, lostCommits = 1, stops = 2),
        "the owner stopped in the instant a commit failed",
        "the owner stopped after a failed commit may have run again",
        "a handle attached after a commit had failed",
      )
    }

  private fun TestScope.explore(config: StoreConfig, vararg covers: String) {
    ScheduleExplorer(
        test = this,
        actions = storeActions(config),
        afterStep = OutboxStoreWorld::checkStep,
        atEnd = OutboxStoreWorld::checkEnd,
        covers = covers.associateWith { name -> { name in it.seen } },
      ) { scope ->
        OutboxStoreWorld(this, scope, config)
      }
      .explore()
      .assertPassed()
  }
}
