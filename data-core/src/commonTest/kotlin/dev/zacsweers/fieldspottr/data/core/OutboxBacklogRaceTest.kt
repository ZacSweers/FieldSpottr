// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.isEqualTo
import dev.zacsweers.fieldspottr.data.core.OutboxBacklog.BackingOff
import dev.zacsweers.fieldspottr.data.core.OutboxBacklog.Empty
import dev.zacsweers.fieldspottr.data.core.OutboxBacklog.Ready
import dev.zacsweers.fieldspottr.data.core.impl.BacklogReport
import dev.zacsweers.fieldspottr.data.core.impl.RealDataScopeFactory
import dev.zacsweers.fieldspottr.data.core.testing.RaceScope
import dev.zacsweers.fieldspottr.data.core.testing.RecordingOutboxScheduler
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.test.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/** The factory's backlog while its outboxes report and end, in any order of their threads. */
class OutboxBacklogRaceTest {
  // The model-checked races call the factory's `track` themselves, as each outbox does when it's
  // built. They call it inside the actors, because the factory keys its reports by object identity,
  // and Lincheck gives an object another identity hash code there than in the scenario block.

  @Test
  fun `two outboxes that start and report at once leave the backlog at the earliest backoff`() =
    raceTest {
      val failures = TestFailures()
      val scheduler = RecordingOutboxScheduler()
      val factory = factory(failures, scheduler)
      val soon = backoff(5.milliseconds)
      val later = backoff(20.milliseconds)

      val _ = actor { factory.track(scope)(report(soon)) }
      val _ = actor { factory.track(scope)(report(later)) }

      after {
        assertThat(currentBacklog(factory)).isEqualTo(soon)
        assertThat(scheduler.calls.last()).isEqualTo(soon)
        failures.assertNone()
      }
    }

  @Test
  fun `an outbox that ends as another reports leaves the backlog at that report`() = raceTest {
    val failures = TestFailures()
    val scheduler = RecordingOutboxScheduler()
    val factory = factory(failures, scheduler)
    val owner = childScope()
    val backoff = backoff(5.milliseconds)

    val _ = actor {
      factory.track(owner)(report(Ready))
      owner.cancel()
    }
    val _ = actor { factory.track(scope)(report(backoff)) }

    after {
      assertThat(currentBacklog(factory)).isEqualTo(backoff)
      assertThat(scheduler.calls.last()).isEqualTo(backoff)
      failures.assertNone()
    }
  }

  @Test
  fun `a report is in the backlog once its call returns while another outbox reports`() = raceTest {
    val failures = TestFailures()
    val factory = factory(failures)

    val _ = actor { factory.track(scope)(report(Empty)) }
    val seen = actor {
      factory.track(scope)(report(Ready))
      // Nothing takes the Ready back before this read, whatever the other outbox does meanwhile
      factory.backlog.first()
    }

    after {
      assertThat(seen.result).isEqualTo(Ready)
      failures.assertNone()
    }
  }

  // A whole outbox takes minutes under the model checker, so this one runs as rounds everywhere
  @Test
  fun `an outbox whose scope ends as it takes a row leaves the backlog empty`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      // Offline, so the row can't send and only the end of the scope can empty the backlog
      val factory = factory(failures, online = false)
      val owner = childScope()
      val outbox = factory.create(owner, setOf(Changes.sender { _, _ -> })).outbox(Changes)
      // A row that waits before the race, which shows that this outbox reports to the factory
      val _ = outbox.enqueue("a")
      idle()
      assertThat(currentBacklog(factory)).isEqualTo(Ready)

      val _ = actor { outbox.enqueue("b") }
      val _ = actor { owner.cancel() }

      after {
        assertThat(currentBacklog(factory)).isEqualTo(Empty)
        failures.assertNone()
      }
    }

  private fun RaceScope.factory(
    failures: TestFailures,
    scheduler: OutboxScheduler = OutboxScheduler.None,
    online: Boolean = true,
  ): RealDataScopeFactory =
    DataScope.Factory(
      onFailure = failures,
      online = MutableStateFlow(online),
      scheduler = scheduler,
      clock = clock,
    ) as RealDataScopeFactory

  /**
   * A backoff that ends [wait] from now. Lincheck makes each `delay` return at once, so a backlog
   * that waits for the deadline reads the clock until it gets there, a millisecond per read. Keep
   * [wait] short, or that loop looks like a hang. It's still ahead when [currentBacklog] reads.
   */
  private fun RaceScope.backoff(wait: Duration) = BackingOff(clock.now() + wait)

  /** What an outbox reports from a list it read before any command wrote a row. */
  private fun report(backlog: OutboxBacklog) = BacklogReport(backlog, writes = 0)

  /** A scope that a race can end on its own, and that ends with the race at the latest. */
  private fun RaceScope.childScope(): CoroutineScope =
    CoroutineScope(scope.coroutineContext + Job(scope.coroutineContext.job))

  /**
   * What a new collector of the factory's backlog sees first, or null when it sees nothing, as when
   * the factory still waits for an outbox to report.
   */
  private fun RaceScope.currentBacklog(factory: DataScope.Factory): OutboxBacklog? {
    val seen = CompletableDeferred<OutboxBacklog>()
    val _ = scope.launch { seen.complete(factory.backlog.first()) }
    idle()
    return if (seen.isCompleted) {
      seen.getCompleted()
    } else {
      null
    }
  }

  private companion object {
    val Changes = OutboxKey<String>("changes")
  }
}
