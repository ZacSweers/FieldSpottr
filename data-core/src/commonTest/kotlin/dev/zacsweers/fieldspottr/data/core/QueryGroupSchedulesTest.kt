// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThanOrEqualTo
import assertk.assertions.isLessThanOrEqualTo
import dev.zacsweers.fieldspottr.data.core.testing.CountServer
import dev.zacsweers.fieldspottr.data.core.testing.Counted
import dev.zacsweers.fieldspottr.data.core.testing.Gate
import dev.zacsweers.fieldspottr.data.core.testing.Read
import dev.zacsweers.fieldspottr.data.core.testing.ScheduleAction
import dev.zacsweers.fieldspottr.data.core.testing.ScheduleExplorer
import dev.zacsweers.fieldspottr.data.core.testing.TestDataScope
import dev.zacsweers.fieldspottr.data.core.testing.TestFetch
import dev.zacsweers.fieldspottr.data.core.testing.addCompletion
import dev.zacsweers.fieldspottr.data.core.testing.count
import dev.zacsweers.fieldspottr.data.core.testing.testClock
import dev.zacsweers.fieldspottr.data.core.testing.testDataScopeFactory
import kotlin.test.Test
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Every order of a few refreshes and writes of one [QueryGroup], run on the real engine by a
 * [ScheduleExplorer].
 *
 * [QueryGroupTest] steps through one order per test. Here a test declares the steps, like "the
 * request of query 0 reads the server" or "the write edits the rows", and the explorer runs every
 * order of them. After each step, and once a schedule ends, it checks what [QueryGroup] promises: a
 * stored count never counts a completion twice, a refresh never settles on a value from before a
 * write that had returned, and the group is free at the end.
 *
 * A fake server counts completions. A write raises its count and then adds one to every query's
 * stored count, as an app's row edit does. The server holds every request at two gates: the request
 * reads the count at the first and answers at the second.
 */
class QueryGroupSchedulesTest {
  @Test
  fun `one refresh and one write keep the count in every order`() = runTest {
    explore(queries = 1, refreshes = 1, writes = 1)
  }

  @Test
  fun `two refreshes and one write keep the count in every order`() = runTest {
    explore(queries = 1, refreshes = 2, writes = 1)
  }

  @Test
  fun `one refresh and two writes keep the count in every order`() = runTest {
    explore(queries = 1, refreshes = 1, writes = 2)
  }

  @Test
  fun `two queries and one write keep their counts in every order`() = runTest {
    explore(queries = 2, refreshes = 1, writes = 1)
  }

  private fun TestScope.explore(queries: Int, refreshes: Int, writes: Int) {
    val explorer =
      ScheduleExplorer(
        test = this,
        actions = groupActions(queries),
        afterStep = GroupWorld::checkStep,
        atEnd = GroupWorld::checkEnd,
        covers =
          mapOf(
            "a fetch ran again" to GroupWorld::someFetchRanAgain,
            "a request read the server between a write's commit and its edit" to
              { world ->
                world.readBetweenCommitAndEdit
              },
          ),
      ) { scope ->
        GroupWorld(this, scope, queries, refreshes, writes)
      }
    explorer.explore().assertPassed()
  }
}

/** The steps of a [GroupWorld] with [queries] queries. The Lean model uses the same names. */
internal fun groupActions(queries: Int): List<ScheduleAction<GroupWorld>> = buildList {
  repeat(queries) { query ->
    add(ScheduleAction("refresh$query", { it.canRefresh(query) }, { it.refresh(query) }))
    add(
      ScheduleAction(
        "read$query",
        { it.server.waitingToRead(query) != null },
        { it.read(query) },
      )
    )
    add(
      ScheduleAction(
        "answer$query",
        { it.server.waitingToAnswer(query) != null },
        { world -> world.server.waitingToAnswer(query)?.answer() },
      )
    )
  }
  add(ScheduleAction("write", { it.writes.size < it.maxWrites }, { it.write() }))
  add(
    ScheduleAction(
      "commit",
      { world -> world.writes.any { it.commit.waiting } },
      { world -> world.writes.first { it.commit.waiting }.commit.open() },
    )
  )
  add(
    ScheduleAction(
      "edit",
      { world -> world.writes.any { it.edit.waiting } },
      { world -> world.writes.first { it.edit.waiting }.edit.open() },
    )
  )
}

/**
 * One group with [queryCount] count queries over a [CountServer], and the refreshes and writes a
 * schedule has started. Each query may refresh [maxRefreshes] times, one request at a time, and the
 * group may write [maxWrites] times.
 */
internal class GroupWorld(
  private val test: TestScope,
  scope: CoroutineScope,
  queryCount: Int,
  private val maxRefreshes: Int,
  val maxWrites: Int,
) {
  val server = CountServer().apply { holdEvery = Read.OnRelease }
  val data: TestDataScope =
    test.testDataScopeFactory(clock = test.testClock(START)).create(scope, emptySet())
  private val group = data.newQueryGroup()
  val rows = List(queryCount) { QueryStore.inMemory(Fetched(Counted(0, 0), START)) }
  val fetches = List(queryCount) { query -> TestFetch { server.respond(query) } }
  private val queries =
    List(queryCount) { query ->
      data.query(rows[query], Freshness.staleAfter(1.hours), group = group, fetch = fetches[query])
    }
  val refreshes = List(queryCount) { ArrayList<Refresh>() }
  val writes = ArrayList<Write>()

  /** Whether some request read the server after a write's server call and before its row edit. */
  var readBetweenCommitAndEdit = false
    private set

  /** A refresh call: its handle, and the newest server version a write had returned by then. */
  class Refresh(val handle: Operation, val newestWrite: Int) {
    var checked = false
  }

  /** A write call. Its block parks at [commit] before the server call and at [edit] after it. */
  class Write {
    val commit = Gate()
    val edit = Gate()

    /** The server's version after this write's server call, or -1 before it. */
    var version = -1
    lateinit var handle: Operation
  }

  /** A query takes one request at a time here, so a refresh never shares or replaces another. */
  fun canRefresh(query: Int): Boolean =
    refreshes[query].size < maxRefreshes &&
      refreshes[query].all { it.handle.state.value is OperationState.Terminal }

  fun refresh(query: Int) {
    val newestWrite =
      writes.filter { it.handle.state.value == OperationState.Succeeded }.maxOfOrNull { it.version }
        ?: -1
    refreshes[query] += Refresh(queries[query].refresh(), newestWrite)
  }

  fun read(query: Int) {
    if (writes.any { it.edit.waiting }) {
      readBetweenCommitAndEdit = true
    }
    server.waitingToRead(query)?.read()
  }

  fun write() {
    val write = Write()
    write.handle =
      data.write(group) {
        write.commit.pass()
        server.complete()
        write.version = server.version
        write.edit.pass()
        rows.forEach { it.addCompletion() }
      }
    writes += write
  }

  fun someFetchRanAgain(): Boolean =
    fetches.indices.any { fetches[it].callCount > refreshes[it].size }

  /** What must hold after every step. */
  fun checkStep() {
    data.assertNoFailures()
    rows.forEachIndexed { query, stored ->
      // A count above the server's holds a completion twice
      assertThat(stored.count() ?: 0, "the stored count of query $query")
        .isLessThanOrEqualTo(server.count)
      for (refresh in refreshes[query]) {
        if (!refresh.checked && refresh.handle.state.value == OperationState.Succeeded) {
          refresh.checked = true
          assertThat(stored.data.value?.value?.version ?: -1, "the version query $query settled on")
            .isGreaterThanOrEqualTo(refresh.newestWrite)
        }
      }
    }
  }

  /** What must hold once no step is left: everything settled, every count right, the group free. */
  fun checkEnd() {
    checkStep()
    writes.forEachIndexed { index, write ->
      assertThat(write.handle.state.value, "write $index").isEqualTo(OperationState.Succeeded)
    }
    rows.forEachIndexed { query, stored ->
      refreshes[query].forEachIndexed { index, refresh ->
        assertThat(refresh.handle.state.value, "refresh $index of query $query")
          .isEqualTo(OperationState.Succeeded)
      }
      assertThat(stored.count(), "the stored count of query $query").isEqualTo(server.count)
    }
    // Nothing holds the group: one more write and one more refresh go through
    server.holdEvery = null
    val write = data.write(group) {}
    val refresh = queries[0].refresh()
    test.runCurrent()
    assertThat(write.state.value, "a last write").isEqualTo(OperationState.Succeeded)
    assertThat(refresh.state.value, "a last refresh").isEqualTo(OperationState.Succeeded)
  }

  private companion object {
    val START: Instant = Instant.parse("2026-06-10T12:00:00Z")
  }
}
