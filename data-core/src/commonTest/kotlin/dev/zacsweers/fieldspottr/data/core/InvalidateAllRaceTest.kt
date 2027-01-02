// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.TestKeyedFetch
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.yield

/**
 * `invalidateAll()` beside the first fetches of several keys, and beside another `invalidateAll()`,
 * in any order of their threads.
 */
@OptIn(ExperimentalAtomicApi::class)
class InvalidateAllRaceTest {
  // Lincheck 4.0 can't rewrite the command that invalidateAll() queues for a key in use, so the
  // checker would try no thread switch inside it. This one runs as rounds everywhere.
  @Test
  fun `keys fetched beside invalidateAll never keep a value from before it as fresh`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val data = DataScope.Factory(onFailure = failures, clock = clock).create(scope)
      val stores = QueryStore.inMemoryByKey<String, String>()
      val server = AtomicReference(OLD)
      val fetched = List(8) { "key$it" }
      // This key's fetch ends only after the race, so the key is surely in use during the call and
      // the call must invalidate its query. The final check can't tell, since the set's own record
      // of the call also makes a key with an older value fetch again.
      val held = fetched[3]
      val answering = CompletableDeferred<Unit>()
      val release = CompletableDeferred<Unit>()
      val values =
        data.keyed(stores, Freshness.NeverStale) { key ->
          val answer = server.load()
          if (key == held) {
            val _ = answering.complete(Unit)
            release.await()
          } else {
            yield()
          }
          answer
        }

      val refresh = actor { values.refresh(fetched) }
      val invalidation = actor {
        // No query uses this key, so only the set's own record of the call covers it. A fetch of
        // another key that ends meanwhile writes that record back unchanged. If the write-back read
        // the record before the call and stored it after, it would undo the call.
        stores(UNUSED).write(OLD, clock.now())
        // The call takes far less time than the fetches, so it waits until they're under way
        answering.await()
        server.store(NEW)
        values.invalidateAll()
      }

      after {
        val _ = release.complete(Unit)
        idle()
        assertThat(refresh.result.state.value).isEqualTo(OperationState.Succeeded)
        assertThat(invalidation.result.state.value).isEqualTo(OperationState.Succeeded)
        // The call invalidated this key's query, so its store holds the mark
        val marked = stores(held).data.value
        assertThat(marked?.value).isEqualTo(OLD)
        assertThat(marked?.invalidated).isEqualTo(true)

        // An unforced request fetches again wherever the old value is stored
        val keys = fetched + UNUSED
        val check = values.fetchIfStale(keys)
        idle()
        assertThat(check.state.value).isEqualTo(OperationState.Succeeded)
        assertThat(keys.associateWith { stores(it).data.value?.value })
          .isEqualTo(keys.associateWith { NEW })
        failures.assertNone()
      }
    }

  @Test
  fun `a value stored before one of two invalidateAll calls is stale after both`() = raceTest {
    val failures = TestFailures()
    val data = DataScope.Factory(onFailure = failures, clock = clock).create(scope)
    val stores = QueryStore.inMemoryByKey<String, String>()
    val fetch = TestKeyedFetch<String, String> { NEW }
    val values = data.keyed(stores, Freshness.NeverStale, fetch = fetch)

    val _ = actor { values.invalidateAll() }
    // The other call may have read the clock before this value's fetch time, so its record alone
    // would leave the value fresh
    val _ = actor {
      stores(UNUSED).write(OLD, clock.now())
      values.invalidateAll()
    }

    after {
      val check = values.fetchIfStale(UNUSED)
      idle()
      assertThat(check.state.value).isEqualTo(OperationState.Succeeded)
      assertThat(fetch.calls).containsExactly(UNUSED)
      assertThat(stores(UNUSED).data.value?.value).isEqualTo(NEW)
      failures.assertNone()
    }
  }

  private companion object {
    const val UNUSED = "unused"
    const val OLD = "old"
    const val NEW = "new"
  }
}
