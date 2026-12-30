// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

/**
 * Shows the confirmed base value with the outstanding changes applied on top. Create one with
 * [DataScope.optimisticStore]. Use it directly or pass it to [DataScope.query] to expose reads,
 * saves and mutations through one [OptimisticDataQuery].
 *
 * Each read applies outstanding changes in order. For two changes the visible value is
 * `apply(apply(base, first), second)`. For example, suppose the user adds two favorites while
 * offline. The server later accepts one and rejects the other.
 *
 * ```
 *                            base       visible       pending
 * initial read               {A}        {A}           none
 * mutate(add B)              {A}        {A, B}        +B
 * mutate(add C)              {A}        {A, B, C}     +B, +C
 * commit B                   {A, B}     {A, B, C}     +C
 * server rejects C           {A, B}     {A, B}        +C (failed)
 * ```
 *
 * The server can acknowledge a change before the store commits it locally. At commit, the store
 * applies the change to the base or uses the server's replacement value. After that, a direct edit
 * or removal of the base value shows as it is. A permanently failed entry stays in [pending] for
 * retry or discard and no longer affects the visible value.
 *
 * Reads wait for the initial outbox snapshot. Pending changes survive overlapping fetches, and
 * durable entries rebuild the visible value after a restart.
 *
 * When the store commits a change it didn't make in this process, like one from before a restart,
 * it marks the value stale, since a [DataQuery.save] there may have overlapped the change. So the
 * next check fetches the server's value.
 *
 * `apply` must be cheap and have no side effects. For acknowledgements without a replacement value,
 * applying the same change twice must give the same result, because a restart between the base
 * write and the commit marker can repeat that write.
 *
 * When `apply` throws, the store reports it and skips the change. When a reply is unreadable, the
 * store leaves an estimate on a stale record so the next fetch can reconcile it.
 */
@SubclassOptInRequired(DelicateDataLayerApi::class)
interface OptimisticQueryStore<T, M> : QueryStore<T>, Mutations<M> {
  /**
   * Clears the base value and drops every change the server hasn't confirmed, so nothing sends
   * later. Use it on logout, for example. After this returns, every new value [data] computes
   * leaves out the dropped changes.
   *
   * A send already in flight may still reach the server, but the store ignores its result and its
   * handle settles Cancelled. If a change is still being inserted, the store drops it once its
   * insert returns. When a store write fails partway, this throws, and the changes dropped so far
   * stay dropped.
   */
  override suspend fun clear()
}

/**
 * A change the server hasn't confirmed yet. A failed change no longer shows in the store's data
 * until it's retried.
 */
data class PendingMutation<out M>(
  val id: EntryId,
  val mutation: M,
  val status: OutboxStatus.Unsettled,
  /** Failed sends so far, counted as [OutboxEntry.attempts] describes. */
  val attempts: Int = 0,
  val lastError: String? = null,
  /** When the current backoff ends, or null when not backing off. */
  val retryAt: Instant? = null,
)

/**
 * One [OptimisticQueryStore] per key, all sharing one set of entries. Pass it as the store of a
 * [DataScope.keyed] query, and call [mutate] with the key. With [OutboxOrdering.Serial], entries
 * for one key send in order. Keys don't wait on each other.
 */
@SubclassOptInRequired(DelicateDataLayerApi::class)
interface OptimisticQueryStores<K : Any, T, M> :
  (K) -> OptimisticQueryStore<T, M>, KeyedMutations<K, M>

/**
 * One entry of the outbox of an [OptimisticQueryStores] set: the key and the change. The set's
 * [OutboxKey] has this as its payload type, so its sender gets the key with the change. A single
 * [OptimisticQueryStore] has no key, and its entries hold the change itself.
 */
@Serializable data class KeyedMutation<K, M>(val key: K, val mutation: M)

/** Optimistic writes and delivery controls shared by a store and its query. */
@SubclassOptInRequired(DelicateDataLayerApi::class)
interface Mutations<M> {
  /**
   * Show [mutation] immediately and queue it for delivery. An already computed value can still
   * arrive first. A failed insert, rejection, discard or supersession removes the change from the
   * visible value. The outbox checks [rejectKey] during enqueue, so a duplicate can appear briefly.
   *
   * [ordering] defaults to serial delivery. Changes on independent lines must give the same result
   * in either order. Use supersession only for absolute assignments.
   *
   * When the sender can answer with a value, use [OutboxOrdering.Serial]. Any other ordering then
   * throws [IllegalArgumentException], stores nothing and leaves the data as it was.
   *
   * Await [OutboxOperation.stored] for insertion or the returned operation for acknowledgement. The
   * returned handle succeeds once the change is sent, fails once it's rejected for good or out of
   * attempts, and settles Cancelled once it's discarded or its data scope ends. Only entries in a
   * durable store survive a restart.
   */
  @IgnorableReturnValue
  fun mutate(
    mutation: M,
    ordering: OutboxOrdering = OutboxOrdering.Serial,
    rejectKey: String? = null,
  ): OutboxOperation

  /**
   * Stored queued, sending and failed changes, oldest first. A mutation can appear in the visible
   * value before insertion. Once the server takes a change, it stays listed as sending while the
   * store's first try at its local commit runs, and leaves the list when that try returns or
   * throws. So it can leave before a local commit that failed, or one that waits behind an older
   * change's commit.
   */
  val pending: Flow<List<PendingMutation<M>>>

  /**
   * Retry a failed change, or end the backoff of a queued one early. Retrying a failed change
   * resets its attempt count and shows the change again. A failed requeue restores the previous
   * state.
   *
   * If only the local commit is outstanding, the operation succeeds without sending again. If this
   * store knows that the entry belongs to another key, the handle fails and nothing changes.
   */
  @IgnorableReturnValue fun retry(id: EntryId): Operation

  /**
   * Drop a queued or failed change. Known changes leave the visible value immediately. A failed
   * discard restores the change. If this store knows that the entry belongs to another key, the
   * handle fails and nothing changes.
   */
  @IgnorableReturnValue fun discard(id: EntryId): Operation
}

/** Optimistic writes across a keyed collection. Each entry records its key. */
@SubclassOptInRequired(DelicateDataLayerApi::class)
interface KeyedMutations<K : Any, M> {
  /**
   * Calls [OptimisticQueryStore.mutate] on [key]'s store. [ordering] and [rejectKey] apply only
   * among [key]'s changes, so a reject key on one key never rejects a change on another.
   */
  @IgnorableReturnValue
  fun mutate(
    key: K,
    mutation: M,
    ordering: OutboxOrdering = OutboxOrdering.Serial,
    rejectKey: String? = null,
  ): OutboxOperation

  /**
   * [key]'s changes the server hasn't confirmed, oldest first, from stored entries only. A change
   * that [discard] or [OptimisticQueryStore.clear] dropped leaves the list at once.
   */
  fun pending(key: K): Flow<List<PendingMutation<M>>>

  /**
   * How many changes across every key the server hasn't confirmed, for a sync badge. It counts
   * stored entries only and leaves out a sent change that waits for its commit. A change that
   * [discard] or [OptimisticQueryStore.clear] dropped leaves the count at once.
   */
  val pendingCount: Flow<Int>

  /** [OptimisticQueryStore.retry] for an entry from any key. */
  @IgnorableReturnValue fun retry(id: EntryId): Operation

  /** [OptimisticQueryStore.discard] for an entry from any key. */
  @IgnorableReturnValue fun discard(id: EntryId): Operation
}
