// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEqualTo
import dev.zacsweers.fieldspottr.data.core.FetchStatus.Idle
import dev.zacsweers.fieldspottr.data.core.testing.RaceLog
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/** A collector of a query's `state` beside work that changes it, in any order of their threads. */
class QueryStateRaceTest {
  @Test
  fun `state is idle and not saving once two overlapping saves are done`() = raceTest {
    val failures = TestFailures()
    val data = DataScope.Factory(onFailure = failures, clock = clock).create(scope)
    val store = QueryStore.inMemory(Fetched(CACHED, clock.now()))
    val query = data.query(store, Freshness.NeverStale) { error("Nothing fetches here") }
    val answer = CompletableDeferred<Unit>()

    val saves = actor {
      val first = query.save {
        answer.await()
        SAVED_FIRST
      }
      // The first save can end at any point of this call
      listOf(first, query.save { SAVED })
    }
    val _ = actor { answer.complete(Unit) }

    after {
      saves.result.forEach { assertThat(it.state.value).isEqualTo(OperationState.Succeeded) }
      assertThat(store.data.value?.value).isEqualTo(SAVED)
      // Collected only now, since the checker can't follow a collector through the race. The races
      // below have one from the start.
      val states = RaceLog<QueryState<String>>()
      val _ = scope.launch { query.state.collect { states.add(it) } }
      idle()
      assertThat(states.all).containsExactly(QueryState(store.data.value, Idle))
      failures.assertNone()
    }
  }

  // Lincheck 4.0 loses track of the calls of a collector of state and logs an internal error, so
  // its result would prove nothing. This one runs as rounds everywhere.
  @Test
  fun `state never shows the old value as idle once a save and a refresh began`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val data = DataScope.Factory(onFailure = failures, clock = clock).create(scope)
      val store = QueryStore.inMemory(Fetched(CACHED, clock.now()))
      val query = data.query(store, Freshness.NeverStale) { FETCHED }
      val states = RaceLog<QueryState<String>>()
      val _ = scope.launch { query.state.collect { states.add(it) } }
      idle()

      val save = actor { query.save { SAVED } }
      val refresh = actor { query.refresh() }

      after {
        assertThat(save.result.state.value).isEqualTo(OperationState.Succeeded)
        assertThat(refresh.result.state.value).isEqualTo(OperationState.Succeeded)
        val before = states.all.first()
        assertThat(before.value).isEqualTo(CACHED)
        // From the first call on, the old value shows only with a fetch or a save under way
        assertThat(states.all.drop(1)).doesNotContain(before)
        assertThat(states.all.last()).isEqualTo(QueryState(store.data.value, Idle))
        failures.assertNone()
      }
    }

  // Runs as rounds for the same reason as the race above
  @Test
  fun `state beside a refresh and a direct store write ends idle on the stored value`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val data = DataScope.Factory(onFailure = failures, clock = clock).create(scope)
      val store = QueryStore.inMemory(Fetched(CACHED, clock.now()))
      val query =
        data.query(store, Freshness.NeverStale) {
          // Room for the direct write on real threads. The fetch then keeps that newer value, so
          // its own write changes nothing in the store.
          yield()
          FETCHED
        }
      val states = RaceLog<QueryState<String>>()
      val _ = scope.launch { query.state.collect { states.add(it) } }
      idle()

      val refresh = actor { query.refresh() }
      val _ = actor { store.write(Fetched(WRITTEN, clock.now())) }

      after {
        assertThat(refresh.result.state.value).isEqualTo(OperationState.Succeeded)
        assertThat(states.all.last()).isEqualTo(QueryState(store.data.value, Idle))
        assertThat(states.all.last().value).isNotEqualTo(CACHED)
        failures.assertNone()
      }
    }

  private companion object {
    const val CACHED = "cached"
    const val FETCHED = "fetched"
    const val SAVED = "saved"
    const val SAVED_FIRST = "saved first"
    const val WRITTEN = "written"
  }
}
