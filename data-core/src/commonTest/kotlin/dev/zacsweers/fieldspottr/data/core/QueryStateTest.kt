// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import app.cash.turbine.test
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import dev.zacsweers.fieldspottr.data.core.FetchStatus.Failed
import dev.zacsweers.fieldspottr.data.core.FetchStatus.Fetching
import dev.zacsweers.fieldspottr.data.core.FetchStatus.Idle
import dev.zacsweers.fieldspottr.data.core.impl.keysHeld
import dev.zacsweers.fieldspottr.data.core.testing.HeldStoreReadQueryStore
import dev.zacsweers.fieldspottr.data.core.testing.HeldStoreReadQueryStore.HeldRead
import dev.zacsweers.fieldspottr.data.core.testing.LaggingQueryStore
import dev.zacsweers.fieldspottr.data.core.testing.MillisQueryStore
import dev.zacsweers.fieldspottr.data.core.testing.RecordingQueryStore
import dev.zacsweers.fieldspottr.data.core.testing.TestDataScope
import dev.zacsweers.fieldspottr.data.core.testing.TestFetch
import dev.zacsweers.fieldspottr.data.core.testing.TestKeyedFetch
import dev.zacsweers.fieldspottr.data.core.testing.awaitFailed
import dev.zacsweers.fieldspottr.data.core.testing.awaitSucceeded
import dev.zacsweers.fieldspottr.data.core.testing.testClock
import dev.zacsweers.fieldspottr.data.core.testing.testDataScope
import kotlin.test.Test
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * [DataQuery.state] and [KeyedDataQueries.state]: the values and statuses of `stateAutoFetch` for a
 * collector that starts no work.
 */
class QueryStateTest {
  private val offline = IllegalStateException("offline")
  // Returns how many calls have started, so each fetch returns a value of its own
  private val fetch: TestFetch<Int> = TestFetch { fetch.callCount }
  private lateinit var data: TestDataScope

  private fun TestScope.query(store: QueryStore<Int>): DataQuery<Int> {
    data = testDataScope(clock = testClock(START))
    return data.query(store, Freshness.staleAfter(1.hours), fetch = fetch)
  }

  @Test
  fun `collecting state starts no fetch for stale or unfetched or missing data`() = runTest {
    val stale = Fetched(0, START - 2.hours)
    val staleQuery = query(QueryStore.inMemory(stale))
    assertThat(staleQuery.state.first()).isEqualTo(QueryState(stale, Idle))

    val unfetched = Fetched(0, fetchedAt = null)
    val unfetchedQuery = query(QueryStore.inMemory(unfetched))
    assertThat(unfetchedQuery.state.first()).isEqualTo(QueryState(unfetched, Idle))

    val emptyQuery = query(QueryStore.inMemory())
    emptyQuery.state.test {
      assertThat(awaitItem()).isEqualTo(QueryState(null, Idle))
      advanceTimeBy(1.hours)
      expectNoEvents()
    }
    assertThat(fetch.callCount).isEqualTo(0)
  }

  @Test
  fun `state shows a refresh as the old value fetching then the new value idle`() = runTest {
    val query = query(QueryStore.inMemory(Fetched(0, START)))
    assertRefreshSequence(query)
  }

  @Test
  fun `state never shows idle before the new value from a store that lags`() = runTest {
    val store = LaggingQueryStore<Int>(lag = 1.seconds)
    store.delegate.update { Fetched(0, START) }
    val query = query(store)
    assertRefreshSequence(query)
  }

  @Test
  fun `state never shows the new value fetching from a store whose write returns late`() = runTest {
    val store = LaggingQueryStore<Int>(writeReturnsAfter = 1.seconds)
    store.delegate.update { Fetched(0, START) }
    val query = query(store)
    assertRefreshSequence(query)
  }

  @Test
  fun `state shows a refresh that only clears the stale flag as idle before its write returns`() =
    runTest {
      val store = LaggingQueryStore<Int>(writeReturnsAfter = 1.seconds)
      store.delegate.update { Fetched(1, START, invalidated = true) }
      val query = query(store)
      val seen = mutableListOf<QueryState<Int>>()
      backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
        query.state.collect { seen += it }
      }
      runCurrent()

      // The first fetch returns 1 at the stored time, so only the flag changes
      val refresh = query.refresh()
      runCurrent()
      assertThat(seen.last()).isEqualTo(QueryState(Fetched(1, START), Idle))

      refresh.awaitSucceeded()
      assertThat(seen)
        .containsExactly(
          QueryState(Fetched(1, START, invalidated = true), Idle),
          QueryState(Fetched(1, START, invalidated = true), Fetching(forced = true)),
          QueryState(Fetched(1, START), Idle),
        )
    }

  @Test
  fun `every collector of state over a store that lags shows the refresh in order`() = runTest {
    val store = LaggingQueryStore<Int>(lag = 1.seconds)
    store.delegate.update { Fetched(0, START) }
    val query = query(store)
    val seen = List(3) { mutableListOf<QueryState<Int>>() }
    for (list in seen) {
      backgroundScope.launch { query.state.collect { list += it } }
    }
    runCurrent()
    advanceTimeBy(1.minutes)

    fetch.hold()
    val refresh = query.refresh()
    runCurrent()
    fetch.release()
    refresh.awaitSucceeded()
    advanceTimeBy(5.seconds)

    for (list in seen) {
      assertThat(list)
        .containsExactly(
          QueryState(Fetched(0, START), Idle),
          QueryState(Fetched(0, START), Fetching(forced = true)),
          QueryState(Fetched(1, START + 1.minutes), Idle),
        )
    }
  }

  @Test
  fun `state over a store that lags shows nothing new while its new read waits`() = runTest {
    val lagging = LaggingQueryStore<Int>(lag = 1.seconds)
    lagging.delegate.update { Fetched(0, START) }
    val store = HeldStoreReadQueryStore(lagging)
    val query = query(store)
    val seen = mutableListOf<QueryState<Int>>()
    backgroundScope.launch { query.state.collect { seen += it } }
    runCurrent()
    advanceTimeBy(1.minutes)

    // The read that starts after the refresh waits, while the old read still delivers the write
    store.holdNextRead(HeldRead.BeforeSubscribe)
    fetch.hold()
    val refresh = query.refresh()
    runCurrent()
    fetch.release()
    refresh.awaitSucceeded()
    advanceTimeBy(5.seconds)

    assertThat(store.reads).isEqualTo(2)
    assertThat(seen)
      .containsExactly(
        QueryState(Fetched(0, START), Idle),
        QueryState(Fetched(0, START), Fetching(forced = true)),
      )

    store.release()
    advanceTimeBy(5.seconds)
    assertThat(seen)
      .containsExactly(
        QueryState(Fetched(0, START), Idle),
        QueryState(Fetched(0, START), Fetching(forced = true)),
        QueryState(Fetched(1, START + 1.minutes), Idle),
      )
  }

  @Test
  fun `a second refresh overtakes a delayed read of the first response`() = runTest {
    val store = HeldStoreReadQueryStore(QueryStore.inMemory(Fetched(0, START)))
    val query = query(store)
    val seen = mutableListOf<QueryState<Int>>()
    backgroundScope.launch { query.state.collect { seen += it } }
    runCurrent()

    // The replacement subscription has read the first answer but hasn't delivered it.
    store.holdNextRead(HeldRead.AfterFirstValue)
    query.refresh().awaitSucceeded()
    runCurrent()
    assertThat(store.reads).isEqualTo(2)

    query.refresh().awaitSucceeded()
    runCurrent()
    assertThat(seen.last()).isEqualTo(QueryState(Fetched(2, START), Idle))
    val beforeRelease = seen.toList()
    store.release()
    runCurrent()
    assertThat(seen).isEqualTo(beforeRelease)
  }

  @Test
  fun `state shows a failed refresh with the value it keeps`() = runTest {
    val seed = Fetched(0, START)
    val query = query(QueryStore.inMemory(seed))
    fetch.respond = { throw offline }

    query.state.test {
      assertThat(awaitItem()).isEqualTo(QueryState(seed, Idle))
      fetch.hold()
      val refresh = query.refresh()
      assertThat(awaitItem()).isEqualTo(QueryState(seed, Fetching(forced = true)))
      fetch.release()
      assertThat(awaitItem()).isEqualTo(QueryState(seed, Failed(offline)))
      refresh.awaitFailed<IllegalStateException>()
      expectNoEvents()
    }
    // A later collector starts from the status as it is
    assertThat(query.state.first()).isEqualTo(QueryState(seed, Failed(offline)))
    assertThat(fetch.callCount).isEqualTo(1)
    data.fetchFailures.take()
  }

  @Test
  fun `the first state value shows a fetch that already runs`() = runTest {
    val seed = Fetched(0, START)
    val query = query(QueryStore.inMemory(seed))
    fetch.hold()
    val refresh = query.refresh()
    runCurrent()

    query.state.test {
      assertThat(awaitItem()).isEqualTo(QueryState(seed, Fetching(forced = true)))
      fetch.release()
      assertThat(awaitItem()).isEqualTo(QueryState(Fetched(1, START), Idle))
    }
    refresh.awaitSucceeded()
  }

  @Test
  fun `state shows the fetch that a collector of stateAutoFetch starts`() = runTest {
    val query = query(QueryStore.inMemory())
    fetch.hold()

    query.state.test {
      assertThat(awaitItem()).isEqualTo(QueryState(null, Idle))
      val screen = backgroundScope.launch { query.stateAutoFetch.collect {} }
      assertThat(awaitItem()).isEqualTo(QueryState(null, Fetching(forced = false)))
      fetch.release()
      assertThat(awaitItem()).isEqualTo(QueryState(Fetched(1, START), Idle))
      screen.cancelAndJoin()
      expectNoEvents()
    }
    assertThat(fetch.callCount).isEqualTo(1)
  }

  @Test
  fun `a collector of state fetches nothing when the value goes away`() = runTest {
    val store = QueryStore.inMemory(Fetched(0, START))
    val query = query(store)

    query.state.test {
      assertThat(awaitItem()).isEqualTo(QueryState(Fetched(0, START), Idle))
      // A collector of stateAutoFetch would fetch again here
      store.update { null }
      assertThat(awaitItem()).isEqualTo(QueryState(null, Idle))
      store.update { Fetched(5, fetchedAt = null) }
      assertThat(awaitItem()).isEqualTo(QueryState(Fetched(5, fetchedAt = null), Idle))
      store.invalidate()
      assertThat(awaitItem())
        .isEqualTo(QueryState(Fetched(5, fetchedAt = null, invalidated = true), Idle))
      advanceTimeBy(1.hours)
      expectNoEvents()
    }
    assertThat(fetch.callCount).isEqualTo(0)
  }

  @Test
  fun `a collector of state starts no watcher and fetches nothing on a reconnect`() = runTest {
    val query = query(QueryStore.inMemory(Fetched(0, START - 2.hours)))
    fetch.respond = { throw offline }
    query.fetchIfStale().awaitFailed<IllegalStateException>()
    data.fetchFailures.take()
    fetch.respond = { fetch.callCount }

    val collector = backgroundScope.launch { query.state.collect {} }
    runCurrent()
    // Nothing collects the network state for this collector
    assertThat(data.online.subscriptionCount.value).isEqualTo(0)
    data.online.value = false
    runCurrent()
    data.online.value = true
    runCurrent()
    advanceTimeBy(1.hours)

    // A collector of stateAutoFetch would fetch again after the reconnect, since the last fetch
    // failed
    assertThat(fetch.callCount).isEqualTo(1)
    assertThat(query.status.value).isEqualTo(Failed(offline))
    collector.cancelAndJoin()
  }

  @Test
  fun `state collectors read the store themselves and the query reads nothing for them`() =
    runTest {
      val store = RecordingQueryStore(QueryStore.inMemory(Fetched(0, START)))
      val query = query(store)
      val collectors = List(3) { backgroundScope.launch { query.state.collect {} } }
      runCurrent()
      assertThat(store.dataCollections).isEqualTo(3)

      query.refresh().awaitSucceeded()
      runCurrent()

      // Each collector read the store once more after the fetch wrote. The fetch made no read to
      // share, which it makes only for collectors of stateAutoFetch, so the query kept no copy of
      // the value.
      assertThat(store.dataCollections).isEqualTo(6)
      collectors.forEach { it.cancelAndJoin() }

      // Nothing was counted, so nothing is left to stop: a later fetch reads nothing
      query.refresh().awaitSucceeded()
      assertThat(store.dataCollections).isEqualTo(6)
    }

  @Test
  fun `a collector of state beside a collector of stateAutoFetch shows the same order`() = runTest {
    val store = RecordingQueryStore(QueryStore.inMemory(Fetched(0, START)))
    val query = query(store)
    val active = mutableListOf<QueryState<Int>>()
    val passive = mutableListOf<QueryState<Int>>()
    backgroundScope.launch { query.stateAutoFetch.collect { active += it } }
    backgroundScope.launch { query.state.collect { passive += it } }
    runCurrent()
    advanceTimeBy(1.minutes)

    fetch.hold()
    val refresh = query.refresh()
    runCurrent()
    fetch.release()
    refresh.awaitSucceeded()
    runCurrent()

    // Both line up with the one record the fetch left, so both show the same order
    assertThat(passive)
      .containsExactly(
        QueryState(Fetched(0, START), Idle),
        QueryState(Fetched(0, START), Fetching(forced = true)),
        QueryState(Fetched(1, START + 1.minutes), Idle),
      )
    assertThat(active).isEqualTo(passive)
  }

  @Test
  fun `a collector of state that leaves keeps the watcher of a collector of stateAutoFetch`() =
    runTest {
      val store = QueryStore.inMemory(Fetched(0, START))
      val query = query(store)
      val screen = backgroundScope.launch { query.stateAutoFetch.collect {} }
      runCurrent()
      val passive = backgroundScope.launch { query.state.collect {} }
      runCurrent()
      passive.cancelAndJoin()

      // The screen's watcher still runs, so a value that goes away is fetched again
      store.update { null }
      runCurrent()
      assertThat(fetch.callCount).isEqualTo(1)
      assertThat(store.data.value).isEqualTo(Fetched(1, START))
      screen.cancelAndJoin()
    }

  @Test
  fun `a key's state shows its value with its status and starts no fetch`() = runTest {
    val keyedFetch = TestKeyedFetch<String, String> { key -> "$key!" }
    val stores = QueryStore.inMemoryByKey<String, String>()
    val values =
      testDataScope(clock = testClock(START))
        .keyed(store = stores, freshness = Freshness.staleAfter(1.hours), fetch = keyedFetch)

    values.state("a").test {
      assertThat(awaitItem()).isEqualTo(QueryState(null, Idle))
      runCurrent()
      assertThat(keyedFetch.callCount).isEqualTo(0)

      keyedFetch.hold()
      val refresh = values.refresh("a")
      assertThat(awaitItem()).isEqualTo(QueryState(null, Fetching(forced = true)))
      keyedFetch.release()
      assertThat(awaitItem()).isEqualTo(QueryState(Fetched("a!", START), Idle))
      refresh.awaitSucceeded()
      expectNoEvents()
    }
  }

  @Test
  fun `each key's state follows only its own key`() = runTest {
    val keyedFetch = TestKeyedFetch<String, String> { key -> "$key!" }
    val values =
      testDataScope(clock = testClock(START))
        .keyed(
          store = QueryStore.inMemoryByKey<String, String>(),
          freshness = Freshness.staleAfter(1.hours),
          fetch = keyedFetch,
        )
    val a = mutableListOf<QueryState<String>>()
    val b = mutableListOf<QueryState<String>>()
    backgroundScope.launch { values.state("a").collect { a += it } }
    backgroundScope.launch { values.state("b").collect { b += it } }
    runCurrent()

    keyedFetch.hold()
    val refresh = values.refresh("a")
    runCurrent()
    keyedFetch.release()
    refresh.awaitSucceeded()
    runCurrent()

    val nothing = QueryState<String>(null, Idle)
    assertThat(a)
      .containsExactly(
        nothing,
        QueryState<String>(null, Fetching(forced = true)),
        QueryState(Fetched("a!", START), Idle),
      )
    assertThat(b).containsExactly(nothing)
    assertThat(keyedFetch.calls).containsExactly("a")
  }

  @Test
  fun `collecting a key's state keeps its query until the collector leaves`() = runTest {
    val values =
      testDataScope(clock = testClock(START))
        .keyed(
          store = QueryStore.inMemoryByKey<String, String>(),
          freshness = Freshness.staleAfter(1.hours),
          fetch = TestKeyedFetch { key -> "$key!" },
        )

    val collector = backgroundScope.launch { values.state("a").collect {} }
    runCurrent()
    assertThat(values.keysHeld).isEqualTo(1)

    collector.cancelAndJoin()
    assertThat(values.keysHeld).isEqualTo(0)
  }

  /**
   * Refreshes [query] a minute after [START], over a stored 0 that's fresh, and checks that its
   * `state` shows exactly the old value idle, then fetching, then the new value idle.
   */
  private suspend fun TestScope.assertRefreshSequence(query: DataQuery<Int>) {
    query.state.test {
      assertThat(awaitItem()).isEqualTo(QueryState(Fetched(0, START), Idle))
      advanceTimeBy(1.minutes)
      fetch.hold()
      val refresh = query.refresh()
      assertThat(awaitItem()).isEqualTo(QueryState(Fetched(0, START), Fetching(forced = true)))
      fetch.release()
      assertThat(awaitItem()).isEqualTo(QueryState(Fetched(1, START + 1.minutes), Idle))
      refresh.awaitSucceeded()
      advanceTimeBy(5.seconds)
      expectNoEvents()
    }
  }

  @Test
  fun `state never shows a mark the store delivers late as idle before the new value`() = runTest {
    val store = LaggingQueryStore<Int>(lag = 1.seconds, writeReturnsAfter = 2.seconds)
    val cached = Fetched(0, START - 2.hours)
    store.delegate.update { cached }
    val query = query(store)
    val seen = mutableListOf<QueryState<Int>>()
    backgroundScope.launch { query.state.collect { seen += it } }
    runCurrent()

    fetch.hold()
    val refresh = query.invalidateAndRefresh()
    runCurrent()
    fetch.release()
    refresh.awaitSucceeded()
    advanceTimeBy(10.seconds)

    assertThat(seen).doesNotContain(QueryState(cached.copy(invalidated = true), Idle))
    assertThat(seen.last()).isEqualTo(QueryState(Fetched(1, START), Idle))
  }

  @Test
  fun `state never shows a takeover's late mark as idle before the new value`() = runTest {
    val store = LaggingQueryStore<Int>(lag = 1.seconds, writeReturnsAfter = 2.seconds)
    val cached = Fetched(0, START - 2.hours)
    store.delegate.update { cached }
    val query = query(store)
    val seen = mutableListOf<QueryState<Int>>()
    backgroundScope.launch { query.state.collect { seen += it } }
    runCurrent()

    fetch.hold()
    val background = query.fetchIfStale()
    runCurrent()
    advanceTimeBy(5.seconds)
    query.invalidateAndRefresh()
    runCurrent()
    fetch.release()
    background.awaitSucceeded()
    advanceTimeBy(10.seconds)

    assertThat(seen).doesNotContain(QueryState(cached.copy(invalidated = true), Idle))
    assertThat(seen.last()).isEqualTo(QueryState(Fetched(2, START + 5.seconds), Idle))
  }

  @Test
  fun `state never shows a late mark as idle when it ties with the new value's stamp`() = runTest {
    val store = LaggingQueryStore<Int>(lag = 1.seconds, writeReturnsAfter = 2.seconds)
    val cached = Fetched(0, START)
    store.delegate.update { cached }
    val query = query(store)
    val seen = mutableListOf<QueryState<Int>>()
    backgroundScope.launch { query.state.collect { seen += it } }
    runCurrent()

    // The refresh fetches at the cached value's time, and the second call marks its write
    fetch.hold()
    val refresh = query.invalidateAndRefresh()
    runCurrent()
    query.invalidate()
    runCurrent()
    fetch.release()
    refresh.awaitSucceeded()
    advanceTimeBy(10.seconds)

    assertThat(seen).doesNotContain(QueryState(cached.copy(invalidated = true), Idle))
    assertThat(seen.last()).isEqualTo(QueryState(Fetched(1, START, invalidated = true), Idle))
  }

  @Test
  fun `a fetch over a store that keeps milliseconds never shows its value as fetching`() = runTest {
    val clock = testClock(START)
    // Finer than a millisecond, like Clock.System on the JVM or iOS
    clock.shift(500.microseconds)
    data = testDataScope(clock = clock)
    val query =
      data.query(MillisQueryStore(Fetched(1, START)), Freshness.staleAfter(1.hours), fetch = fetch)
    advanceTimeBy(1.minutes)
    val seen = mutableListOf<QueryState<Int>>()
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
      query.state.collect { seen += it }
    }
    runCurrent()

    fetch.hold()
    val refresh = query.refresh()
    runCurrent()
    fetch.release()
    refresh.awaitSucceeded()
    runCurrent()
    assertThat(seen)
      .containsExactly(
        QueryState(Fetched(1, START), Idle),
        QueryState(Fetched(1, START), Fetching(forced = true)),
        QueryState(Fetched(1, START + 1.minutes), Idle),
      )
  }

  private companion object {
    val START: Instant = Instant.parse("2026-06-10T12:00:00Z")
  }
}
