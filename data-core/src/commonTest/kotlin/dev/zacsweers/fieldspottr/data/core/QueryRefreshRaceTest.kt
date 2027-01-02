// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import dev.zacsweers.fieldspottr.data.core.FetchStatus.Idle
import dev.zacsweers.fieldspottr.data.core.testing.RecordingQueryStore
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.TestFetch
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.yield

/**
 * Forced refreshes of one query beside each other and beside a staleness check, in any order of
 * their threads.
 */
@OptIn(ExperimentalAtomicApi::class, ExperimentalCoroutinesApi::class)
class QueryRefreshRaceTest {
  @Test
  fun `a refresh beside a staleness check stores what the server held after the call`() = raceTest {
    val failures = TestFailures()
    val data = DataScope.Factory(onFailure = failures, clock = clock).create(scope)
    // Never fetched, so the check fetches too
    val store = QueryStore.inMemory(Fetched(CACHED, fetchedAt = null))
    val server = AtomicReference(OLD)
    val query =
      data.query(store, Freshness.NeverStale) {
        val answer = server.load()
        // Gives the rounds on real threads room to refresh before the old answer returns
        yield()
        answer
      }
    idle()

    val check = actor { query.fetchIfStale() }
    // The only forced request, so it can't share a fetch that began before it
    val refresh = actor {
      server.store(NEW)
      query.refresh()
    }

    after {
      assertThat(check.result.state.value).isEqualTo(OperationState.Succeeded)
      assertThat(refresh.result.state.value).isEqualTo(OperationState.Succeeded)
      assertThat(store.data.value?.value).isEqualTo(NEW)
      assertThat(store.data.value?.invalidated).isEqualTo(false)
      assertThat(query.status.value).isEqualTo(Idle)
      failures.assertNone()
    }
  }

  @Test
  fun `two refreshes that find a running staleness check share one forced fetch`() = raceTest {
    val failures = TestFailures()
    val data = DataScope.Factory(onFailure = failures, clock = clock).create(scope)
    val store = QueryStore.inMemory(Fetched(CACHED, fetchedAt = null))
    val forcedFetches = AtomicInt(0)
    val listener =
      object : QueryListener {
        override fun fetchStart(forced: Boolean) {
          if (forced) {
            val _ = forcedFetches.incrementAndFetch()
          }
        }
      }
    val fetch = TestFetch { NEW }
    // Held until both refreshes returned, so the first one's fetch can't settle before the second
    fetch.hold()
    val query = data.query(store, Freshness.NeverStale, listener = listener, fetch = fetch)
    idle()

    // A check that hasn't started can't be taken over, so both refreshes wait until it runs
    val checking = CompletableDeferred<Operation>()
    val first = actor {
      val check = query.fetchIfStale()
      val _ = check.state.first { it == OperationState.Running }
      val _ = checking.complete(check)
      query.refresh()
    }
    val second = actor {
      val _ = checking.await()
      query.refresh()
    }

    after {
      idle()
      // A takeover doesn't wait for the check's own fetch, which is still held here
      assertThat(forcedFetches.load()).isEqualTo(1)
      fetch.release()
      idle()
      listOf(checking.getCompleted(), first.result, second.result).forEach {
        assertThat(it.state.value).isEqualTo(OperationState.Succeeded)
      }
      assertThat(forcedFetches.load()).isEqualTo(1)
      assertThat(store.data.value?.value).isEqualTo(NEW)
      assertThat(query.status.value).isEqualTo(Idle)
      failures.assertNone()
    }
  }

  // Lincheck 4.0 can't rewrite the command that invalidate() queues, so the checker would try no
  // thread switch inside it. This one runs as rounds everywhere.
  @Test
  fun `a refresh that an invalidating one replaces settles with the newer fetch`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val data = DataScope.Factory(onFailure = failures, clock = clock).create(scope)
      val backing = QueryStore.inMemory(Fetched(CACHED, clock.now()))
      val store = RecordingQueryStore(backing)
      val server = AtomicReference(OLD)
      val requested = CompletableDeferred<Unit>()
      val query =
        data.query(store, Freshness.NeverStale) {
          val answer = server.load()
          if (answer == OLD) {
            // Still running when the newer refresh is requested, so that one always replaces it
            requested.await()
          }
          answer
        }
      idle()

      val shownAtSettle = AtomicReference<String?>(null)
      val replaced = actor {
        val handle = query.refresh()
        val _ = handle.state.first { it is OperationState.Terminal }
        shownAtSettle.store(store.data.first()?.value)
        handle
      }
      val newer = actor {
        server.store(NEW)
        val handle = query.invalidateAndRefresh()
        val _ = requested.complete(Unit)
        handle
      }

      after {
        assertThat(replaced.result.state.value).isEqualTo(OperationState.Succeeded)
        assertThat(newer.result.state.value).isEqualTo(OperationState.Succeeded)
        // A replaced fetch never writes, and its handle settles only with the fetch it follows
        assertThat(store.writes.map { it.value }.distinct()).containsExactly(NEW)
        assertThat(shownAtSettle.load()).isEqualTo(NEW)
        assertThat(backing.data.value?.value).isEqualTo(NEW)
        assertThat(backing.data.value?.invalidated).isEqualTo(false)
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
