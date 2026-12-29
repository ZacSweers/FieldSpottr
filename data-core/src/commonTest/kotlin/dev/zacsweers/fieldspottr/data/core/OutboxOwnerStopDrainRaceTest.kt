// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import dev.zacsweers.fieldspottr.data.core.testing.RaceLog
import dev.zacsweers.fieldspottr.data.core.testing.RaceScope
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.insertNew
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/**
 * An owner that stops as its send ends, in any order of their threads. A second owner then takes
 * over the rows. A send that throws as its owner stops may run again there, so nothing here counts
 * attempts.
 */
class OutboxOwnerStopDrainRaceTest {
  // Lincheck 4.0 can't rewrite the reader that every outbox handle starts, so the checker would try
  // no thread switch inside it. This one runs as rounds everywhere.
  @Test
  fun `a send that succeeds as its owner stops never runs again`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val sent = RaceLog<String>()
      val answer = CompletableDeferred<Unit>()
      val succeeding = CompletableDeferred<Unit>()
      val rows = SlowUpdates(inMemoryOutboxStore<String>())
      val sender =
        Changes.sender(store = rows) { payload, _ ->
          // A stop that lands here cancels the send before the server has the change
          answer.await()
          yield()
          sent.add(payload)
          val _ = succeeding.complete(Unit)
        }
      val factory = DataScope.Factory(onFailure = failures, clock = clock)
      val owner = childScope()
      val _ = scope.launch {
        rows.insertNew("k", "a")
        rows.insertNew("k", "b")
      }
      idle()
      // With no handle, only the write of the send's end is safe from the stop. A handle's commit
      // has a guard of its own around that write.
      val _ = factory.create(owner, setOf(sender))
      idle()

      val _ = actor { answer.complete(Unit) }
      val _ = actor {
        succeeding.await()
        owner.cancel()
      }

      after {
        val _ = factory.create(scope, setOf(sender)).outbox(Changes)
        idle()
        assertThat(sent.all).containsExactly("a", "b")
        assertThat(waiting(rows)).isEmpty()
        failures.assertNone()
      }
    }

  // Runs as rounds for the same reason as the race above
  @Test
  fun `a change whose row fails as its owner stops is reverted once`() =
    raceTest(modelChecked = false) {
      val reverted = RaceLog<String>()
      val failing = CompletableDeferred<Unit>()
      val rows = SlowUpdates(inMemoryOutboxStore<String>())
      val sender =
        Changes.sender(store = rows) { payload, _ ->
          val _ = failing.complete(Unit)
          throw PermanentFailure("Rejected $payload")
        }
      val revert: suspend (String, EntryId) -> Unit = { payload, _ ->
        // Where a stop would cut off a revert that it can cancel
        yield()
        reverted.add(payload)
      }
      val factory = DataScope.Factory(onFailure = TestFailures(), clock = clock)
      val owner = childScope()
      val outbox = factory.create(owner, setOf(sender)).outbox(Changes, revert = revert)
      idle()

      val _ = actor { outbox.enqueue("a") }
      val _ = actor {
        failing.await()
        owner.cancel()
      }

      after {
        val _ = factory.create(scope, setOf(sender)).outbox(Changes, revert = revert)
        idle()
        assertThat(reverted.all).containsExactly("a")
      }
    }

  /** A scope that a race can end on its own, and that ends with the race at the latest. */
  private fun RaceScope.childScope(): CoroutineScope =
    CoroutineScope(scope.coroutineContext + Job(scope.coroutineContext.job))

  /** The payloads of the rows that are neither sent nor discarded in [rows]. */
  private fun RaceScope.waiting(rows: OutboxStore<String>): List<String> {
    val read = CompletableDeferred<List<String>>()
    val _ = scope.launch {
      read.complete(rows.entries().first().map { it.payload })
    }
    idle()
    return read.getCompleted()
  }

  /** [rows] whose updates give an owner's stop time to land before and after they write. */
  @OptIn(DelicateDataLayerApi::class)
  private class SlowUpdates(private val rows: OutboxStore<String>) : OutboxStore<String> by rows {
    override suspend fun update(entry: OutboxEntry<String>, expected: OutboxStatus): Boolean {
      yield()
      val wrote = rows.update(entry, expected)
      yield()
      return wrote
    }
  }

  private companion object {
    val Changes = OutboxKey<String>("changes")
  }
}
