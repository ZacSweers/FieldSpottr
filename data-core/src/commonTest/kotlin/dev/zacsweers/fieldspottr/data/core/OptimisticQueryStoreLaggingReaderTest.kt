// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import dev.zacsweers.fieldspottr.data.core.testing.LaggingOutboxStores
import dev.zacsweers.fieldspottr.data.core.testing.LaggingQueryStore
import dev.zacsweers.fieldspottr.data.core.testing.TestClock
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.awaitSucceeded
import dev.zacsweers.fieldspottr.data.core.testing.testClock
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout

/**
 * A view whose reader of the base store runs late, or whose truth lags a write the set already
 * recorded, while sent changes commit and fetches land.
 */
class OptimisticQueryStoreLaggingReaderTest {
  @Test
  fun `a view keeps a sent change until its reader of the base catches up`() = runTest {
    val clock = testClock(START)
    val base =
      LaggingQueryStore(
        lag = 5.seconds,
        delegate = QueryStore.inMemory(Fetched(listOf("a"), START)),
      )
    val tags =
      DataScope.Factory(onFailure = TestFailures(), online = MutableStateFlow(true), clock = clock)
        .create(backgroundScope, setOf(Tags.sender { _, _ -> }))
        .optimisticStores(Tags, base = { _: Unit -> base }, apply = ::addOnce)(Unit)
    val seen = mutableListOf<List<String>?>()
    backgroundScope.launch { tags.data.collect { seen += it?.value } }
    runCurrent()
    tags.mutate(Add("b")).awaitSucceeded()
    runCurrent()
    // A fetch from after the send confirms the change while the reader still lags
    advanceTimeBy(1.seconds)
    tags.writeFetched(Fetched(listOf("a", "b"), clock.now())) { _, _ -> false }
    advanceTimeBy(10.seconds)
    runCurrent()

    val first = seen.indexOfFirst { it != null && "b" in it }
    assertThat(seen.drop(first).filter { it == null || "b" !in it }).isEmpty()
  }

  /**
   * The reader still delivers the write of the first change after the second change landed, so that
   * late value lacks a change that the base holds.
   */
  @Test
  fun `a view keeps the second of two quick changes until its reader of the base catches up`() =
    runTest {
      val base =
        LaggingQueryStore(
          lag = 5.seconds,
          delegate = QueryStore.inMemory(Fetched(listOf("a"), START)),
        )
      val tags = appendingTags(base)
      val seen = mutableListOf<List<String>?>()
      backgroundScope.launch { tags.data.collect { seen += it?.value } }
      runCurrent()
      tags.mutate(Add("b")).awaitSucceeded()
      advanceTimeBy(1.seconds)
      tags.mutate(Add("c")).awaitSucceeded()
      advanceTimeBy(30.seconds)
      runCurrent()

      assertThat(seen).isEqualTo(listOf(listOf("a"), listOf("a", "b"), listOf("a", "b", "c")))
    }

  /** Each new collection gets its first value after a second, like a query on a busy database. */
  @Test
  fun `a change shows at once while the base is read again after another one landed`() = runTest {
    val base =
      LaggingQueryStore(
        firstReadTakes = 1.seconds,
        delegate = QueryStore.inMemory(Fetched(listOf("a"), START)),
      )
    val tags = appendingTags(base)
    val seen = mutableListOf<List<String>?>()
    backgroundScope.launch { tags.data.collect { seen += it?.value } }
    advanceTimeBy(1.minutes)
    tags.mutate(Add("b")).awaitSucceeded()
    runCurrent()

    tags.mutate(Add("c"))
    runCurrent()
    assertThat(seen.last()).isEqualTo(listOf("a", "b", "c"))
  }

  /** Each change that lands makes the view read the base again, and its older read ends. */
  @Test
  fun `a view keeps one reader of the base however many changes land`() = runTest {
    val rows = QueryStore.inMemory(Fetched(listOf("a"), START))
    var readers = 0
    val base =
      object : QueryStore<List<String>> by rows {
        override val data: Flow<Fetched<List<String>>?> =
          rows.data.onStart { readers++ }.onCompletion { readers-- }
      }
    val tags = appendingTags(base)
    backgroundScope.launch { tags.data.collect {} }
    runCurrent()

    for (tag in listOf("b", "c", "d")) {
      tags.mutate(Add(tag)).awaitSucceeded()
      runCurrent()
      assertThat(readers).isEqualTo(1)
    }
  }

  /**
   * Each read subscribes to the rows after a second, so a new one does not hold the key at once.
   */
  @Test
  fun `a key stays in a capped base store while a view reads it again`() = runTest {
    val rows = QueryStore.inMemoryByKey<String, List<String>>(maxEntries = 1)
    rows("x").write(listOf("a"), START)
    val base =
      object : QueryStore<List<String>> by rows("x") {
        override val data = rows("x").data.onStart { delay(1.seconds) }
      }
    val tags = appendingTags(base)
    backgroundScope.launch { tags.data.collect {} }
    advanceTimeBy(1.minutes)
    tags.mutate(Add("b")).awaitSucceeded()
    runCurrent()

    rows("y").write(listOf("y"), START)
    advanceTimeBy(1.minutes)
    assertThat(rows("x").data.value?.value).isEqualTo(listOf("a", "b"))
  }

  /** A read that throws a cancellation ends quietly, so nothing but the view can pass it on. */
  @Test
  fun `a base read that times out ends the view with that exception`() = runTest {
    val rows = QueryStore.inMemory(Fetched(listOf("a"), START))
    val base =
      object : QueryStore<List<String>> by rows {
        override val data =
          flow<Fetched<List<String>>?> { withTimeout(1.seconds) { awaitCancellation() } }
      }
    val tags = appendingTags(base)
    val read = backgroundScope.async { runCatching { tags.data.first() } }
    advanceTimeBy(1.minutes)

    assertThat(read.isCompleted).isTrue()
    assertThat(read.await().exceptionOrNull())
      .isNotNull()
      .isInstanceOf<TimeoutCancellationException>()
  }

  /** On threads, a read that is stopped can be about to deliver a value. Here each one is. */
  @Test
  fun `a view keeps its row when an older read delivers a value while it stops`() = runTest {
    val rows = QueryStore.inMemory(Fetched(listOf("a"), START))
    val base =
      object : QueryStore<List<String>> by rows {
        override val data =
          object : Flow<Fetched<List<String>>?> {
            override suspend fun collect(collector: FlowCollector<Fetched<List<String>>?>) {
              val first = rows.data.value
              try {
                rows.data.collect(collector)
              } finally {
                collector.emit(first)
              }
            }
          }
      }
    val tags = appendingTags(base)
    val seen = mutableListOf<List<String>?>()
    backgroundScope.launch { tags.data.collect { seen += it?.value } }
    runCurrent()
    rows.update { it?.copy(value = listOf("a", "z")) }
    runCurrent()

    tags.mutate(Add("b")).awaitSucceeded()
    runCurrent()
    assertThat(seen.last()).isEqualTo(listOf("a", "z", "b"))
  }

  /**
   * The view's first read of the base lags more than a later one. The refresh drops the expired
   * record, so a late value of the first read would show as it is.
   */
  @Test
  fun `a refresh after a landed change expired does not bring the older row back`() = runTest {
    val clock = testClock(START)
    val base =
      LaggingQueryStore(
        lag = 5.seconds,
        writeReturnsAfter = 2.seconds,
        delegate = QueryStore.inMemory(Fetched(listOf("a"), START)),
      )
    val tags = appendingTags(base, clock)
    val seen = mutableListOf<List<String>?>()
    backgroundScope.launch { tags.data.collect { seen += it?.value } }
    runCurrent()
    base.lag = 1.seconds
    tags.mutate(Add("b")).awaitSucceeded()
    advanceTimeBy(11.minutes)

    tags.writeFetched(Fetched(listOf("a", "b", "new"), clock.now())) { _, _ -> false }
    advanceTimeBy(10.seconds)
    assertThat(seen).isEqualTo(listOf(listOf("a"), listOf("a", "b"), listOf("a", "b", "new")))
  }

  @Test
  fun `a cleared value keeps a confirmed change once the list passes its row`() = runTest {
    val clock = testClock(START)
    val base = QueryStore.inMemory(Fetched(listOf("a"), START))
    // The send takes longer than the list's lag, so the list shows the row before it passes it
    val tags =
      appendingTags(
        base,
        clock = clock,
        stores = LaggingOutboxStores(rowsLag = 5.seconds),
        send = { delay(6.seconds) },
      )
    val seen = mutableListOf<List<String>?>()
    backgroundScope.launch { tags.data.collect { seen += it?.value } }
    runCurrent()
    advanceTimeBy(1.seconds)
    tags.mutate(Add("b")).awaitSucceeded()
    runCurrent()
    // A fetch from after the send confirms the change, and a clear folds it onto nothing, all
    // before the list passes the row
    advanceTimeBy(1.seconds)
    tags.writeFetched(Fetched(listOf("a", "b"), clock.now())) { _, _ -> false }
    runCurrent()
    tags.clearFetched { _, _ -> false }
    runCurrent()
    advanceTimeBy(30.seconds)
    runCurrent()

    assertThat(seen.filter { it != null && it.size != it.toSet().size }).isEmpty()
    assertThat(seen.last()).isEqualTo(listOf("b"))
  }

  /**
   * A keyed tag store over [base] whose apply appends without a check, so a change applied twice
   * shows. Its sender runs [send] and answers nothing.
   */
  private fun TestScope.appendingTags(
    base: QueryStore<List<String>>,
    clock: TestClock = testClock(START),
    stores: OutboxStores = InMemoryOutboxStores(),
    send: suspend () -> Unit = {},
  ) =
    DataScope.Factory(
        onFailure = TestFailures(),
        online = MutableStateFlow(true),
        stores = stores,
        clock = clock,
      )
      .create(backgroundScope, setOf(Tags.sender { _, _ -> send() }))
      .optimisticStores(Tags, base = { _: Unit -> base }, apply = ::append)(Unit)
}

private val START = Instant.fromEpochSeconds(1_700_000_000)

/** The tag list's outbox, keyed by [Unit], whose server answers nothing. */
private val Tags = OutboxKey<KeyedMutation<Unit, Add>>("laggingReaderTags")
