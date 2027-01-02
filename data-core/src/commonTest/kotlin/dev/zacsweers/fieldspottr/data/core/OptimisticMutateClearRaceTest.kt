// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import assertk.assertions.isTrue
import dev.zacsweers.fieldspottr.data.core.testing.RaceLog
import dev.zacsweers.fieldspottr.data.core.testing.RaceScope
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.TestSend
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.encoding.Encoder

/** Changes made while another thread clears their optimistic store, in any order of the two. */
@OptIn(ExperimentalAtomicApi::class)
class OptimisticMutateClearRaceTest {
  // Lincheck 4.0 can't rewrite the reader that every outbox handle starts, so the checker would try
  // no thread switch inside it. This one runs as rounds everywhere.
  @Test
  fun `a clear drops the change made before it and drops or keeps a later one whole`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val send = TestSend<Add>()
      val online = MutableStateFlow(false)
      val truth = QueryStore.inMemory(Fetched(listOf("a"), clock.now()))
      val keys = CueingKeys()
      val rows = SlowRows(inMemoryOutboxStore<KeyedMutation<String, Add>>())
      val store =
        DataScope.Factory(onFailure = failures, online = online, clock = clock)
          .create(
            scope,
            setOf(Tags.sender(store = rows) { change, id -> send(change.mutation, id) }),
          )
          .optimisticStores<String, List<String>, Add>(
            Tags,
            base = { truth },
            keySerializer = keys,
            apply = ::addOnce,
          )
          .invoke("v")
      idle()

      val earlier = CompletableDeferred<OutboxOperation>()
      val later = actor {
        val _ = earlier.complete(store.mutate(Add("b")))
        store.mutate(Add("c"))
      }
      val seen = actor {
        // The first change shows by now, and its row isn't stored yet
        keys.encoding.await()
        keys.clearing.store(true)
        store.clear()
        store.data.first()?.value
      }

      after {
        assertThat(earlier.getCompleted().state.value).isEqualTo(OperationState.Cancelled)
        assertThat(truth.data.value).isNull()

        // The later change keeps its row, its handle and its place in the view, or loses all three
        val waiting = read { rows.entries().first() }.map { it.payload.mutation }
        val kept = waiting.isNotEmpty()
        val left =
          if (kept) {
            listOf("c")
          } else {
            null
          }
        assertThat(waiting).isEqualTo(left.orEmpty().map(::Add))
        assertThat(read { store.data.first() }?.value).isEqualTo(left)
        assertThat(seen.result == null || seen.result == listOf("c")).isTrue()
        if (kept) {
          assertThat(later.result.state.value).isEqualTo(OperationState.Queued)
        } else {
          assertThat(later.result.state.value).isEqualTo(OperationState.Cancelled)
        }

        // A dropped change never sends
        assertThat(send.attempts).isEmpty()
        online.value = true
        idle()
        assertThat(send.attempts.map { it.tag }).isEqualTo(left.orEmpty())
        assertThat(truth.data.value?.value).isEqualTo(left)
        assertThat(read { rows.entries().first() }).isEmpty()
        failures.assertNone()
      }
    }

  /**
   * A key's serializer, which the store calls inside `mutate`, once the change shows and before its
   * row is enqueued. The first call waits a moment for the clear to begin on another thread.
   */
  private class CueingKeys : KSerializer<String> by String.serializer() {
    val encoding = CompletableDeferred<Unit>()
    val clearing = AtomicBoolean(false)

    override fun serialize(encoder: Encoder, value: String) {
      if (encoding.complete(Unit)) {
        // Bounded, since the clear may find no free thread
        var spins = 0
        while (!clearing.load() && spins < MAX_SPINS) {
          spins++
        }
      }
      encoder.encodeString(value)
    }
  }

  /** Rows whose inserts and updates take a moment, so a change can come while a clear writes. */
  @OptIn(DelicateDataLayerApi::class)
  private class SlowRows<E>(private val rows: OutboxStore<E>) : OutboxStore<E> by rows {
    override suspend fun insert(id: EntryId, key: String, payload: E, rejectKey: String?) {
      yield()
      rows.insert(id, key, payload, rejectKey)
    }

    override suspend fun update(entry: OutboxEntry<E>, expected: OutboxStatus): Boolean {
      yield()
      return rows.update(entry, expected)
    }
  }

  /** What [block] returns, for a property, which can't suspend. */
  private fun <T> RaceScope.read(block: suspend () -> T): T {
    val result = RaceLog<T>()
    val _ = scope.launch { result.add(block()) }
    idle()
    return result.all.single()
  }

  private companion object {
    const val MAX_SPINS = 100_000
    val Tags = OutboxKey<KeyedMutation<String, Add>>("tags")
  }
}
