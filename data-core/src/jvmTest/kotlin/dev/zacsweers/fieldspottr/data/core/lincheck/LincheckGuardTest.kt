// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.lincheck

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.isSameInstanceAs
import java.io.File
import kotlin.test.Test
import kotlin.test.assertFails

/**
 * The log check against a log file of the test's own, with lines written the way Lincheck 4.0
 * writes them. No Lincheck run is involved, so this runs in `jvmTest` and leaves the shared log of
 * `lincheckTest` alone.
 */
class LincheckGuardTest {
  private val log = File.createTempFile("lincheck-guard", ".log").apply { deleteOnExit() }

  @Test
  fun `a run that passes after Lincheck logged an error fails`() {
    val failure = assertFails { failOnLogProblem(log) { log.appendText("$ERROR_LINE\n") } }

    assertThat(failure.message.orEmpty()).contains(ERROR_LINE)
  }

  @Test
  fun `a run that throws after Lincheck logged an error fails with the error first`() {
    val thrown = IllegalStateException("thrown by the run")

    val failure = assertFails {
      failOnLogProblem(log) {
        log.appendText("$ERROR_LINE\n")
        throw thrown
      }
    }

    assertThat(failure.message.orEmpty()).contains(ERROR_LINE)
    assertThat(failure.suppressedExceptions).containsExactly(thrown)
  }

  @Test
  fun `a run that throws with nothing wrong in the log throws its own failure`() {
    log.appendText("$ERROR_LINE\n")
    val thrown = IllegalStateException("thrown by the run")

    val failure = assertFails {
      failOnLogProblem(log) {
        log.appendText("[WARN] logged by this run\n")
        throw thrown
      }
    }

    assertThat(failure).isSameInstanceAs(thrown)
  }

  @Test
  fun `a run fails when an earlier run left a class without instrumentation`() {
    log.appendText("[WARN] Failed to retransform classes in batch\n")

    val failure = assertFails { failOnLogProblem(log) {} }

    assertThat(failure.message.orEmpty()).contains("couldn't rewrite a class")
  }

  private companion object {
    const val ERROR_LINE = "[ERROR] written by a test"
  }
}
