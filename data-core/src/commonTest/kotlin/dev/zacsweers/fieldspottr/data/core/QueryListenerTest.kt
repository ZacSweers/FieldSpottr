// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import dev.zacsweers.fieldspottr.data.core.impl.keysHeld
import dev.zacsweers.fieldspottr.data.core.testing.RecordingEventListeners
import dev.zacsweers.fieldspottr.data.core.testing.TestDataScope
import dev.zacsweers.fieldspottr.data.core.testing.TestFetch
import dev.zacsweers.fieldspottr.data.core.testing.TestKeyedFetch
import dev.zacsweers.fieldspottr.data.core.testing.assertSucceeded
import dev.zacsweers.fieldspottr.data.core.testing.awaitSucceeded
import dev.zacsweers.fieldspottr.data.core.testing.testClock
import dev.zacsweers.fieldspottr.data.core.testing.testDataScope
import dev.zacsweers.fieldspottr.data.core.testing.testDataScopeFactory
import kotlin.test.Test
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** What a [QueryListener] hears from a query's commands and fetches. */
class QueryListenerTest {
  private val listeners = RecordingEventListeners()
  private val fetch = TestFetch { "new" }
  private lateinit var data: TestDataScope

  private fun TestScope.query(
    store: QueryStore<String> = QueryStore.inMemory(Fetched("cached", START)),
    fetchRetry: RetryPolicy = RetryPolicy.exponential(initial = 1.seconds, max = 1.minutes),
  ): DataQuery<String> {
    data = testDataScope(clock = testClock(START), fetchRetry = fetchRetry)
    return data.query(
      store,
      Freshness.staleAfter(1.hours),
      listener = listeners.query("notes"),
      fetch = fetch,
    )
  }

  private val heard: List<String>
    get() = listeners.of("query notes")

  /** Collects [query] until its work so far is done, then stops. */
  private fun TestScope.collectOnce(query: DataQuery<String>) {
    val collector = backgroundScope.launch { query.dataAutoFetch.collect {} }
    runCurrent()
    collector.cancel()
  }

  @Test
  fun `a collector of stale data reports its check and the fetch it ran`() = runTest {
    val query = query(QueryStore.inMemory())

    collectOnce(query)

    assertThat(heard).containsExactly("queued", "start", "fetch", "fetched Stored", "end Succeeded")
  }

  @Test
  fun `a failed collector fetch reports its hold-off`() = runTest {
    val query = query(QueryStore.inMemory())
    fetch.respond = { error("offline") }

    collectOnce(query)

    assertThat(heard)
      .containsExactly(
        "queued",
        "start",
        "fetch",
        "fetched Failed",
        "hold off until ${START + 1.seconds}",
        "end Failed",
      )
    data.fetchFailures.take()
  }

  @Test
  fun `a failure the policy declines reports a hold-off with no end`() = runTest {
    val query =
      query(QueryStore.inMemory(), fetchRetry = RetryPolicy(maxAttempts = 1) { 1.seconds })
    fetch.respond = { error("offline") }

    collectOnce(query)

    assertThat(heard.filter { it.startsWith("hold off") }).containsExactly("hold off until null")
    data.fetchFailures.take()
  }

  @Test
  fun `a forced request that takes over a check reports the superseded fetch and its own`() =
    runTest {
      val query = query(QueryStore.inMemory())
      fetch.hold()
      val check = query.fetchIfStale()
      runCurrent()

      val forced = query.refresh()
      runCurrent()
      fetch.release()
      runCurrent()

      // The forced request joined the check, so it added no command
      assertThat(forced).isEqualTo(check)
      assertThat(heard)
        .containsExactly(
          "queued",
          "start",
          "fetch",
          "fetched Superseded",
          "fetch forced",
          "fetched Stored",
          "end Succeeded",
        )
    }

  @Test
  fun `a replaced forced fetch ends cancelled while its handle follows the replacement`() =
    runTest {
      val query = query()
      fetch.hold()
      val first = query.invalidateAndRefresh()
      runCurrent()

      query.invalidateAndRefresh()
      runCurrent()
      fetch.release()
      runCurrent()

      first.assertSucceeded()
      // Each invalidation is a command of its own, which ends before the fetch after it
      assertThat(heard.filter { it.startsWith("fetch") || it.startsWith("end") })
        .containsExactly(
          "end Succeeded",
          "fetch forced",
          "fetched Superseded",
          "end Cancelled",
          "end Succeeded",
          "fetch forced",
          "fetched Stored",
          "end Succeeded",
        )
    }

  @Test
  fun `a fetch stopped with its owner reports cancelled`() = runTest {
    val owner =
      CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
    val query =
      testDataScopeFactory(clock = testClock(START))
        .create(owner)
        .query(
          QueryStore.inMemory(Fetched("cached", START)),
          Freshness.staleAfter(1.hours),
          listener = listeners.query("notes"),
          fetch = fetch,
        )
    fetch.hold()
    query.refresh()
    runCurrent()

    owner.cancel()
    runCurrent()

    assertThat(heard)
      .containsExactly("queued", "start", "fetch forced", "fetched Cancelled", "end Cancelled")
  }

  @Test
  fun `a forced fetch that cancels its own coroutine reports cancelled`() = runTest {
    fetch.respond = {
      currentCoroutineContext().cancel()
      "unused"
    }

    val handle = query().refresh()
    runCurrent()

    assertThat(handle.state.value).isEqualTo(OperationState.Cancelled)
    assertThat(heard)
      .containsExactly("queued", "start", "fetch forced", "fetched Cancelled", "end Cancelled")
  }

  @Test
  fun `a check whose fetch cancels its own coroutine reports cancelled`() = runTest {
    fetch.respond = {
      currentCoroutineContext().cancel()
      "unused"
    }

    query(QueryStore.inMemory()).fetchIfStale()
    runCurrent()

    assertThat(heard.filter { it.startsWith("fetched") }).containsExactly("fetched Cancelled")
    // The fetch runs in a child of the check's command, so the command stays active and fails
    data.actionFailures.take()
  }

  @Test
  fun `a fetch whose store keeps a newer value reports it stored`() = runTest {
    val store = QueryStore.inMemory(Fetched("cached", START))
    val query = query(store)
    fetch.hold()
    query.refresh()
    runCurrent()

    // Another writer stores a newer value while the fetch is out
    data.clock.shift(1.minutes)
    store.write("pushed", START + 1.minutes)
    fetch.release()
    runCurrent()

    assertThat(heard.filter { it.startsWith("fetched") }).containsExactly("fetched Stored")
    assertThat(store.data.value).isEqualTo(Fetched("pushed", START + 1.minutes))
  }

  @Test
  fun `a keyed set builds a listener for each key and again after it drops the key`() = runTest {
    val built = mutableListOf<String>()
    val values =
      testDataScope(clock = testClock(START))
        .keyed(
          store = QueryStore.inMemoryByKey<String, String>(),
          freshness = Freshness.staleAfter(1.hours),
          listener = { key ->
            built += key
            listeners.query("notes", key)
          },
          fetch = TestKeyedFetch<String, String> { key -> key },
        )

    values.refresh("a").awaitSucceeded()
    values.refresh("b").awaitSucceeded()
    runCurrent()
    // Both queries dropped once their work settled, so a's next request builds a new one
    assertThat(values.keysHeld).isEqualTo(0)
    values.refresh("a").awaitSucceeded()

    assertThat(built).containsExactly("a", "b", "a")
    assertThat(listeners.all.map { it.part }.distinct())
      .containsExactly("query notes a", "query notes b")
    assertThat(listeners.of("query notes b").filter { it.startsWith("fetched") })
      .containsExactly("fetched Stored")
  }

  private companion object {
    val START: Instant = Instant.parse("2026-06-10T12:00:00Z")
  }
}
