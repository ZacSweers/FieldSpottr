// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThanOrEqualTo
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.TestSend
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/** A caller's retry of a row that backs off beside a drain that sends the row again. */
class OutboxRetryClaimRaceTest {
  // Lincheck 4.0 can't rewrite the reader that every outbox handle starts, so the checker would try
  // no thread switch inside it. This one runs as rounds everywhere.
  @Test
  fun `a retry that read its row before another attempt keeps that attempt counted`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val send = TestSend<String>()
      val resent = CompletableDeferred<Unit>()
      send.failure = { payload, attempt ->
        if (attempt == 2) {
          val _ = resent.complete(Unit)
        }
        IllegalStateException("Busy $payload")
      }
      val time = SleepingClock(clock)
      val rows = SlowRequeue(inMemoryOutboxStore<String>(), resent)
      val sender =
        Changes.sender(store = rows, retry = RetryPolicy(maxAttempts = 10) { 1.hours }, send = send)
      val factory = DataScope.Factory(onFailure = failures, clock = time)
      val outbox = factory.create(scope, setOf(sender)).outbox(Changes)
      val first = outbox.enqueue("a")
      idle()
      assertThat(send.attempts("a")).isEqualTo(1)
      // The wait ends, and nothing drains the key until an actor does
      time.sleep()

      val _ = actor { outbox.retry(first.id) }
      // Behind the first row on its key, so the drain it starts sends that row again
      val _ = actor { outbox.enqueue("b") }

      after {
        assertThat(send.attempts("a")).isGreaterThanOrEqualTo(2)
        val row = CompletableDeferred<OutboxEntry<String>?>()
        val _ = scope.launch { row.complete(rows.entry(first.id).first()) }
        idle()
        assertThat(row.getCompleted()?.attempts).isEqualTo(send.attempts("a"))
        failures.assertNone()
      }
    }

  /**
   * [rows] where a retry of a waiting row reads it and then writes it only once [resent] completes,
   * so another attempt runs between the two.
   */
  @OptIn(DelicateDataLayerApi::class)
  private class SlowRequeue(
    private val rows: OutboxStore<String>,
    private val resent: CompletableDeferred<Unit>,
  ) : OutboxStore<String> by rows {
    override suspend fun update(entry: OutboxEntry<String>, expected: OutboxStatus): Boolean {
      // Only a retry writes a Queued row over a Queued one
      if (entry.status == OutboxStatus.Queued && expected == OutboxStatus.Queued) {
        resent.await()
        yield()
      }
      return rows.update(entry, expected)
    }
  }

  /** [clock], which [sleep] moves ahead past every backoff, like a device that slept. */
  @OptIn(ExperimentalAtomicApi::class)
  private class SleepingClock(private val clock: Clock) : Clock {
    private val hoursAhead = AtomicInt(0)

    fun sleep() {
      hoursAhead.store(2)
    }

    override fun now(): Instant = clock.now() + hoursAhead.load().hours
  }

  private companion object {
    val Changes = OutboxKey<String>("changes")
  }
}
