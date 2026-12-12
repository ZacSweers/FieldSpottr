// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

/**
 * Projects outstanding mutations over a confirmed base value. Create one with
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
 * applies the change to the base or uses the server's replacement value. A permanently failed entry
 * stays in [pending] for retry or discard and no longer affects the visible value.
 *
 * Reads wait for the initial outbox snapshot. Pending changes survive overlapping fetches. After a
 * restart, durable entries rebuild the projection.
 *
 * A change this store did not make in this process, like one from before a restart, commits marked
 * stale, since a [DataQuery.save] there may have overlapped it. So the next check fetches the
 * server's value.
 *
 * Keep the reducer pure and cheap. For acknowledgements without a replacement value, applying the
 * same mutation twice must give the same result. A restart between the base write and the commit
 * marker can repeat that write. A throwing reducer is reported and skipped. An unreadable reply
 * leaves an estimate on a stale record so the next fetch can reconcile it.
 */
@SubclassOptInRequired(DelicateDataLayerApi::class)
interface OptimisticQueryStore<T, M> : QueryStore<T>, Mutations<M> {
  /**
   * Removes the truth and drops every change the server has not confirmed, so nothing sends later,
   * as on logout. Once this returns, each value [data] computes lacks the dropped changes. A send
   * already in flight may still reach the server, but its result is ignored and its handle settles
   * Cancelled. A change still being stored is dropped once it is in. When a store write fails part
   * way, this throws, and the changes dropped so far stay dropped.
   */
  override suspend fun clear()
}

/**
 * A change the server has not confirmed yet. A failed change no longer shows in the store's data
 * until it is retried.
 */
data class PendingMutation<M>(
  val id: EntryId,
  val mutation: M,
  val status: OutboxStatus.Unsettled,
  /** Transient failures so far. */
  val attempts: Int = 0,
  val lastError: String? = null,
  /** When the current backoff ends, or null when not backing off. */
  val retryAt: Instant? = null,
)

/**
 * One [OptimisticQueryStore] per key, all sharing one set of entries. Pass it as the store of a
 * [DataScope.keyed] query, and call [mutate] with the key. With [OutboxOrdering.Serial], entries
 * for one key send in order. Keys do not wait on each other.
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

/**
 * The server's answer to one send, from the `deliver` function of [deliveringSender]. [sender] and
 * [exchangingSender] build it, so only a sender that mixes the two needs it.
 */
sealed interface Delivery<out T> {
  /** Nothing. The change is applied to the truth with `apply`. */
  data object Acknowledged : Delivery<Nothing>

  /** The value the server holds now. It replaces the truth as fresh data. */
  data class Replaced<T>(val value: T) : Delivery<T>
}

/** Optimistic writes and delivery controls shared by a store and its query. */
@SubclassOptInRequired(DelicateDataLayerApi::class)
interface Mutations<M> {
  /**
   * Show [mutation] immediately and queue it for delivery. An already computed value can still
   * arrive first. A failed insert, rejection, discard or supersession removes the change from the
   * projection. [rejectKey] is checked during enqueue, so a duplicate can appear briefly.
   *
   * [ordering] defaults to serial delivery. Independent lines must commute. Use supersession only
   * for absolute assignments. With a sender that answers with a value, an ordering other than
   * [OutboxOrdering.Serial] throws [IllegalArgumentException], stores nothing and leaves the data
   * as it was.
   *
   * Await [OutboxOperation.stored] for insertion or the returned operation for acknowledgement.
   * Only persisted entries survive a restart. The handle succeeds once sent, fails once rejected
   * for good or out of attempts, and settles Cancelled once the change is discarded or its data
   * scope ends.
   */
  fun mutate(
    mutation: M,
    ordering: OutboxOrdering = OutboxOrdering.Serial,
    rejectKey: String? = null,
  ): OutboxOperation

  /**
   * Stored queued, sending and failed changes, oldest first. A mutation can appear in the projected
   * value before insertion and disappear from this list before local commit.
   */
  val pending: Flow<List<PendingMutation<M>>>

  /**
   * Retry a failed change or end its backoff early. A retry resets the attempt count and restores
   * the optimistic change. A failed requeue restores the previous state. If only the local commit
   * is outstanding, the operation succeeds without sending again. The handle fails, and nothing
   * changes, for an entry this store knows is another key's.
   */
  fun retry(id: EntryId): Operation

  /**
   * Drop a queued or failed change. Known changes leave the projection immediately. A failed
   * discard restores the change. The handle fails, and nothing changes, for an entry this store
   * knows is another key's.
   */
  fun discard(id: EntryId): Operation
}

/** Optimistic writes across a keyed collection. Each entry records its key. */
@SubclassOptInRequired(DelicateDataLayerApi::class)
interface KeyedMutations<K : Any, M> {
  /**
   * [OptimisticQueryStore.mutate] on [key]'s store, with [ordering] and [rejectKey] among [key]'s
   * changes. So a reject key on one key never rejects a change on another.
   */
  fun mutate(
    key: K,
    mutation: M,
    ordering: OutboxOrdering = OutboxOrdering.Serial,
    rejectKey: String? = null,
  ): OutboxOperation

  /**
   * [key]'s changes the server has not confirmed, oldest first, from stored entries only. A change
   * that [discard] or [OptimisticQueryStore.clear] dropped leaves the list at once.
   */
  fun pending(key: K): Flow<List<PendingMutation<M>>>

  /**
   * How many changes across every key the server has not confirmed, for a sync badge. It counts
   * stored entries only, and no sent change that waits for its commit. A change that [discard] or
   * [OptimisticQueryStore.clear] dropped leaves the count at once.
   */
  val pendingCount: Flow<Int>

  /** [OptimisticQueryStore.retry] for an entry from any key. */
  fun retry(id: EntryId): Operation

  /** [OptimisticQueryStore.discard] for an entry from any key. */
  fun discard(id: EntryId): Operation
}
