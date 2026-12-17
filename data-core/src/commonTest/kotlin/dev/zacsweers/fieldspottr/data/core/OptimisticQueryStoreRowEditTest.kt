// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import dev.zacsweers.fieldspottr.data.core.testing.LaggingQueryStore
import dev.zacsweers.fieldspottr.data.core.testing.TestDataScope
import dev.zacsweers.fieldspottr.data.core.testing.TestFetch
import dev.zacsweers.fieldspottr.data.core.testing.awaitSucceeded
import dev.zacsweers.fieldspottr.data.core.testing.testClock
import dev.zacsweers.fieldspottr.data.core.testing.testDataScope
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Another writer edits the base store's row below an optimistic store, like an update statement
 * that keeps the row's fetch time. Once a sent change is in the row, the row is right as it is.
 */
class OptimisticQueryStoreRowEditTest {
  private lateinit var data: TestDataScope
  private lateinit var query: OptimisticDataQuery<List<String>, Add>
  /**
   * What the server holds. [ReplyingTags] adds each tag in upper case and answers with the list.
   */
  private var server = listOf("a")
  private val fetch = TestFetch { server }
  /** Each state a live collector saw, as its tags and whether it was saving. */
  private val seen = mutableListOf<Pair<List<String>?, Boolean>>()

  /** A tag list over [base] with a live collector. Its data never goes stale by age. */
  private fun TestScope.tags(
    base: QueryStore<List<String>>,
    key: OutboxKey<Add, List<String>> = Tags,
    apply: (List<String>?, Add) -> List<String>? = ::addOnce,
  ): OptimisticQueryStore<List<String>, Add> {
    data =
      testDataScope(
        clock = testClock(START),
        senders =
          setOf(
            Tags.sender { _, _ -> },
            ReplyingTags.sender { add, _ ->
              server = server + add.tag.uppercase()
              server
            },
          ),
      )
    val store = data.optimisticStore(key, base = base, apply = apply)
    query = data.query(store, Freshness.NeverStale, fetch = fetch)
    backgroundScope.launch { query.state.collect { seen += it.value to it.isSaving } }
    runCurrent()
    advanceTimeBy(1.minutes)
    return store
  }

  /** Checks that the live collector and a new one both show [tags] with nothing saving. */
  private suspend fun assertShows(tags: List<String>?) {
    assertThat(seen.last()).isEqualTo(tags to false)
    val state = query.state.first()
    assertThat(state.value to state.isSaving).isEqualTo(tags to false)
  }

  @Test
  fun `edits of the row after the server's answer show`() = runTest {
    val base = QueryStore.inMemory(Fetched(listOf("a"), START))
    val store = tags(base, ReplyingTags)
    store.mutate(Add("b")).awaitSucceeded()
    runCurrent()
    assertShows(listOf("a", "B"))

    base.edit { it + "z" }
    runCurrent()
    assertShows(listOf("a", "B", "z"))
    base.edit { it - "B" }
    runCurrent()
    assertShows(listOf("a", "z"))
    data.assertNoFailures()
  }

  /** The store can read the answer's time back slightly older than the commit wrote it. */
  @Test
  fun `an edit after the server's answer shows over a store that rounds fetch times`() = runTest {
    // Whole milliseconds, whole microseconds and exact times
    for (nanos in listOf(1_000_000, 1_000, 1)) {
      server = listOf("a")
      val rows = QueryStore.inMemory(Fetched(listOf("a"), START))
      val base =
        object : QueryStore<List<String>> by rows {
          override suspend fun writeFetched(
            fetched: Fetched<List<String>>,
            keepsStored: KeepsStored,
          ) {
            val at = fetched.fetchedAt?.let { it - (it.nanosecondsOfSecond % nanos).nanoseconds }
            rows.writeFetched(fetched.copy(fetchedAt = at), keepsStored)
          }
        }
      val store = tags(base, ReplyingTags)
      data.clock.shift(123_456.nanoseconds)
      store.mutate(Add("b")).awaitSucceeded()
      runCurrent()

      rows.edit { it + "z" }
      runCurrent()
      assertShows(listOf("a", "B", "z"))
      data.assertNoFailures()
    }
  }

  @Test
  fun `an edit that undoes an acknowledged change stays undone`() = runTest {
    val base = QueryStore.inMemory(Fetched(listOf("a"), START))
    val store = tags(base)
    store.mutate(Add("b")).awaitSucceeded()
    runCurrent()

    base.edit { it - "b" }
    runCurrent()
    assertShows(listOf("a"))
    data.assertNoFailures()
  }

  @Test
  fun `an edit beside an acknowledged change does not show it as saving`() = runTest {
    val base = QueryStore.inMemory(Fetched(listOf("a"), START))
    val store = tags(base)
    store.mutate(Add("b")).awaitSucceeded()
    runCurrent()

    base.edit { it + "z" }
    runCurrent()
    assertShows(listOf("a", "b", "z"))
    data.assertNoFailures()
  }

  @Test
  fun `the commit of a later change keeps an edit of the row`() = runTest {
    val base = QueryStore.inMemory(Fetched(listOf("a"), START))
    val store = tags(base)
    store.mutate(Add("b")).awaitSucceeded()
    runCurrent()
    base.edit { it - "b" }
    runCurrent()

    advanceTimeBy(1.seconds)
    store.mutate(Add("c")).awaitSucceeded()
    runCurrent()
    assertThat(base.data.value?.value).isEqualTo(listOf("a", "c"))
    assertShows(listOf("a", "c"))
    data.assertNoFailures()
  }

  /**
   * Only the newest change's record knows the row that the fetch wrote, and it covers the first.
   */
  @Test
  fun `an edit after a slow fetch got two changes put back shows`() = runTest {
    val base = QueryStore.inMemory(Fetched(listOf("a"), START))
    val store = tags(base)
    // The refresh reads the server before the changes reach it, and lands after their commits
    fetch.hold()
    val refresh = query.requestFetch(force = true)
    advanceTimeBy(1.seconds)
    store.mutate(Add("b")).awaitSucceeded()
    store.mutate(Add("c")).awaitSucceeded()
    fetch.release()
    refresh.awaitSucceeded()
    runCurrent()
    assertThat(base.data.value).isEqualTo(Fetched(listOf("a", "b", "c"), START + 1.minutes))
    assertShows(listOf("a", "b", "c"))

    base.edit { it - "b" }
    runCurrent()
    assertShows(listOf("a", "c"))
    data.assertNoFailures()
  }

  /** The second fetch wrote nothing, so the row is still the one that the first fetch wrote. */
  @Test
  fun `an edit after a second slow fetch failed to write shows`() = runTest {
    val rows = QueryStore.inMemory(Fetched(listOf("a"), START))
    val base = FailingWrites(rows)
    val store = tags(base)
    // Both fetches read the server before the change reaches it
    val firstAt = data.clock.now()
    advanceTimeBy(1.seconds)
    val secondAt = data.clock.now()
    advanceTimeBy(1.seconds)
    store.mutate(Add("b")).awaitSucceeded()
    store.writeFetched(Fetched(listOf("a", "x"), firstAt)) { _, _ -> false }
    base.fail = true
    assertFailsWith<IllegalStateException> {
      store.writeFetched(Fetched(listOf("a", "x", "y"), secondAt)) { _, _ -> false }
    }
    runCurrent()
    assertThat(rows.data.value).isEqualTo(Fetched(listOf("a", "x", "b"), firstAt))

    rows.edit { it - "b" }
    runCurrent()
    assertShows(listOf("a", "x"))
    data.assertNoFailures()
  }

  /**
   * The slow fetch may replace the invalidated row. Before it writes, another writer undoes the
   * change and marks the row valid again, so the store keeps that row and the fetch writes nothing.
   */
  @Test
  fun `an edit that the store keeps over a slow fetch shows`() = runTest {
    val rows = QueryStore.inMemory(Fetched(listOf("a"), START + 30.seconds))
    var beforeWrite: suspend () -> Unit = {}
    val base =
      object : QueryStore<List<String>> by rows {
        override suspend fun writeFetched(
          fetched: Fetched<List<String>>,
          keepsStored: KeepsStored,
        ) {
          beforeWrite()
          rows.writeFetched(fetched, keepsStored)
        }
      }
    val store = tags(base)
    store.mutate(Add("b")).awaitSucceeded()
    store.invalidate()

    beforeWrite = { rows.update { it?.copy(value = listOf("a"), invalidated = false) } }
    store.writeFetched(Fetched(listOf("a", "x"), START)) { storedAt, invalidated ->
      !invalidated && storedAt != null && storedAt > START
    }
    runCurrent()
    assertThat(rows.data.value).isEqualTo(Fetched(listOf("a"), START + 30.seconds))
    assertShows(listOf("a"))
    data.assertNoFailures()
  }

  /**
   * Another query's fetch began before the send, so the second change's commit puts the first one
   * back into its row. Every read of the row takes a second, so views know of that commit before
   * they have its row.
   */
  @Test
  fun `an edit after a later commit put a change back into another writer's row shows`() = runTest {
    val rows = QueryStore.inMemory(Fetched(listOf("a"), START))
    val store = tags(LaggingQueryStore(1.seconds, firstReadTakes = 1.seconds, delegate = rows))
    store.mutate(Add("b")).awaitSucceeded()
    rows.write(listOf("a", "x"), START + 30.seconds)
    advanceTimeBy(5.seconds)
    assertThat(seen.last().first).isEqualTo(listOf("a", "x", "b"))
    seen.clear()
    store.mutate(Add("c")).awaitSucceeded()
    advanceTimeBy(5.seconds)
    assertThat(rows.data.value).isEqualTo(Fetched(listOf("a", "x", "b", "c"), START + 30.seconds))
    assertThat(seen.filter { "b" !in it.first.orEmpty() }).isEmpty()

    rows.edit { it - "b" }
    advanceTimeBy(5.seconds)
    assertShows(listOf("a", "x", "c"))
    data.assertNoFailures()
  }

  /** Every read of the row takes a second, so views know of the later commit before its row. */
  @Test
  fun `an undone change stays away while a later one lands`() = runTest {
    val rows = QueryStore.inMemory(Fetched(listOf("a"), START))
    val store = tags(LaggingQueryStore(1.seconds, firstReadTakes = 1.seconds, delegate = rows))
    store.mutate(Add("b")).awaitSucceeded()
    advanceTimeBy(5.seconds)
    rows.edit { it - "b" }
    advanceTimeBy(5.seconds)
    assertShows(listOf("a"))

    seen.clear()
    store.mutate(Add("c")).awaitSucceeded()
    advanceTimeBy(5.seconds)
    assertShows(listOf("a", "c"))
    assertThat(seen.filter { "b" in it.first.orEmpty() }).isEmpty()
    data.assertNoFailures()
  }

  /**
   * The refresh starts after the first change was undone, also on the server, and puts only the
   * second change back. Every read of the row takes a second, so views know of the refresh's write
   * before they have its row. The query holds its value back until then, so this reads the store.
   */
  @Test
  fun `an undone change stays away while a slow fetch lands`() = runTest {
    val rows = QueryStore.inMemory(Fetched(listOf("a"), START))
    val store = tags(LaggingQueryStore(1.seconds, firstReadTakes = 1.seconds, delegate = rows))
    store.mutate(Add("b")).awaitSucceeded()
    rows.edit { it - "b" }
    advanceTimeBy(5.seconds)
    fetch.hold()
    val refresh = query.requestFetch(force = true)
    advanceTimeBy(1.seconds)
    store.mutate(Add("c")).awaitSucceeded()
    rows.edit { it + "z" }
    advanceTimeBy(5.seconds)
    assertShows(listOf("a", "c", "z"))

    val shown = mutableListOf<List<String>?>()
    backgroundScope.launch { store.data.collect { shown += it?.value } }
    advanceTimeBy(5.seconds)
    fetch.release()
    refresh.awaitSucceeded()
    advanceTimeBy(5.seconds)
    assertShows(listOf("a", "c"))
    assertThat(shown.filter { "b" in it.orEmpty() }).isEmpty()
    data.assertNoFailures()
  }

  /** The later change lands while the store's reader still has the row from before the refresh. */
  @Test
  fun `an undone change stays away when a later one lands right after a refresh`() = runTest {
    val rows = QueryStore.inMemory(Fetched(listOf("a"), START))
    val store = tags(LaggingQueryStore(5.seconds, firstReadTakes = 1.seconds, delegate = rows))
    store.mutate(Add("b")).awaitSucceeded()
    rows.edit { it - "b" }
    val shown = mutableListOf<List<String>?>()
    backgroundScope.launch { store.data.collect { shown += it?.value } }
    advanceTimeBy(10.seconds)
    query.requestFetch(force = true)
    runCurrent()
    store.mutate(Add("c")).awaitSucceeded()
    advanceTimeBy(10.seconds)

    assertThat(rows.data.value?.value).isEqualTo(listOf("a", "c"))
    assertShows(listOf("a", "c"))
    assertThat(shown.filter { "b" in it.orEmpty() }).isEmpty()
    data.assertNoFailures()
  }

  /**
   * The read that the landing starts takes three seconds and brings the row from before the edit.
   */
  @Test
  fun `a view never goes back to the row from before an edit`() = runTest {
    val rows = QueryStore.inMemory(Fetched(listOf("a"), START))
    val store = tags(LaggingQueryStore(1.seconds, firstReadTakes = 3.seconds, delegate = rows))
    store.mutate(Add("b")).awaitSucceeded()
    advanceTimeBy(1.seconds)
    rows.edit { it + "z" }
    advanceTimeBy(10.seconds)

    assertShows(listOf("a", "b", "z"))
    val edited = seen.indexOfFirst { "z" in it.first.orEmpty() }
    assertThat(seen.drop(edited).filter { "z" !in it.first.orEmpty() }).isEmpty()
    data.assertNoFailures()
  }

  /**
   * Each commit reads the row at once, and the read that its landing starts takes longer than the
   * next change takes to land.
   */
  @Test
  fun `an edit shows although changes land faster than a view reads the row`() = runTest {
    val rows = QueryStore.inMemory(Fetched(listOf("a"), START))
    val base = LaggingQueryStore(writeReturnsAfter = 100.milliseconds, delegate = rows)
    val store = tags(base)
    for (tag in listOf("b", "c", "d", "e")) {
      base.firstReadTakes = Duration.ZERO
      val change = store.mutate(Add(tag))
      runCurrent()
      base.firstReadTakes = 1.5.seconds
      change.awaitSucceeded()
      if (tag == "b") {
        rows.edit { it + "z" }
      }
      advanceTimeBy(1.seconds)
    }

    assertThat(seen.last().first).isEqualTo(listOf("a", "b", "z", "c", "d", "e"))
    // A tag that showed once stays
    val lost = seen.zipWithNext { (before), (after) -> before.orEmpty() - after.orEmpty().toSet() }
    assertThat(lost.flatten()).isEmpty()
    data.assertNoFailures()
  }

  @Test
  fun `a row that another writer removes stays gone`() = runTest {
    for (key in listOf(Tags, ReplyingTags)) {
      server = listOf("a")
      val base = QueryStore.inMemory(Fetched(listOf("a"), START))
      val store = tags(base, key)
      store.mutate(Add("b")).awaitSucceeded()
      runCurrent()

      base.update { null }
      runCurrent()
      assertShows(null)
      data.assertNoFailures()
    }
  }

  /** The commit's write fails, and its retry finds a row that was fetched after the send. */
  @Test
  fun `a row removed after a commit found a newer fetch stays gone`() = runTest {
    for (key in listOf(Tags, ReplyingTags)) {
      server = listOf("a")
      val rows = QueryStore.inMemory(Fetched(listOf("a"), START))
      val base = FailingWrites(rows)
      val store = tags(base, key)
      base.fail = true
      store.mutate(Add("b")).await()
      runCurrent()
      base.fail = false
      advanceTimeBy(100.milliseconds)
      server = listOf("a", "b")
      query.requestFetch(force = true).awaitSucceeded()
      // The commit runs again a second after it failed
      advanceTimeBy(1.minutes)
      assertShows(listOf("a", "b"))

      rows.update { null }
      runCurrent()
      assertShows(null)
    }
  }

  @Test
  fun `a row that another writer puts back after a landed delete shows`() = runTest {
    val row = Fetched(listOf("a"), START)
    val base = QueryStore.inMemory(row)
    val store = tags(base) { _, _ -> null }
    store.mutate(Add("delete")).awaitSucceeded()
    runCurrent()
    assertShows(null)

    base.update { row }
    runCurrent()
    assertShows(listOf("a"))
    base.update { Fetched(listOf("local"), fetchedAt = null) }
    runCurrent()
    assertShows(listOf("local"))
    data.assertNoFailures()
  }

  /** The edit leaves the row equal to what the collector last read, so the store emits nothing. */
  @Test
  fun `an edit that undoes a change as soon as it lands shows`() = runTest {
    val base = QueryStore.inMemory(Fetched(listOf("a"), START))
    val store = tags(base)
    val landed = backgroundScope.launch { base.data.first { it?.value == listOf("a", "b") } }
    store.mutate(Add("b"))
    landed.join()
    base.edit { it - "b" }
    runCurrent()

    assertThat(base.data.value?.value).isEqualTo(listOf("a"))
    assertShows(listOf("a"))
    data.assertNoFailures()
  }

  /** The store reads its row a second after a change, and reports only a row that differs. */
  @Test
  fun `an edit that undoes a change before a slow reader saw it shows`() = runTest {
    val rows = QueryStore.inMemory(Fetched(listOf("a"), START))
    val base =
      object : QueryStore<List<String>> by rows {
        override val data: Flow<Fetched<List<String>>?> = flow {
          emit(rows.data.value)
          rows.data.collect {
            delay(1.seconds)
            emit(rows.data.value)
          }
        }
          .distinctUntilChanged()
      }
    val store = tags(base)
    store.mutate(Add("b")).awaitSucceeded()
    runCurrent()
    assertShows(listOf("a", "b"))

    rows.edit { it - "b" }
    advanceTimeBy(5.seconds)
    assertShows(listOf("a"))
    data.assertNoFailures()
  }

  @Test
  fun `an edit made before the commit's write returns shows`() = runTest {
    for (key in listOf(Tags, ReplyingTags)) {
      server = listOf("a")
      val base =
        LaggingQueryStore(
          writeReturnsAfter = 1.seconds,
          delegate = QueryStore.inMemory(Fetched(listOf("a"), START)),
        )
      val store = tags(base, key)
      val change = store.mutate(Add("b"))
      advanceTimeBy(500.milliseconds)
      base.delegate.edit { listOf("a", "z") }
      runCurrent()
      change.awaitSucceeded()
      runCurrent()

      assertShows(listOf("a", "z"))
      data.assertNoFailures()
    }
  }

  /** A store that changes what it stores never holds the value that the commit wrote. */
  @Test
  fun `a change shows as the store keeps it once it is in the row`() = runTest {
    for (key in listOf(Tags, ReplyingTags)) {
      server = listOf("a")
      val rows = QueryStore.inMemory(Fetched(listOf("a"), START))
      val store = tags(LowercaseStore(rows), key)
      store.mutate(Add("B")).awaitSucceeded()
      runCurrent()

      assertThat(rows.data.value?.value).isEqualTo(listOf("a", "b"))
      assertShows(listOf("a", "b"))
      data.assertNoFailures()
    }
  }

  @Test
  fun `a fetch by another writer that read the server too early still gets the change back`() =
    runTest {
      val base = QueryStore.inMemory(Fetched(listOf("a"), START))
      val store = tags(base)
      store.mutate(Add("b")).awaitSucceeded()
      runCurrent()

      // Another query fills the same row. Its fetch began before the send.
      base.write(listOf("a", "x"), START + 30.seconds)
      runCurrent()
      assertThat(seen.last().first).isEqualTo(listOf("a", "x", "b"))
      assertThat(store.data.first()?.value).isEqualTo(listOf("a", "x", "b"))
      data.assertNoFailures()
    }

  /** An edit would have kept the row's exact fetch time, so this row comes from another fetch. */
  @Test
  fun `a fetch by another query from the same millisecond still gets the change back`() = runTest {
    val base = QueryStore.inMemory(Fetched(listOf("a"), START))
    val store = tags(base)
    store.mutate(Add("b")).awaitSucceeded()
    runCurrent()

    base.write(listOf("a"), START + 1.nanoseconds)
    runCurrent()
    assertThat(seen.last().first).isEqualTo(listOf("a", "b"))
    assertThat(store.data.first()?.value).isEqualTo(listOf("a", "b"))
    data.assertNoFailures()
  }

  /** The other fetch starts in the millisecond in which the send finished, but after it. */
  @Test
  fun `a fetch by another query from right after the send shows as it is`() = runTest {
    val base = QueryStore.inMemory(Fetched(listOf("a"), START))
    val store = tags(base)
    store.mutate(Add("b")).awaitSucceeded()
    runCurrent()

    // The server removed the change again
    base.write(listOf("a"), data.clock.now() + 1.nanoseconds)
    runCurrent()
    assertShows(listOf("a"))
    data.assertNoFailures()
  }

  /** The row keeps the answer's exact time, so it counts as newer than the other query's fetch. */
  @Test
  fun `a fetch by another query from just before the send never replaces the answer`() = runTest {
    val base = QueryStore.inMemory(Fetched(listOf("a"), START))
    val store = tags(base, ReplyingTags)
    val slow = TestFetch { listOf("a") }
    slow.hold()
    val refresh = data.query(base, Freshness.NeverStale, fetch = slow).requestFetch(force = true)
    runCurrent()
    data.clock.shift(1.nanoseconds)
    store.mutate(Add("b")).awaitSucceeded()
    slow.release()
    refresh.awaitSucceeded()
    runCurrent()

    assertThat(base.data.value?.value).isEqualTo(listOf("a", "B"))
    assertShows(listOf("a", "B"))
    data.assertNoFailures()
  }

  @Test
  fun `an edit while the commit's write is owed keeps the change`() = runTest {
    val rows = QueryStore.inMemory(Fetched(listOf("a"), START))
    val base = FailingWrites(rows)
    val store = tags(base)
    base.fail = true
    store.mutate(Add("b")).await()
    runCurrent()
    assertThat(rows.data.value?.value).isEqualTo(listOf("a"))

    rows.edit { it + "z" }
    runCurrent()
    assertThat(store.data.first()?.value).isEqualTo(listOf("a", "z", "b"))
    base.fail = false
    advanceTimeBy(1.minutes)
    runCurrent()
    assertThat(rows.data.value?.value).isEqualTo(listOf("a", "z", "b"))
    assertShows(listOf("a", "z", "b"))
  }

  /** Changes the row's value and keeps its fetch time, like an update statement on one column. */
  private suspend fun QueryStore<List<String>>.edit(change: (List<String>) -> List<String>) {
    val row = checkNotNull(data.first())
    write(row.copy(value = change(row.value)))
  }

  /** A store that keeps every tag in lower case. */
  private class LowercaseStore(private val rows: QueryStore<List<String>>) :
    QueryStore<List<String>> by rows {
    override suspend fun writeFetched(fetched: Fetched<List<String>>, keepsStored: KeepsStored) {
      rows.writeFetched(fetched.copy(value = fetched.value.map { it.lowercase() }), keepsStored)
    }
  }

  /** A store whose writes throw while [fail] is set, like a full disk. */
  private class FailingWrites<T>(private val rows: QueryStore<T>) : QueryStore<T> {
    var fail = false

    override val data: Flow<Fetched<T>?> = rows.data

    override suspend fun writeFetched(fetched: Fetched<T>, keepsStored: KeepsStored) {
      check(!fail) { "The disk is full" }
      rows.writeFetched(fetched, keepsStored)
    }

    override suspend fun clearFetched(keepsStored: KeepsStored) = rows.clearFetched(keepsStored)

    override suspend fun invalidate() = rows.invalidate()
  }
}

private val START = Instant.fromEpochSeconds(1_700_000_000)

/** The tag list's outbox, whose server only acknowledges. */
private val Tags = OutboxKey<Add>("rowEditTags")

/** The tag list's outbox, whose server answers with the list it holds. */
private val ReplyingTags = OutboxKey.replying<Add, List<String>>("rowEditReplyingTags")
