// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import dev.zacsweers.fieldspottr.data.core.FetchStatus.Idle
import dev.zacsweers.fieldspottr.data.core.testing.RaceLog
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.update
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/**
 * A query's fetch beside the send and the commit of a change over the same value, in any order of
 * their threads. The server keeps each change that reaches it, and a fetch answers with what the
 * server held when it asked.
 */
@OptIn(ExperimentalAtomicApi::class)
class OptimisticFetchMutateRaceTest {
  // Lincheck 4.0 can't rewrite the reader that every outbox handle starts, so the checker would try
  // no thread switch inside it. This one runs as rounds everywhere.
  @Test
  fun `a fetch from before a send that lands beside its commit keeps the change`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val server = AtomicReference(listOf("a", "z"))
      val truth = QueryStore.inMemory(Fetched(listOf("a"), clock.now()))
      val answering = CompletableDeferred<Unit>()
      val sender = Tags.sender { add, _ ->
        // The fetch has read the server by now, so its answer lacks the change
        answering.await()
        server.update { addOnce(it, add) }
      }
      val tags =
        DataScope.Factory(onFailure = failures, clock = clock).create(scope, setOf(sender)).let {
          data ->
          val store = data.optimisticStore(Tags, base = slow(truth), apply = ::addOnce)
          data.query(store, Freshness.NeverStale) {
            val answer = server.load()
            // Sends the change off now, so its commit and this answer reach the store together
            val _ = answering.complete(Unit)
            yield()
            answer
          }
        }
      val seen = RaceLog<List<String>?>()
      val _ = scope.launch { tags.data.collect { seen.add(it?.value) } }
      idle()
      val change = tags.mutate(Add("b"))
      idle()
      assertThat(seen.all).containsExactly(listOf("a"), listOf("a", "b"))

      val refresh = actor { tags.refresh() }

      after {
        assertThat(refresh.result.state.value).isEqualTo(OperationState.Succeeded)
        assertThat(change.state.value).isEqualTo(OperationState.Succeeded)
        // Whichever landed first, the truth ends with the answer and the change
        assertThat(truth.data.value?.value).isEqualTo(listOf("a", "z", "b"))
        assertThat(seen.all.drop(1).filter { "b" !in it.orEmpty() }).isEmpty()
        assertThat(seen.all.last()).isEqualTo(listOf("a", "z", "b"))
        assertThat(tags.status.value).isEqualTo(Idle)
        failures.assertNone()
      }
    }

  /** [rows] with room for other threads inside each write, before and after the value is stored. */
  private fun <T> slow(rows: QueryStore<T>): QueryStore<T> =
    object : QueryStore<T> by rows {
      override suspend fun writeFetched(fetched: Fetched<T>, keepsStored: KeepsStored) {
        yield()
        rows.writeFetched(fetched, keepsStored)
        yield()
      }
    }

  private companion object {
    val Tags = OutboxKey<Add>("tags")
  }
}
