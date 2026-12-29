// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isTrue
import dev.zacsweers.fieldspottr.data.core.testing.GroupConfig
import dev.zacsweers.fieldspottr.data.core.testing.GroupWorld
import dev.zacsweers.fieldspottr.data.core.testing.ScheduleExplorer
import dev.zacsweers.fieldspottr.data.core.testing.groupActions
import kotlin.test.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Every order of a few refreshes, writes and saves of one [QueryGroup], run on the real engine by a
 * [ScheduleExplorer].
 *
 * [QueryGroupTest] steps through one order per test. Here a [GroupWorld] declares the steps, like
 * "the request of query 0 reads the server" or "the write edits the rows", and the explorer runs
 * every order of them. After each step, and once a schedule ends, the world checks what
 * [QueryGroup] promises: a stored count never counts a completion twice, a refresh never settles on
 * a value from before a write that had returned, a refresh settles after the writes called before
 * it, a save reaches the server after the writes called before it, pending work never waits for
 * nothing, and at the end every count is right and the group is free.
 *
 * In most worlds a query has one refresh in flight at a time. Three worlds set
 * [GroupConfig.shares], so a second refresh shares the request in flight or replaces it.
 */
class QueryGroupSchedulesTest {
  @Test
  fun `one refresh and one write keep the count in every order`() = runTest {
    explore(GroupConfig(), "a fetch ran again", "a request read between a commit and its edit")
  }

  @Test
  fun `two refreshes and one write keep the count in every order`() = runTest {
    explore(GroupConfig(refreshes = 2), "a fetch ran again")
  }

  @Test
  fun `one refresh and two writes keep the count in every order`() = runTest {
    explore(GroupConfig(writes = 2), "a fetch ran again")
  }

  @Test
  fun `two queries and one write keep their counts in every order`() = runTest {
    explore(GroupConfig(queries = 2), "a fetch ran again")
  }

  @Test
  fun `a save and a write keep the count in every order`() = runTest {
    explore(GroupConfig(saves = 1), "a fetch ran again")
  }

  @Test
  fun `a save and two writes reach the server in call order in every order`() = runTest {
    explore(
      GroupConfig(refreshes = 0, writes = 2, saves = 1),
      "a save let a write called before it go first",
    )
  }

  @Test
  fun `a save of one query and a refresh of another keep their counts in every order`() = runTest {
    explore(GroupConfig(queries = 2, writes = 0, saves = 1), "a fetch ran again")
  }

  @Test
  fun `a write that fails leaves the count to the next fetch in every order`() = runTest {
    explore(GroupConfig(failures = 1), "a write failed", "a fetch ran again")
  }

  @Test
  fun `a write that waits for requests keeps the count in every order`() = runTest {
    explore(GroupConfig(waits = true), "a wait ran out", "a write waited and a request stored")
  }

  /** The world's timeout step stands for the engine's own limit, to the millisecond. */
  @Test
  fun `the timeout step is the wait for requests running out`() = runTest {
    val world = explorer(GroupConfig(waits = true)).replay("refresh0", "write")
    val waiting = world.observe() to world.enabled()
    assertThat(world.enabled()).containsExactly("read0", "timeout")
    advanceTimeBy(GroupWorld.WAIT - 1.milliseconds)
    runCurrent()
    assertThat(world.observe() to world.enabled()).isEqualTo(waiting)
    advanceTimeBy(1.milliseconds)
    runCurrent()

    assertThat(world.enabled()).containsExactly("read0", "commit")
  }

  // The schedules of `QueryGroupRegressions.lean`. Each breaks a design that was dropped, and the
  // engine has to do with it what the Lean model of the engine's design does.

  @Test
  fun `a fetch asks again when a write ran during its request`() = runTest {
    val world =
      explorer(GroupConfig()).replay("refresh0", "read0", "write", "commit", "edit", "answer0")

    assertThat(world.enabled()).containsExactly("read0")
  }

  @Test
  fun `a write waits for a store call in progress`() = runTest {
    val world = explorer(GroupConfig()).replay("refresh0", "read0", "answer0", "write")

    assertThat(world.enabled()).containsExactly("store0")
  }

  @Test
  fun `an answer waits for a write that holds the lock`() = runTest {
    val world = explorer(GroupConfig()).replay("refresh0", "write", "commit", "read0", "answer0")

    assertThat(world.enabled()).containsExactly("edit")
  }

  @Test
  fun `a fetch waits for both writes called before it`() = runTest {
    val world =
      explorer(GroupConfig(writes = 2)).replay("write", "write", "refresh0", "commit", "edit")

    assertThat(world.enabled()).containsExactly("commit")
  }

  @Test
  fun `a save waits for both writes called before it`() = runTest {
    val world =
      explorer(GroupConfig(refreshes = 0, writes = 2, saves = 1))
        .replay("write", "write", "save0", "commit", "edit")

    assertThat(world.enabled()).containsExactly("commit")
  }

  @Test
  fun `a fetch goes on while a save waits behind it`() = runTest {
    val world =
      explorer(GroupConfig(saves = 1))
        .replay("refresh0", "read0", "write", "save0", "commit", "edit", "answer0")

    assertThat(world.enabled()).containsExactly("read0")
  }

  @Test
  fun `a second refresh shares a request only when no write is pending`() = runTest {
    explore(
      GroupConfig(refreshes = 2, shares = true),
      "a refresh shared a request in flight",
      "a refresh replaced a request in flight",
      "a fetch ran again",
    )
  }

  @Test
  fun `a second refresh replaces a request that a write waits for`() = runTest {
    explore(
      GroupConfig(refreshes = 2, waits = true, shares = true),
      "a refresh shared a request in flight",
      "a refresh replaced a request in flight",
      "a wait ran out",
    )
  }

  @Test
  fun `a second refresh around two writes shares only when none is pending`() = runTest {
    explore(
      GroupConfig(refreshes = 2, writes = 2, shares = true),
      "a refresh shared a request in flight",
      "a refresh replaced a request in flight",
      "a fetch ran again",
    )
  }

  // The schedule of `refreshBehindAQueuedWrite` in QueryGroupRegressions.lean
  @Test
  fun `a refresh replaces a request that a write queued behind`() = runTest {
    val config = GroupConfig(refreshes = 2, shares = true)
    val world = explorer(config).replay("refresh0", "read0", "answer0", "write", "refresh0")
    assertThat(world.replacedARequest).isTrue()
    // The first fetch's store call never lands, and the new fetch waits for the write
    assertThat(world.enabled()).containsExactly("commit")
  }

  @Test
  fun `a refresh shares a request when no write is pending`() = runTest {
    val config = GroupConfig(refreshes = 2, shares = true)
    val world = explorer(config).replay("refresh0", "read0", "refresh0", "answer0", "store0")
    assertThat(world.sharedARequest).isTrue()
    assertThat(world.observe()).isEqualTo("0.0 q0=0.0/1/ss=/ w=")
  }

  /**
   * Query 1's request waits for query 0, whose refresh waits for the write, which waits for query
   * 1's request. Only the limit on the write's wait ends that.
   */
  @Test
  fun `a write stops waiting for a request that waits behind it`() = runTest {
    val config = GroupConfig(queries = 2, waits = true, needs = true)
    val world = explorer(config).replay("refresh1", "write", "refresh0")
    assertThat(world.enabled()).containsExactly("timeout")

    val after = explorer(config).replay("refresh1", "write", "refresh0", "timeout")
    assertThat(after.enabled()).containsExactly("commit")
  }

  private fun TestScope.explore(config: GroupConfig, vararg covers: String) {
    explorer(config, COVERS.filterKeys { it in covers }).explore().assertPassed()
  }

  private fun TestScope.explorer(
    config: GroupConfig,
    covers: Map<String, (GroupWorld) -> Boolean> = emptyMap(),
  ): ScheduleExplorer<GroupWorld> =
    ScheduleExplorer(
      test = this,
      actions = groupActions(config),
      afterStep = GroupWorld::checkStep,
      atEnd = GroupWorld::checkEnd,
      covers = covers,
    ) { scope ->
      GroupWorld(this, scope, config)
    }

  private companion object {
    /** States a test can ask its schedules to reach, so its steps are known to get there. */
    val COVERS: Map<String, (GroupWorld) -> Boolean> =
      mapOf(
        "a fetch ran again" to GroupWorld::someFetchRanAgain,
        "a request read between a commit and its edit" to { it.readBetweenCommitAndEdit },
        // One earlier write has finished and the next one has the lock, so the lock was free in
        // between and the save didn't take it
        "a save let a write called before it go first" to
          { world ->
            world.saves.flatten().any { save ->
              !save.commit.waiting &&
                save.version == -1 &&
                save.earlier.any { it.finished } &&
                save.earlier.any { it.commit.waiting }
            }
          },
        "a write failed" to { world -> world.writes.any { it.fails && it.finished } },
        "a wait ran out" to { it.timeouts > 0 },
        "a refresh shared a request in flight" to { it.sharedARequest },
        "a refresh replaced a request in flight" to { it.replacedARequest },
        // The write was seen waiting for the request. No limit ran out and no fetch ran again, so
        // the request stored its answer before the write started.
        "a write waited and a request stored" to
          { world ->
            world.waitedForARequest &&
              world.timeouts == 0 &&
              world.writes.any { it.finished } &&
              !world.someFetchRanAgain()
          },
      )
  }
}
