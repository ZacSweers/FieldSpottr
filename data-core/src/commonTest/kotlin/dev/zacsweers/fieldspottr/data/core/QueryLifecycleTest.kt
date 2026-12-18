// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import dev.zacsweers.fieldspottr.data.core.impl.FetchHoldOff
import dev.zacsweers.fieldspottr.data.core.impl.HoldOffWindow
import dev.zacsweers.fieldspottr.data.core.impl.RealDataQuery
import dev.zacsweers.fieldspottr.data.core.impl.RealKeyedDataQueries
import dev.zacsweers.fieldspottr.data.core.testing.awaitFailed
import dev.zacsweers.fieldspottr.data.core.testing.awaitSucceeded
import dev.zacsweers.fieldspottr.data.core.testing.testDataScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class QueryLifecycleTest {
  @Test
  fun `a fetch that launches a failing child never writes its answer`() = runTest {
    val data = testDataScope()
    val store = QueryStore.inMemory<String>()
    val gate = CompletableDeferred<Unit>()
    val op =
      data
        .query(store, Freshness.NeverStale) {
          CoroutineScope(currentCoroutineContext()).launch {
            gate.await()
            error("child")
          }
          "premature"
        }
        .refresh()
    runCurrent()
    assertNull(store.data.value)
    gate.complete(Unit)
    op.awaitFailed<IllegalStateException>()
    assertNull(store.data.value)
  }

  @Test
  fun `the keyed freshness window starts after admission`() = runTest {
    val data = testDataScope()
    val gate = CompletableDeferred<Unit>()
    val starts = mutableListOf<String>()
    val seen = mutableListOf<String>()
    val set =
      data.keyed(
        QueryStore.inMemoryByKey<String, String>(),
        Freshness.staleAfter(5.seconds),
        maxFetches = 1,
        listener = { key ->
          object : QueryListener {
            override fun fetchStart(forced: Boolean) {
              starts += key
            }
          }
        },
      ) { key ->
        seen += key
        if (key == "first") {
          gate.await()
        }
        key
      }
    val both = set.refresh(listOf("first", "second"))
    runCurrent()
    assertEquals(listOf("first"), starts)
    advanceTimeBy(10.seconds)
    gate.complete(Unit)
    both.awaitSucceeded()
    set.fetchIfStale("second").awaitSucceeded()
    assertEquals(listOf("first", "second"), seen)
    assertEquals(data.clock.now(), set.data("second").first()?.fetchedAt)
  }

  @Test
  fun `a throwing freshness rule leaves the existing observer watching`() = runTest {
    val data = testDataScope()
    val store = QueryStore.inMemory(Fetched("a", data.clock.now()))
    var broken = false
    val query =
      data.query(
        store,
        Freshness.dynamic { _, _ ->
          check(!broken)
          false
        },
      ) {
        "b"
      }
    backgroundScope.launch { query.stateAutoFetch.collect() }
    runCurrent()
    broken = true
    assertFailsWith<IllegalStateException> { query.stateAutoFetch.first() }
    broken = false
    store.clear()
    runCurrent()
    assertEquals("b", store.data.value?.value)
  }

  @Test
  fun `a slow failure policy does not erase a later failure on another key`() = runTest {
    val data = testDataScope()
    val records = mutableMapOf<String, FetchHoldOff>()
    val queries =
      RealKeyedDataQueries<String, String>(data.clock) { k, context ->
        records[k] = context.holdOff
        data.query(QueryStore.inMemory(), Freshness.NeverStale) { k } as RealDataQuery<String>
      }
    queries.data("a").first()
    queries.data("b").first()
    val window = HoldOffWindow(10.seconds, 10.seconds)
    val error = IllegalStateException("failure")
    val _ =
      records.getValue("a").failed(data.clock.now(), false, error) {
        data.clock.shift(1.seconds)
        val _ = records.getValue("b").failed(data.clock.now(), false, error) { window }
        window
      }
    assertTrue(records.getValue("b").holdsOff(data.clock.now(), true))
  }
}
