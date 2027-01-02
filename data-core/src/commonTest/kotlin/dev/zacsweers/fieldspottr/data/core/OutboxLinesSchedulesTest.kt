// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import dev.zacsweers.fieldspottr.data.core.testing.EntrySpec
import dev.zacsweers.fieldspottr.data.core.testing.OutboxConfig
import dev.zacsweers.fieldspottr.data.core.testing.OutboxWorld
import dev.zacsweers.fieldspottr.data.core.testing.ScheduleExplorer
import dev.zacsweers.fieldspottr.data.core.testing.outboxActions
import kotlin.test.Test
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/**
 * Every order of a few enqueues, sends, discards, network drops and restarts of one outbox, run on
 * the real engine by a [ScheduleExplorer].
 *
 * An [OutboxWorld] declares the steps, like "the insert of entry 1 stores its row" or "the drain of
 * line 0 goes on with the head it read". After each step, and once a schedule ends, the world
 * checks what the outbox promises about its lines: an entry is delivered or reverted, once. A line
 * has one send in flight and first sends its entries in the order they were enqueued. An entry that
 * supersedes discards the waiting one before it. A reject key has one holder. A waiting entry
 * always has a step that moves it, and at the end the outbox holds nothing.
 *
 * Sends never fail here, so retries and backoff stay with [OutboxTest]. Orders that only real
 * threads produce stay with [OutboxSupersedeThreadsTest] and [OutboxRejectKeyThreadsTest].
 */
class OutboxLinesSchedulesTest {
  @Test
  fun `three superseding entries and a discard end sent or reverted in every order`() = runTest {
    explore(
      OutboxConfig(listOf(SUPERSEDING, SUPERSEDING, SUPERSEDING), discards = 1),
      "an entry was superseded",
      "an entry in flight outlived a newer one",
      "the caller discarded an entry",
    )
  }

  @Test
  fun `superseding entries behind a drain that read an empty line hold in every order`() = runTest {
    explore(
      OutboxConfig(listOf(KEYED, SUPERSEDING, SUPERSEDING), drops = 1),
      "an entry was superseded",
      "a drain held an empty read beside a waiting row",
      "the network dropped with an entry waiting",
    )
  }

  @Test
  fun `superseding entries enqueued offline send only the newest in every order`() = runTest {
    explore(
      OutboxConfig(listOf(SUPERSEDING, SUPERSEDING), discards = 1, online = false),
      "an entry was superseded",
      "the caller discarded an entry",
      "a line kept its superseding entry while offline",
    )
  }

  @Test
  fun `a keyed entry between two superseding ones keeps both in every order`() = runTest {
    explore(
      OutboxConfig(listOf(SUPERSEDING, KEYED, SUPERSEDING), online = false),
      "a superseding entry waited beside a newer one past a keyed entry",
    )
  }

  @Test
  fun `a reject key has one holder across two lines in every order`() = runTest {
    explore(
      OutboxConfig(
        listOf(
          EntrySpec(line = 0, rejectKey = "r0"),
          EntrySpec(line = 1, rejectKey = "r0"),
          EntrySpec(line = 1, rejectKey = "r0"),
        )
      ),
      "a call was rejected while the holder's call was in flight",
      "a call was rejected for a stored row",
      "a call was accepted after the holder was sent",
    )
  }

  @Test
  fun `a new owner sends what the last one left in every order`() = runTest {
    explore(
      OutboxConfig(listOf(SUPERSEDING, SUPERSEDING), drops = 1, restarts = 1),
      "a send was cut off and sent again",
      "an entry from the last owner waited beside a newer one",
    )
  }

  @Test
  fun `two lines send side by side and each in its order in every order`() = runTest {
    explore(
      OutboxConfig(listOf(KEYED, KEYED, EntrySpec(line = 1))),
      "two lines had a send in flight together",
      "an entry waited behind a send on its line",
    )
  }

  // The schedules of `OutboxLinesRegressions.lean`. Each breaks a design that was dropped, and the
  // engine has to do with it what the Lean model of the engine's design does.

  /**
   * A drain reads an empty line and holds that read. Entry 1 is stored meanwhile, the network
   * drops, and the drain goes on. Entry 2 must still find entry 1 to supersede.
   */
  @Test
  fun `an entry stored while a drain holds an empty read is still superseded`() = runTest {
    val config = OutboxConfig(listOf(KEYED, SUPERSEDING, SUPERSEDING), drops = 1)
    val world =
      explorer(config)
        .replay(
          "enqueue0",
          "insert0",
          "send0",
          "enqueue1",
          "insert1",
          "drop",
          "head0",
          "enqueue2",
          "insert2",
        )

    assertThat(world.statusOf(1)).isEqualTo(OutboxStatus.Discarded)
    assertThat(world.keysSuperseding).isEqualTo(1)
  }

  /** The holder's row isn't stored yet, so only the call in flight can reject the second call. */
  @Test
  fun `a call is rejected while the holder of its reject key waits for its insert`() = runTest {
    val config =
      OutboxConfig(
        listOf(EntrySpec(line = 0, rejectKey = "r0"), EntrySpec(line = 1, rejectKey = "r0"))
      )
    val world = explorer(config).replay("enqueue0", "enqueue1")

    assertThat(world.rejected(1)).isEqualTo(true)
    assertThat(world.rejectedAtCall).isEqualTo(setOf(1))
    assertThat(world.enabled()).containsExactly("insert0")
  }

  /**
   * Entry 2 waits for its line behind entry 1. At its turn the row of entry 0 holds its reject key,
   * so it's rejected. Its call ends at once, and entry 3 behind it must reach its insert.
   */
  @Test
  fun `a call behind a rejected one takes its turn`() = runTest {
    val holder = EntrySpec(rejectKey = "r0")
    val config = OutboxConfig(listOf(holder, KEYED, holder, KEYED))
    val world =
      explorer(config).replay("enqueue0", "insert0", "enqueue1", "enqueue2", "enqueue3", "insert1")

    assertThat(world.rejected(2)).isEqualTo(true)
    assertThat(world.rejectedAtCall).isEqualTo(emptySet())
    assertThat(world.enabled()).isEqualTo(listOf("send0", "insert3"))
  }

  /**
   * The drain reads entry 1 as the next head and holds that read. The caller discards entry 1, and
   * the drain must not send it.
   */
  @Test
  fun `a drain skips an entry that was discarded while it held its read`() = runTest {
    val config = OutboxConfig(listOf(KEYED, KEYED), discards = 1)
    val world =
      explorer(config)
        .replay("enqueue0", "insert0", "enqueue1", "insert1", "send0", "discard1", "head0")

    assertThat(world.enabled()).isEqualTo(emptyList())
    assertThat(world.attempts[1]).isEqualTo(0)
    assertThat(world.reverted[1]).isEqualTo(1)
  }

  /**
   * An insert parks inside the outbox's non-cancellable block, where the cancel of a schedule's
   * scope can't reach it. The world opens the gate, so the coroutine doesn't stay for the whole
   * test.
   */
  @Test
  fun `a schedule that ends with an insert in flight leaves no coroutine parked`() = runTest {
    val run = explorer(OutboxConfig(listOf(KEYED))).start()
    run.take("enqueue0")
    assertThat(run.world.insertWaits(0)).isEqualTo(true)

    run.close()

    assertThat(run.world.insertWaits(0)).isEqualTo(false)
  }

  private fun TestScope.explore(config: OutboxConfig, vararg covers: String) {
    explorer(config, covers.associateWith { COVERS.getValue(it) }).explore().assertPassed()
  }

  private fun TestScope.explorer(
    config: OutboxConfig,
    covers: Map<String, (OutboxWorld) -> Boolean> = emptyMap(),
  ): ScheduleExplorer<OutboxWorld> =
    ScheduleExplorer(
      test = this,
      actions = outboxActions(config),
      afterStep = OutboxWorld::checkStep,
      atEnd = OutboxWorld::checkEnd,
      covers = covers,
      closeWorld = OutboxWorld::close,
    ) { scope ->
      OutboxWorld(this, scope, config)
    }

  private companion object {
    val KEYED = EntrySpec()
    val SUPERSEDING = EntrySpec(supersedes = true)

    private fun OutboxWorld.entries(): IntRange = config.entries.indices

    /** States a test can ask its schedules to reach, so its steps are known to get there. */
    val COVERS: Map<String, (OutboxWorld) -> Boolean> =
      mapOf(
        "an entry was superseded" to
          { world ->
            world.entries().any {
              world.statusOf(it) == OutboxStatus.Discarded && it !in world.callerDiscarded
            }
          },
        "an entry in flight outlived a newer one" to
          { world ->
            world.entries().any { earlier ->
              world.sendWaits(earlier) &&
                world.entries().any { it > earlier && world.statusOf(it) == OutboxStatus.Discarded }
            }
          },
        "the caller discarded an entry" to { world -> world.callerDiscarded.isNotEmpty() },
        "a drain held an empty read beside a waiting row" to
          { world ->
            world.holdsEmptyReadBesideARow(0)
          },
        "the network dropped with an entry waiting" to
          { world ->
            !world.online && world.entries().any { world.statusOf(it) == OutboxStatus.Queued }
          },
        "a line kept its superseding entry while offline" to
          { world ->
            !world.online &&
              world.keysSuperseding == 1 &&
              world.entries().none { world.statusOf(it)?.isSettled == false }
          },
        "a superseding entry waited beside a newer one past a keyed entry" to
          { world ->
            world.statusOf(0) == OutboxStatus.Queued && world.statusOf(2) == OutboxStatus.Queued
          },
        "a call was rejected while the holder's call was in flight" to
          { world ->
            world.rejectedAtCall.isNotEmpty()
          },
        "a call was rejected for a stored row" to
          { world ->
            world.entries().any { world.rejected(it) && it !in world.rejectedAtCall }
          },
        "a call was accepted after the holder was sent" to
          { world ->
            world.statusOf(0) == OutboxStatus.Sent &&
              world.entries().any { it > 0 && world.statusOf(it) != null }
          },
        "a send was cut off and sent again" to
          { world ->
            world.entries().any { world.attempts[it] == 2 }
          },
        "an entry from the last owner waited beside a newer one" to
          { world ->
            world.restarted &&
              world.statusOf(0) == OutboxStatus.Queued &&
              world.statusOf(1) == OutboxStatus.Queued
          },
        "two lines had a send in flight together" to
          { world ->
            world.entries().count { world.sendWaits(it) } == 2
          },
        "an entry waited behind a send on its line" to
          { world ->
            world.sendWaits(0) && world.statusOf(1) == OutboxStatus.Queued
          },
      )
  }
}
