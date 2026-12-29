// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import dev.zacsweers.fieldspottr.data.core.impl.keysSuperseding
import dev.zacsweers.fieldspottr.data.core.impl.rowsFollowed
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.TestSend
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.yield

/**
 * A superseding entry stored while the outbox's drain works on the same line, in any order of their
 * threads.
 */
@OptIn(ExperimentalAtomicApi::class)
class OutboxSupersedeRaceTest {
  // Lincheck 4.0 can't rewrite the reader that every outbox handle starts, so the checker would try
  // no thread switch inside it. This one runs as rounds everywhere.
  @Test
  fun `an entry superseded as the drain claims it is sent once or reverted once`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val own = TestFailures()
      val send = TestSend<String>()
      send.hold("x")
      val rows = SlowRows(inMemoryOutboxStore<String>())
      val outbox =
        DataScope.Factory(onFailure = failures, clock = clock)
          .create(scope, setOf(Changes.sender(store = rows, send = send)))
          .outbox(Changes, revert = send::revert, onFailure = own)
      val x = outbox.enqueue("x", OutboxOrdering.Keyed("k"))
      idle()
      // Waits behind x, so the drain claims it right after x sent
      val a = outbox.enqueue("a", Superseding)
      idle()
      assertThat(send.attempts).containsExactly("x")

      val _ = actor { send.release("x") }
      val b = actor { outbox.enqueue("b", Superseding) }
      val discard = actor {
        // As b's own discard of a begins, so either of the two can come first
        rows.stored.await()
        outbox.discard(a.id).await()
      }

      after {
        assertThat(x.state.value).isEqualTo(OperationState.Succeeded)
        assertThat(b.result.state.value).isEqualTo(OperationState.Succeeded)
        if ("a" in send.attempts) {
          assertThat(send.sent).containsExactly("x", "a", "b")
          assertThat(send.reverted).isEmpty()
          assertThat(a.state.value).isEqualTo(OperationState.Succeeded)
          // The caller asked too late, and only the caller hears of that
          assertThat(discard.result).isInstanceOf<OperationState.Failed>()
        } else {
          assertThat(send.sent).containsExactly("x", "b")
          assertThat(send.reverted).containsExactly("a")
          assertThat(a.state.value).isEqualTo(OperationState.Cancelled)
        }
        if (discard.result is OperationState.Failed) {
          own.assertSingle<IllegalStateException>()
        } else {
          own.assertNone()
        }
        assertThat(send.attempts).isEqualTo(send.sent)
        assertThat(outbox.keysSuperseding).isEqualTo(0)
        assertThat(outbox.rowsFollowed).isEqualTo(0)
        failures.assertNone()
      }
    }

  // Runs as rounds for the same reason as the race above
  @Test
  fun `an entry stored as its line empties is still superseded by the next one`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val send = TestSend<String>()
      send.hold("x")
      val online = MutableStateFlow(true)
      val rows = SlowRows(inMemoryOutboxStore<String>())
      val outbox =
        DataScope.Factory(onFailure = failures, online = online, clock = clock)
          .create(scope, setOf(Changes.sender(store = rows, send = send)))
          .outbox(
            Changes,
            apply = { payload, _ ->
              if (payload == "a") {
                // The drain found nothing after x. It has yet to act on that.
                rows.emptied.await()
                // So nothing sends a, and it waits for the next entry to supersede it
                online.value = false
              }
            },
            revert = send::revert,
          )
      val _ = outbox.enqueue("x", OutboxOrdering.Keyed("k"))
      idle()

      val _ = actor { send.release("x") }
      val first = actor { outbox.enqueue("a", Superseding) }

      after {
        assertThat(send.attempts).containsExactly("x")
        assertThat(first.result.state.value).isEqualTo(OperationState.Queued)

        val next = outbox.enqueue("b", Superseding)
        idle()
        assertThat(first.result.state.value).isEqualTo(OperationState.Cancelled)
        assertThat(send.reverted).containsExactly("a")

        online.value = true
        idle()
        assertThat(next.state.value).isEqualTo(OperationState.Succeeded)
        assertThat(send.sent).containsExactly("x", "b")
        assertThat(send.reverted).containsExactly("a")
        failures.assertNone()
      }
    }

  /**
   * Rows whose reads take a moment to reach the engine. So a row can move on between a read and
   * what the engine does about it.
   */
  @OptIn(DelicateDataLayerApi::class)
  private class SlowRows<E>(private val rows: OutboxStore<E>) : OutboxStore<E> by rows {
    /** Completes once a drain has read a line with nothing left to send. */
    val emptied = CompletableDeferred<Unit>()

    /** Completes once the third row is stored. */
    val stored = CompletableDeferred<Unit>()
    private val inserts = AtomicInt(0)

    override suspend fun insert(id: EntryId, key: String, payload: E, rejectKey: String?) {
      rows.insert(id, key, payload, rejectKey)
      if (inserts.incrementAndFetch() == 3) {
        val _ = stored.complete(Unit)
      }
    }

    override suspend fun head(key: String): OutboxEntry<E>? {
      val head = rows.head(key)
      if (head == null) {
        val _ = emptied.complete(Unit)
        // Long enough for the whole call that waits for this
        repeat(12) { yield() }
      } else {
        repeat(3) { yield() }
      }
      return head
    }

    override fun entry(id: EntryId): Flow<OutboxEntry<E>?> = rows.entry(id).onEach { yield() }
  }

  private companion object {
    val Changes = OutboxKey<String>("changes")
    /** The line "k", where each entry supersedes a waiting one before it that did the same. */
    val Superseding = OutboxOrdering.Supersede("k")
  }
}
