// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.isEqualTo
import dev.zacsweers.fieldspottr.data.core.FetchStatus.Idle
import dev.zacsweers.fieldspottr.data.core.impl.keysHeld
import dev.zacsweers.fieldspottr.data.core.testing.RaceLog
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.TestKeyedFetch
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.test.Test
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** The last collector of a key's query leaving as others arrive, in any order of their threads. */
class LastCollectorRaceTest {
  // Lincheck 4.0 can't rewrite the watcher of an auto-fetch collector, so the checker would try no
  // thread switch inside it. This one runs as rounds everywhere.
  @Test
  fun `collectors that arrive as the last one leaves share a watcher that leaves with them`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val online = MutableStateFlow(true)
      // No senders, since an outbox collects the network too
      val data =
        DataScope.Factory(onFailure = failures, online = online, clock = clock).create(scope)
      val stores = QueryStore.inMemoryByKey<String, String>()
      val fetch = TestKeyedFetch<String, String> { "loaded" }
      val values = data.keyed(stores, Freshness.NeverStale, fetch = fetch)
      val leaving = scope.launch { values.stateAutoFetch("k").collect {} }
      idle()
      assertThat(online.subscriptionCount.value).isEqualTo(1)
      val seen = RaceLog<QueryState<String>>()

      val _ = actor { leaving.cancelAndJoin() }
      // Several, so that in most rounds one of them meets the one that leaves
      val arriving =
        List(ARRIVALS) {
          actor { scope.launch { values.stateAutoFetch("k").collect { seen.add(it) } } }
        }

      after {
        assertThat(values.keysHeld).isEqualTo(1)
        assertThat(online.subscriptionCount.value).isEqualTo(1)
        assertThat(fetch.callCount).isEqualTo(1)

        // Their watcher still runs, so a value that goes away is fetched again
        stores("k").update { null }
        idle()
        assertThat(fetch.callCount).isEqualTo(2)
        val last = seen.all.last()
        assertThat(last.value to last.status).isEqualTo("loaded" to Idle)

        arriving.forEach { it.result.cancel() }
        idle()
        assertThat(values.keysHeld).isEqualTo(0)
        assertThat(online.subscriptionCount.value).isEqualTo(0)
        failures.assertNone()
      }
    }

  private companion object {
    const val ARRIVALS = 3
  }
}
