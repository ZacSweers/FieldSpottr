// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.testing

/**
 * A file that a Lean model wrote for a Kotlin test: the state graphs of some small worlds, and how
 * many states reach each case the model names. `data-core/lean/DataCore/Search.lean` documents the
 * text form.
 */
internal class ModelFile(val graphs: List<ModelGraph>, val covers: Map<String, Int>) {
  /**
   * Throws unless the file has worlds and every named case has a state. [read] has checked the
   * state count against the file's own total by then, so a truncated file fails there.
   */
  fun assertComplete() {
    check(graphs.isNotEmpty()) { "The file has no worlds" }
    check(covers.isNotEmpty()) { "The file counts no cases" }
    val missed = covers.filterValues { it == 0 }.keys
    check(missed.isEmpty()) { "No state reaches: $missed" }
  }

  companion object {
    /** Reads the test resource at [path], like `/lean/query_group.txt`. */
    fun read(path: String): ModelFile {
      val stream =
        checkNotNull(ModelFile::class.java.getResourceAsStream(path)) {
          "missing test resource $path"
        }
      val lines = stream.bufferedReader().use { it.readLines() }
      val graphs = ArrayList<ModelGraph>()
      val covers = LinkedHashMap<String, Int>()
      var states = ArrayList<ModelState>()
      var total = -1
      for (line in lines) {
        val fields = line.split(" || ")
        when (fields[0]) {
          "world" -> {
            states = ArrayList()
            graphs += ModelGraph(fields[1], fields[2], states)
          }
          "state" -> {
            check(fields[1].toInt() == states.size) { "states out of order: $line" }
            val steps =
              if (fields[4] == "-") {
                emptyMap()
              } else {
                fields[4].split(",").associate { step ->
                  step.substringBefore(">") to
                    step.substringAfter(">").split("/").map(String::toInt)
                }
              }
            states += ModelState(certain = fields[2] == "!", seen = fields[3], steps = steps)
          }
          "cover" -> covers[fields[1]] = fields[2].toInt()
          "total" -> total = fields[1].toInt()
          else -> error("unknown line: $line")
        }
      }
      check(graphs.sumOf { it.states.size } == total) {
        "The file's total doesn't match its states"
      }
      return ModelFile(graphs, covers)
    }
  }
}

/**
 * A model state: what a test sees there, each step on offer with the states it can lead to, and
 * whether the engine must be able to reach it.
 */
internal class ModelState(
  val certain: Boolean,
  val seen: String,
  val steps: Map<String, List<Int>>,
) {
  val offered: List<String> = steps.keys.toList()
}

/**
 * One world of a [ModelFile]: its name, its bounds as `key=value` words, and its states, where a
 * state's position is its number and state 0 is the start.
 */
internal class ModelGraph(val name: String, val header: String, val states: List<ModelState>) {
  /** The value of [key] in [header]. */
  fun bound(key: String): String =
    header.split(" ").first { it.substringBefore("=") == key }.substringAfter("=")

  /**
   * Runs the engine through every state of this graph that it can reach.
   *
   * A step can have more than one outcome in the model, since the engine's dispatcher decides which
   * of two ready coroutines goes first. So this keeps, for each set of model states the engine
   * could be in, the steps that got there, and takes every step on offer from each set once, on a
   * fresh world from [explorer]. After each step the engine must show what one of the model's
   * outcomes shows: the same [observe] text and the same steps on [offered].
   *
   * It reaches each set once, by one order of steps, and trusts that another order to the same
   * states leaves the engine the same. [checkStep] runs after every step and [checkEnd] once no
   * step is on offer.
   */
  fun <W> follow(
    explorer: ScheduleExplorer<W>,
    observe: (W) -> String,
    offered: (W) -> List<String>,
    checkStep: (W) -> Unit,
    checkEnd: (W) -> Unit,
  ) {
    fun match(schedule: List<String>, allowed: Set<Int>, world: W): Set<Int> {
      val seen = observe(world)
      val steps = offered(world)
      val matched =
        allowed.filterTo(LinkedHashSet()) { states[it].seen == seen && states[it].offered == steps }
      if (matched.isEmpty()) {
        val replay = schedule.joinToString { "\"$it\"" }
        val outcomes =
          allowed.joinToString("\n") { "  model:  ${states[it].seen} ${states[it].offered}" }
        throw AssertionError(
          "In '$name' ($header) the engine left the model after replay($replay)\n" +
            "  engine: $seen $steps\n$outcomes"
        )
      }
      return matched
    }

    val start = setOf(0)
    val schedules = LinkedHashMap<Set<Int>, List<String>>()
    schedules[start] = emptyList()
    val todo = ArrayDeque(listOf(start))
    val visited = hashSetOf(0)
    val first = explorer.start()
    try {
      val _ = match(emptyList(), start, first.world)
    } finally {
      first.close()
    }
    while (todo.isNotEmpty()) {
      val from = todo.removeFirst()
      val schedule = schedules.getValue(from)
      // Every state of the set matched the engine, so they offer the same steps
      for (step in states[from.first()].steps.keys) {
        val run = explorer.start()
        try {
          for (earlier in schedule) {
            run.take(earlier)
            checkStep(run.world)
          }
          run.take(step)
          checkStep(run.world)
          val allowed = from.flatMapTo(LinkedHashSet()) { states[it].steps.getValue(step) }
          val matched = match(schedule + step, allowed, run.world)
          if (run.enabled().isEmpty()) {
            checkEnd(run.world)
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
    val missed = states.indices.filter { states[it].certain && it !in visited }
    check(missed.isEmpty()) { "The engine never reached these states of '$name': $missed" }
  }
}
