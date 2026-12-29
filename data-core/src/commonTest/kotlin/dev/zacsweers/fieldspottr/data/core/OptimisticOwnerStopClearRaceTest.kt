// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import dev.zacsweers.fieldspottr.data.core.testing.RaceScope
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.TestSend
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.serialization.KSerializer

/**
 * A clear of an optimistic store beside the stop of its owner, as at a logout, in any order of
 * their threads.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OptimisticOwnerStopClearRaceTest {
  // Lincheck 4.0 can't rewrite the reader that every outbox handle starts, so the checker would try
  // no thread switch inside it. This one runs as rounds everywhere.
  @Test
  fun `a clear beside its owner's stop leaves nothing to show or send later`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val send = TestSend<Add>()
      val inserting = CompletableDeferred<Unit>()
      val stores = HeldInsertStores(held = Add("c"), inserting)
      val truth = QueryStore.inMemory(Fetched(listOf("a"), clock.now()))
      val factory = DataScope.Factory(onFailure = failures, stores = stores, clock = clock)
      fun tags(owner: CoroutineScope) =
        factory
          .create(owner, setOf(Tags.sender(send = send)))
          .optimisticStore(Tags, base = truth, apply = ::addOnce)
      val owner = CoroutineScope(scope.coroutineContext + Job(scope.coroutineContext.job))
      val tags = tags(owner)
      // Never released, so only the clear and the stop can settle it
      send.hold(Add("b"))
      val sending = tags.mutate(Add("b"))
      idle()
      assertThat(send.attempts).containsExactly(Add("b"))
      val storing = tags.mutate(Add("c"))
      idle()

      val _ = actor { owner.cancel() }
      val _ = actor { inserting.complete(Unit) }
      // What a new collector sees right after the clear returned
      val cleared = actor {
        tags.clear()
        tags.data.first()
      }

      after {
        assertThat(cleared.result).isNull()
        assertThat(sending.state.value).isEqualTo(OperationState.Cancelled)
        assertThat(storing.state.value).isEqualTo(OperationState.Cancelled)
        assertThat(read(tags.data)).isNull()
        assertThat(read(tags.pending)).isEmpty()
        assertThat(truth.data.value).isNull()

        // The next owner over the same rows finds nothing to send
        val next = tags(scope)
        idle()
        assertThat(send.attempts).containsExactly(Add("b"))
        assertThat(read(next.data)).isNull()
        failures.assertNone()
      }
    }

  /** What a new collector of [flow] sees first. */
  private fun <T> RaceScope.read(flow: Flow<T>): T {
    val seen = CompletableDeferred<T>()
    val _ = scope.launch { seen.complete(flow.first()) }
    idle()
    return seen.getCompleted()
  }

  /** In-memory stores whose insert of the payload [held] waits for [release]. */
  private class HeldInsertStores(private val held: Any, private val release: Job) : OutboxStores {
    private val stores = InMemoryOutboxStores()

    override fun <E> open(name: String, serializer: KSerializer<E>): OutboxStore<E> {
      val rows = stores.open(name, serializer)
      return object : OutboxStore<E> by rows {
        override suspend fun insert(id: EntryId, key: String, payload: E, rejectKey: String?) {
          if (payload == held) {
            release.join()
          }
          rows.insert(id, key, payload, rejectKey)
        }
      }
    }

    override suspend fun clearAll() = stores.clearAll()
  }

  private companion object {
    val Tags = OutboxKey<Add>("tags")
  }
}
