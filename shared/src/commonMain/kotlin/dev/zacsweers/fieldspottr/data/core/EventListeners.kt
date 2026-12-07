// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import kotlin.time.Instant

/**
 * Builds the listeners that hear what a data scope's queries and outboxes do, like whether work
 * waits in a line, runs or waits to retry. Pass one to [DataScope.Factory]. Each method runs when
 * its part is built, and the part reports to the listener it returns. A part whose listener is the
 * `None` default does no listener work. A runner takes its [ActionListener] when it is built, like
 * from [DataScope.newActionRunner].
 *
 * ```
 * val listeners =
 *   object : EventListeners {
 *     override fun query(name: String?, key: Any?): QueryListener =
 *       object : QueryListener {
 *         override fun fetchEnd(outcome: QueryListener.FetchOutcome) {
 *           log("fetch $name $key: $outcome")
 *         }
 *       }
 *   }
 * ```
 *
 * Callbacks run on the thread where the event happens, which can be the caller's thread or any
 * thread of the data scope's dispatcher. So a listener must be safe to call from any thread, must
 * return fast and must never block. Events from two threads can arrive in either order.
 *
 * A callback that throws does not stop the part. The exception goes where a failure handler's throw
 * goes, as [DataScope.Factory] describes. A method here that throws fails the call that builds the
 * part.
 */
interface EventListeners {
  /**
   * The listener of a query built with [name]. [key] is the query's key in a set from
   * [DataScope.keyed], and null for a query from [DataScope.query]. A keyed set calls this each
   * time it builds a key's query, also after it dropped that key's last one. Callers that race to
   * build a key's query can each call it, and only one of those queries runs and reports.
   */
  fun query(name: String?, key: Any?): QueryListener = QueryListener.None

  /** The listener of the outbox whose [OutboxKey.name] is [name]. */
  fun outbox(name: String): OutboxListener = OutboxListener.None

  companion object {
    /** Builds no listeners. */
    val None: EventListeners = object : EventListeners {}
  }
}

/**
 * Hears the commands of one [ActionRunner], which takes it when it is built. Its callbacks follow
 * the rules in [EventListeners].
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
 * Hears one [DataQuery]. A query runs its checks, fetches, invalidations and saves one at a time as
 * commands, and reports each one as [ActionListener] describes. A fetch reports between the start
 * and the end of its command. A forced fetch that a newer one replaced ends `Cancelled` in
 * [commandEnd], while its handle follows the newer fetch.
 */
interface QueryListener : ActionListener {
  /**
   * The query calls its fetch. [forced] is true for a forced request and for a check that one took
   * over.
   */
  fun fetchStart(forced: Boolean) {}

  /** The fetch that last reported [fetchStart] ended as [outcome]. */
  fun fetchEnd(outcome: FetchOutcome) {}

  /**
   * A failed fetch that the query started on its own opened a hold-off. The query starts no fetch
   * on its own before [until]. A null [until] means the retry policy declined the failure, so the
   * hold-off lasts until a requested fetch or a save succeeds.
   */
  fun holdOffStart(until: Instant?) {}

  /** How a fetch ended. */
  enum class FetchOutcome {
    /**
     * The fetch wrote its value to the store, also one marked stale after a newer `invalidate()`
     * call. A store that holds a newer value keeps it, as [QueryStore.writeFetched] describes.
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
 * Hears one outbox. Entries on one key send one at a time. An entry stored before this data scope
 * was created reports no [entryQueued]. An entry that [OptimisticQueryStore.clear] drops before its
 * commit reports no [entryCommitted], and its [sendEnd] tells only how the send ended.
 */
interface OutboxListener {
  /** `enqueue` stored entry [id]. */
  fun entryQueued(id: EntryId) {}

  /**
   * The sender sends [id]. [attempt] counts from 1 since the entry was enqueued, or since `retry`
   * requeued it after it failed.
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

    /** The send failed, and the entry sends again after a wait. */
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
