// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEmpty
import dev.zacsweers.fieldspottr.data.core.testing.GroupConfig
import dev.zacsweers.fieldspottr.data.core.testing.GroupWorld
import dev.zacsweers.fieldspottr.data.core.testing.ScheduleExplorer
import dev.zacsweers.fieldspottr.data.core.testing.groupActions
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/**
 * Runs the engine through every state of the query group model in `lean/query_group.txt`.
 *
 * The Lean model in `data-core/lean/DataCore/QueryGroup.lean` lists, for small worlds, every state
 * a group can rest in and where each step leads. A step can have more than one outcome there, since
 * the engine's dispatcher decides which of two ready coroutines goes first. This test takes every
 * step from every state it reaches on the real engine, through the steps of [GroupWorld]. After
 * each step the engine must show what one of the model's outcomes shows: the same counts, versions,
 * handles and requests, and the same steps on offer.
 *
 * A failure means the engine and the model disagree after the printed steps. Either can be the
 * wrong one. `data-core/lean/DataCore/QueryGroupGraph.lean` builds the file and documents its text
 * form. After a change to the model, run `lake exe gen-schedules` in `data-core/lean` to write the
 * file again.
 *
 * It reaches each model state once, by one order of steps, and trusts that another order to the
 * same state leaves the engine the same. [QueryGroupSchedulesTest] runs every order in the smaller
 * worlds without that trust.
 */
class QueryGroupModelTest {
  @Test
  fun `the engine stays within the model in every world`() =
    runTest(timeout = 5.minutes) {
      val models = parseModels(resourceLines())
      assertThat(models, "worlds in the file").isNotEmpty()
      for (model in models) {
        follow(model)
      }
    }

  @Test
  fun `the file reaches every case it names`() {
    val lines = resourceLines()
    val counts =
      lines
        .filter { it.startsWith("cover || ") }
        .associate { line ->
          val (_, name, count) = line.split(" || ")
          name to count.toInt()
        }
    assertThat(counts.keys, "cases the file counts").isNotEmpty()
    assertThat(counts.filterValues { it == 0 }.keys, "cases without a state").isEmpty()
    val total = lines.single { it.startsWith("total || ") }.substringAfter("total || ").toInt()
    assertThat(lines.count { it.startsWith("state || ") }, "states in the file").isEqualTo(total)
  }

  /**
   * Walks the model from its start. It keeps, for each set of model states the engine could be in,
   * the steps that got there, and takes every step on offer from each set once.
   */
  private fun TestScope.follow(model: Model) {
    val explorer =
      ScheduleExplorer(this, groupActions(model.config)) { scope ->
        GroupWorld(this, scope, model.config)
      }
    val start = setOf(0)
    val schedules = LinkedHashMap<Set<Int>, List<String>>()
    schedules[start] = emptyList()
    val todo = ArrayDeque(listOf(start))
    val visited = hashSetOf(0)
    val first = explorer.start()
    model.match(emptyList(), start, first.world)
    first.close()
    while (todo.isNotEmpty()) {
      val from = todo.removeFirst()
      val schedule = schedules.getValue(from)
      // Every state of the set matched the engine, so they offer the same steps
      for (step in model.states[from.first()].steps.keys) {
        val run = explorer.start()
        try {
          for (earlier in schedule) {
            run.take(earlier)
            run.world.checkStep()
          }
          run.take(step)
          run.world.checkStep()
          val allowed = from.flatMapTo(LinkedHashSet()) { model.states[it].steps.getValue(step) }
          val matched = model.match(schedule + step, allowed, run.world)
          if (run.enabled().isEmpty()) {
            run.world.checkEnd()
          }
          visited += matched
          if (schedules.putIfAbsent(matched, schedule + step) == null) {
            todo += matched
          }
        } finally {
          run.close()
        }
      }
    }
    val missed = model.states.indices.filter { model.states[it].certain && it !in visited }
    assertThat(missed, "states of '${model.name}' that the engine must reach and didn't").isEmpty()
  }

  /** The states among [allowed] that show what the engine shows after [schedule]. */
  private fun Model.match(schedule: List<String>, allowed: Set<Int>, world: GroupWorld): Set<Int> {
    val seen = world.observe()
    val offered = world.enabled()
    val matched =
      allowed.filterTo(LinkedHashSet()) { states[it].seen == seen && states[it].offered == offered }
    if (matched.isEmpty()) {
      val replay = schedule.joinToString { "\"$it\"" }
      val outcomes =
        allowed.joinToString("\n") { "  model:  ${states[it].seen} ${states[it].offered}" }
      throw AssertionError(
        "In '$name' ($config) the engine left the model after replay($replay)\n" +
          "  engine: $seen $offered\n$outcomes"
      )
    }
    return matched
  }

  /** One world of the file: its bounds and its states, where a state's position is its number. */
  private class Model(val name: String, val config: GroupConfig, val states: List<ModelState>)

  /**
   * A model state: what a test sees there, each step on offer with the states it can lead to, and
   * whether the engine must be able to reach it.
   */
  private class ModelState(
    val certain: Boolean,
    val seen: String,
    val steps: Map<String, List<Int>>,
  ) {
    val offered: List<String> = steps.keys.toList()
  }

  private fun parseModels(lines: List<String>): List<Model> {
    val models = ArrayList<Model>()
    var states = ArrayList<ModelState>()
    for (line in lines) {
      val fields = line.split(" || ")
      when (fields[0]) {
        "world" -> {
          states = ArrayList()
          models += Model(fields[1], parseConfig(fields[2]), states)
        }
        "state" -> {
          check(fields[1].toInt() == states.size) { "states out of order: $line" }
          val steps =
            if (fields[4] == "-") {
              emptyMap()
            } else {
              fields[4].split(",").associate { step ->
                step.substringBefore(">") to step.substringAfter(">").split("/").map(String::toInt)
              }
            }
          states += ModelState(certain = fields[2] == "!", seen = fields[3], steps = steps)
        }
      }
    }
    return models
  }

  private fun parseConfig(text: String): GroupConfig {
    val fields = text.split(" ").associate { it.substringBefore("=") to it.substringAfter("=") }
    return GroupConfig(
      queries = fields.getValue("queries").toInt(),
      refreshes = fields.getValue("refreshes").toInt(),
      writes = fields.getValue("writes").toInt(),
      saves = fields.getValue("saves").toInt(),
      failures = fields.getValue("failures").toInt(),
      waits = fields.getValue("waits").toBoolean(),
    )
  }

  private fun resourceLines(): List<String> {
    val stream =
      checkNotNull(QueryGroupModelTest::class.java.getResourceAsStream(FILE)) {
        "missing test resource $FILE"
      }
    return stream.bufferedReader().use { it.readLines() }
  }

  private companion object {
    const val FILE = "/lean/query_group.txt"
  }
}
