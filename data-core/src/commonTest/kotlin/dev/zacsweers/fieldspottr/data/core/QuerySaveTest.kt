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
import dev.zacsweers.fieldspottr.data.core.impl.rollbackOnFailure
import dev.zacsweers.fieldspottr.data.core.testing.HeldStoreReadQueryStore
import dev.zacsweers.fieldspottr.data.core.testing.HeldStoreReadQueryStore.HeldRead
import dev.zacsweers.fieldspottr.data.core.testing.LaggingQueryStore
import dev.zacsweers.fieldspottr.data.core.testing.MillisQueryStore
import dev.zacsweers.fieldspottr.data.core.testing.RowListFailureOutboxStores
import dev.zacsweers.fieldspottr.data.core.testing.TestDataScope
import dev.zacsweers.fieldspottr.data.core.testing.TestDataScopeFactory
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.TestFetch
import dev.zacsweers.fieldspottr.data.core.testing.TestKeyedFetch
import dev.zacsweers.fieldspottr.data.core.testing.TestSend
import dev.zacsweers.fieldspottr.data.core.testing.awaitCancelled
import dev.zacsweers.fieldspottr.data.core.testing.awaitFailed
import dev.zacsweers.fieldspottr.data.core.testing.awaitSucceeded
import dev.zacsweers.fieldspottr.data.core.testing.clearFetched
import dev.zacsweers.fieldspottr.data.core.testing.insertNew
import dev.zacsweers.fieldspottr.data.core.testing.testClock
import dev.zacsweers.fieldspottr.data.core.testing.testDataScope
import dev.zacsweers.fieldspottr.data.core.testing.testDataScopeFactory
import dev.zacsweers.fieldspottr.data.core.testing.writeFetched
import kotlin.concurrent.Volatile
import kotlin.test.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout

/** [DataQuery.save] and [KeyedDataQueries.save]: a write whose answer replaces the value. */
class QuerySaveTest {
  // Returns 100 plus how many calls have started, so a fetch's value stands apart from an answer
  private val fetch: TestFetch<Int> = TestFetch { 100 + fetch.callCount }
  // The server's answer to a save
  private val write: TestFetch<Int> = TestFetch { 5 }
  private lateinit var data: TestDataScope

  private fun TestScope.query(store: QueryStore<Int>): DataQuery<Int> {
    data = testDataScope(clock = testClock(START))
    return data.query(store, Freshness.staleAfter(1.hours), fetch = fetch)
  }

  @Test
  fun `a save stores its answer with the time it began and never fetches`() = runTest {
    val store = QueryStore.inMemory(Fetched(1, START))
    val query = query(store)
    advanceTimeBy(1.minutes)
    write.hold()
    val save = query.save { write() }
    runCurrent()
    advanceTimeBy(1.seconds)

    write.release()
    save.awaitSucceeded()
    assertThat(store.data.value).isEqualTo(Fetched(5, START + 1.minutes))
    assertThat(fetch.callCount).isEqualTo(0)
    data.assertNoFailures()
  }

  @Test
  fun `state shows the old value saving then the answer`() = runTest {
    assertSaveSequence { it.state }
  }

  @Test
  fun `stateAutoFetch shows the old value saving then the answer`() = runTest {
    assertSaveSequence { it.stateAutoFetch }
  }

  @Test
  fun `a save never shows the old value as not saving over a store that lags`() = runTest {
    for (states in readers) {
      assertSaveShownInOrder(lagging(lag = 1.seconds), states)
    }
  }

  @Test
  fun `a save never shows its answer as saving over a store whose write returns late`() = runTest {
    for (states in readers) {
      assertSaveShownInOrder(lagging(writeReturnsAfter = 1.seconds), states)
    }
  }

  @Test
  fun `two saves in a row never show the first answer as not saving`() = runTest {
    val query = query(lagging(writeReturnsAfter = 1.seconds))
    advanceTimeBy(1.minutes)
    val seen = collectDispatched(query.state)
    val before = seen.size
    write.hold()
    val first = query.save { write() }
    // Returns without suspending, so the collector sees no change between the two writes
    val second = query.save { 6 }
    runCurrent()

    write.release()
    first.awaitSucceeded()
    second.awaitSucceeded()
    advanceTimeBy(5.seconds)
    assertSaveShown(seen.drop(before), answer = Fetched(6, START + 1.minutes + 1.seconds))
  }

  @Test
  fun `a save behind a fetch never shows the old value as idle`() = runTest {
    val store = HeldStoreReadQueryStore(QueryStore.inMemory(Fetched(1, START)))
    val query = query(store)
    advanceTimeBy(1.minutes)
    val seen = collectDispatched(query.stateAutoFetch)
    fetch.hold()
    val refresh = query.refresh()
    runCurrent()
    val before = seen.size
    // Holds the read back of its answer, so its write phase lasts
    val save = query.save {
      store.holdNextRead(HeldRead.BeforeSubscribe)
      5
    }
    runCurrent()
    advanceTimeBy(1.minutes)

    fetch.release()
    refresh.awaitSucceeded()
    runCurrent()
    store.release()
    save.awaitSucceeded()
    runCurrent()
    val shown = seen.drop(before)
    // The fetch's 101 shows before its Idle does
    assertThat(shown.none { it.value == 1 && it.status == Idle }).isTrue()
    assertSaveShown(shown, answer = Fetched(5, START + 2.minutes))
  }

  @Test
  fun `a late read of an older value during a save's write is not its answer`() = runTest {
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
    val save = query.save { write() }
    runCurrent()
    advanceTimeBy(1.minutes)

    // Holds the read that the fetch's write record starts, so it delivers 101 during the save
    store.holdNextRead(HeldRead.AfterFirstValue)
    fetch.release()
    runCurrent()
    advanceTimeBy(1.seconds)
    runCurrent()
    store.release()
    runCurrent()
    refresh.awaitSucceeded()
    save.awaitSucceeded()
    advanceTimeBy(30.seconds)
    assertSaveShown(seen.drop(before), answer = Fetched(5, START + 2.minutes + 1.seconds))
  }

  @Test
  fun `a refresh queued behind a save shows the saved value while it fetches`() = runTest {
    val scope = testDataScope(eager = true, clock = testClock(START))
    val query = scope.query(lagging(lag = 1.seconds), Freshness.NeverStale, fetch = fetch)
    val seen = collectDispatched(query.state)
    fetch.hold()
    write.hold()
    val save = query.save { write() }
    val refresh = query.refresh()

    // The refresh starts before the collector sees the save's write
    write.release()
    save.awaitSucceeded()
    runCurrent()
    val whileFetching = seen.last()
    fetch.release()
    refresh.awaitSucceeded()
    assertThat(whileFetching).isEqualTo(QueryState(Fetched(5, START), Fetching(forced = true)))
  }

  @Test
  fun `a collector that opens during a save whose answer ties the old time shows it saving`() =
    runTest {
      val old = Fetched(1, START)
      val cache = QueryStore.inMemory(old)
      val publish = CompletableDeferred<Unit>()
      // Pauses before the answer replaces the old value, which has the answer's own fetch time
      val query =
        query(
          QueryStore.of(
            data = cache.data,
            write = { fetched, keepsStored ->
              publish.await()
              cache.writeFetched(fetched, keepsStored)
            },
            clear = cache::clearFetched,
            invalidate = cache::invalidate,
          )
        )
      val save = query.save { 2 }
      runCurrent()

      val reopened = query.state.first()
      publish.complete(Unit)
      save.awaitSucceeded()
      assertThat(reopened).isEqualTo(QueryState(old, Idle, isSaving = true))
    }

  @Test
  fun `a collector that opens after a store checked a save tied to the old time shows it saving`() =
    runTest {
      val old = Fetched(1, START)
      val cache = QueryStore.inMemory(old)
      val publish = CompletableDeferred<Unit>()
      // Runs the keep rule and then pauses before the answer replaces the old value, like a
      // transaction that has not committed
      val query =
        query(
          QueryStore.of(
            data = cache.data,
            write = { fetched, keepsStored ->
              val stored = cache.data.value
              if (stored == null || !keepsStored(stored.fetchedAt, stored.invalidated)) {
                publish.await()
                cache.write(fetched)
              }
            },
            clear = cache::clearFetched,
            invalidate = cache::invalidate,
          )
        )
      val save = query.save { 2 }
      runCurrent()

      val reopened = query.state.first()
      publish.complete(Unit)
      save.awaitSucceeded()
      assertThat(reopened).isEqualTo(QueryState(old, Idle, isSaving = true))
    }

  @Test
  fun `a late read of the first of two saves in one millisecond shows the second as saving`() =
    runTest {
      val cache = QueryStore.inMemory(Fetched(1, START))
      val shows = CompletableDeferred<Unit>()
      val returns = CompletableDeferred<Unit>()
      // The second answer reaches a collector late, and its write returns later still
      val store =
        HeldStoreReadQueryStore(
          QueryStore.of(
            data =
              cache.data.onEach {
                if (it?.value == 6) {
                  shows.await()
                }
              },
            write = { fetched, keepsStored ->
              cache.writeFetched(fetched, keepsStored)
              if (fetched.value == 6) {
                returns.await()
              }
            },
            clear = cache::clearFetched,
            invalidate = cache::invalidate,
          )
        )
      val query = query(store)
      advanceTimeBy(1.minutes)
      val seen = collect(query.state)
      // Holds the read that the collector starts when the first save settles, after it read 5
      store.holdNextRead(HeldRead.AfterFirstValue)
      query.save { 5 }.awaitSucceeded()
      runCurrent()
      val before = seen.size
      // The clock has not moved, so both answers carry one fetch time
      val second = query.save { 6 }
      runCurrent()

      store.release()
      runCurrent()
      val first = Fetched(5, START + 1.minutes)
      assertThat(seen.last()).isEqualTo(QueryState(first, Idle, isSaving = true))
      shows.complete(Unit)
      returns.complete(Unit)
      second.awaitSucceeded()
      runCurrent()
      assertSaveShown(seen.drop(before), answer = Fetched(6, START + 1.minutes))
    }

  @Test
  fun `a collector that opens as a millisecond store finishes a save shows the answer saved`() =
    runTest {
      val clock = testClock(START)
      // Finer than a millisecond, like Clock.System on the JVM or iOS
      clock.shift(500.microseconds)
      data = testDataScope(clock = clock)
      val cache = QueryStore.inMemory(Fetched(1, START))
      val returns = CompletableDeferred<Unit>()
      // Keeps whole milliseconds, and its write returns after the answer shows
      val store =
        QueryStore.of(
          cache.data,
          write = { fetched, keepsStored ->
            val millis =
              fetched.fetchedAt?.let { Instant.fromEpochMilliseconds(it.toEpochMilliseconds()) }
            cache.writeFetched(fetched.copy(fetchedAt = millis), keepsStored)
            returns.await()
          },
          clear = cache::clearFetched,
          invalidate = cache::invalidate,
        )
      val query = data.query(store, Freshness.staleAfter(1.hours), fetch = fetch)
      advanceTimeBy(1.minutes)
      val save = query.save { 5 }
      runCurrent()

      val reopened = query.state.first()
      returns.complete(Unit)
      save.awaitSucceeded()
      assertThat(reopened).isEqualTo(QueryState(Fetched(5, START + 1.minutes), Idle))
    }

  @Test
  fun `a collector that opens during a fetch's write under a waiting change shows it idle`() =
    runTest {
      val send = TestSend<Add>()
      send.hold(Add("b"))
      val data =
        testDataScope(
          clock = testClock(START),
          senders = setOf(SaveTags.sender { add, id -> send(add, id) }),
        )
      val cache = QueryStore.inMemory(Fetched(listOf("a"), START))
      val returns = CompletableDeferred<Unit>()
      // The base write returns after the fetch's value shows
      val base =
        QueryStore.of(
          cache.data,
          write = { fetched, keepsStored ->
            cache.writeFetched(fetched, keepsStored)
            returns.await()
          },
          clear = cache::clearFetched,
          invalidate = cache::invalidate,
        )
      val store = data.optimisticStore<List<String>, Add>(SaveTags, base = base, apply = ::addOnce)
      val query = data.query(store, Freshness.staleAfter(1.hours)) { listOf("a", "z") }
      advanceTimeBy(1.minutes)
      store.mutate(Add("b"))
      runCurrent()

      val refresh = query.refresh()
      runCurrent()
      // The view shows the change on top, so its value is not the one the fetch wrote
      val reopened = query.state.first()
      returns.complete(Unit)
      refresh.awaitSucceeded()
      assertThat(reopened)
        .isEqualTo(
          QueryState(Fetched(listOf("a", "z", "b"), START + 1.minutes), Idle, isSaving = true)
        )
      send.release(Add("b"))
    }

  @Test
  fun `a collector that opens as a store that rounds the value finishes a save shows it saved`() =
    runTest {
      val data = testDataScope(clock = testClock(START))
      val cache = QueryStore.inMemory(Fetched(Note("a", START), START))
      val returns = CompletableDeferred<Unit>()
      // Keeps the note's edit time to the millisecond, like a SQLite column, and returns after the
      // answer shows
      val store =
        QueryStore.of(
          cache.data,
          write = { fetched, keepsStored ->
            val note = fetched.value
            val editedAt = Instant.fromEpochMilliseconds(note.editedAt.toEpochMilliseconds())
            cache.writeFetched(fetched.copy(value = note.copy(editedAt = editedAt)), keepsStored)
            returns.await()
          },
          clear = cache::clearFetched,
          invalidate = cache::invalidate,
        )
      val query = data.query(store, Freshness.staleAfter(1.hours)) { error("unused") }
      advanceTimeBy(1.minutes)
      val save = query.save { Note("b", START + 1.minutes + 500.microseconds) }
      runCurrent()

      val reopened = query.state.first()
      returns.complete(Unit)
      save.awaitSucceeded()
      assertThat(reopened)
        .isEqualTo(QueryState(Fetched(Note("b", START + 1.minutes), START + 1.minutes), Idle))
    }

  /** A value with a time inside it, which a store may keep only to the millisecond. */
  private data class Note(val text: String, val editedAt: Instant)

  @Test
  fun `a save whose child coroutine fails reports it as an action and marks the value stale`() =
    runTest {
      val offline = object : IllegalStateException("offline") {}
      val query = query(QueryStore.inMemory(Fetched(1, START)))
      fetch.respond = { throw offline }
      query.refresh().awaitFailed<IllegalStateException>()

      // A coroutine the block starts in its own context fails, which cancels the block
      query
        .save {
          launch(currentCoroutineContext()) { throw offline }
          awaitCancellation()
        }
        .awaitFailed<IllegalStateException>()
      assertThat(data.fetchFailures.take()).containsExactly(offline)
      assertThat(data.actionFailures.take()).containsExactly(offline)
      assertThat(query.data.first()?.invalidated).isEqualTo(true)
    }

  @Test
  fun `a save that cancels its own coroutine settles cancelled without a report`() = runTest {
    val query = query(QueryStore.inMemory(Fetched(1, START)))

    query
      .save {
        currentCoroutineContext().cancel()
        2
      }
      .awaitCancelled()
    data.actionFailures.assertNone()
    assertThat(query.data.first()).isEqualTo(Fetched(1, START))
    assertThat(query.state.first().isSaving).isFalse()
  }

  @Test
  fun `a save whose write times out fails and marks the value stale`() = runTest {
    val query = query(QueryStore.inMemory(Fetched(1, START)))

    query
      .save { withTimeout(1.seconds) { awaitCancellation() } }
      .awaitFailed<TimeoutCancellationException>()
    assertThat(data.actionFailures.take().single()).isInstanceOf<TimeoutCancellationException>()
    assertThat(query.data.first()?.invalidated).isEqualTo(true)
  }

  @Test
  fun `a save whose write times out keeps the timeout when a child's cleanup fails`() = runTest {
    val query = query(QueryStore.inMemory(Fetched(1, START)))

    val cause =
      query
        .save {
          launch(currentCoroutineContext(), start = CoroutineStart.UNDISPATCHED) {
            try {
              awaitCancellation()
            } finally {
              error("cleanup failed")
            }
          }
          withTimeout(1.seconds) { awaitCancellation() }
        }
        .awaitFailed<TimeoutCancellationException>()
    assertThat(data.actionFailures.take().single()).isSameInstanceAs(cause)
    // The child's failure crosses a coroutine boundary, so stack trace recovery may copy it
    assertThat(cause.suppressedExceptions.single().message).isEqualTo("cleanup failed")
  }

  @Test
  fun `a save that fails with a fetch's exception reports to the action handler`() = runTest {
    val offline = IllegalStateException("offline")
    val query = query(QueryStore.inMemory())
    fetch.respond = { throw offline }
    query.refresh().awaitFailed<IllegalStateException>()

    query.save { throw offline }.awaitFailed<IllegalStateException>()
    assertThat(data.fetchFailures.take()).containsExactly(offline)
    assertThat(data.actionFailures.take()).containsExactly(offline)
  }

  @Test
  fun `a collector that arrives during a save shows it and skips the fetch`() = runTest {
    val stale = Fetched(1, START - 2.hours)
    val query = query(QueryStore.inMemory(stale))
    write.hold()
    val save = query.save { write() }
    runCurrent()

    val seen = collect(query.stateAutoFetch)
    write.release()
    save.awaitSucceeded()
    runCurrent()
    assertThat(seen)
      .containsExactly(
        QueryState(stale, Fetching(forced = false), isSaving = true),
        QueryState(Fetched(5, START), Idle),
      )
    // Its check ran after the save and found the answer fresh
    assertThat(fetch.callCount).isEqualTo(0)
  }

  @Test
  fun `a save over a store that keeps milliseconds never shows its answer as saving`() = runTest {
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
    val save = query.save { write() }
    runCurrent()
    write.release()
    save.awaitSucceeded()
    runCurrent()
    assertThat(seen)
      .containsExactly(
        QueryState(Fetched(1, START), Idle),
        QueryState(Fetched(1, START), Idle, isSaving = true),
        QueryState(Fetched(5, START + 1.minutes), Idle),
      )
  }

  @Test
  fun `a save shows as saving while it waits behind a fetch`() = runTest {
    val stale = Fetched(1, START - 2.hours)
    val query = query(QueryStore.inMemory(stale))
    val seen = collect(query.state)
    fetch.hold()
    val background = query.fetchIfStale()
    runCurrent()

    val before = seen.size
    val save = query.save { write() }
    runCurrent()
    assertThat(write.callCount).isEqualTo(0)
    assertThat(seen.last()).isEqualTo(QueryState(stale, Fetching(forced = false), isSaving = true))
    fetch.release()
    background.awaitSucceeded()
    save.awaitSucceeded()
    runCurrent()
    assertSaveShown(seen.drop(before), answer = Fetched(5, START))
  }

  @Test
  fun `a forced request during a save fetches after it`() = runTest {
    val store = QueryStore.inMemory(Fetched(1, START))
    val query = query(store)
    advanceTimeBy(1.minutes)
    write.hold()
    val save = query.save { write() }
    runCurrent()

    val refresh = query.refresh()
    runCurrent()
    assertThat(fetch.callCount).isEqualTo(0)
    advanceTimeBy(1.seconds)
    write.release()
    save.awaitSucceeded()
    refresh.awaitSucceeded()
    assertThat(fetch.callCount).isEqualTo(1)
    assertThat(store.data.value).isEqualTo(Fetched(101, START + 1.minutes + 1.seconds))
  }

  @Test
  fun `a second forced request leaves running the fetch that a queued save reads`() = runTest {
    val store = QueryStore.inMemory<Int>()
    val query = query(store)
    fetch.hold()
    val read = query.refresh()
    runCurrent()
    var readBySave: Int? = null
    val save = query.save {
      val value = checkNotNull(query.data.first()).value
      readBySave = value
      value + 1
    }
    val refresh = query.refresh()
    fetch.release()

    read.awaitSucceeded()
    save.awaitSucceeded()
    refresh.awaitSucceeded()
    assertThat(fetch.cancelled).isEmpty()
    assertThat(readBySave).isEqualTo(101)
    assertThat(store.data.value?.value).isEqualTo(102)
  }

  @Test
  fun `an unforced request during a save reads its answer and skips the fetch`() = runTest {
    val store = QueryStore.inMemory(Fetched(1, START - 2.hours))
    val query = query(store)
    write.hold()
    val save = query.save { write() }
    runCurrent()

    val check = query.fetchIfStale()
    write.release()
    save.awaitSucceeded()
    check.awaitSucceeded()
    assertThat(fetch.callCount).isEqualTo(0)
    assertThat(store.data.value).isEqualTo(Fetched(5, START))
  }

  @Test
  fun `a failed save reports its failure and leaves the value marked stale`() = runTest {
    val store = QueryStore.inMemory(Fetched(1, START))
    val query = query(store)
    val rejected = IllegalStateException("rejected")
    write.respond = { throw rejected }

    assertThat(query.save { write() }.awaitFailed<IllegalStateException>())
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
  fun `a successful save clears a failed status and the hold-off`() = runTest {
    val query = query(QueryStore.inMemory())
    fetch.respond = { error("offline") }
    query.dataAutoFetch.first()
    runCurrent()
    assertThat(query.status.value).isInstanceOf<Failed>()
    data.fetchFailures.take()

    query.save { write() }.awaitSucceeded()
    assertThat(query.status.value).isEqualTo(Idle)
    // Without the hold-off, a collector of stale data fetches at once
    query.invalidate().awaitSucceeded()
    fetch.respond = { 7 }
    query.dataAutoFetch.first()
    runCurrent()
    assertThat(fetch.callCount).isEqualTo(2)
  }

  @Test
  fun `an invalidate call while a save runs stores its answer marked stale`() = runTest {
    val store = QueryStore.inMemory(Fetched(1, START))
    val query = query(store)
    write.hold()
    val save = query.save { write() }
    runCurrent()

    val invalidation = query.invalidate()
    write.release()
    save.awaitSucceeded()
    invalidation.awaitSucceeded()
    assertThat(store.data.value).isEqualTo(Fetched(5, START, invalidated = true))
  }

  @Test
  fun `an invalidate call before a queued save starts leaves its answer fresh`() = runTest {
    val store = QueryStore.inMemory(Fetched(1, START - 2.hours))
    val query = query(store)
    fetch.hold()
    val background = query.fetchIfStale()
    runCurrent()
    val save = query.save { write() }
    val invalidation = query.invalidate()

    fetch.release()
    background.awaitSucceeded()
    save.awaitSucceeded()
    invalidation.awaitSucceeded()
    // The write started after the call, so its answer is newer than the change
    assertThat(store.data.value).isEqualTo(Fetched(5, START))
  }

  @Test
  fun `a rejected save runs nothing and reports nothing`() = runTest {
    val query = query(QueryStore.inMemory(Fetched(1, START)))
    write.hold()
    val first = query.save(Admission.Reject(Unit)) { write() }
    val second = query.save(Admission.Reject(Unit)) { write() }
    second.awaitFailed<CommandRejectedException>()

    write.release()
    first.awaitSucceeded()
    assertThat(write.callCount).isEqualTo(1)
    assertThat(query.state.first().isSaving).isFalse()
    data.assertNoFailures()
  }

  @Test
  fun `the second of two queued saves reads the answer of the first`() = runTest {
    val store = QueryStore.inMemory(Fetched(1, START))
    val query = query(store)
    write.hold()
    query.save { write() }
    val second = query.save { checkNotNull(query.data.first()).value + 1 }

    write.release()
    second.awaitSucceeded()
    assertThat(store.data.value?.value).isEqualTo(6)
  }

  @Test
  fun `a save that awaits its own query's request fails at once`() = runTest {
    val query = query(QueryStore.inMemory(Fetched(1, START)))
    val save = query.save {
      query.refresh().await()
      write()
    }

    save.awaitFailed<IllegalStateException>()
    assertThat(write.callCount).isEqualTo(0)
  }

  @Test
  fun `a save that awaits a replaced request of its own query fails at once`() = runTest {
    val query = query(QueryStore.inMemory(Fetched(1, START)))
    val save = query.save {
      val first = query.invalidateAndRefresh()
      // Replaces the first fetch, and waits behind this save
      query.invalidateAndRefresh()
      first.await()
      write()
    }

    save.awaitFailed<IllegalStateException>()
    assertThat(write.callCount).isEqualTo(0)
  }

  @Test
  fun `a save stopped with its owner stores nothing and stops saving`() = runTest {
    val owner =
      CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
    val factory = testDataScopeFactory(clock = testClock(START))
    val store = QueryStore.inMemory(Fetched(1, START))
    val query = factory.create(owner).query(store, Freshness.staleAfter(1.hours), fetch = fetch)
    write.hold()
    val save = query.save { write() }
    runCurrent()

    owner.cancel()
    runCurrent()
    assertThat(save.state.value).isEqualTo(OperationState.Cancelled)
    assertThat(store.data.value).isEqualTo(Fetched(1, START))
    assertThat(query.state.first().isSaving).isFalse()
    factory.assertNoFailures()
  }

  @Test
  fun `a queued save never sends once its owner has stopped`() = runTest {
    val owner =
      CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
    // Eager, so the running save unwinds inside cancel() and frees the queued save's turn
    val factory = testDataScopeFactory(eager = true, clock = testClock(START))
    val store = QueryStore.inMemory(Fetched(1, START))
    val query = factory.create(owner).query(store, Freshness.staleAfter(1.hours), fetch = fetch)
    val running = query.save { awaitCancellation() }
    val queued = query.save { write() }

    owner.cancel()
    runCurrent()
    assertThat(write.callCount).isEqualTo(0)
    assertThat(running.state.value).isEqualTo(OperationState.Cancelled)
    assertThat(queued.state.value).isEqualTo(OperationState.Cancelled)
    assertThat(store.data.value).isEqualTo(Fetched(1, START))
    factory.assertNoFailures()
  }

  @Test
  fun `an estimate stored inside a save shows until the answer`() = runTest {
    val store = QueryStore.inMemory(Fetched(1, START))
    val query = query(store)
    advanceTimeBy(1.minutes)
    write.hold()
    val save = query.save { withEstimate(store, 4) { write() } }
    runCurrent()

    assertThat(query.state.first())
      .isEqualTo(QueryState(Fetched(4, START, invalidated = true), Idle, isSaving = true))
    write.release()
    save.awaitSucceeded()
    assertThat(store.data.value).isEqualTo(Fetched(5, START + 1.minutes))
  }

  @Test
  fun `a failed save restores the value its estimate replaced`() = runTest {
    val store = QueryStore.inMemory(Fetched(1, START))
    val query = query(store)
    write.respond = { error("rejected") }

    query.save { withEstimate(store, 4) { write() } }.awaitFailed<IllegalStateException>()
    // Restored, then marked stale like any failed save
    assertThat(store.data.value).isEqualTo(Fetched(1, START, invalidated = true))
  }

  @Test
  fun `a save over an optimistic store lands under a waiting change`() = runTest {
    val send = TestSend<Add>()
    send.hold(Add("b"))
    val data =
      testDataScope(
        clock = testClock(START),
        senders = setOf(SaveTags.sender { add, id -> send(add, id) }),
      )
    val truth = QueryStore.inMemory(Fetched(listOf("a"), START))
    val store = data.optimisticStore<List<String>, Add>(SaveTags, base = truth, apply = ::addOnce)
    val query = data.query(store, Freshness.staleAfter(1.hours)) { listOf("a") }
    advanceTimeBy(1.minutes)
    val change = store.mutate(Add("b"))
    runCurrent()

    query.save { listOf("a", "z") }.awaitSucceeded()
    assertThat(truth.data.value).isEqualTo(Fetched(listOf("a", "z"), START + 1.minutes))
    assertThat(query.data.first()?.value).isEqualTo(listOf("a", "z", "b"))
    send.release(Add("b"))
    change.awaitSucceeded()
    assertThat(query.data.first()?.value).isEqualTo(listOf("a", "z", "b"))
    data.assertNoFailures()
  }

  @Test
  fun `a reply that arrives after a save landed commits marked stale`() = runTest {
    var server = 0
    val reply = CompletableDeferred<Unit>()
    val (store, query, truth) =
      counter { delta ->
        server += delta
        val answer = server
        reply.await()
        answer
      }
    val change = store.mutate(1)
    runCurrent()
    // The server applied the change, and then the save, while the change's reply was slow
    query
      .save {
        server = 10
        10
      }
      .awaitSucceeded()

    reply.complete(Unit)
    change.awaitSucceeded()
    runCurrent()
    // The store cannot tell which one the server applied last, so the next check fetches
    assertThat(truth.data.value).isEqualTo(Fetched(1, START + 1.minutes, invalidated = true))
  }

  @Test
  fun `an acknowledgement that arrives after a save landed commits marked stale`() = runTest {
    var server = 0
    val ack = CompletableDeferred<Unit>()
    val (store, query, truth) =
      ackCounter { delta ->
        server += delta
        ack.await()
      }
    val change = store.mutate(1)
    runCurrent()
    // The server applied the change, and then the save, while the acknowledgement was slow
    query
      .save {
        server = 10
        10
      }
      .awaitSucceeded()

    ack.complete(Unit)
    change.awaitSucceeded()
    runCurrent()
    // The server holds 10, and the store cannot tell, so the next check fetches
    assertThat(truth.data.value).isEqualTo(Fetched(11, START + 1.minutes, invalidated = true))
  }

  @Test
  fun `a save that lands after an acknowledged change it overlapped lands marked stale`() =
    runTest {
      var server = 0
      val (store, query, truth) = ackCounter { delta -> server += delta }
      val answer = CompletableDeferred<Unit>()
      val save = query.save {
        answer.await()
        server = 10
        10
      }
      runCurrent()
      // The change sends and commits while the save waits for its answer
      store.mutate(1).awaitSucceeded()

      answer.complete(Unit)
      save.awaitSucceeded()
      // The server holds 10, and the store cannot tell, so the next check fetches
      assertThat(truth.data.value).isEqualTo(Fetched(11, START + 1.minutes, invalidated = true))
    }

  @Test
  fun `a save that lands after a reply it overlapped lands marked stale`() = runTest {
    var server = 0
    val (store, query, truth) =
      counter { delta ->
        server += delta
        server
      }
    val answer = CompletableDeferred<Unit>()
    val save = query.save {
      answer.await()
      server = 10
      10
    }
    runCurrent()
    // The change sends and commits while the save waits for its answer
    store.mutate(1).awaitSucceeded()

    answer.complete(Unit)
    save.awaitSucceeded()
    assertThat(truth.data.value?.invalidated).isEqualTo(true)
  }

  @Test
  fun `a save that lands after a reply sent later than its start lands marked stale`() = runTest {
    var server = 0
    val (store, query, truth) =
      counter { delta ->
        server += delta
        server
      }
    val answer = CompletableDeferred<Unit>()
    val save = query.save {
      answer.await()
      server = 10
      10
    }
    runCurrent()
    // Time passes between the save's start and the change's send, so the reply is the newer value
    advanceTimeBy(1.seconds)
    store.mutate(1).awaitSucceeded()

    answer.complete(Unit)
    save.awaitSucceeded()
    assertThat(truth.data.value)
      .isEqualTo(Fetched(1, START + 1.minutes + 1.seconds, invalidated = true))
  }

  @Test
  fun `a commit that runs again after a save landed writes its answer stale`() = runTest {
    var server = 0
    val base = FlakyStore(QueryStore.inMemory(Fetched(0, START)))
    val (store, query, truth) =
      counter(base) { delta ->
        server += delta
        server
      }
    val answer = CompletableDeferred<Unit>()
    val save = query.save {
      answer.await()
      server = 10
      10
    }
    runCurrent()
    advanceTimeBy(1.seconds)
    // The live commit's truth write fails, so the change's commit runs again later
    base.failWrites = 1
    store.mutate(1).awaitSucceeded()
    runCurrent()
    optimisticData.actionFailures.take()

    answer.complete(Unit)
    save.awaitSucceeded()
    advanceTimeBy(5.seconds)
    runCurrent()
    assertThat(truth.data.value)
      .isEqualTo(Fetched(1, START + 1.minutes + 1.seconds, invalidated = true))
  }

  @Test
  fun `a reply that arrives after a failed save keeps the value stale`() = runTest {
    var server = 0
    val reply = CompletableDeferred<Unit>()
    val (store, query, truth) =
      counter { delta ->
        server += delta
        val answer = server
        reply.await()
        answer
      }
    val change = store.mutate(1)
    runCurrent()
    // The server applied the save, and its answer timed out
    query
      .save {
        server = 10
        throw IllegalStateException("Timed out")
      }
      .awaitFailed<IllegalStateException>()
    optimisticData.actionFailures.take()

    reply.complete(Unit)
    change.awaitSucceeded()
    runCurrent()
    assertThat(truth.data.value).isEqualTo(Fetched(1, START + 1.minutes, invalidated = true))
  }

  @Test
  fun `a reply to a stored row that arrives after a save landed commits marked stale`() = runTest {
    var server = 0
    val reply = CompletableDeferred<Unit>()
    val factory = testDataScopeFactory(clock = testClock(START))
    // A change an earlier process stored. It sends before anything reads the row list.
    factory.outboxStore<Int>(SaveCounter.name).insertNew("", 1)
    val (_, query, truth) =
      counter(factory = factory) { delta ->
        server += delta
        val answer = server
        reply.await()
        answer
      }
    runCurrent()
    query
      .save {
        server = 10
        10
      }
      .awaitSucceeded()

    reply.complete(Unit)
    runCurrent()
    assertThat(server).isEqualTo(10)
    assertThat(truth.data.value).isEqualTo(Fetched(1, START + 1.minutes, invalidated = true))
  }

  @Test
  fun `a change that retries long after a save it overlapped commits marked stale`() = runTest {
    var server = listOf("a")
    var attempts = 0
    val firstAnswer = CompletableDeferred<Unit>()
    val data =
      testDataScope(
        clock = testClock(START),
        senders =
          setOf(
            SaveTags.sender { add, _ ->
              attempts++
              if (attempts == 1) {
                // The server applies the change, and its answer is lost
                server = addOnce(server, add)
                firstAnswer.await()
                throw IllegalStateException("Connection reset")
              }
              // The retry carries the same id, so the server applies nothing again
            }
          ),
      )
    val truth = QueryStore.inMemory(Fetched(listOf("a"), START))
    val store = data.optimisticStore(SaveTags, base = truth, apply = ::addOnce)
    val query = data.query(store, Freshness.staleAfter(1.hours)) { server }
    advanceTimeBy(1.minutes)
    val change = store.mutate(Add("b"))
    runCurrent()
    // The server applied the change, and then the save replaced the whole list
    query
      .save {
        server = listOf("a", "z")
        server
      }
      .awaitSucceeded()

    // The attempt fails, and the device stays offline for longer than any record lasts
    data.online.value = false
    firstAnswer.complete(Unit)
    runCurrent()
    advanceTimeBy(1.hours)
    data.online.value = true
    change.awaitSucceeded()
    runCurrent()
    assertThat(attempts).isEqualTo(2)
    assertThat(truth.data.value)
      .isEqualTo(Fetched(listOf("a", "z", "b"), START + 1.minutes, invalidated = true))
  }

  @Test
  fun `a restored change that a save overlapped commits its old reply marked stale`() = runTest {
    // The two records an earlier process left: a change whose reply was lost, and a save's answer
    // that landed marked stale since the change overlapped it
    val factory = testDataScopeFactory(clock = testClock(START))
    val rows = factory.outboxStore<Int>(SaveCounter.name)
    val id = rows.insertNew("", 1)
    val row = checkNotNull(rows.entry(id).first())
    assertThat(
        rows.update(
          row.copy(status = OutboxStatus.Failed("lost reply"), attempts = 1),
          expected = OutboxStatus.Queued,
        )
      )
      .isTrue()
    val base = FlakyStore(QueryStore.inMemory(Fetched(10, START, invalidated = true)))

    // The server knows the change's id, so it answers the retry with its first reply
    val (store, _, truth) = counter(base, factory) { 1 }
    store.retry(id).awaitSucceeded()
    runCurrent()
    assertThat(truth.data.value?.invalidated).isEqualTo(true)
  }

  @Test
  fun `a restored change commits its old reply marked stale over a save it overlapped there`() =
    runTest {
      // The save landed fresh, since the change had no answer when it did
      val truth = retryRestored(saved = Fetched(10, START))
      assertThat(truth).isEqualTo(Fetched(1, START + 1.minutes, invalidated = true))
    }

  @Test
  fun `a restored change commits its old reply marked stale after a fetch since the restart`() =
    runTest {
      val truth =
        retryRestored(saved = Fetched(10, START)) { store ->
          store.writeFetched(Fetched(11, START + 1.minutes)) { _, _ -> false }
        }
      assertThat(truth).isEqualTo(Fetched(1, START + 1.minutes, invalidated = true))
    }

  @Test
  fun `a reply an earlier process stored commits marked stale when the store attaches`() = runTest {
    val factory = testDataScopeFactory(clock = testClock(START))
    val rows = factory.outboxStore<Int>(SaveCounter.name)
    val id = rows.insertNew("", 1)
    val row = checkNotNull(rows.entry(id).first())
    assertThat(
        rows.update(
          row.copy(status = OutboxStatus.Sent, sentAt = START, reply = "1"),
          expected = OutboxStatus.Queued,
        )
      )
      .isTrue()

    val (_, _, truth) = counter(factory = factory) { error("unused") }
    runCurrent()
    assertThat(truth.data.value).isEqualTo(Fetched(1, START, invalidated = true))
  }

  @Test
  fun `a save whose answer and stale mark both fail leaves the query owing a fetch`() = runTest {
    val data = testDataScope(clock = testClock(START))
    val store =
      object : QueryStore<Int> by QueryStore.inMemory(Fetched(1, START)) {
        override suspend fun invalidate() = error("disk full")
      }
    var fetches = 0
    val query = data.query(store, Freshness.staleAfter(1.hours)) { ++fetches }
    query.save { error("response lost") }.awaitFailed<IllegalStateException>()

    // The first check fetches, since the server may hold the save, and the second reuses its value
    repeat(2) { query.fetchIfStale().awaitSucceeded() }
    assertThat(fetches).isEqualTo(1)
  }

  @Test
  fun `a failed change made here that a save overlapped commits its old reply marked stale`() =
    runTest {
      val stores = RowListFailureOutboxStores()
      var server = 0
      // The first answer for each change id, so a retry with the same id gets it again
      val replies = HashMap<EntryId, Int>()
      val data =
        DataScope.Factory(
            onFailure = TestFailures(),
            online = MutableStateFlow(true),
            stores = stores,
            clock = testClock(START),
          )
          .create(
            backgroundScope,
            setOf(
              SaveCounter.sender { delta, id ->
                replies[id]
                  ?: run {
                    // The server applies the change, the answer is lost, and the sender gives up
                    server += delta
                    replies[id] = server
                    throw PermanentFailure("Timed out")
                  }
              }
            ),
          )
      val truth = QueryStore.inMemory(Fetched(0, START))
      val store =
        data.optimisticStore(
          SaveCounter,
          base = truth,
          apply = { value: Int?, delta: Int -> (value ?: 0) + delta },
        )
      val query = data.query(store, Freshness.staleAfter(1.hours)) { server }
      advanceTimeBy(1.minutes)
      val change = store.mutate(1)
      change.awaitFailed<PermanentFailure>()
      runCurrent()
      // The list showed the Failed row, so the set forgot the change, and then nothing collects
      store.pending.first { list -> list.any { it.status is OutboxStatus.Failed } }
      runCurrent()

      // The save lands after the change reached the server, while the row list fails
      stores.failRowLists = true
      query
        .save {
          server = 10
          10
        }
        .awaitSucceeded()
      stores.failRowLists = false

      // The retry carries the same id, so the server answers with its first reply, which the save
      // overtook
      store.retry(change.id).awaitSucceeded()
      runCurrent()
      assertThat(truth.data.value).isEqualTo(Fetched(1, START + 1.minutes, invalidated = true))
    }

  @Test
  fun `a newer value another writer stores during a save's write ends stale`() = runTest {
    val row = MutableStateFlow<Fetched<Int>?>(Fetched(0, START))
    val writing = CompletableDeferred<Unit>()
    val finish = CompletableDeferred<Unit>()
    // A base store that another writer shares, whose write of the save's answer pauses after the
    // view read the truth
    val base =
      QueryStore.of(
        row,
        write = { fetched, keepsStored ->
          if (fetched.value == 10) {
            writing.complete(Unit)
            finish.await()
          }
          row.writeFetched(fetched, keepsStored)
        },
        clear = row::clearFetched,
        invalidate = { row.update { it?.copy(invalidated = true) } },
      )
    val (_, query) = counterOver(base) { it }
    val save = query.save { 10 }
    writing.await()

    advanceTimeBy(1.seconds)
    row.value = Fetched(11, START + 1.minutes + 1.seconds)
    finish.complete(Unit)
    save.awaitSucceeded()
    assertThat(row.value).isEqualTo(Fetched(11, START + 1.minutes + 1.seconds, invalidated = true))
  }

  @Test
  fun `a change sent after a save landed commits its answer fresh`() = runTest {
    var server = 0
    val (store, query, truth) =
      counter { delta ->
        server += delta
        server
      }
    query
      .save {
        server = 10
        10
      }
      .awaitSucceeded()

    store.mutate(1).awaitSucceeded()
    assertThat(truth.data.value).isEqualTo(Fetched(11, START + 1.minutes))
  }

  @Test
  fun `a waiting change shows as saving until its commit lands`() = runTest {
    val send = TestSend<Add>()
    send.hold(Add("b"))
    val (store, query) = optimistic(SaveTags, SaveTags.sender { add, id -> send(add, id) })
    val seen = collectTags(query.state)

    val change = store.mutate(Add("b"))
    runCurrent()
    send.release(Add("b"))
    change.awaitSucceeded()
    runCurrent()
    assertThat(seen)
      .containsExactly(
        QueryState(Fetched(listOf("a"), START), Idle),
        QueryState(Fetched(listOf("a", "b"), START), Idle, isSaving = true),
        QueryState(Fetched(listOf("a", "b"), START), Idle),
      )
  }

  @Test
  fun `a commit that replaces the truth shows the answer as confirmed at once`() = runTest {
    val send = TestSend<Add>()
    send.hold(Add("b"))
    val (store, query) =
      optimistic(
        ReplyingSaveTags,
        ReplyingSaveTags.sender { add, id ->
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
    assertThat(seen.map { it.value to it.isSaving })
      .containsExactly(
        listOf("a") to false,
        listOf("a", "b") to true,
        listOf("a", "B") to false,
      )
  }

  @Test
  fun `a change that fails for good stops showing as saving`() = runTest {
    val (store, query) =
      optimistic(SaveTags, SaveTags.sender { _, _ -> throw PermanentFailure("No") })
    val seen = collectTags(query.state)

    store.mutate(Add("b")).awaitFailed<PermanentFailure>()
    runCurrent()
    assertThat(seen.last()).isEqualTo(QueryState(Fetched(listOf("a"), START), Idle))
    assertThat(seen.map { it.isSaving }).containsExactly(false, true, false)
    optimisticData.actionFailures.take()
  }

  @Test
  fun `a discarded change stops showing as saving`() = runTest {
    val send = TestSend<Add>()
    val (store, query) =
      optimistic(SaveTags, SaveTags.sender { add, id -> send(add, id) }, online = false)
    val seen = collectTags(query.state)

    store.mutate(Add("b"))
    runCurrent()
    assertThat(seen.last().isSaving).isTrue()
    store.discard(store.pending.first().single().id).awaitSucceeded()
    runCurrent()
    assertThat(seen.last()).isEqualTo(QueryState(Fetched(listOf("a"), START), Idle))
    assertThat(send.sent).isEmpty()
  }

  @Test
  fun `a fetch that lands under a waiting change keeps showing it as saving`() = runTest {
    val send = TestSend<Add>()
    send.hold(Add("b"))
    val (store, query) = optimistic(SaveTags, SaveTags.sender { add, id -> send(add, id) })
    val seen = collectTags(query.state)
    val change = store.mutate(Add("b"))
    runCurrent()

    query.refresh().awaitSucceeded()
    runCurrent()
    assertThat(seen.last())
      .isEqualTo(QueryState(Fetched(listOf("a", "z", "b"), START), Idle, isSaving = true))
    send.release(Add("b"))
    change.awaitSucceeded()
    runCurrent()
    assertThat(seen.last()).isEqualTo(QueryState(Fetched(listOf("a", "z", "b"), START), Idle))
  }

  @Test
  fun `a key's save keeps its query built until it settles`() = runTest {
    val stores = QueryStore.inMemoryByKey<String, Int>()
    val values = keyed(stores)
    write.hold()
    val save = values.save("a") { write() }
    runCurrent()
    assertThat(values.keysHeld).isEqualTo(1)

    write.release()
    save.awaitSucceeded()
    runCurrent()
    assertThat(values.keysHeld).isEqualTo(0)
    assertThat(stores("a").data.value).isEqualTo(Fetched(5, START))
  }

  @Test
  fun `a rejected save on a key leaves its query free`() = runTest {
    val values = keyed(QueryStore.inMemoryByKey())
    write.hold()
    val first = values.save("a", Admission.Reject(Unit)) { write() }
    values.save("a", Admission.Reject(Unit)) { write() }.awaitFailed<CommandRejectedException>()

    write.release()
    first.awaitSucceeded()
    runCurrent()
    assertThat(values.keysHeld).isEqualTo(0)
  }

  @Test
  fun `a reject key on one key leaves another key's save alone`() = runTest {
    val values = keyed(QueryStore.inMemoryByKey())
    write.hold()
    val a = values.save("a", Admission.Reject(Unit)) { write() }
    val b = values.save("b", Admission.Reject(Unit)) { write() }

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
    key: OutboxKey<Add, List<String>>,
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

  /**
   * A counter query over an optimistic store whose sender answers each change with the server's
   * count from [send], and the base store that holds its truth, 0 to start. The clock stands one
   * minute after [START].
   */
  private fun TestScope.counter(
    base: FlakyStore<Int> = FlakyStore(QueryStore.inMemory(Fetched(0, START))),
    factory: TestDataScopeFactory = testDataScopeFactory(clock = testClock(START)),
    send: suspend (delta: Int) -> Int,
  ): Triple<OptimisticQueryStore<Int, Int>, DataQuery<Int>, InMemoryQueryStore<Int>> {
    val sender = SaveCounter.sender { delta, _ -> send(delta) }
    val (store, query) = counterOver(base, SaveCounter, sender, factory)
    return Triple(store, query, base.delegate)
  }

  /** [counter] with a sender that answers with no value once [send] returns. */
  private fun TestScope.ackCounter(
    send: suspend (delta: Int) -> Unit
  ): Triple<OptimisticQueryStore<Int, Int>, DataQuery<Int>, InMemoryQueryStore<Int>> {
    val base = QueryStore.inMemory(Fetched(0, START))
    val sender = SaveAckCounter.sender { delta, _ -> send(delta) }
    val (store, query) = counterOver(base, SaveAckCounter, sender)
    return Triple(store, query, base)
  }

  /** [counter] over any [base] store. */
  private fun TestScope.counterOver(
    base: QueryStore<Int>,
    send: suspend (delta: Int) -> Int,
  ): Pair<OptimisticQueryStore<Int, Int>, DataQuery<Int>> =
    counterOver(base, SaveCounter, SaveCounter.sender { delta, _ -> send(delta) })

  /** [counter] over any [base] store, on the outbox of [key], which [sender] sends. */
  private fun TestScope.counterOver(
    base: QueryStore<Int>,
    key: OutboxKey<Int, Int>,
    sender: OutboxSender<Int>,
    factory: TestDataScopeFactory = testDataScopeFactory(clock = testClock(START)),
  ): Pair<OptimisticQueryStore<Int, Int>, DataQuery<Int>> {
    optimisticData = factory.create(backgroundScope, setOf(sender))
    val store =
      optimisticData.optimisticStore(
        key,
        base = base,
        apply = { value: Int?, delta: Int -> (value ?: 0) + delta },
      )
    val query = optimisticData.query(store, Freshness.staleAfter(1.hours)) { error("unused") }
    advanceTimeBy(1.minutes)
    return store to query
  }

  /**
   * Retries a change an earlier process left Failed after its reply was lost, over the truth that a
   * save there stored as [saved]. The server knows the change's id, so it answers the retry with
   * its first reply, 1. [beforeRetry] runs once the store is built. Returns the truth after the
   * commit.
   */
  private suspend fun TestScope.retryRestored(
    saved: Fetched<Int>,
    beforeRetry: suspend (OptimisticQueryStore<Int, Int>) -> Unit = {},
  ): Fetched<Int>? {
    val factory = testDataScopeFactory(clock = testClock(START))
    val rows = factory.outboxStore<Int>(SaveCounter.name)
    val id = rows.insertNew("", 1)
    val row = checkNotNull(rows.entry(id).first())
    assertThat(
        rows.update(
          row.copy(status = OutboxStatus.Failed("lost reply"), attempts = 1),
          expected = OutboxStatus.Queued,
        )
      )
      .isTrue()
    val (store, _, truth) = counter(FlakyStore(QueryStore.inMemory(saved)), factory) { 1 }
    beforeRetry(store)
    store.retry(id).awaitSucceeded()
    runCurrent()
    return truth.data.value
  }

  /** A store whose next [failWrites] writes throw before they reach [delegate]. */
  private class FlakyStore<T>(val delegate: InMemoryQueryStore<T>) : QueryStore<T> {
    @Volatile var failWrites = 0

    override val data: Flow<Fetched<T>?> = delegate.data

    override suspend fun writeFetched(fetched: Fetched<T>, keepsStored: KeepsStored) {
      if (failWrites > 0) {
        failWrites--
        error("The disk is full")
      }
      delegate.writeFetched(fetched, keepsStored)
    }

    override suspend fun clearFetched(keepsStored: KeepsStored) = delegate.clearFetched(keepsStored)

    override suspend fun invalidate() = delegate.invalidate()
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

  /** The two flows that show [QueryState.isSaving]. */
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

  /** Runs one held save of 1 to 5 under a collector of [states] and checks every value shown. */
  private suspend fun TestScope.assertSaveSequence(
    states: (DataQuery<Int>) -> Flow<QueryState<Int>>
  ) {
    val query = query(QueryStore.inMemory(Fetched(1, START)))
    advanceTimeBy(1.minutes)
    val seen = collect(states(query))
    write.hold()
    val save = query.save { write() }
    runCurrent()
    write.release()
    save.awaitSucceeded()
    runCurrent()
    assertThat(seen)
      .containsExactly(
        QueryState(Fetched(1, START), Idle),
        QueryState(Fetched(1, START), Idle, isSaving = true),
        QueryState(Fetched(5, START + 1.minutes), Idle),
      )
  }

  /** Runs one held save over [store] under a collector of [states] and checks the promise. */
  private suspend fun TestScope.assertSaveShownInOrder(
    store: QueryStore<Int>,
    states: (DataQuery<Int>) -> Flow<QueryState<Int>>,
  ) {
    val query = query(store)
    advanceTimeBy(1.minutes)
    val seen = collect(states(query))
    val before = seen.size
    write.hold()
    val save = query.save { write() }
    runCurrent()
    write.release()
    save.awaitSucceeded()
    advanceTimeBy(5.seconds)
    assertSaveShown(seen.drop(before), answer = Fetched(5, START + 1.minutes))
  }

  /**
   * Checks what a collector showed from a save's call on: every value before [answer] as saving,
   * and [answer] as not saving, last.
   */
  private fun assertSaveShown(shown: List<QueryState<Int>>, answer: Fetched<Int>) {
    assertThat(shown).isNotEmpty()
    for (state in shown) {
      assertThat(state.isSaving).isEqualTo(state.fetched != answer)
    }
    assertThat(shown.last()).isEqualTo(QueryState(answer, Idle))
  }

  /**
   * Stores [estimate] marked stale for the duration of [write], and puts back what [store] held
   * when [write] fails, as a save shows a change before the server answers.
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

private val SaveTags = OutboxKey<Add>("saveTags")

private val ReplyingSaveTags = OutboxKey.replying<Add, List<String>>("replyingSaveTags")

private val SaveCounter = OutboxKey.replying<Int, Int>("saveCounter")

private val SaveAckCounter = OutboxKey<Int>("saveAckCounter")
