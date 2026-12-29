// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isLessThanOrEqualTo
import assertk.assertions.isTrue
import dev.zacsweers.fieldspottr.data.core.testing.RaceLog
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.TestSend
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.yield

/**
 * Calls that take one reject key while its holder is stored, sends or fails, in any order of their
 * threads.
 */
class OutboxRejectKeyRaceTest {
  // Lincheck 4.0 can't rewrite the reader that every outbox handle starts, so the checker would try
  // no thread switch inside it. This one runs as rounds everywhere.
  @Test
  fun `of two calls with one reject key on two lines one is stored and one changes nothing`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val send = TestSend<String>()
      val applied = RaceLog<String>()
      val outbox =
        DataScope.Factory(onFailure = failures, online = MutableStateFlow(false), clock = clock)
          .create(scope, setOf(Changes.sender(send = send)))
          .outbox(
            Changes,
            // Runs between the call's check of the stored rows and its insert
            apply = { payload, _ ->
              applied.add(payload)
              yield()
            },
            revert = send::revert,
          )

      val a = actor { outbox.enqueue("a", key = "x", rejectKey = "k") }
      val b = actor { outbox.enqueue("b", key = "y", rejectKey = "k") }

      after {
        val calls = mapOf("a" to a.result, "b" to b.result)
        val stored = calls.filterValues { it.stored.state.value == OperationState.Succeeded }
        assertThat(stored.keys).hasSize(1)
        (calls - stored.keys).values.forEach { it.assertRejected("k") }
        assertThat(applied.all).containsExactly(stored.keys.single())

        // The stored one waits for the network and still holds the key
        val late = outbox.enqueue("late", key = "z", rejectKey = "k")
        idle()
        late.assertRejected("k")
        assertThat(applied.all).containsExactly(stored.keys.single())
        assertThat(send.reverted).isEmpty()
        failures.assertNone()
      }
    }

  // Runs as rounds for the same reason as the race above
  @Test
  fun `a reject key passes from a sent holder to one call and stays with a failed holder`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val send = TestSend<String>()
      // The new holder of a key never ends, so it keeps the key once it has it
      listOf("sends", "fails", "a", "b", "late").forEach(send::hold)
      send.failure = { payload, _ ->
        if (payload == "fails") {
          PermanentFailure("Rejected")
        } else {
          null
        }
      }
      val rows = CueingRows(inMemoryOutboxStore<String>())
      // Each payload applied, and whether the server had taken the first holder by then
      val applied = RaceLog<Pair<String, Boolean>>()
      val outbox =
        DataScope.Factory(onFailure = failures, clock = clock)
          .create(scope, setOf(Changes.sender(store = rows, send = send)))
          .outbox(
            Changes,
            apply = { payload, _ ->
              applied.add(payload to ("sends" in send.sent))
              yield()
            },
          )
      outbox.enqueue("sends", key = "sends", rejectKey = "k")
      outbox.enqueue("fails", key = "fails", rejectKey = "other")
      idle()
      assertThat(send.attempts).hasSize(2)

      val _ = actor {
        send.release("sends")
        send.release("fails")
      }
      val a = actor {
        rows.sending.await()
        outbox.enqueue("a", key = "x", rejectKey = "k")
      }
      val b = actor {
        rows.sending.await()
        outbox.enqueue("b", key = "y", rejectKey = "k")
      }
      val c = actor { outbox.enqueue("c", key = "z", rejectKey = "other") }

      after {
        // The failed holder keeps its key all along
        c.result.assertRejected("other")

        val calls = listOf(a.result, b.result)
        val stored = calls.filter { it.stored.state.value == OperationState.Succeeded }
        assertThat(stored.size).isLessThanOrEqualTo(1)
        (calls - stored.toSet()).forEach { it.assertRejected("k") }

        // The key is free exactly when neither call got it
        val late = outbox.enqueue("late", key = "z", rejectKey = "k")
        idle()
        if (stored.isEmpty()) {
          assertThat(late.stored.state.value).isEqualTo(OperationState.Succeeded)
        } else {
          late.assertRejected("k")
        }
        // The two first holders and one new one. That one came after the server took the first.
        assertThat(applied.all).hasSize(3)
        assertThat(applied.all.last().second).isTrue()
        failures.assertSingle<PermanentFailure>()
      }
    }

  /** Fails unless this call was refused for [key], on the handle and on its stored milestone. */
  private fun OutboxOperation.assertRejected(key: String) {
    for (state in listOf(state.value, stored.state.value)) {
      val cause = (state as? OperationState.Failed)?.cause
      assertThat((cause as? CommandRejectedException)?.key).isEqualTo(key)
    }
  }

  /** Rows that say when a sent row is about to be marked Sent, which frees its reject key. */
  @OptIn(DelicateDataLayerApi::class)
  private class CueingRows<E>(private val rows: OutboxStore<E>) : OutboxStore<E> by rows {
    val sending = CompletableDeferred<Unit>()

    override suspend fun update(entry: OutboxEntry<E>, expected: OutboxStatus): Boolean {
      if (entry.status == OutboxStatus.Sent) {
        val _ = sending.complete(Unit)
        yield()
      }
      return rows.update(entry, expected)
    }
  }

  private companion object {
    val Changes = OutboxKey<String>("changes")
  }
}
