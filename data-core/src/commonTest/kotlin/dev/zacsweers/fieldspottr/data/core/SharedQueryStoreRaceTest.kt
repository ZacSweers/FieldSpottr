// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.hasSize
import assertk.assertions.isEqualTo
import dev.zacsweers.fieldspottr.data.core.testing.RecordingQueryStore
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.test.Test

/** Two queries that write their fetches to one store, in any order of their threads. */
class SharedQueryStoreRaceTest {
  @Test
  fun `of two queries that fetch into one store the later fetch stays stored`() = raceTest {
    val failures = TestFailures()
    val data = DataScope.Factory(onFailure = failures, clock = clock).create(scope)
    val backing = QueryStore.inMemory<String>()
    val store = RecordingQueryStore(backing)
    val queries = listOf("a", "b").map { name -> data.query(store, Freshness.NeverStale) { name } }
    idle()

    val refreshes = queries.map { query -> actor { query.refresh() } }

    after {
      refreshes.forEach { assertThat(it.result.state.value).isEqualTo(OperationState.Succeeded) }
      // Both asked the store to write. A fetch's time is its start, so the later start is newer.
      assertThat(store.writes).hasSize(2)
      val newest = store.writes.maxBy { checkNotNull(it.fetchedAt) }
      assertThat(backing.data.value).isEqualTo(newest)
      failures.assertNone()
    }
  }
}
