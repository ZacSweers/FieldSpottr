// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import dev.zacsweers.fieldspottr.data.core.impl.DerivedState
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first

/** Where a handle's work stands. A [Terminal] state never changes once reached. */
sealed interface OperationState {
  /** Submitted and waiting for its turn. */
  data object Queued : OperationState

  /** Started and not finished yet. */
  data object Running : OperationState

  /** A state the work ends in. [Operation.await] returns one of these. */
  sealed interface Terminal : OperationState

  /** The work returned normally. */
  data object Succeeded : Terminal

  /** The work threw [cause]. */
  data class Failed(val cause: Throwable) : Terminal

  /**
   * The work was cancelled, superseded or discarded, so its outcome is unknown. A [DataQuery.save]
   * that skipped its write also ends here.
   */
  data object Cancelled : Terminal
}

/**
 * Observe [state] or call [await] to follow a command, fetch or delivery. Dropping the handle or
 * cancelling a waiter leaves the work running.
 *
 * A write can finish before a collector sees the new value. Derive optimistic UI from the observed
 * data so that completing the operation can't briefly bring back the old value.
 */
@SubclassOptInRequired(DelicateDataLayerApi::class)
interface Operation {
  /** The current state. Once terminal, it never changes. */
  val state: StateFlow<OperationState>

  /**
   * Wait for the outcome. A failed operation returns [OperationState.Failed], so use [awaitOrThrow]
   * to propagate the failure. A caller that only waits for the end can drop the result.
   *
   * A cancelled caller gets a `CancellationException` even when the operation has already finished.
   *
   * @throws IllegalStateException if a command waits for itself or for a command queued behind it
   *   on the same key, or if work of a [QueryGroup] waits for other unsettled work of that group.
   *   Such a wait might never finish.
   */
  @IgnorableReturnValue
  suspend fun await(): OperationState.Terminal {
    currentCoroutineContext().ensureActive()
    return state.filterIsInstance<OperationState.Terminal>().first()
  }

  companion object {
    /** A completed operation for calls that have no work to do. */
    val succeeded: Operation = SettledOperation(OperationState.Succeeded)

    /** An operation that has already been cancelled. */
    val cancelled: Operation = SettledOperation(OperationState.Cancelled)

    /** Return a failure without starting work or invoking a failure handler. */
    fun failed(cause: Throwable): Operation = SettledOperation(OperationState.Failed(cause))

    /**
     * Return a handle that settles once all [operations] finish, even if one fails. Its outcome is
     * the first failure in input order, regardless of completion order. With no failures it reports
     * [OperationState.Cancelled] if any part was cancelled and [OperationState.Succeeded]
     * otherwise. An empty collection succeeds immediately.
     */
    fun all(operations: Collection<Operation>): Operation {
      if (operations.isEmpty()) {
        return succeeded
      }
      if (operations.size == 1) {
        return operations.first().withoutCancel()
      }
      val parts = operations.toList()
      return terminalOf(parts)?.let(::SettledOperation) ?: AllOperation(parts)
    }

    /** [all] over handles given one by one. */
    fun all(vararg operations: Operation): Operation = all(operations.asList())
  }
}

/**
 * A command returned by [ActionRunner.runCancellable] or [ConflatedActionRunner.runCancellable].
 * Use [ActionRunner.run] when callers should only be able to wait for shared work.
 */
@SubclassOptInRequired(DelicateDataLayerApi::class)
interface CancellableOperation : Operation {
  /**
   * Prevent a queued command from starting or cancel a running command. The call returns
   * immediately. After cleanup, [await] returns [OperationState.Cancelled] and the next command can
   * run. Cancellation skips failure reporting.
   *
   * Safe to call repeatedly from any thread. Completed commands keep their outcome.
   */
  fun cancel()
}

/** Hide cancellation even from callers that try to cast the handle back. */
@OptIn(DelicateDataLayerApi::class)
internal fun Operation.withoutCancel(): Operation = object : Operation by this {}

/**
 * Like [Operation.await], but rethrow the original failure. A cancelled operation returns
 * [OperationState.Cancelled] so the caller can decide whether to continue. A caller that continues
 * either way can drop the result.
 */
@IgnorableReturnValue
suspend fun Operation.awaitOrThrow(): OperationState.Terminal {
  val state = await()
  if (state is OperationState.Failed) {
    throw state.cause
  }
  return state
}

/** A handle whose work ended before anyone got it. Its state never changes. */
@OptIn(DelicateDataLayerApi::class)
private class SettledOperation(terminal: OperationState.Terminal) : Operation {
  override val state: StateFlow<OperationState> = MutableStateFlow(terminal).asStateFlow()
}

/**
 * Await each part concurrently in the caller's context. If a command waits for itself, its own
 * [Operation.await] can reject the wait immediately even when another part is still queued.
 */
@OptIn(DelicateDataLayerApi::class)
private class AllOperation(private val parts: List<Operation>) : Operation {
  override val state: StateFlow<OperationState> =
    DerivedState(
      current = { combinedState(parts.map { it.state.value }) },
      changes = combine(parts.map { it.state }) { combinedState(it.asList()) },
    )

  override suspend fun await(): OperationState.Terminal {
    currentCoroutineContext().ensureActive()
    terminalOf(parts)?.let {
      return it
    }
    val results = coroutineScope { parts.map { async { it.await() } }.awaitAll() }
    return results.combinedTerminal { it }
  }
}

private fun combinedState(states: List<OperationState>): OperationState =
  states.combinedTerminal { state ->
    if (state !is OperationState.Terminal) {
      return if (OperationState.Running in states) {
        OperationState.Running
      } else {
        OperationState.Queued
      }
    }
    state
  }

private fun terminalOf(parts: List<Operation>): OperationState.Terminal? = parts.combinedTerminal {
  it.state.value as? OperationState.Terminal ?: return null
}

/** The first failure in input order, else cancelled if any part was, else succeeded. */
private inline fun <T> Iterable<T>.combinedTerminal(
  stateOf: (T) -> OperationState.Terminal
): OperationState.Terminal {
  var result: OperationState.Terminal = OperationState.Succeeded
  for (part in this) {
    val state = stateOf(part)
    if (result !is OperationState.Failed && state != OperationState.Succeeded) {
      result = state
    }
  }
  return result
}
