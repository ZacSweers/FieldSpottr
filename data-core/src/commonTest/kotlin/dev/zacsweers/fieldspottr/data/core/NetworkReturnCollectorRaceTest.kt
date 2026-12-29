// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import dev.zacsweers.fieldspottr.data.core.FetchStatus.Idle
import dev.zacsweers.fieldspottr.data.core.testing.RaceLog
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/**
 * The network's return beside the first check of a query's first collector, in any order of their
 * threads.
 */
class NetworkReturnCollectorRaceTest {
  // Lincheck 4.0 can't rewrite the watcher of an auto-fetch collector, so the checker would try no
  // thread switch inside it. This one runs as rounds everywhere.
  @Test
  fun `a reconnect beside a first check that fails offline loads the value`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val online = MutableStateFlow(false)
      val data =
        DataScope.Factory(onFailure = failures, online = online, clock = clock).create(scope)
      // Whether each fetch found the network up
      val fetches = RaceLog<Boolean>()
      val asked = CompletableDeferred<Unit>()
      val query =
        data.query(QueryStore.inMemory<String>(), Freshness.NeverStale) {
          val up = online.value
          fetches.add(up)
          // The network returns once this fetch has missed it
          val _ = asked.complete(Unit)
          yield()
          check(up) { "Offline" }
          "loaded"
        }
      val seen = RaceLog<QueryState<String>>()

      val _ = actor { scope.launch { query.stateAutoFetch.collect { seen.add(it) } } }
      val _ = actor {
        asked.await()
        online.value = true
      }

      after {
        assertThat(fetches.all).containsExactly(false, true)
        val last = seen.all.last()
        assertThat(last.value to last.status).isEqualTo("loaded" to Idle)
        assertThat(query.status.value).isEqualTo(Idle)
        val _ = failures.assertSingle<IllegalStateException>()
      }
    }
}
