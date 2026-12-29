// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import dev.zacsweers.fieldspottr.data.core.FetchStatus.Idle
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.yield

/**
 * The writes, saves and fetches of one [QueryGroup], in any order of their threads. Each race's
 * server is a counter that starts at 0. A write or a save raises it once, and a fetch returns the
 * count it read, so a stored count also tells which server state it came from.
 */
@OptIn(ExperimentalAtomicApi::class)
class QueryGroupRaceTest {
  @Test
  fun `a refresh after a write never settles on an older refresh from before the write`() =
    raceTest {
      val failures = TestFailures()
      val data = DataScope.Factory(onFailure = failures, clock = clock).create(scope)
      val group = data.newQueryGroup()
      val server = AtomicInt(0)
      val rows = QueryStore.inMemory<Int>()
      val query = data.query(rows, Freshness.NeverStale, group = group) { server.load() }

      val older = actor { query.refresh() }
      // The write edits no rows, so only an answer from after it can store its count
      val afterWrite = actor {
        val write =
          data.write(group) {
            val _ = server.incrementAndFetch()
          }
        write to query.refresh()
      }

      after {
        val (write, refresh) = afterWrite.result
        listOf(older.result, write, refresh).forEach {
          assertThat(it.state.value).isEqualTo(OperationState.Succeeded)
        }
        assertThat(rows.data.value?.value).isEqualTo(1)
        assertThat(query.status.value).isEqualTo(Idle)
        failures.assertNone()
      }
    }

  @Test
  fun `a refresh after a write never settles on a takeover from before the write`() = raceTest {
    val failures = TestFailures()
    val data = DataScope.Factory(onFailure = failures, clock = clock).create(scope)
    val group = data.newQueryGroup()
    val server = AtomicInt(0)
    val rows = QueryStore.inMemory<Int>()
    // Holds the check's request, so the refresh after it finds a check to take over
    val takenOver = CompletableDeferred<Unit>()
    val query =
      data.query(rows, Freshness.NeverStale, group = group) {
        val answer = server.load()
        takenOver.await()
        answer
      }

    val takeover = actor {
      val check = query.fetchIfStale()
      val refresh = query.refresh()
      val _ = takenOver.complete(Unit)
      listOf(check, refresh)
    }
    val afterWrite = actor {
      val write =
        data.write(group) {
          val _ = server.incrementAndFetch()
        }
      listOf(write, query.refresh())
    }

    after {
      (takeover.result + afterWrite.result).forEach {
        assertThat(it.state.value).isEqualTo(OperationState.Succeeded)
      }
      assertThat(rows.data.value?.value).isEqualTo(1)
      assertThat(query.status.value).isEqualTo(Idle)
      failures.assertNone()
    }
  }

  @Test
  fun `an edit that a save makes to another query beside its refresh counts once`() = raceTest {
    val failures = TestFailures()
    val data = DataScope.Factory(onFailure = failures, clock = clock).create(scope)
    val group = data.newQueryGroup()
    val server = AtomicInt(0)
    val rows = QueryStore.inMemory(Fetched(0, clock.now()))
    val counts = data.query(rows, Freshness.NeverStale, group = group) { server.load() }
    val tasks =
      data.query(QueryStore.inMemory<String>(), Freshness.NeverStale, group = group) { TASK }

    val refresh = actor { counts.refresh() }
    val save = actor {
      tasks.save {
        val _ = server.incrementAndFetch()
        rows.update { it?.copy(value = it.value + 1) }
        TASK
      }
    }

    after {
      assertThat(refresh.result.state.value).isEqualTo(OperationState.Succeeded)
      assertThat(save.result.state.value).isEqualTo(OperationState.Succeeded)
      assertThat(rows.data.value?.value).isEqualTo(server.load())
      assertThat(counts.status.value).isEqualTo(Idle)
      failures.assertNone()
    }
  }

  // Lincheck 4.0 can't rewrite the command that marks a query stale after a failed save, so the
  // checker would try no thread switch inside it. This one runs as rounds everywhere.
  @Test
  fun `a failed save beside a refresh of another query never leaves its old count as fresh`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val data = DataScope.Factory(onFailure = failures, clock = clock).create(scope)
      val group = data.newQueryGroup()
      val server = AtomicInt(0)
      val rows = QueryStore.inMemory(Fetched(0, clock.now()))
      val counts =
        data.query(rows, Freshness.NeverStale, group = group) {
          val answer = server.load()
          yield()
          answer
        }
      val tasks =
        data.query(QueryStore.inMemory<String>(), Freshness.NeverStale, group = group) { TASK }

      val refresh = actor { counts.refresh() }
      val save = actor {
        tasks.save {
          val _ = server.incrementAndFetch()
          throw SaveFailure()
        }
      }

      after {
        assertThat(refresh.result.state.value).isEqualTo(OperationState.Succeeded)
        assertThat(save.result.state.value).isInstanceOf<OperationState.Failed>()
        failures.assertSingle<SaveFailure>()
        val stored = rows.data.value
        if (stored?.value != server.load()) {
          assertThat(stored?.invalidated).isNotNull().isTrue()
        }

        // So the next check asks the server again
        val check = counts.fetchIfStale()
        idle()
        assertThat(check.state.value).isEqualTo(OperationState.Succeeded)
        assertThat(rows.data.value?.value).isEqualTo(server.load())
        assertThat(counts.status.value).isEqualTo(Idle)
        failures.assertSingle<SaveFailure>()
      }
    }

  private class SaveFailure : Exception("The save failed")

  private companion object {
    const val TASK = "task"
  }
}
