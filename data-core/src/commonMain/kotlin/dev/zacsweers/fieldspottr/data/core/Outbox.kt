// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import dev.zacsweers.fieldspottr.data.core.impl.exponentialDelay
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.Flow

/**
 * Controls transient outbox retries and throttles automatic fetches. Return a delay from
 * [delayAfter], or null to stop. [PermanentFailure] always ends delivery. Explicit fetches bypass
 * automatic delays.
 *
 * An outbox reports policy errors and retries with a fallback delay. A query reports a policy
 * exception and uses [maxDelay] or one hour if unbounded. An error outside [Exception] fails the
 * query operation without setting a delay. The original fetch failure is still reported.
 */
interface RetryPolicy {
  /**
   * How long the entry waits after [failure] ended its [attempt]th attempt, counting from 1. Null
   * fails the entry now, which runs its revert. A wait longer than [maxDelay] is cut to it. For a
   * query's fetches, null stops the fetches the query starts on its own until a requested fetch
   * succeeds.
   */
  fun delayAfter(attempt: Int, failure: Throwable): Duration?

  /**
   * The longest wait this policy asks for. The backoff deadline on an entry is wall-clock time, so
   * a deadline written while the device clock was ahead can lie far in the future once the clock is
   * corrected. The outbox never waits on an entry longer than this from when it starts waiting, so
   * such an entry sends once this much time has passed. The default sets no bound.
   */
  val maxDelay: Duration
    get() = Duration.INFINITE

  companion object {
    /**
     * Retries every failure for which [retryable] returns true up to [maxAttempts] attempts in all,
     * waiting [delayFor] the number of the attempt that failed, counting from 1. [maxDelay] bounds
     * the waits as [RetryPolicy.maxDelay] describes.
     */
    operator fun invoke(
      maxAttempts: Int = Int.MAX_VALUE,
      maxDelay: Duration = Duration.INFINITE,
      retryable: (Throwable) -> Boolean = { true },
      delayFor: (attempt: Int) -> Duration,
    ): RetryPolicy = FixedRetryPolicy(maxAttempts, maxDelay, retryable, delayFor)

    /**
     * Doubles the wait from [initial] after each attempt, up to [max]. By default it never gives
     * up, so an entry that keeps failing transiently retries until it sends or the app discards it.
     * Time offline uses no attempts, since drains wait for the network. A backoff deadline that
     * passes while offline sends the entry on reconnect.
     *
     * [maxAttempts] limits the attempts in all, and [retryable] fails the entry at once for a
     * failure that retrying cannot fix, like a 4xx response. Throw [PermanentFailure] from send for
     * the same effect. For a query's fetches, a failure that [retryable] rejects or that reaches
     * [maxAttempts] stops the fetches the query starts on its own until a requested fetch succeeds.
     */
    fun exponential(
      initial: Duration = 1.seconds,
      max: Duration = 5.minutes,
      maxAttempts: Int = Int.MAX_VALUE,
      retryable: (Throwable) -> Boolean = { true },
    ): RetryPolicy {
      require(initial >= Duration.ZERO) { "initial must be nonnegative" }
      return FixedRetryPolicy(maxAttempts, max, retryable) { attempt ->
        exponentialDelay(initial, max, attempt - 1L)
      }
    }
  }
}

/**
 * The policy [RetryPolicy.invoke] and [RetryPolicy.exponential] build: a wait per attempt number, a
 * limit on attempts, and a test of which failures retry.
 */
private class FixedRetryPolicy(
  private val maxAttempts: Int,
  override val maxDelay: Duration,
  private val retryable: (Throwable) -> Boolean,
  private val delayFor: (attempt: Int) -> Duration,
) : RetryPolicy {
  init {
    require(maxAttempts > 0) { "maxAttempts must be positive" }
    require(maxDelay >= Duration.ZERO) { "maxDelay must be nonnegative" }
  }

  override fun delayAfter(attempt: Int, failure: Throwable): Duration? =
    if (attempt >= maxAttempts || !retryable(failure)) {
      null
    } else {
      delayFor(attempt)
    }
}

/**
 * Thrown by a sender's send for a rejection that retrying cannot fix. The entry fails and its key
 * moves on.
 */
class PermanentFailure(message: String, cause: Throwable? = null) : Exception(message, cause) {
  constructor(cause: Throwable) : this(cause.toString(), cause)
}

/**
 * An entry of the outbox [outbox] whose payload this app version cannot decode, like one stored
 * before its payload class changed. [cause] is the decode error. The outbox leaves such an entry
 * out, and its store hands each one on once per store instance, as [OutboxStore.onUndecodable]
 * describes. The outbox reports one of these for each to its sender's failure handler.
 */
class UnreadableEntryException(val outbox: String, val id: EntryId, cause: Throwable) :
  Exception("Outbox $outbox cannot decode the payload of row ${id.value}", cause)

/**
 * Queues writes for delivery by the [OutboxSender] registered for the same [OutboxKey]. Use
 * [DataScope.outbox] for explicit apply and revert callbacks or [DataScope.optimisticStore] for an
 * optimistic query. In-memory stores lose queued work on restart.
 *
 * The sender runs from the moment the scope is created, even before a repository attaches. It sends
 * the oldest eligible entry on each key when online. [RetryPolicy] decides whether a failure should
 * retry. Failed entries remain available for [retry] or [discard] and allow the next entry to send.
 *
 * The sender's failure handler hears a failure for good once. A handle on that entry in the same
 * data scope carries the exception in its failure's cause chain, as long as the outbox still
 * remembers it: until the entry is retried or discarded, for the newest 64 such entries. A handle
 * from another data scope, like one [operation] returns after a restart, knows only the stored
 * text.
 *
 * ```
 * Queued ──> Sending ── accepted ──────────> Sent
 *                ├───── transient failure ─> Queued until retryAt
 *                └───── permanent failure ─> Failed
 * ```
 *
 * The handle owns local changes. Once the insert commits, the sender can start or even finish
 * before [OutboxOperation.stored] completes. If insertion fails, the handle reverts the change.
 *
 * ```
 * enqueue ──> apply(payload, id) ──> insert ──> stored
 *                                     └──────> eligible for delivery
 *
 * attach ──> finish outstanding local work in order per key, even offline
 *            ├── Sent, awaiting commit ──> commit change or reply ──> mark committed
 *            └── Failed, awaiting undo ──> mark reverted ──> revert(payload, id)
 * ```
 *
 * A failed commit retries locally with backoff. Later local commits on that key wait. The sender
 * does not repeat a successful request just because its local commit failed.
 *
 * Delivery can repeat after a crash or an unsuccessful status write. A retry delay that could not
 * be written is written again before the entry sends, so the entry waits for it while the owner
 * lives. Send [EntryId.value] as the server's idempotency key. An operation follows one attempt
 * through its automatic retries. An explicit retry returns a new handle. Use [operation] to
 * reattach after restart. Cancellation of the owner ends its handles and leaves stored entries for
 * the next owner.
 */
@SubclassOptInRequired(DelicateDataLayerApi::class)
interface Outbox<E> {
  /**
   * Entries neither Sent nor Discarded, oldest first. An entry that cannot be decoded is left out,
   * never sends and never blocks another entry. The sender's failure handler hears of it as an
   * [UnreadableEntryException], and every other call treats it as absent.
   */
  val entries: Flow<List<OutboxEntry<E>>>

  /**
   * Applies the local change and inserts the row. An insert failure reverts the change.
   * [OutboxOperation.stored] settles when insertion returns. Delivery can already have started or
   * finished by then. The operation itself follows the send attempt current at that point.
   *
   * With [rejectKey], a queued, sending or failed row holding the same key blocks this call across
   * all lines, even after restart. A rejection runs neither apply nor revert and fails both handles
   * with [CommandRejectedException]. No failure handler hears of it. The check reads the
   * outstanding entries and is serialized within one data scope. Separate scopes can race.
   */
  @IgnorableReturnValue
  fun enqueue(
    payload: E,
    ordering: OutboxOrdering = OutboxOrdering.Serial,
    rejectKey: String? = null,
  ): OutboxOperation

  /**
   * Requeues a failed entry with its attempts reset, or ends a backoff early. The handle follows
   * the entry from here. A retried entry sends before later entries on its key, except an entry the
   * drain has already read as the next to send. That entry goes first, also while it is still
   * stored as Queued, so a retried older change can reach the server after a newer one.
   */
  @IgnorableReturnValue fun retry(id: EntryId): Operation

  /**
   * Discards a queued or failed entry and reverts its optimistic change, unless that already
   * happened. Fails instead when the drainer has already taken the entry, when the entry is sent,
   * or when there is no entry.
   */
  @IgnorableReturnValue fun discard(id: EntryId): Operation

  /**
   * Re-attaches to an entry by id, for example after process death. An unknown or pruned id settles
   * Cancelled.
   */
  fun operation(id: EntryId): Operation
}

/** [Outbox.enqueue] on the line of [key]. */
@IgnorableReturnValue
fun <E> Outbox<E>.enqueue(
  payload: E,
  key: String,
  rejectKey: String? = null,
): OutboxOperation = enqueue(payload, OutboxOrdering.Keyed(key), rejectKey)

/**
 * Follows one entry through delivery and automatic retries. Await [stored] for insertion or this
 * operation for acknowledgement. A fast delivery can finish before [stored] settles.
 * Acknowledgement can also precede local commit and observation.
 *
 * An apply error, insert error or admission rejection fails both handles. Discarding a queued entry
 * cancels delivery. Stopping the owner cancels unsettled handles. Stored entries remain eligible
 * for delivery when a new owner starts.
 */
@SubclassOptInRequired(DelicateDataLayerApi::class)
interface OutboxOperation : Operation {
  /** The id of the entry this handle follows. The outbox makes it before the insert. */
  val id: EntryId

  /**
   * Whether the change reached the store. It succeeds once the entry is written, so the change will
   * send, and in a durable [OutboxStore] it outlives a restart. It fails when the store rejects the
   * entry, and settles Cancelled when the owner stops first. Await it when keeping the change is
   * enough, like a composer that closes once the message is saved.
   */
  val stored: Operation
}
