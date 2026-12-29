// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactly
import dev.zacsweers.fieldspottr.data.core.testing.Dispatch
import dev.zacsweers.fieldspottr.data.core.testing.RunnerConfig
import dev.zacsweers.fieldspottr.data.core.testing.RunnerWorld
import dev.zacsweers.fieldspottr.data.core.testing.ScheduleExplorer
import dev.zacsweers.fieldspottr.data.core.testing.runnerActions
import kotlin.test.Test
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/**
 * Every order of a few calls on one [ActionRunner], run on the real engine by a [ScheduleExplorer].
 *
 * [ActionRunnerTest] steps through one order per test. Here a [RunnerWorld] declares the steps,
 * like "command 1 is submitted" or "the block of command 0 returns", and the explorer runs every
 * order of them. After each step, and once a schedule ends, the world checks what [Ordering] and
 * [Admission] promise.
 *
 * A world's commands are written in the short form of `RunnerSpec`: `0s` is a Supersede command on
 * key 0, and `0wx` a Wait command on it that its caller can cancel. Each world runs on the test
 * dispatcher and again on one that resumes inline.
 */
class ActionRunnerSchedulesTest {
  @Test
  fun `waiting commands run one at a time in call order`() = runTest {
    explore(
      RunnerConfig("0w,0w,0w", fails = 1),
      "a command waited behind a running one",
      "a block failed",
    )
  }

  @Test
  fun `a cancelled command leaves the line to the ones around it`() = runTest {
    explore(
      RunnerConfig("0wx,0wx,0w", cancels = 2),
      "a caller cancelled a waiting command",
      "a caller cancelled a running command",
    )
  }

  @Test
  fun `only the newest waiting Supersede command runs`() = runTest {
    explore(RunnerConfig("0s,0s,0s,0s"), "a newer command replaced a waiting one")
  }

  @Test
  fun `a Supersede command passes a cancelled command to the one it replaces`() = runTest {
    explore(
      RunnerConfig("0w,0s,0wx,0s", cancels = 1),
      "a command was replaced past a cancelled one",
      "a waiting command of another mode shielded one from a newer command",
    )
  }

  @Test
  fun `a command its caller cancels is passed before it has seen the cancel`() = runTest {
    explore(RunnerConfig("0w,0s,0wx,0sk2"), "a command was replaced past a cancelled one")
  }

  @Test
  fun `a Cancel command waits for the cleanup of the one it cancels`() = runTest {
    explore(
      RunnerConfig("0cu,0c,0c"),
      "a newer command cancelled a running one",
      "a newer command replaced a waiting one",
      "a command waited behind a block in its cleanup",
    )
  }

  @Test
  fun `a Cancel command reaches past waiting commands of other modes`() = runTest {
    explore(
      RunnerConfig("0w,0c,0w,0c"),
      "a command was replaced past a waiting command of another mode",
    )
    explore(
      RunnerConfig("0c,0w,0c"),
      "a running command was cancelled past a waiting command of another mode",
    )
  }

  @Test
  fun `commands of three modes share one key`() = runTest {
    explore(
      RunnerConfig("0w,0s,0c,0s,0c"),
      "a newer command replaced a waiting one",
      "a waiting command of another mode shielded one from a newer command",
      "a command was replaced past a waiting command of another mode",
    )
  }

  @Test
  fun `two keys run side by side`() = runTest {
    explore(RunnerConfig("0w,1w,0s,1s"), "two keys ran at once")
  }

  @Test
  fun `commands without a key wait for nothing`() = runTest {
    explore(RunnerConfig("nw,0w,nw", fails = 1), "two commands without a key ran at once")
  }

  @Test
  fun `a call joins the newest command with its join key and never across another`() = runTest {
    explore(
      RunnerConfig("0wj1,0wj1,0w,0wj1,0wj1"),
      "a call joined a running command",
      "a call joined a waiting command",
      "a command in between kept a call from joining",
    )
  }

  @Test
  fun `one reject key lets one call in at a time`() = runTest {
    explore(
      RunnerConfig("0wr0,1wr0,nwr0", fails = 1),
      "a call was rejected",
      "a call was accepted after the holder of its reject key settled",
    )
  }

  @Test
  fun `a caller that sees its command settle gets its reject key again at once`() = runTest {
    explore(
      RunnerConfig("0wr0,0wr0a0,1wr0", fails = 1),
      "a call was made inside a settlement",
      "a call was rejected",
    )
  }

  @Test
  fun `a command that gives up its key lets the next one start`() = runTest {
    explore(
      RunnerConfig("0we,0w,0we", fails = 1),
      "a command started beside one that gave up its key",
      "a block failed while it held its key",
      "a block failed after it gave up its key",
    )
  }

  @Test
  fun `a stopped owner starts nothing`() = runTest {
    explore(
      RunnerConfig("0wu,0w,0cx,0w", cancels = 1, stops = 1),
      "the owner stopped while a command waited",
      "a call was made after the owner stopped",
      "a block was in its cleanup after the owner stopped",
    )
  }

  @Test
  fun `a call after a stop still finds a block in its cleanup`() = runTest {
    explore(
      RunnerConfig("0wj1u,0wj1,0wj1", stops = 1),
      "a call joined a block in its cleanup after the owner stopped",
    )
    explore(
      RunnerConfig("0wr0u,1wr0,nwr0", stops = 1),
      "a call was rejected after the owner stopped",
    )
    explore(
      RunnerConfig("0ct1fu,0ct1+1f,0ct1f", stops = 1),
      "a call joined a block in its cleanup after the owner stopped",
      "a call was made after the owner stopped",
    )
  }

  @Test
  fun `a command that gave up its key is left alone by the ones behind it`() = runTest {
    explore(
      RunnerConfig("0we,0s,0s"),
      "a newer command replaced a waiting one",
      "a command started beside one that gave up its key",
    )
    explore(
      RunnerConfig("0we,0c,0c"),
      "a newer command replaced a waiting one",
      "a command was cancelled beside one that gave up its key",
    )
  }

  @Test
  fun `a tagged call joins only past the commands it passes`() = runTest {
    explore(
      RunnerConfig("0wt2,0ct1+1^2f,0wt2,0ct1+1^2f,0w,0ct1+1^2f"),
      "a call joined past a command it passes",
      "a command in between kept a tagged call from joining",
    )
  }

  @Test
  fun `a tagged call cancels only past the commands it passes`() = runTest {
    explore(
      RunnerConfig("0wt2,0ct1f,0wt2,0ct3^2,0w,0ct3^2"),
      "a command was replaced past a waiting command of another mode",
      "a waiting command of another mode shielded one from a newer command",
    )
  }

  @Test
  fun `a following handle settles as the command that replaced its own`() = runTest {
    explore(
      RunnerConfig("0ct1fu,0ct1f,0ct1f", fails = 1),
      "a handle followed its replacement",
      "a handle followed the replacement of its replacement",
    )
  }

  @Test
  fun `a wait that can never end fails at once`() = runTest {
    explore(
      RunnerConfig("0w@0,0w@2,0w,1w@1"),
      "a block was refused a wait on its own handle",
      "a block was refused a wait on a command behind it",
      "a block waited for a command on another key",
    )
  }

  // Each test below runs the schedule of one theorem pair in
  // `lean/DataCore/RunnerRegressions.lean`,
  // where a design that was dropped breaks on it. The runner must pass it on both dispatchers.

  @Test
  fun `a command behind a cancelled one still waits for the one that runs`() = runTest {
    witness(RunnerConfig("0wx,0wx,0w", cancels = 2), "submit0", "submit1", "cancel1", "submit2") {
      assertThat(it.starts).containsExactly(0)
    }
  }

  @Test
  fun `a command whose turn comes as its owner stops never starts`() = runTest {
    val config = RunnerConfig("0wu,0w,0cx,0w", cancels = 1, stops = 1)
    witness(config, "submit0", "submit1", "finish0", "submit2", "stop") {
      assertThat(it.starts).containsExactly(0, 1)
    }
  }

  @Test
  fun `a caller that saw its reject key's holder settle is let in`() = runTest {
    witness(RunnerConfig("0wr0,0wr0a0,1wr0", fails = 1), "submit0", "finish0") {
      assertThat(it.starts).containsExactly(0, 1)
    }
  }

  @Test
  fun `a command cancelled right before a call doesn't shield the one ahead`() = runTest {
    witness(RunnerConfig("0w,0s,0wx,0sk2"), "submit0", "submit1", "submit2", "submit3", "finish0") {
      assertThat(it.starts).containsExactly(0, 3)
    }
  }

  @Test
  fun `a command replaced on submit never gets its turn`() = runTest {
    witness(RunnerConfig("0s,0s,0s,0s"), "submit0", "submit1", "submit2", "finish0") {
      assertThat(it.starts).containsExactly(0, 2)
    }
  }

  @Test
  fun `a Cancel command starts once the cancelled block's cleanup ends`() = runTest {
    witness(RunnerConfig("0cu,0c,0c"), "submit0", "submit1") {
      assertThat(it.starts).containsExactly(0)
    }
    witness(RunnerConfig("0cu,0c,0c"), "submit0", "submit1", "clean0") {
      assertThat(it.starts).containsExactly(0, 1)
    }
  }

  @Test
  fun `a join stops at a command without its key`() = runTest {
    val config = RunnerConfig("0wj1,0wj1,0w,0wj1,0wj1")
    witness(config, "submit0", "submit1", "submit2", "submit3") {
      assertThat(it.commands.map { command -> command.joined })
        .containsExactly(null, 0, null, null, null)
    }
  }

  @Test
  fun `a command starts as the one ahead gives up its key`() = runTest {
    witness(RunnerConfig("0we,0w,0we", fails = 1), "submit0", "submit1", "release0") {
      assertThat(it.starts).containsExactly(0, 1)
    }
  }

  /**
   * Runs one schedule on both dispatchers, with the world's checks after every step, then [check].
   */
  private fun TestScope.witness(
    config: RunnerConfig,
    vararg steps: String,
    check: (RunnerWorld) -> Unit,
  ) {
    for (dispatch in listOf(Dispatch.Queued, Dispatch.Inline)) {
      val run = explorer(config.on(dispatch)).start()
      try {
        for (step in steps) {
          run.take(step)
          run.world.checkStep()
        }
        check(run.world)
      } catch (failure: AssertionError) {
        throw AssertionError("On the $dispatch dispatcher: ${failure.message}", failure)
      } finally {
        run.close()
      }
    }
  }

  // The next three worlds run on a dispatcher that the world steps itself, so a schedule can make
  // a call while a resumed coroutine still waits to run.

  @Test
  fun `a replaced command never starts even when its resume was queued first`() = runTest {
    exploreStepped(RunnerConfig("0s,0s,0s"), "a command was replaced after its turn came")
  }

  @Test
  fun `a cancelled command is passed while its cancel waits to run`() = runTest {
    exploreStepped(
      RunnerConfig("0w,0s,0wx,0s", cancels = 1),
      "a command was replaced past one whose cancel waited to run",
    )
  }

  @Test
  fun `a following handle ends the same whenever its command's cancel runs`() = runTest {
    exploreStepped(
      RunnerConfig("0w,0ct1f,0ct1f,0ct1f"),
      "a replaced command was passed again before its cancel ran",
    )
  }

  private fun TestScope.exploreStepped(config: RunnerConfig, vararg covers: String) {
    explorer(config.on(Dispatch.Stepped), COVERS.filterKeys { it in covers })
      .explore()
      .assertPassed()
  }

  private fun TestScope.explore(config: RunnerConfig, vararg covers: String) {
    for (dispatch in listOf(Dispatch.Queued, Dispatch.Inline)) {
      try {
        explorer(config.on(dispatch), COVERS.filterKeys { it in covers }).explore().assertPassed()
      } catch (failure: AssertionError) {
        throw AssertionError("On the $dispatch dispatcher: ${failure.message}", failure)
      }
    }
  }

  private fun TestScope.explorer(
    config: RunnerConfig,
    covers: Map<String, (RunnerWorld) -> Boolean> = emptyMap(),
  ): ScheduleExplorer<RunnerWorld> =
    ScheduleExplorer(
      test = this,
      actions = runnerActions(config),
      afterStep = RunnerWorld::checkStep,
      atEnd = RunnerWorld::checkEnd,
      covers = covers,
      closeWorld = RunnerWorld::close,
    ) { scope ->
      RunnerWorld(this, scope, config)
    }

  private companion object {
    /** The commands between two positions of a world's call order. */
    fun RunnerWorld.between(first: Int, last: Int): List<RunnerWorld.Command> =
      commands.subList(first + 1, last)

    /** States a test can ask its schedules to reach, so its steps are known to get there. */
    val COVERS: Map<String, (RunnerWorld) -> Boolean> =
      mapOf(
        "a command waited behind a running one" to
          { world ->
            world.commands.any { it.holding } && world.commands.any { it.waits }
          },
        "a block failed" to { world -> world.commands.any { it.fails && it.settled } },
        "a caller cancelled a waiting command" to
          { world ->
            world.commands.any { it.handleCancelled && !it.started }
          },
        "a caller cancelled a running command" to
          { world ->
            world.commands.any { it.handleCancelled && it.started }
          },
        "a newer command replaced a waiting one" to { world -> world.commands.any { it.replaced } },
        "a command was replaced past a cancelled one" to
          { world ->
            world.commands.any { replaced ->
              replaced.replaced &&
                world.commands.drop(replaced.index + 1).any { it.handleCancelled && !it.started }
            }
          },
        // Two commands of one mode wait with a waiting command of another mode between them
        "a waiting command of another mode shielded one from a newer command" to
          { world ->
            world.commands.any { newer ->
              newer.waits &&
                newer.spec.mode != OnPrevious.Wait &&
                world.commands.take(newer.index).any { older ->
                  older.waits &&
                    older.spec.key == newer.spec.key &&
                    older.spec.mode == newer.spec.mode &&
                    world.between(older.index, newer.index).any {
                      it.waits && it.spec.mode != newer.spec.mode
                    }
                }
            }
          },
        // Nothing ahead of it held its key, so its coroutine had been resumed to start
        "a command was replaced after its turn came" to
          { world ->
            world.commands.any { replaced ->
              replaced.replaced &&
                !replaced.settled &&
                world.commands.take(replaced.index).none {
                  it.inLine && it.spec.key == replaced.spec.key
                }
            }
          },
        "a command was replaced past one whose cancel waited to run" to
          { world ->
            world.commands.any { replaced ->
              replaced.replaced &&
                world.commands.drop(replaced.index + 1).any {
                  it.handleCancelled && !it.started && !it.settled
                }
            }
          },
        "a newer command cancelled a running one" to
          { world ->
            world.commands.any { it.started && it.replacedBy != null }
          },
        "a command waited behind a block in its cleanup" to
          { world ->
            world.commands.any { it.cleanup.waiting } && world.commands.any { it.waits }
          },
        "a command was replaced past a waiting command of another mode" to
          { world ->
            world.commands.any { replaced ->
              val by = replaced.replacedBy
              replaced.replaced &&
                by != null &&
                world.between(replaced.index, by).any {
                  it.waits && it.spec.mode != replaced.spec.mode
                }
            }
          },
        "a running command was cancelled past a waiting command of another mode" to
          { world ->
            world.commands.any { cancelled ->
              val by = cancelled.replacedBy
              cancelled.started &&
                by != null &&
                world.between(cancelled.index, by).any {
                  it.inLine && it.spec.mode != cancelled.spec.mode
                }
            }
          },
        "two keys ran at once" to
          { world ->
            world.commands.filter { it.holding }.mapNotNull { it.spec.key }.distinct().size > 1
          },
        "two commands without a key ran at once" to
          { world ->
            world.commands.count { it.holding && it.spec.key == null } > 1
          },
        "a call joined a running command" to
          { world ->
            world.commands.any { call -> call.joined?.let { world.commands[it].holding } == true }
          },
        "a call joined a waiting command" to
          { world ->
            world.commands.any { call -> call.joined?.let { world.commands[it].waits } == true }
          },
        // A call with a join key made a command of its own while an older one with that key waited
        "a command in between kept a call from joining" to
          { world ->
            world.commands.any { call ->
              call.accepted &&
                call.spec.joinKey != null &&
                world.commands.take(call.index).any {
                  it.inLine && it.spec.joinKey == call.spec.joinKey
                }
            }
          },
        "a call was rejected" to { world -> world.commands.any { it.rejected } },
        "a call was accepted after the holder of its reject key settled" to
          { world ->
            world.commands.any { call ->
              call.accepted &&
                call.spec.rejectKey != null &&
                world.commands.take(call.index).any {
                  it.accepted && it.settled && it.spec.rejectKey == call.spec.rejectKey
                }
            }
          },
        "a call was made inside a settlement" to
          { world ->
            world.commands.any { it.spec.after != null && it.accepted }
          },
        "a command started beside one that gave up its key" to
          { world ->
            world.commands.any { early ->
              early.released &&
                !early.settled &&
                world.commands.any { it.holding && it.spec.key == early.spec.key }
            }
          },
        "a block failed while it held its key" to
          { world ->
            world.commands.any { it.spec.releasable && it.fails && it.settled && !it.released }
          },
        "a block failed after it gave up its key" to
          { world ->
            world.commands.any { it.fails && it.settled && it.released }
          },
        "the owner stopped while a command waited" to { world -> world.waitedAtStop },
        "a call was made after the owner stopped" to
          { world ->
            world.commands.any { it.calledAfterStop && it.accepted }
          },
        "a block was in its cleanup after the owner stopped" to
          { world ->
            world.stopped && world.commands.any { it.cleanup.waiting }
          },
        "a call joined a block in its cleanup after the owner stopped" to
          { world ->
            world.commands.any { call ->
              call.calledAfterStop &&
                call.joined?.let { world.commands[it].cleanup.waiting } == true
            }
          },
        "a call was rejected after the owner stopped" to
          { world ->
            world.commands.any { it.calledAfterStop && it.rejected }
          },
        "a command was cancelled beside one that gave up its key" to
          { world ->
            world.commands.any { it.released && !it.settled } &&
              world.commands.any { it.started && it.cancelSent && it.replacedBy != null }
          },
        "a replaced command was passed again before its cancel ran" to
          { world ->
            world.commands.any { replaced ->
              replaced.replaced &&
                !replaced.settled &&
                world.commands.drop(replaced.index + 1).count { it.accepted } >= 2
            }
          },
        "a call joined past a command it passes" to
          { world ->
            world.commands.any { call ->
              call.joined?.let { joined -> world.between(joined, call.index).any { it.inLine } } ==
                true
            }
          },
        // A tagged call made a command of its own while an older one that it joins waited
        "a command in between kept a tagged call from joining" to
          { world ->
            world.commands.any { call ->
              call.accepted &&
                world.commands.take(call.index).any {
                  it.inLine && it.spec.tag != null && it.spec.tag in call.spec.joins
                }
            }
          },
        "a handle followed its replacement" to
          { world ->
            world.commands.any { it.spec.follows && it.settled && it.replacedBy != null }
          },
        "a handle followed the replacement of its replacement" to
          { world ->
            world.commands.any { first ->
              val second = first.replacedBy?.let(world.commands::get)
              first.spec.follows &&
                first.settled &&
                second != null &&
                second.settled &&
                second.replacedBy != null
            }
          },
        "a block was refused a wait on its own handle" to
          { world ->
            world.commands.any { it.refused == true && it.spec.awaits == it.index }
          },
        "a block was refused a wait on a command behind it" to
          { world ->
            world.commands.any { it.refused == true && it.spec.awaits != it.index }
          },
        "a block waited for a command on another key" to
          { world ->
            world.commands.any { it.refused == false }
          },
      )
  }
}
