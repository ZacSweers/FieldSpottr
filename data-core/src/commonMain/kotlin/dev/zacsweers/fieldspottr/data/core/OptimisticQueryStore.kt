// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

/**
 * A [QueryStore] that shows a change before the server confirms it.
 *
 * The store keeps the truth, which is the last value the server sent, and a durable entry for each
 * change that waits. It shows the truth with the waiting changes applied on top. A change shows at
 * once, stays on top of a fetch that lands while it waits, and drops out when the server rejects
 * it. A query over this store sees a plain [QueryStore], and its [QueryState.isSaving] is true
 * while the value shows a change on top of the truth: one that waits, sends, or was sent and is not
 * in the truth yet. A change whose answer could not be read shows as an estimate on a truth marked
 * stale, and not as saving. [data] emits its first value once the outbox's entries have been read,
 * and a failed read is reported and retried.
 *
 * ```
 * mutate(m2)                 data = apply(apply(truth, m1), m2)
 *    |                                   ^
 *    v                                   |
 * entry m2 --> entries [m1, m2] ---------+--> the sender sends m1, then m2, in order per line
 *                                                |
 *                       sent: the store commits it, so the truth takes the server's answer, or
 *                             apply(truth, m) when the server answered with nothing
 *                       rejected: the entry fails, so data shows the truth without it
 * ```
 *
 * Before the server confirms a change, its entry is its only write. The truth changes only when a
 * fetch or a [DataQuery.save] lands or a sent change is committed, so it always holds something the
 * server said. After a restart, the store shows the truth plus the entries that still wait. An
 * entry that the sender sent before this store existed, like in a background drain, keeps showing
 * until the store commits it, which happens once the store is built and a send in flight on the
 * same key has finished. A change this store did not make in this process, like one from before a
 * restart, commits marked stale, since a [DataQuery.save] there may have overlapped it. So the next
 * check fetches the server's value.
 *
 * `apply` runs on the data scope's dispatcher each time the truth or the entries change. Keep it
 * cheap and pure, and idempotent where [DataScope.optimisticStore] asks. The first commits check
 * idempotence, and the first failure goes once to the store's `onFailure` handler, or to the
 * factory's when it has none. An `apply` that throws goes there too, and [data] leaves that change
 * out. It is reported once for as long as the store remembers the change, which lasts until the
 * change is sent, fails or is dropped and the stored rows the store reads have caught up. A store
 * that forgot a change, like after a restart, reports it again.
 *
 * A commit that fails on a store error, like a base store write on a full disk, is reported there
 * too, once per attempt. The change still counts as sent, since the server has it, so its entry
 * stays sent and waits, and the commit runs again after a pause that doubles from 1 second to 1
 * minute and resets once the key's commits all land. The change keeps showing meanwhile. When the
 * base write of a server answer keeps failing for more than ten minutes, [data] shows the `apply`
 * estimate between commit retries. Within one process, a commit whose truth write landed never
 * applies the change again: when only the write that marks the entry committed fails, it is
 * reported to the sender's handler, and a retry repeats that write alone, after the same doubling
 * pause.
 *
 * On the live path, right after the send, the entry is still Sending when that write runs. If it
 * fails there, the entry stays Sending, and [Outbox] sends it again with the same id.
 *
 * Across a restart that guarantee cannot hold. A process that dies after a commit wrote the truth
 * and before the entry was marked committed leaves the entry owed, and the next process commits it
 * again on top of a truth that already holds it. That window, and a fetch that read the server
 * after it took the change but landed before the commit, are why `apply` must be idempotent for a
 * change the store commits itself.
 *
 * Built by [DataScope.optimisticStore], or per key by [DataScope.optimisticStores].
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
 * A change the server has not confirmed yet. [status] is [OutboxStatus.Queued],
 * [OutboxStatus.Sending] or [OutboxStatus.Failed]. A failed change no longer shows in the store's
 * data until it is retried.
 */
data class PendingMutation<M>(
  val id: EntryId,
  val mutation: M,
  val status: OutboxStatus,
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
   * Shows [mutation] in the query data now, stores it as an entry, and sends it after the entries
   * before it on its line. [ordering] picks the line among this value's changes, as
   * [OutboxOrdering] describes, and takes what [Outbox.enqueue] takes. Changes on different lines
   * can apply and commit in either order, so they must commute. A pair that does not can leave the
   * truth wrong until the next fetch. A store whose sender answers with a value takes
   * [OutboxOrdering.Serial] only. A refused [ordering] throws [IllegalArgumentException], stores
   * nothing and leaves the query data as it was.
   *
   * A change that a newer one superseded through [OutboxOrdering.Supersede] leaves the query data
   * like a discarded one. So use `Supersede` for a change that sets a value, since a superseded
   * change that adds to a value is lost.
   *
   * From the moment this returns, each value the query data computes holds the change until it is
   * sent, fails or is dropped, also before its entry is stored. A value computed before this call
   * can still arrive after it. If the entry cannot be stored, the change leaves the query data and
   * the handle fails.
   *
   * The handle follows the entry, and a restart keeps it. It succeeds once sent, fails once
   * rejected for good or out of attempts, and settles Cancelled once discarded. Its
   * [OutboxOperation.stored] settles once the entry is written, for a caller that only needs the
   * change kept.
   *
   * [rejectKey] applies among this value's changes and takes what [Outbox.enqueue] takes. A
   * duplicate may appear briefly until the outbox checks the key. Then it leaves the query data,
   * and the handle fails with a [CommandRejectedException].
   */
  fun mutate(
    mutation: M,
    ordering: OutboxOrdering = OutboxOrdering.Serial,
    rejectKey: String? = null,
  ): OutboxOperation

  /**
   * Changes the server has not confirmed, oldest first: waiting, sending or failed. It lists stored
   * entries only, so a change shows here once its entry is stored, a moment after it shows in the
   * query data. A sent change that waits for its commit is left out, since the server has it. A
   * change that [discard] or [OptimisticQueryStore.clear] dropped leaves the list at once.
   */
  val pending: Flow<List<PendingMutation<M>>>

  /**
   * Sends a failed change again, with its attempts reset, or ends a backoff early. From the moment
   * this returns, each value the query data computes holds the change while the new attempt runs.
   * If the requeue itself fails, like on a store error, the query data shows the change as it stood
   * without this call. A change the server already has, whose commit waits, sends nothing again:
   * the handle succeeds, and the query data keeps showing the change until its commit lands. The
   * handle fails, and nothing changes, for an entry this store knows is another key's.
   */
  fun retry(id: EntryId): Operation

  /**
   * Drops a waiting or failed change. For a change this store made or an entry it has listed, each
   * value the query data computes from the moment this returns lacks it. If the entry cannot be
   * discarded, as when it already sends, the change shows again and the handle fails. The handle
   * fails, and nothing changes, for an entry this store knows is another key's. The store owns the
   * undo, so a discarded change leaves the query data and no caller reverts anything.
   */
  fun discard(id: EntryId): Operation
}

/** Optimistic writes across a keyed collection. Entry IDs identify their originating key. */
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
