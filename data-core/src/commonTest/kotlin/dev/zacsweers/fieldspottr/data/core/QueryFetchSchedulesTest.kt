// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import dev.zacsweers.fieldspottr.data.core.testing.QueryConfig
import dev.zacsweers.fieldspottr.data.core.testing.QueryWorld
import dev.zacsweers.fieldspottr.data.core.testing.ScheduleExplorer
import dev.zacsweers.fieldspottr.data.core.testing.StartRow
import dev.zacsweers.fieldspottr.data.core.testing.queryActions
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/**
 * Every order of a few requests, invalidations and saves of one [DataQuery], run on the real query
 * by a [ScheduleExplorer].
 *
 * A [QueryWorld] declares the steps, like "a forced request is made" or "the request in flight
 * answers", and the explorer runs every order of them. After each step, and once a schedule ends,
 * the world checks what [DataQuery] promises, in terms a caller can see. A request that succeeds
 * leaves a value read no earlier than the newest `invalidate()` call before it, and never settles
 * before a save called before it. A value from before an `invalidate()` call is stored already
 * marked stale, and shows as stale while a fetch from after that call runs. A mark never lands on a
 * value newer than every `invalidate()` call. A forced request never cancels a fetch that a queued
 * save waits for. Follow-ups run one at a time in the order of their saves' writes, and nothing
 * else waits for one. At the end every handle has settled and the query is idle.
 *
 * Two worlds have a collector on `stateAutoFetch`, so the first check is the collector's own. An
 * `invalidate()` call alone starts no fetch for a collector, so those worlds make the same checks.
 *
 * Every world runs twice: on the test dispatcher, where resumed work waits for the step to end, and
 * on an eager one, where it runs inside the call that resumed it.
 */
class QueryFetchSchedulesTest {
  @Test
  fun `two requests and a forced one share and take over in every order`() =
    runTest(timeout = 5.minutes) {
      explore(
        QueryConfig(requests = 2, forces = 1, fails = 1),
        "a request joined a check",
        "a forced request took a check over",
      )
    }

  @Test
  fun `a forced request over stale data joins and takes over in every order`() =
    runTest(timeout = 5.minutes) {
      explore(
        QueryConfig(start = StartRow.Stale, requests = 1, forces = 2, invalidates = 1),
        "a forced request took a check over",
        "a forced request joined a forced fetch",
        "a forced fetch was replaced",
        "a value was stored already marked stale",
        "an invalidation skipped its mark",
      )
    }

  @Test
  fun `a check of fresh data fetches only after an invalidation in every order`() =
    runTest(timeout = 5.minutes) {
      explore(
        QueryConfig(start = StartRow.Fresh, requests = 2, forces = 1, invalidates = 1),
        "a check found fresh data",
        "a request joined a check",
        "a forced request took a check over",
      )
    }

  @Test
  fun `forced requests around an invalidation replace and never share across it`() =
    runTest(timeout = 5.minutes) {
      explore(
        QueryConfig(forces = 2, invalidates = 1, changes = 1, fails = 1),
        "a forced request joined a forced fetch",
        "a forced fetch was replaced",
        "a value was stored already marked stale",
      )
    }

  @Test
  fun `three forced requests and two invalidations settle on the newest read`() =
    runTest(timeout = 5.minutes) {
      explore(
        QueryConfig(start = StartRow.Fresh, forces = 3, invalidates = 2),
        "a forced fetch was replaced",
      )
    }

  @Test
  fun `a save between a forced request and an invalidation keeps its turn`() =
    runTest(timeout = 5.minutes) {
      explore(
        QueryConfig(start = StartRow.Fresh, forces = 1, invalidates = 1, saves = 1, writeFails = 1),
        "a value was stored already marked stale",
        "an invalidation skipped its mark",
      )
    }

  @Test
  fun `a request and a save around an invalidation store what the call promised`() =
    runTest(timeout = 5.minutes) {
      explore(
        QueryConfig(requests = 1, invalidates = 1, saves = 1),
        "a value was stored already marked stale",
      )
    }

  @Test
  fun `a forced request never cancels the fetch a queued save waits for`() =
    runTest(timeout = 5.minutes) {
      explore(QueryConfig(forces = 2, saves = 1), "a forced request joined a forced fetch")
    }

  @Test
  fun `follow-ups run one at a time and hold nothing up`() =
    runTest(timeout = 5.minutes) {
      explore(QueryConfig(requests = 1, followed = 2), "a follow-up waited for the one ahead")
    }

  @Test
  fun `a save with a follow-up lets a save and a forced request go on`() =
    runTest(timeout = 5.minutes) {
      explore(QueryConfig(start = StartRow.Stale, forces = 1, saves = 1, followed = 1))
    }

  @Test
  fun `a forced request takes over a check that still reads the store`() =
    runTest(timeout = 5.minutes) {
      explore(
        QueryConfig(
          start = StartRow.Fresh,
          requests = 1,
          forces = 1,
          invalidates = 1,
          holdsReads = true,
        ),
        "a forced request took over a check that read the store",
      )
    }

  @Test
  fun `checks that wait for the store share and are taken over in every order`() =
    runTest(timeout = 5.minutes) {
      explore(
        QueryConfig(start = StartRow.Stale, requests = 2, forces = 1, fails = 1, holdsReads = true),
        "a forced request took over a check that read the store",
        "a request joined a check",
      )
    }

  @Test
  fun `a stopped owner starts no follow-up`() =
    runTest(timeout = 5.minutes) {
      explore(QueryConfig(followed = 2, stops = 1), "a follow-up waited for the one ahead")
    }

  @Test
  fun `a stopped owner settles every request and save`() =
    runTest(timeout = 5.minutes) {
      explore(QueryConfig(requests = 1, forces = 1, saves = 1, stops = 1))
    }

  @Test
  fun `two requests around an invalidation never share across it`() =
    runTest(timeout = 5.minutes) {
      explore(
        QueryConfig(requests = 2, invalidates = 1, fails = 1),
        "a request joined a check",
        "a value was stored already marked stale",
      )
    }

  @Test
  fun `saves with follow-ups that may fail keep their order around a request`() =
    runTest(timeout = 5.minutes) {
      explore(
        QueryConfig(
          start = StartRow.Fresh,
          requests = 1,
          invalidates = 1,
          followed = 2,
          writeFails = 1,
        ),
        "a follow-up waited for the one ahead",
      )
    }

  @Test
  fun `a save keeps its turn while checks wait for the store`() =
    runTest(timeout = 5.minutes) {
      explore(
        QueryConfig(start = StartRow.Stale, requests = 1, forces = 1, saves = 1, holdsReads = true),
        "a forced request took over a check that read the store",
      )
    }

  @Test
  fun `a stopped owner settles a check that still reads the store`() =
    runTest(timeout = 5.minutes) {
      explore(
        QueryConfig(
          start = StartRow.Fresh,
          requests = 1,
          forces = 1,
          invalidates = 1,
          stops = 1,
          holdsReads = true,
        )
      )
    }

  @Test
  fun `one call of each kind with another writer keeps every rule`() =
    runTest(timeout = 5.minutes) {
      explore(
        QueryConfig(requests = 1, forces = 1, invalidates = 1, saves = 1, fails = 1, changes = 1),
        "a forced request took a check over",
        "a value was stored already marked stale",
      )
    }

  @Test
  fun `a collector's check is shared and taken over in every order`() =
    runTest(timeout = 5.minutes) {
      explore(
        QueryConfig(requests = 1, forces = 1, invalidates = 1, collects = true),
        "a forced request took a check over",
        "a value was stored already marked stale",
        "a request was answered by a fetch it didn't start",
      )
    }

  @Test
  fun `a collector's check keeps its turn around a save and an invalidation`() =
    runTest(timeout = 5.minutes) {
      explore(
        QueryConfig(forces = 1, invalidates = 1, saves = 1, writeFails = 1, collects = true),
        "a value was stored already marked stale",
      )
    }

  private fun TestScope.explore(config: QueryConfig, vararg covers: String) {
    for (world in listOf(config, config.eagerly())) {
      val exploration = explorer(world, COVERS.filterKeys { it in covers }).explore()
      try {
        exploration.assertPassed()
      } catch (failure: AssertionError) {
        throw AssertionError("With eager=${world.eager}: ${failure.message}", failure)
      }
    }
  }

  private fun TestScope.explorer(
    config: QueryConfig,
    covers: Map<String, (QueryWorld) -> Boolean> = emptyMap(),
  ): ScheduleExplorer<QueryWorld> =
    ScheduleExplorer(
      test = this,
      actions = queryActions(config),
      afterStep = QueryWorld::checkStep,
      atEnd = QueryWorld::checkEnd,
      covers = covers,
      closeWorld = QueryWorld::close,
    ) { scope ->
      QueryWorld(this, scope, config)
    }

  private companion object {
    val COVERS: Map<String, (QueryWorld) -> Boolean> =
      mapOf(
        "a request joined a check" to { it.requestJoined },
        "a forced request took a check over" to { it.tookOver },
        "a forced request took over a check that read the store" to { it.takenOverWhileReading },
        "a forced request joined a forced fetch" to { it.forceJoined },
        "a forced fetch was replaced" to { it.replacedAForcedFetch },
        "a value was stored already marked stale" to { it.wroteMarked },
        "an invalidation skipped its mark" to { it.markSkipped },
        "a check found fresh data" to { it.checkDidNotFetch },
        "a follow-up waited for the one ahead" to { it.followUpWaited },
        "a request was answered by a fetch it didn't start" to { it.requestRodeAnotherFetch },
      )
  }
}
