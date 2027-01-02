// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.testing

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.hasMessage
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.messageContains
import kotlin.test.Test
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/** Checks [ScheduleExplorer] on small worlds whose schedules can be counted by hand. */
class ScheduleExplorerTest {
  /** A world of steps that each run once, with a log of the ones that ran. */
  private class Steps {
    val ran = ArrayList<String>()

    fun once(name: String, after: String? = null): ScheduleAction<Steps> =
      ScheduleAction(name, { name !in it.ran && (after == null || after in it.ran) }) {
        it.ran += name
      }
  }

  private fun TestScope.explorer(
    vararg actions: ScheduleAction<Steps>,
    maxSteps: Int = 40,
    afterStep: (Steps) -> Unit = {},
    atEnd: (Steps) -> Unit = {},
    covers: Map<String, (Steps) -> Boolean> = emptyMap(),
  ) = ScheduleExplorer(this, actions.toList(), maxSteps, afterStep, atEnd, covers) { Steps() }

  @Test
  fun `it runs every order of the enabled steps`() = runTest {
    val steps = Steps()
    val orders = ArrayList<String>()
    val found =
      explorer(
          steps.once("a"),
          steps.once("b"),
          steps.once("c", after = "a"),
          atEnd = {
            orders += it.ran.joinToString("")
          },
        )
        .explore()

    found.assertPassed()
    assertThat(orders).containsExactly("abc", "acb", "bac")
    assertThat(found.schedules).isEqualTo(3)
  }

  /** The broken state lasts one step, and only when its step isn't the first one a run picks. */
  @Test
  fun `it checks the state right after a step that another step repairs`() = runTest {
    val steps = Steps()
    val found =
      explorer(
          steps.once("other"),
          steps.once("break"),
          afterStep = {
            check(it.ran != listOf("break")) { "broken" }
          },
        )
        .explore()

    assertThat(found.failures.map { it.steps }).containsExactly(listOf("break"))
    assertFailure { found.assertPassed() }.messageContains("replay(\"break\")")
  }

  @Test
  fun `a failed check at the end names the whole schedule`() = runTest {
    val steps = Steps()
    val found =
      explorer(
          steps.once("a"),
          steps.once("b"),
          atEnd = {
            check(it.ran.first() == "a") { "b ran first" }
          },
        )
        .explore()

    assertThat(found.schedules).isEqualTo(1)
    assertThat(found.failures.map { it.steps }).containsExactly(listOf("b", "a"))
  }

  @Test
  fun `a step that throws is the last step of its replay line`() = runTest {
    val steps = Steps()
    val breaks = ScheduleAction<Steps>("break", { "a" in it.ran }) { error("broken") }
    val found = explorer(steps.once("a"), breaks).explore()

    assertThat(found.failures.map { it.steps }).containsExactly(listOf("a", "break"))
  }

  /** The cover throws three times. Only the first schedule meets it, so only one may fail. */
  @Test
  fun `a cover that throws on the first state fails one schedule`() = runTest {
    val steps = Steps()
    var throwsLeft = 3
    val found =
      explorer(
          steps.once("a"),
          covers =
            mapOf(
              "throws" to
                {
                  check(throwsLeft-- <= 0) { "the cover threw" }
                  true
                }
            ),
        )
        .explore()

    assertThat(found.failures.map { it.steps }).containsExactly(emptyList<String>())
  }

  @Test
  fun `a schedule cut off at the step limit is no pass`() = runTest {
    val again = ScheduleAction<Steps>("again", { true }) { it.ran += "again" }
    val found = explorer(again, maxSteps = 3).explore()

    assertThat(found.truncated).isEqualTo(1)
    assertFailure { found.assertPassed() }.messageContains("cut off")
  }

  @Test
  fun `a cover that no schedule reaches is no pass`() = runTest {
    val steps = Steps()
    val found =
      explorer(
          steps.once("a"),
          covers = mapOf("a ran" to { it.ran.isNotEmpty() }, "b ran" to { "b" in it.ran }),
        )
        .explore()

    assertThat(found.covered).isEqualTo(mapOf("a ran" to 1, "b ran" to 0))
    assertFailure { found.assertPassed() }.messageContains("b ran")
  }

  @Test
  fun `replay runs the named steps and refuses one that is not enabled`() = runTest {
    val steps = Steps()
    val explorer = explorer(steps.once("a"), steps.once("b", after = "a"))

    assertThat(explorer.replay("a", "b").ran).containsExactly("a", "b")
    assertFailure {
        val _ = explorer.replay("b")
      }
      .isInstanceOf<IllegalStateException>()
      .hasMessage("b is not enabled. Enabled: [a]")
  }

  /** The cleanup runs after the cancel, so it sees a world whose coroutines were told to stop. */
  @Test
  fun `a schedule's cleanup runs once its scope is cancelled`() = runTest {
    class Scoped(val scope: CoroutineScope) {
      var activeAtClose: Boolean? = null
    }
    val explorer =
      ScheduleExplorer<Scoped>(
        this,
        emptyList(),
        closeWorld = { it.activeAtClose = it.scope.isActive },
      ) {
        Scoped(it)
      }
    val run = explorer.start()

    run.close()

    assertThat(run.world.activeAtClose).isEqualTo(false)
  }

  /** A step's coroutines run before the next step is chosen, and stop with their schedule. */
  @Test
  fun `a step runs what it unblocks before the next step is chosen`() = runTest {
    class Launching(val scope: CoroutineScope) {
      var started = false
      var done = false
    }
    val start =
      ScheduleAction<Launching>("start", { !it.started }) { world ->
        world.started = true
        val _ = world.scope.launch { world.done = true }
      }
    val finish = ScheduleAction<Launching>("finish", { it.done && it.started }) { it.done = false }
    val found =
      ScheduleExplorer(this, listOf(finish, start), atEnd = { check(it.started && !it.done) }) {
          Launching(it)
        }
        .explore()

    found.assertPassed()
    assertThat(found.steps).isEqualTo(2)
  }
}
