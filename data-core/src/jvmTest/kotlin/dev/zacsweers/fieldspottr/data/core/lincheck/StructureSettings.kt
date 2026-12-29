// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.lincheck

import org.jetbrains.lincheck.LincheckSettings

/**
 * Settings for this package's data structure tests. Lincheck builds random scenarios from a class's
 * `@Operation` functions, runs each under its model checker, and fails when some thread order gives
 * results that no one-at-a-time order of the same calls could.
 *
 * The sizes follow kotlinx.coroutines' own Lincheck suite: three threads of two operations each. A
 * scenario that small has few enough schedules for the checker to cover most of them.
 */
internal fun structureSettings(
  configure: LincheckSettings.ScenarioGeneration.() -> Unit = {}
): LincheckSettings = LincheckSettings {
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
