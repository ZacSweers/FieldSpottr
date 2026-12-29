// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.isEqualTo
import dev.zacsweers.fieldspottr.data.core.testing.RaceLog
import dev.zacsweers.fieldspottr.data.core.testing.RaceScope
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.TestFetch
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/**
 * A clear of the base store, behind the query's back, beside an auto-fetch collector. A collected
 * query whose data goes away fetches again at once, whatever was reading the store at that moment.
 */
class ClearCollectorRaceTest {
  // Lincheck 4.0 can't rewrite the watcher that an auto-fetch collector starts, so the checker
  // would try no thread switch inside it. This one runs as rounds everywhere.
  @Test
  fun `a clear beside a collector that starts leads to one fetch`() =
    raceTest(modelChecked = false) {
      // The check, the collector and the watcher that the collector starts each read the store. The
      // clear comes once two of them have the value.
      val race = Cleared(this, clearsAfterReads = 2)

      // A collector that starts while this check runs joins it, and one that finds the query quiet
      // runs no check of its own
      val check = actor { race.query.fetchIfStale() }
      val _ = actor { race.collect() }
      val _ = actor { race.clear() }

      after {
        assertThat(check.result.state.value).isEqualTo(OperationState.Succeeded)
        race.assertFetchedOnce()
      }
    }

  // Runs as rounds for the same reason as the race above
  @Test
  fun `a clear beside a staleness check of a collected query leads to one fetch`() =
    raceTest(modelChecked = false) {
      // The third read is the check's, after the collector's own and its watcher's
      val race = Cleared(this, clearsAfterReads = 3)
      race.collect()
      // The watcher has the value after this, so it can tell that the clear took it away
      idle()

      val check = actor { race.query.fetchIfStale() }
      val _ = actor { race.clear() }

      after {
        assertThat(check.result.state.value).isEqualTo(OperationState.Succeeded)
        race.assertFetchedOnce()
      }
    }

  /**
   * A query over a store that holds a fresh value, and another owner of that store. The owner
   * clears it once [clearsAfterReads] collections of the store have taken their first value.
   */
  @OptIn(ExperimentalAtomicApi::class)
  private class Cleared(private val race: RaceScope, private val clearsAfterReads: Int) {
    private val failures = TestFailures()
    private val rows = QueryStore.inMemory(Fetched(CACHED, race.clock.now()))
    private val fetch = TestFetch { FETCHED }
    private val seen = RaceLog<QueryState<String>>()
    private val reads = AtomicInt(0)
    private val clears = CompletableDeferred<Unit>()

    /** Takes a moment before and after it reads, so the clear can come at either point. */
    private val store =
      object : QueryStore<String> by rows {
        override val data: Flow<Fetched<String>?> = flow {
          yield()
          var isFirst = true
          rows.data.collect {
            if (isFirst && reads.incrementAndFetch() == clearsAfterReads) {
              val _ = clears.complete(Unit)
            }
            isFirst = false
            yield()
            emit(it)
          }
        }
      }
    val query =
      DataScope.Factory(onFailure = failures, clock = race.clock)
        .create(race.scope)
        .query(store, Freshness.NeverStale, fetch = fetch)

    fun collect() {
      val _ = race.scope.launch { query.stateAutoFetch.collect { seen.add(it) } }
    }

    suspend fun clear() {
      clears.await()
      rows.clear()
    }

    /** Checks that the query fetched one time and that its collector shows the answer. */
    fun assertFetchedOnce() {
      assertThat(fetch.callCount).isEqualTo(1)
      assertThat(rows.data.value?.value).isEqualTo(FETCHED)
      assertThat(seen.all.last().value).isEqualTo(FETCHED)
      assertThat(seen.all.last().status).isEqualTo(FetchStatus.Idle)
      failures.assertNone()
    }
  }

  private companion object {
    const val CACHED = "cached"
    const val FETCHED = "fetched"
  }
}
