// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import dev.zacsweers.fieldspottr.data.core.FetchStatus.Idle
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlinx.coroutines.yield

/** An `invalidate()` call beside a fetch of the same query, in any order of their threads. */
@OptIn(ExperimentalAtomicApi::class)
class QueryInvalidationRaceTest {
  // Lincheck 4.0 can't rewrite the command that invalidate() queues, so the checker would try no
  // thread switch inside it. This one runs as rounds everywhere.
  @Test
  fun `a fetch beside an invalidation never leaves the old value stored as fresh`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val data = DataScope.Factory(onFailure = failures, clock = clock).create(scope)
      val store = QueryStore.inMemory(Fetched(CACHED, clock.now()))
      // What the server holds. A fetch reads it once and then takes a moment to return, which gives
      // the rounds on real threads room to invalidate in between.
      val server = AtomicReference(OLD)
      val query =
        data.query(store, Freshness.NeverStale) {
          val answer = server.load()
          yield()
          answer
        }
      idle()

      val refresh = actor { query.refresh() }
      // The server changes before the call, so a fetch that read the old value began before it
      val invalidation = actor {
        server.store(NEW)
        query.invalidate()
      }

      after {
        assertThat(refresh.result.state.value).isEqualTo(OperationState.Succeeded)
        assertThat(invalidation.result.state.value).isEqualTo(OperationState.Succeeded)
        val stored = store.data.value
        assertThat(stored).isNotNull()
        if (stored?.value != NEW) {
          // The fetch answered before the server changed. Its write comes before the mark that the
          // call queues behind it, whether it lands before the call or after.
          assertThat(stored?.value).isEqualTo(OLD)
          assertThat(stored?.invalidated).isNotNull().isTrue()
        }
        assertThat(query.status.value).isEqualTo(Idle)
        failures.assertNone()
      }
    }

  private companion object {
    const val CACHED = "cached"
    const val OLD = "old"
    const val NEW = "new"
  }
}
