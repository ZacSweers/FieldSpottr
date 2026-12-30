// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThanOrEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.messageContains
import dev.zacsweers.fieldspottr.data.core.FetchStatus.Idle
import dev.zacsweers.fieldspottr.data.core.testing.HeldStoreReadQueryStore
import dev.zacsweers.fieldspottr.data.core.testing.HeldStoreReadQueryStore.HeldRead
import dev.zacsweers.fieldspottr.data.core.testing.TestDataScope
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.TestFetch
import dev.zacsweers.fieldspottr.data.core.testing.TestKeyedFetch
import dev.zacsweers.fieldspottr.data.core.testing.assertCancelled
import dev.zacsweers.fieldspottr.data.core.testing.assertFailed
import dev.zacsweers.fieldspottr.data.core.testing.assertRunning
import dev.zacsweers.fieldspottr.data.core.testing.assertSucceeded
import dev.zacsweers.fieldspottr.data.core.testing.testClock
import dev.zacsweers.fieldspottr.data.core.testing.testDataScope
import dev.zacsweers.fieldspottr.data.core.testing.testDataScopeFactory
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield

/**
 * [QueryGroup] and [DataScope.write]: a fetch that overlaps a write of its group runs again after
 * it, so a change the write adds to the stored rows never counts twice.
 *
 * Each test steps through one interleaving on the test scheduler and asserts the state after
 * `runCurrent()`, so an engine that hangs fails the test at once. A fake server counts completions,
 * and a write raises its count and then adds one to the stored count, as an app's row edit does.
 * Each test compares the stored count with the server's.
 */
class QueryGroupTest {
  private val server = CountServer()
  private val fetch = TestFetch { server.respond() }
  private val pageFetch = TestKeyedFetch<Int, Counted> { page -> server.respond(page) }
  private lateinit var data: TestDataScope
  private lateinit var group: QueryGroup

  private fun TestScope.setUp(waitForFetches: Duration = Duration.ZERO) {
    data = testDataScope(clock = testClock(START))
    group = data.newQueryGroup(waitForFetches)
  }

  /** A school count query in [group], fresh for an hour, that reads [fetch]. */
  private fun schools(store: QueryStore<Counted>, freshness: Freshness = HOUR): DataQuery<Counted> =
    data.query(store, freshness, group = group, fetch = fetch)

  /** School count pages in [group], read with [pageFetch]. */
  private fun pages(
    stores: (Int) -> QueryStore<Counted>,
    freshness: Freshness = HOUR,
    maxFetches: Int = Int.MAX_VALUE,
  ): KeyedDataQueries<Int, Counted> =
    data.keyed(stores, freshness, maxFetches = maxFetches, group = group, fetch = pageFetch)

  /** A write that completes a task on the server and then adds it to [rows]. */
  @IgnorableReturnValue
  private fun completeTask(rows: InMemoryQueryStore<Counted>): Operation =
    data.write(group) {
      server.complete()
      rows.addCompletion()
    }

  // The six timings of a count that a write could add twice

  @Test
  fun `a refresh that lands before the edit with the completion counts it once`() = runTest {
    setUp()
    val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val schools = schools(rows)
    advanceTimeBy(1.minutes)
    val request = server.hold(Read.OnRelease)
    val refresh = schools.refresh()
    runCurrent()

    val edit = CompletableDeferred<Unit>()
    val write =
      data.write(group) {
        server.complete()
        edit.await()
        rows.addCompletion()
      }
    runCurrent()
    // The answer holds the completion and arrives before the write edits the rows
    request.release()
    runCurrent()
    edit.complete(Unit)
    runCurrent()

    write.assertSucceeded()
    refresh.assertSucceeded()
    assertThat(rows.count()).isEqualTo(server.count)
    assertThat(fetch.callCount).isEqualTo(2)
  }

  @Test
  fun `a refresh from before the completion that lands after the edit counts it once`() = runTest {
    setUp()
    val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val schools = schools(rows)
    advanceTimeBy(1.minutes)
    val request = server.hold(Read.OnSend)
    val refresh = schools.refresh()
    runCurrent()

    val write = completeTask(rows)
    runCurrent()
    request.release()
    runCurrent()

    write.assertSucceeded()
    refresh.assertSucceeded()
    assertThat(rows.count()).isEqualTo(server.count)
    assertThat(fetch.callCount).isEqualTo(2)
  }

  @Test
  fun `a first load from before the completion that lands after the write counts it`() = runTest {
    setUp()
    val rows = QueryStore.inMemory<Counted>()
    val schools = schools(rows)
    val request = server.hold(Read.OnSend)
    val load = schools.fetchIfStale()
    runCurrent()

    // Nothing is stored yet, so the edit changes nothing
    val write = completeTask(rows)
    runCurrent()
    request.release()
    runCurrent()

    write.assertSucceeded()
    load.assertSucceeded()
    assertThat(rows.count()).isEqualTo(server.count)
    assertThat(fetch.callCount).isEqualTo(2)
    assertThat(schools.status.value).isEqualTo(Idle)
  }

  @Test
  fun `a write waits for the store call of a refresh answer and then counts once`() = runTest {
    setUp()
    val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val store = HeldWriteStore(rows)
    val schools = schools(store)
    advanceTimeBy(1.minutes)
    store.holdNextWrite()
    val refresh = schools.refresh()
    runCurrent()

    // The store is still writing the answer from before the completion when the write wants to edit
    val write = completeTask(rows)
    runCurrent()
    store.release()
    runCurrent()

    write.assertSucceeded()
    refresh.assertSucceeded()
    assertThat(rows.count()).isEqualTo(server.count)
    // The store took the answer before the write started, so the fetch doesn't ask again
    assertThat(fetch.callCount).isEqualTo(1)
  }

  @Test
  fun `a write waits for the store call of a first load and then counts once`() = runTest {
    setUp()
    val rows = QueryStore.inMemory<Counted>()
    val store = HeldWriteStore(rows)
    val schools = schools(store)
    store.holdNextWrite()
    val load = schools.fetchIfStale()
    runCurrent()

    val write = completeTask(rows)
    runCurrent()
    store.release()
    runCurrent()

    write.assertSucceeded()
    load.assertSucceeded()
    assertThat(rows.count()).isEqualTo(server.count)
    assertThat(fetch.callCount).isEqualTo(1)
  }

  @Test
  fun `a page first opened during a write counts the completion once`() = runTest {
    setUp()
    val stores = QueryStore.inMemoryByKey<Int, Counted>()
    val pages = pages(stores)
    val edit = CompletableDeferred<Unit>()
    val write =
      data.write(group) {
        server.complete()
        edit.await()
        stores(1).addCompletion()
      }
    runCurrent()

    // The page's answer holds the completion and would land before the edit
    backgroundScope.launch { pages.stateAutoFetch(1).collect {} }
    runCurrent()
    edit.complete(Unit)
    runCurrent()

    write.assertSucceeded()
    assertThat(stores(1).count()).isEqualTo(server.count)
    assertThat(pageFetch.callCount(1)).isEqualTo(1)
  }

  // A write never waits for a fetch's request

  @Test
  fun `an answer that a write overlapped is never stored`() = runTest {
    setUp()
    val listener = FetchCounter()
    val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val schools = data.query(rows, HOUR, listener = listener, group = group, fetch = fetch)
    advanceTimeBy(1.minutes)
    val first = server.hold(Read.OnSend)
    val second = server.hold(Read.OnSend)
    val refresh = schools.refresh()
    runCurrent()
    completeTask(rows).also { runCurrent() }.assertSucceeded()
    first.release()
    runCurrent()

    // The same refresh asks again, and the store holds the write's edit alone
    val edited = Fetched(Counted(count = 1, version = 0), START)
    assertThat(rows.data.value).isEqualTo(edited)
    assertThat(fetch.callCount).isEqualTo(2)
    refresh.assertRunning()
    assertThat(schools.status.value).isEqualTo(FetchStatus.Fetching(forced = true))
    assertThat(listener.ends).isEmpty()

    // So the edit stays when the second request fails
    second.fail()
    runCurrent()
    refresh.assertFailed<ServerFailure>()
    assertThat(rows.data.value).isEqualTo(edited)
    assertThat(listener.starts).isEqualTo(1)
    assertThat(listener.ends).containsExactly(QueryListener.FetchOutcome.Failed)
  }

  @Test
  fun `a write sends its request while a refresh waits for the server`() = runTest {
    setUp()
    val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val schools = schools(rows)
    advanceTimeBy(1.minutes)
    val request = server.hold(Read.OnSend)
    val refresh = schools.refresh()
    runCurrent()

    val write = completeTask(rows)
    runCurrent()
    write.assertSucceeded()
    refresh.assertRunning()
    request.release()
    runCurrent()

    // The refresh settles under the handle it returned first
    refresh.assertSucceeded()
    assertThat(fetch.callCount).isEqualTo(2)
    assertThat(rows.count()).isEqualTo(server.count)
  }

  @Test
  fun `a write runs while a store that emits nothing holds the read after a fetch`() = runTest {
    setUp()
    val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val store = HeldStoreReadQueryStore(rows)
    val schools = schools(store)
    // A collector makes the fetch read the store back after its write
    backgroundScope.launch { schools.stateAutoFetch.collect {} }
    runCurrent()
    advanceTimeBy(1.minutes)
    store.holdNextRead(HeldRead.BeforeSubscribe)
    val refresh = schools.refresh()
    runCurrent()
    refresh.assertRunning()
    assertThat(rows.data.value?.fetchedAt).isEqualTo(START + 1.minutes)

    val write = completeTask(rows)
    runCurrent()
    write.assertSucceeded()
    store.release()
    runCurrent()

    refresh.assertSucceeded()
    assertThat(rows.count()).isEqualTo(server.count)
    assertThat(fetch.callCount).isEqualTo(1)
  }

  // What a fetch that a write overlaps costs

  @Test
  fun `writes queued together cost one more request`() = runTest {
    setUp()
    val listener = FetchCounter()
    val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val schools = data.query(rows, HOUR, listener = listener, group = group, fetch = fetch)
    advanceTimeBy(1.minutes)
    val request = server.hold(Read.OnSend)
    val refresh = schools.refresh()
    runCurrent()

    val gate = CompletableDeferred<Unit>()
    val first =
      data.write(group) {
        gate.await()
        server.complete()
        rows.addCompletion()
      }
    val writes = listOf(first, completeTask(rows), completeTask(rows))
    runCurrent()
    // The answer arrives during the first write, and the refresh waits for all three
    request.release()
    runCurrent()
    gate.complete(Unit)
    runCurrent()

    writes.forEach { it.assertSucceeded() }
    refresh.assertSucceeded()
    assertThat(rows.count()).isEqualTo(server.count)
    assertThat(fetch.callCount).isEqualTo(2)
    // The listener hears one fetch, however many requests it sent
    assertThat(listener.starts).isEqualTo(1)
    assertThat(listener.ends).containsExactly(QueryListener.FetchOutcome.Stored)
  }

  @Test
  fun `a refresh made after a queued write asks after it`() = runTest {
    setUp()
    val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val schools = schools(rows)
    advanceTimeBy(1.minutes)
    val gate = CompletableDeferred<Unit>()
    val first =
      data.write(group) {
        server.complete()
        gate.await()
        rows.addCompletion()
      }
    runCurrent()
    // Queued behind the first write, and called before the refresh
    val second = completeTask(rows)
    val refresh = schools.refresh()
    runCurrent()
    gate.complete(Unit)
    runCurrent()

    first.assertSucceeded()
    second.assertSucceeded()
    refresh.assertNoOlderThan(2, rows)
    assertThat(fetch.callCount).isEqualTo(1)
    assertThat(rows.count()).isEqualTo(server.count)
  }

  @Test
  fun `a refresh and a save called inside a write run after it`() = runTest {
    setUp()
    val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val schools = schools(rows)
    val tasks = tasks(QueryStore.inMemory(Fetched(Counted(0, 0), START)))
    advanceTimeBy(1.minutes)
    val order = mutableListOf<String>()
    val called = mutableListOf<Operation>()
    val edit = CompletableDeferred<Unit>()
    val write =
      data.write(group) {
        server.complete()
        called += schools.refresh()
        called += tasks.save {
          order += "save"
          server.answer()
        }
        edit.await()
        rows.addCompletion()
        order += "write ends"
      }
    runCurrent()
    assertThat(fetch.callCount).isEqualTo(0)
    edit.complete(Unit)
    runCurrent()

    write.assertSucceeded()
    called.forEach { it.assertSucceeded() }
    assertThat(order).containsExactly("write ends", "save")
    assertThat(rows.count()).isEqualTo(server.count)
  }

  @Test
  fun `a check shares a queued refresh while a write is pending`() = runTest {
    setUp()
    val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    var queued = 0
    val listener =
      object : QueryListener {
        override fun commandQueued(operation: Operation) {
          queued++
        }
      }
    val schools = data.query(rows, HOUR, listener = listener, group = group, fetch = fetch)
    advanceTimeBy(1.minutes)
    val gate = CompletableDeferred<Unit>()
    val write =
      data.write(group) {
        server.complete()
        gate.await()
        rows.addCompletion()
      }
    runCurrent()
    // The save holds the query's key while it waits for the write, so the refresh stays queued
    val save = schools.save { server.answer() }
    val refresh = schools.refresh()
    runCurrent()
    // A queued refresh starts after the write, so the check may share it
    val check = schools.fetchIfStale()
    gate.complete(Unit)
    runCurrent()

    listOf(write, save, refresh, check).forEach { it.assertSucceeded() }
    assertThat(queued).isEqualTo(2)
    assertThat(fetch.callCount).isEqualTo(1)
    assertThat(rows.count()).isEqualTo(server.count)
  }

  @Test
  fun `a fetch with no write during its request sends one request`() = runTest {
    setUp()
    val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val schools = schools(rows)
    completeTask(rows)
    runCurrent()

    val refresh = schools.refresh()
    runCurrent()

    refresh.assertSucceeded()
    assertThat(fetch.callCount).isEqualTo(1)
    assertThat(rows.count()).isEqualTo(server.count)
  }

  @Test
  fun `pages that wait for the page before land when a write overlaps them`() = runTest {
    setUp()
    val stores = QueryStore.inMemoryByKey<Int, Counted>()
    lateinit var pages: KeyedDataQueries<Int, Counted>
    // Each page asks the server only once the page before it has data
    val waitingFetch =
      TestKeyedFetch<Int, Counted> { page ->
        if (page > 1) {
          pages.data(page - 1).first { it != null }
        }
        server.respond(page)
      }
    pages = data.keyed(stores, HOUR, maxFetches = 2, group = group, fetch = waitingFetch)
    val request = server.hold(Read.OnSend, key = 1)
    val loads = pages.refresh(listOf(1, 2, 3))
    runCurrent()

    val write =
      data.write(group) {
        server.complete()
        (1..3).forEach { stores(it).addCompletion() }
      }
    runCurrent()
    request.release()
    runCurrent()

    write.assertSucceeded()
    loads.assertSucceeded()
    for (page in 1..3) {
      assertThat(stores(page).count(), "page $page").isEqualTo(server.count)
      assertThat(pages.status(page).first(), "page $page").isEqualTo(Idle)
    }
  }

  @Test
  fun `the fetch of a reconnect check waits for a write`() = runTest {
    data = testDataScope(clock = testClock(START), online = false)
    group = data.newQueryGroup()
    val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val schools = schools(rows)
    advanceTimeBy(2.hours)
    // The stale data's first check fails offline, so the reconnect checks again
    server.hold(Read.OnSend).fail()
    backgroundScope.launch { schools.stateAutoFetch.collect {} }
    runCurrent()
    assertThat(schools.status.value).isInstanceOf<FetchStatus.Failed>()

    val edit = CompletableDeferred<Unit>()
    val write =
      data.write(group) {
        server.complete()
        edit.await()
        rows.addCompletion()
      }
    runCurrent()
    data.online.value = true
    runCurrent()
    assertThat(fetch.callCount).isEqualTo(1)
    edit.complete(Unit)
    runCurrent()

    write.assertSucceeded()
    assertThat(fetch.callCount).isEqualTo(2)
    assertThat(rows.count()).isEqualTo(server.count)
    assertThat(schools.status.value).isEqualTo(Idle)
  }

  // A refresh made after a write gets no outcome from before it

  @Test
  fun `a refresh after a write never shares an answer from before it`() = runTest {
    setUp()
    val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val schools = schools(rows)
    advanceTimeBy(1.minutes)
    val request = server.hold(Read.OnSend)
    val before = schools.refresh()
    runCurrent()

    completeTask(rows)
    val version = server.version + 1
    val after = schools.refresh()
    runCurrent()
    request.release()
    runCurrent()

    after.assertNoOlderThan(version, rows)
    assertSettled(before, after)
    assertThat(rows.count()).isEqualTo(server.count)
  }

  @Test
  fun `a refresh after a write never shares a failure from before it`() = runTest {
    setUp()
    val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val schools = schools(rows)
    advanceTimeBy(1.minutes)
    val request = server.hold(Read.OnSend)
    val before = schools.refresh()
    runCurrent()

    completeTask(rows)
    val version = server.version + 1
    val after = schools.refresh()
    runCurrent()
    request.fail()
    runCurrent()

    after.assertNoOlderThan(version, rows)
    assertSettled(before, after)
  }

  @Test
  fun `a refresh after a write never shares a check that a refresh took over before it`() =
    runTest {
      setUp()
      val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
      val schools = schools(rows)
      advanceTimeBy(2.hours)
      // The check's own request, then the forced request of the takeover
      server.hold(Read.OnSend)
      val takeover = server.hold(Read.OnSend)
      val check = schools.fetchIfStale()
      runCurrent()
      val first = schools.refresh()
      runCurrent()
      assertThat(fetch.callCount).isEqualTo(2)

      completeTask(rows)
      val version = server.version + 1
      val after = schools.refresh()
      runCurrent()
      takeover.fail()
      runCurrent()

      after.assertNoOlderThan(version, rows)
      assertSettled(check, first, after)
      assertThat(rows.count()).isEqualTo(server.count)
    }

  @Test
  fun `a refresh after a write never shares a fetch that stored but has not settled`() = runTest {
    setUp()
    val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val store = HeldStoreReadQueryStore(rows)
    val schools = schools(store)
    backgroundScope.launch { schools.stateAutoFetch.collect {} }
    runCurrent()
    advanceTimeBy(1.minutes)
    store.holdNextRead(HeldRead.BeforeSubscribe)
    val before = schools.refresh()
    runCurrent()
    // Stored, and held in the read after its write
    before.assertRunning()
    assertThat(rows.data.value?.fetchedAt).isEqualTo(START + 1.minutes)

    completeTask(rows)
    val version = server.version + 1
    val after = schools.refresh()
    runCurrent()
    store.release()
    runCurrent()

    after.assertNoOlderThan(version, rows)
    assertSettled(before, after)
    assertThat(rows.count()).isEqualTo(server.count)
  }

  @Test
  fun `a refresh after a settled write never shares a failure from before it`() = runTest {
    setUp()
    val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val schools = schools(rows)
    advanceTimeBy(1.minutes)
    val request = server.hold(Read.OnSend)
    val before = schools.refresh()
    runCurrent()

    completeTask(rows).also { runCurrent() }.assertSucceeded()
    val after = schools.refresh()
    runCurrent()
    request.fail()
    runCurrent()

    after.assertNoOlderThan(server.version, rows)
    assertSettled(before, after)
  }

  @Test
  fun `a refresh after a settled write never shares a fetch that stored but has not settled`() =
    runTest {
      setUp()
      val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
      val store = HeldStoreReadQueryStore(rows)
      val schools = schools(store)
      backgroundScope.launch { schools.stateAutoFetch.collect {} }
      runCurrent()
      advanceTimeBy(1.minutes)
      store.holdNextRead(HeldRead.BeforeSubscribe)
      val before = schools.refresh()
      runCurrent()
      before.assertRunning()

      completeTask(rows).also { runCurrent() }.assertSucceeded()
      val after = schools.refresh()
      runCurrent()
      store.release()
      runCurrent()

      after.assertNoOlderThan(server.version, rows)
      assertSettled(before, after)
      assertThat(rows.count()).isEqualTo(server.count)
    }

  @Test
  fun `a check after a settled write never shares a failure from before it`() = runTest {
    setUp()
    val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val schools = schools(rows)
    advanceTimeBy(2.hours)
    val request = server.hold(Read.OnSend)
    val before = schools.refresh()
    runCurrent()

    completeTask(rows).also { runCurrent() }.assertSucceeded()
    val check = schools.fetchIfStale()
    runCurrent()
    request.fail()
    runCurrent()

    check.assertNoOlderThan(server.version, rows)
    assertSettled(before, check)
  }

  @Test
  fun `a collector after a settled write never shares a failure from before it`() = runTest {
    setUp()
    val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val schools = schools(rows)
    advanceTimeBy(2.hours)
    val request = server.hold(Read.OnSend)
    val before = schools.refresh()
    runCurrent()

    completeTask(rows).also { runCurrent() }.assertSucceeded()
    val version = server.version
    backgroundScope.launch { schools.stateAutoFetch.collect {} }
    runCurrent()
    request.fail()
    runCurrent()

    before.assertFailed<ServerFailure>()
    // The collector's own check fetched after the failure
    assertThat(schools.status.value).isEqualTo(Idle)
    assertThat(fetch.callCount).isEqualTo(2)
    assertThat(rows.data.value?.value?.version).isNotNull().isGreaterThanOrEqualTo(version)
  }

  @Test
  fun `with no write in between a second refresh shares the first`() = runTest {
    setUp()
    val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val schools = schools(rows)
    advanceTimeBy(1.minutes)
    val request = server.hold(Read.OnSend)
    val first = schools.refresh()
    runCurrent()

    val second = schools.refresh()
    runCurrent()
    request.release()
    runCurrent()

    first.assertSucceeded()
    second.assertSucceeded()
    assertThat(fetch.callCount).isEqualTo(1)
  }

  @Test
  fun `a second refresh keeps the place of one that waits for a permit`() = runTest {
    setUp()
    val pages = pages(QueryStore.inMemoryByKey(), maxFetches = 1)
    val request = server.hold(Read.OnSend, key = 1)
    val refreshes = mutableListOf(pages.refresh(1))
    runCurrent()
    // Page 2 is next in line for the only permit, and its second refresh shares the first
    for (page in listOf(2, 3, 2)) {
      refreshes += pages.refresh(page)
      runCurrent()
    }
    request.release()
    runCurrent()

    refreshes.forEach { it.assertSucceeded() }
    assertThat(pageFetch.calls).containsExactly(1, 2, 3)
  }

  @Test
  fun `a request that fails during a write settles Failed and the next fetch waits`() = runTest {
    setUp()
    val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val schools = schools(rows)
    advanceTimeBy(1.minutes)
    val request = server.hold(Read.OnSend)
    val refresh = schools.refresh()
    runCurrent()

    val edit = CompletableDeferred<Unit>()
    val write =
      data.write(group) {
        server.complete()
        edit.await()
        rows.addCompletion()
      }
    runCurrent()
    request.fail()
    runCurrent()
    // It doesn't wait for the write to settle
    refresh.assertFailed<ServerFailure>()
    assertThat(schools.status.value).isInstanceOf<FetchStatus.Failed>()

    val next = schools.refresh()
    runCurrent()
    assertThat(fetch.callCount).isEqualTo(1)
    edit.complete(Unit)
    runCurrent()

    write.assertSucceeded()
    next.assertSucceeded()
    assertThat(fetch.callCount).isEqualTo(2)
    assertThat(rows.count()).isEqualTo(server.count)
  }

  // A save on a query of the group is a write

  @Test
  fun `a save makes an overlapping fetch of another query run again`() = runTest {
    setUp()
    val schoolRows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val schools = schools(schoolRows)
    val tasks = tasks(QueryStore.inMemory(Fetched(Counted(0, 0), START)))
    advanceTimeBy(1.minutes)
    val request = server.hold(Read.OnSend)
    val refresh = schools.refresh()
    runCurrent()

    val save = tasks.save {
      server.complete()
      schoolRows.addCompletion()
      server.answer()
    }
    runCurrent()
    request.release()
    runCurrent()

    save.assertSucceeded()
    refresh.assertSucceeded()
    assertThat(fetch.callCount).isEqualTo(2)
    assertThat(schoolRows.count()).isEqualTo(server.count)
  }

  @Test
  fun `an edit a save makes to another query's rows counts once`() = runTest {
    setUp()
    val schoolRows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val schools = schools(schoolRows)
    val tasks = tasks(QueryStore.inMemory(Fetched(Counted(0, 0), START)))
    advanceTimeBy(1.minutes)
    val request = server.hold(Read.OnRelease)
    val refresh = schools.refresh()
    runCurrent()

    val edit = CompletableDeferred<Unit>()
    val save = tasks.save {
      server.complete()
      edit.await()
      schoolRows.addCompletion()
      server.answer()
    }
    runCurrent()
    request.release()
    runCurrent()
    edit.complete(Unit)
    runCurrent()

    save.assertSucceeded()
    refresh.assertSucceeded()
    assertThat(schoolRows.count()).isEqualTo(server.count)
  }

  @Test
  fun `a save waits for the writes called before it and sends its request once`() = runTest {
    setUp()
    val tasks = tasks(QueryStore.inMemory(Fetched(Counted(0, 0), START)))
    val order = mutableListOf<String>()
    val gate = CompletableDeferred<Unit>()
    val first =
      data.write(group) {
        order += "first write starts"
        gate.await()
        order += "first write ends"
      }
    val second = data.write(group) { order += "second write" }
    val save = tasks.save {
      order += "save"
      server.answer()
    }
    // Called after the save, so the save doesn't wait for it
    val third = data.write(group) { order += "third write" }
    runCurrent()
    gate.complete(Unit)
    runCurrent()

    listOf(first, second, save, third).forEach { it.assertSucceeded() }
    assertThat(order)
      .containsExactly(
        "first write starts",
        "first write ends",
        "second write",
        "save",
        "third write",
      )
  }

  // A group whose writes wait for requests in flight

  /** The answer would be gone for good if the device went offline before a second request. */
  @Test
  fun `a write that waits for a first load edits its answer without a second request`() = runTest {
    setUp(waitForFetches = 10.seconds)
    val rows = QueryStore.inMemory<Counted>()
    val schools = schools(rows)
    val request = server.hold(Read.OnSend)
    val load = schools.fetchIfStale()
    runCurrent()

    val write = completeTask(rows)
    advanceTimeBy(5.seconds)
    runCurrent()
    write.assertRunning()
    assertThat(server.count).isEqualTo(0)
    request.release()
    runCurrent()

    load.assertSucceeded()
    write.assertSucceeded()
    assertThat(rows.count()).isEqualTo(1)
    assertThat(server.count).isEqualTo(1)
    assertThat(fetch.callCount).isEqualTo(1)
  }

  @Test
  fun `a save waits for the request of another query and edits its answer`() = runTest {
    setUp(waitForFetches = 10.seconds)
    val schoolRows = QueryStore.inMemory<Counted>()
    val schools = schools(schoolRows)
    val tasks = tasks(QueryStore.inMemory(Fetched(Counted(0, 0), START)))
    val request = server.hold(Read.OnSend)
    val load = schools.fetchIfStale()
    runCurrent()

    val save = tasks.save {
      server.complete()
      schoolRows.addCompletion()
      server.answer()
    }
    runCurrent()
    assertThat(server.count).isEqualTo(0)
    request.release()
    runCurrent()

    load.assertSucceeded()
    save.assertSucceeded()
    assertThat(schoolRows.count()).isEqualTo(1)
    assertThat(fetch.callCount).isEqualTo(1)
  }

  @Test
  fun `a write that waits for a request begins at once when it fails`() = runTest {
    setUp(waitForFetches = 10.seconds)
    val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val schools = schools(rows)
    val request = server.hold(Read.OnSend)
    val refresh = schools.refresh()
    runCurrent()
    val write = completeTask(rows)
    runCurrent()
    write.assertRunning()
    request.fail()
    runCurrent()

    refresh.assertFailed<ServerFailure>()
    write.assertSucceeded()
    assertThat(rows.count()).isEqualTo(server.count)
  }

  /** One request lands in time and one doesn't, so the wait doesn't start over in between. */
  @Test
  fun `a request that outlasts the wait of a write is sent again after it`() = runTest {
    setUp(waitForFetches = 10.seconds)
    val rows = QueryStore.inMemory<Counted>()
    val listener = FetchCounter()
    val schools = data.query(rows, HOUR, listener = listener, group = group, fetch = fetch)
    val pageRows = QueryStore.inMemoryByKey<Int, Counted>()
    val pages = pages(pageRows)
    val quick = server.hold(Read.OnSend, key = 1)
    val pageLoad = pages.fetchIfStale(1)
    runCurrent()
    val slow = server.hold(Read.OnRelease)
    val load = schools.fetchIfStale()
    runCurrent()

    val write =
      data.write(group) {
        server.complete()
        rows.addCompletion()
        pageRows(1).addCompletion()
      }
    runCurrent()
    advanceTimeBy(6.seconds)
    quick.release()
    runCurrent()
    pageLoad.assertSucceeded()
    advanceTimeBy(4.seconds - 1.milliseconds)
    runCurrent()
    write.assertRunning()
    advanceTimeBy(1.milliseconds)
    runCurrent()
    write.assertSucceeded()
    // This answer already holds the completion
    slow.release()
    runCurrent()

    load.assertSucceeded()
    assertThat(rows.count()).isEqualTo(server.count)
    assertThat(pageRows(1).count()).isEqualTo(server.count)
    assertThat(fetch.callCount).isEqualTo(2)
    assertThat(pageFetch.callCount).isEqualTo(1)
    assertThat(listener.starts).isEqualTo(1)
    assertThat(listener.ends).containsExactly(QueryListener.FetchOutcome.Stored)
  }

  @Test
  fun `writes queued behind a request that hangs wait for it once`() = runTest {
    setUp(waitForFetches = 10.seconds)
    val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val schools = schools(rows)
    server.hold(Read.OnSend)
    val refresh = schools.refresh()
    runCurrent()

    val first = completeTask(rows)
    val second = completeTask(rows)
    runCurrent()
    advanceTimeBy(10.seconds)
    runCurrent()

    first.assertSucceeded()
    second.assertSucceeded()
    refresh.assertRunning()
    assertThat(rows.count()).isEqualTo(server.count)
  }

  /** The fetch waits for the save's lock when the write is called, so it has sent nothing yet. */
  @Test
  fun `a write waits for the request of a fetch that was ahead of it behind a save`() = runTest {
    setUp(waitForFetches = 10.seconds)
    val rows = QueryStore.inMemory<Counted>()
    val schools = schools(rows)
    val tasks = tasks(QueryStore.inMemory(Fetched(Counted(0, 0), START)))
    val gate = CompletableDeferred<Unit>()
    val save = tasks.save {
      gate.await()
      server.answer()
    }
    runCurrent()
    val request = server.hold(Read.OnSend)
    val load = schools.fetchIfStale()
    runCurrent()
    assertThat(fetch.callCount).isEqualTo(0)
    val write = completeTask(rows)
    runCurrent()
    gate.complete(Unit)
    runCurrent()
    save.assertSucceeded()
    write.assertRunning()
    request.release()
    runCurrent()

    load.assertSucceeded()
    write.assertSucceeded()
    assertThat(rows.count()).isEqualTo(1)
    assertThat(fetch.callCount).isEqualTo(1)
  }

  /** A save holds back no other query's fetch, so steady requests could hold it back for good. */
  @Test
  fun `a save does not wait for a request sent during its wait`() = runTest {
    setUp(waitForFetches = 10.seconds)
    val schools = schools(QueryStore.inMemory())
    val pages = pages(QueryStore.inMemoryByKey())
    val tasks = tasks(QueryStore.inMemory(Fetched(Counted(0, 0), START)))
    val request = server.hold(Read.OnSend)
    schools.fetchIfStale()
    runCurrent()
    val save = tasks.save { server.answer() }
    runCurrent()
    val later = server.hold(Read.OnSend, key = 1)
    val pageLoad = pages.fetchIfStale(1)
    runCurrent()
    assertThat(pageFetch.callCount).isEqualTo(1)
    save.assertRunning()
    request.release()
    runCurrent()

    save.assertSucceeded()
    pageLoad.assertRunning()
    later.release()
    runCurrent()
    pageLoad.assertSucceeded()
  }

  @Test
  fun `a refresh that replaces an awaited request asks after the write`() = runTest {
    setUp(waitForFetches = 10.seconds)
    val rows = QueryStore.inMemory<Counted>()
    val schools = schools(rows)
    server.hold(Read.OnSend)
    val load = schools.fetchIfStale()
    runCurrent()
    val write = completeTask(rows)
    runCurrent()
    write.assertRunning()

    val refresh = schools.refresh()
    runCurrent()

    write.assertSucceeded()
    load.assertSucceeded()
    refresh.assertSucceeded()
    assertThat(fetch.callCount).isEqualTo(2)
    assertThat(rows.count()).isEqualTo(server.count)
  }

  /** Page 2 waits for page 1, whose fetch waits for the write, and the write waits for page 2. */
  @Test
  fun `a fetch that waits for one behind a waiting write lands after the wait`() = runTest {
    setUp(waitForFetches = 10.seconds)
    val stores = QueryStore.inMemoryByKey<Int, Counted>()
    lateinit var pages: KeyedDataQueries<Int, Counted>
    val gate = CompletableDeferred<Unit>()
    val waitingFetch =
      TestKeyedFetch<Int, Counted> { page ->
        if (page == 2) {
          gate.await()
          pages.dataAutoFetch(1).first { it != null }
        }
        server.respond(page)
      }
    pages = data.keyed(stores, HOUR, maxFetches = 2, group = group, fetch = waitingFetch)
    val load = pages.fetchIfStale(2)
    runCurrent()
    val write =
      data.write(group) {
        server.complete()
        (1..2).forEach { stores(it).addCompletion() }
      }
    runCurrent()
    gate.complete(Unit)
    runCurrent()
    write.assertRunning()
    load.assertRunning()
    advanceTimeBy(10.seconds)
    runCurrent()

    write.assertSucceeded()
    load.assertSucceeded()
    for (page in 1..2) {
      assertThat(stores(page).count(), "page $page").isEqualTo(server.count)
      assertThat(pages.status(page).first(), "page $page").isEqualTo(Idle)
    }
  }

  @Test
  fun `a write never begins when its data scope ends as the wait runs out`() = runTest {
    val owner =
      CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
    data = testDataScopeFactory(clock = testClock(START)).create(owner)
    group = data.newQueryGroup(waitForFetches = 10.seconds)
    val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val schools = schools(rows)
    server.hold(Read.OnSend)
    val refresh = schools.refresh()
    runCurrent()
    val write = completeTask(rows)
    runCurrent()
    write.assertRunning()
    // Runs after the wait timed out, and before the write goes on
    backgroundScope.launch {
      delay(10.seconds)
      owner.cancel()
    }
    runCurrent()
    advanceTimeBy(10.seconds)
    runCurrent()

    write.assertCancelled()
    refresh.assertCancelled()
    assertThat(server.count).isEqualTo(0)
    assertThat(schools.status.value).isEqualTo(Idle)
  }

  @Test
  fun `a negative or infinite wait for fetches throws`() = runTest {
    setUp()
    assertFailsWith<IllegalArgumentException> { data.newQueryGroup((-1).seconds) }
    assertFailsWith<IllegalArgumentException> { data.newQueryGroup(Duration.INFINITE) }
  }

  // After a write that may have reached the server, every query of the group is stale

  @Test
  fun `after a failed write every query is stale`() = runTest {
    val fixture = staleFixture()
    val write =
      data.write(group) {
        server.complete()
        throw WriteFailure()
      }
    runCurrent()

    write.assertFailed<WriteFailure>()
    fixture.assertEveryQueryStale()
  }

  @Test
  fun `after a write that cancelled itself every query is stale`() = runTest {
    val fixture = staleFixture()
    val write =
      data.write(group) {
        server.complete()
        currentCoroutineContext().cancel()
        yield()
      }
    runCurrent()

    write.assertCancelled()
    fixture.assertEveryQueryStale()
  }

  @Test
  fun `after a write whose child coroutine failed every query is stale`() = runTest {
    val fixture = staleFixture()
    val write =
      data.write(group) {
        server.complete()
        CoroutineScope(currentCoroutineContext()).launch { throw WriteFailure() }
      }
    runCurrent()

    write.assertFailed<WriteFailure>()
    fixture.assertEveryQueryStale()
  }

  @Test
  fun `after a failed save every query is stale`() = runTest {
    val fixture = staleFixture()
    val save =
      fixture.tasks.save {
        server.complete()
        throw WriteFailure()
      }
    runCurrent()

    save.assertFailed<WriteFailure>()
    fixture.assertEveryQueryStale()
  }

  @Test
  fun `a failed save and its failed marks go to the action handler`() = runTest {
    setUp()
    val offline = WriteFailure()
    val store =
      object : QueryStore<Counted> by QueryStore.inMemory<Counted>() {
        override suspend fun invalidate() {
          throw offline
        }
      }
    fetch.respond = { throw offline }
    val schools = schools(store)
    schools.refresh()
    runCurrent()
    assertThat(data.fetchFailures.take()).containsExactly(offline)

    val save = schools.save { throw offline }
    runCurrent()
    save.assertFailed<WriteFailure>()
    data.fetchFailures.assertNone()
    // The save's own mark, the save, and the mark that the group asks each query for
    assertThat(data.actionFailures.take()).containsExactly(offline, offline, offline)
  }

  @Test
  fun `a save that cancels itself marks nothing`() = runTest {
    val fixture = staleFixture()
    val save =
      fixture.tasks.save {
        currentCoroutineContext().cancel()
        yield()
        server.answer()
      }
    runCurrent()

    save.assertCancelled()
    fixture.assertNoQueryStale()
  }

  @Test
  fun `a fetch that waited for a failed write stores a fresh value at the same time`() = runTest {
    val fixture = staleFixture()
    val gate = CompletableDeferred<Unit>()
    val write =
      data.write(group) {
        server.complete()
        gate.await()
        throw WriteFailure()
      }
    runCurrent()
    val refresh = fixture.schools.refresh()
    val page = fixture.pages.refresh(1)
    runCurrent()
    assertThat(fetch.callCount).isEqualTo(0)
    assertThat(pageFetch.callCount).isEqualTo(0)
    gate.complete(Unit)
    runCurrent()

    write.assertFailed<WriteFailure>()
    refresh.assertSucceeded()
    page.assertSucceeded()
    // The clock never moved, so the answers share the failure's time
    assertThat(fixture.schoolRows.data.value).isEqualTo(Fetched(server.answer(), START))
    assertThat(fixture.pageStores(1).data.value).isEqualTo(Fetched(server.answer(), START))
    val again = listOf(fixture.schools.fetchIfStale(), fixture.pages.fetchIfStale(1))
    runCurrent()
    again.forEach { it.assertSucceeded() }
    assertThat(fetch.callCount).isEqualTo(1)
    assertThat(pageFetch.callCount).isEqualTo(1)
  }

  @Test
  fun `a fetch that a failed write overlapped stores a fresh value at the same time`() = runTest {
    val fixture = staleFixture()
    val request = server.hold(Read.OnSend)
    val refresh = fixture.schools.refresh()
    runCurrent()
    val write =
      data.write(group) {
        server.complete()
        throw WriteFailure()
      }
    runCurrent()
    write.assertFailed<WriteFailure>()
    request.release()
    runCurrent()

    refresh.assertSucceeded()
    assertThat(fixture.schoolRows.data.value).isEqualTo(Fetched(server.answer(), START))
    val again = fixture.schools.fetchIfStale()
    runCurrent()
    again.assertSucceeded()
    assertThat(fetch.callCount).isEqualTo(2)
  }

  // Admission

  @Test
  fun `two taps with one join key run once`() = runTest {
    setUp()
    var runs = 0
    val gate = CompletableDeferred<Unit>()
    val first =
      data.write(group, Admission.Join("tap")) {
        runs++
        gate.await()
      }
    val second = data.write(group, Admission.Join("tap")) { runs++ }
    runCurrent()
    gate.complete(Unit)
    runCurrent()

    first.assertSucceeded()
    second.assertSucceeded()
    assertThat(runs).isEqualTo(1)
  }

  @Test
  fun `a rejected tap changes nothing`() = runTest {
    val fixture = staleFixture()
    val gate = CompletableDeferred<Unit>()
    val accepted = data.write(group, Admission.Reject("tap")) { gate.await() }
    runCurrent()
    var ran = false
    val rejected = data.write(group, Admission.Reject("tap")) { ran = true }

    rejected.assertFailed<CommandRejectedException>()
    gate.complete(Unit)
    runCurrent()
    accepted.assertSucceeded()
    assertThat(ran).isFalse()
    fixture.assertNoQueryStale()
  }

  // Every handle settles, the status ends Idle and the permit is free

  @Test
  fun `a write during a takeover leaves everything settled`() = runTest {
    setUp()
    val stores = QueryStore.inMemoryByKey<Int, Counted>()
    val pages = pages(stores, maxFetches = 1)
    keepFirstPage(pages)
    server.hold(Read.OnSend, key = 1)
    val takeover = server.hold(Read.OnSend, key = 1)
    val check = pages.fetchIfStale(1)
    runCurrent()
    val refresh = pages.refresh(1)
    runCurrent()

    val write = completeTask(stores(1))
    runCurrent()
    takeover.release()
    runCurrent()

    assertSettled(check, refresh, write)
    assertThat(stores(1).count()).isEqualTo(server.count)
    assertIdleWithFreePermit(pages)
  }

  @Test
  fun `a takeover while a fetch waits for a write leaves everything settled`() = runTest {
    setUp()
    val stores = QueryStore.inMemoryByKey<Int, Counted>()
    val pages = pages(stores, maxFetches = 1)
    keepFirstPage(pages)
    val gate = CompletableDeferred<Unit>()
    val write =
      data.write(group) {
        server.complete()
        gate.await()
      }
    runCurrent()
    val check = pages.fetchIfStale(1)
    runCurrent()
    val refresh = pages.refresh(1)
    runCurrent()
    // Neither the check nor its takeover asked the server yet
    assertThat(pageFetch.callCount).isEqualTo(0)
    gate.complete(Unit)
    runCurrent()

    assertSettled(check, refresh, write)
    assertThat(pageFetch.callCount).isEqualTo(1)
    assertThat(stores(1).count()).isEqualTo(server.count)
    assertIdleWithFreePermit(pages)
  }

  @Test
  fun `a fetch that cancels itself after a write overlapped it leaves everything settled`() =
    runTest {
      setUp()
      val stores = QueryStore.inMemoryByKey<Int, Counted>()
      lateinit var cancelling: TestKeyedFetch<Int, Counted>
      // The second request for page 1, which a write made, cancels its own fetch
      cancelling = TestKeyedFetch { page ->
        if (page == 1 && cancelling.callCount(1) == 2) {
          currentCoroutineContext().cancel()
          yield()
        }
        server.respond(page)
      }
      val pages = data.keyed(stores, HOUR, maxFetches = 1, group = group, fetch = cancelling)
      keepFirstPage(pages)
      val request = server.hold(Read.OnSend, key = 1)
      val refresh = pages.refresh(1)
      runCurrent()

      val write = completeTask(stores(1))
      runCurrent()
      request.release()
      runCurrent()

      write.assertSucceeded()
      refresh.assertCancelled()
      assertThat(cancelling.callCount(1)).isEqualTo(2)
      assertThat(pages.status(1).first()).isEqualTo(Idle)
      val other = pages.refresh(2)
      runCurrent()
      other.assertSucceeded()
    }

  @Test
  fun `the end of the data scope while a fetch waits to run again settles everything`() = runTest {
    val owner =
      CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
    data = testDataScopeFactory(clock = testClock(START)).create(owner)
    group = data.newQueryGroup()
    val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val schools = schools(rows)
    advanceTimeBy(1.minutes)
    val request = server.hold(Read.OnSend)
    val refresh = schools.refresh()
    runCurrent()
    val gate = CompletableDeferred<Unit>()
    val write =
      data.write(group) {
        server.complete()
        gate.await()
      }
    runCurrent()
    // The answer is from before the write, so the refresh must wait for it and ask again
    request.release()
    runCurrent()
    refresh.assertRunning()

    owner.cancel()
    runCurrent()

    refresh.assertCancelled()
    write.assertCancelled()
    assertThat(schools.status.value).isEqualTo(Idle)
    assertThat(rows.data.value).isEqualTo(Fetched(Counted(0, 0), START))
  }

  @Test
  fun `a grouped save that waits for a write never sends once its owner has stopped`() = runTest {
    val owner =
      CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
    // Eager, so the write unwinds inside cancel() and frees the save that waits for it
    data = testDataScopeFactory(eager = true, clock = testClock(START)).create(owner)
    group = data.newQueryGroup()
    val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val schools = schools(rows)
    val write = data.write(group) { awaitCancellation() }
    val save = schools.save {
      server.complete()
      server.answer()
    }

    owner.cancel()
    runCurrent()

    assertThat(server.count).isEqualTo(0)
    assertThat(rows.data.value).isEqualTo(Fetched(Counted(0, 0), START))
    write.assertCancelled()
    save.assertCancelled()
  }

  @Test
  fun `a grouped fetch that waits for a write never sends once its owner has stopped`() = runTest {
    val owner =
      CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
    // Eager, so the write unwinds inside cancel() and frees the fetch that waits for it
    data = testDataScopeFactory(eager = true, clock = testClock(START)).create(owner)
    group = data.newQueryGroup()
    val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val schools = schools(rows)
    val write = data.write(group) { awaitCancellation() }
    val refresh = schools.refresh()

    owner.cancel()
    runCurrent()

    assertThat(fetch.callCount).isEqualTo(0)
    assertThat(rows.data.value).isEqualTo(Fetched(Counted(0, 0), START))
    write.assertCancelled()
    refresh.assertCancelled()
  }

  @Test
  fun `a grouped fetch that waits to store its answer never stores it once its owner has stopped`() =
    runTest {
      val owner =
        CoroutineScope(
          backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job])
        )
      // Eager, so the first fetch unwinds inside cancel() and frees the group's lock for the second
      data = testDataScopeFactory(eager = true, clock = testClock(START)).create(owner)
      group = data.newQueryGroup()
      val held = HeldWriteStore(QueryStore.inMemory(Fetched(Counted(0, 0), START)))
      val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
      val first = schools(held)
      val second = schools(rows)
      // Later than the stored fetch time, so a stored answer shows
      advanceTimeBy(1.minutes)
      val firstAnswer = server.hold(Read.OnSend)
      val secondAnswer = server.hold(Read.OnSend)
      val storing = first.refresh()
      val waiting = second.refresh()
      held.holdNextWrite()
      // The first fetch takes the group's lock and waits in its store call
      firstAnswer.release()
      // The second has its answer and waits for the lock
      secondAnswer.release()

      owner.cancel()
      runCurrent()

      assertThat(rows.data.value).isEqualTo(Fetched(Counted(0, 0), START))
      storing.assertCancelled()
      waiting.assertCancelled()
    }

  // A store call that throws

  @Test
  fun `a store call that throws for a fetch leaves the group usable`() = runTest {
    setUp()
    val rows = QueryStore.inMemoryByKey<Int, Counted>()
    val failing = FailingWriteStore(rows(1))
    val pages = pages({ page -> if (page == 1) failing else rows(page) }, maxFetches = 1)
    keepFirstPage(pages)
    failing.failNext = true
    val refresh = pages.refresh(1)
    runCurrent()
    refresh.assertFailed<StoreFailure>()

    val write = completeTask(rows(1))
    val next = pages.refresh(1)
    runCurrent()

    write.assertSucceeded()
    next.assertSucceeded()
    assertThat(rows(1).count()).isEqualTo(server.count)
    assertIdleWithFreePermit(pages)
  }

  @Test
  fun `a store call that throws for a save makes every query stale`() = runTest {
    val taskStore = FailingWriteStore(QueryStore.inMemory(Fetched(Counted(0, 0), START)))
    val fixture = staleFixture(taskStore)
    taskStore.failNext = true
    val save =
      fixture.tasks.save {
        server.complete()
        server.answer()
      }
    runCurrent()

    save.assertFailed<StoreFailure>()
    fixture.assertEveryQueryStale()
    val write = data.write(group) {}
    val refresh = fixture.schools.refresh()
    runCurrent()
    write.assertSucceeded()
    refresh.assertSucceeded()
  }

  // A fetch that a newer refresh replaces

  @Test
  fun `a fetch replaced while it waits for a write settles with its replacement`() = runTest {
    setUp()
    val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val schools = schools(rows)
    advanceTimeBy(1.minutes)
    val gate = CompletableDeferred<Unit>()
    val write =
      data.write(group) {
        server.complete()
        gate.await()
        rows.addCompletion()
      }
    runCurrent()
    val first = schools.refresh()
    runCurrent()
    assertThat(fetch.callCount).isEqualTo(0)

    // The first refresh waits for the first write only, so it could store before this one starts
    val queued = completeTask(rows)
    val second = schools.refresh()
    runCurrent()
    gate.complete(Unit)
    runCurrent()

    write.assertSucceeded()
    queued.assertSucceeded()
    first.assertSucceeded()
    second.assertNoOlderThan(server.version, rows)
    assertThat(fetch.callCount).isEqualTo(1)
    assertThat(rows.count()).isEqualTo(server.count)
    assertGroupUsable(schools, rows)
  }

  @Test
  fun `a fetch replaced while it waits for the lock settles with its replacement`() = runTest {
    setUp()
    val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val schools = schools(rows)
    advanceTimeBy(1.minutes)
    val request = server.hold(Read.OnSend)
    val first = schools.refresh()
    runCurrent()
    val gate = CompletableDeferred<Unit>()
    val write =
      data.write(group) {
        server.complete()
        gate.await()
        rows.addCompletion()
      }
    runCurrent()
    // The answer arrives while the write holds the group
    request.release()
    runCurrent()
    first.assertRunning()

    val second = schools.refresh()
    runCurrent()
    gate.complete(Unit)
    runCurrent()

    write.assertSucceeded()
    first.assertSucceeded()
    second.assertSucceeded()
    assertThat(fetch.callCount).isEqualTo(2)
    assertThat(rows.count()).isEqualTo(server.count)
    assertGroupUsable(schools, rows)
  }

  /** Fails unless one more write and one more refresh of [schools] land and count right. */
  private fun TestScope.assertGroupUsable(
    schools: DataQuery<Counted>,
    rows: InMemoryQueryStore<Counted>,
  ) {
    val write = completeTask(rows)
    val refresh = schools.refresh()
    runCurrent()
    write.assertSucceeded()
    refresh.assertSucceeded()
    assertThat(rows.count()).isEqualTo(server.count)
    assertThat(schools.status.value).isEqualTo(Idle)
  }

  // Work of a group can't wait for other work of the group

  @Test
  fun `awaiting work of the group inside a write throws`() = runTest {
    val fixture = staleFixture()
    val thrown = mutableListOf<Throwable?>()
    val write =
      data.write(group) {
        thrown += failureOf { fixture.schools.refresh() }
        thrown += failureOf { Operation.all(fixture.schools.refresh(), fixture.pages.refresh(1)) }
      }
    runCurrent()

    write.assertSucceeded()
    assertAllIllegalState(thrown)
  }

  @Test
  fun `awaiting work of the group inside a save throws`() = runTest {
    val fixture = staleFixture()
    val thrown = mutableListOf<Throwable?>()
    val save =
      fixture.tasks.save {
        thrown += failureOf { data.write(group) {} }
        thrown += failureOf { Operation.all(fixture.schools.refresh(), data.write(group) {}) }
        server.answer()
      }
    runCurrent()

    save.assertSucceeded()
    assertAllIllegalState(thrown)
  }

  @Test
  fun `awaiting work of the group inside a fetch throws`() = runTest {
    val fixture = staleFixture()
    val thrown = mutableListOf<Throwable?>()
    var calls = 0
    // Only the first run awaits. The writes it starts make the fetch ask once more.
    val waiting =
      data.query(QueryStore.inMemory(), NeverStale, group = group) {
        calls++
        if (calls == 1) {
          thrown += failureOf { data.write(group) {} }
          thrown += failureOf { fixture.pages.refresh(1) }
          thrown += failureOf { Operation.all(fixture.schools.refresh(), data.write(group) {}) }
        }
        server.answer()
      }
    val refresh = waiting.refresh()
    runCurrent()

    refresh.assertSucceeded()
    assertThat(calls).isEqualTo(2)
    assertThat(thrown).hasSize(3)
    assertAllIllegalState(thrown)
  }

  @Test
  fun `awaiting work of the group inside a store call throws`() = runTest {
    val fixture = staleFixture()
    val thrown = mutableListOf<Throwable?>()
    val rows = QueryStore.inMemory<Counted>()
    val store =
      QueryStore.of(
        data = rows.data,
        write = { fetched, keepsStored ->
          thrown += failureOf { data.write(group) {} }
          thrown += failureOf { Operation.all(data.write(group) {}, fixture.pages.refresh(1)) }
          rows.writeFetched(fetched, keepsStored)
        },
        clear = rows::clearFetched,
        invalidate = rows::invalidate,
      )
    val refresh = schools(store).refresh()
    runCurrent()

    refresh.assertSucceeded()
    assertAllIllegalState(thrown)
  }

  // A fetch that its own writes keep overlapping

  @Test
  fun `a fetch that awaits a write of its own group fails after one request`() = runTest {
    setUp()
    var calls = 0
    val query =
      data.query(QueryStore.inMemory(), NeverStale, group = group) {
        calls++
        data.write(group) { server.complete() }.await()
        server.answer()
      }
    val refresh = query.refresh()
    runCurrent()

    refresh.assertFailed<IllegalStateException>()
    assertThat(calls).isEqualTo(1)
  }

  @Test
  fun `a fetch that starts an overlapping write in each run fails after ten runs`() = runTest {
    setUp()
    var calls = 0
    val stores = QueryStore.inMemoryByKey<Int, Counted>()
    val pages =
      data.keyed(stores, NeverStale, maxFetches = 1, group = group) { page ->
        if (page == 1) {
          calls++
          startOverlappingWrite()
        }
        server.answer()
      }
    keepFirstPage(pages)
    val refresh = pages.refresh(1)
    runCurrent()

    assertThat(refresh.assertFailed<IllegalStateException>()).messageContains("10 times")
    assertThat(calls).isEqualTo(10)
    assertThat(pages.status(1).first()).isInstanceOf<FetchStatus.Failed>()
    // Another page can take the only permit
    pages.refresh(2).also { runCurrent() }.assertSucceeded()
  }

  @Test
  fun `a refresh that writes overlap nine times lands`() = runTest {
    setUp()
    var calls = 0
    val rows = QueryStore.inMemory<Counted>()
    val query =
      data.query(rows, NeverStale, group = group) {
        calls++
        if (calls <= 9) {
          startOverlappingWrite()
        }
        server.answer()
      }
    val refresh = query.refresh()
    runCurrent()

    refresh.assertSucceeded()
    assertThat(calls).isEqualTo(10)
    assertThat(rows.count()).isEqualTo(9)
    assertThat(server.count).isEqualTo(9)
  }

  @Test
  fun `a refresh that starts from the group listener's commandEnd lands`() =
    runTest(timeout = 10.seconds) {
      data = testDataScope(clock = testClock(START))
      lateinit var schools: DataQuery<Counted>
      var fromListener: Operation? = null
      group =
        data.newQueryGroup(
          listener =
            object : ActionListener {
              override fun commandEnd(operation: Operation, state: OperationState.Terminal) {
                if (fromListener == null) {
                  fromListener = schools.refresh()
                }
              }
            }
        )
      val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
      schools = schools(rows)
      val write = completeTask(rows)
      runCurrent()

      write.assertSucceeded()
      checkNotNull(fromListener).assertSucceeded()
      assertThat(fetch.callCount).isEqualTo(1)
      assertThat(rows.count()).isEqualTo(server.count)
    }

  // Ownership and the stores a group takes

  @Test
  fun `a group of another data scope throws for a query and for a write`() = runTest {
    setUp()
    val other = testDataScope(clock = testClock(START))
    assertFailsWith<IllegalArgumentException> {
      other.query(QueryStore.inMemory(), HOUR, group = group, fetch = fetch)
    }
    assertFailsWith<IllegalArgumentException> {
      other
        .keyed(QueryStore.inMemoryByKey(), HOUR, group = group, fetch = pageFetch)
        .fetchIfStale(1)
    }
    assertFailsWith<IllegalArgumentException> { other.write(group) {} }
  }

  @Test
  fun `an optimistic store with a group throws`() = runTest {
    val key = OutboxKey<Add>("tags")
    data =
      testDataScope(
        clock = testClock(START),
        online = false,
        senders = setOf(key.sender { _, _ -> }),
      )
    group = data.newQueryGroup()
    val store = data.optimisticStore(key, QueryStore.inMemory<List<String>>(), ::addOnce)
    @OptIn(DelicateDataLayerApi::class)
    class Wrapper : OptimisticQueryStore<List<String>, Add> by store
    for (optimistic in listOf(store, Wrapper())) {
      assertFailsWith<IllegalArgumentException> {
        data.query(optimistic, NeverStale, group = group) { emptyList() }
      }
    }
  }

  @Test
  fun `an optimistic store that a keyed set's store function returns with a group throws`() =
    runTest {
      val key = OutboxKey<KeyedMutation<Int, Add>>("tags")
      data =
        testDataScope(
          clock = testClock(START),
          online = false,
          senders = setOf(key.sender { _, _ -> }),
        )
      group = data.newQueryGroup()
      val stores =
        data.optimisticStores(
          key,
          QueryStore.inMemoryByKey<Int, List<String>>(),
          apply = ::addOnce,
        )
      // The set itself throws at once. A function that returns its stores throws by its first use.
      assertFailsWith<IllegalArgumentException> {
        data.keyed(stores, NeverStale, group = group) { emptyList() }
      }
      assertFailsWith<IllegalArgumentException> {
        data
          .keyed({ page: Int -> stores(page) }, NeverStale, group = group) { emptyList() }
          .fetchIfStale(1)
      }
    }

  // Groups and their listeners

  @Test
  fun `two groups never affect each other`() = runTest {
    setUp()
    val otherGroup = data.newQueryGroup()
    val rows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val otherRows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val otherFetch = TestFetch { server.respond() }
    val schools = schools(rows, NeverStale)
    val other = data.query(otherRows, NeverStale, group = otherGroup, fetch = otherFetch)
    advanceTimeBy(1.minutes)
    val request = server.hold(Read.OnSend)
    val otherRequest = server.hold(Read.OnSend)
    val refresh = schools.refresh()
    val otherRefresh = other.refresh()
    runCurrent()

    // A write of the other group makes only that group's fetch ask again
    val otherWrite =
      data.write(otherGroup) {
        server.complete()
        otherRows.addCompletion()
      }
    runCurrent()
    request.release()
    otherRequest.release()
    runCurrent()
    otherWrite.assertSucceeded()
    refresh.assertSucceeded()
    otherRefresh.assertSucceeded()
    assertThat(fetch.callCount).isEqualTo(1)
    assertThat(otherFetch.callCount).isEqualTo(2)

    // It runs beside a write of this group, and its failure marks only the other group stale
    val gate = CompletableDeferred<Unit>()
    val held = data.write(group) { gate.await() }
    val failed =
      data.write(otherGroup) {
        server.complete()
        throw WriteFailure()
      }
    runCurrent()
    held.assertRunning()
    failed.assertFailed<WriteFailure>()
    gate.complete(Unit)
    runCurrent()
    val checks = listOf(schools.fetchIfStale(), other.fetchIfStale())
    runCurrent()
    checks.forEach { it.assertSucceeded() }
    assertThat(fetch.callCount).isEqualTo(1)
    assertThat(otherFetch.callCount).isEqualTo(3)
  }

  @Test
  fun `the group's listener and failure handler hear its writes`() = runTest {
    data = testDataScope(clock = testClock(START))
    val events = mutableListOf<String>()
    val failures = TestFailures()
    val listener =
      object : ActionListener {
        override fun commandQueued(operation: Operation) {
          events += "queued"
        }

        override fun commandStart(operation: Operation) {
          events += "start"
        }

        override fun commandEnd(operation: Operation, state: OperationState.Terminal) {
          events += "end $state"
        }
      }
    group = data.newQueryGroup(listener = listener, onFailure = failures)
    val failure = WriteFailure()
    val write = data.write(group) { throw failure }
    runCurrent()

    write.assertFailed<WriteFailure>()
    assertThat(events).containsExactly("queued", "start", "end ${OperationState.Failed(failure)}")
    assertThat(failures.assertSingle<WriteFailure>()).isEqualTo(failure)
    data.actionFailures.assertNone()

    // A group without a handler of its own reports to the factory's
    val plain = data.newQueryGroup()
    data.write(plain) { throw WriteFailure() }
    runCurrent()
    data.actionFailures.assertSingle<WriteFailure>()
  }

  /** A task query in [group]. Its fetch reads the server's count without holding. */
  private fun tasks(rows: QueryStore<Counted>): DataQuery<Counted> =
    data.query(rows, HOUR, group = group) { server.answer() }

  /** Starts a write of [group] that completes a task, and waits until its block has started. */
  private suspend fun startOverlappingWrite() {
    val started = CompletableDeferred<Unit>()
    data.write(group) {
      started.complete(Unit)
      server.complete()
    }
    started.await()
  }

  /**
   * Queries over data fetched now with a clock that never moves: a school count, a task count, and
   * a page of school counts that no query uses. All are fresh for good unless marked stale.
   */
  private fun TestScope.staleFixture(
    taskStore: QueryStore<Counted> = QueryStore.inMemory(Fetched(Counted(0, 0), START))
  ): StaleFixture {
    setUp()
    val schoolRows = QueryStore.inMemory(Fetched(Counted(0, 0), START))
    val pageStores = QueryStore.inMemoryByKey<Int, Counted>()
    pageStores(1).update { Fetched(Counted(0, 0), START) }
    val taskFetch = TestFetch { server.answer() }
    return StaleFixture(
      test = this,
      schoolRows = schoolRows,
      pageStores = pageStores,
      schools = schools(schoolRows, NeverStale),
      pages = pages(pageStores, NeverStale),
      tasks =
        data.query(
          taskStore,
          NeverStale,
          group = group,
          fetch = taskFetch,
        ),
      taskFetch = taskFetch,
    )
  }

  private inner class StaleFixture(
    private val test: TestScope,
    val schoolRows: InMemoryQueryStore<Counted>,
    val pageStores: InMemoryQueryStores<Int, Counted>,
    val schools: DataQuery<Counted>,
    val pages: KeyedDataQueries<Int, Counted>,
    val tasks: DataQuery<Counted>,
    val taskFetch: TestFetch<Counted>,
  ) {
    /** Checks each query once. A stale one fetches the server's count. */
    private fun checkAll(): Int {
      val before = fetch.callCount + pageFetch.callCount + taskFetch.callCount
      val checks = listOf(schools.fetchIfStale(), pages.fetchIfStale(1), tasks.fetchIfStale())
      test.runCurrent()
      checks.forEach { it.assertSucceeded() }
      return fetch.callCount + pageFetch.callCount + taskFetch.callCount - before
    }

    fun assertEveryQueryStale() {
      assertThat(checkAll(), "requests").isEqualTo(3)
      assertThat(schoolRows.count()).isEqualTo(server.count)
      assertThat(pageStores(1).count()).isEqualTo(server.count)
    }

    fun assertNoQueryStale() {
      assertThat(checkAll(), "requests").isEqualTo(0)
    }
  }

  private companion object {
    val START: Instant = Instant.parse("2026-06-10T12:00:00Z")
    val HOUR: Freshness = Freshness.staleAfter(1.hours)
    val NeverStale: Freshness = Freshness.NeverStale
  }
}

/** What a count query stores: [count] completions, as of the server's [version]. */
private data class Counted(val count: Int, val version: Int)

/** The stored count, or null when nothing is stored. */
private fun InMemoryQueryStore<Counted>.count(): Int? = data.value?.value?.count

/**
 * Adds one completion to the stored count, as a write's row edit does. It keeps the fetch time and
 * the version.
 */
private fun InMemoryQueryStore<Counted>.addCompletion() {
  update { it?.copy(value = it.value.copy(count = it.value.count + 1)) }
}

/** A failed request, with the server [version] it read. */
private class ServerFailure(val version: Int) : Exception("The request failed at version $version")

private class WriteFailure : Exception("The write failed")

private class StoreFailure : Exception("The store call failed")

/** [rows] as a store whose next write throws a [StoreFailure] once [failNext] is set. */
private class FailingWriteStore(private val rows: InMemoryQueryStore<Counted>) :
  QueryStore<Counted> by rows {
  var failNext = false

  override suspend fun writeFetched(fetched: Fetched<Counted>, keepsStored: KeepsStored) {
    if (failNext) {
      failNext = false
      throw StoreFailure()
    }
    rows.writeFetched(fetched, keepsStored)
  }
}

/** When a held request reads the server. */
private enum class Read {
  /** As it's sent, so it misses what changes while it waits. */
  OnSend,
  /** As it's released, so it holds what changed while it waited. */
  OnRelease,
}

/**
 * A fake server that counts completions. Each completion raises [count] and [version]. A row edit
 * never changes a version, so a stored version tells which server state an answer came from. A
 * request answers at once, unless the test held it with [hold].
 */
private class CountServer {
  var count = 0
    private set

  var version = 0
    private set

  private val holds = ArrayDeque<HeldRequest>()

  fun complete() {
    count++
    version++
  }

  fun answer(): Counted = Counted(count, version)

  /** Holds the next request, or the next one for [key], until the test releases or fails it. */
  @IgnorableReturnValue
  fun hold(read: Read, key: Any? = null): HeldRequest =
    HeldRequest(read, key).also { holds.addLast(it) }

  suspend fun respond(key: Any? = null): Counted {
    val held = holds.firstOrNull { it.key == null || it.key == key } ?: return answer()
    holds.remove(held)
    return held.respond(this)
  }
}

/** A request that waits until the test releases or fails it. */
private class HeldRequest(private val read: Read, val key: Any?) {
  // Completes with true to fail, false to answer
  private val gate = CompletableDeferred<Boolean>()

  fun release() {
    gate.complete(false)
  }

  /** Fails the request with a [ServerFailure] that holds the version it read. */
  fun fail() {
    gate.complete(true)
  }

  suspend fun respond(server: CountServer): Counted {
    val sent = server.answer()
    val fails = gate.await()
    val answer =
      if (read == Read.OnSend) {
        sent
      } else {
        server.answer()
      }
    if (fails) {
      throw ServerFailure(answer.version)
    }
    return answer
  }
}

/** A store whose next write waits until [release], like a slow database transaction. */
private class HeldWriteStore(private val rows: InMemoryQueryStore<Counted>) :
  QueryStore<Counted> by rows {
  private var gate: CompletableDeferred<Unit>? = null

  fun holdNextWrite() {
    gate = CompletableDeferred()
  }

  fun release() {
    gate?.complete(Unit)
  }

  override suspend fun writeFetched(fetched: Fetched<Counted>, keepsStored: KeepsStored) {
    gate?.await()
    gate = null
    rows.writeFetched(fetched, keepsStored)
  }
}

/** Counts the fetches a query's listener hears. */
private class FetchCounter : QueryListener {
  var starts = 0
  val ends = mutableListOf<QueryListener.FetchOutcome>()

  override fun fetchStart(forced: Boolean) {
    starts++
  }

  override fun fetchEnd(outcome: QueryListener.FetchOutcome) {
    ends += outcome
  }
}

/** Awaits the handle that [start] returns, and returns what the await threw. */
private suspend fun failureOf(start: () -> Operation): Throwable? {
  val result = runCatching { start().await() }
  return result.exceptionOrNull()
}

private fun assertAllIllegalState(thrown: List<Throwable?>) {
  assertThat(thrown.size, "awaits").isGreaterThanOrEqualTo(2)
  thrown.forEachIndexed { index, failure ->
    assertThat(failure, "await $index").isNotNull().isInstanceOf<IllegalStateException>()
  }
}

/** Fails unless every handle has settled. */
private fun assertSettled(vararg handles: Operation) {
  handles.forEachIndexed { index, handle ->
    assertThat(handle.state.value, "handle $index").isInstanceOf<OperationState.Terminal>()
  }
}

/**
 * Fails unless this refresh settled on an answer or a failure from server [version] or later. An
 * answer is checked through what [rows] store once it settled.
 */
private fun Operation.assertNoOlderThan(version: Int, rows: InMemoryQueryStore<Counted>) {
  when (val state = state.value) {
    OperationState.Succeeded ->
      assertThat(rows.data.value?.value?.version ?: -1, "stored version")
        .isGreaterThanOrEqualTo(version)
    is OperationState.Failed ->
      assertThat((state.cause as? ServerFailure)?.version ?: -1, "failure version")
        .isGreaterThanOrEqualTo(version)
    else -> fail("Expected a settled refresh, but it is $state")
  }
}

/**
 * Keeps page 1's query in use. A page that nobody uses drops its query, and a status read after
 * that comes from a new one, which is always `Idle`.
 */
private fun TestScope.keepFirstPage(pages: KeyedDataQueries<Int, Counted>) {
  backgroundScope.launch { pages.status(1).collect {} }
  runCurrent()
}

/** Fails unless page 1 is Idle and another page can take the only fetch permit. */
private suspend fun TestScope.assertIdleWithFreePermit(pages: KeyedDataQueries<Int, Counted>) {
  assertThat(pages.status(1).first()).isEqualTo(Idle)
  val other = pages.refresh(2)
  runCurrent()
  other.assertSucceeded()
}
