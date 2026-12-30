// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import dev.zacsweers.fieldspottr.data.core.testing.EntrySpec
import dev.zacsweers.fieldspottr.data.core.testing.OutboxRetryWorld
import dev.zacsweers.fieldspottr.data.core.testing.RetryConfig
import dev.zacsweers.fieldspottr.data.core.testing.ScheduleExplorer
import dev.zacsweers.fieldspottr.data.core.testing.retryActions
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/**
 * Every order of a few failed sends, backoffs, network drops, retries and discards of one plain
 * outbox, run on the real engine by a [ScheduleExplorer].
 *
 * An [OutboxRetryWorld] declares the steps, like "the request for entry 0 fails for now" or "time
 * passes up to the next deadline". After each step it checks the rules its KDoc lists through what
 * a caller can see. Those rules come from the README, the public KDoc and the owner's answers, so a
 * test that fails here means the engine and its documented behavior differ.
 *
 * The store never fails and the owner never stops here.
 */
class OutboxRetrySchedulesTest {
  @Test
  fun `a failed send waits out its backoff in every order`() = runTest {
    explore(
      RetryConfig(listOf(PLAIN), fails = 2, drops = 2),
      "a send failed and its entry waited",
      "the network dropped during a wait",
      "the network came back during a wait",
      "a deadline passed while the network was down",
      "the network dropped during a send",
      "the server took an entry while the network was down",
    )
  }

  @Test
  fun `an entry fails for good when it runs out of attempts or is rejected`() = runTest {
    explore(
      RetryConfig(listOf(PLAIN), maxAttempts = 2, fails = 2, rejects = 1),
      "an entry ran out of attempts",
      "the server rejected an entry",
    )
  }

  @Test
  fun `a backoff holds its line and a failed entry lets it go in every order`() = runTest {
    explore(
      RetryConfig(listOf(PLAIN, PLAIN), maxAttempts = 2, fails = 3, rejects = 1, drops = 1),
      "an entry waited behind a backoff",
      "an entry waited behind one that failed",
      "an entry ran out of attempts",
      "an entry waited while the network was down",
      "an entry was rejected while the network was down",
    )
  }

  @Test
  fun `two lines back off side by side in every order`() =
    runTest(timeout = 5.minutes) {
      explore(
        RetryConfig(listOf(PLAIN, EntrySpec(line = 1)), fails = 2, drops = 1, tick = 5.seconds),
        "time passed and a wait went on",
        "two lines waited with different deadlines",
        "one line sent while another waited",
      )
    }

  @Test
  fun `a wait is cut to the policy's longest wait in every order`() = runTest {
    explore(
      RetryConfig(listOf(PLAIN), maxDelay = 4.seconds, fails = 2, drops = 1),
      "a send failed and its entry waited",
      "a deadline passed while the network was down",
    )
  }

  @Test
  fun `a retry ends a wait in every order`() = runTest {
    explore(
      RetryConfig(listOf(PLAIN, PLAIN), fails = 2, drops = 1, retriesOfWaits = 2),
      "a retry ended a wait",
      "a retry ended a wait while the network was down",
      "an entry waited behind a backoff",
    )
  }

  @Test
  fun `a discard frees the line in every order`() =
    runTest(timeout = 5.minutes) {
      explore(
        RetryConfig(
          listOf(PLAIN, PLAIN, PLAIN),
          fails = 1,
          rejects = 1,
          discards = 2,
          discardsInFlight = 1,
        ),
        "an entry in a wait was discarded",
        "a waiting entry was discarded",
        "a failed entry was discarded",
        "a discard of an entry in flight was refused",
      )
    }

  @Test
  fun `a failed or waiting entry holds its reject key in every order`() = runTest {
    explore(
      RetryConfig(
        listOf(
          EntrySpec(rejectKey = "r"),
          EntrySpec(line = 1, rejectKey = "r"),
          EntrySpec(line = 2, rejectKey = "r"),
        ),
        fails = 1,
        rejects = 1,
        discards = 1,
        retriesOfWaits = 1,
      ),
      "a reject key turned a call away",
      "a failed entry held its reject key",
      "an entry in a wait held its reject key",
      "a reject key was free again",
    )
  }

  @Test
  fun `a superseding entry drops one in a wait and leaves a failed one in every order`() =
    runTest(timeout = 5.minutes) {
      explore(
        RetryConfig(
          listOf(SUPERSEDING, SUPERSEDING, SUPERSEDING),
          fails = 2,
          rejects = 1,
          drops = 1,
          discards = 1,
        ),
        "an entry in a wait was superseded",
        "a superseding entry arrived behind a failed one",
        "a superseding entry arrived behind one in flight",
        "a superseded entry in flight failed for now and waited",
        "a superseding entry was held back for the case left out of rule 17",
      )
    }

  @Test
  fun `a send that fails offline goes again on reconnect in every order`() = runTest {
    explore(
      RetryConfig(listOf(PLAIN, PLAIN), maxAttempts = 2, fails = 1, drops = 2, offlineFails = 2),
      "a send failed while the network was down",
      "an entry sent again after a failure made offline",
    )
  }

  @Test
  fun `a retried failed entry is applied again in every order`() = runTest {
    explore(
      RetryConfig(listOf(PLAIN, PLAIN), fails = 1, rejects = 2, retriesOfFailed = 2, discards = 1),
      "a failed entry was retried",
      "a retried entry failed again",
      "a failed entry was retried ahead of a waiting one",
      "a retried entry was sent",
    )
  }

  @Test
  fun `a retried entry goes ahead of the newer ones on its line in every order`() =
    runTest(timeout = 5.minutes) {
      explore(
        RetryConfig(listOf(PLAIN, PLAIN, PLAIN), rejects = 1, drops = 1, retriesOfFailed = 1),
        "a failed entry was retried while the network was down",
        "a failed entry was retried behind a newer one in flight",
        "a failed entry was retried with two newer ones behind it",
        "an entry was rejected while the network was down",
      )
    }

  @Test
  fun `a failed superseding entry can be retried in every order`() =
    runTest(timeout = 5.minutes) {
      explore(
        RetryConfig(
          listOf(SUPERSEDING, SUPERSEDING, SUPERSEDING),
          fails = 1,
          rejects = 1,
          drops = 1,
          retriesOfFailed = 1,
        ),
        "a failed superseding entry was retried",
        "a superseding entry was held back behind a retried one",
      )
    }

  private fun TestScope.explore(config: RetryConfig, vararg covers: String) {
    explorer(config, covers.associateWith { name -> { name in it.seen } }).explore().assertPassed()
  }

  private fun TestScope.explorer(
    config: RetryConfig,
    covers: Map<String, (OutboxRetryWorld) -> Boolean> = emptyMap(),
  ): ScheduleExplorer<OutboxRetryWorld> =
    ScheduleExplorer(
      test = this,
      actions = retryActions(config),
      afterStep = OutboxRetryWorld::checkStep,
      atEnd = OutboxRetryWorld::checkEnd,
      covers = covers,
    ) { scope ->
      OutboxRetryWorld(this, scope, config)
    }

  private companion object {
    val PLAIN = EntrySpec()
    val SUPERSEDING = EntrySpec(supersedes = true)
  }
}
