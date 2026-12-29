// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.lincheck

import dev.zacsweers.fieldspottr.data.core.testing.TestOperation
import kotlin.test.Test
import org.jetbrains.lincheck.Lincheck
import org.jetbrains.lincheck.datastructures.Operation

/**
 * Checks that each move of a [TestOperation] acts as one step in every thread order. A move that
 * loses throws, and Lincheck counts that exception as the call's result, so "exactly one settle
 * wins" is part of what it checks.
 */
class TestOperationLincheckTest {
  private val handle = TestOperation()

  @Operation fun start() = handle.start()

  @Operation fun succeed() = handle.succeed()

  @Operation fun fail() = handle.fail(IllegalStateException("failed"))

  @Operation fun cancel() = handle.cancel()

  @Operation fun state(): String = handle.state.value.toString()

  @Test
  fun `every move of a test operation is one step`() {
    Lincheck.runConcurrentTest(structureSettings(), this::class)
  }
}
