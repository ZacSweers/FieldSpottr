// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.isEqualTo
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.TestKeyedFetch
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.test.Test

/** A keyed set's `maxFetches` limit as fetches end and are replaced, in any order of threads. */
class MaxFetchesRaceTest {
  @Test
  fun `a waiting fetch replaced as its turn comes leaves the turn to the next fetch`() = raceTest {
    val failures = TestFailures()
    val data = DataScope.Factory(onFailure = failures, clock = clock).create(scope)
    val fetch = TestKeyedFetch<String, String> { it }
    val stores = QueryStore.inMemoryByKey<String, String>()
    val values = data.keyed(stores, Freshness.NeverStale, maxFetches = 1, fetch = fetch)
    fetch.hold()
    // The checker can't find this command's key once an actor's release lets the command settle, so
    // the key stays behind. No later command runs on this query, so that changes nothing here.
    val running = values.refresh("running")
    idle()

    // The check's fetch waits for the running one, and gets its turn from the release
    val check = actor {
      val check = values.fetchIfStale("waiting")
      fetch.release()
      check
    }
    // Takes over the check, which cancels the check's own fetch, whether it still waits for its
    // turn or just got it
    val refresh = actor { values.refresh("waiting") }

    after {
      val next = values.refresh("next")
      idle()
      listOf(running, check.result, refresh.result, next).forEach {
        assertThat(it.state.value).isEqualTo(OperationState.Succeeded)
      }
      // Each one fetched, since a request that gave up its turn would leave its key empty
      listOf("running", "waiting", "next").forEach {
        assertThat(stores(it).data.value?.value).isEqualTo(it)
      }
      assertThat(fetch.maxRunning).isEqualTo(1)
      failures.assertNone()
    }
  }
}
