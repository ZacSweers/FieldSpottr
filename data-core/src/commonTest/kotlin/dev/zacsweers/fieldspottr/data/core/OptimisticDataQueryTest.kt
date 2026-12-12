// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import dev.zacsweers.fieldspottr.data.core.testing.Add
import dev.zacsweers.fieldspottr.data.core.testing.addOnce
import dev.zacsweers.fieldspottr.data.core.testing.awaitSucceeded
import dev.zacsweers.fieldspottr.data.core.testing.testDataScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest

class OptimisticDataQueryTest {
  @Test
  fun `a save updates the base while a queued mutation remains visible`() = runTest {
    val key = OutboxKey<Add>("tags")
    val data = testDataScope(online = false, senders = setOf(key.sender { _, _ -> }))
    val store = data.optimisticStore(key, QueryStore.inMemory<List<String>>(), ::addOnce)
    val query = data.query(store, Freshness.NeverStale) { emptyList() }
    val op: OutboxOperation = query.mutate(Add("queued"))
    op.stored.awaitSucceeded()
    query.save { listOf("saved") }.awaitSucceeded()
    val state = query.state.first()
    assertTrue(state.isSaving)
    assertEquals(listOf("saved", "queued"), state.value)
    assertEquals(store.pending.first(), query.pending.first())
    query.discard(op.id).awaitSucceeded()
    assertEquals(listOf("saved"), query.data.first()?.value)
    data.assertNoFailures()
  }

  @Test
  fun `both keyed overloads infer mutation type and share pending entries`() = runTest {
    val key = OutboxKey<KeyedMutation<String, Add>>("tags")
    val data = testDataScope(online = false, senders = setOf(key.sender { _, _ -> }))
    val stores =
      data.optimisticStores(
        key,
        QueryStore.inMemoryByKey<String, List<String>>(),
        apply = ::addOnce,
      )
    val fixed = data.keyed(stores, Freshness.NeverStale) { emptyList() }
    val dynamic = data.keyed(stores, { Freshness.NeverStale }) { emptyList() }
    val op = fixed.mutate("x", Add("a"))
    op.stored.awaitSucceeded()
    assertEquals(1, dynamic.pendingCount.first())
    assertEquals(op.id, dynamic.pending("x").first().single().id)
    assertTrue(fixed.pending("y").first().isEmpty())
    dynamic.discard(op.id).awaitSucceeded()
    assertEquals(0, fixed.pendingCount.first())
    data.assertNoFailures()
  }
}
