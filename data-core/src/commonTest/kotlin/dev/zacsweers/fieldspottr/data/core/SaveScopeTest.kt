// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import dev.zacsweers.fieldspottr.data.core.testing.TestDataScope
import dev.zacsweers.fieldspottr.data.core.testing.TestFetch
import dev.zacsweers.fieldspottr.data.core.testing.TestSend
import dev.zacsweers.fieldspottr.data.core.testing.assertCancelled
import dev.zacsweers.fieldspottr.data.core.testing.assertRunning
import dev.zacsweers.fieldspottr.data.core.testing.assertSucceeded
import dev.zacsweers.fieldspottr.data.core.testing.awaitCancelled
import dev.zacsweers.fieldspottr.data.core.testing.awaitFailed
import dev.zacsweers.fieldspottr.data.core.testing.awaitSucceeded
import dev.zacsweers.fieldspottr.data.core.testing.testClock
import dev.zacsweers.fieldspottr.data.core.testing.testDataScope
import kotlin.test.Test
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** What the write of a save reads with [SaveScope.current] and ends with [SaveScope.skip]. */
class SaveScopeTest {
  private lateinit var data: TestDataScope

  private fun TestScope.setUp() {
    data = testDataScope(clock = testClock(START))
  }

  // Reading the stored value

  @Test
  fun `a queued save reads the refresh ahead of it and skips when that removed the value`() =
    runTest {
      setUp()
      val fetch = TestFetch<String?> { null }
      val store = QueryStore.inMemory<String?>(Fetched("a", START))
      val query = data.query(store, HOUR, fetch = fetch)
      advanceTimeBy(1.minutes)
      fetch.hold()
      val refresh = query.refresh()
      runCurrent()
      var seen: Fetched<String?>? = null
      val save = query.save {
        seen = current()
        val stored = seen?.value ?: skip()
        stored + "b"
      }
      runCurrent()
      fetch.release()

      refresh.awaitSucceeded()
      save.awaitCancelled()
      assertThat(seen).isEqualTo(Fetched(null, START + 1.minutes))
      assertThat(store.data.value).isEqualTo(seen)
      data.assertNoFailures()
    }

  @Test
  fun `a second save reads the answer of the first`() = runTest {
    setUp()
    val store = QueryStore.inMemory(Fetched("a", START))
    val query = data.query(store, HOUR) { "fetched" }
    val first = query.save { current()?.value + "b" }
    val second = query.save { current()?.value + "c" }

    first.awaitSucceeded()
    second.awaitSucceeded()
    assertThat(store.data.value?.value).isEqualTo("abc")
  }

  @Test
  fun `each read sees what the write itself stored before it`() = runTest {
    setUp()
    val store = QueryStore.inMemory(Fetched(1, START))
    val query = data.query(store, HOUR) { 100 }
    val seen = mutableListOf<Int?>()
    val save = query.save {
      seen += current()?.value
      store.update { it?.copy(value = 2) }
      seen += current()?.value
      3
    }
    save.awaitSucceeded()

    assertThat(seen).containsExactly(1, 2)
  }

  @Test
  fun `only a save that asks for the value reads the store`() = runTest {
    setUp()
    val real = QueryStore.inMemory(Fetched(1, START))
    var reads = 0
    val store =
      object : QueryStore<Int> by real {
        override val data: Flow<Fetched<Int>?>
          get() {
            reads++
            return real.data.onStart { reads++ }
          }
      }
    val query = data.query(store, HOUR) { 100 }
    reads = 0

    query.save { 2 }.awaitSucceeded()
    assertThat(reads).isEqualTo(0)
    // Shows that the store counts a read
    query.save { (current()?.value ?: 0) + 1 }.awaitSucceeded()
    assertThat(reads).isEqualTo(1)
    assertThat(real.data.value?.value).isEqualTo(3)
  }

  @Test
  fun `a key nobody uses reads as invalidated after invalidateAll`() = runTest {
    setUp()
    val stores = QueryStore.inMemoryByKey<String, Int>()
    stores("a").update { Fetched(1, START) }
    val keyed = data.keyed(stores, Freshness.NeverStale) { 100 }
    advanceTimeBy(1.minutes)
    keyed.invalidateAll().awaitSucceeded()
    var seen: Fetched<Int>? = null
    val save =
      keyed.save("a") {
        seen = current()
        skip()
      }
    save.awaitCancelled()

    assertThat(seen).isEqualTo(Fetched(1, START, invalidated = true))
    // The skip stores nothing, the mark included
    assertThat(stores("a").data.value).isEqualTo(Fetched(1, START))
  }

  @Test
  fun `a value reads as invalidated after a stale mark that the store failed to write`() = runTest {
    setUp()
    val real = QueryStore.inMemory(Fetched(1, START))
    val store =
      object : QueryStore<Int> by real {
        override suspend fun invalidate() = throw MarkFailure()
      }
    val query = data.query(store, Freshness.NeverStale) { 100 }
    query.invalidate().awaitFailed<MarkFailure>()
    var seen: Fetched<Int>? = null
    val save = query.save {
      seen = current()
      skip()
    }
    save.awaitCancelled()

    assertThat(seen).isEqualTo(Fetched(1, START, invalidated = true))
    assertThat(real.data.value).isEqualTo(Fetched(1, START))
  }

  /** The mark of an invalidation waits for its turn on the query, which comes after the save's. */
  @Test
  fun `a value reads as invalidated while the mark of an invalidation waits behind the save`() =
    runTest {
      setUp()
      val store = QueryStore.inMemory(Fetched(1, START))
      val query = data.query(store, HOUR) { 100 }
      val seen = mutableListOf<Fetched<Int>?>()
      val before = query.save {
        seen += current()
        skip()
      }
      query.save { 2 }
      // The answer came from a request sent after the invalidation, so it is not marked
      val after = query.save {
        seen += current()
        skip()
      }
      query.invalidate()
      before.awaitCancelled()
      after.awaitCancelled()

      assertThat(seen).containsExactly(Fetched(1, START, invalidated = true), Fetched(2, START))
    }

  @Test
  fun `a value that another writer stored after a mark reads as it is`() = runTest {
    setUp()
    val store = QueryStore.inMemory(Fetched(1, START))
    val query = data.query(store, HOUR) { 100 }
    query.invalidate().awaitSucceeded()
    store.update { Fetched(2, START) }
    var seen: Fetched<Int>? = null
    val save = query.save {
      seen = current()
      skip()
    }
    save.awaitCancelled()

    assertThat(seen).isEqualTo(Fetched(2, START))
  }

  /** The server may hold the failed write, so an edit that depends on the value must not skip. */
  @Test
  fun `a value reads as invalidated after a write of its group failed ahead of the save`() =
    runTest {
      setUp()
      val group = data.newQueryGroup()
      val query = data.query(QueryStore.inMemory(Fetched(1, START)), HOUR, group = group) { 100 }
      val answer = CompletableDeferred<Unit>()
      val write = data.write(group) { answer.await() }
      var seen: Fetched<Int>? = null
      val save = query.save {
        seen = current()
        skip()
      }
      runCurrent()
      answer.completeExceptionally(WriteFailure())
      write.awaitFailed<WriteFailure>()
      save.awaitCancelled()

      assertThat(seen).isEqualTo(Fetched(1, START, invalidated = true))
      data.actionFailures.assertSingle<WriteFailure>()
    }

  @Test
  fun `a value that was never fetched reads as invalidated`() = runTest {
    setUp()
    val store = QueryStore.inMemory(Fetched(1, fetchedAt = null))
    val query = data.query(store, HOUR) { 100 }
    var seen: Fetched<Int>? = null
    val save = query.save {
      seen = current()
      skip()
    }
    save.awaitCancelled()

    assertThat(seen).isEqualTo(Fetched(1, fetchedAt = null, invalidated = true))
    assertThat(store.data.value).isEqualTo(Fetched(1, fetchedAt = null))
  }

  @Test
  fun `a failed read fails the save once and marks the value stale`() = runTest {
    setUp()
    val real = QueryStore.inMemory(Fetched(1, START))
    val store =
      object : QueryStore<Int> by real {
        override val data: Flow<Fetched<Int>?> = flow { throw ReadFailure() }
      }
    val query = data.query(store, HOUR) { 100 }
    query.save { current()?.value ?: 2 }.awaitFailed<ReadFailure>()

    assertThat(real.data.value).isEqualTo(Fetched(1, START, invalidated = true))
    data.actionFailures.assertSingle<ReadFailure>()
    data.fetchFailures.assertNone()
  }

  @Test
  fun `a save over an optimistic store reads a waiting change and a skip leaves it waiting`() =
    runTest {
      val send = TestSend<Int>()
      send.hold(2)
      data =
        testDataScope(
          clock = testClock(START),
          senders = setOf(Level.sender { level, id -> send(level, id) }),
        )
      val base = QueryStore.inMemory(Fetched(1, START))
      // The change assigns the level, so applying it twice changes nothing
      val store = data.optimisticStore(Level, base, apply = { _, level -> level })
      val query = data.query(store, HOUR) { 1 }
      val change = query.mutate(2)
      runCurrent()
      var seen: Int? = null
      val save = query.save {
        seen = current()?.value
        skip()
      }
      save.awaitCancelled()

      assertThat(seen).isEqualTo(2)
      assertThat(base.data.value).isEqualTo(Fetched(1, START))
      assertThat(query.pending.first().map { it.id }).containsExactly(change.id)
      send.release(2)
      change.awaitSucceeded()
      assertThat(base.data.value?.value).isEqualTo(2)
      data.assertNoFailures()
    }

  // Skipping

  @Test
  fun `a skip from anywhere in the write leaves no trace`() = runTest {
    val ways =
      mapOf<String, suspend SaveScope<Int>.() -> Int>(
        "plain call" to { skip() },
        "withContext" to { withContext(CoroutineName("io")) { skip() } },
        "withTimeout" to { withTimeout(1.minutes) { skip() } },
        "async" to { coroutineScope { async { skip() }.await() } },
        "launch" to
          {
            coroutineScope { launch { skip() } }
            2
          },
        "launch in the write's own scope" to
          {
            CoroutineScope(currentCoroutineContext()).launch { skip() }
            awaitCancellation()
          },
        "runCatching" to { runCatching { skip() }.getOrDefault(2) },
        "NonCancellable" to { withContext(NonCancellable) { skip() } },
        "mapped exception" to
          {
            try {
              skip()
            } catch (t: Throwable) {
              throw IllegalStateException("mapped", t)
            }
          },
      )
    for ((name, way) in ways) {
      for (marked in listOf(false, true)) {
        setUp()
        val offline = IllegalStateException("offline")
        val before = Fetched(1, START, invalidated = marked)
        val store = QueryStore.inMemory(before)
        val query = data.query(store, HOUR) { throw offline }
        query.refresh().awaitFailed<IllegalStateException>()
        data.fetchFailures.take()
        advanceTimeBy(1.minutes)
        var followedUp = false

        query
          .save(Admission.RejectIfBusy, afterSave = { followedUp = true }, write = way)
          .awaitCancelled()
        // Without an afterSave the save runs in its command's own scope
        query.save(Admission.RejectIfBusy, write = way).awaitCancelled()

        assertThat(store.data.value, name).isEqualTo(before)
        assertThat(query.status.value, name).isEqualTo(FetchStatus.Failed(offline))
        assertThat(query.state.first().isSaving, name).isFalse()
        assertThat(followedUp, name).isFalse()
        data.assertNoFailures()
        // The reject key is free
        query.save(Admission.RejectIfBusy) { 3 }.awaitSucceeded()
      }
    }
  }

  @Test
  fun `a skip keeps the retry delay of a failed automatic fetch`() = runTest {
    setUp()
    val fetch = TestFetch<Int> { error("offline") }
    val query = data.query(QueryStore.inMemory(), HOUR, fetch = fetch)
    query.dataAutoFetch.first()
    runCurrent()
    assertThat(fetch.callCount).isEqualTo(1)

    // The delay lasts a second from the failure, whenever the skip comes
    advanceTimeBy(500.milliseconds)
    query.save { skip() }.awaitCancelled()
    query.dataAutoFetch.first()
    runCurrent()
    assertThat(fetch.callCount).isEqualTo(1)
    advanceTimeBy(500.milliseconds)
    query.dataAutoFetch.first()
    runCurrent()
    assertThat(fetch.callCount).isEqualTo(2)
  }

  @Test
  fun `a skip between two saves keeps their follow-ups in order`() = runTest {
    setUp()
    val query = data.query(QueryStore.inMemory(Fetched(1, START)), HOUR) { 100 }
    val order = mutableListOf<String>()
    val first =
      query.save(
        afterSave = {
          delay(5.seconds)
          order += "first"
        }
      ) {
        2
      }
    val second = query.save(afterSave = { order += "second" }) { skip() }
    val third = query.save(afterSave = { order += "third" }) { 3 }
    runCurrent()
    second.assertCancelled()
    first.assertRunning()
    third.assertRunning()

    first.awaitSucceeded()
    third.awaitSucceeded()
    assertThat(order).containsExactly("first", "third")
  }

  @Test
  fun `a skip in a group marks nothing stale and lets queued work run`() = runTest {
    setUp()
    val group = data.newQueryGroup()
    val fetch = TestFetch { 100 }
    val store = QueryStore.inMemory(Fetched(1, START))
    val otherStore = QueryStore.inMemory(Fetched(10, START))
    val query = data.query(store, HOUR, group = group, fetch = fetch)
    val other = data.query(otherStore, HOUR, group = group) { 11 }
    fetch.hold()
    val save = query.save { skip() }
    val refresh = query.refresh()
    val write = data.write(group) {}
    val otherCheck = other.fetchIfStale()
    runCurrent()

    save.assertCancelled()
    refresh.assertRunning()
    write.assertSucceeded()
    otherCheck.assertSucceeded()
    assertThat(store.data.value).isEqualTo(Fetched(1, START))
    assertThat(otherStore.data.value).isEqualTo(Fetched(10, START))
    fetch.release()
    refresh.awaitSucceeded()
    data.assertNoFailures()
  }

  @Test
  fun `a skip on one key leaves another key's save running`() = runTest {
    setUp()
    val stores = QueryStore.inMemoryByKey<String, Int>()
    val keyed = data.keyed(stores, HOUR) { 100 }
    val answer = CompletableDeferred<Int>()
    val other = keyed.save("b") { answer.await() }
    keyed.save("a") { skip() }.awaitCancelled()
    other.assertRunning()

    answer.complete(2)
    other.awaitSucceeded()
    assertThat(stores("b").data.value?.value).isEqualTo(2)
  }

  private class MarkFailure : Exception("mark")

  private class ReadFailure : Exception("read")

  private class WriteFailure : Exception("write")

  private companion object {
    val START: Instant = Instant.parse("2026-06-10T12:00:00Z")
    val HOUR = Freshness.staleAfter(1.hours)
    val Level = OutboxKey<Int>("saveScopeLevel")
  }
}
