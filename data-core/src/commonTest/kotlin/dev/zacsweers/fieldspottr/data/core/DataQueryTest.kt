// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotSameInstanceAs
import assertk.assertions.isSameInstanceAs
import dev.zacsweers.fieldspottr.data.core.testing.RecordingQueryStore
import dev.zacsweers.fieldspottr.data.core.testing.TestDataScope
import dev.zacsweers.fieldspottr.data.core.testing.TestFetch
import dev.zacsweers.fieldspottr.data.core.testing.assertCancelled
import dev.zacsweers.fieldspottr.data.core.testing.assertRunning
import dev.zacsweers.fieldspottr.data.core.testing.assertSucceeded
import dev.zacsweers.fieldspottr.data.core.testing.awaitFailed
import dev.zacsweers.fieldspottr.data.core.testing.awaitSucceeded
import dev.zacsweers.fieldspottr.data.core.testing.clearFetched
import dev.zacsweers.fieldspottr.data.core.testing.invalidateFetched
import dev.zacsweers.fieldspottr.data.core.testing.testClock
import dev.zacsweers.fieldspottr.data.core.testing.testDataScope
import dev.zacsweers.fieldspottr.data.core.testing.testDataScopeFactory
import dev.zacsweers.fieldspottr.data.core.testing.writeFetched
import kotlin.test.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

class DataQueryTest {

  private val stored = MutableStateFlow<Fetched<Int>?>(null)
  // No invalidate, so these tests cover the default that rewrites the value with a stale time
  private val store =
    QueryStore.of(
      stored,
      clear = stored::clearFetched,
      write = { fetched, keepsStored ->
        stored.writeFetched(fetched, keepsStored)
      },
      invalidate = stored::invalidateFetched,
    )
  // One more than what is stored, so each fetch stores a value of its own
  private val fetch = TestFetch { (stored.value?.value ?: 0) + 1 }
  private lateinit var data: TestDataScope

  private fun TestScope.dataQuery(
    freshness: Freshness = Freshness.staleAfter(1.hours)
  ): DataQuery<Int> {
    data = testDataScope(clock = testClock(START))
    return data.query(store = store, freshness = freshness, fetch = fetch)
  }

  @Test
  fun `stored fetch time inside the window skips the fetch`() = runTest {
    stored.value = Fetched(1, START - 10.minutes)
    val query = dataQuery()

    assertThat(query.dataAutoFetch.values().first()).isEqualTo(1)
    // Joins the freshness check the collector already started. The test awaits the handle because
    // advanceUntilIdle() skips backgroundScope work.
    query.requestFetch(force = false).await()
    assertThat(fetch.callCount).isEqualTo(0)
  }

  @Test
  fun `a collector that takes the first value and leaves still starts the check`() = runTest {
    val query = dataQuery()

    assertThat(query.dataAutoFetch.first()).isEqualTo(null)
    // The check is a command of its own, so it runs although the collector is gone
    testScheduler.runCurrent()

    assertThat(fetch.callCount).isEqualTo(1)
    assertThat(stored.value).isEqualTo(Fetched(1, START))
  }

  // A UI toolkit like Compose restarts a collection when it gets a new flow instance
  @Test
  fun `each read flow is the same instance on every read`() = runTest {
    val query = dataQuery()

    assertThat(query.state).isSameInstanceAs(query.state)
    assertThat(query.stateAutoFetch).isSameInstanceAs(query.stateAutoFetch)
    assertThat(query.data).isSameInstanceAs(query.data)
    assertThat(query.dataAutoFetch).isSameInstanceAs(query.dataAutoFetch)
  }

  @Test
  fun `stored fetch time past the window fetches and stores the clock time`() = runTest {
    stored.value = Fetched(1, START - 2.hours)
    val query = dataQuery()

    assertThat(query.dataAutoFetch.first { it?.value == 2 }).isEqualTo(Fetched(2, START))
    assertThat(fetch.callCount).isEqualTo(1)
  }

  @Test
  fun `stored fetch time ahead of the clock counts as stale`() = runTest {
    stored.value = Fetched(1, START + 1.hours)
    val query = dataQuery()

    query.dataAutoFetch.first { it?.value == 2 }
    assertThat(fetch.callCount).isEqualTo(1)
  }

  @Test
  fun `an emptied store fetches again while collected`() = runTest {
    val query = dataQuery()

    backgroundScope.launch { query.dataAutoFetch.collect {} }
    query.dataAutoFetch.first { it?.value == 1 }
    // Lets the collector see the value. The flow conflates away a value cleared before that.
    testScheduler.runCurrent()
    stored.value = null
    // Waits on the store itself, so only the running collector can have started the fetch
    stored.first { it != null }
    assertThat(fetch.callCount).isEqualTo(2)
  }

  @Test
  fun `dynamic freshness is asked on every check with the query's clock`() = runTest {
    stored.value = Fetched(1, START - 10.minutes)
    var window = 1.hours
    var checkedAt: Instant? = null
    val query =
      dataQuery(
        freshness =
          Freshness.dynamic { fetchedAt, now ->
            checkedAt = now
            now - fetchedAt >= window
          }
      )

    query.dataAutoFetch.first()
    query.requestFetch(force = false).await()
    assertThat(fetch.callCount).isEqualTo(0)
    assertThat(checkedAt).isEqualTo(START)

    window = 5.minutes
    query.dataAutoFetch.first { it?.value == 2 }
    assertThat(fetch.callCount).isEqualTo(1)
  }

  @Test
  fun `collectors join the fetch in flight`() = runTest {
    fetch.hold()
    val query = dataQuery()

    val collectors = List(2) { async { query.dataAutoFetch.first { it?.value == 1 } } }
    testScheduler.runCurrent()
    fetch.release()
    collectors.awaitAll()
    assertThat(fetch.callCount).isEqualTo(1)
  }

  @Test
  fun `a forced request fetches even when the data is fresh`() = runTest {
    stored.value = Fetched(1, START - 10.minutes)
    val query = dataQuery()

    assertThat(query.requestFetch(force = true).await()).isEqualTo(OperationState.Succeeded)
    assertThat(fetch.callCount).isEqualTo(1)
    assertThat(stored.value).isEqualTo(Fetched(2, START))
  }

  @Test
  fun `failed fetch fails the handle and reports the cause`() = runTest {
    fetch.respond = { error("fetch failed") }
    val query = dataQuery()

    assertThat(query.requestFetch(force = true).await()).isInstanceOf<OperationState.Failed>()
    assertThat(query.status.value).isInstanceOf<FetchStatus.Failed>()
    data.fetchFailures.assertSingle<IllegalStateException>()
    assertThat(stored.value).isEqualTo(null)
  }

  @Test
  fun `invalidate marks the data stale without fetching`() = runTest {
    stored.value = Fetched(1, START - 10.minutes)
    val query = dataQuery()

    assertThat(query.invalidate().await()).isEqualTo(OperationState.Succeeded)
    assertThat(fetch.callCount).isEqualTo(0)
    assertThat(stored.value).isEqualTo(Fetched(1, START - 10.minutes, invalidated = true))
    assertThat(query.dataAutoFetch.first { it?.value == 2 }).isEqualTo(Fetched(2, START))
    assertThat(fetch.callCount).isEqualTo(1)
  }

  @Test
  fun `an invalidated value fetched a moment ago is stale`() = runTest {
    stored.value = Fetched(1, START, invalidated = true)
    val query = dataQuery()

    assertThat(query.dataAutoFetch.first { it?.value == 2 }).isEqualTo(Fetched(2, START))
    assertThat(fetch.callCount).isEqualTo(1)
  }

  @Test
  fun `data on screen that drops to a value never fetched fetches again at once`() = runTest {
    stored.value = Fetched(1, START)
    val query = dataQuery()
    backgroundScope.launch { query.dataAutoFetch.collect {} }
    testScheduler.runCurrent()
    assertThat(fetch.callCount).isEqualTo(0)

    // Like local changes over a truth that a capped store evicted
    stored.value = Fetched(5, fetchedAt = null)
    testScheduler.runCurrent()

    assertThat(fetch.callCount).isEqualTo(1)
    assertThat(stored.value).isEqualTo(Fetched(6, START))
  }

  @Test
  fun `invalidated data on screen waits for the next collect`() = runTest {
    stored.value = Fetched(1, START)
    val query = dataQuery()
    backgroundScope.launch { query.dataAutoFetch.collect {} }
    testScheduler.runCurrent()

    query.invalidate().awaitSucceeded()
    testScheduler.runCurrent()
    assertThat(fetch.callCount).isEqualTo(0)
    assertThat(stored.value).isEqualTo(Fetched(1, START, invalidated = true))

    query.dataAutoFetch.first()
    testScheduler.runCurrent()
    assertThat(fetch.callCount).isEqualTo(1)
  }

  @Test
  fun `a fetch in flight when invalidate is called stores its value marked stale`() = runTest {
    fetch.hold()
    val query = dataQuery()

    val request = query.requestFetch(force = false)
    testScheduler.runCurrent()
    val invalidate = query.invalidate()
    fetch.release()
    request.await()
    invalidate.await()
    // The fetch started before the call, so it stored its value already marked stale
    assertThat(stored.value).isEqualTo(Fetched(1, START, invalidated = true))
  }

  @Test
  fun `forced requests made together share one fetch`() = runTest {
    fetch.hold()
    val query = dataQuery()

    val first = query.requestFetch(force = true)
    testScheduler.runCurrent()
    // Like a second pull to refresh while the first one still spins
    val second = query.requestFetch(force = true)
    fetch.release()
    assertThat(first.await()).isEqualTo(OperationState.Succeeded)
    assertThat(second.await()).isEqualTo(OperationState.Succeeded)
    assertThat(fetch.callCount).isEqualTo(1)
  }

  @Test
  fun `a fetch does not write over data with a newer fetch time`() = runTest {
    fetch.hold()
    val query = dataQuery()

    val request = query.requestFetch(force = true)
    testScheduler.runCurrent()
    // Another writer, like a pushed update or a sent change, lands while the fetch is out
    data.clock.shift(1.minutes)
    store.write(100, START + 1.minutes)
    fetch.release()

    assertThat(request.await()).isEqualTo(OperationState.Succeeded)
    assertThat(stored.value).isEqualTo(Fetched(100, START + 1.minutes))
    assertThat(query.status.value).isEqualTo(FetchStatus.Idle)
    assertThat(fetch.callCount).isEqualTo(1)
  }

  @Test
  fun `an older fetch paused in the store's write keeps what a newer fetch stored`() = runTest {
    data = testDataScope(clock = testClock(START))
    val row = MutableStateFlow<Fetched<Int>?>(null)
    val writingOld = CompletableDeferred<Unit>()
    val releaseOld = CompletableDeferred<Unit>()
    // Pauses the older fetch inside the write, after the query has handed over its rule
    val shared =
      QueryStore.of(
        row,
        clear = row::clearFetched,
        write = { fetched, keepsStored ->
          if (fetched.value == 1) {
            writingOld.complete(Unit)
            releaseOld.await()
          }
          row.writeFetched(fetched, keepsStored)
        },
        invalidate = row::invalidateFetched,
      )
    val freshness = Freshness.staleAfter(1.hours)
    val older = data.query(shared, freshness = freshness) { 1 }
    val newer = data.query(shared, freshness = freshness) { 2 }

    val first = older.requestFetch(force = true)
    writingOld.await()
    data.clock.shift(1.minutes)
    newer.requestFetch(force = true).awaitSucceeded()
    assertThat(row.value?.value).isEqualTo(2)

    releaseOld.complete(Unit)
    first.awaitSucceeded()
    assertThat(row.value).isEqualTo(Fetched(2, START + 1.minutes))
  }

  @Test
  fun `a fetch replaces data stored with its own fetch time`() = runTest {
    fetch.hold()
    val query = dataQuery()

    val request = query.requestFetch(force = true)
    testScheduler.runCurrent()
    // No newer than the fetch, so the fetch's value wins
    store.write(100, START)
    fetch.release()

    request.awaitSucceeded()
    assertThat(stored.value).isEqualTo(Fetched(101, START))
  }

  @Test
  fun `a fetch replaces data stored with a fetch time ahead of the clock`() = runTest {
    fetch.hold()
    val query = dataQuery()

    val request = query.requestFetch(force = true)
    testScheduler.runCurrent()
    // A bad record, like one written before the clock was set back
    store.write(100, START + 1.hours)
    fetch.release()

    request.awaitSucceeded()
    assertThat(stored.value).isEqualTo(Fetched(101, START))
  }

  @Test
  fun `data shows the store without fetching`() = runTest {
    stored.value = Fetched(1, START - 2.hours)
    val query = dataQuery()

    assertThat(query.data.first()).isEqualTo(Fetched(1, START - 2.hours))
    testScheduler.runCurrent()
    // Stale, yet nothing fetched
    assertThat(fetch.callCount).isEqualTo(0)
  }

  @Test
  fun `a request after invalidate fetches again`() = runTest {
    fetch.hold()
    val query = dataQuery()

    val first = query.requestFetch(force = false)
    testScheduler.runCurrent()
    query.invalidate()
    val second = query.requestFetch(force = false)
    fetch.release()
    first.await()
    second.await()
    // The second request queued behind the invalidation instead of joining the first fetch
    assertThat(fetch.callCount).isEqualTo(2)
    assertThat(stored.value).isEqualTo(Fetched(2, START))
  }

  @Test
  fun `a superseded forced fetch that ignores cancellation never writes`() = runTest {
    val state = MutableStateFlow<Fetched<Int>?>(null)
    val writes = mutableListOf<Int>()
    val store =
      QueryStore.of(
        state,
        clear = state::clearFetched,
        write = { fetched, keepsStored ->
          writes += fetched.value
          state.writeFetched(fetched, keepsStored)
        },
        invalidate = state::invalidateFetched,
      )
    val firstStarted = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    var calls = 0
    val query =
      testDataScope(clock = testClock(START)).query(store, Freshness.staleAfter(1.hours)) {
        calls++
        if (calls == 1) {
          firstStarted.complete(Unit)
          // Like a callback API that finishes whether or not anyone still waits
          withContext(NonCancellable) { release.await() }
        }
        calls
      }

    val first = query.requestFetch(force = true)
    firstStarted.await()
    // After an invalidation, a forced request cancels the older forced fetch instead of joining it
    query.invalidate()
    val second = query.requestFetch(force = true)
    testScheduler.runCurrent()
    release.complete(Unit)
    // The first handle follows the fetch that replaced it
    assertThat(first.await()).isEqualTo(OperationState.Succeeded)
    assertThat(second.await()).isEqualTo(OperationState.Succeeded)
    assertThat(writes).containsExactly(2)
  }

  @Test
  fun `in-memory stores clear and invalidate`() = runTest {
    val single = QueryStore.inMemory<Int>()
    single.write(1, START)
    single.invalidate()
    assertThat(single.data.first()).isEqualTo(Fetched(1, START, invalidated = true))
    single.clear()
    assertThat(single.data.first()).isEqualTo(null)

    val byKey = QueryStore.inMemoryByKey<String, Int>()
    byKey("a").write(1, START)
    byKey("b").write(2, START)
    byKey("a").invalidate()
    assertThat(byKey("a").data.first()).isEqualTo(Fetched(1, START, invalidated = true))
    assertThat(byKey("b").data.first()).isEqualTo(Fetched(2, START))
    byKey("b").clear()
    assertThat(byKey("b").data.first()).isEqualTo(null)
    byKey.clear()
    assertThat(byKey("a").data.first()).isEqualTo(null)
  }

  @Test
  fun `a clear between the first check and the first value still fetches once`() = runTest {
    val state = MutableStateFlow<Fetched<Int>?>(Fetched(1, START))
    var reads = 0
    // The first read takes 10 ms and the second 20 ms, like reads on a busy database dispatcher, so
    // the check finishes and the clear lands before the observer's first value
    val slowReads = flow {
      delay(
        when (++reads) {
          1 -> 10.milliseconds
          2 -> 20.milliseconds
          else -> 0.milliseconds
        }
      )
      emitAll(state)
    }
    val store =
      QueryStore.of(
        slowReads,
        clear = state::clearFetched,
        write = { fetched, keepsStored ->
          state.writeFetched(fetched, keepsStored)
        },
        invalidate = state::invalidateFetched,
      )
    val query =
      testDataScope(clock = testClock(START))
        .query(store, freshness = Freshness.staleAfter(1.hours), fetch = fetch)
    val check = query.requestFetch(force = false)
    backgroundScope.launch { query.dataAutoFetch.collect {} }
    testScheduler.runCurrent()

    // The check's read finishes at 10 ms and the observer's at 20 ms, so the clear lands between
    testScheduler.advanceTimeBy(15.milliseconds)
    state.value = null
    testScheduler.advanceTimeBy(15.milliseconds)
    testScheduler.runCurrent()

    check.assertSucceeded()
    assertThat(fetch.callCount).isEqualTo(1)
  }

  @Test
  fun `a collector that joins a check from before a clear fetches once`() = runTest {
    val state = MutableStateFlow<Fetched<Int>?>(Fetched(1, START))
    val checkRead = CompletableDeferred<Unit>()
    val releaseCheck = CompletableDeferred<Unit>()
    var reads = 0
    // The first read, the check's, takes the fresh value and then pauses before it returns
    val pausedFirstRead = flow {
      if (reads++ == 0) {
        val read = state.value
        checkRead.complete(Unit)
        releaseCheck.await()
        emit(read)
      } else {
        emitAll(state)
      }
    }
    val store =
      QueryStore.of(
        pausedFirstRead,
        clear = state::clearFetched,
        write = { fetched, keepsStored ->
          state.writeFetched(fetched, keepsStored)
        },
        invalidate = state::invalidateFetched,
      )
    val fetchTwo = TestFetch { 2 }
    val query =
      testDataScope(clock = testClock(START))
        .query(store, freshness = Freshness.staleAfter(1.hours), fetch = fetchTwo)
    val check = query.requestFetch(force = false)
    checkRead.await()

    state.value = null
    val seen = mutableListOf<Fetched<Int>?>()
    backgroundScope.launch { query.dataAutoFetch.collect { seen += it } }
    testScheduler.runCurrent()
    // The collector joined the check, which finds the value it read fresh and never fetches
    releaseCheck.complete(Unit)
    testScheduler.runCurrent()

    check.assertSucceeded()
    assertThat(fetchTwo.callCount).isEqualTo(1)
    assertThat(seen.last()).isEqualTo(Fetched(2, START))
  }

  @Test
  fun `an offline collector whose first fetch failed tries once`() = runTest {
    data = testDataScope(clock = testClock(START))
    fetch.respond = { error("offline") }
    val query = data.query(QueryStore.inMemory(), Freshness.staleAfter(1.hours), fetch = fetch)

    backgroundScope.launch { query.dataAutoFetch.collect {} }
    testScheduler.runCurrent()

    assertThat(fetch.callCount).isEqualTo(1)
    assertThat(query.status.value).isInstanceOf<FetchStatus.Failed>()
  }

  @Test
  fun `an observer behind on older values does not recheck a clear again`() = runTest {
    val values = MutableSharedFlow<Fetched<Int>?>(replay = 1, extraBufferCapacity = 16)
    values.emit(Fetched(1, START))
    val store =
      QueryStore.of(
        values,
        clear = { keepsStored ->
          val current = values.replayCache.lastOrNull()
          if (current == null || !keepsStored(current.fetchedAt, current.invalidated)) {
            values.emit(null)
          }
        },
        write = { fetched, keepsStored ->
          // Only this test's collector emits too, and it never writes, so the check needs no lock
          val current = values.replayCache.lastOrNull()
          if (current == null || !keepsStored(current.fetchedAt, current.invalidated)) {
            values.emit(fetched)
          }
        },
        invalidate = { error("Unexpected invalidation") },
      )
    fetch.respond = { error("offline") }
    val query =
      testDataScope(clock = testClock(START))
        .query(store, freshness = Freshness.staleAfter(1.hours), fetch = fetch)
    val resume = CompletableDeferred<Unit>()
    backgroundScope.launch { query.dataAutoFetch.collect {} }
    // Stops on the first value, so the newer value and the clear wait in its buffer
    backgroundScope.launch { query.dataAutoFetch.collect { if (it?.value == 1) resume.await() } }
    testScheduler.runCurrent()

    values.emit(Fetched(2, START))
    testScheduler.runCurrent()
    store.clear()
    testScheduler.runCurrent()
    assertThat(fetch.callCount).isEqualTo(1)
    resume.complete(Unit)
    testScheduler.runCurrent()

    assertThat(fetch.callCount).isEqualTo(1)
  }

  @Test
  fun `a forced request joins a forced fetch behind an automatic check`() = runTest {
    stored.value = Fetched(1, START)
    val query = dataQuery()
    backgroundScope.launch { query.dataAutoFetch.collect {} }
    testScheduler.runCurrent()
    fetch.hold()
    val first = query.requestFetch(force = true)
    testScheduler.runCurrent()

    // Cleared under the query, so its observer queues a check behind the running fetch
    stored.value = null
    testScheduler.runCurrent()
    val second = query.requestFetch(force = true)
    fetch.release()
    testScheduler.runCurrent()

    assertThat(second).isSameInstanceAs(first)
    first.assertSucceeded()
    // The queued check still ran after the fetch's write, and found it fresh
    assertThat(fetch.callCount).isEqualTo(1)
    assertThat(stored.value?.value).isEqualTo(1)
  }

  @Test
  fun `collectors that see one clear share its recheck`() = runTest {
    stored.value = Fetched(1, START)
    val query = dataQuery()
    val firstSawClear = CompletableDeferred<Unit>()
    val secondSawClear = CompletableDeferred<Unit>()
    backgroundScope.launch {
      query.dataAutoFetch.collect {
        if (it == null) {
          firstSawClear.complete(Unit)
        }
      }
    }
    backgroundScope.launch {
      query.dataAutoFetch.collect {
        if (it == null) {
          secondSawClear.complete(Unit)
        }
      }
    }
    testScheduler.runCurrent()

    fetch.hold()
    store.clear()
    firstSawClear.await()
    secondSawClear.await()
    fetch.respond = { error("offline") }
    fetch.release()
    testScheduler.runCurrent()

    assertThat(fetch.callCount).isEqualTo(1)
  }

  @Test
  fun `a collector that sees a clear late shares the recheck that already ran`() = runTest {
    stored.value = Fetched(1, START)
    val query = dataQuery()
    val resume = CompletableDeferred<Unit>()
    backgroundScope.launch { query.dataAutoFetch.collect {} }
    // Stops after its first value, so it sees the clear only once the recheck has settled
    backgroundScope.launch { query.dataAutoFetch.collect { if (it != null) resume.await() } }
    testScheduler.runCurrent()

    fetch.respond = { error("offline") }
    store.clear()
    testScheduler.runCurrent()
    assertThat(fetch.callCount).isEqualTo(1)
    resume.complete(Unit)
    testScheduler.runCurrent()

    assertThat(fetch.callCount).isEqualTo(1)
  }

  @Test
  fun `a forced fetch stopped with its owner leaves the status idle`() = runTest {
    val owner =
      CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
    val query =
      testDataScopeFactory(clock = testClock(START))
        .create(owner)
        .query(store = store, freshness = Freshness.staleAfter(1.hours), fetch = fetch)
    fetch.hold()
    val request = query.requestFetch(force = true)
    testScheduler.runCurrent()
    assertThat(query.status.value).isEqualTo(FetchStatus.Fetching(forced = true))

    owner.cancel()
    testScheduler.runCurrent()

    request.assertCancelled()
    assertThat(query.status.value).isEqualTo(FetchStatus.Idle)
  }

  @Test
  fun `a forced fetch replaced by a newer one leaves the status to it`() = runTest {
    val query = dataQuery()
    fetch.hold()
    val first = query.requestFetch(force = true)
    testScheduler.runCurrent()

    // Queued after the first fetch, so the next forced request starts a fetch of its own
    query.invalidate()
    val second = query.requestFetch(force = true)
    testScheduler.runCurrent()

    // The first handle follows the fetch that replaced it
    first.assertRunning()
    assertThat(query.status.value).isEqualTo(FetchStatus.Fetching(forced = true))
    fetch.release()
    second.awaitSucceeded()
    first.assertSucceeded()
    assertThat(query.status.value).isEqualTo(FetchStatus.Idle)
  }

  @Test
  fun `one collection of an empty query makes one fetch attempt`() = runTest {
    val failing = TestFetch<Int> { error("offline") }
    val query =
      testDataScope(eager = true, clock = testClock(START))
        .query(QueryStore.inMemory(), freshness = Freshness.staleAfter(1.hours), fetch = failing)

    query.dataAutoFetch.first()

    // The check on subscription already covers the store's first empty value
    assertThat(failing.callCount).isEqualTo(1)
  }

  @Test
  fun `clearing the store while a fetch writes checks again after the write`() = runTest {
    val state = MutableStateFlow<Fetched<Int>?>(null)
    val published = CompletableDeferred<Unit>()
    val finishWrite = CompletableDeferred<Unit>()
    val store =
      QueryStore.of(
        state,
        clear = state::clearFetched,
        write = { fetched, keepsStored ->
          // Visible before the write returns, like a database that notifies inside its transaction
          state.writeFetched(fetched, keepsStored)
          published.complete(Unit)
          finishWrite.await()
        },
        invalidate = state::invalidateFetched,
      )
    var calls = 0
    val counting = TestFetch { ++calls }
    val query =
      testDataScope(clock = testClock(START))
        .query(store, freshness = Freshness.staleAfter(1.hours), fetch = counting)
    backgroundScope.launch { query.dataAutoFetch.collect {} }

    published.await()
    store.clear()
    testScheduler.runCurrent()
    finishWrite.complete(Unit)
    testScheduler.runCurrent()

    // The watcher checks the emptied store once the write in flight is done, and fetches again
    assertThat(counting.callCount).isEqualTo(2)
    assertThat(state.value?.value).isEqualTo(2)
  }

  @Test
  fun `a combined handle settles once every operation has`() = runTest {
    stored.value = Fetched(1, START)
    val query = dataQuery()

    assertThat(Operation.all(emptyList()).await()).isEqualTo(OperationState.Succeeded)
    // Holds the first forced fetch. After the invalidation, the second cancels it mid-fetch.
    fetch.hold()
    val first = query.requestFetch(force = true)
    testScheduler.runCurrent()
    query.invalidate()
    val both = Operation.all(listOf(first, query.requestFetch(force = true)))
    testScheduler.runCurrent()
    fetch.release()
    // The first handle follows the fetch that replaced it, so both succeed
    assertThat(both.await()).isEqualTo(OperationState.Succeeded)
    assertThat(Operation.all(both, Operation.cancelled).await()).isEqualTo(OperationState.Cancelled)
    fetch.respond = { error("fetch failed") }
    assertThat(Operation.all(listOf(query.requestFetch(force = true))).await())
      .isInstanceOf<OperationState.Failed>()
  }

  @Test
  fun `a query command that fails without a fetch reports as an action`() = runTest {
    val data = testDataScope(clock = testClock(START))
    val notMarked = IllegalStateException("Could not mark stale")
    val backing = QueryStore.inMemory(Fetched(1, START))
    val failingInvalidate =
      QueryStore.of(
        backing.data,
        clear = backing::clearFetched,
        invalidate = { throw notMarked },
        write = { fetched, keepsStored ->
          backing.writeFetched(fetched, keepsStored)
        },
      )
    val query = data.query(failingInvalidate, Freshness.staleAfter(1.hours), fetch = fetch)

    assertThat(query.invalidate().awaitFailed<Throwable>()).isSameInstanceAs(notMarked)

    assertThat(query.status.value).isEqualTo(FetchStatus.Idle)
    assertThat(data.actionFailures.take()).containsExactly(notMarked)
    data.fetchFailures.assertNone()
  }

  /** An empty store whose stale mark always throws [failure]. */
  private fun storeThatNeverMarks(failure: Throwable): QueryStore<String> =
    object : QueryStore<String> by QueryStore.inMemory<String>() {
      override suspend fun invalidate() {
        throw failure
      }
    }

  @Test
  fun `a failed mark that throws the last fetch's exception goes to the action handler`() =
    runTest {
      val offline = IllegalStateException("offline")
      val data = testDataScope()
      val query = data.query(storeThatNeverMarks(offline), Freshness.NeverStale) { throw offline }

      query.refresh().awaitFailed<IllegalStateException>()
      assertThat(data.fetchFailures.take()).containsExactly(offline)
      data.actionFailures.assertNone()

      // The status still names the failed fetch, and the mark throws that same instance
      query.invalidate().awaitFailed<IllegalStateException>()
      data.fetchFailures.assertNone()
      assertThat(data.actionFailures.take()).containsExactly(offline)
    }

  @Test
  fun `each handler hears its own part of an invalidateAndRefresh that fails twice`() = runTest {
    val offline = IllegalStateException("offline")
    val data = testDataScope()
    val query = data.query(storeThatNeverMarks(offline), Freshness.NeverStale) { throw offline }
    query.refresh().awaitFailed<IllegalStateException>()
    data.fetchFailures.take()

    query.invalidateAndRefresh().awaitFailed<IllegalStateException>()
    assertThat(data.actionFailures.take()).containsExactly(offline)
    assertThat(data.fetchFailures.take()).containsExactly(offline)
  }

  @Test
  fun `a failed mark goes to the action handler after a refresh cancelled the failed fetch`() =
    runTest {
      val offline = IllegalStateException("offline")
      val store = storeThatNeverMarks(offline)
      val data = testDataScope()
      var failing = true
      lateinit var query: DataQuery<String>
      // The refresh cancels the first fetch after it recorded its failure and before the query
      // reports it. The mark queued between the two then runs next.
      val listener =
        object : QueryListener {
          override fun fetchEnd(outcome: QueryListener.FetchOutcome) {
            if (outcome == QueryListener.FetchOutcome.Failed) {
              failing = false
              query.invalidate()
              query.refresh()
            }
          }
        }
      query =
        data.query(store, Freshness.NeverStale, listener = listener) {
          if (failing) {
            throw offline
          }
          "fetched"
        }

      query.refresh().awaitSucceeded()
      data.fetchFailures.assertNone()
      assertThat(data.actionFailures.take()).containsExactly(offline)
    }

  @Test
  fun `a check whose store read throws the last fetch's exception reports as an action`() =
    runTest {
      // Has no constructor that stack trace recovery could copy it with
      val offline = object : IllegalStateException("offline") {}
      var broken = false
      val memory = QueryStore.inMemory<String>()
      val store =
        object : QueryStore<String> by memory {
          override val data = flow {
            if (broken) {
              throw offline
            }
            emitAll(memory.data)
          }
        }
      val data = testDataScope()
      val query = data.query(store, Freshness.NeverStale) { throw offline }
      query.refresh().awaitFailed<IllegalStateException>()
      assertThat(data.fetchFailures.take()).containsExactly(offline)

      broken = true
      query.fetchIfStale().awaitFailed<IllegalStateException>()
      data.fetchFailures.assertNone()
      assertThat(data.actionFailures.take()).containsExactly(offline)
    }

  @Test
  fun `a retry policy that rethrows the fetch's error reports it as an action`() = runTest {
    val unwritten = NotImplementedError("unwritten")
    val data = testDataScope(fetchRetry = RetryPolicy { throw unwritten })
    val query = data.query(QueryStore.inMemory<String>(), Freshness.NeverStale) { throw unwritten }

    query.dataAutoFetch.first()
    testScheduler.runCurrent()
    assertThat(data.fetchFailures.take()).containsExactly(unwritten)
    assertThat(data.actionFailures.take()).containsExactly(unwritten)
  }

  @Test
  fun `an invalidate whose mark fails leaves the query owing a fetch`() = runTest {
    val data = testDataScope(clock = testClock(START))
    val notMarked = IllegalStateException("Could not mark stale")
    val backing = QueryStore.inMemory(Fetched(1, START))
    val failingInvalidate =
      QueryStore.of(
        backing.data,
        clear = backing::clearFetched,
        invalidate = { throw notMarked },
        write = { fetched, keepsStored ->
          backing.writeFetched(fetched, keepsStored)
        },
      )
    val query = data.query(failingInvalidate, Freshness.staleAfter(1.hours), fetch = fetch)
    query.invalidate().awaitFailed<IllegalStateException>()
    assertThat(data.actionFailures.take()).containsExactly(notMarked)

    // The first check fetches, and the second reuses its value
    repeat(2) { query.fetchIfStale().awaitSucceeded() }
    assertThat(fetch.callCount).isEqualTo(1)
  }

  @Test
  fun `a store that fails under the watcher is reported and watched again`() = runTest {
    val state = MutableStateFlow<Fetched<Int>?>(Fetched(1, START))
    val broken = IllegalStateException("store failed")
    var collections = 0
    // The collector's collection comes first and the watcher's second, which fails after a value
    val flaky = flow {
      if (++collections == 2) {
        emit(state.value)
        throw broken
      }
      emitAll(state)
    }
    val store =
      QueryStore.of(
        flaky,
        clear = state::clearFetched,
        write = { fetched, keepsStored ->
          state.writeFetched(fetched, keepsStored)
        },
        invalidate = state::invalidateFetched,
      )
    val handled = mutableListOf<Throwable>()
    val owner =
      CoroutineScope(
        backgroundScope.coroutineContext +
          SupervisorJob(backgroundScope.coroutineContext.job) +
          CoroutineExceptionHandler { _, t -> handled += t }
      )
    val factory = testDataScopeFactory(clock = testClock(START))
    val fetchTwo = TestFetch { 2 }
    val query = factory.create(owner).query(store, Freshness.staleAfter(1.hours), fetch = fetchTwo)

    val seen = mutableListOf<Fetched<Int>?>()
    backgroundScope.launch { query.dataAutoFetch.collect { seen += it } }
    testScheduler.runCurrent()
    assertThat(factory.actionFailures.take()).containsExactly(broken)
    assertThat(handled).isEmpty()

    // The watcher collects again after its pause, so it sees the store lose its value and fetches
    advanceTimeBy(1.seconds)
    testScheduler.runCurrent()
    state.value = null
    testScheduler.runCurrent()

    assertThat(fetchTwo.callCount).isEqualTo(1)
    assertThat(seen.last()).isEqualTo(Fetched(2, START + 1.seconds))
    assertThat(handled).isEmpty()
    factory.assertNoFailures()
  }

  @Test
  fun `a forced request replaces a running unforced fetch and settles its handle`() = runTest {
    val state = MutableStateFlow<Fetched<Int>?>(null)
    val writes = mutableListOf<Int>()
    val store =
      QueryStore.of(
        state,
        clear = state::clearFetched,
        write = { fetched, keepsStored ->
          writes += fetched.value
          state.writeFetched(fetched, keepsStored)
        },
        invalidate = state::invalidateFetched,
      )
    val firstStarted = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    var calls = 0
    val query =
      testDataScope(clock = testClock(START)).query(store, Freshness.staleAfter(1.hours)) {
        calls++
        if (calls == 1) {
          firstStarted.complete(Unit)
          // Like a callback API that finishes whether or not anyone still waits
          withContext(NonCancellable) { release.await() }
        }
        calls
      }

    val background = query.requestFetch(force = false)
    firstStarted.await()
    val refresh = query.requestFetch(force = true)
    testScheduler.runCurrent()

    // Shown at once, while the replaced fetch still runs because it ignores cancellation
    assertThat(query.status.value).isEqualTo(FetchStatus.Fetching(forced = true))
    assertThat(refresh).isSameInstanceAs(background)
    release.complete(Unit)
    assertThat(background.await()).isEqualTo(OperationState.Succeeded)
    assertThat(calls).isEqualTo(2)
    assertThat(writes).containsExactly(2)
    assertThat(query.status.value).isEqualTo(FetchStatus.Idle)
  }

  @Test
  fun `a forced request replaces a collector's fetch that a background request joined`() = runTest {
    val query = dataQuery()
    fetch.hold()
    backgroundScope.launch { query.dataAutoFetch.collect {} }
    testScheduler.runCurrent()
    assertThat(query.status.value).isEqualTo(FetchStatus.Fetching(forced = false))
    // Joins the collector's fetch in flight
    val background = query.fetchIfStale()

    val refresh = query.refresh()
    testScheduler.runCurrent()
    assertThat(fetch.cancelled).hasSize(1)
    assertThat(query.status.value).isEqualTo(FetchStatus.Fetching(forced = true))
    fetch.release()

    assertThat(refresh).isSameInstanceAs(background)
    background.awaitSucceeded()
    assertThat(fetch.callCount).isEqualTo(2)
    assertThat(stored.value).isEqualTo(Fetched(1, START))
  }

  @Test
  fun `a forced request takes over an unforced fetch across a queued invalidation`() = runTest {
    val cached = Fetched(0, START - 2.hours)
    stored.value = cached
    val query = dataQuery()
    fetch.hold()
    val background = query.fetchIfStale()
    testScheduler.runCurrent()

    val invalidation = query.invalidate()
    val refresh = query.refresh()
    testScheduler.runCurrent()
    assertThat(refresh).isSameInstanceAs(background)
    assertThat(query.status.value).isEqualTo(FetchStatus.Fetching(forced = true))
    assertThat(fetch.cancelled).hasSize(1)
    assertThat(stored.value).isEqualTo(cached.copy(invalidated = true))
    fetch.release()

    background.awaitSucceeded()
    invalidation.awaitSucceeded()
    // One forced fetch replaced the hung one, and the invalidation left its result fresh
    assertThat(fetch.callCount).isEqualTo(2)
    assertThat(stored.value).isEqualTo(Fetched(1, START))
    query.dataAutoFetch.first()
    testScheduler.runCurrent()
    assertThat(fetch.callCount).isEqualTo(2)
  }

  @Test
  fun `an invalidation behind a failed takeover still marks the data stale`() = runTest {
    stored.value = Fetched(1, START - 2.hours)
    val query = dataQuery()
    fetch.hold()
    val background = query.fetchIfStale()
    testScheduler.runCurrent()

    fetch.respond = { error("offline") }
    val invalidation = query.invalidate()
    val refresh = query.refresh()
    testScheduler.runCurrent()
    fetch.release()

    background.awaitFailed<IllegalStateException>()
    refresh.awaitFailed<IllegalStateException>()
    invalidation.awaitSucceeded()
    assertThat(stored.value).isEqualTo(Fetched(1, START - 2.hours, invalidated = true))
  }

  @Test
  fun `a takeover marks the value while the fetch it replaced finishes`() = runTest {
    val cached = Fetched(0, START - 2.hours)
    val backing = QueryStore.inMemory(cached)
    val started = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    var calls = 0
    val query =
      testDataScope(clock = testClock(START)).query(backing, Freshness.staleAfter(1.hours)) {
        calls++
        if (calls == 1) {
          started.complete(Unit)
          // Like a callback API that finishes whether or not anyone still waits
          withContext(NonCancellable) { release.await() }
        }
        calls
      }
    val background = query.fetchIfStale()
    started.await()

    val refresh = query.invalidateAndRefresh()
    testScheduler.runCurrent()
    assertThat(refresh).isSameInstanceAs(background)
    assertThat(query.status.value).isEqualTo(FetchStatus.Fetching(forced = true))
    assertThat(backing.data.value).isEqualTo(cached.copy(invalidated = true))

    release.complete(Unit)
    background.awaitSucceeded()
    assertThat(backing.data.value).isEqualTo(Fetched(2, START))
  }

  @Test
  fun `a takeover never replays a failed mark over a value stored after it`() = runTest {
    val data = testDataScope(clock = testClock(START))
    val notMarked = IllegalStateException("Could not mark stale")
    var failMarks = true
    val backing = QueryStore.inMemory(Fetched(1, START - 2.hours))
    val store =
      QueryStore.of(
        backing.data,
        clear = backing::clearFetched,
        invalidate = {
          if (failMarks) {
            throw notMarked
          }
          backing.invalidate()
        },
        write = { fetched, keepsStored ->
          backing.writeFetched(fetched, keepsStored)
        },
      )
    val query = data.query(store, Freshness.staleAfter(1.hours), fetch = fetch)
    query.invalidate().awaitFailed<IllegalStateException>()
    data.actionFailures.take()
    failMarks = false
    // Another writer stores a value after the failed mark. It's old enough that a check fetches.
    val answer = Fetched(5, START - 90.minutes)
    backing.write(answer)

    fetch.hold()
    val check = query.fetchIfStale()
    testScheduler.runCurrent()
    fetch.respond = { error("offline") }
    val refresh = query.refresh()
    testScheduler.runCurrent()
    fetch.release()
    assertThat(refresh).isSameInstanceAs(check)
    refresh.awaitFailed<IllegalStateException>()

    assertThat(backing.data.first()).isEqualTo(answer)
  }

  @Test
  fun `a takeover whose mark fails reports it and still fetches`() = runTest {
    val data = testDataScope(clock = testClock(START))
    val notMarked = IllegalStateException("Could not mark stale")
    val backing = QueryStore.inMemory(Fetched(1, START - 2.hours))
    val failingInvalidate =
      QueryStore.of(
        backing.data,
        clear = backing::clearFetched,
        invalidate = { throw notMarked },
        write = { fetched, keepsStored ->
          backing.writeFetched(fetched, keepsStored)
        },
      )
    val query = data.query(failingInvalidate, Freshness.staleAfter(1.hours), fetch = fetch)
    fetch.hold()
    val background = query.fetchIfStale()
    testScheduler.runCurrent()

    val invalidation = query.invalidate()
    val refresh = query.refresh()
    testScheduler.runCurrent()
    fetch.release()

    refresh.awaitSucceeded()
    // The fetch wrote after the call, so the queued mark skips
    invalidation.awaitSucceeded()
    assertThat(background).isSameInstanceAs(refresh)
    assertThat(backing.data.first()).isEqualTo(Fetched(1, START))
    assertThat(data.actionFailures.take()).containsExactly(notMarked)
    data.fetchFailures.assertNone()
  }

  @Test
  fun `an invalidation requested during a takeover's fetch marks its result stale`() = runTest {
    val query = dataQuery()
    fetch.hold()
    val background = query.fetchIfStale()
    testScheduler.runCurrent()
    query.refresh()
    // The forced fetch has started in the unforced fetch's place
    testScheduler.runCurrent()

    val invalidation = query.invalidate()
    fetch.release()

    background.awaitSucceeded()
    invalidation.awaitSucceeded()
    assertThat(stored.value).isEqualTo(Fetched(1, START, invalidated = true))
  }

  @Test
  fun `a forced request never joins a takeover from before an invalidation`() = runTest {
    val query = dataQuery()
    fetch.hold()
    val background = query.fetchIfStale()
    testScheduler.runCurrent()
    query.refresh()
    testScheduler.runCurrent()

    query.invalidate()
    val again = query.refresh()
    testScheduler.runCurrent()
    assertThat(again).isNotSameInstanceAs(background)
    fetch.release()

    background.awaitSucceeded()
    again.awaitSucceeded()
    // The second forced fetch ran after the invalidation, so its value is left fresh
    assertThat(stored.value).isEqualTo(Fetched(2, START))
  }

  @Test
  fun `each collector of fresh data reads the store once`() = runTest {
    for (collectors in 1..3) {
      val recording = RecordingQueryStore(QueryStore.inMemory(Fetched(1, START)))
      val query =
        testDataScope(clock = testClock(START))
          .query(recording, Freshness.staleAfter(1.hours), fetch = fetch)

      val jobs = List(collectors) { backgroundScope.launch { query.dataAutoFetch.collect {} } }
      testScheduler.runCurrent()

      // One collection per collector, plus the one the watcher shares between them
      assertThat(recording.dataCollections).isEqualTo(collectors + 1)
      jobs.forEach { it.cancel() }
    }
    assertThat(fetch.callCount).isEqualTo(0)
  }

  @Test
  fun `failed collector fetches hold off for a window that doubles`() = runTest {
    fetch.respond = { error("offline") }
    val query = dataQuery()

    query.dataAutoFetch.first()
    testScheduler.runCurrent()
    assertThat(fetch.callCount).isEqualTo(1)
    // Inside the 1 second window
    query.dataAutoFetch.first()
    testScheduler.runCurrent()
    assertThat(fetch.callCount).isEqualTo(1)

    advanceTimeBy(1.seconds)
    query.dataAutoFetch.first()
    testScheduler.runCurrent()
    assertThat(fetch.callCount).isEqualTo(2)
    // The second failure in a row holds off for 2 seconds
    advanceTimeBy(1.seconds)
    query.dataAutoFetch.first()
    testScheduler.runCurrent()
    assertThat(fetch.callCount).isEqualTo(2)
    advanceTimeBy(1.seconds)
    query.dataAutoFetch.first()
    testScheduler.runCurrent()
    assertThat(fetch.callCount).isEqualTo(3)
  }

  @Test
  fun `explicit requests never hold off`() = runTest {
    fetch.respond = { error("offline") }
    val query = dataQuery()

    query.dataAutoFetch.first()
    testScheduler.runCurrent()
    query.fetchIfStale().awaitFailed<IllegalStateException>()
    query.refresh().awaitFailed<IllegalStateException>()

    assertThat(fetch.callCount).isEqualTo(3)
  }

  @Test
  fun `a successful fetch clears the hold-off`() = runTest {
    fetch.respond = { error("offline") }
    val query = dataQuery()
    query.dataAutoFetch.first()
    testScheduler.runCurrent()

    fetch.respond = { 1 }
    query.refresh().awaitSucceeded()
    query.invalidate().awaitSucceeded()
    // Still inside the window the failure opened, yet the collector fetches
    query.dataAutoFetch.first()
    testScheduler.runCurrent()

    assertThat(fetch.callCount).isEqualTo(3)
  }

  @Test
  fun `a reconnect fetches again for a collected query whose fetch failed`() = runTest {
    data = testDataScope(clock = testClock(START), online = false)
    val query = data.query(store, Freshness.staleAfter(1.hours), fetch = fetch)
    val respond = fetch.respond
    fetch.respond = { error("offline") }

    backgroundScope.launch { query.dataAutoFetch.collect {} }
    testScheduler.runCurrent()
    // Offline doesn't skip the fetch, so a first load fails fast
    assertThat(fetch.callCount).isEqualTo(1)
    assertThat(query.status.value).isInstanceOf<FetchStatus.Failed>()

    fetch.respond = respond
    data.online.value = true
    testScheduler.runCurrent()

    // Inside the hold-off window, which a reconnect ignores
    assertThat(fetch.callCount).isEqualTo(2)
    assertThat(query.status.value).isEqualTo(FetchStatus.Idle)
    assertThat(stored.value).isEqualTo(Fetched(1, START))
  }

  @Test
  fun `a reconnect leaves fresh data that fetched fine`() = runTest {
    stored.value = Fetched(1, START)
    data = testDataScope(clock = testClock(START), online = false)
    val query = data.query(store, Freshness.staleAfter(1.hours), fetch = fetch)

    backgroundScope.launch { query.dataAutoFetch.collect {} }
    testScheduler.runCurrent()
    data.online.value = true
    testScheduler.runCurrent()

    assertThat(fetch.callCount).isEqualTo(0)
  }

  /**
   * A query whose first fetch fails and whose later fetches succeed. Each failure goes to
   * [onFailure], which runs before the command settles.
   */
  private fun TestScope.queryFailingOnce(
    online: Boolean,
    onFailure: (Throwable) -> Unit,
  ): DataQuery<Int> {
    val respond = fetch.respond
    fetch.respond = {
      if (fetch.callCount == 1) {
        error("offline")
      }
      respond()
    }
    data = testDataScope(clock = testClock(START), online = online)
    return data.query(store, Freshness.staleAfter(1.hours), onFailure = onFailure, fetch = fetch)
  }

  @Test
  fun `a reconnect before the watcher collects the network fetches again after an offline check`() =
    runTest {
      var watchersAtReconnect = -1
      // The network returns as the first check's failure is reported
      val query =
        queryFailingOnce(online = false) {
          watchersAtReconnect = data.online.subscriptionCount.value
          data.online.value = true
        }

      backgroundScope.launch { query.dataAutoFetch.collect {} }
      testScheduler.runCurrent()

      // The check failed offline before the watcher collected the network state
      assertThat(watchersAtReconnect).isEqualTo(0)
      assertThat(fetch.callCount).isEqualTo(2)
      assertThat(query.status.value).isEqualTo(FetchStatus.Idle)
      assertThat(stored.value).isEqualTo(Fetched(1, START))
    }

  @Test
  fun `a reconnect before the watcher collects the network adds no fetch after a success`() =
    runTest {
      data = testDataScope(clock = testClock(START), online = false)
      val query = data.query(store, Freshness.staleAfter(1.hours), fetch = fetch)

      backgroundScope.launch { query.dataAutoFetch.collect {} }
      // Runs after the collector counted in and before its watcher collects the network state
      backgroundScope.launch { data.online.value = true }
      testScheduler.runCurrent()

      // The first check fetched fine offline, so the reconnect check finds fresh data
      assertThat(fetch.callCount).isEqualTo(1)
      assertThat(data.online.subscriptionCount.value).isEqualTo(1)
    }

  @Test
  fun `a later collector's offline failure gets one reconnect fetch from the running watcher`() =
    runTest {
      stored.value = Fetched(1, START)
      val query = queryFailingOnce(online = true) {}
      backgroundScope.launch { query.dataAutoFetch.collect {} }
      testScheduler.runCurrent()
      assertThat(fetch.callCount).isEqualTo(0)

      data.online.value = false
      testScheduler.runCurrent()
      query.invalidate().awaitSucceeded()
      // Its check fails offline, and the watcher it joins already saw the network drop
      backgroundScope.launch { query.dataAutoFetch.collect {} }
      testScheduler.runCurrent()
      assertThat(fetch.callCount).isEqualTo(1)

      data.online.value = true
      testScheduler.runCurrent()
      assertThat(fetch.callCount).isEqualTo(2)
      assertThat(stored.value).isEqualTo(Fetched(2, START))
    }

  @Test
  fun `a declined failure holds off a reconnect before the watcher collects the network`() =
    runTest {
      val query = failingQuery(fetchRetry = RetryPolicy(maxAttempts = 1) { 1.seconds })
      // Declined online, so the decline holds once online again
      assertThat(collectOnce(query)).isEqualTo(1)
      data.online.value = false
      testScheduler.runCurrent()

      backgroundScope.launch { query.dataAutoFetch.collect {} }
      backgroundScope.launch { data.online.value = true }
      testScheduler.runCurrent()

      assertThat(fetch.callCount).isEqualTo(1)
      assertThat(query.status.value).isInstanceOf<FetchStatus.Failed>()
    }

  @Test
  fun `a takeover that its owner's cancellation reaches first leaves the status idle`() = runTest {
    val owner =
      CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
    val query =
      testDataScopeFactory(clock = testClock(START))
        .create(owner)
        .query(store = store, freshness = Freshness.staleAfter(1.hours), fetch = fetch)
    fetch.hold()
    val background = query.fetchIfStale()
    testScheduler.runCurrent()
    assertThat(query.status.value).isEqualTo(FetchStatus.Fetching(forced = false))

    // The owner stops, and a pull to refresh lands before the cancellation reaches the fetch
    owner.cancel()
    query.refresh()
    testScheduler.runCurrent()

    assertThat(background.state.value).isInstanceOf<OperationState.Terminal>()
    assertThat(query.status.value).isEqualTo(FetchStatus.Idle)
  }

  @Test
  fun `a takeover stopped with its owner while the old fetch finishes leaves the status idle`() =
    runTest {
      val owner =
        CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
      val started = CompletableDeferred<Unit>()
      val release = CompletableDeferred<Unit>()
      var calls = 0
      val query =
        testDataScopeFactory(clock = testClock(START)).create(owner).query(
          store,
          Freshness.staleAfter(1.hours),
        ) {
          calls++
          if (calls == 1) {
            started.complete(Unit)
            withContext(NonCancellable) { release.await() }
          }
          calls
        }
      val background = query.fetchIfStale()
      started.await()
      query.refresh()
      testScheduler.runCurrent()
      assertThat(query.status.value).isEqualTo(FetchStatus.Fetching(forced = true))

      owner.cancel()
      release.complete(Unit)
      testScheduler.runCurrent()

      assertThat(background.state.value).isInstanceOf<OperationState.Terminal>()
      assertThat(query.status.value).isEqualTo(FetchStatus.Idle)
    }

  @Test
  fun `a clock set back never holds off past the window`() = runTest {
    val query = dataQuery()
    fetch.respond = { error("offline") }
    query.dataAutoFetch.first()
    testScheduler.runCurrent()
    assertThat(fetch.callCount).isEqualTo(1)

    // The device clock is set back 10 minutes. The window was 1 second.
    data.clock.shift(-10.minutes)
    advanceTimeBy(5.seconds)
    fetch.respond = { 1 }
    query.dataAutoFetch.first()
    testScheduler.runCurrent()

    assertThat(fetch.callCount).isEqualTo(2)
  }

  @Test
  fun `a failure made offline does not hold off once the device is online again`() = runTest {
    data = testDataScope(clock = testClock(START), online = false)
    val query = data.query(store, Freshness.staleAfter(1.hours), fetch = fetch)
    val respond = fetch.respond
    fetch.respond = { error("offline") }
    val collector = backgroundScope.launch { query.dataAutoFetch.collect {} }
    testScheduler.runCurrent()
    assertThat(fetch.callCount).isEqualTo(1)
    collector.cancel()
    testScheduler.runCurrent()

    // Nothing collects, so the reconnect itself fetches nothing
    data.online.value = true
    testScheduler.runCurrent()
    assertThat(fetch.callCount).isEqualTo(1)
    fetch.respond = respond
    // Still inside the window the offline failure opened
    query.dataAutoFetch.first()
    testScheduler.runCurrent()

    assertThat(fetch.callCount).isEqualTo(2)
  }

  /** A query over [store] whose fetches always fail, in a scope whose factory uses [fetchRetry]. */
  private fun TestScope.failingQuery(
    fetchRetry: RetryPolicy,
    retry: RetryPolicy? = null,
  ): DataQuery<Int> {
    fetch.respond = { error("offline") }
    data = testDataScope(clock = testClock(START), fetchRetry = fetchRetry)
    return data.query(store, Freshness.staleAfter(1.hours), retry = retry, fetch = fetch)
  }

  /** Collects [query] for one value and returns how many fetches have run in all. */
  private suspend fun TestScope.collectOnce(query: DataQuery<Int>): Int {
    query.dataAutoFetch.first()
    testScheduler.runCurrent()
    return fetch.callCount
  }

  @Test
  fun `the factory's fetch policy sets the hold-off window`() = runTest {
    val query = failingQuery(fetchRetry = RetryPolicy { attempt -> 10.seconds * attempt })

    assertThat(collectOnce(query)).isEqualTo(1)
    advanceTimeBy(10.seconds - 1.milliseconds)
    assertThat(collectOnce(query)).isEqualTo(1)
    advanceTimeBy(1.milliseconds)
    assertThat(collectOnce(query)).isEqualTo(2)
    // The second failure in a row waits 20 seconds
    advanceTimeBy(20.seconds - 1.milliseconds)
    assertThat(collectOnce(query)).isEqualTo(2)
    advanceTimeBy(1.milliseconds)
    assertThat(collectOnce(query)).isEqualTo(3)
  }

  @Test
  fun `a wait longer than the policy's bound is cut to it`() = runTest {
    val query = failingQuery(fetchRetry = RetryPolicy(maxDelay = 3.seconds) { 1.hours })

    assertThat(collectOnce(query)).isEqualTo(1)
    advanceTimeBy(3.seconds - 1.milliseconds)
    assertThat(collectOnce(query)).isEqualTo(1)
    advanceTimeBy(1.milliseconds)
    assertThat(collectOnce(query)).isEqualTo(2)
  }

  @Test
  fun `a zero wait never holds off`() = runTest {
    val query = failingQuery(fetchRetry = RetryPolicy { Duration.ZERO })

    assertThat(collectOnce(query)).isEqualTo(1)
    assertThat(collectOnce(query)).isEqualTo(2)
    assertThat(collectOnce(query)).isEqualTo(3)
  }

  @Test
  fun `a declined failure stops collector fetches past the policy's bound`() = runTest {
    val query =
      failingQuery(fetchRetry = RetryPolicy(maxAttempts = 1, maxDelay = 30.seconds) { 1.seconds })

    assertThat(collectOnce(query)).isEqualTo(1)
    // Past the bound, and past the time the count of failures in a row lasts
    advanceTimeBy(1.minutes)
    assertThat(collectOnce(query)).isEqualTo(1)
    advanceTimeBy(30.days)
    assertThat(collectOnce(query)).isEqualTo(1)
    // The status keeps the failure, so a screen can offer a retry
    assertThat(query.status.value).isInstanceOf<FetchStatus.Failed>()
  }

  @Test
  fun `a declined failure stops collector fetches for a policy without a bound`() = runTest {
    val query = failingQuery(fetchRetry = RetryPolicy(maxAttempts = 1) { 1.seconds })

    assertThat(collectOnce(query)).isEqualTo(1)
    advanceTimeBy(2.hours)
    assertThat(collectOnce(query)).isEqualTo(1)
    advanceTimeBy(30.days)
    assertThat(collectOnce(query)).isEqualTo(1)
  }

  @Test
  fun `a declined failure holds off the watcher's recheck`() = runTest {
    val query = failingQuery(fetchRetry = RetryPolicy(maxAttempts = 1) { 1.seconds })
    backgroundScope.launch { query.dataAutoFetch.collect {} }
    testScheduler.runCurrent()
    assertThat(fetch.callCount).isEqualTo(1)

    // Another writer stores a value, which then goes away
    stored.value = Fetched(1, START)
    testScheduler.runCurrent()
    advanceTimeBy(2.hours)
    stored.value = null
    testScheduler.runCurrent()

    assertThat(fetch.callCount).isEqualTo(1)
  }

  @Test
  fun `an unforced request never joins a reconnect check that a decline holds off`() = runTest {
    val query = failingQuery(fetchRetry = RetryPolicy(maxAttempts = 1) { 1.seconds })
    backgroundScope.launch { query.dataAutoFetch.collect {} }
    testScheduler.runCurrent()
    assertThat(fetch.callCount).isEqualTo(1)

    // The reconnect check queues behind a running forced fetch
    fetch.hold()
    val refresh = query.refresh()
    testScheduler.runCurrent()
    data.online.value = false
    testScheduler.runCurrent()
    data.online.value = true
    testScheduler.runCurrent()
    val request = query.fetchIfStale()
    fetch.release()

    refresh.awaitFailed<IllegalStateException>()
    request.awaitFailed<IllegalStateException>()
    assertThat(fetch.callCount).isEqualTo(3)
  }

  @Test
  fun `explicit requests run after a declined failure and only a success clears it`() = runTest {
    val query = failingQuery(fetchRetry = RetryPolicy(maxAttempts = 1) { 1.seconds })
    assertThat(collectOnce(query)).isEqualTo(1)

    query.fetchIfStale().awaitFailed<IllegalStateException>()
    query.refresh().awaitFailed<IllegalStateException>()
    assertThat(fetch.callCount).isEqualTo(3)
    // Failed requests leave the decline in place
    assertThat(collectOnce(query)).isEqualTo(3)

    fetch.respond = { 1 }
    query.refresh().awaitSucceeded()
    query.invalidate().awaitSucceeded()
    // The success cleared the decline, so the collector fetches, and its failure declines again
    fetch.respond = { error("offline") }
    assertThat(collectOnce(query)).isEqualTo(5)
    advanceTimeBy(30.days)
    assertThat(collectOnce(query)).isEqualTo(5)
  }

  @Test
  fun `a failure declined while offline does not hold off once online`() = runTest {
    data =
      testDataScope(
        clock = testClock(START),
        online = false,
        fetchRetry = RetryPolicy(maxAttempts = 1) { 1.seconds },
      )
    val query = data.query(store, Freshness.staleAfter(1.hours), fetch = fetch)
    val respond = fetch.respond
    fetch.respond = { error("offline") }
    assertThat(collectOnce(query)).isEqualTo(1)
    // Still offline, so the decline holds
    assertThat(collectOnce(query)).isEqualTo(1)
    backgroundScope.launch { query.dataAutoFetch.collect {} }
    testScheduler.runCurrent()
    assertThat(fetch.callCount).isEqualTo(1)

    fetch.respond = respond
    data.online.value = true
    testScheduler.runCurrent()

    // The reconnect check fetches
    assertThat(fetch.callCount).isEqualTo(2)
    assertThat(query.status.value).isEqualTo(FetchStatus.Idle)
  }

  @Test
  fun `a retryable failure after a declined one continues the count of failures in a row`() =
    runTest {
      class NotFound : Exception("Not found")
      data =
        testDataScope(
          clock = testClock(START),
          online = false,
          fetchRetry =
            RetryPolicy.exponential(
              initial = 1.seconds,
              max = 1.minutes,
              retryable = { it !is NotFound },
            ),
        )
      val query = data.query(store, Freshness.staleAfter(1.hours), fetch = fetch)
      fetch.respond = { throw NotFound() }
      // Declined, but made offline
      assertThat(collectOnce(query)).isEqualTo(1)
      data.online.value = true
      testScheduler.runCurrent()

      fetch.respond = { error("timeout") }
      assertThat(collectOnce(query)).isEqualTo(2)
      // The second failure in a row, which waits 2 seconds
      advanceTimeBy(2.seconds - 1.milliseconds)
      assertThat(collectOnce(query)).isEqualTo(2)
      advanceTimeBy(1.milliseconds)
      // A failure the policy declines online stops the query's own fetches again
      fetch.respond = { throw NotFound() }
      assertThat(collectOnce(query)).isEqualTo(3)
      advanceTimeBy(30.days)
      assertThat(collectOnce(query)).isEqualTo(3)
    }

  @Test
  fun `a policy can read the failure`() = runTest {
    class RateLimited(val retryAfter: Duration) : Exception("Rate limited")
    val policy =
      object : RetryPolicy {
        override fun delayAfter(attempt: Int, failure: Throwable): Duration? =
          (failure as? RateLimited)?.retryAfter ?: 1.seconds
      }
    val query = failingQuery(fetchRetry = policy)
    fetch.respond = { throw RateLimited(retryAfter = 45.seconds) }

    assertThat(collectOnce(query)).isEqualTo(1)
    advanceTimeBy(45.seconds - 1.milliseconds)
    assertThat(collectOnce(query)).isEqualTo(1)
    advanceTimeBy(1.milliseconds)
    assertThat(collectOnce(query)).isEqualTo(2)
    // Without the header, the next failure waits the policy's default
    fetch.respond = { error("offline") }
    advanceTimeBy(45.seconds)
    assertThat(collectOnce(query)).isEqualTo(3)
    advanceTimeBy(1.seconds)
    assertThat(collectOnce(query)).isEqualTo(4)
  }

  @Test
  fun `a query's own policy replaces the factory's`() = runTest {
    val query =
      failingQuery(
        fetchRetry = RetryPolicy { 1.minutes },
        retry = RetryPolicy { 5.seconds },
      )

    assertThat(collectOnce(query)).isEqualTo(1)
    advanceTimeBy(5.seconds - 1.milliseconds)
    assertThat(collectOnce(query)).isEqualTo(1)
    advanceTimeBy(1.milliseconds)
    assertThat(collectOnce(query)).isEqualTo(2)
  }

  @Test
  fun `a policy without a bound that throws is reported and holds off for an hour`() = runTest {
    val broken = IllegalStateException("policy failed")
    val query = failingQuery(fetchRetry = RetryPolicy { throw broken })

    assertThat(collectOnce(query)).isEqualTo(1)
    assertThat(data.actionFailures.take()).containsExactly(broken)
    // No bound, so it holds off for an hour
    advanceTimeBy(1.hours - 1.milliseconds)
    assertThat(collectOnce(query)).isEqualTo(1)
    advanceTimeBy(1.milliseconds)
    assertThat(collectOnce(query)).isEqualTo(2)
  }

  @Test
  fun `a policy that throws holds off for its bound`() = runTest {
    val broken = IllegalStateException("policy failed")
    val query = failingQuery(fetchRetry = RetryPolicy(maxDelay = 30.seconds) { throw broken })

    assertThat(collectOnce(query)).isEqualTo(1)
    assertThat(data.actionFailures.take()).containsExactly(broken)
    advanceTimeBy(30.seconds - 1.milliseconds)
    assertThat(collectOnce(query)).isEqualTo(1)
    advanceTimeBy(1.milliseconds)
    assertThat(collectOnce(query)).isEqualTo(2)
  }

  @Test
  fun `a failure more than the longest wait after the window counts as the first again`() =
    runTest {
      val query =
        failingQuery(
          fetchRetry = RetryPolicy(maxDelay = 30.seconds) { attempt -> 10.seconds * attempt }
        )

      assertThat(collectOnce(query)).isEqualTo(1)
      // The 10 second window ends at 10 seconds, and the count lasts 30 seconds more
      advanceTimeBy(40.seconds)
      assertThat(collectOnce(query)).isEqualTo(2)
      // Still the second failure in a row, which waits 20 seconds
      advanceTimeBy(20.seconds - 1.milliseconds)
      assertThat(collectOnce(query)).isEqualTo(2)
      // That window ends at 60 seconds. A failure more than 30 seconds later counts as the first.
      advanceTimeBy(30.seconds + 2.milliseconds)
      assertThat(collectOnce(query)).isEqualTo(3)
      advanceTimeBy(10.seconds)
      assertThat(collectOnce(query)).isEqualTo(4)
    }

  @Test
  fun `a policy whose first wait is zero reaches its second wait`() = runTest {
    // Retry at once after the first failure, then back off for 10 seconds
    val query =
      failingQuery(
        fetchRetry =
          RetryPolicy { attempt ->
            if (attempt == 1) {
              Duration.ZERO
            } else {
              10.seconds
            }
          }
      )

    assertThat(collectOnce(query)).isEqualTo(1)
    advanceTimeBy(100.milliseconds)
    // Failure 2 in a row, which opens a 10 second window
    assertThat(collectOnce(query)).isEqualTo(2)
    advanceTimeBy(100.milliseconds)
    assertThat(collectOnce(query)).isEqualTo(2)
  }

  @Test
  fun `a policy that throws an Error still reports the fetch's own failure`() = runTest {
    // Like a policy left as TODO(), which throws NotImplementedError, an Error
    val query = failingQuery(fetchRetry = RetryPolicy { TODO("policy not written yet") })
    val offline = IllegalStateException("offline")
    fetch.respond = { throw offline }

    assertThat(collectOnce(query)).isEqualTo(1)

    assertThat(data.fetchFailures.take()).containsExactly(offline)
    assertThat(query.status.value).isEqualTo(FetchStatus.Failed(offline))
    assertThat(data.actionFailures.take().single()).isInstanceOf<NotImplementedError>()
    // The query recorded no hold-off, so the next collector fetches at once
    assertThat(collectOnce(query)).isEqualTo(2)
  }

  @Test
  fun `a store that fails right after each value backs off`() = runTest {
    val state = MutableStateFlow<Fetched<Int>?>(Fetched(1, START))
    var collections = 0
    // The collector's collection stays up. Each of the watcher's emits a value and then fails.
    val flaky = flow {
      if (++collections > 1) {
        emit(state.value)
        throw IllegalStateException("store failed")
      }
      emitAll(state)
    }
    val store =
      QueryStore.of(
        flaky,
        clear = state::clearFetched,
        write = { fetched, keepsStored ->
          state.writeFetched(fetched, keepsStored)
        },
        invalidate = state::invalidateFetched,
      )
    data = testDataScope(clock = testClock(START))
    val query = data.query(store, Freshness.staleAfter(1.hours), fetch = fetch)

    backgroundScope.launch { query.dataAutoFetch.collect {} }
    advanceTimeBy(10.minutes)
    testScheduler.runCurrent()

    // Pauses of 1, 2, 4, 8, 16 and 32 seconds, then 1 minute each, so the failures land at 0, 1,
    // 3, 7, 15, 31 and 63 seconds, then every minute up to 543 seconds
    assertThat(data.actionFailures.take()).hasSize(15)
  }

  private companion object {
    val START = Instant.parse("2026-06-10T12:00:00Z")
  }
}
