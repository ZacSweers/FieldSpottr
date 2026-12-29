// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isSameInstanceAs
import dev.zacsweers.fieldspottr.data.core.impl.RealActionRunner
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred

/** Reads that may join one another while a write lands, in every order of their threads. */
@OptIn(ExperimentalAtomicApi::class)
class RunOrJoinRaceTest {
  @Test
  fun `a request that joins a queued read as it starts gets what was written before it`() =
    raceTest {
      val failures = TestFailures()
      val actions = RealActionRunner(scope, onFailure = failures)
      val value = AtomicInt(OLD)
      val release = CompletableDeferred<Unit>()
      val running = actions.run(NOTE) { release.await() }
      idle()
      val queuedSaw = AtomicInt(NOT_READ)
      val queued =
        actions.runOrJoin(NOTE, Read, joins = { false }) { queuedSaw.store(value.load()) }

      // The queued read starts when the running command ends
      val requested = AtomicBoolean(false)
      val requestedFirst = AtomicBoolean(false)
      val _ = actor {
        // True when the request had returned before the running command ends
        requestedFirst.store(requested.load())
        release.complete(Unit)
      }
      val ownSaw = AtomicInt(NOT_READ)
      val request = actor {
        value.store(NEW)
        // Skips a read that has started, since it may have read the old value
        val handle =
          actions.runOrJoin(NOTE, Read, joins = { it.tag == Read && !it.hasStarted }) {
            ownSaw.store(value.load())
          }
        requested.store(true)
        handle
      }

      after {
        val handle = request.result
        if (requestedFirst.load()) {
          // The queued read hadn't started, so the request joined it
          assertThat(handle).isSameInstanceAs(queued)
        }
        val saw =
          if (handle === queued) {
            queuedSaw
          } else {
            ownSaw
          }
        assertThat(saw.load()).isEqualTo(NEW)
        assertThat(handle.state.value).isEqualTo(OperationState.Succeeded)
        assertThat(queued.state.value).isEqualTo(OperationState.Succeeded)
        assertThat(running.state.value).isEqualTo(OperationState.Succeeded)
        assertThat(actions.keysHeld).isEqualTo(0)
        failures.assertNone()
      }
    }

  @Test
  fun `a read never joins one that ran before a write submitted at the same time`() = raceTest {
    val failures = TestFailures()
    val actions = RealActionRunner(scope, onFailure = failures)
    val value = AtomicInt(OLD)
    val release = CompletableDeferred<Unit>()
    val write = actor {
      actions.run(NOTE) {
        release.await()
        value.store(NEW)
      }
    }
    val earlierSaw = AtomicInt(NOT_READ)
    val earlier = actor {
      actions.run(NOTE, admission = Admission.Join(Read)) {
        earlierSaw.store(value.load())
        // Still unsettled when the later read looks for a command to join
        release.await()
      }
    }

    after {
      val laterSaw = AtomicInt(NOT_READ)
      val later =
        actions.run(NOTE, admission = Admission.Join(Read)) { laterSaw.store(value.load()) }
      idle()
      val _ = release.complete(Unit)
      idle()

      val saw =
        if (later === earlier.result) {
          earlierSaw
        } else {
          laterSaw
        }
      assertThat(saw.load()).isEqualTo(NEW)
      assertThat(later.state.value).isEqualTo(OperationState.Succeeded)
      assertThat(earlier.result.state.value).isEqualTo(OperationState.Succeeded)
      assertThat(write.result.state.value).isEqualTo(OperationState.Succeeded)
      assertThat(actions.keysHeld).isEqualTo(0)
      failures.assertNone()
    }
  }

  @Test
  fun `a read waits for a write submitted while the read before it ended`() = raceTest {
    val failures = TestFailures()
    val actions = RealActionRunner(scope, onFailure = failures)
    val value = AtomicInt(OLD)
    val endRead = CompletableDeferred<Unit>()
    val running = actions.run(NOTE, admission = Admission.Join(Read)) { endRead.await() }
    idle()
    val endWrite = CompletableDeferred<Unit>()

    // The running read gives up the key here while the write takes it
    val _ = actor { endRead.complete(Unit) }
    val write = actor {
      actions.run(NOTE) {
        endWrite.await()
        value.store(NEW)
      }
    }

    after {
      val laterSaw = AtomicInt(NOT_READ)
      val later =
        actions.run(NOTE, admission = Admission.Join(Read)) { laterSaw.store(value.load()) }
      idle()
      val _ = endWrite.complete(Unit)
      idle()

      assertThat(laterSaw.load()).isEqualTo(NEW)
      assertThat(later.state.value).isEqualTo(OperationState.Succeeded)
      assertThat(running.state.value).isEqualTo(OperationState.Succeeded)
      assertThat(write.result.state.value).isEqualTo(OperationState.Succeeded)
      assertThat(actions.keysHeld).isEqualTo(0)
      failures.assertNone()
    }
  }

  /** The tag and join key of every read here. */
  private data object Read

  private companion object {
    val NOTE = Ordering.Keyed("note")
    const val NOT_READ = -1
    const val OLD = 0
    const val NEW = 1
  }
}
