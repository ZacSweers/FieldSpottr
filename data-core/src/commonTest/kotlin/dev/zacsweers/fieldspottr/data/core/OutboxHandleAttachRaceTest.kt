// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.containsExactlyInAnyOrder
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isTrue
import dev.zacsweers.fieldspottr.data.core.impl.rowsFollowed
import dev.zacsweers.fieldspottr.data.core.testing.RaceLog
import dev.zacsweers.fieldspottr.data.core.testing.RaceScope
import dev.zacsweers.fieldspottr.data.core.testing.RecordingQueryStore
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.TestSend
import dev.zacsweers.fieldspottr.data.core.testing.discardDirectly
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/**
 * A handle that joins an outbox, or follows one of its rows, while those rows send, fail or go, in
 * any order of their threads.
 */
class OutboxHandleAttachRaceTest {
  // Lincheck 4.0 can't rewrite the step that ends each send on its row's key, so the checker would
  // try no thread switch inside it. This one runs as rounds everywhere.
  @Test
  fun `a handle that attaches as sends end commits each row once in send order`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val send = TestSend<Add>()
      send.hold(Add("y"))
      send.hold(Add("z"))
      // Fetched before any send, so every commit writes
      val truth = QueryStore.inMemory(Fetched(listOf("a"), clock.now()))
      val base = RecordingQueryStore(truth)
      val rows = SlowRows(inMemoryOutboxStore<Add>())
      setUp {
        // An earlier process sent x and never committed it
        rows.insert(X, "", Add("x"))
        val x = checkNotNull(rows.entry(X).first())
        val sent = x.copy(status = OutboxStatus.Sent, sentAt = clock.now())
        check(rows.update(sent, expected = OutboxStatus.Queued))
        rows.insert(Y, "", Add("y"))
        // On a line of its own, so nothing but its own send can tell the handle about it
        rows.insert(Z, "z", Add("z"))
      }
      val data =
        DataScope.Factory(onFailure = failures, clock = clock)
          .create(scope, setOf(Tags.sender(store = rows, send = send)))
      idle()
      assertThat(send.attempts).containsExactlyInAnyOrder(Add("y"), Add("z"))

      // Ends before the attach, or while the handle joins
      val _ = actor { send.release(Add("z")) }
      // Ends while the handle reads what it's owed. A commit of y right then would overtake x.
      val _ = actor {
        rows.reading.await()
        send.release(Add("y"))
      }
      val _ = actor { data.optimisticStore(Tags, base = base, apply = ::addOnce) }

      after {
        assertThat(send.attempts).containsExactlyInAnyOrder(Add("y"), Add("z"))
        // One write per commit. Each adds its tag at the end, so the last one has their order.
        assertThat(base.writes).hasSize(3)
        val tags = truth.data.value?.value.orEmpty()
        assertThat(tags).containsExactlyInAnyOrder("a", "x", "y", "z")
        // z's line is its own, so z can commit anywhere among the others
        assertThat(tags - "z").containsExactly("a", "x", "y")
        // Lists every row that isn't sent and committed
        assertThat(read { rows.entries().first() }).isEmpty()
        failures.assertNone()
      }
    }

  // Runs as rounds for the same reason as the race above
  @Test
  fun `a handle that attaches as sends are rejected reverts each row once`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val send = TestSend<Add>()
      send.hold(Add("y"))
      send.hold(Add("z"))
      send.failPermanently()
      val rows = SlowRows(inMemoryOutboxStore<Add>())
      setUp {
        rows.insert(Y, "", Add("y"))
        rows.insert(Z, "z", Add("z"))
      }
      val data =
        DataScope.Factory(onFailure = failures, clock = clock)
          .create(scope, setOf(Tags.sender(store = rows, send = send)))
      idle()
      assertThat(send.attempts).containsExactlyInAnyOrder(Add("y"), Add("z"))

      // Rejected with no handle, which then attaches while the outbox stores that
      val _ = actor { send.release(Add("y")) }
      val _ = actor {
        rows.ending.await()
        data.outbox(Tags, revert = send::revert)
      }
      // Rejected while the handle that just attached reads what it's owed
      val _ = actor {
        rows.reading.await()
        send.release(Add("z"))
      }

      after {
        assertThat(send.reverted).containsExactlyInAnyOrder(Add("y"), Add("z"))
        val stored = read { rows.entries().first() }
        assertThat(stored.map { it.id }).containsExactly(Y, Z)
        for (row in stored) {
          assertThat(row.status).isInstanceOf<OutboxStatus.Failed>()
          assertThat(row.reverted).isTrue()
        }
        // The sender's handler hears of each rejection, and nothing else failed
        assertThat(failures.all.map { it.message })
          .containsExactlyInAnyOrder("Rejected ${Add("y")}", "Rejected ${Add("z")}")
      }
    }

  // Lincheck 4.0 can't rewrite the reader that every outbox handle starts, so the checker would try
  // no thread switch inside it. This one runs as rounds everywhere.
  @Test
  fun `a handle asked for as its row ends settles the way the row ended`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val send = TestSend<Add>()
      send.hold(Add("x"))
      send.hold(Add("head"))
      val rows = SlowRows(inMemoryOutboxStore<Add>())
      setUp {
        rows.insert(X, "x", Add("x"))
        // y waits behind a send that never ends, so only the discard ends it
        rows.insert(EntryId("head"), "y", Add("head"))
        rows.insert(Y, "y", Add("y"))
      }
      val data =
        DataScope.Factory(onFailure = failures, clock = clock)
          .create(scope, setOf(Tags.sender(store = rows, send = send)))
      val outbox = data.outbox(Tags)
      idle()

      val ofSent = actor { outbox.operation(X) }
      val ofDiscarded = actor { outbox.operation(Y) }
      val _ = actor { send.release(Add("x")) }
      // Straight in the store, as an optimistic store's clear does it
      val _ = actor { rows.discardDirectly(Y) }

      after {
        assertThat(ofSent.result.state.value).isEqualTo(OperationState.Succeeded)
        assertThat(ofDiscarded.result.state.value).isEqualTo(OperationState.Cancelled)
        assertThat(outbox.rowsFollowed).isEqualTo(0)
        failures.assertNone()
      }
    }

  /**
   * Rows whose reads for a handle, and whose writes that end a send, take a moment. So a handle can
   * join between what the engine decided and what it stores, and a row can end between a handle's
   * read of it and the handle's use of that read.
   */
  @OptIn(DelicateDataLayerApi::class)
  private class SlowRows<E>(private val rows: OutboxStore<E>) : OutboxStore<E> by rows {
    /** Completes once a send has ended and the outbox is about to store how. */
    val ending = CompletableDeferred<Unit>()
    /** Completes once a handle that attached has read the rows it's owed. */
    val reading = CompletableDeferred<Unit>()

    override suspend fun update(entry: OutboxEntry<E>, expected: OutboxStatus): Boolean {
      if (expected == OutboxStatus.Sending) {
        val _ = ending.complete(Unit)
        repeat(6) { yield() }
      }
      return rows.update(entry, expected)
    }

    override suspend fun owed(): List<OutboxEntry<E>> {
      val owed = rows.owed()
      val _ = reading.complete(Unit)
      repeat(6) { yield() }
      return owed
    }

    override fun entry(id: EntryId): Flow<OutboxEntry<E>?> =
      rows.entry(id).onEach { repeat(3) { yield() } }
  }

  /** Runs [block] to its end before the race's actors start. */
  private fun RaceScope.setUp(block: suspend () -> Unit) {
    val _ = scope.launch { block() }
    idle()
  }

  /** What [block] returns, for a property, which can't suspend. */
  private fun <T> RaceScope.read(block: suspend () -> T): T {
    val result = RaceLog<T>()
    val _ = scope.launch { result.add(block()) }
    idle()
    return result.all.single()
  }

  private companion object {
    val Tags = OutboxKey<Add>("tags")
    val X = EntryId("x")
    val Y = EntryId("y")
    val Z = EntryId("z")
  }
}
