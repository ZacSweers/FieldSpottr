// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.lincheck

import kotlin.reflect.KClass
import org.jetbrains.lincheck.Lincheck
import org.jetbrains.lincheck.LincheckSettings

/**
 * Checks [testClass] as a data structure. Lincheck builds random scenarios from the class's
 * `@Operation` functions, runs each under its model checker, and fails when some thread order gives
 * results that no one-at-a-time order of the same calls could.
 *
 * The sizes follow kotlinx.coroutines' own Lincheck suite: three threads of two operations each. A
 * scenario that small has few enough schedules for the checker to cover most of them. [configure]
 * changes them for one test, and can add scenarios by hand for the races that random ones rarely
 * reach.
 */
internal fun checkStructure(
  testClass: KClass<*>,
  configure: LincheckSettings.ScenarioGeneration.() -> Unit = {},
) {
  val settings = LincheckSettings {
    modelChecking()
    scenarioGeneration {
      threads = 3
      operationsPerThread = 2
      operationsBefore = 1
      operationsAfter = 1
      randomScenarios = 20
      invocationsPerScenario = 1_000
      configure()
    }
  }
  failOnLincheckError { Lincheck.runConcurrentTest(settings, testClass) }
}
