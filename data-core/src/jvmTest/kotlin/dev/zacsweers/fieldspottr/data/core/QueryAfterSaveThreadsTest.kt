// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/**
 * The `afterSave` follow-ups of one query on [Dispatchers.Default]. Each round builds a new data
 * scope and query, so a race shows as a round whose follow-ups ran out of order, overlapped, or
 * never settled.
 */
class QueryAfterSaveThreadsTest {
  @Test
  fun `follow-ups run in the order of their store writes on real threads`() = runBlocking {
    repeat(20_000) { round ->
      withRound(round) { data ->
        val query = data.query(QueryStore.inMemory<Int>(), Freshness.NeverStale) { -1 }
        val ran = ConcurrentLinkedQueue<Int>()
        val handles =
          (1..6).map { value ->
            query.save(
              afterSave = {
                yield()
                ran += value
              }
            ) {
              value
            }
          }
        handles.forEach { it.await() }
        assertEquals(listOf(1, 2, 3, 4, 5, 6), ran.toList(), "round $round")
        assertEquals(6, query.data.first()?.value, "round $round")
      }
    }
  }

  /**
   * Four threads each save, and some also refresh. Some saves and some follow-ups fail. Follow-ups
   * never overlap, and once a save went through, the newest follow-up read the stored value, unless
   * a refresh stored its answer after it.
   */
  @Test
  fun `the newest follow-up reads the stored value after mixed work on four threads`() =
    runBlocking {
      repeat(3_000) { round ->
        withRound(round, failuresExpected = true) { data ->
          val query = data.query(QueryStore.inMemory<Int>(), Freshness.NeverStale) { -1 }
          val running = AtomicInteger()
          val most = AtomicInteger()
          val lastRead = AtomicReference<Int?>()
          val followUp: suspend () -> Unit = {
            most.accumulateAndGet(running.incrementAndGet(), ::maxOf)
            val value = query.data.first()?.value
            repeat(Random.nextInt(3)) { yield() }
            lastRead.set(value)
            running.decrementAndGet()
            if (Random.nextInt(10) == 0) {
              error("The follow-up failed")
            }
          }
          val handles =
            (1..4).map { tap ->
              async(Dispatchers.Default) {
                val fails = Random.nextInt(8) == 0
                val save =
                  query.save(afterSave = followUp) {
                    yield()
                    if (fails) {
                      error("The server refused the save")
                    }
                    tap
                  }
                if (Random.nextBoolean()) {
                  query.refresh()
                }
                save
              }
            }
          val states = withTimeout(20_000) { handles.awaitAll().map { it.await() } }
          val saved = states.any { it !is OperationState.Failed || it.cause is AfterSaveException }
          val stored = query.data.first()?.value
          // A refresh stores -1, and it may land after the newest follow-up
          if (saved && stored != -1) {
            assertEquals(stored, lastRead.get(), "round $round")
          }
          assertTrue(most.get() <= 1, "round $round overlapped")
        }
      }
    }

  @Test
  fun `a follow-up may await the save before it on real threads`() = runBlocking {
    repeat(20_000) { round ->
      withRound(round) { data ->
        val query = data.query(QueryStore.inMemory<Int>(), Freshness.NeverStale) { -1 }
        val first = query.save(afterSave = {}) { 1 }
        val second = query.save(afterSave = { first.awaitOrThrow() }) { 2 }
        assertEquals(OperationState.Succeeded, second.await(), "round $round")
      }
    }
  }

  /**
   * Runs [block] over a new data scope on [Dispatchers.Default], then stops the scope. Unless
   * [failuresExpected], the round fails when the data scope reported a failure.
   */
  private suspend fun withRound(
    round: Int,
    failuresExpected: Boolean = false,
    block: suspend (DataScope) -> Unit,
  ) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val failures = ConcurrentLinkedQueue<Throwable>()
    try {
      block(DataScope(scope) { failures += it })
      if (!failuresExpected) {
        assertEquals(emptyList(), failures.toList(), "round $round")
      }
    } finally {
      scope.cancel()
    }
  }
}
