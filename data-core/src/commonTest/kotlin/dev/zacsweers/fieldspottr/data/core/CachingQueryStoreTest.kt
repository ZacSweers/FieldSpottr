// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import androidx.datastore.core.DataStore
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.hasMessage
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import dev.zacsweers.fieldspottr.data.core.testing.QueryStoreContract
import dev.zacsweers.fieldspottr.data.core.testing.TestFetch
import dev.zacsweers.fieldspottr.data.core.testing.awaitSucceeded
import dev.zacsweers.fieldspottr.data.core.testing.invalidateFetched
import dev.zacsweers.fieldspottr.data.core.testing.testClock
import dev.zacsweers.fieldspottr.data.core.testing.testDataScope
import dev.zacsweers.fieldspottr.data.core.testing.testDataScopeFactory
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.serializer
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem

/** The store contract over a caching store in front of a DataStore file. */
class CachingQueryStoreContractTest : QueryStoreContract() {
  private val fileSystem = FakeFileSystem()
  private val path = "/store/a.json".toPath()
  // The DataStore open now and its scope. DataStore allows one active instance per file, so a
  // reopen cancels it first.
  private var open: Job? = null
  private var dataStore: DataStore<Fetched<String>?>? = null

  override fun TestScope.newStore(): QueryStore<String> {
    fileSystem.createDirectories(path.parent!!)
    return openStore()
  }

  override suspend fun TestScope.reopen(store: QueryStore<String>): QueryStore<String> {
    // Saves run after the write returns, so wait for the file to hold the record before closing
    val expected = store.data.first()
    checkNotNull(dataStore).data.first { it == expected }
    open?.cancelAndJoin()
    return openStore()
  }

  private fun TestScope.openStore(): QueryStore<String> {
    val job = Job(backgroundScope.coroutineContext[Job])
    open = job
    val file =
      fetchedDataStore(
        scope = backgroundScope + job,
        path = { path },
        serializer = String.serializer(),
        fileSystem = fileSystem,
      )
    dataStore = file
    return file.asQueryStore().cachedIn(testDataScope())
  }
}

class CachingQueryStoreTest {

  @Test
  fun `snapshot distinguishes initial load empty records and stored null`() = runTest {
    val data = DataScope(backgroundScope) { throw it }
    val store = QueryStore.inMemory<String?>().cachedIn(data)
    assertEquals(CacheSnapshot.Loading, store.snapshot)
    assertThat(store.snapshot.fetched).isNull()
    assertThat(store.snapshot.value).isNull()
    store.flush()
    assertEquals(CacheSnapshot.Empty, store.snapshot)
    assertThat(store.snapshot.fetched).isNull()
    assertThat(store.snapshot.value).isNull()
    val record = Fetched<String?>(null, FETCHED)
    store.write(record)
    assertEquals(CacheSnapshot.Loaded(record), store.snapshot)
    assertEquals(record, store.snapshot.fetched)
    assertThat(store.snapshot.value).isNull()
    val valueRecord = Fetched<String?>("hello", FETCHED)
    store.write(valueRecord)
    assertEquals(valueRecord, store.snapshot.fetched)
    assertEquals("hello", store.snapshot.value)
    store.clear()
    store.flush()
    assertEquals(CacheSnapshot.Empty, store.snapshot)
  }

  @Test
  fun `flush follows a coalesced edit and cancelling one waiter does not cancel the save`() =
    runTest {
      val release = CompletableDeferred<Unit>()
      val backing = CountingStore()
      backing.before += { release.await() }
      val store = backing.cachedIn(testDataScope())
      store.write("first", FETCHED)
      runCurrent()
      store.write("second", FETCHED)
      val waiter = async { store.flush() }
      val cancelled = async { store.flush() }
      runCurrent()
      store.write("third", FETCHED)
      cancelled.cancelAndJoin()
      assertThat(waiter.isCompleted).isFalse()
      release.complete(Unit)
      waiter.await()
      assertEquals(listOf("first", "third"), backing.writes.map { it.value })
      assertEquals("third", backing.state.value?.value)
    }

  @Test
  fun `flush rethrows a failed save and the next edit can still persist`() = runTest {
    val failures = mutableListOf<Throwable>()
    val data = DataScope(backgroundScope) { failures += it }
    val failure = IllegalStateException("Disk full")
    val backing = CountingStore()
    backing.before += { throw failure }
    val store = backing.cachedIn(data)
    store.write("first", FETCHED)
    assertSame(failure, assertFailsWith<IllegalStateException> { store.flush() })
    assertSame(failure, failures.single())
    store.write("second", FETCHED)
    store.flush()
    assertEquals("second", backing.state.value?.value)
  }

  @Test
  fun `stopping the owner cancels flush during a save and while queued`() = runTest {
    val owner = Job(backgroundScope.coroutineContext[Job])
    val backing = CountingStore()
    backing.before += { awaitCancellation() }
    val store = backing.cachedIn(DataScope(backgroundScope + owner) { throw it })
    store.write("first", FETCHED)
    val first = async { store.flush() }
    runCurrent()
    store.write("second", FETCHED)
    val second = async { store.flush() }
    runCurrent()
    owner.cancelAndJoin()
    assertFailsWith<CancellationException> { first.await() }
    assertFailsWith<CancellationException> { second.await() }
  }

  private val fileSystem = FakeFileSystem()
  private val path = "/store/a.json".toPath()

  @Test
  fun `a file that holds only the value migrates on the first fetch`() = runTest {
    fileSystem.createDirectories(path.parent!!)
    fileSystem.write(path) { writeUtf8("\"old\"") }
    val original = fileSystem.read(path) { readByteString() }
    val clock = testClock()
    val fetch = TestFetch { "new" }
    val freshness = Freshness.staleAfter(10.minutes)

    val firstJob = Job(backgroundScope.coroutineContext[Job])
    val firstFile =
      fetchedDataStore(
        backgroundScope + firstJob,
        { path },
        String.serializer(),
        fileSystem = fileSystem,
      )
    val firstData = testDataScope(clock = clock)
    val first = firstFile.asQueryStore().cachedIn(firstData)
    val firstQuery = firstData.query(first, freshness, fetch = fetch)

    assertThat(first.data.first()).isEqualTo(Fetched("old", fetchedAt = null))
    assertThat(first.snapshot.value).isEqualTo("old")
    runCurrent()
    assertThat(fileSystem.read(path) { readByteString() }).isEqualTo(original)

    val fetchedAt = clock.now()
    firstQuery.fetchIfStale().awaitSucceeded()
    assertThat(fetch.callCount).isEqualTo(1)
    firstFile.data.first { it?.value == "new" }
    firstJob.cancelAndJoin()
    firstData.assertNoFailures()

    clock.shift(5.minutes)
    val secondJob = Job(backgroundScope.coroutineContext[Job])
    val secondFile =
      fetchedDataStore(
        backgroundScope + secondJob,
        { path },
        String.serializer(),
        fileSystem = fileSystem,
      )
    val secondData = testDataScope(clock = clock)
    val second = secondFile.asQueryStore().cachedIn(secondData)
    val secondQuery = secondData.query(second, freshness, fetch = fetch)

    assertThat(second.data.first()).isEqualTo(Fetched("new", fetchedAt))
    secondQuery.fetchIfStale().awaitSucceeded()
    assertThat(fetch.callCount).isEqualTo(1)

    clock.shift(6.minutes)
    secondQuery.fetchIfStale().awaitSucceeded()
    assertThat(fetch.callCount).isEqualTo(2)
    secondData.assertNoFailures()
  }

  @Test
  fun `snapshot is loading and data waits until the load finishes`() = runTest {
    val loaded = CompletableDeferred<Unit>()
    val backing =
      QueryStore.of(
        flow {
          loaded.await()
          emit(Fetched("a", FETCHED))
        },
        write = { _, _ -> },
        clear = {},
        invalidate = { error("Unexpected invalidation") },
      )
    val store = backing.cachedIn(testDataScope())

    val read = async { store.data.first() }
    runCurrent()
    assertThat(store.snapshot).isEqualTo(CacheSnapshot.Loading)
    assertThat(store.snapshot.value).isNull()
    assertThat(read.isCompleted).isFalse()

    loaded.complete(Unit)
    assertThat(read.await()).isEqualTo(Fetched("a", FETCHED))
    assertThat(store.snapshot.value).isEqualTo("a")
  }

  @Test
  fun `a failed save is reported and readers keep the new value`() = runTest {
    val data = testDataScope()
    val backing =
      QueryStore.of(
        MutableStateFlow<Fetched<String>?>(null),
        write = { _, _ -> throw IllegalStateException("disk full") },
        clear = {},
        invalidate = { error("Unexpected invalidation") },
      )
    val store = backing.cachedIn(data)

    store.write("a", FETCHED)
    runCurrent()

    assertThat(data.actionFailures.assertSingle<IllegalStateException>()).hasMessage("disk full")
    assertThat(store.snapshot.value).isEqualTo("a")
    assertThat(store.data.first()).isEqualTo(Fetched("a", FETCHED))
  }

  @Test
  fun `writes save in order and the backing store ends with the last one`() = runTest {
    val state = MutableStateFlow<Fetched<String>?>(null)
    val saved = mutableListOf<String>()
    val backing =
      QueryStore.of(
        state,
        write = { fetched, _ ->
          saved += fetched.value
          state.value = fetched
        },
        clear = { state.value = null },
        invalidate = state::invalidateFetched,
      )
    val store = backing.cachedIn(testDataScope())

    store.write("a", FETCHED)
    store.write("b", FETCHED)
    store.write("c", FETCHED)
    runCurrent()

    assertThat(state.value).isEqualTo(Fetched("c", FETCHED))
    assertThat(saved.last()).isEqualTo("c")
    assertThat(saved).isEqualTo(saved.sortedBy { it })
  }

  @Test
  fun `a load that times out starts the cache empty and reports the timeout`() = runTest {
    val data = testDataScope()
    val backing =
      QueryStore.of(
        flow<Fetched<String>?> { withTimeout(10) { awaitCancellation() } },
        write = { _, _ -> },
        clear = {},
        invalidate = { error("Unexpected invalidation") },
      )
    val store = backing.cachedIn(data)

    val read = async { store.data.first() }
    advanceTimeBy(20)
    runCurrent()

    assertThat(read.isCompleted).isTrue()
    assertThat(read.await()).isNull()
    data.actionFailures.assertSingle<TimeoutCancellationException>()
  }

  @Test
  fun `a save that times out is reported and the next edit still saves`() = runTest {
    val data = testDataScope()
    val backing = CountingStore()
    backing.before += { withTimeout(10) { awaitCancellation() } }
    val store = backing.cachedIn(data)

    store.write("a", FETCHED)
    advanceTimeBy(20)
    runCurrent()
    data.actionFailures.assertSingle<TimeoutCancellationException>()

    store.write("b", FETCHED)
    runCurrent()
    assertThat(backing.state.value).isEqualTo(Fetched("b", FETCHED))
  }

  @Test
  fun `stopping the owner during the load cancels waiting readers and writers`() = runTest {
    val owner = Job(backgroundScope.coroutineContext[Job])
    val data = testDataScopeFactory().create(backgroundScope + owner)
    val loaded = CompletableDeferred<Unit>()
    val backing =
      QueryStore.of(
        flow<Fetched<String>?> {
          loaded.await()
          emit(null)
        },
        write = { _, _ -> },
        clear = {},
        invalidate = { error("Unexpected invalidation") },
      )
    val store = backing.cachedIn(data)

    val read = backgroundScope.async { store.data.first() }
    val write = backgroundScope.async { store.write("a", FETCHED) }
    runCurrent()
    owner.cancel()
    runCurrent()

    assertThat(read.isCancelled).isTrue()
    assertThat(write.isCancelled).isTrue()
  }

  @Test
  fun `after the owner stops new reads and writes are cancelled`() = runTest {
    val owner = Job(backgroundScope.coroutineContext[Job])
    val data = testDataScopeFactory().create(backgroundScope + owner)
    val store = CountingStore(Fetched("a", FETCHED)).cachedIn(data)
    assertThat(store.data.first()).isEqualTo(Fetched("a", FETCHED))

    owner.cancel()
    val write = backgroundScope.async { store.write("b", FETCHED) }
    val read = backgroundScope.async { store.data.first() }
    runCurrent()

    assertThat(write.isCancelled).isTrue()
    assertThat(read.isCancelled).isTrue()
    assertThat(store.snapshot.value).isEqualTo("a")
  }

  @Test
  fun `a clear after a failed load clears the file`() = runTest {
    fileSystem.createDirectories(path.parent!!)
    val firstJob = Job(backgroundScope.coroutineContext[Job])
    val file =
      fetchedDataStore(
        backgroundScope + firstJob,
        { path },
        String.serializer(),
        fileSystem = fileSystem,
      )
    file.updateData { Fetched("old", FETCHED) }
    val base = file.asQueryStore()
    var reads = 0
    val failsFirstRead =
      QueryStore.of(
        flow {
          if (reads++ == 0) {
            error("unreadable")
          }
          emitAll(base.data)
        },
        write = { fetched, keepsStored -> base.writeFetched(fetched, keepsStored) },
        clear = { keepsStored -> base.clearFetched(keepsStored) },
        invalidate = { base.invalidate() },
      )
    val data = testDataScope()
    val store = failsFirstRead.cachedIn(data)
    assertThat(store.data.first()).isNull()
    data.actionFailures.assertSingle<IllegalStateException>()

    store.clear()
    runCurrent()
    assertThat(file.data.first()).isNull()
    firstJob.cancelAndJoin()

    val reopened =
      fetchedDataStore(
        backgroundScope + Job(backgroundScope.coroutineContext[Job]),
        { path },
        String.serializer(),
        fileSystem = fileSystem,
      )
    assertThat(reopened.data.first()).isNull()
  }

  @Test
  fun `a second clear after a failed clear reaches the backing store`() = runTest {
    val data = testDataScope()
    val backing = CountingStore(Fetched("a", FETCHED))
    backing.before += { error("disk full") }
    val store = backing.cachedIn(data)

    store.clear()
    runCurrent()
    data.actionFailures.assertSingle<IllegalStateException>()
    store.clear()
    runCurrent()

    assertThat(backing.clears).isEqualTo(2)
    assertThat(backing.state.value).isNull()
  }

  @Test
  fun `a second write of the same record after a failed save reaches the backing store`() =
    runTest {
      val data = testDataScope()
      val backing = CountingStore()
      backing.before += { error("disk full") }
      val store = backing.cachedIn(data)
      val fetched = Fetched("a", FETCHED)

      store.write(fetched)
      runCurrent()
      data.actionFailures.assertSingle<IllegalStateException>()
      store.write(fetched)
      runCurrent()

      assertThat(backing.writes).containsExactly(fetched, fetched)
      assertThat(backing.state.value).isEqualTo(fetched)
    }

  @Test
  fun `rejected edits and an invalidate on an empty cache save nothing`() = runTest {
    val data = testDataScope()
    val backing = CountingStore()
    val store = backing.cachedIn(data)

    store.invalidate()
    runCurrent()
    store.write("a", FETCHED)
    runCurrent()
    store.writeFetched(Fetched("b", FETCHED)) { _, _ -> true }
    store.clearFetched { _, _ -> true }
    runCurrent()

    assertThat(backing.writes).containsExactly(Fetched("a", FETCHED))
    assertThat(backing.clears).isEqualTo(0)
    data.assertNoFailures()
  }

  /**
   * A backing store in memory that records each write and clear. Each block in [before] runs once,
   * in order, before the next write or clear changes the state, so a test can make a save throw or
   * time out.
   */
  private class CountingStore(initial: Fetched<String>? = null) : QueryStore<String> {
    val state = MutableStateFlow(initial)
    val writes = mutableListOf<Fetched<String>>()
    var clears = 0
    val before = ArrayDeque<suspend () -> Unit>()

    override val data: Flow<Fetched<String>?> = state

    override suspend fun writeFetched(fetched: Fetched<String>, keepsStored: KeepsStored) {
      writes += fetched
      before.removeFirstOrNull()?.invoke()
      state.value = fetched
    }

    override suspend fun clearFetched(keepsStored: KeepsStored) {
      clears++
      before.removeFirstOrNull()?.invoke()
      state.value = null
    }

    override suspend fun invalidate() {
      error("The cache never invalidates its backing store")
    }
  }

  private companion object {
    val FETCHED: Instant = Instant.parse("2026-06-10T12:00:00Z")
  }
}
