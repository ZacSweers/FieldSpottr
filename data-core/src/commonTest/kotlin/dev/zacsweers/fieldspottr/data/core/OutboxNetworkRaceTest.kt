// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import dev.zacsweers.fieldspottr.data.core.testing.RaceLog
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.TestSend
import dev.zacsweers.fieldspottr.data.core.testing.insertNew
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.yield

/** The network's changes beside the outbox's drains, in any order of their threads. */
class OutboxNetworkRaceTest {
  // Lincheck 4.0 can't rewrite the step that ends each send attempt, so the checker would try no
  // thread switch inside it. This one runs as rounds everywhere.
  @Test
  fun `a row whose drain meets a short network drop sends once`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val send = TestSend<String>()
      val online = MutableStateFlow(true)
      val rows = SlowHeads(inMemoryOutboxStore<String>())
      val factory =
        DataScope.Factory(onFailure = failures, online = LateNetwork(online), clock = clock)
      val _ = factory.create(scope, setOf(Changes.sender(store = rows, send = send)))
      idle()

      // Straight into the store, so the watcher's drain is the only one. An enqueue starts another,
      // which can hide a row that the first one forgot.
      val _ = actor { rows.insertNew("k", "a") }
      val _ = actor {
        // The drain checks the network again after this read. The watcher mostly hears of the drop
        // once it's over, and then only the drain knows that its key still waits.
        rows.read.await()
        online.value = false
        yield()
        online.value = true
      }

      after {
        assertThat(send.sent).containsExactly("a")
        failures.assertNone()
      }
    }

  // Lincheck can't rewrite the reader that every outbox handle starts either, so this one runs as
  // rounds too
  @Test
  fun `rows that waited for the network send once and in order beside a new row`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val online = MutableStateFlow(false)
      val attempts = RaceLog<String>()
      val sender = Changes.sender { payload, _ ->
        attempts.add(payload)
        // Leaves time for another drain to pick up the same row
        yield()
      }
      val factory = DataScope.Factory(onFailure = failures, online = online, clock = clock)
      val outbox = factory.create(scope, setOf(sender)).outbox(Changes)
      val _ = outbox.enqueue("a")
      val _ = outbox.enqueue("b")
      idle()
      assertThat(attempts.all).isEmpty()

      // The watcher and the drain that stopped offline each start a drain, and so does the enqueue
      val _ = actor { online.value = true }
      val newest = actor { outbox.enqueue("c") }

      after {
        assertThat(attempts.all).containsExactly("a", "b", "c")
        assertThat(newest.result.state.value).isEqualTo(OperationState.Succeeded)
        failures.assertNone()
      }
    }

  /** [rows] whose first read that finds a head completes [read] and then returns late. */
  @OptIn(DelicateDataLayerApi::class)
  private class SlowHeads(private val rows: OutboxStore<String>) : OutboxStore<String> by rows {
    val read = CompletableDeferred<Unit>()

    override suspend fun head(key: String): OutboxEntry<String>? {
      val head = rows.head(key)
      if (head != null && read.complete(Unit)) {
        yield()
      }
      return head
    }
  }

  /** [network] whose changes reach collectors late, so they miss a short drop. */
  @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
  private class LateNetwork(private val network: StateFlow<Boolean>) :
    StateFlow<Boolean> by network {
    override suspend fun collect(collector: FlowCollector<Boolean>): Nothing = network.collect {
      repeat(3) { yield() }
      collector.emit(network.value)
    }
  }

  private companion object {
    val Changes = OutboxKey<String>("changes")
  }
}
