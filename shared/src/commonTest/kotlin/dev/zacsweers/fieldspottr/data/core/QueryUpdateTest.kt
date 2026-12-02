// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEmpty
import assertk.assertions.isSameInstanceAs
import assertk.assertions.isTrue
import dev.zacsweers.fieldspottr.data.core.FetchStatus.Failed
import dev.zacsweers.fieldspottr.data.core.FetchStatus.Fetching
import dev.zacsweers.fieldspottr.data.core.FetchStatus.Idle
import dev.zacsweers.fieldspottr.data.core.impl.keysHeld
import dev.zacsweers.fieldspottr.data.core.testing.Add
import dev.zacsweers.fieldspottr.data.core.testing.HeldStoreReadQueryStore
import dev.zacsweers.fieldspottr.data.core.testing.HeldStoreReadQueryStore.HeldRead
import dev.zacsweers.fieldspottr.data.core.testing.LaggingQueryStore
import dev.zacsweers.fieldspottr.data.core.testing.MillisQueryStore
import dev.zacsweers.fieldspottr.data.core.testing.TestDataScope
import dev.zacsweers.fieldspottr.data.core.testing.TestFetch
import dev.zacsweers.fieldspottr.data.core.testing.TestKeyedFetch
import dev.zacsweers.fieldspottr.data.core.testing.TestSend
import dev.zacsweers.fieldspottr.data.core.testing.addOnce
import dev.zacsweers.fieldspottr.data.core.testing.awaitFailed
import dev.zacsweers.fieldspottr.data.core.testing.awaitSucceeded
import dev.zacsweers.fieldspottr.data.core.testing.testClock
import dev.zacsweers.fieldspottr.data.core.testing.testDataScope
import dev.zacsweers.fieldspottr.data.core.testing.testDataScopeFactory
import kotlin.test.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** [DataQuery.update] and [KeyedDataQueries.update]: a write whose answer replaces the value. */
class QueryUpdateTest {
  // Returns 100 plus how many calls have started, so a fetch's value stands apart from an answer
  private val fetch: TestFetch<Int> = TestFetch { 100 + fetch.callCount }
  // The server's answer to an update
  private val write: TestFetch<Int> = TestFetch { 5 }
  private lateinit var data: TestDataScope

  private fun TestScope.query(store: QueryStore<Int>): DataQuery<Int> {
    data = testDataScope(clock = testClock(START))
    return data.query(store, Freshness.staleAfter(1.hours), fetch = fetch)
  }

  @Test
  fun `an update stores its answer with the time it began and never fetches`() = runTest {
    val store = QueryStore.inMemory(Fetched(1, START))
    val query = query(store)
    advanceTimeBy(1.minutes)
    write.hold()
    val update = query.update { write() }
    runCurrent()
    advanceTimeBy(1.seconds)

    write.release()
    update.awaitSucceeded()
    assertThat(store.data.value).isEqualTo(Fetched(5, START + 1.minutes))
    assertThat(fetch.callCount).isEqualTo(0)
    data.assertNoFailures()
  }

  @Test
  fun `state shows the old value updating then the answer`() = runTest {
    assertUpdateSequence { it.state }
  }

  @Test
  fun `stateAutoFetch shows the old value updating then the answer`() = runTest {
    assertUpdateSequence { it.stateAutoFetch }
  }

  @Test
  fun `an update never shows the old value as not updating over a store that lags`() = runTest {
    for (states in readers) {
      assertUpdateShownInOrder(lagging(lag = 1.seconds), states)
    }
  }

  @Test
  fun `an update never shows its answer as updating over a store whose write returns late`() =
    runTest {
      for (states in readers) {
        assertUpdateShownInOrder(lagging(writeReturnsAfter = 1.seconds), states)
      }
    }

  @Test
  fun `two updates in a row never show the first answer as not updating`() = runTest {
    val query = query(lagging(writeReturnsAfter = 1.seconds))
    advanceTimeBy(1.minutes)
    val seen = collectDispatched(query.state)
    val before = seen.size
    write.hold()
    val first = query.update { write() }
    // Returns without suspending, so the collector sees no change between the two writes
    val second = query.update { 6 }
    runCurrent()

    write.release()
    first.awaitSucceeded()
    second.awaitSucceeded()
    advanceTimeBy(5.seconds)
    assertUpdateShown(seen.drop(before), answer = Fetched(6, START + 1.minutes + 1.seconds))
  }

  @Test
  fun `an update behind a fetch never shows the old value as idle`() = runTest {
    val store = HeldStoreReadQueryStore(QueryStore.inMemory(Fetched(1, START)))
    val query = query(store)
    advanceTimeBy(1.minutes)
    val seen = collectDispatched(query.stateAutoFetch)
    fetch.hold()
    val refresh = query.refresh()
    runCurrent()
    val before = seen.size
    // Holds the read back of its answer, so its write phase lasts
    val update = query.update {
      store.holdNextRead(HeldRead.BeforeSubscribe)
      5
    }
    runCurrent()
    advanceTimeBy(1.minutes)

    fetch.release()
    refresh.awaitSucceeded()
    runCurrent()
    store.release()
    update.awaitSucceeded()
    runCurrent()
    val shown = seen.drop(before)
    // The fetch's 101 shows before its Idle does
    assertThat(shown.none { it.value == 1 && it.status == Idle }).isTrue()
    assertUpdateShown(shown, answer = Fetched(5, START + 2.minutes))
  }

  @Test
  fun `a late read of an older value during an update's write is not its answer`() = runTest {
    val lagging = LaggingQueryStore<Int>(lag = 10.seconds, writeReturnsAfter = 1.seconds)
    lagging.delegate.update { Fetched(1, START) }
    val store = HeldStoreReadQueryStore(lagging)
    val query = query(store)
    advanceTimeBy(1.minutes)
    val seen = collect(query.state)
    fetch.hold()
    val refresh = query.refresh()
    runCurrent()
    val before = seen.size
    val update = query.update { write() }
    runCurrent()
    advanceTimeBy(1.minutes)

    // Holds the read that the fetch's write record starts, so it delivers 101 during the update
    store.holdNextRead(HeldRead.AfterFirstValue)
    fetch.release()
    runCurrent()
    advanceTimeBy(1.seconds)
    runCurrent()
    store.release()
    runCurrent()
    refresh.awaitSucceeded()
    update.awaitSucceeded()
    advanceTimeBy(30.seconds)
    assertUpdateShown(seen.drop(before), answer = Fetched(5, START + 2.minutes + 1.seconds))
  }

  @Test
  fun `a collector that arrives during an update shows it and skips the fetch`() = runTest {
    val stale = Fetched(1, START - 2.hours)
    val query = query(QueryStore.inMemory(stale))
    write.hold()
    val update = query.update { write() }
    runCurrent()

    val seen = collect(query.stateAutoFetch)
    write.release()
    update.awaitSucceeded()
    runCurrent()
    assertThat(seen)
      .containsExactly(
        QueryState(stale, Fetching(forced = false), isUpdating = true),
        QueryState(Fetched(5, START), Idle),
      )
    // Its check ran after the update and found the answer fresh
    assertThat(fetch.callCount).isEqualTo(0)
  }

  @Test
  fun `an update over a store that keeps milliseconds never shows its answer as updating`() =
    runTest {
      val clock = testClock(START)
      // Finer than a millisecond, like Clock.System on the JVM or iOS
      clock.shift(500.microseconds)
      data = testDataScope(clock = clock)
      val query =
        data.query(
          MillisQueryStore(Fetched(1, START)),
          Freshness.staleAfter(1.hours),
          fetch = fetch,
        )
      advanceTimeBy(1.minutes)
      val seen = collect(query.state)

      write.hold()
      val update = query.update { write() }
      runCurrent()
      write.release()
      update.awaitSucceeded()
      runCurrent()
      assertThat(seen)
        .containsExactly(
          QueryState(Fetched(1, START), Idle),
          QueryState(Fetched(1, START), Idle, isUpdating = true),
          QueryState(Fetched(5, START + 1.minutes), Idle),
        )
    }

  @Test
  fun `an update shows as updating while it waits behind a fetch`() = runTest {
    val stale = Fetched(1, START - 2.hours)
    val query = query(QueryStore.inMemory(stale))
    val seen = collect(query.state)
    fetch.hold()
    val background = query.fetchIfStale()
    runCurrent()

    val before = seen.size
    val update = query.update { write() }
    runCurrent()
    assertThat(write.callCount).isEqualTo(0)
    assertThat(seen.last())
      .isEqualTo(QueryState(stale, Fetching(forced = false), isUpdating = true))
    fetch.release()
    background.awaitSucceeded()
    update.awaitSucceeded()
    runCurrent()
    assertUpdateShown(seen.drop(before), answer = Fetched(5, START))
  }

  @Test
  fun `a forced request during an update fetches after it`() = runTest {
    val store = QueryStore.inMemory(Fetched(1, START))
    val query = query(store)
    advanceTimeBy(1.minutes)
    write.hold()
    val update = query.update { write() }
    runCurrent()

    val refresh = query.refresh()
    runCurrent()
    assertThat(fetch.callCount).isEqualTo(0)
    advanceTimeBy(1.seconds)
    write.release()
    update.awaitSucceeded()
    refresh.awaitSucceeded()
    assertThat(fetch.callCount).isEqualTo(1)
    assertThat(store.data.value).isEqualTo(Fetched(101, START + 1.minutes + 1.seconds))
  }

  @Test
  fun `an unforced request during an update reads its answer and skips the fetch`() = runTest {
    val store = QueryStore.inMemory(Fetched(1, START - 2.hours))
    val query = query(store)
    write.hold()
    val update = query.update { write() }
    runCurrent()

    val check = query.fetchIfStale()
    write.release()
    update.awaitSucceeded()
    check.awaitSucceeded()
    assertThat(fetch.callCount).isEqualTo(0)
    assertThat(store.data.value).isEqualTo(Fetched(5, START))
  }

  @Test
  fun `a failed update reports its failure and leaves the value marked stale`() = runTest {
    val store = QueryStore.inMemory(Fetched(1, START))
    val query = query(store)
    val rejected = IllegalStateException("rejected")
    write.respond = { throw rejected }

    assertThat(query.update { write() }.awaitFailed<IllegalStateException>())
      .isSameInstanceAs(rejected)
    assertThat(data.actionFailures.take()).containsExactly(rejected)
    data.fetchFailures.assertNone()
    assertThat(query.state.first())
      .isEqualTo(QueryState(Fetched(1, START, invalidated = true), Idle))
    // Nothing retries it
    advanceTimeBy(1.hours)
    assertThat(write.callCount).isEqualTo(1)
  }

  @Test
  fun `a successful update clears a failed status and the hold-off`() = runTest {
    val query = query(QueryStore.inMemory())
    fetch.respond = { error("offline") }
    query.dataAutoFetch.first()
    runCurrent()
    assertThat(query.status.value).isInstanceOf<Failed>()
    data.fetchFailures.take()

    query.update { write() }.awaitSucceeded()
    assertThat(query.status.value).isEqualTo(Idle)
    // Without the hold-off, a collector of stale data fetches at once
    query.invalidate().awaitSucceeded()
    fetch.respond = { 7 }
    query.dataAutoFetch.first()
    runCurrent()
    assertThat(fetch.callCount).isEqualTo(2)
  }

  @Test
  fun `an invalidate call while an update runs stores its answer marked stale`() = runTest {
    val store = QueryStore.inMemory(Fetched(1, START))
    val query = query(store)
    write.hold()
    val update = query.update { write() }
    runCurrent()

    val invalidation = query.invalidate()
    write.release()
    update.awaitSucceeded()
    invalidation.awaitSucceeded()
    assertThat(store.data.value).isEqualTo(Fetched(5, START, invalidated = true))
  }

  @Test
  fun `an invalidate call before a queued update starts leaves its answer fresh`() = runTest {
    val store = QueryStore.inMemory(Fetched(1, START - 2.hours))
    val query = query(store)
    fetch.hold()
    val background = query.fetchIfStale()
    runCurrent()
    val update = query.update { write() }
    val invalidation = query.invalidate()

    fetch.release()
    background.awaitSucceeded()
    update.awaitSucceeded()
    invalidation.awaitSucceeded()
    // The write started after the call, so its answer is newer than the change
    assertThat(store.data.value).isEqualTo(Fetched(5, START))
  }

  @Test
  fun `a rejected update runs nothing and reports nothing`() = runTest {
    val query = query(QueryStore.inMemory(Fetched(1, START)))
    write.hold()
    val first = query.update(Admission.Reject(Unit)) { write() }
    val second = query.update(Admission.Reject(Unit)) { write() }
    second.awaitFailed<CommandRejectedException>()

    write.release()
    first.awaitSucceeded()
    assertThat(write.callCount).isEqualTo(1)
    assertThat(query.state.first().isUpdating).isFalse()
    data.assertNoFailures()
  }

  @Test
  fun `the second of two queued updates reads the answer of the first`() = runTest {
    val store = QueryStore.inMemory(Fetched(1, START))
    val query = query(store)
    write.hold()
    query.update { write() }
    val second = query.update { checkNotNull(query.data.first()).value + 1 }

    write.release()
    second.awaitSucceeded()
    assertThat(store.data.value?.value).isEqualTo(6)
  }

  @Test
  fun `an update that awaits its own query's request fails at once`() = runTest {
    val query = query(QueryStore.inMemory(Fetched(1, START)))
    val update = query.update {
      query.refresh().await()
      write()
    }

    update.awaitFailed<IllegalStateException>()
    assertThat(write.callCount).isEqualTo(0)
  }

  @Test
  fun `an update stopped with its owner stores nothing and stops updating`() = runTest {
    val owner =
      CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
    val factory = testDataScopeFactory(clock = testClock(START))
    val store = QueryStore.inMemory(Fetched(1, START))
    val query = factory.create(owner).query(store, Freshness.staleAfter(1.hours), fetch = fetch)
    write.hold()
    val update = query.update { write() }
    runCurrent()

    owner.cancel()
    runCurrent()
    assertThat(update.state.value).isEqualTo(OperationState.Cancelled)
    assertThat(store.data.value).isEqualTo(Fetched(1, START))
    assertThat(query.state.first().isUpdating).isFalse()
    factory.assertNoFailures()
  }

  @Test
  fun `an estimate stored inside an update shows until the answer`() = runTest {
    val store = QueryStore.inMemory(Fetched(1, START))
    val query = query(store)
    advanceTimeBy(1.minutes)
    write.hold()
    val update = query.update { withEstimate(store, 4) { write() } }
    runCurrent()

    assertThat(query.state.first())
      .isEqualTo(QueryState(Fetched(4, START, invalidated = true), Idle, isUpdating = true))
    write.release()
    update.awaitSucceeded()
    assertThat(store.data.value).isEqualTo(Fetched(5, START + 1.minutes))
  }

  @Test
  fun `a failed update restores the value its estimate replaced`() = runTest {
    val store = QueryStore.inMemory(Fetched(1, START))
    val query = query(store)
    write.respond = { error("rejected") }

    query.update { withEstimate(store, 4) { write() } }.awaitFailed<IllegalStateException>()
    // Restored, then marked stale like any failed update
    assertThat(store.data.value).isEqualTo(Fetched(1, START, invalidated = true))
  }

  @Test
  fun `an update over an optimistic store lands under a waiting change`() = runTest {
    val send = TestSend<Add>()
    send.hold(Add("b"))
    val data =
      testDataScope(
        clock = testClock(START),
        senders = setOf(UpdateTags.sender { add, id -> send(add, id) }),
      )
    val truth = QueryStore.inMemory(Fetched(listOf("a"), START))
    val store = data.optimisticStore<List<String>, Add>(UpdateTags, base = truth, apply = ::addOnce)
    val query = data.query(store, Freshness.staleAfter(1.hours)) { listOf("a") }
    advanceTimeBy(1.minutes)
    val change = store.mutate(Add("b"))
    runCurrent()

    query.update { listOf("a", "z") }.awaitSucceeded()
    assertThat(truth.data.value).isEqualTo(Fetched(listOf("a", "z"), START + 1.minutes))
    assertThat(query.data.first()?.value).isEqualTo(listOf("a", "z", "b"))
    send.release(Add("b"))
    change.awaitSucceeded()
    assertThat(query.data.first()?.value).isEqualTo(listOf("a", "z", "b"))
    data.assertNoFailures()
  }

  @Test
  fun `a waiting change shows as updating until its commit lands`() = runTest {
    val send = TestSend<Add>()
    send.hold(Add("b"))
    val (store, query) = optimistic(UpdateTags, UpdateTags.sender { add, id -> send(add, id) })
    val seen = collectTags(query.state)

    val change = store.mutate(Add("b"))
    runCurrent()
    send.release(Add("b"))
    change.awaitSucceeded()
    runCurrent()
    assertThat(seen)
      .containsExactly(
        QueryState(Fetched(listOf("a"), START), Idle),
        QueryState(Fetched(listOf("a", "b"), START), Idle, isUpdating = true),
        QueryState(Fetched(listOf("a", "b"), START), Idle),
      )
  }

  @Test
  fun `a commit that replaces the truth shows the answer as confirmed at once`() = runTest {
    val send = TestSend<Add>()
    send.hold(Add("b"))
    val (store, query) =
      optimistic(
        ReplyingUpdateTags,
        ReplyingUpdateTags.exchangingSender { add, id ->
          send(add, id)
          listOf("a", add.tag.uppercase())
        },
      )
    val seen = collectTags(query.state)

    val change = store.mutate(Add("b"))
    runCurrent()
    send.release(Add("b"))
    change.awaitSucceeded()
    runCurrent()
    assertThat(seen.map { it.value to it.isUpdating })
      .containsExactly(
        listOf("a") to false,
        listOf("a", "b") to true,
        listOf("a", "B") to false,
      )
  }

  @Test
  fun `a change that fails for good stops showing as updating`() = runTest {
    val (store, query) =
      optimistic(UpdateTags, UpdateTags.sender { _, _ -> throw PermanentFailure("No") })
    val seen = collectTags(query.state)

    store.mutate(Add("b")).awaitFailed<PermanentFailure>()
    runCurrent()
    assertThat(seen.last()).isEqualTo(QueryState(Fetched(listOf("a"), START), Idle))
    assertThat(seen.map { it.isUpdating }).containsExactly(false, true, false)
    optimisticData.actionFailures.take()
  }

  @Test
  fun `a discarded change stops showing as updating`() = runTest {
    val send = TestSend<Add>()
    val (store, query) =
      optimistic(UpdateTags, UpdateTags.sender { add, id -> send(add, id) }, online = false)
    val seen = collectTags(query.state)

    store.mutate(Add("b"))
    runCurrent()
    assertThat(seen.last().isUpdating).isTrue()
    store.discard(store.pending.first().single().id).awaitSucceeded()
    runCurrent()
    assertThat(seen.last()).isEqualTo(QueryState(Fetched(listOf("a"), START), Idle))
    assertThat(send.sent).isEmpty()
  }

  @Test
  fun `a fetch that lands under a waiting change keeps showing it as updating`() = runTest {
    val send = TestSend<Add>()
    send.hold(Add("b"))
    val (store, query) = optimistic(UpdateTags, UpdateTags.sender { add, id -> send(add, id) })
    val seen = collectTags(query.state)
    val change = store.mutate(Add("b"))
    runCurrent()

    query.refresh().awaitSucceeded()
    runCurrent()
    assertThat(seen.last())
      .isEqualTo(QueryState(Fetched(listOf("a", "z", "b"), START), Idle, isUpdating = true))
    send.release(Add("b"))
    change.awaitSucceeded()
    runCurrent()
    assertThat(seen.last()).isEqualTo(QueryState(Fetched(listOf("a", "z", "b"), START), Idle))
  }

  @Test
  fun `a key's update keeps its query built until it settles`() = runTest {
    val stores = QueryStore.inMemoryByKey<String, Int>()
    val values = keyed(stores)
    write.hold()
    val update = values.update("a") { write() }
    runCurrent()
    assertThat(values.keysHeld).isEqualTo(1)

    write.release()
    update.awaitSucceeded()
    runCurrent()
    assertThat(values.keysHeld).isEqualTo(0)
    assertThat(stores("a").data.value).isEqualTo(Fetched(5, START))
  }

  @Test
  fun `a rejected update on a key leaves its query free`() = runTest {
    val values = keyed(QueryStore.inMemoryByKey())
    write.hold()
    val first = values.update("a", Admission.Reject(Unit)) { write() }
    values.update("a", Admission.Reject(Unit)) { write() }.awaitFailed<CommandRejectedException>()

    write.release()
    first.awaitSucceeded()
    runCurrent()
    assertThat(values.keysHeld).isEqualTo(0)
  }

  @Test
  fun `a reject key on one key leaves another key's update alone`() = runTest {
    val values = keyed(QueryStore.inMemoryByKey())
    write.hold()
    val a = values.update("a", Admission.Reject(Unit)) { write() }
    val b = values.update("b", Admission.Reject(Unit)) { write() }

    write.release()
    a.awaitSucceeded()
    b.awaitSucceeded()
    assertThat(write.callCount).isEqualTo(2)
  }

  private lateinit var optimisticData: TestDataScope

  /**
   * A tag list query over an optimistic store of [key] whose truth holds `[a]`, sending through
   * [sender]. Its fetch returns `[a, z]`.
   */
  private fun TestScope.optimistic(
    key: OutboxKey<Add, out List<String>>,
    sender: OutboxSender<Add>,
    online: Boolean = true,
  ): Pair<OptimisticQueryStore<List<String>, Add>, DataQuery<List<String>>> {
    optimisticData =
      testDataScope(clock = testClock(START), online = online, senders = setOf(sender))
    val truth = QueryStore.inMemory(Fetched(listOf("a"), START))
    val store = optimisticData.optimisticStore(key, base = truth, apply = ::addOnce)
    val query = optimisticData.query(store, Freshness.staleAfter(1.hours)) { listOf("a", "z") }
    return store to query
  }

  /** Collects a tag list query's [states] in the background, unconfined, into the returned list. */
  private fun TestScope.collectTags(
    states: Flow<QueryState<List<String>>>
  ): List<QueryState<List<String>>> {
    val seen = mutableListOf<QueryState<List<String>>>()
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
      states.collect { seen += it }
    }
    runCurrent()
    return seen
  }

  /** The two flows that show [QueryState.isUpdating]. */
  private val readers: List<(DataQuery<Int>) -> Flow<QueryState<Int>>> =
    listOf({ it.state }, { it.stateAutoFetch })

  private fun TestScope.keyed(
    stores: InMemoryQueryStores<String, Int>
  ): KeyedDataQueries<String, Int> {
    data = testDataScope(clock = testClock(START))
    return data.keyed(
      store = stores,
      freshness = Freshness.staleAfter(1.hours),
      fetch = TestKeyedFetch { 100 },
    )
  }

  /** A store seeded with 1 fetched at [START] that delays as [LaggingQueryStore] does. */
  private fun lagging(
    lag: Duration = Duration.ZERO,
    writeReturnsAfter: Duration = Duration.ZERO,
  ): QueryStore<Int> {
    val store = LaggingQueryStore<Int>(lag, writeReturnsAfter)
    store.delegate.update { Fetched(1, START) }
    return store
  }

  /**
   * Collects [states] in the background into the returned list. The collector runs unconfined, so
   * it sees every change of the query's progress, also one that a later change follows at once.
   */
  private fun TestScope.collect(states: Flow<QueryState<Int>>): List<QueryState<Int>> {
    val seen = mutableListOf<QueryState<Int>>()
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
      states.collect { seen += it }
    }
    runCurrent()
    return seen
  }

  /**
   * Collects [states] in the background on the test's own dispatcher, like a UI collector on the
   * main thread, so it can miss changes that follow each other at once.
   */
  private fun TestScope.collectDispatched(states: Flow<QueryState<Int>>): List<QueryState<Int>> {
    val seen = mutableListOf<QueryState<Int>>()
    backgroundScope.launch { states.collect { seen += it } }
    runCurrent()
    return seen
  }

  /** Runs one held update of 1 to 5 under a collector of [states] and checks every value shown. */
  private suspend fun TestScope.assertUpdateSequence(
    states: (DataQuery<Int>) -> Flow<QueryState<Int>>
  ) {
    val query = query(QueryStore.inMemory(Fetched(1, START)))
    advanceTimeBy(1.minutes)
    val seen = collect(states(query))
    write.hold()
    val update = query.update { write() }
    runCurrent()
    write.release()
    update.awaitSucceeded()
    runCurrent()
    assertThat(seen)
      .containsExactly(
        QueryState(Fetched(1, START), Idle),
        QueryState(Fetched(1, START), Idle, isUpdating = true),
        QueryState(Fetched(5, START + 1.minutes), Idle),
      )
  }

  /** Runs one held update over [store] under a collector of [states] and checks the promise. */
  private suspend fun TestScope.assertUpdateShownInOrder(
    store: QueryStore<Int>,
    states: (DataQuery<Int>) -> Flow<QueryState<Int>>,
  ) {
    val query = query(store)
    advanceTimeBy(1.minutes)
    val seen = collect(states(query))
    val before = seen.size
    write.hold()
    val update = query.update { write() }
    runCurrent()
    write.release()
    update.awaitSucceeded()
    advanceTimeBy(5.seconds)
    assertUpdateShown(seen.drop(before), answer = Fetched(5, START + 1.minutes))
  }

  /**
   * Checks what a collector showed from an update's call on: every value before [answer] as
   * updating, and [answer] as not updating, last.
   */
  private fun assertUpdateShown(shown: List<QueryState<Int>>, answer: Fetched<Int>) {
    assertThat(shown).isNotEmpty()
    for (state in shown) {
      assertThat(state.isUpdating).isEqualTo(state.fetched != answer)
    }
    assertThat(shown.last()).isEqualTo(QueryState(answer, Idle))
  }

  /**
   * Stores [estimate] marked stale for the duration of [write], and puts back what [store] held
   * when [write] fails, as an update shows a change before the server answers.
   */
  private suspend fun withEstimate(
    store: InMemoryQueryStore<Int>,
    estimate: Int,
    write: suspend () -> Int,
  ): Int {
    val before = store.data.value
    return rollbackOnFailure(rollback = { store.update { before } }) {
      store.update { it?.copy(value = estimate, invalidated = true) }
      write()
    }
  }

  private companion object {
    val START: Instant = Instant.parse("2026-06-10T12:00:00Z")
  }
}

private val UpdateTags = OutboxKey<Add>("updateTags")

private val ReplyingUpdateTags = OutboxKey.replying<Add, List<String>>("replyingUpdateTags")
