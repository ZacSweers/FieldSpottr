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
 * query operation without setting a delay. The query still reports the original fetch failure.
 */
interface RetryPolicy {
  /**
   * How long the entry waits after [failure] ended its [attempt]th attempt, counting from 1. Null
   * fails the entry now, which runs its revert. A wait longer than [maxDelay] is cut to it. The
   * outbox doesn't call this for a send that failed while the device was offline. For a query's
   * fetches, null stops the fetches the query starts on its own until a requested fetch or a save
   * succeeds, or until the device is back online after a failure made offline.
   */
  fun delayAfter(attempt: Int, failure: Throwable): Duration?

  /**
   * The longest wait this policy asks for. The default sets no bound.
   *
   * The backoff deadline on an entry is wall-clock time, so a deadline written while the device
   * clock was ahead can lie far in the future once the clock is corrected. The outbox never waits
   * on an entry longer than this from when it starts waiting, so such an entry sends once this much
   * time has passed.
   */
  val maxDelay: Duration
    get() = Duration.INFINITE

  companion object {
    /**
     * Retries every failure for which [retryable] returns true, up to [maxAttempts] attempts in
     * all. [delayFor] gets the number of the attempt that failed, counting from 1, and returns the
     * wait. [maxDelay] caps the wait as [RetryPolicy.maxDelay] describes.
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
     * Time offline uses no attempts, since drains wait for the network. A send that fails while the
     * device is offline uses no attempt and no wait, and the entry sends again on reconnect. A
     * backoff deadline that passes while offline sends the entry on reconnect.
     *
     * [maxAttempts] limits the attempts in all, and [retryable] fails the entry at once for a
     * failure that retrying can't fix, like a 4xx response. Throw [PermanentFailure] from send for
     * the same effect. For a query's fetches, a failure that [retryable] rejects or that reaches
     * [maxAttempts] stops the fetches the query starts on its own, as [delayAfter] describes.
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
 * Thrown by a sender's send for a rejection that retrying can't fix. The entry fails and its key
 * moves on.
 */
class PermanentFailure(message: String, cause: Throwable? = null) : Exception(message, cause) {
  constructor(cause: Throwable) : this(cause.toString(), cause)
}

/**
 * An entry of the outbox [outbox] whose payload this app version can't decode, like one stored
 * before its payload class changed. [cause] is the decode error. The outbox leaves such an entry
 * out. Each store object reports it once, as [OutboxStore.onUndecodable] describes, and the outbox
 * passes it to the sender's failure handler as this exception.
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
 * When an entry fails for good, the sender's failure handler hears of it once. An operation on that
 * entry in the same data scope carries the exception in its failure's cause chain while the outbox
 * still remembers it. The outbox remembers the newest 64 such entries, each until it's retried or
 * discarded. An operation from another data scope, like one [operation] returns after a restart,
 * knows only the stored text.
 *
 * ```
 * Queued ──> Sending ── accepted ──────────> Sent
 *                ├───── transient failure ─> Queued until retryAt
 *                ├───── failure offline ───> Queued until reconnect
 *                └───── permanent failure ─> Failed
 * ```
 *
 * The outbox handle owns local changes. Once the insert commits, the sender can start or even
 * finish before [OutboxOperation.stored] completes. If insertion fails, the handle reverts the
 * change.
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
 * doesn't repeat a successful request just because its local commit failed.
 *
 * Delivery can repeat after a crash or an unsuccessful status write. Send [EntryId.value] as the
 * server's idempotency key. When the outbox can't write a retry delay, it writes it again before
 * the entry sends, so the entry still waits while the owner lives.
 *
 * An operation follows one attempt through its automatic retries. An explicit [retry] returns a new
 * operation. Use [operation] to reattach after a restart. Cancelling the owner cancels its
 * unsettled operations and leaves stored entries for the next owner.
 */
@SubclassOptInRequired(DelicateDataLayerApi::class)
interface Outbox<E> {
  /**
   * Entries neither Sent nor Discarded, oldest first. An entry that can't be decoded is left out,
   * never sends and never blocks another entry. The sender's failure handler hears of it as an
   * [UnreadableEntryException], and every other call treats it as absent.
   */
  val entries: Flow<List<OutboxEntry<E>>>

  /**
   * Applies the local change and inserts the row. If the insert fails, the outbox reverts the
   * change.
   *
   * [OutboxOperation.stored] settles when insertion returns, and delivery can already have started
   * or finished by then. The operation itself follows the send attempt current at that point.
   *
   * With [rejectKey], a queued, sending or failed row holding the same key blocks this call across
   * all lines, even after restart. A rejection runs neither apply nor revert and fails both handles
   * with [CommandRejectedException]. No failure handler hears of it.
   *
   * The check reads the outstanding entries. Checks within one data scope run one at a time, but
   * separate scopes can race.
   */
  @IgnorableReturnValue
  fun enqueue(
    payload: E,
    ordering: OutboxOrdering = OutboxOrdering.Serial,
    rejectKey: String? = null,
  ): OutboxOperation

  /**
   * Requeues a failed entry with its attempts reset, or ends a backoff early. The handle follows
   * the entry from here.
   *
   * If the entry's revert ran, this applies the local change again first, and a failed apply or
   * requeue leaves the entry failed and its change reverted.
   *
   * A retried entry sends before later entries on its key, with one exception. An entry the drain
   * has already picked to send next goes first, even while it's still stored as Queued, so a
   * retried older change can reach the server after a newer one.
   */
  @IgnorableReturnValue fun retry(id: EntryId): Operation

  /**
   * Discards a queued or failed entry and reverts its optimistic change, unless that already
   * happened. Fails instead when the drainer has already taken the entry, when the entry is sent,
   * or when there's no entry.
   */
  @IgnorableReturnValue fun discard(id: EntryId): Operation

  /**
   * Reattaches to an entry by id, for example after process death. For an unknown or pruned id, the
   * operation settles Cancelled.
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
 * operation for acknowledgement. A fast delivery can finish before [stored] settles. The
 * acknowledgement can also arrive before the local commit and before a collector sees the result.
 *
 * An apply error, insert error or admission rejection fails both handles. Discarding a queued entry
 * cancels delivery. Stopping the owner cancels unsettled handles, but stored entries remain
 * eligible for delivery when a new owner starts.
 */
@SubclassOptInRequired(DelicateDataLayerApi::class)
interface OutboxOperation : Operation {
  /** The id of the entry this handle follows. The outbox makes it before the insert. */
  val id: EntryId

  /**
   * Whether the change reached the store. Await it when keeping the change is enough, like a
   * composer that closes once the message is saved.
   *
   * It succeeds once the entry is stored, so the change will send. In a durable [OutboxStore], the
   * entry outlives a restart. It fails when nothing was stored, as after an apply error, an insert
   * error or a rejection, and settles Cancelled when the owner stops first.
   */
  val stored: Operation
}
