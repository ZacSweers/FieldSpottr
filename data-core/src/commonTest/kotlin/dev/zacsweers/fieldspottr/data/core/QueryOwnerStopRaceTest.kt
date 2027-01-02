// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isIn
import dev.zacsweers.fieldspottr.data.core.FetchStatus.Idle
import dev.zacsweers.fieldspottr.data.core.testing.RaceScope
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.TestFetch
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/** The stop of a query's owner beside the query's requests and saves, in any order of threads. */
@OptIn(ExperimentalAtomicApi::class)
class QueryOwnerStopRaceTest {
  @Test
  fun `a stop beside a refresh that takes over a check cancels both and leaves the status idle`() =
    raceTest {
      val failures = TestFailures()
      val owner = owner()
      val data = DataScope.Factory(onFailure = failures, clock = clock).create(owner)
      val cached = Fetched(CACHED, fetchedAt = null)
      val store = QueryStore.inMemory(cached)
      val fetch = TestFetch { FETCHED }
      // Never released, so only the stop can end the requests
      fetch.hold()
      val query = data.query(store, Freshness.NeverStale, fetch = fetch)
      idle()

      val requests = actor { listOf(query.fetchIfStale(), query.refresh()) }
      val _ = actor { owner.cancel() }

      after {
        requests.result.forEach {
          assertThat(it.state.value).isEqualTo(OperationState.Cancelled)
        }
        assertThat(query.status.value).isEqualTo(Idle)
        assertThat(store.data.value).isEqualTo(cached)
        failures.assertNone()
      }
    }

  @Test
  fun `a save queued behind a fetch stores nothing once their owner stops`() = raceTest {
    val failures = TestFailures()
    val owner = owner()
    val data = DataScope.Factory(onFailure = failures, clock = clock).create(owner)
    val cached = Fetched(CACHED, clock.now())
    val store = QueryStore.inMemory(cached)
    val fetch = TestFetch { FETCHED }
    // Never released, so the save's turn can come only from the stop
    fetch.hold()
    val query = data.query(store, Freshness.NeverStale, fetch = fetch)
    idle()

    val requests = actor { listOf(query.refresh(), query.save { SAVED }) }
    val _ = actor { owner.cancel() }

    after {
      requests.result.forEach { assertThat(it.state.value).isEqualTo(OperationState.Cancelled) }
      assertThat(store.data.value).isEqualTo(cached)
      assertThat(shownBy(query)).isEqualTo(QueryState(cached, Idle, isSaving = false))
      failures.assertNone()
    }
  }

  @Test
  fun `a save beside its owner's stop stores its answer or leaves the value as it was`() =
    raceTest {
      val failures = TestFailures()
      val owner = owner()
      val data = DataScope.Factory(onFailure = failures, clock = clock).create(owner)
      val cached = Fetched(CACHED, clock.now())
      val store = QueryStore.inMemory(cached)
      val query = data.query(store, Freshness.NeverStale) { FETCHED }
      idle()

      val settled = AtomicBoolean(false)
      val settledFirst = AtomicBoolean(false)
      val stopped = AtomicBoolean(false)
      val stoppedFirst = AtomicBoolean(false)
      val save = actor {
        // True when the stop had returned before the call
        stoppedFirst.store(stopped.load())
        val handle = query.save {
          // Gives the rounds on real threads room to stop the owner during the request
          yield()
          SAVED
        }
        val _ = handle.state.first { it is OperationState.Terminal }
        settled.store(true)
        handle
      }
      val _ = actor {
        // True when the save had settled before the stop, so it ended on its own
        settledFirst.store(settled.load())
        owner.cancel()
        stopped.store(true)
      }

      after {
        val stored = store.data.value
        if (settledFirst.load()) {
          assertThat(save.result.state.value).isEqualTo(OperationState.Succeeded)
          assertThat(stored?.value).isEqualTo(SAVED)
        }
        if (stored?.value == SAVED) {
          assertThat(stoppedFirst.load()).isEqualTo(false)
          // A stop after the store write can still cancel the save
          assertThat(save.result.state.value)
            .isIn(OperationState.Succeeded, OperationState.Cancelled)
          assertThat(stored.invalidated).isEqualTo(false)
        } else {
          // A save that its owner stopped marks nothing stale
          assertThat(save.result.state.value).isEqualTo(OperationState.Cancelled)
          assertThat(stored).isEqualTo(cached)
        }
        assertThat(shownBy(query)).isEqualTo(QueryState(stored, Idle, isSaving = false))
        failures.assertNone()
      }
    }

  /** An owner of its own for the data scope, which the race can stop while its actors go on. */
  private fun RaceScope.owner(): CoroutineScope =
    CoroutineScope(scope.coroutineContext + Job(scope.coroutineContext.job))

  /** What a new collector of [query] sees first. It collects outside the stopped owner. */
  private fun RaceScope.shownBy(query: DataQuery<String>): QueryState<String>? {
    val shown = AtomicReference<QueryState<String>?>(null)
    val _ = scope.launch { shown.store(query.state.first()) }
    idle()
    return shown.load()
  }

  private companion object {
    const val CACHED = "cached"
    const val FETCHED = "fetched"
    const val SAVED = "saved"
  }
}
