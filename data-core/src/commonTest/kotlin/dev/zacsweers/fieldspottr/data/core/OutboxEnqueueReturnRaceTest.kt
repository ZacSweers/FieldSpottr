// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isSameInstanceAs
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.TestSend
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.yield

/**
 * An enqueue whose insert returns while the drain that the watcher started already sends the row,
 * in any order of their threads.
 */
class OutboxEnqueueReturnRaceTest {
  // Lincheck 4.0 can't rewrite the reader that every outbox handle starts, so the checker would try
  // no thread switch inside it. This one runs as rounds everywhere.
  @Test
  fun `a handle succeeds when its row sends as the insert returns`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val send = TestSend<String>()
      val rows = InsertReturnsAsSendEnds(inMemoryOutboxStore<String>(), settleYields = 1)
      val factory = DataScope.Factory(onFailure = failures, clock = clock)
      val sender = Changes.sender(store = rows, send = send)
      val outbox = factory.create(scope, setOf(sender)).outbox(Changes)
      idle()

      val handle = actor { outbox.enqueue("a") }

      after {
        assertThat(handle.result.state.value).isEqualTo(OperationState.Succeeded)
        assertThat(handle.result.stored.state.value).isEqualTo(OperationState.Succeeded)
        // The enqueue starts a drain too, which leaves the row to the first one
        assertThat(send.attempts).containsExactly("a")
        failures.assertNone()
      }
    }

  // Runs as rounds for the same reason as the race above
  @Test
  fun `a handle carries the exception send threw when its row fails as the insert returns`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val rejection = PermanentFailure("Rejected")
      val send = TestSend<String>()
      send.failure = { _, _ -> rejection }
      val rows = InsertReturnsAsSendEnds(inMemoryOutboxStore<String>(), settleYields = 15)
      val factory = DataScope.Factory(onFailure = failures, clock = clock)
      val sender = Changes.sender(store = rows, send = send)
      val outbox = factory.create(scope, setOf(sender)).outbox(Changes, revert = send::revert)
      idle()

      val handle = actor { outbox.enqueue("a") }

      after {
        val state = handle.result.state.value
        assertThat(state).isInstanceOf<OperationState.Failed>()
        assertThat((state as OperationState.Failed).cause).isSameInstanceAs(rejection)
        assertThat(handle.result.stored.state.value).isEqualTo(OperationState.Succeeded)
        assertThat(send.attempts).containsExactly("a")
        assertThat(send.reverted).containsExactly("a")
        assertThat(failures.assertSingle<PermanentFailure>()).isSameInstanceAs(rejection)
      }
    }

  /**
   * [rows] whose insert stores its row at once and returns once the drain wrote how the row's send
   * ended. The drain settles the row's handles [settleYields] yields after that write, so with more
   * of them the new handle more often reads the row first.
   */
  @OptIn(DelicateDataLayerApi::class)
  private class InsertReturnsAsSendEnds(
    private val rows: OutboxStore<String>,
    private val settleYields: Int,
  ) : OutboxStore<String> by rows {
    private val ended = CompletableDeferred<Unit>()

    override suspend fun insert(id: EntryId, key: String, payload: String, rejectKey: String?) {
      rows.insert(id, key, payload, rejectKey)
      ended.await()
    }

    override suspend fun update(entry: OutboxEntry<String>, expected: OutboxStatus): Boolean {
      val wrote = rows.update(entry, expected)
      if (expected == OutboxStatus.Sending) {
        val _ = ended.complete(Unit)
        repeat(settleYields) { yield() }
      }
      return wrote
    }
  }

  private companion object {
    val Changes = OutboxKey<String>("changes")
  }
}
