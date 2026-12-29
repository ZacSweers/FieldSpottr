// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import dev.zacsweers.fieldspottr.data.core.testing.RaceLog
import dev.zacsweers.fieldspottr.data.core.testing.RaceScope
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.TestSend
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/** An owner that stops as it enqueues a change, in any order of their threads. */
class OutboxOwnerStopEnqueueRaceTest {
  // Lincheck 4.0 can't rewrite the reader that every outbox handle starts, so the checker would try
  // no thread switch inside it. This one runs as rounds everywhere.
  @Test
  fun `a change is applied exactly when its row is stored for the next owner`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val send = TestSend<String>()
      // Offline, so a stored row waits for the next owner
      val online = MutableStateFlow(false)
      val rows = SlowInserts(inMemoryOutboxStore<String>())
      val factory = DataScope.Factory(onFailure = failures, online = online, clock = clock)
      val senders = setOf(Changes.sender(store = rows, send = send))
      val applied = RaceLog<String>()
      val owner = CoroutineScope(scope.coroutineContext + Job(scope.coroutineContext.job))
      val outbox =
        factory
          .create(owner, senders)
          .outbox(
            Changes,
            apply = { payload, _ ->
              applied.add(payload)
              // Where a stop would cut off an apply that it can cancel
              repeat(5) { yield() }
            },
            revert = send::revert,
          )
      idle()

      val enqueuing = CompletableDeferred<Unit>()
      val handle = actor {
        val _ = enqueuing.complete(Unit)
        outbox.enqueue("a")
      }
      val _ = actor {
        enqueuing.await()
        // Lets the enqueue's command start first in some rounds. In the others the stop comes
        // first.
        repeat(3) { yield() }
        owner.cancel()
      }

      after {
        val stored = storedPayloads(rows)
        assertThat(applied.all).isEqualTo(stored)
        assertThat(send.reverted).isEmpty()
        val milestone =
          if (stored.isEmpty()) {
            OperationState.Cancelled
          } else {
            OperationState.Succeeded
          }
        assertThat(handle.result.stored.state.value).isEqualTo(milestone)
        assertThat(handle.result.state.value).isEqualTo(OperationState.Cancelled)
        assertThat(send.attempts).isEmpty()

        online.value = true
        val _ = factory.create(scope, senders)
        idle()
        assertThat(send.sent).isEqualTo(stored)
        failures.assertNone()
      }
    }

  /** [rows] whose inserts give an owner's stop time to land before they write. */
  @OptIn(DelicateDataLayerApi::class)
  private class SlowInserts(private val rows: OutboxStore<String>) : OutboxStore<String> by rows {
    override suspend fun insert(id: EntryId, key: String, payload: String, rejectKey: String?) {
      repeat(5) { yield() }
      rows.insert(id, key, payload, rejectKey)
    }
  }

  /** The payloads of the rows that wait in [rows]. */
  private fun RaceScope.storedPayloads(rows: OutboxStore<String>): List<String> {
    val read = CompletableDeferred<List<String>>()
    val _ = scope.launch { read.complete(rows.entries().first().map { it.payload }) }
    idle()
    return read.getCompleted()
  }

  private companion object {
    val Changes = OutboxKey<String>("changes")
  }
}
