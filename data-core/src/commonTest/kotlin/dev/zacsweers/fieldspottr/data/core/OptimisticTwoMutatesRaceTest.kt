// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactlyInAnyOrder
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import dev.zacsweers.fieldspottr.data.core.testing.RaceLog
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.TestSend
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/** Two changes of one value that are made or commit at once, in any order of their threads. */
class OptimisticTwoMutatesRaceTest {
  // Lincheck 4.0 can't rewrite the reader that every outbox handle starts, so the checker would try
  // no thread switch inside it. This one runs as rounds everywhere.
  @Test
  fun `two changes on their own lines that commit at once both stay in the truth and the view`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val truth = QueryStore.inMemory(Fetched(listOf("a"), clock.now()))
      // Each send ends only once the other has begun, so the two sends always overlap and their
      // commits can
      val sending = mapOf("b" to CompletableDeferred<Unit>(), "c" to CompletableDeferred())
      val sender = Tags.sender { add, _ ->
        val _ = sending.getValue(add.tag).complete(Unit)
        sending.values.forEach { it.await() }
      }
      // Gives the rounds on real threads room for the other commit between a read and its write
      val base =
        object : QueryStore<List<String>> by truth {
          override suspend fun writeFetched(
            fetched: Fetched<List<String>>,
            keepsStored: KeepsStored,
          ) {
            yield()
            truth.writeFetched(fetched, keepsStored)
          }
        }
      val tags =
        DataScope.Factory(onFailure = failures, clock = clock)
          .create(scope, setOf(sender))
          .optimisticStore(Tags, base = base, apply = ::addOnce)
      val seen = RaceLog<List<String>>()
      val _ = scope.launch { tags.data.collect { seen.add(it?.value.orEmpty()) } }
      idle()

      val b = actor { tags.mutate(Add("b"), OutboxOrdering.Keyed("b")) }
      val c = actor { tags.mutate(Add("c"), OutboxOrdering.Keyed("c")) }

      after {
        assertThat(b.result.state.value).isEqualTo(OperationState.Succeeded)
        assertThat(c.result.state.value).isEqualTo(OperationState.Succeeded)
        assertThat(truth.data.value?.value).isNotNull().containsExactlyInAnyOrder("a", "b", "c")
        assertThat(seen.all.last()).containsExactlyInAnyOrder("a", "b", "c")
        for (tag in listOf("b", "c")) {
          // Once a change showed, every later value has it
          assertThat(seen.all.lostAfterShown(tag)).isEmpty()
        }
        failures.assertNone()
      }
    }

  // Runs as rounds for the same reason as the race above
  @Test
  fun `two changes made at once each show once from the call on and send in the order they show`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      // Offline until both are stored, so each change waits as a row while the other is made
      val online = MutableStateFlow(false)
      val send = TestSend<Add>()
      val truth = QueryStore.inMemory(Fetched(listOf("a"), clock.now()))
      val tags =
        DataScope.Factory(onFailure = failures, online = online, clock = clock)
          .create(scope, setOf(Tags.sender(send = send)))
          // Not idempotent, so a change that a view applies twice shows twice
          .optimisticStore(Tags, base = truth, apply = ::append)
      val seen = RaceLog<List<String>>()
      val _ = scope.launch { tags.data.collect { seen.add(it?.value.orEmpty()) } }
      idle()

      // What a new collector sees once the call returned, and again once the row is stored
      suspend fun mutate(tag: String): List<List<String>> {
        val change = tags.mutate(Add(tag))
        val called = tags.data.first()?.value.orEmpty()
        val _ = change.stored.await()
        return listOf(called, tags.data.first()?.value.orEmpty())
      }
      val b = actor { mutate("b") }
      val c = actor { mutate("c") }

      after {
        assertThat(b.result.map { value -> value.count { it == "b" } }).isEqualTo(listOf(1, 1))
        assertThat(c.result.map { value -> value.count { it == "c" } }).isEqualTo(listOf(1, 1))
        val shown = seen.all.last()
        assertThat(shown).containsExactlyInAnyOrder("a", "b", "c")
        // Only while nothing is sent. A commit may show a change like this one twice for a moment.
        assertThat(seen.all.filter { it.distinct() != it }).isEmpty()

        online.value = true
        idle()
        assertThat(listOf("a") + send.sent.map { it.tag }).isEqualTo(shown)
        assertThat(truth.data.value?.value).isEqualTo(shown)
        for (tag in listOf("b", "c")) {
          // Once a change showed, every later value has it, through its commit too
          assertThat(seen.all.lostAfterShown(tag)).isEmpty()
        }
        // The store reports once that this apply isn't idempotent
        val _ = failures.assertSingle<IllegalStateException>()
      }
    }

  /** The values without [tag] that came after the first one with it. */
  private fun List<List<String>>.lostAfterShown(tag: String): List<List<String>> {
    val sinceShown = dropWhile { tag !in it }
    return sinceShown.filter { tag !in it }
  }

  private companion object {
    val Tags = OutboxKey<Add>("tags")
  }
}
