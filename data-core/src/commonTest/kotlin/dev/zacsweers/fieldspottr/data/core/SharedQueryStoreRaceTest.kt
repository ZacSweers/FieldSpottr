// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.hasSize
import assertk.assertions.isEqualTo
import assertk.assertions.isLessThan
import dev.zacsweers.fieldspottr.data.core.FetchStatus.Idle
import dev.zacsweers.fieldspottr.data.core.testing.RecordingQueryStore
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.TestFetch
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.time.Instant

/**
 * Writers that share one store: two queries that fetch into it, and a fetch beside a writer outside
 * the query. Their threads run in any order.
 */
@OptIn(ExperimentalAtomicApi::class)
class SharedQueryStoreRaceTest {
  @Test
  fun `of two queries that fetch into one store the later fetch stays stored`() = raceTest {
    val failures = TestFailures()
    val data = DataScope.Factory(onFailure = failures, clock = clock).create(scope)
    val backing = QueryStore.inMemory<String>()
    val store = RecordingQueryStore(backing)
    // When each query's fetch ran, by the name it returns
    val ranAt = listOf("a", "b").associateWith { AtomicReference<Instant?>(null) }
    val queries = ranAt.map { (name, at) ->
      data.query(store, Freshness.NeverStale) {
        at.store(clock.now())
        name
      }
    }
    idle()

    val refreshes = queries.map { query -> actor { query.refresh() } }

    after {
      refreshes.forEach { assertThat(it.result.state.value).isEqualTo(OperationState.Succeeded) }
      // Both asked the store to write. A fetch's time is its start, so the later start is newer.
      assertThat(store.writes).hasSize(2)
      store.writes.forEach {
        // A fetch's time is read before its request runs
        val ran = checkNotNull(ranAt.getValue(it.value).load())
        assertThat(checkNotNull(it.fetchedAt)).isLessThan(ran)
      }
      val newest = store.writes.maxBy { checkNotNull(it.fetchedAt) }
      assertThat(backing.data.value).isEqualTo(newest)
      failures.assertNone()
    }
  }

  @Test
  fun `a fetch replaces a newer value from another writer only once that value is marked stale`() =
    raceTest {
      val failures = TestFailures()
      val data = DataScope.Factory(onFailure = failures, clock = clock).create(scope)
      val store = QueryStore.inMemory(Fetched(CACHED, clock.now()))
      val fetch = TestFetch { FETCHED }
      fetch.hold()
      val query = data.query(store, Freshness.NeverStale, fetch = fetch)
      // Started before the race, so the writer's fetch time is always the newer one. The model
      // checker can't find this command's key once it settles, so the key stays held. Nothing here
      // submits a later command on this query, so that changes nothing.
      val refresh = query.refresh()
      idle()

      val marked = AtomicBoolean(false)
      val markedFirst = AtomicBoolean(false)
      val fetchedFirst = AtomicBoolean(false)
      val _ = actor {
        // True when the writer had marked its value before the fetch could answer
        markedFirst.store(marked.load())
        fetch.release()
      }
      val writer = actor {
        // True when the fetch had stored its answer before the writer began
        fetchedFirst.store(refresh.state.value is OperationState.Terminal)
        val at = clock.now()
        store.write(WRITTEN, at)
        store.invalidate()
        marked.store(true)
        Fetched(WRITTEN, at, invalidated = true)
      }

      after {
        assertThat(refresh.state.value).isEqualTo(OperationState.Succeeded)
        val stored = store.data.value
        if (fetchedFirst.load()) {
          assertThat(stored?.value).isEqualTo(WRITTEN)
        }
        if (markedFirst.load()) {
          assertThat(stored?.value).isEqualTo(FETCHED)
        }
        if (stored?.value == FETCHED) {
          // The fetch wrote after the mark, so its answer is fresh
          assertThat(stored.invalidated).isEqualTo(false)
        } else {
          assertThat(stored).isEqualTo(writer.result)
        }
        assertThat(query.status.value).isEqualTo(Idle)
        failures.assertNone()
      }
    }

  // Lincheck 4.0 can't rewrite the command that invalidate() queues, so the checker would try no
  // thread switch inside it. This one runs as rounds everywhere.
  @Test
  fun `a newer value from a writer that invalidates the query stays stored and marked stale`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val data = DataScope.Factory(onFailure = failures, clock = clock).create(scope)
      val store = QueryStore.inMemory(Fetched(CACHED, clock.now()))
      val fetch = TestFetch { FETCHED }
      fetch.hold()
      val query = data.query(store, Freshness.NeverStale, fetch = fetch)
      val refresh = query.refresh()
      idle()

      val _ = actor { fetch.release() }
      val writer = actor {
        val at = clock.now()
        store.write(WRITTEN, at)
        val invalidation = query.invalidate()
        Fetched(WRITTEN, at, invalidated = true) to invalidation
      }

      after {
        val (written, invalidation) = writer.result
        assertThat(refresh.state.value).isEqualTo(OperationState.Succeeded)
        assertThat(invalidation.state.value).isEqualTo(OperationState.Succeeded)
        // The mark queues behind the fetch, so the fetch never finds the newer value marked
        assertThat(store.data.value).isEqualTo(written)
        assertThat(query.status.value).isEqualTo(Idle)
        failures.assertNone()
      }
    }

  private companion object {
    const val CACHED = "cached"
    const val FETCHED = "fetched"
    const val WRITTEN = "written"
  }
}
