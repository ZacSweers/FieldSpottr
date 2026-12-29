// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.testing

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent

/**
 * One step a schedule can take, like "the refresh's request reads the server".
 *
 * [enabled] must read what the engine has done, like a request parked at a gate, so a step is only
 * offered when the engine can take it. [run] takes the step and returns at once. The explorer runs
 * the test scheduler after it, so everything the step unblocks has run before the next step.
 */
internal class ScheduleAction<W>(
  val name: String,
  val enabled: (W) -> Boolean,
  val run: (W) -> Unit,
)

/** A schedule that failed: the steps it took, and what a check or the engine threw. */
internal class ScheduleFailure(val steps: List<String>, val cause: Throwable)

/** What [ScheduleExplorer.explore] found. */
internal class Exploration(
  /** Schedules that ran until no step was enabled. */
  val schedules: Int,
  /** Steps taken over all schedules. */
  val steps: Int,
  /** Schedules cut off at the step limit with steps still enabled. */
  val truncated: Int,
  val failures: List<ScheduleFailure>,
  /** For each cover, how many schedules reached a state where it held. */
  val covered: Map<String, Int>,
) {
  /**
   * Throws unless every schedule passed, none was cut off, and every cover was reached. A schedule
   * that was cut off proves nothing about what comes after the cut, and a cover that no schedule
   * reached means the actions never got the engine into the state the test is about.
   */
  fun assertPassed() {
    val shortest = failures.minByOrNull { it.steps.size }
    if (shortest != null) {
      val replay = shortest.steps.joinToString { "\"$it\"" }
      throw AssertionError(
        "${failures.size} of ${schedules + failures.size + truncated} schedules failed. " +
          "The shortest: replay($replay)\n${shortest.cause.message}",
        shortest.cause,
      )
    }
    if (truncated > 0) {
      throw AssertionError("$truncated schedules were cut off at the step limit")
    }
    val missed = covered.filterValues { it == 0 }.keys
    if (missed.isNotEmpty()) {
      throw AssertionError("No schedule reached: $missed")
    }
    if (schedules == 0) {
      throw AssertionError("No schedule ran")
    }
  }
}

/**
 * Runs the real engine through every order of a set of [ScheduleAction]s.
 *
 * A world is whatever one schedule needs: a data scope, its queries, a fake server and the gates
 * that hold the engine's coroutines. [newWorld] builds a fresh one for each schedule in a scope
 * that the explorer cancels afterwards, and [closeWorld] then cleans up what the cancel left. A
 * schedule takes one enabled step at a time and ends when no step is enabled.
 *
 * The explorer can't copy a running engine, so it reaches each branch by running its steps again
 * from a fresh world. That is why [newWorld] and every action must be deterministic.
 *
 * [afterStep] runs after each step and [atEnd] once a schedule ends. Both fail a schedule by
 * throwing. A failed schedule isn't extended, and [Exploration.assertPassed] reports the shortest
 * one as a `replay(...)` line for [replay].
 *
 * It covers every order of the declared steps on the test dispatcher. It doesn't cover steps the
 * test didn't declare, or orders that only real threads produce.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class ScheduleExplorer<W>(
  private val test: TestScope,
  private val actions: List<ScheduleAction<W>>,
  /** The most steps a schedule may take. A schedule that needs more counts as cut off. */
  private val maxSteps: Int = 40,
  private val afterStep: (W) -> Unit = {},
  private val atEnd: (W) -> Unit = {},
  /** States the schedules must reach, by name. */
  private val covers: Map<String, (W) -> Boolean> = emptyMap(),
  /**
   * Runs once a world's scope is cancelled. A world opens here what a cancel can't reach, like a
   * gate that holds a coroutine inside a non-cancellable block.
   */
  private val closeWorld: (W) -> Unit = {},
  private val newWorld: (CoroutineScope) -> W,
) {
  private val byName = actions.associateBy { it.name }

  init {
    require(byName.size == actions.size) { "Two actions share a name" }
  }

  /** One schedule in progress over a fresh world. */
  inner class Run internal constructor() {
    private val job = Job(test.backgroundScope.coroutineContext.job)
    val world: W = newWorld(CoroutineScope(test.backgroundScope.coroutineContext + job))

    init {
      test.runCurrent()
    }

    /** The names of the steps the world offers now, in the order the actions were declared. */
    fun enabled(): List<String> = actions.filter { it.enabled(world) }.map { it.name }

    /** Takes the step called [name] and runs everything it unblocks. */
    fun take(name: String) {
      val action = checkNotNull(byName[name]) { "No action is called $name" }
      check(action.enabled(world)) { "$name is not enabled. Enabled: ${enabled()}" }
      action.run(world)
      test.runCurrent()
    }

    /** Stops the world's coroutines. */
    fun close() {
      job.cancel()
      closeWorld(world)
      test.runCurrent()
    }
  }

  /** Runs every schedule and returns what it found. */
  fun explore(): Exploration {
    // Each entry is a schedule's first steps. A run takes them, then keeps taking the first
    // enabled step and leaves the other enabled steps here for later runs.
    val pending = ArrayDeque<List<String>>()
    pending.addLast(emptyList())
    var schedules = 0
    var steps = 0
    var truncated = 0
    val failures = ArrayList<ScheduleFailure>()
    val covered = covers.keys.associateWithTo(LinkedHashMap()) { 0 }
    while (pending.isNotEmpty()) {
      // The schedule leaves the list before anything of the test's runs. A cover that throws on
      // the first state would else leave it there, and this loop would never end.
      val first = pending.removeLast()
      val taken = ArrayList<String>()
      val reached = HashSet<String>()
      val run = Run()
      try {
        note(run.world, reached)
        // An earlier run checked every step of these but the last, which is new. Checking them all
        // again keeps a check that remembers what it saw in step with the steps.
        for (name in first) {
          // The name goes in first, so a step that throws is part of the schedule that failed
          taken += name
          run.take(name)
          afterStep(run.world)
          note(run.world, reached)
        }
        while (true) {
          val enabled = run.enabled()
          if (enabled.isEmpty()) {
            atEnd(run.world)
            schedules++
            break
          }
          if (taken.size >= maxSteps) {
            truncated++
            break
          }
          for (other in enabled.drop(1).asReversed()) {
            pending.addLast(taken + other)
          }
          taken += enabled.first()
          run.take(enabled.first())
          afterStep(run.world)
          note(run.world, reached)
        }
      } catch (failure: Throwable) {
        failures += ScheduleFailure(taken.toList(), failure)
      } finally {
        steps += taken.size
        run.close()
      }
      for (name in reached) {
        covered[name] = covered.getValue(name) + 1
      }
    }
    return Exploration(schedules, steps, truncated, failures, covered)
  }

  private fun note(world: W, reached: MutableSet<String>) {
    for ((name, holds) in covers) {
      if (name !in reached && holds(world)) {
        reached += name
      }
    }
  }

  /**
   * Runs one schedule, the steps called [names] in order, and returns its world. [afterStep] runs
   * after each step and [atEnd] after the last, as in [explore]. [onStep] gets the step's number
   * from 0, the world and the steps enabled after it.
   *
   * The world's coroutines keep running, so the caller can inspect it. They stop with the test.
   */
  fun replay(
    vararg names: String,
    onStep: (index: Int, world: W, enabled: List<String>) -> Unit = { _, _, _ -> },
  ): W {
    val run = Run()
    names.forEachIndexed { index, name ->
      run.take(name)
      afterStep(run.world)
      onStep(index, run.world, run.enabled())
    }
    if (run.enabled().isEmpty()) {
      atEnd(run.world)
    }
    return run.world
  }

  /** Starts a schedule that the caller steps through itself, like a test that follows a file. */
  fun start(): Run = Run()
}
