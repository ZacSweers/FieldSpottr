// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.testing

import dev.zacsweers.fieldspottr.data.core.lincheck.failOnLincheckError
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.reflect.KFunction1
import kotlinx.coroutines.Runnable
import org.jetbrains.lincheck.Lincheck
import org.jetbrains.lincheck.LincheckSettings
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import org.jetbrains.lincheck.datastructures.verifier.EpsilonVerifier

/**
 * Runs the race for rounds on real threads, as the other targets do. Under the `lincheckTest`
 * Gradle task, which turns [MODEL_CHECKING] on, it searches the race's thread schedules with
 * Lincheck's model checker, up to [RACE_SCHEDULES] of them, and a failure prints the schedule that
 * led to it.
 *
 * The model checker first runs the race once with the actors one after another. A property that
 * fails there is wrong in the simplest order, and a plain stack trace says so sooner than a
 * schedule does.
 *
 * One model-checked race runs at a time in a JVM, since Lincheck builds [RaceHarness] itself and
 * the harness finds its scenario in a static field.
 */
internal actual fun raceTest(modelChecked: Boolean, scenario: RaceScope.() -> Unit) {
  if (!modelChecked || !MODEL_CHECKING) {
    raceRounds(scenario = scenario)
    return
  }
  // Taken before the run in listed order too, so a second race fails before it runs anything
  check(RaceHarness.scenario.compareAndSet(null, scenario)) {
    "Another model-checked race is running in this JVM"
  }
  try {
    val inOrder = Race(InlineRaceDispatcher, idler = {}, gate = null, scenario)
    val actors = inOrder.actorCount
    try {
      require(actors <= RaceHarness.ACTORS.size) {
        "A model-checked race has up to ${RaceHarness.ACTORS.size} actors, but this one has $actors"
      }
      repeat(actors) { inOrder.start(it) }
      inOrder.finish()
    } finally {
      inOrder.cancel()
    }

    failOnLincheckError {
      Lincheck.runConcurrentTest(
        LincheckSettings {
          modelChecking()
          scenarioGeneration {
            // One fixed scenario: every actor on its own thread
            randomScenarios = 0
            minimizeFailedScenario = false
            invocationsPerScenario = RACE_SCHEDULES
            // The property is the whole check. Lincheck's default verifier compares what the
            // operations return, which is nothing here, and builds harness instances of its own to
            // do it, each with a scenario that nothing would cancel.
            verifier = EpsilonVerifier::class.java
            addCustomScenario {
              parallel {
                RaceHarness.ACTORS.take(actors).forEach { step -> thread { actor(step) } }
              }
            }
          }
        },
        RaceHarness::class,
      )
    }
  } finally {
    RaceHarness.scenario.set(null)
  }
}

/**
 * Whether this JVM model-checks its races. The `lincheckTest` Gradle task turns it on with the
 * `fs.race.modelChecking` system property. The search takes minutes over all the races, so
 * `jvmTest` leaves it off and stays quick.
 */
internal val MODEL_CHECKING: Boolean = System.getProperty("fs.race.modelChecking") == "true"

/**
 * The most schedules of each race the model checker runs. It stops sooner when a race has fewer.
 * Lincheck tries every schedule with one thread switch before any with two. A seeded bug that needs
 * a single switch in a small runner race showed up near schedule 470, so a count much below the
 * default can miss a bug of that kind.
 *
 * The `fs.race.schedules` system property sets it, which the `lincheckTest` task takes from
 * `-Pfs_race_schedules`. A value that isn't a whole number above 0 fails the run.
 */
internal val RACE_SCHEDULES: Int =
  (System.getProperty("fs.race.schedules")?.toInt() ?: 1_000).also {
    require(it > 0) { "fs.race.schedules must be above 0, but it's $it" }
  }

/**
 * What Lincheck runs for a race. It makes one instance per schedule, which builds the scenario
 * afresh, calls each actor's operation on a thread of its own, and then the validation.
 *
 * Lincheck follows a coroutine only on the threads it runs operations on. So each operation starts
 * its actor on [InlineRaceDispatcher], which keeps every coroutine of the race on those threads.
 * Lincheck's lambda form with a thread pool loses track of suspended calls in 4.0.
 *
 * The scenario is built with the instance, outside the code Lincheck checks. Built by an operation
 * ahead of the threads, a coroutine that the scenario left waiting and another thread resumes hits
 * the same fault in 4.0. The cost is that identity hash codes differ between the scenario and the
 * actors, as [raceTest] describes.
 */
internal class RaceHarness {
  private val race =
    Race(
      InlineRaceDispatcher,
      idler = {},
      gate = null,
      checkNotNull(scenario.get()) { "No race is set" },
    )

  @Operation fun first() = start(0)

  @Operation fun second() = start(1)

  @Operation fun third() = start(2)

  @Operation fun fourth() = start(3)

  private fun start(index: Int) = race.start(index)

  /**
   * Runs the race's property. Lincheck calls this once per schedule, after every operation has
   * returned. A call any earlier would fail on an actor that hasn't started.
   *
   * Nothing here can count these calls for [raceTest] to check, because Lincheck puts static state
   * back after each schedule. [ModelCheckedRaceTest] has a race that fails in one order only, which
   * shows that a failure from here reaches the test.
   */
  @Validate fun property() = race.finish()

  companion object {
    /** The scenario of the race that [raceTest] is checking. Lincheck needs a no-arg class. */
    val scenario = AtomicReference<(RaceScope.() -> Unit)?>(null)

    val ACTORS: List<KFunction1<RaceHarness, Unit>> =
      listOf(RaceHarness::first, RaceHarness::second, RaceHarness::third, RaceHarness::fourth)
  }
}

/**
 * Runs every task on the thread that dispatches it, before `dispatch` returns. A model-checked race
 * has nothing queued, so it's always idle once its threads return.
 */
internal object InlineRaceDispatcher : RaceDispatcher() {
  override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
}
