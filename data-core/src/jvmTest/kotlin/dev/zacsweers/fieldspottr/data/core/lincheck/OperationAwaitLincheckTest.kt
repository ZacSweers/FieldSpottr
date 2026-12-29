// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.lincheck

import dev.zacsweers.fieldspottr.data.core.OperationState
import dev.zacsweers.fieldspottr.data.core.impl.RealActionRunner
import dev.zacsweers.fieldspottr.data.core.testing.InlineRaceDispatcher
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import kotlin.coroutines.resume
import kotlin.reflect.jvm.javaMethod
import kotlin.test.Test
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.suspendCancellableCoroutine
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import org.jetbrains.lincheck.scenario.Actor

/**
 * Checks a running command's handle against [CommandModel] while callers wait on it, cancel it and
 * let its block return, in every thread order.
 *
 * In some scenarios Lincheck cancels a waiting `await()` call, and the model's waiter just leaves.
 * Lincheck cancels the call's continuation and never resumes it, so this covers what the
 * cancellation itself does to the command and the other callers. `AwaitCancelledCallerTest` covers
 * what a caller gets when its coroutine was cancelled before the call.
 */
class OperationAwaitLincheckTest {
  private val failures = TestFailures()
  // Runs each coroutine on the thread that resumes it, so Lincheck follows the command's steps
  private val scope = CoroutineScope(SupervisorJob() + InlineRaceDispatcher)
  private val actions = RealActionRunner(scope, onFailure = failures)
  private val release = CompletableDeferred<Unit>()
  private val handle = actions.runCancellable { release.await() }

  /** Lets the command's block return. True for the first call. */
  @Operation fun release(): Boolean = release.complete(Unit)

  @Operation
  suspend fun await(): String =
    when (handle.await()) {
      OperationState.Succeeded -> SUCCEEDED
      OperationState.Cancelled -> CANCELLED
      is OperationState.Failed -> "Failed"
    }

  @Operation fun cancel() = handle.cancel()

  /**
   * The command only ever succeeds or is cancelled, and neither may be reported as a failure.
   * Lincheck calls this on each instance it built, after that instance's threads ended.
   */
  @Validate fun nothingFailed() = failures.assertNone()

  @Test
  fun `every waiter on a command gets the outcome it settled with`() {
    checkStructure(this::class) {
      sequentialSpecification = CommandModel::class.java
      // Hand-written scenarios only. A random one can settle the command before a caller waits, and
      // three operations make few others.
      randomScenarios = 0
      val settles = listOf(OperationAwaitLincheckTest::release, OperationAwaitLincheckTest::cancel)
      settles.forEach { settle ->
        // One waiter
        addCustomScenario {
          parallel {
            thread { actor(OperationAwaitLincheckTest::await) }
            thread { actor(settle) }
          }
        }
        // Two waiters
        addCustomScenario {
          parallel {
            thread { actor(OperationAwaitLincheckTest::await) }
            thread { actor(OperationAwaitLincheckTest::await) }
            thread { actor(settle) }
          }
        }
        // A waiter that Lincheck cancels and one that stays
        addCustomScenario {
          parallel {
            thread { add(CANCELLED_AWAIT) }
            thread { actor(OperationAwaitLincheckTest::await) }
            thread { actor(settle) }
          }
        }
      }
      // Both settles at once, with a waiter
      addCustomScenario {
        parallel {
          thread { actor(OperationAwaitLincheckTest::await) }
          thread { actor(OperationAwaitLincheckTest::release) }
          thread { actor(OperationAwaitLincheckTest::cancel) }
        }
      }
    }
  }

  private companion object {
    /** An `await()` that Lincheck cancels once it suspends, which `actor()` has no option for. */
    val CANCELLED_AWAIT =
      Actor(
        method = checkNotNull(OperationAwaitLincheckTest::await.javaMethod),
        arguments = emptyList(),
        cancelOnSuspension = true,
      )
  }
}

/**
 * What callers of a running command's handle may see, one call at a time: the command settles once,
 * as Succeeded when its block returns first and as Cancelled when a cancel comes first, and every
 * waiter gets that outcome.
 */
class CommandModel {
  private var released = false
  private var outcome: String? = null
  private val waiters = mutableListOf<CancellableContinuation<String>>()

  fun release(): Boolean {
    if (released) {
      return false
    }
    released = true
    settle(SUCCEEDED)
    return true
  }

  fun cancel() = settle(CANCELLED)

  suspend fun await(): String = outcome ?: suspendCancellableCoroutine { waiters += it }

  private fun settle(result: String) {
    if (outcome == null) {
      outcome = result
      // A waiter that was cancelled ignores this
      waiters.forEach { it.resume(result) }
      waiters.clear()
    }
  }
}

private const val SUCCEEDED = "Succeeded"
private const val CANCELLED = "Cancelled"
