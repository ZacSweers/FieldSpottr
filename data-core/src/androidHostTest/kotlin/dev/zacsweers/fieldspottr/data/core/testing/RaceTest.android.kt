// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.testing

/**
 * Runs [scenario] for rounds on real threads. The JVM target's `lincheckTest` task model-checks the
 * same scenario, so the build pays for that search once.
 */
internal actual fun raceTest(modelChecked: Boolean, scenario: RaceScope.() -> Unit) =
  raceRounds(scenario = scenario)
