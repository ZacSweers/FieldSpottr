// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.testing

/** Runs [scenario] for rounds on real threads, since Lincheck is a JVM tool. */
internal actual fun raceTest(modelChecked: Boolean, scenario: RaceScope.() -> Unit) =
  raceRounds(scenario = scenario)
