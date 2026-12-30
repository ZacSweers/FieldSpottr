// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.impl

import dev.zacsweers.fieldspottr.data.core.DelicateDataLayerApi
import dev.zacsweers.fieldspottr.data.core.Delivery
import dev.zacsweers.fieldspottr.data.core.EntryId
import dev.zacsweers.fieldspottr.data.core.Fetched
import dev.zacsweers.fieldspottr.data.core.KeepsStored
import dev.zacsweers.fieldspottr.data.core.KeyedMutation
import dev.zacsweers.fieldspottr.data.core.Operation
import dev.zacsweers.fieldspottr.data.core.OperationState
import dev.zacsweers.fieldspottr.data.core.OptimisticQueryStore
import dev.zacsweers.fieldspottr.data.core.OptimisticQueryStores
import dev.zacsweers.fieldspottr.data.core.OutboxEntry
import dev.zacsweers.fieldspottr.data.core.OutboxOperation
import dev.zacsweers.fieldspottr.data.core.OutboxOrdering
import dev.zacsweers.fieldspottr.data.core.OutboxStatus
import dev.zacsweers.fieldspottr.data.core.OutboxStore
import dev.zacsweers.fieldspottr.data.core.PendingMutation
import dev.zacsweers.fieldspottr.data.core.PermanentFailure
import dev.zacsweers.fieldspottr.data.core.QueryStore
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlin.concurrent.atomics.update
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.collections.immutable.PersistentSet
import kotlinx.collections.immutable.persistentHashMapOf
import kotlinx.collections.immutable.persistentHashSetOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combineTransform
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * [OptimisticQueryStores] over one outbox, whose rows live in [rows]. Each key's store is a view:
 * the key's base store, its truth, with the key's changes in flight applied on top.
 *
 * Views read the rows through one shared subscription to the row list, which can lag the store by
 * any time. So a view trusts what this set did or learned itself over the list. The set knows a
 * change by the id of its row, which [mutate] makes before the insert and its commit record keeps.
 *
 * For each change it touched, the set keeps what it last did or learned in [OptimisticState.known],
 * or as a commit record in [OptimisticState.committed]. A view decides each such change from that
 * alone. It uses the list only for rows the set knows nothing about, like rows from an earlier
 * process, and [OptimisticProjection.plan] orders the visible changes.
 *
 * |State            |Settled by                        |View applies|Forgotten when           |
 * |-----------------|----------------------------------|------------|-------------------------|
 * |Pending          |[mutate]                          |the change  |never, it only moves on  |
 * |HandedOff        |the owner stopping mid-attempt    |the change  |list shows row, or passed|
 * |Sent             |an attempt that sent, no record   |the change  |passed                   |
 * |CommittedMutation|the commit after a send (a record)|the record  |expired                  |
 * |Failed           |an attempt that failed for good   |nothing     |list shows Failed, passed|
 * |Dropped          |[discard], [clear], a supersede,  |nothing     |passed                   |
 * |                 |a commit whose [apply] threw, or  |            |                         |
 * |                 |a handle Cancelled, owner active  |            |                         |
 *
 * "Passed" means the list showed the row and a later list lacks it. The states work like this:
 * - Pending moves on when its commit records it, when its attempt ends, or when [discard], [clear]
 *   or a newer change that supersedes it drops it.
 * - Dropped is final.
 * - HandedOff means the owner's scope stopped and the row waits for the next owner.
 * - Sent means the server has the change and its commit hasn't landed, like a commit that failed on
 *   a store error and runs again later.
 *
 * A change whose insert failed, or whose owner stopped before the insert, has no row, and the set
 * forgets it at once.
 *
 * A running [retry] or [discard] call puts a provisional [MutationMark] over the settled state, as
 * [KnownMutation] describes. The set never forgets a change with a mark. When the last mark goes,
 * the change's forget rule applies at once. If the list has already passed the row, the set forgets
 * the change then, since no later list may come.
 *
 * HandedOff, Failed and Dropped expire [RECORD_LIFETIME] after the change entered them, for a row
 * the list never shows. HandedOff shows a change, so a timer in the set's scope ends it and its
 * bound holds on an idle set. Failed and Dropped show nothing, so the set checks their expiry only
 * on each new list, commit and fetch write.
 *
 * The set checks commit records only on each commit and fetch write, so an idle set keeps them
 * until its next one. The forget rules make sure the list has caught up with the set first, so the
 * list then agrees with what the set knew.
 *
 * A sent change reaches the truth in two writes, the base store's and the row's status, and no
 * store makes them atomic. Meanwhile a fetch that started before the send can land with a value
 * that lacks the change. So a view shows the change from its [CommittedMutation] record in place of
 * its row.
 *
 * Two cases fall outside the records, which is why [apply] must be idempotent, as [checkIdempotent]
 * describes. With several lines on one value, a change's own commit write can fail, another line's
 * commit can carry the change into the truth, and then the change's own retry applies it again.
 *
 * Once a commit's write returned, its change landed. Another writer can then edit or remove the
 * row, and views and later commits take the row as it is. A row from another writer's fetch that
 * read the server before the send still gets the change back.
 *
 * The query's fetch and the outbox's commit both write a key's truth, and they take turns on the
 * key's [Base.lock].
 */
@OptIn(DelicateDataLayerApi::class, ExperimentalAtomicApi::class, ExperimentalUuidApi::class)
internal class RealOptimisticQueryStores<K : Any, T, M>(
  /**
   * The data scope that built this set. The set reads only whether it's active, to tell a cancelled
   * attempt that stopped with the scope (HandedOff) from a dropped row (Dropped).
   */
  private val owner: CoroutineScope,
  private val rows: OutboxStore<KeyedMutation<K, M>>,
  /** Joins this set to the outbox engine over [rows] as its handle, once, to build [outbox]. */
  attach: (RowOwner<KeyedMutation<K, M>>) -> OwnedRows<KeyedMutation<K, M>>,
  /**
   * The default line of a key's rows, which a [OutboxOrdering.Keyed] change extends. Keys that are
   * equal must give the same line, so they share one order however their `toString` reads.
   */
  private val orderKey: (K) -> String,
  /**
   * Whether the sender can answer with a value. Such a set takes [OutboxOrdering.Serial] only,
   * since two lines could commit their answers out of order and an older answer would replace a
   * newer one.
   */
  private val replies: Boolean,
  private val base: (key: K) -> QueryStore<T>,
  private val apply: (current: T?, mutation: M) -> T?,
  /** The clock the queries' fetch times come from, so a send time compares against them. */
  private val clock: Clock,
  /**
   * Hears an [apply] that isn't idempotent, an [apply] that throws, a failed commit, a failure to
   * read the row list, and a cleanup that failed after a fetch write.
   */
  private val onFailure: (Throwable) -> Unit,
  /**
   * The context each view computes its overlay in: the data scope's dispatcher with no job
   * attached. So [apply] runs there whatever dispatcher a collector uses, such as the main
   * thread's.
   */
  private val context: CoroutineContext,
) : OptimisticQueryStores<K, T, M> {
  private val state = MutableStateFlow(OptimisticState<K, T, M>())
  private val projection = OptimisticProjection<K, T, M>(apply, ::reportApply)
  // Whether the set has reported an apply that isn't idempotent. Once is enough to fix it.
  private val reportedApply = AtomicBoolean(false)
  private val idempotenceChecks = AtomicInt(0)
  // One base store per key. The key's views and its commits share it, so a store that keeps state
  // of its own, like one that caches what it loaded, sees every write. This set keeps it for as
  // long as the set lives, as optimisticStores promises. Updated by compare-and-set only.
  private val bases = AtomicReference(persistentHashMapOf<K, Base<T>>())
  // Changes whose rows are still being written, by key, so a write or clear can wait for the ones
  // requested before it. Each entry goes once its row write settles, so an idle set keeps none.
  // Updated by compare-and-set only.
  private val storing = AtomicReference(persistentHashMapOf<K, PersistentSet<Storing>>())
  // The changes whose commit wrote the truth while their rows may still be owed, each with whether
  // the row list has shown the row since. With this, a commit that runs again after its row write
  // failed never applies the change twice.
  //
  // An entry has no expiry, since retries can run for any time. It goes once the row is done: when
  // the engine marks it committed, when the list showed the row and then lacks it, or when a commit
  // finds the row done or gone. Updated by compare-and-set only.
  private val landed = AtomicReference(persistentHashMapOf<EntryId, Boolean>())
  // The changes that this set's mutate made in this process, each with its key, while no save's
  // answer landed on that key, no save failed there and no invalidation reached it. Only these are
  // known to reach the server after any save and to answer after any invalidation, so only their
  // commits may write the truth unmarked.
  //
  // A save or an invalidation on a key removes that key's changes, and their commits then write the
  // truth marked stale. Any other change, like one from an earlier process, may have overlapped a
  // save this set never saw, so its commit writes the truth marked stale too.
  //
  // An entry also goes once its row is done, was never stored, or is discarded, so a change that
  // retries for any time keeps its entry. Updated by compare-and-set only, except that
  // markAllOverlapped empties it.
  private val mutatedHere = AtomicReference(persistentHashMapOf<EntryId, K>())

  /**
   * Counts every change that hasn't committed as overlapped, for an invalidation of every key,
   * which reaches no store of a key that has no query.
   */
  fun markAllOverlapped() {
    mutatedHere.store(persistentHashMapOf())
  }

  // Runs the shared row subscription and the watchers that follow handles. It has no job of the
  // data scope's, so views keep reading the rows after that scope stops.
  private val sharing = CoroutineScope(context + SupervisorJob())

  /**
   * The shared subscription to the row list. It writes each list into [state] and emits nothing. It
   * sets [OptimisticState.watching] before it reads the store and clears it once it stops, so a
   * store read can tell whether a list read before it may still arrive.
   *
   * When the store fails to list its rows, the subscription reports it and reads again after a
   * pause. Views keep the last list meanwhile, and emit nothing before the first one. Once nothing
   * collects, the set drops the list in [state], since nothing keeps it current.
   */
  private val rowWatch: SharedFlow<Unit> =
    flow<Unit> {
        edit { it.copy(watching = true) }
        rows.entries().collect { list ->
          val now = clock.now()
          val snapshot = edit { it.withRows(list, now) }
          forgetLanded(snapshot.listed.keys)
        }
      }
      .retryWhen { cause, attempt ->
        onFailure(cause)
        delay(storeRetry(attempt))
        true
      }
      .onCompletion { edit { it.withoutRows() } }
      .shareIn(sharing, SharingStarted.WhileSubscribed())

  /** Keeps [rowWatch] running for as long as it's collected. It emits once, on subscription. */
  private val watching: Flow<Unit> = rowWatch.onSubscription { emit(Unit) }

  /** [state] once it holds the rows, kept current for as long as this is collected. */
  private val snapshots: Flow<OptimisticState<K, T, M>> =
    combineTransform(watching, state) { _, current ->
      if (current.rows != null) {
        emit(current)
      }
    }

  // Last, since the engine can call commit as soon as this set attaches, like on an eager
  // dispatcher, and the commit reads everything above
  private val outbox: OwnedRows<KeyedMutation<K, M>> = attach(Owner())

  /**
   * This set as the handle of its outbox. It makes no change on insert or retry and undoes none on
   * revert, since views read them from the rows. It commits each sent change into the truth.
   *
   * A live commit runs right after the send, before the engine marks the row Sent. If the engine
   * sent a row while no handle was attached, like in a background drain, this set commits the row
   * from its stored answer once it attaches.
   */
  private inner class Owner : RowOwner<KeyedMutation<K, M>> {
    override suspend fun apply(payload: KeyedMutation<K, M>, id: EntryId) {}

    override suspend fun revert(payload: KeyedMutation<K, M>, id: EntryId) {}

    /**
     * [commit] for a sent row. A store error throws, and the engine retries as [RowOwner.commit]
     * describes. Meanwhile the change shows, from its record or from the sent row.
     */
    override suspend fun commit(
      entry: OutboxEntry<KeyedMutation<K, M>>,
      delivery: Delivery<*>?,
      sentAt: Instant,
      expected: OutboxStatus,
    ): Boolean {
      @Suppress("UNCHECKED_CAST")
      return commit(entry.id, entry.payload, delivery as Delivery<T>?, sentAt, expected)
    }

    override fun committed(id: EntryId) {
      landed.update { it.removing(id) }
      mutatedHere.update { it.removing(id) }
    }

    /**
     * Settles the change Dropped, so no view shows it again however late the list is. The watchers
     * in [mutate] and [discard] then find it settled and leave it Dropped when their handles settle
     * Cancelled.
     */
    override fun discarded(id: EntryId, payload: KeyedMutation<K, M>) {
      val now = clock.now()
      edit { it.dropping(id, payload, now) }
      mutatedHere.update { it.removing(id) }
    }
  }

  /** Forget a landed commit once its row has appeared and then disappeared. */
  private fun forgetLanded(ids: Set<EntryId>) {
    if (landed.load().isEmpty()) {
      return
    }
    landed.update { current ->
      var next = current
      for ((change, shown) in current) {
        if (change in ids) {
          if (!shown) {
            next = next.putting(change, true)
          }
        } else if (shown) {
          next = next.removing(change)
        }
      }
      next
    }
  }

  /** How many landed commits the set remembers. For tests. */
  internal val landedCommits: Int
    get() = landed.load().size

  /** How many sent changes are still on record. For tests. */
  internal val committedRecords: Int
    get() = state.value.committed.size

  /** How many records still keep a copy of the value. For tests. */
  internal val committedValues: Int
    get() = state.value.committed.values.count { it.hasValue }

  /** How many changes the set remembers apart from records. For tests. */
  internal val knownChanges: Int
    get() = state.value.known.size

  /** How many reported apply failures the set remembers. For tests. */
  internal val reportedApplies: Int
    get() = state.value.reported.size

  override fun invoke(key: K): OptimisticQueryStore<T, M> = KeyStore(key, baseFor(key))

  /**
   * [key]'s base store, built on first use. The entry goes into [bases] before its store opens, so
   * only the entry that wins a race calls [base], and a caller that loses waits for that one open.
   */
  private fun baseFor(key: K): Base<T> {
    while (true) {
      val current = bases.load()
      current[key]?.let {
        return it
      }
      val created = Base { base(key) }
      if (bases.compareAndSet(current, current.putting(key, created))) {
        return created
      }
    }
  }

  /**
   * Gives the change its row id, records it as Pending, then enqueues its row and follows it. The
   * call registers the row's write in [storing] before it records the change, so a clear that finds
   * the change also waits for its row, even while this call hasn't enqueued it yet.
   *
   * A refused [ordering] throws before the call records the change, so no collector sees it. An
   * enqueue that throws anyway forgets the change. A rejected change fails its stored milestone, so
   * the set forgets it like a change whose row it couldn't store.
   */
  override fun mutate(
    key: K,
    mutation: M,
    ordering: OutboxOrdering,
    rejectKey: String?,
  ): OutboxOperation {
    require(!replies || ordering == OutboxOrdering.Serial) {
      "This store's sender can answer with a value, so its changes take OutboxOrdering.Serial only. " +
        "Two lines could commit their answers out of order. Use OutboxOrdering.Serial."
    }
    val id = EntryId(Uuid.random().toString())
    val payload = KeyedMutation(key, mutation)
    val write = Storing()
    storing.update { it.putting(key, (it[key] ?: persistentHashSetOf()).adding(write)) }
    mutatedHere.update { it.putting(id, key) }
    edit { it.knowing(id, KnownMutation(MutationStatus.Pending, payload)) }
    val handle =
      try {
        outbox.enqueue(id, payload, ordering, line = orderKey(key), rejectKey)
      } catch (e: Throwable) {
        // No row will exist, so nothing waits for it and nothing shows the change
        write.started.complete(Operation.failed(e))
        finishedStoring(key, write)
        edit { it.forgetting(id) }
        mutatedHere.update { it.removing(id) }
        throw e
      }
    write.started.complete(handle.stored)
    sharing.launch {
      val stored = handle.stored.await()
      finishedStoring(key, write)
      if (stored != OperationState.Succeeded) {
        // No row exists, so nothing can show it later
        edit { it.forgetting(id) }
        mutatedHere.update { it.removing(id) }
      } else {
        // Only while the change is still this call's Pending. Anything else this set did wins.
        settle(id, handle.await().kindAfter(), mark = null) { it.settled == MutationStatus.Pending }
      }
    }
    return handle
  }

  /**
   * The state a row is in after its attempt ended this way. A commit that landed replaced what the
   * set knew with a record, so a success the set still knows waits for its commit.
   */
  private fun OperationState.Terminal.kindAfter(): MutationStatus =
    when (this) {
      OperationState.Succeeded -> MutationStatus.Sent
      is OperationState.Failed -> MutationStatus.Failed
      OperationState.Cancelled ->
        if (owner.isActive) {
          MutationStatus.Dropped
        } else {
          MutationStatus.HandedOff
        }
    }

  /**
   * Settles [change] in [kind] in one update, if [applies] to what the set knows of it, and removes
   * [mark], the provisional mark of the call that learned this. A HandedOff change gets a timer
   * that forgets it when it expires.
   */
  private fun settle(
    change: EntryId,
    kind: MutationStatus,
    mark: MutationMark?,
    applies: (KnownMutation<K, M>) -> Boolean = { true },
  ) {
    if (kind == MutationStatus.Dropped) {
      mutatedHere.update { it.removing(change) }
    }
    val now = clock.now()
    val timer =
      if (kind == MutationStatus.HandedOff) {
        expiryTimer(change)
      } else {
        null
      }
    val next = edit { s ->
      val known = s.known[change]
      when {
        known == null -> s
        !applies(known) -> s.unmarking(change, mark)
        else -> s.settling(change, kind, now, timer, mark)
      }
    }
    if (timer != null) {
      if (next.known[change]?.expiry === timer) {
        timer.start()
      } else {
        timer.cancel()
      }
    }
  }

  /**
   * A timer, not yet started, that forgets [change] [RECORD_LIFETIME] from now if it's still the
   * change's timer then. It runs on [context], so a test's virtual time drives it.
   */
  private fun expiryTimer(change: EntryId): Job =
    sharing.launch(start = CoroutineStart.LAZY) {
      delay(RECORD_LIFETIME)
      val self = coroutineContext[Job]
      edit { s ->
        if (self != null && s.known[change]?.expiry === self) {
          s.expiring(change)
        } else {
          s
        }
      }
    }

  /**
   * [state].update that also cancels the expiry timer of each change the update forgot or moved out
   * of HandedOff. The transform may run more than once, so it must have no side effects. An update
   * that keeps the known map instance, like most new lists, keeps every timer, so it skips the
   * scan.
   */
  @IgnorableReturnValue
  private inline fun edit(
    transform: (OptimisticState<K, T, M>) -> OptimisticState<K, T, M>
  ): OptimisticState<K, T, M> {
    while (true) {
      val old = state.value
      val new = transform(old)
      if (state.compareAndSet(old, new)) {
        if (old.known === new.known) {
          return new
        }
        for ((change, known) in old.known) {
          val timer = known.expiry ?: continue
          if (new.known[change]?.expiry !== timer) {
            timer.cancel()
          }
        }
        return new
      }
    }
  }

  /** Waits until every change for [key] requested so far is in the store, or failed to be. */
  private suspend fun awaitStored(key: K) {
    for (entry in storing.load()[key].orEmpty()) entry.started.await().await()
  }

  private fun finishedStoring(key: K, write: Storing) {
    storing.update { all ->
      val remaining = all.getValue(key).removing(write)
      if (remaining.isEmpty()) {
        all.removing(key)
      } else {
        all.putting(key, remaining)
      }
    }
  }

  override fun pending(key: K): Flow<List<PendingMutation<M>>> =
    snapshots
      .map { state ->
        state
          .slice(key)
          ?.rows
          .orEmpty()
          .filter { state.listsPending(it) }
          .mapNotNull { row -> row.toPending() }
      }
      .distinctUntilChanged()

  override val pendingCount: Flow<Int> =
    snapshots
      .map { state -> state.rows.orEmpty().count { state.listsPending(it) } }
      .distinctUntilChanged()

  /**
   * Whether [pending] and [pendingCount] list [row]: the server hasn't confirmed its change, and
   * the set doesn't know the change as Dropped. So a discard hides the row as it hides the change
   * in views.
   */
  private fun OptimisticState<K, T, M>.listsPending(
    row: OutboxEntry<KeyedMutation<K, M>>
  ): Boolean = row.status is OutboxStatus.Unsettled && known[row.id]?.kind != MutationStatus.Dropped

  /**
   * Puts a provisional Pending mark of this call on row [id]'s change, then requeues the row. Views
   * show the change from now on, or once every discard still running on it has failed. When the new
   * attempt ends, the call's mark goes and the change settles by the outcome, in one update. If the
   * requeue itself fails, like on a store error, only the mark goes, and the view falls back to the
   * change's settled state, whatever happened meanwhile.
   */
  override fun retry(id: EntryId): Operation {
    val mark = MutationMark(MutationStatus.Pending)
    val marked = mark(id, mark)
    val operation = outbox.retry(id)
    if (marked) {
      sharing.launch {
        val outcome = operation.await()
        // A send that failed for good fails with a PermanentFailure. Any other failure means the
        // requeue itself failed, so the row is as it was.
        if (outcome is OperationState.Failed && outcome.cause !is PermanentFailure) {
          edit { it.unmarking(id, mark) }
        } else {
          settle(id, outcome.kindAfter(), mark)
        }
      }
    }
    return operation
  }

  /**
   * Puts a provisional Dropped mark of this call on row [id]'s change, so no view shows it from now
   * however late the list is, then discards the row. Once the discard's write lands, the change
   * settles Dropped, even if the owner stops before the call's handle settles. If the discard
   * fails, as when the row already sends, only the call's mark goes. A retry made meanwhile has a
   * mark of its own, so the change then shows while that retry sends it.
   */
  override fun discard(id: EntryId): Operation {
    val mark = MutationMark(MutationStatus.Dropped)
    val marked = mark(id, mark)
    val operation = outbox.discard(id)
    if (marked) {
      sharing.launch {
        if (operation.await() == OperationState.Succeeded) {
          settle(id, MutationStatus.Dropped, mark)
        } else {
          edit { it.unmarking(id, mark) }
        }
      }
    }
    return operation
  }

  /**
   * Puts [mark] on row [id]'s change when [OptimisticState.marking] allows it. Returns whether the
   * mark is now the change's newest. Only then does the caller settle or remove it later.
   */
  private fun mark(id: EntryId, mark: MutationMark): Boolean =
    edit { it.marking(id, mark) }.known[id]?.marks?.lastOrNull() === mark

  /**
   * Moves [change] into the truth after a successful send that finished at [sentAt]. [result] is
   * the server's answer, or null when a stored answer couldn't be decoded. It does nothing unless
   * the row's status is still [expected], and for a Sent row, unless it isn't committed yet. So a
   * commit repeated after a crash, or one that a clear overtook, does nothing more and returns
   * false. Otherwise it returns true.
   *
   * A server answer replaces the truth as fresh data. Otherwise the commit puts back the earlier
   * sent changes a fetch may have dropped, applies this change on top, and keeps the truth's fetch
   * time.
   *
   * The commit marks either write stale in each of these cases:
   * - A save's answer landed on the key, or the key was invalidated, while the change could still
   *   reach the server.
   * - This set didn't make the change in this process, since a save may have landed where it was
   *   made.
   * - The write is, or starts from, a server answer that its record marks stale, like one that was
   *   invalidated while its commit was owed.
   *
   * A truth fetched after the send already holds the change, so it stays as it is. The record then
   * keeps a server answer marked stale, or no value, since that truth may lack another line's
   * change whose write is owed.
   *
   * Two failures end the commit without the change written, since a retry can't fix them. Both mark
   * the truth stale, so the next fetch brings the server's value with the change in it:
   * - When [apply] throws, the set reports it and the change settles Dropped.
   * - An unknown answer leaves a record without a value. The record puts the change back on every
   *   truth fetched before the send until a fetch from after the send replaces it, or until the
   *   record expires and the stale mark alone corrects the value.
   *
   * A fetch from before the send that lands later keeps the stale mark, as [KeyStore.land]
   * describes. A stale mark that fails throws, so the commit runs again.
   *
   * The record replaces what the set knew of the change in one update, found by the row id, so this
   * holds even when the row sent before its insert returned.
   *
   * This runs on the key's lock, so no fetch through a view lands between the read and the write.
   * Another writer that shares the base store can, so the write keeps a value fetched after the
   * send, by the same rule.
   */
  private suspend fun commit(
    change: EntryId,
    payload: KeyedMutation<K, M>,
    result: Delivery<T>?,
    sentAt: Instant,
    expected: OutboxStatus,
  ): Boolean {
    val key = payload.key
    val base = baseFor(key)
    base.lock.withLock {
      val row = rows.entry(change).first()
      if (
        row == null || row.status != expected || (expected == OutboxStatus.Sent && row.committed)
      ) {
        landed.update { it.removing(change) }
        mutatedHere.update { it.removing(change) }
        return false
      }
      // A save or an invalidation overlapped this change. If a save's answer landed while the
      // change could still reach the server, the order of the two is unknown. If the key was
      // invalidated meanwhile, this change's answer may be older than the server's value. A change
      // this set didn't make in this process counts too, since it may have overlapped a save that
      // the set never saw, like one in an earlier process.
      val overlapped = change !in mutatedHere.load()
      // A landed commit owes only its row write, which the engine repeats
      if (change in landed.load()) {
        return true
      }
      val current = base.store.data.first()
      // Without this change's own record, which a commit that failed after it may have left
      val sent = state.value.slice(key)?.committed.orEmpty().filter { it.change != change }
      // A truth fetched after the send read the server with the change in it. The write below
      // still replaces one that was invalidated since, as every conditional write does.
      val fetchedSinceSend: KeepsStored = { storedAt, invalidated ->
        !invalidated && storedAt != null && storedAt.isAfterSend(sentAt)
      }
      val alreadyFetched = current?.fetchedAt?.isAfterSend(sentAt) == true
      if (result == null) {
        // An unknown reply must leave the truth stale before the record becomes visible.
        base.store.invalidate()
        val record =
          CommittedMutation<K, T, M>(
            change = change,
            key = key,
            mutation = payload.mutation,
            sentAt = sentAt,
            truth = null,
            replaced = false,
            hasValue = false,
            answerUnknown = true,
          )
        prune(key, current?.fetchedAt) { s -> s.withRecord(record) }
        return true
      }
      val replaced = result is Delivery.Replaced
      // Whether the answer on record is stale: an invalidate or a newer fetch marked it since a
      // commit for this answer failed
      val stale =
        state.value.slice(key)?.committed.orEmpty().any {
          it.change == change && it.truth?.invalidated == true
        }
      val next =
        when {
          // A truth fetched after the send is newer than the answer, which is then only a fallback
          // and stale
          result is Delivery.Replaced ->
            Fetched(result.value, sentAt, invalidated = stale || overlapped || alreadyFetched)
          // The record keeps no value. The stored truth may lack a change of another line whose
          // commit write is still owed, and a record with a value tells views that the truth holds
          // every record before it. Without one, views judge the other records as they did before
          // this commit.
          alreadyFetched -> null
          else -> {
            val folded =
              try {
                val read = TruthRead(current, base.landings.value)
                projection.applied(projection.withSent(read, sent), payload.mutation)
              } catch (e: Exception) {
                // If invalidation fails, retry the commit before dropping the change.
                base.store.invalidate()
                val now = clock.now()
                edit { it.dropping(change, payload, now) }
                reportApply(change, e) {
                  "apply threw for change ${change.value} while the store committed it, so " +
                    "the truth keeps its value and is marked stale"
                }
                return true
              }
            checkIdempotent(folded, payload.mutation, change)
            if (overlapped && folded != null && !folded.invalidated) {
              folded.copy(invalidated = true)
            } else {
              folded
            }
          }
        }
      val record =
        CommittedMutation(
          change = change,
          key = key,
          mutation = payload.mutation,
          sentAt = sentAt,
          truth = next,
          replaced = replaced,
          hasValue = replaced || !alreadyFetched,
        )
      // Views show this in place of the row and the change's known state from here, so the writes
      // below never show as a gap
      prune(key, current?.fetchedAt) { s -> s.withRecord(record) }
      if (!alreadyFetched) {
        if (next == null) {
          base.store.clearFetched(fetchedSinceSend)
        } else {
          base.store.writeFetched(next, fetchedSinceSend)
        }
      }
      landed.update { it.putting(change, false) }
      // The store holds this change now, and every change before it too, so the key's older records
      // need only what a slow fetch folds back in. A record without a value comes from a commit
      // that wrote nothing, so it changes no other record.
      noteLanding(key, base, next ?: current) { it, landing ->
        if (it.change == change) {
          it.landed(landing)
        } else if (record.hasValue) {
          it.withoutValue(newerAnswer = replaced).landed(landing)
        } else {
          it
        }
      }
    }
    return true
  }

  /**
   * Counts a new [Landing] in [key]'s truth, and every view then reads the truth again. [row] is
   * what was written, removed or found there, and [note] gives the landing to each record whose
   * change is in it. This runs on the key's lock, after the write returned.
   */
  private fun noteLanding(
    key: K,
    base: Base<T>,
    row: Fetched<T>?,
    note: (CommittedMutation<K, T, M>, Landing) -> CommittedMutation<K, T, M>,
  ) {
    val landing = Landing(base.landings.value + 1, row?.fetchedAt)
    edit { s -> s.updatingRecords(key) { note(it, landing) } }
    base.landings.value = landing.number
  }

  /**
   * Applies [mutation], from row [change], again to [folded], which already holds it, and reports
   * the change if that changes the value. It reports once per set and names the row id, since a
   * payload can hold private data.
   *
   * Only the first [IDEMPOTENCE_CHECKS] commits of the set that fold a change run the check. If
   * [apply] throws here, this reports a failed check, since the truth holds the change.
   *
   * Two cases fall outside the records and pass [apply] such a value, and the store can't tell: a
   * fetch that overlapped the send but read the server after it took the change, and a restart
   * between the truth write and the row's status.
   *
   * With several lines on one value, a change's own commit write can also fail, another line's
   * commit can carry the change into the truth, and then the change's own retry applies it again.
   * So a change that fails this would show twice.
   *
   * The store never folds a change that the server answers with a value, so nothing checks it, and
   * a counter shows twice until a server answer replaces the truth.
   */
  private fun checkIdempotent(folded: Fetched<T>?, mutation: M, change: EntryId) {
    if (reportedApply.load() || idempotenceChecks.fetchAndIncrement() >= IDEMPOTENCE_CHECKS) {
      return
    }
    val again =
      try {
        apply(folded?.value, mutation)
      } catch (e: Exception) {
        if (reportedApply.compareAndSet(expectedValue = false, newValue = true)) {
          onFailure(
            IllegalStateException(
              "apply threw when the store applied change ${change.value} again to check that " +
                "apply is idempotent. The change is in the truth. Make apply return a value that already " +
                "holds the change unchanged.",
              e,
            )
          )
        }
        return
      }
    if (again == folded?.value) {
      return
    }
    if (reportedApply.compareAndSet(expectedValue = false, newValue = true)) {
      onFailure(
        IllegalStateException(
          "apply is not idempotent for change ${change.value}: applied to a value that " +
            "already holds the change, it changed the value again. An acknowledgement-only " +
            "outbox needs a change that is safe to apply again, so make apply return such a " +
            "value unchanged, like an append that skips an item already there. Or use " +
            "OutboxKey.replying, where the server's answer replaces the truth."
        )
      )
    }
  }

  /**
   * Prunes after a truth for [key] fetched at [fetchedAt], as [OptimisticState.confirming]
   * describes. [also] runs in the same update, like adding a commit's record.
   *
   * While no shared subscription runs, a confirmed record that the list hasn't passed gets a store
   * read of its row. The update uses that read only if still no subscription runs, so no list read
   * before the store read can arrive later.
   */
  private suspend fun prune(
    key: K,
    fetchedAt: Instant?,
    also: (OptimisticState<K, T, M>) -> OptimisticState<K, T, M> = { it },
  ) {
    val now = clock.now()
    val before = state.value
    val unproven =
      if (before.watching) {
        emptyList()
      } else {
        before.committed.values.filter {
          !it.passed && (it.confirmed || it.confirmedBy(key, fetchedAt)) && !it.isExpired(now)
        }
      }
    val settled = HashSet<EntryId>()
    for (record in unproven) {
      val row = rows.entry(record.change).first()
      if (row == null || row.isDone) {
        settled += record.change
      }
    }
    edit { s ->
      also(s.confirming(key, fetchedAt, now, settledRows = settled.takeUnless { s.watching }))
    }
  }

  /**
   * Discards [key]'s unconfirmed rows, sending ones included, by writing their status. That works
   * whether or not the outbox still runs, like after a logout cancelled its scope. Handles settle
   * Cancelled through the row, and the outbox moves the key on.
   *
   * It adds each row to [discarded] once its write landed or it found the row done or gone, so a
   * caller still knows which rows went when this throws part way. A write can land and then throw,
   * like when the caller is cancelled while the store writes on another dispatcher. So when a row's
   * write throws, the stored row decides, as [isGone] reads it. A read that throws needs no such
   * check, since no write of this call landed before it. So a caller cancelled in a read that never
   * returns ends at once.
   *
   * A row that a stopped owner left sending would send again under the next owner, so it goes too.
   */
  private suspend fun discardPending(
    key: K,
    discarded: MutableMap<EntryId, OutboxEntry<KeyedMutation<K, M>>>,
  ) {
    // From the store itself: a row stored a moment ago may not have reached the shared rows yet,
    // and a row missed here would still send after the clear
    for (row in rows.entries().first()) {
      if (row.payload.key != key) {
        continue
      }
      discardRow(row, discarded)
    }
  }

  /**
   * Writes [row] as discarded for [discardPending], and adds it to [discarded] as that describes. A
   * drain still sending it finds the row discarded, and its [commit] does nothing. The drainer can
   * move a row meanwhile, so each compare-and-set retries until it wins or the row is settled. A
   * row can't become Sent and committed meanwhile, since that waits for [commit], which needs the
   * caller's lock.
   *
   * A Sent row that waits for its commit gets marked committed without one, so the old change never
   * reaches the cleared truth. The same write drops the row's stored answer, since no commit reads
   * it now.
   */
  private suspend fun discardRow(
    row: OutboxEntry<KeyedMutation<K, M>>,
    discarded: MutableMap<EntryId, OutboxEntry<KeyedMutation<K, M>>>,
  ) {
    var current: OutboxEntry<KeyedMutation<K, M>>? = row
    while (current != null && !current.isDone) {
      val dropped =
        if (current.status == OutboxStatus.Sent) {
          current.copy(committed = true, reply = null)
        } else {
          current.copy(status = OutboxStatus.Discarded, reverted = true)
        }
      val written =
        try {
          rows.update(dropped, expected = current.status)
        } catch (e: Throwable) {
          if (isGone(row.id, e)) {
            discarded[row.id] = row
          }
          throw e
        }
      if (written) {
        break
      }
      current = rows.entry(row.id).first()
    }
    discarded[row.id] = row
  }

  /**
   * Whether row [id] is done or gone in the store, after the write that discards it threw [cause].
   * It reads the row even when the caller is cancelled, so a clear that stops during a write waits
   * for this one read. A row whose write didn't land can still send, so its change must stay as it
   * is. If this read throws too, it answers false and adds that failure to [cause]. The change then
   * stays until its handle, the row list, its expiry or a second clear drops it.
   */
  private suspend fun isGone(id: EntryId, cause: Throwable): Boolean =
    try {
      val row = withContext(NonCancellable) { rows.entry(id).first() }
      row == null || row.isDone
    } catch (e: Throwable) {
      cause.addSuppressed(e)
      false
    }

  /**
   * Reports that [apply] threw [e] for [change], once for as long as the set remembers it: until
   * the set forgets the change and the list no longer shows its row. [OptimisticState.reported]
   * keeps that entry, so a new collector doesn't report it again. This decides on the current
   * state, so a view that runs late never reports a change the set already forgot.
   */
  private fun reportApply(change: EntryId, e: Exception, message: () -> String) {
    var report = false
    edit { s ->
      report = change !in s.reported && s.remembers(change)
      if (report) {
        s.copy(reported = s.reported.putting(change, change in s.listed))
      } else {
        s
      }
    }
    if (report) {
      onFailure(IllegalStateException(message(), e))
    }
  }

  /** The row as [pending] lists it, or null for a settled row, which [listsPending] leaves out. */
  private fun OutboxEntry<KeyedMutation<K, M>>.toPending(): PendingMutation<M>? =
    (status as? OutboxStatus.Unsettled)?.let {
      PendingMutation(id, payload.mutation, it, attempts, lastError, retryAt)
    }

  /** [key]'s view: the truth with the key's sent, stored and local changes on top. */
  private inner class KeyStore(private val key: K, private val base: Base<T>) :
    OptimisticQueryStore<T, M>, OptimisticView<T> {
    private val truth = base.store

    // A value is unconfirmed while its plan applies a change on top of the truth that waits, sends,
    // or was sent and isn't in the truth yet. A change committed with an unknown answer doesn't
    // count. It shows as an estimate on a truth marked stale, which only a fetch replaces.
    override val shown: Flow<ShownValue<T>> = flow {
      // The inputs and the plan of this collection's last overlay. The overlay reads only the truth
      // and the key's slice, so the same read and slice instance give the last value again, or a
      // value that the next truth replaces. An identity check skips them.
      //
      // A slice change that leaves the plan as it was, like a row that moves from Queued to
      // Sending, runs no apply. A state without rows runs no overlay and keeps these, so the next
      // list compares against the inputs of the last value sent.
      var lastRead: TruthRead<T>? = null
      var lastSlice: KeySlice<K, T, M>? = null
      var lastPlan: OptimisticProjection.Plan<T, M>? = null
      val latest = MutableStateFlow<TruthRead<T>?>(null)
      // The combine collects the truth and the state in two coroutines, so the state it passes can
      // be older or newer than the truth. So both only wake the view. The overlay reads the newest
      // truth first and then the newest state. That state holds every record and fold mark of that
      // truth, since each lands in the state before its truth write.
      val views =
        combineTransform(latest, state, watching) { _, _, _ ->
          val read = latest.value
          val current = state.value
          if (read == null || current.rows == null) {
            return@combineTransform
          }
          val slice = current.slice(key)
          if (read === lastRead && slice === lastSlice) {
            return@combineTransform
          }
          val plan = projection.plan(read, slice)
          lastRead = read
          lastSlice = slice
          if (plan == lastPlan) {
            return@combineTransform
          }
          lastPlan = plan
          emit(ShownValue(projection.project(plan), unconfirmed = plan.changes.any { it.waits }))
        }
      coroutineScope {
        followTruth(latest)
        emitAll(views)
      }
    }
      .distinctUntilChanged()
      .flowOn(context)

    /**
     * Keeps [latest] at the truth for one view, in the view's own scope. A truth from before a
     * landing can look like one where an edit undid the change, and only a read that began after
     * the landing tells the two apart. So each landing starts a new read.
     *
     * From then on the older one only keeps the key in use, until the new one has a value. So a
     * capped store never drops the key of a view, and the view never goes back to an older truth.
     */
    private fun CoroutineScope.followTruth(latest: MutableStateFlow<TruthRead<T>?>) {
      val view = this
      launch {
        // How many landings came before the newest read
        val newest = AtomicInt(0)
        var older: Job? = null
        base.landings.collect { landings ->
          newest.store(landings)
          val read =
            launch(start = CoroutineStart.UNDISPATCHED) {
              try {
                truth.data.collect { value ->
                  latest.update {
                    if (newest.load() > landings) {
                      it
                    } else {
                      TruthRead(value, landings)
                    }
                  }
                }
              } catch (e: CancellationException) {
                // Thrown by the store itself, like for a timeout. It would end only this read and
                // leave the view waiting, so it ends the view, as every other failure does.
                if (isActive) {
                  view.cancel(e)
                }
                throw e
              }
            }
          // Landings can come faster than reads, so each read gets to its first value
          latest.first { it?.landings == landings }
          older?.cancel()
          older = read
        }
      }
    }

    override val data: Flow<Fetched<T>?> = shown.map { it.fetched }.distinctUntilChanged()

    /** The query's fetch write, as [land] describes. */
    override suspend fun writeFetched(fetched: Fetched<T>, keepsStored: KeepsStored) {
      land(fetched, keepsStored)
    }

    /** The answer of a query's save, as [land] describes. */
    override suspend fun writeSaved(fetched: Fetched<T>, keepsStored: KeepsStored) {
      land(fetched, keepsStored, saved = true)
    }

    /** [writeFetched] for a value that's gone. */
    override suspend fun clearFetched(keepsStored: KeepsStored) {
      land(null, keepsStored)
    }

    /**
     * Stores [fetched], or removes the truth when it's null, unless [keepsStored] says the truth
     * should stay, like for a value older than a commit. It first waits until the changes requested
     * before it are stored, so the value it publishes carries them. The truth's own conditional
     * write or removal checks again, for a writer that shares the base store without this lock.
     *
     * The value may lack a send that finished after the fetch started, which only its in-memory
     * record shows. So the truth takes those changes too, as [OptimisticProjection.withSent] puts
     * them back, and a restart still shows them.
     *
     * A [fetched] marked invalidated lands marked, whatever the sent changes do to its value. So
     * does one that lands while a change sent since its fetch has an unknown answer, since its
     * value may be an estimate.
     *
     * A [saved] value is a save's answer, a write of its own on the server. A change sent since the
     * save began can reach the server before or after it. So the truth then ends marked stale,
     * whether the save's answer lands or a newer kept value stays, and so does the change's record.
     * This also marks the changes of this key that haven't committed, as [markOverlapped]
     * describes, since the server may order them either way against the save.
     *
     * After a [fetched] value, it prunes on the key's lock, so the confirmation of an earlier fetch
     * never applies after a later write.
     */
    private suspend fun land(
      fetched: Fetched<T>?,
      keepsStored: KeepsStored,
      saved: Boolean = false,
    ) {
      awaitStored(key)
      base.lock.withLock {
        val since = fetched?.fetchedAt
        if (saved) {
          markOverlapped()
          // A server answer sent since the save began may be newer or older than it, so its record
          // is stale too, and a commit of it that runs again writes it stale
          edit { s ->
            s.updatingRecords(key) {
              if (since == null || it.sentAt >= since) {
                it.invalidated()
              } else {
                it
              }
            }
          }
        }
        val stored = truth.data.first()
        if (stored == null || !keepsStored(stored.fetchedAt, stored.invalidated)) {
          // A value that's gone or never fetched counts as older than every send
          val sentSince =
            state.value.slice(key)?.committed.orEmpty().filter { record ->
              fetched?.fetchedAt.let { it == null || record.sentAt >= it }
            }
          // The server's value, so no landing is in it
          val folded = projection.withSent(TruthRead(fetched, landings = 0), sentSince)
          // A server answer on record replaces the fetched value with its own, which is stale only
          // when the answer carries its own stale mark, from an invalidation or from a later value
          // that confirmed it. A write marked stale stays stale all the same. So does a write while
          // a change sent since its fetch has an unknown answer, so the truth never holds an
          // estimate as fresh.
          //
          // A save's answer can be newer or older than a change sent since it began, so with one on
          // record the truth is stale too
          val stale = fetched?.invalidated == true || sentSince.any { saved || it.answerUnknown }
          val next =
            if (stale && folded != null && !folded.invalidated) {
              folded.copy(invalidated = true)
            } else {
              folded
            }
          // Before the write, so views count every change on record as in the folded truth once it
          // lands, and never apply one twice
          val newest = sentSince.lastOrNull()
          if (newest != null) {
            edit { s ->
              s.updatingRecords(key) {
                if (it.change == newest.change) {
                  it.alsoHeldBy(next)
                } else {
                  it
                }
              }
            }
          }
          // The base store decides again, and its last check counts, since another writer that
          // shares it can store a value after the read above
          var kept = false
          val tracked: KeepsStored = { at, invalidated ->
            keepsStored(at, invalidated).also { kept = it }
          }
          if (next == null) {
            truth.clearFetched(tracked)
          } else {
            truth.writeFetched(next, tracked)
          }
          if (newest != null && !kept) {
            // The server's value held the changes sent before it, and the rest were put back
            noteLanding(key, base, next) { it, landing -> it.landed(landing) }
          }
          if (saved && kept) {
            truth.invalidate()
          }
        } else if (saved) {
          // The kept value is newer than the save's start, like a server answer that overlapped it,
          // so the order of the two is unknown
          truth.invalidate()
        }
        pruneAfter(fetched)
      }
    }

    /**
     * Removes each change of this key from [mutatedHere], so its commit counts as one that a save
     * or an invalidation overlapped and writes its answer marked stale. It runs on the key's lock,
     * so no commit of this key runs meanwhile. A change from elsewhere counts as overlapped
     * already.
     */
    private fun markOverlapped() {
      mutatedHere.update { changes ->
        changes.builder().apply { values.removeAll { it == key } }.build()
      }
    }

    /**
     * The prune after a write of [fetched], and nothing after a clear. The prune only cleans up, so
     * when it fails, like on a row read error, [onFailure] hears of it and the write still
     * succeeds. What it would have dropped waits for a later prune or its expiry.
     */
    private suspend fun pruneAfter(fetched: Fetched<T>?) {
      if (fetched != null) {
        runCatchingCancellable { prune(key, fetched.fetchedAt) }.onFailure(onFailure)
      }
    }

    /**
     * Discards the key's rows. Then, in one update, it drops the key's records and settles Dropped
     * each change whose row it discarded and each change whose record it dropped. So no view shows
     * one after this returns, however late the list is. A change stored after this read the rows
     * keeps its row and its state.
     *
     * Each change the set knew of when this began goes too, even when the store no longer holds its
     * row, like after a logout deleted every row.
     *
     * When a row write fails or the caller is cancelled part way, each change whose row it already
     * discarded settles Dropped before this throws. That includes a row whose write landed and then
     * threw, so a clear that stops during a write reads that row once more. The key's records, the
     * other changes and the truth stay as they are, and a second clear finishes the job.
     */
    override suspend fun clear() {
      // Before the wait, so the row write of each of these changes is in storing already, and a row
      // missing from the read below is gone
      val before = state.value.slice(key)?.known?.keys.orEmpty().toList()
      // A change still being stored would land after the rows below were read and then send
      awaitStored(key)
      base.lock.withLock {
        val discarded = HashMap<EntryId, OutboxEntry<KeyedMutation<K, M>>>()
        try {
          discardPending(key, discarded)
        } catch (e: Throwable) {
          // The rows discarded so far stay discarded, so their changes leave the views now,
          // however late the list is
          val now = clock.now()
          edit { s ->
            discarded.entries.fold(s) { next, (change, row) ->
              next.dropping(change, row.payload, now)
            }
          }
          mutatedHere.update { discarded.keys.fold(it) { next, id -> next.removing(id) } }
          throw e
        }
        val now = clock.now()
        edit { s ->
          var next = s.updatingRecords(key) { null }
          for ((change, row) in discarded) {
            next = next.dropping(change, row.payload, now)
          }
          for (change in before) {
            val entry = s.known[change]
            if (entry != null && change !in discarded) {
              next = next.dropping(change, entry.payload, now)
            }
          }
          for (record in s.slice(key)?.committed.orEmpty()) {
            next = next.dropping(record.change, KeyedMutation(record.key, record.mutation), now)
          }
          next
        }
        mutatedHere.update { discarded.keys.fold(it) { next, id -> next.removing(id) } }
        truth.clear()
      }
    }

    /**
     * Marks the truth stale on the key's lock, so a commit that read the truth before this can't
     * write it back fresh. A server answer on record shows in place of a truth fetched before its
     * send, like while its commit's write is still owed, so it takes the mark too.
     *
     * This also marks the changes of this key that haven't committed, as [markOverlapped]
     * describes, since their answers may be older than the server's value. A query calls this after
     * a failed save too, which the server may still hold.
     */
    override suspend fun invalidate() {
      base.lock.withLock {
        // Before the store's mark, which can throw, so the commits still write stale
        markOverlapped()
        truth.invalidate()
        edit { s -> s.updatingRecords(key) { it.invalidated() } }
      }
    }

    override fun mutate(
      mutation: M,
      ordering: OutboxOrdering,
      rejectKey: String?,
    ): OutboxOperation = this@RealOptimisticQueryStores.mutate(key, mutation, ordering, rejectKey)

    override val pending: Flow<List<PendingMutation<M>>> =
      this@RealOptimisticQueryStores.pending(key)

    override fun retry(id: EntryId): Operation =
      otherKey(id) ?: this@RealOptimisticQueryStores.retry(id)

    override fun discard(id: EntryId): Operation =
      otherKey(id) ?: this@RealOptimisticQueryStores.discard(id)

    /**
     * A failed handle when the set knows row [id] belongs to another key, else null. A row the set
     * doesn't know passes, like before its first row list.
     */
    private fun otherKey(id: EntryId): Operation? {
      val s = state.value
      val owner = s.known[id]?.payload?.key ?: s.listed[id]?.payload?.key ?: s.committed[id]?.key
      return if (owner == null || owner == key) {
        null
      } else {
        Operation.failed(IllegalArgumentException("Row ${id.value} belongs to another key"))
      }
    }
  }

  /**
   * A key's base store and the lock its two writers, fetch and commit, take turns on. [open] runs
   * on the first read of [store], once, and a caller on another thread waits for it.
   */
  private class Base<T>(open: () -> QueryStore<T>) {
    val store: QueryStore<T> by lazy(open)
    val lock = Mutex()
    /**
     * The number of the newest [Landing] in [store]'s row, from 0. It changes only under [lock].
     */
    val landings = MutableStateFlow(0)
  }

  private class Storing {
    val started = CompletableDeferred<Operation>()
  }
}

/**
 * How many commits of a set check that [RealOptimisticQueryStores]'s apply is idempotent. A broken
 * apply shows on the first commits that fold a change, and the check costs one more apply each.
 */
internal const val IDEMPOTENCE_CHECKS = 16

/**
 * Whether a truth fetched at this time read the server after a send that finished at [sentAt]. It
 * compares epoch milliseconds, the precision a durable store keeps the send time in, so a commit
 * that runs again from the stored time decides the same way.
 */
internal fun Instant.isAfterSend(sentAt: Instant): Boolean =
  toEpochMilliseconds() > sentAt.toEpochMilliseconds()

/**
 * How many sent changes a set still has on record. For tests, which can't see pruning otherwise.
 */
internal val OptimisticQueryStores<*, *, *>.committedRecords: Int
  get() = (this as RealOptimisticQueryStores<*, *, *>).committedRecords

/**
 * How many of a set's records keep a copy of the value. For tests, which can't see it otherwise.
 */
internal val OptimisticQueryStores<*, *, *>.committedValues: Int
  get() = (this as RealOptimisticQueryStores<*, *, *>).committedValues

/** How many landed commits a set remembers. For tests, which can't see a leak otherwise. */
internal val OptimisticQueryStores<*, *, *>.landedCommits: Int
  get() = (this as RealOptimisticQueryStores<*, *, *>).landedCommits

/** How many changes a set remembers apart from its records. For tests. */
internal val OptimisticQueryStores<*, *, *>.knownChanges: Int
  get() = (this as RealOptimisticQueryStores<*, *, *>).knownChanges

/** How many reported apply failures a set remembers. For tests. */
internal val OptimisticQueryStores<*, *, *>.reportedApplies: Int
  get() = (this as RealOptimisticQueryStores<*, *, *>).reportedApplies
