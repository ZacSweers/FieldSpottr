// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import androidx.datastore.core.DataStore
import assertk.assertThat
import assertk.assertions.hasMessage
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import dev.zacsweers.fieldspottr.data.core.testing.QueryStoreContract
import dev.zacsweers.fieldspottr.data.core.testing.TestFetch
import dev.zacsweers.fieldspottr.data.core.testing.awaitSucceeded
import dev.zacsweers.fieldspottr.data.core.testing.testClock
import dev.zacsweers.fieldspottr.data.core.testing.testDataScope
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
    return file.asCachingQueryStore(testDataScope())
  }
}

class CachingQueryStoreTest {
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
    val first = firstFile.asCachingQueryStore(firstData)
    val firstQuery = firstData.query(first, freshness, fetch = fetch)

    assertThat(first.data.first()).isEqualTo(Fetched("old", fetchedAt = null))
    assertThat(first.cached).isEqualTo("old")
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
    val second = secondFile.asCachingQueryStore(secondData)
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
  fun `cached is null and data waits until the load finishes`() = runTest {
    val loaded = CompletableDeferred<Unit>()
    val backing =
      QueryStore.of(
        flow {
          loaded.await()
          emit(Fetched("a", FETCHED))
        },
        write = { _, _ -> },
        clear = {},
      )
    val store = backing.cachedIn(testDataScope())

    val read = async { store.data.first() }
    runCurrent()
    assertThat(store.cached).isNull()
    assertThat(read.isCompleted).isFalse()

    loaded.complete(Unit)
    assertThat(read.await()).isEqualTo(Fetched("a", FETCHED))
    assertThat(store.cached).isEqualTo("a")
  }

  @Test
  fun `a failed save is reported and readers keep the new value`() = runTest {
    val data = testDataScope()
    val backing =
      QueryStore.of(
        MutableStateFlow<Fetched<String>?>(null),
        write = { _, _ -> throw IllegalStateException("disk full") },
        clear = {},
      )
    val store = backing.cachedIn(data)

    store.write("a", FETCHED)
    runCurrent()

    assertThat(data.actionFailures.assertSingle<IllegalStateException>()).hasMessage("disk full")
    assertThat(store.cached).isEqualTo("a")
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

  private companion object {
    val FETCHED: Instant = Instant.parse("2026-06-10T12:00:00Z")
  }
}
