// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import dev.zacsweers.fieldspottr.data.core.testing.RaceLog
import dev.zacsweers.fieldspottr.data.core.testing.RaceScope
import dev.zacsweers.fieldspottr.data.core.testing.RecordingQueryStore
import dev.zacsweers.fieldspottr.data.core.testing.RecordingQueryStore.Call
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.TestSend
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/**
 * An optimistic store's clear while the outbox claims, sends or commits the store's change, in any
 * order of their threads.
 */
@OptIn(ExperimentalAtomicApi::class)
class OptimisticClearDrainRaceTest {
  // Lincheck 4.0 can't rewrite the reader that every outbox handle starts, so the checker would try
  // no thread switch inside it. This one runs as rounds everywhere.
  @Test
  fun `a clear beside a commit leaves nothing of the change stored`() =
    raceTest(modelChecked = false) {
      val race = Clearing(this, MutableStateFlow(true))
      race.send.hold(Add("b"))
      val b = race.store.mutate(Add("b"))
      idle()
      assertThat(race.send.attempts).containsExactly(Add("b"))

      val _ = actor { race.send.release(Add("b")) }
      val seen = actor {
        race.store.clear()
        race.store.data.first()
      }

      after {
        assertThat(seen.result).isNull()
        race.assertCleared(b)
      }
    }

  // Runs as rounds for the same reason as the race above
  @Test
  fun `a clear beside a claim drops the change for good`() =
    raceTest(modelChecked = false) {
      val online = MutableStateFlow(false)
      val race = Clearing(this, online)
      val b = race.store.mutate(Add("b"))
      idle()

      val _ = actor { online.value = true }
      val seen = actor {
        // The drain has read the row to send and has yet to claim it
        race.rows.claiming.await()
        race.store.clear()
        race.store.data.first()
      }

      after {
        assertThat(seen.result).isNull()
        race.assertCleared(b)
        if (race.rows.discardedUnclaimed.load()) {
          assertThat(race.send.attempts).isEmpty()
        }
      }
    }

  /** A tag list "a" with one sender, over rows and a base that each take a moment. */
  private class Clearing(private val race: RaceScope, online: MutableStateFlow<Boolean>) {
    val failures = TestFailures()
    val send = TestSend<Add>()
    val rows = SlowRows(inMemoryOutboxStore<Add>())
    private val truth = QueryStore.inMemory(Fetched(listOf("a"), race.clock.now()))
    val base = RecordingQueryStore(SlowReads(truth))
    val store =
      DataScope.Factory(onFailure = failures, online = online, clock = race.clock)
        .create(race.scope, setOf(Tags.sender(store = rows, send = send)))
        .optimisticStore(Tags, base = base, apply = ::addOnce)

    /**
     * Fails unless the clear was the last write and nothing of the change behind [handle] is left.
     */
    fun assertCleared(handle: OutboxOperation) {
      assertThat(truth.data.value).isNull()
      // A commit that came before the clear wrote the truth. None writes after it.
      val writes = base.calls.dropLast(1)
      assertThat(base.calls.last()).isEqualTo(Call.Clear)
      if (writes.isEmpty()) {
        assertThat(handle.state.value).isEqualTo(OperationState.Cancelled)
      } else {
        assertThat(base.writes.map { it.value }).containsExactly(listOf("a", "b"))
      }
      assertThat(read { store.data.first() }).isNull()
      assertThat(read { rows.entries().first() }).isEmpty()
      failures.assertNone()
    }

    /** What [block] returns, for a property, which can't suspend. */
    private fun <T> read(block: suspend () -> T): T {
      val result = RaceLog<T>()
      val _ = race.scope.launch { result.add(block()) }
      race.idle()
      return result.all.single()
    }
  }

  /** A store whose reads take a moment, so a clear can come between a commit's read and write. */
  @OptIn(DelicateDataLayerApi::class)
  private class SlowReads<T>(private val store: QueryStore<T>) : QueryStore<T> by store {
    override val data: Flow<Fetched<T>?> = store.data.onEach { yield() }
  }

  /** Rows whose lists and heads take a moment to reach the engine. */
  @OptIn(DelicateDataLayerApi::class)
  private class SlowRows<E>(private val rows: OutboxStore<E>) : OutboxStore<E> by rows {
    /** Completes once a drain has read a row to send. */
    val claiming = CompletableDeferred<Unit>()
    /** Whether a row was discarded before any drain claimed it. */
    val discardedUnclaimed = AtomicBoolean(false)

    override fun entries(): Flow<List<OutboxEntry<E>>> = rows.entries().onEach { yield() }

    override suspend fun head(key: String): OutboxEntry<E>? {
      val head = rows.head(key)
      if (head != null) {
        val _ = claiming.complete(Unit)
        repeat(5) { yield() }
      }
      return head
    }

    override suspend fun update(entry: OutboxEntry<E>, expected: OutboxStatus): Boolean {
      val written = rows.update(entry, expected)
      if (written && entry.status == OutboxStatus.Discarded && expected == OutboxStatus.Queued) {
        discardedUnclaimed.store(true)
      }
      return written
    }
  }

  private companion object {
    val Tags = OutboxKey<Add>("tags")
  }
}
