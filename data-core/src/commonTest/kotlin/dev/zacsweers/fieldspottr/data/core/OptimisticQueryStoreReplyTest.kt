// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import dev.zacsweers.fieldspottr.data.core.impl.committedRecords
import dev.zacsweers.fieldspottr.data.core.impl.knownChanges
import dev.zacsweers.fieldspottr.data.core.testing.TestDataScope
import dev.zacsweers.fieldspottr.data.core.testing.TestDataScopeFactory
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.awaitSucceeded
import dev.zacsweers.fieldspottr.data.core.testing.insertNew
import dev.zacsweers.fieldspottr.data.core.testing.testClock
import dev.zacsweers.fieldspottr.data.core.testing.testDataScopeFactory
import kotlin.concurrent.Volatile
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.KSerializer

/**
 * A server answer on an optimistic store, while its commit has not written it to the base store yet
 * and after the base store dropped it.
 */
class OptimisticQueryStoreReplyTest {
  /** The count the server holds. Each change adds to it, and the answer is the new count. */
  private var server = 0
  private var fetches = 0
  private lateinit var data: TestDataScope
  private lateinit var sets: OptimisticQueryStores<Unit, Int, Int>
  private val base = FailingStore(QueryStore.inMemory(Fetched(0, START)))

  /**
   * A count over [base] that never goes stale by age, and a query over it. [factory] holds the
   * outbox rows, so a test can store rows before the count opens.
   */
  private fun TestScope.counter(
    factory: TestDataScopeFactory = testDataScopeFactory(clock = testClock(START))
  ): Pair<OptimisticQueryStore<Int, Int>, DataQuery<Int>> {
    data =
      factory.create(
        backgroundScope,
        setOf(
          Counter.sender { change, _ ->
            server += change.mutation
            server
          }
        ),
      )
    sets =
      data.optimisticStores(
        Counter,
        base = { base },
        apply = { value, delta -> (value ?: 0) + delta },
      )
    val store = sets(Unit)
    val query =
      data.query(store, Freshness.NeverStale) {
        fetches++
        server
      }
    return store to query
  }

  /**
   * Base 0 and a pending +1, which the server answers with 1. Only the +1 applied again on top of
   * the answer, once it is on record, could show 2.
   */
  @Test
  fun `a server answer on record never shows the change again on top`() = runTest {
    val (store, _) = counter()
    val seen = mutableListOf<Int?>()
    backgroundScope.launch { store.data.collect { seen += it?.value } }
    runCurrent()
    store.mutate(1).awaitSucceeded()
    runCurrent()

    assertThat(sets.committedRecords).isEqualTo(1)
    assertThat(seen).isEqualTo(listOf(0, 1))
  }

  @OptIn(DelicateDataLayerApi::class)
  @Test
  fun `a store whose sender answers with a value takes only the serial ordering`() = runTest {
    val (store, _) = counter()
    assertThat(store.data.first()?.value).isEqualTo(0)

    for (ordering in listOf(OutboxOrdering.Keyed("x"), OutboxOrdering.Concurrent)) {
      assertFailsWith<IllegalArgumentException> { store.mutate(1, ordering) }
    }
    runCurrent()

    assertThat(store.data.first()?.value).isEqualTo(0)
    assertThat(sets.knownChanges).isEqualTo(0)
    assertThat(data.outboxStore<KeyedMutation<Unit, Int>>(Counter.name).entries().first()).isEmpty()
    assertThat(server).isEqualTo(0)
  }

  @Test
  fun `an invalidate covers a server answer whose base write is still owed`() = runTest {
    val (store, query) = counter()
    advanceTimeBy(1.minutes)
    base.failWrites = true
    store.mutate(1).await()
    runCurrent()
    assertThat(sets.committedRecords).isEqualTo(1)
    assertThat(store.data.first()?.value).isEqualTo(1)

    query.invalidate().awaitSucceeded()
    assertThat(store.data.first()?.invalidated).isEqualTo(true)
    // The fetch reads the server, though its own write fails like the commit's
    query.requestFetch(force = false).await()
    assertThat(fetches).isEqualTo(1)

    base.failWrites = false
    advanceTimeBy(5.minutes)
    runCurrent()
    // The commit wrote the answer, still marked stale, so a check fetches again
    assertThat(base.delegate.data.value?.value).isEqualTo(1)
    assertThat(base.delegate.data.value?.invalidated ?: false).isTrue()
    query.requestFetch(force = false).awaitSucceeded()
    assertThat(fetches).isEqualTo(2)
    // A fetch from after the send is the server's word, so the value is fresh again
    assertThat(store.data.first()?.invalidated ?: true).isFalse()
    query.requestFetch(force = false).awaitSucceeded()
    assertThat(fetches).isEqualTo(2)
  }

  /**
   * A +1 sent before the count opened, whose stored answer cannot be decoded, then a fetch that
   * read the server before the send. The folded value is an estimate, so the truth stays stale.
   */
  @Test
  fun `an older fetch that folds in a change with an unknown answer leaves the truth stale`() =
    runTest {
      val factory = testDataScopeFactory(clock = testClock(START))
      val rows = factory.outboxStore<KeyedMutation<Unit, Int>>(Counter.name)
      val id = rows.insertNew("", KeyedMutation(Unit, 1))
      val row = checkNotNull(rows.entry(id).first())
      val sent = row.copy(status = OutboxStatus.Sent, sentAt = START, reply = "not json")
      assertThat(rows.update(sent, expected = OutboxStatus.Queued)).isTrue()
      val (store, query) = counter(factory)
      rows.entry(id).first { it?.committed == true }
      runCurrent()
      assertThat(base.delegate.data.value?.invalidated).isEqualTo(true)

      store.writeFetched(Fetched(0, START - 30.minutes)) { _, _ -> false }
      assertThat(base.delegate.data.value?.value).isEqualTo(1)
      assertThat(base.delegate.data.value?.invalidated).isEqualTo(true)
      // The server took the change, and a fetch from after the send brings its word
      server = 1
      advanceTimeBy(1.minutes)
      query.fetchIfStale().awaitSucceeded()
      assertThat(fetches).isEqualTo(1)
      assertThat(base.delegate.data.value).isEqualTo(Fetched(1, START + 1.minutes))
    }

  /**
   * Key a's answer of 1, then a forced fetch of 2 that confirms it. A fetch of key b drops key a
   * from a store that holds one key. The answer of 1 is older than the value that went, and the
   * store decides what it keeps, so key a shows nothing until it fetches again.
   */
  @Test
  fun `a key the base store dropped after a refresh does not bring the older answer back`() =
    runTest {
      val counts = mutableMapOf("a" to 0, "b" to 5)
      data =
        testDataScopeFactory(clock = testClock(START))
          .create(
            backgroundScope,
            setOf(
              KeyedCounter.sender { change, _ ->
                counts[change.key] = counts.getValue(change.key) + change.mutation
                counts.getValue(change.key)
              }
            ),
          )
      val stores = QueryStore.inMemoryByKey<String, Int>(maxEntries = 1)
      val sets =
        data.optimisticStores(KeyedCounter, base = stores, apply = { v, d -> (v ?: 0) + d })
      val queries =
        data.keyed(sets, Freshness.NeverStale) { key ->
          if (key == "a") {
            fetches++
          }
          counts.getValue(key)
        }
      advanceTimeBy(1.minutes)
      sets.mutate("a", 1).awaitSucceeded()
      runCurrent()
      assertThat(stores("a").data.value?.value).isEqualTo(1)
      advanceTimeBy(1.minutes)
      counts["a"] = 2
      queries.requestFetch("a", force = true).awaitSucceeded()
      runCurrent()
      assertThat(stores("a").data.value?.value).isEqualTo(2)
      advanceTimeBy(1.minutes)
      queries.requestFetch("b", force = true).awaitSucceeded()
      runCurrent()
      assertThat(stores("a").data.value).isNull()

      assertThat(queries.data("a").first()).isNull()
      queries.requestFetch("a", force = false).awaitSucceeded()
      runCurrent()
      assertThat(fetches).isEqualTo(2)
      assertThat(queries.data("a").first()?.value).isEqualTo(2)
    }

  /**
   * Key a's answer of 1, then a forced fetch of 5 that confirms it. A fetch of key b drops key a
   * from a store that holds one key. An acknowledged +1 then commits over nothing stored, so it
   * stores a value that was never fetched, and the next check fetches.
   */
  @Test
  fun `a commit over a key dropped after a refresh does not start from the older answer`() =
    runTest {
      val counts = mutableMapOf("a" to 0, "b" to 5)
      var replying = true
      data =
        testDataScopeFactory(clock = testClock(START))
          .create(
            backgroundScope,
            setOf(
              DeliveringCounter.deliveringSender { change, _ ->
                counts[change.key] = counts.getValue(change.key) + change.mutation
                if (replying) {
                  Delivery.Replaced(counts.getValue(change.key))
                } else {
                  Delivery.Acknowledged
                }
              }
            ),
          )
      val stores = QueryStore.inMemoryByKey<String, Int>(maxEntries = 1)
      val sets =
        data.optimisticStores(DeliveringCounter, base = stores, apply = { v, d -> (v ?: 0) + d })
      val queries =
        data.keyed(sets, Freshness.NeverStale) { key ->
          if (key == "a") {
            fetches++
          }
          counts.getValue(key)
        }
      advanceTimeBy(1.minutes)
      sets.mutate("a", 1).awaitSucceeded()
      runCurrent()
      advanceTimeBy(1.minutes)
      counts["a"] = 5
      queries.requestFetch("a", force = true).awaitSucceeded()
      runCurrent()
      advanceTimeBy(1.minutes)
      queries.requestFetch("b", force = true).awaitSucceeded()
      runCurrent()
      assertThat(stores("a").data.value).isNull()

      advanceTimeBy(1.minutes)
      replying = false
      sets.mutate("a", 1).awaitSucceeded()
      runCurrent()
      assertThat(stores("a").data.value).isEqualTo(Fetched(1, fetchedAt = null))
      // A fetch that starts in the send's last millisecond cannot prove it read the change
      advanceTimeBy(1.seconds)
      queries.requestFetch("a", force = false).awaitSucceeded()
      runCurrent()
      assertThat(fetches).isEqualTo(2)
      assertThat(stores("a").data.value?.value).isEqualTo(6)
    }

  /**
   * The answer of 1, then a fetch of 2 that confirms it, then a clear. The answer is older than the
   * value the clear removed, so it comes back stale.
   */
  @Test
  fun `a clear after a fetch confirmed an answer brings the answer back as stale`() = runTest {
    val (store, query) = counter()
    advanceTimeBy(1.minutes)
    store.mutate(1).awaitSucceeded()
    runCurrent()
    advanceTimeBy(1.minutes)
    server = 2
    store.writeFetched(Fetched(2, START + 2.minutes)) { _, _ -> false }
    runCurrent()
    assertThat(base.delegate.data.value).isEqualTo(Fetched(2, START + 2.minutes))

    advanceTimeBy(1.minutes)
    store.clearFetched { _, _ -> false }
    runCurrent()
    val answer = Fetched(1, START + 1.minutes, invalidated = true)
    assertThat(base.delegate.data.value).isEqualTo(answer)
    assertThat(store.data.first()).isEqualTo(answer)
    query.requestFetch(force = false).awaitSucceeded()
    assertThat(fetches).isEqualTo(1)
    assertThat(store.data.first()?.value).isEqualTo(2)
  }

  /**
   * The answer of 1 whose base write fails, then a fetch of 2 that confirms it. The key's value is
   * dropped before the commit runs again, which writes the answer itself, so it must write it
   * stale.
   */
  @Test
  fun `a commit run again over a dropped key after a confirming fetch writes its answer stale`() =
    runTest {
      val (store, query) = counter()
      advanceTimeBy(1.minutes)
      base.failWrites = true
      store.mutate(1).await()
      runCurrent()
      assertThat(sets.committedRecords).isEqualTo(1)
      assertThat(base.delegate.data.value).isEqualTo(Fetched(0, START))

      // Within the commit's first retry pause of one second, so its retry comes after the drop
      base.failWrites = false
      advanceTimeBy(100.milliseconds)
      server = 2
      query.requestFetch(force = true).awaitSucceeded()
      val fetchedAt = START + 1.minutes + 100.milliseconds
      assertThat(base.delegate.data.value).isEqualTo(Fetched(2, fetchedAt))
      // Like a store that drops an idle key
      base.delegate.update { null }
      advanceTimeBy(1.minutes)
      runCurrent()

      assertThat(base.delegate.data.value)
        .isEqualTo(Fetched(1, START + 1.minutes, invalidated = true))
      query.requestFetch(force = false).awaitSucceeded()
      assertThat(fetches).isEqualTo(2)
      assertThat(store.data.first()?.value).isEqualTo(2)
    }

  /**
   * The answer of 1, whose commit fails to read its row once, so it writes no record. A fetch of 3
   * from after the send lands before the commit runs again and finds it. The commit's record then
   * keeps the answer of 1, which is older than the fetched value, so it does not show once that
   * value is dropped.
   */
  @Test
  fun `a commit that finds a newer fetch does not bring its answer back once the key is dropped`() =
    runTest {
      val rows = EntryFailingStores()
      val failures = TestFailures()
      val counts =
        DataScope.Factory(
            onFailure = failures,
            online = MutableStateFlow(true),
            stores = rows,
            clock = testClock(START),
          )
          .create(
            backgroundScope,
            setOf(
              Counter.sender { change, _ ->
                server += change.mutation
                rows.failNextEntry = true
                server
              }
            ),
          )
      val truth = QueryStore.inMemory(Fetched(0, START))
      val store =
        counts.optimisticStores(
          Counter,
          base = { truth },
          apply = { value, delta -> (value ?: 0) + delta },
        )(Unit)
      val query =
        counts.query(store, Freshness.NeverStale) {
          fetches++
          server
        }
      advanceTimeBy(1.minutes)
      store.mutate(1)
      runCurrent()
      assertThat(rows.entryFailures).isEqualTo(1)
      assertThat(truth.data.value).isEqualTo(Fetched(0, START))

      // Within the commit's first retry pause of one second, so the commit runs after the fetch
      advanceTimeBy(100.milliseconds)
      server = 3
      query.requestFetch(force = true).awaitSucceeded()
      advanceTimeBy(1.minutes)
      runCurrent()
      assertThat(truth.data.value).isEqualTo(Fetched(3, START + 1.minutes + 100.milliseconds))
      // Like a store that drops an idle key
      truth.update { null }

      assertThat(store.data.first()).isNull()
      query.requestFetch(force = false).awaitSucceeded()
      assertThat(fetches).isEqualTo(2)
      assertThat(store.data.first()?.value).isEqualTo(3)
      // The row read that failed once, and nothing else
      assertThat(failures.assertSingle<IllegalStateException>().message).isEqualTo("Disk error")
    }

  /** A store whose writes throw while [failWrites] is set, like a full disk. */
  private class FailingStore<T>(val delegate: InMemoryQueryStore<T>) : QueryStore<T> {
    @Volatile var failWrites = false

    override val data: Flow<Fetched<T>?> = delegate.data

    override suspend fun writeFetched(fetched: Fetched<T>, keepsStored: KeepsStored) {
      check(!failWrites) { "The disk is full" }
      delegate.writeFetched(fetched, keepsStored)
    }

    override suspend fun clearFetched(keepsStored: KeepsStored) {
      check(!failWrites) { "The disk is full" }
      delegate.clearFetched(keepsStored)
    }

    override suspend fun invalidate() {
      delegate.invalidate()
    }
  }

  /**
   * In-memory outbox stores whose next read of one row throws once while [failNextEntry] is set,
   * like a database read that fails once.
   */
  private class EntryFailingStores : OutboxStores {
    private val delegate = InMemoryOutboxStores()

    @Volatile var failNextEntry = false

    /** How many row reads threw. */
    @Volatile var entryFailures = 0

    override fun <E> open(name: String, serializer: KSerializer<E>): OutboxStore<E> {
      val rows = delegate.open(name, serializer)
      return object : OutboxStore<E> by rows {
        override fun entry(id: EntryId): Flow<OutboxEntry<E>?> = flow {
          if (failNextEntry) {
            failNextEntry = false
            entryFailures++
            throw IllegalStateException("Disk error")
          }
          emitAll(rows.entry(id))
        }
      }
    }

    override suspend fun clearAll() = delegate.clearAll()
  }
}

private val START = Instant.fromEpochSeconds(1_700_000_000)

/** The counter's outbox, whose server answers with its count. */
private val Counter = OutboxKey.replying<KeyedMutation<Unit, Int>, Int>("replyCount")

/** The outbox of a count per key, whose server answers with the key's count. */
private val KeyedCounter = OutboxKey.replying<KeyedMutation<String, Int>, Int>("replyKeyedCount")

/**
 * The outbox of a count per key, whose server answers with the key's count or only acknowledges a
 * change.
 */
private val DeliveringCounter =
  OutboxKey.replying<KeyedMutation<String, Int>, Int>("replyDeliveringCount")
