// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.isEqualTo
import dev.zacsweers.fieldspottr.data.core.impl.RealActionRunner
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred

/** Reject keys while callers submit at once, in every order of their threads. */
class CommandAdmissionRaceTest {
  @Test
  fun `of two callers that submit one reject key at once exactly one is accepted`() = raceTest {
    val failures = TestFailures()
    val actions = RealActionRunner(scope, onFailure = failures)
    val release = CompletableDeferred<Unit>()
    val callers =
      List(2) { actor { actions.run(admission = Admission.Reject("sync")) { release.await() } } }

    after {
      val handles = callers.map { it.result }
      val rejected = handles.count {
        (it.state.value as? OperationState.Failed)?.cause is CommandRejectedException
      }
      assertThat(rejected).isEqualTo(1)

      val _ = release.complete(Unit)
      idle()
      assertThat(handles.count { it.state.value == OperationState.Succeeded }).isEqualTo(1)
      assertThat(actions.keysHeld).isEqualTo(0)
      failures.assertNone()
    }
  }
}
