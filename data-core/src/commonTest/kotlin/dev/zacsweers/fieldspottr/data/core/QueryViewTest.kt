// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import dev.zacsweers.fieldspottr.data.core.impl.keysHeld
import dev.zacsweers.fieldspottr.data.core.testing.awaitFailed
import dev.zacsweers.fieldspottr.data.core.testing.awaitSucceeded
import dev.zacsweers.fieldspottr.data.core.testing.testDataScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class QueryViewTest {
  @Test
  fun `independent sources retain missing and stored null and fetch only when requested`() =
    runTest {
      val data = testDataScope()
      var calls = 0
      val nullable =
        data.query(
          QueryStore.inMemory(Fetched<String?>(null, data.clock.now())),
          Freshness.NeverStale,
        ) {
          calls++
          "known"
        }
      val number = data.query(QueryStore.inMemory<Int>(), Freshness.NeverStale) { ++calls }
      val view = combineQueries(nullable, number) { a, b -> a to b }
      val (a, b) = view.state.first()
      assertNotNull(a.fetched)
      assertNull(a.value)
      assertNull(b.fetched)
      assertEquals(0, calls)
      val label = view.mapState { (s, n) -> n.value?.let { s.value.orEmpty() + it } }
      assertEquals("1", label.stateAutoFetch.first { it != null })
      label.fetchIfStale().awaitSucceeded()
      assertEquals(1, calls)
      label.invalidate().awaitSucceeded()
      val invalid = view.state.first()
      assertTrue(invalid.first.fetched!!.invalidated && invalid.second.fetched!!.invalidated)
      label.refresh().awaitSucceeded()
      assertEquals(3, calls)
      data.assertNoFailures()
    }

  @Test
  fun `refresh keeps successful siblings and preserves failure ordering`() = runTest {
    val data = testDataScope()
    val first = IllegalStateException("first")
    val failed = data.query(QueryStore.inMemory<Int>(), Freshness.NeverStale) { throw first }
    val second = data.query(QueryStore.inMemory<Int>(), Freshness.NeverStale) { error("second") }
    val ok = data.query(QueryStore.inMemory<Int>(), Freshness.NeverStale) { 3 }
    val view =
      combineQueries(combineQueries(failed, second) { a, b -> a to b }, ok) { a, b -> a to b }
    assertSame(first, view.refresh().awaitFailed<IllegalStateException>())
    val (errors, value) = view.state.first()
    assertIs<FetchStatus.Failed>(errors.first.status)
    assertIs<FetchStatus.Failed>(errors.second.status)
    assertEquals(3, value.value)
    assertEquals(2, data.fetchFailures.take().size)
  }

  @Test
  fun `binding and combining keys releases idle entries and deduplicates bulk requests`() =
    runTest {
      val data = testDataScope()
      var calls = 0
      val queries =
        data.keyed(QueryStore.inMemoryByKey<String, String>(), Freshness.NeverStale) {
          calls++
          it
        }
      val view = queries.view("a")
      assertEquals(0, queries.keysHeld)
      assertTrue(queries.state(emptyList()).first().isEmpty())
      val keys = listOf("a", "b", "a")
      val job = backgroundScope.launch { queries.stateAutoFetch(keys).collect() }
      runCurrent()
      assertEquals(2, calls)
      assertEquals(listOf("a", "b"), queries.state(keys).first().keys.toList())
      queries.fetchAllIfStale().awaitSucceeded()
      assertEquals(2, calls)
      queries.refreshAll().awaitSucceeded()
      queries.invalidateAndRefresh(keys).awaitSucceeded()
      view.refresh().awaitSucceeded()
      assertEquals(7, calls)
      job.cancel()
      runCurrent()
      assertEquals(0, queries.keysHeld)
    }
}
