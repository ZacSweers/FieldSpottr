// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import kotlin.time.Instant

/**
 * Hears the commands of one [ActionRunner], which takes it when it's built.
 *
 * Callbacks run on the thread where the event happens, which can be the caller's thread or any
 * thread of the scope that runs the work. So a listener must be safe to call from any thread, must
 * return fast and must never block. Events from two threads can arrive in either order.
 *
 * A callback that throws doesn't stop the runner, query or outbox it listens to. The exception goes
 * to the `CoroutineExceptionHandler` of the scope that runs the work, or else to the platform's
 * uncaught exception handler.
 */
interface ActionListener {
  /**
   * A call to `run` or `runCancellable` added a command, with the handle the call returns. A call
   * that joined a command or was rejected adds none.
   */
  fun commandQueued(operation: Operation) {}

  /** The command's turn came, and its block starts. */
  fun commandStart(operation: Operation) {}

  /** The command ended as [state]. One that ended before its turn reports no [commandStart]. */
  fun commandEnd(operation: Operation, state: OperationState.Terminal) {}

  companion object {
    /** Hears nothing. */
    val None: ActionListener = object : ActionListener {}
  }
}

/**
 * Hears one [DataQuery], which takes it when it's built. Its callbacks follow the rules in
 * [ActionListener].
 *
 * A query runs its checks, fetches, invalidations and saves one at a time as commands, and reports
 * each one as [ActionListener] describes. The command of a save with an `afterSave` ends after that
 * block has run, so the next command can start before it ends.
 *
 * A fetch reports between the start and the end of its command. A forced fetch that a newer one
 * replaced ends `Cancelled` in [commandEnd], while its handle follows the newer fetch.
 */
interface QueryListener : ActionListener {
  /**
   * The query calls its fetch. [forced] is true for a forced request and for a check that one took
   * over. In a [QueryGroup], one report covers the wait for writes and every run of the fetch.
   */
  fun fetchStart(forced: Boolean) {}

  /** The fetch that last reported [fetchStart] ended as [outcome]. */
  fun fetchEnd(outcome: FetchOutcome) {}

  /**
   * A fetch that the query started on its own failed, and a hold-off began. The query starts no
   * other fetch on its own before [until]. A null [until] means the retry policy declined the
   * failure, so the hold-off lasts until a requested fetch or a save succeeds.
   */
  fun holdOffStart(until: Instant?) {}

  /** How a fetch ended. */
  enum class FetchOutcome {
    /**
     * The fetch wrote its value to the store. That includes a value marked stale after a newer
     * `invalidate()` call. A store that holds a newer value keeps it, as [QueryStore.writeFetched]
     * describes.
     */
    Stored,

    /**
     * A forced request replaced the fetch. A fetch replaced during its store write may have stored
     * its value already.
     */
    Superseded,

    /** The fetch or the store write threw. The query's failure handler has the cause. */
    Failed,

    /**
     * The owner stopped, or the fetch cancelled itself. A fetch stopped during its store write may
     * have stored its value already.
     */
    Cancelled,
  }

  companion object {
    /** Hears nothing. */
    val None: QueryListener = object : QueryListener {}
  }
}

/**
 * Hears one outbox. Its callbacks follow the rules in [ActionListener], and entries on one key send
 * one at a time.
 *
 * Some entries skip a callback. An entry stored before this data scope was created reports no
 * [entryQueued]. An entry that [OptimisticQueryStore.clear] drops before its commit reports no
 * [entryCommitted], and its [sendEnd] tells only how the send ended.
 */
interface OutboxListener {
  /**
   * Create a listener for each named outbox. For example, log the outcome of each send attempt.
   *
   * ```kotlin
   * val listeners = OutboxListener.Factory { name ->
   *   object : OutboxListener {
   *     override fun sendEnd(id: EntryId, attempt: Int, outcome: OutboxListener.SendOutcome) {
   *       log("send $name ${id.value} #$attempt $outcome")
   *     }
   *   }
   * }
   * val factory = DataScope.Factory(onFailure = ::reportFailure, listeners = listeners)
   * ```
   *
   * Throwing from [outbox] fails scope creation. Listener callbacks follow the rules in
   * [ActionListener].
   */
  fun interface Factory {
    /** The listener of the outbox named [name]. Called once when the data scope is created. */
    fun outbox(name: String): OutboxListener

    companion object {
      /** Builds no listeners. */
      val None = Factory { OutboxListener.None }
    }
  }

  /** `enqueue` stored entry [id]. */
  fun entryQueued(id: EntryId) {}

  /**
   * The sender sends [id]. [attempt] counts from 1 since the entry was enqueued, or since `retry`
   * requeued it after it failed. A send that failed offline spends no attempt, so the next send
   * reports the same number.
   */
  fun sendStart(id: EntryId, attempt: Int) {}

  /** The send of [id] ended as [outcome]. */
  fun sendEnd(id: EntryId, attempt: Int, outcome: SendOutcome) {}

  /**
   * The handle took the sent entry [id] into its local state. Until then a sent entry waits for a
   * handle to attach, or for a failed commit to run again.
   */
  fun entryCommitted(id: EntryId) {}

  /** Entry [id] was discarded unsent, by `discard` or by a newer entry that superseded it. */
  fun entryDiscarded(id: EntryId) {}

  /** How a send ended. */
  enum class SendOutcome {
    /** The server took the entry. [entryCommitted] follows once the handle commits it. */
    Accepted,

    /**
     * The send failed, and the entry sends again after a wait, or on reconnect when the device was
     * offline as the send failed.
     */
    RetryScheduled,

    /** The entry failed for good. It stays failed until `retry` or `discard`. */
    Failed,

    /**
     * The owner stopped during the send. The next data scope with the sender sends the entry again.
     */
    Cancelled,
  }

  companion object {
    /** Hears nothing. */
    val None: OutboxListener = object : OutboxListener {}
  }
}
