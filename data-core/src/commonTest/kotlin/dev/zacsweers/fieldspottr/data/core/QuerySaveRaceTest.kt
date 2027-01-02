// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.yield

/** An `invalidate()` call beside a save on the same query, in any order of their threads. */
@OptIn(ExperimentalAtomicApi::class)
class QuerySaveRaceTest {
  // Lincheck 4.0 can't rewrite the command that invalidate() queues, so the checker would try no
  // thread switch inside it. This one runs as rounds everywhere.
  @Test
  fun `a save beside an invalidation never leaves its old answer stored as fresh`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val data = DataScope.Factory(onFailure = failures, clock = clock).create(scope)
      val store = QueryStore.inMemory(Fetched(CACHED, clock.now()))
      // What the server answers. A save reads it once and then takes a moment to return, which
      // gives the rounds on real threads room to invalidate in between.
      val server = AtomicReference(OLD)
      val query = data.query(store, Freshness.NeverStale) { error("Nothing fetches here") }
      idle()

      val invalidated = AtomicBoolean(false)
      val calledAfter = AtomicBoolean(false)
      val save = actor {
        // Read before the call. The query counts a save as started just before its block runs, so
        // the block could find the flag set in a save that started before the invalidation.
        calledAfter.store(invalidated.load())
        query.save {
          val answer = server.load()
          yield()
          answer
        }
      }
      // The server changes before the call, so a save that got the old answer began before it
      val invalidation = actor {
        server.store(NEW)
        val mark = query.invalidate()
        invalidated.store(true)
        mark
      }

      after {
        assertThat(save.result.state.value).isEqualTo(OperationState.Succeeded)
        assertThat(invalidation.result.state.value).isEqualTo(OperationState.Succeeded)
        val stored = store.data.value
        assertThat(stored).isNotNull()
        if (stored?.value != NEW) {
          // The save got its answer before the server changed. Its write comes before the mark that
          // the call queues behind it, whether it lands before the call or after.
          assertThat(stored?.value).isEqualTo(OLD)
          assertThat(stored?.invalidated).isNotNull().isTrue()
        }
        if (calledAfter.load()) {
          assertThat(stored?.value).isEqualTo(NEW)
          assertThat(stored?.invalidated).isNotNull().isFalse()
        }
        failures.assertNone()
      }
    }

  // Runs as rounds for the same reason as the race above
  @Test
  fun `a save that starts after an invalidate call returned ends fresh wherever it queued`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val data = DataScope.Factory(onFailure = failures, clock = clock).create(scope)
      val store = QueryStore.inMemory(Fetched(CACHED, clock.now()))
      val query = data.query(store, Freshness.NeverStale) { error("Nothing fetches here") }
      val release = CompletableDeferred<Unit>()
      val held = query.save {
        release.await()
        OLD
      }
      idle()

      // Queues ahead of the mark or behind it, or runs once both are done
      val save = actor { query.save { NEW } }
      val invalidation = actor {
        val mark = query.invalidate()
        // Nothing behind the held save starts before this
        release.complete(Unit)
        mark
      }

      after {
        assertThat(held.state.value).isEqualTo(OperationState.Succeeded)
        assertThat(save.result.state.value).isEqualTo(OperationState.Succeeded)
        assertThat(invalidation.result.state.value).isEqualTo(OperationState.Succeeded)
        val stored = store.data.value
        assertThat(stored?.value).isEqualTo(NEW)
        assertThat(stored?.invalidated).isNotNull().isFalse()
        failures.assertNone()
      }
    }

  private companion object {
    const val CACHED = "cached"
    const val OLD = "old"
    const val NEW = "new"
  }
}
