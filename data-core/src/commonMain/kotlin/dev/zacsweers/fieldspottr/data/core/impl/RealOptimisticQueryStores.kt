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
import dev.zacsweers.fieldspottr.data.core.isDone
import dev.zacsweers.fieldspottr.data.core.runCatchingCancellable
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlin.concurrent.atomics.update
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.PersistentSet
import kotlinx.collections.immutable.persistentHashMapOf
import kotlinx.collections.immutable.persistentHashSetOf
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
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

/**
 * [OptimisticQueryStores] over one outbox, whose rows live in [rows]. Each key's store is a view:
 * the key's base store, its truth, with the key's changes in flight applied on top.
 *
 * Views read the rows through one shared subscription to the row list, which can lag the store by
 * any time. So a view trusts what this set did or learned itself over the list. A change is known
 * by the id of its row, which [mutate] makes before the insert and its commit record keeps.
 *
 * For each change it touched, the set keeps what it last did or learned in [OptimisticState.known],
 * or as a commit record in [OptimisticState.committed]. A view decides each such change from that
 * alone, and uses the list only for rows the set knows nothing about, like rows from an earlier
 * process, using [OptimisticProjection.plan] to order the visible changes.
 *
 * |State            |Settled by                        |View applies|Forgotten when           |
 * |-----------------|----------------------------------|------------|-------------------------|
 * |Pending          |[mutate]                          |the change  |never, it only moves on  |
 * |HandedOff        |the owner stopping mid-attempt    |the change  |list shows row, or passed|
 * |Sent             |an attempt that sent, no record   |the change  |passed                   |
 * |CommittedMutation|the commit after a send (a record)|the record  |expired                  |
 * |Failed           |an attempt that failed for good   |nothing     |list shows Failed, passed|
 * |Dropped          |[discard], [clear], a supersede,  |nothing     |passed                   |
 * |                 |or a commit whose [apply] threw   |            |                         |
 *
 * "Passed" means the list showed the row and a later list lacks it. Pending moves on when its
 * commit records it, when its attempt ends, or when [discard], [clear] or a newer change that
 * supersedes it drops it. Dropped is final. HandedOff means the owner's scope stopped and the row
 * waits for the next owner. Sent means the server has the change and its commit has not landed,
 * like a commit that failed on a store error and runs again later. A change whose insert failed, or
 * whose owner stopped before the insert, has no row, and the set forgets it at once.
 *
 * A running [retry] or [discard] call puts a provisional [MutationMark] over the settled state, as
 * [KnownMutation] describes. A change with a mark is never forgotten. When its last mark goes, its
 * forget rule applies at once, and a change whose row the list already passed is forgotten then,
 * since no later list may come.
 *
 * HandedOff, Failed and Dropped expire [RECORD_LIFETIME] after the change entered them, for a row
 * the list never shows. HandedOff shows a change, so a timer in the set's scope ends it and its
 * bound holds on an idle set. Failed and Dropped show nothing, so the set checks their expiry only
 * on each new list, commit and fetch write. The set checks commit records only on each commit and
 * fetch write, so an idle set keeps them until its next one. The forget rules make sure the list
 * has caught up with the set first. An outstanding fetch or save also pins any records it may need,
 * even beyond the normal retention period.
 *
 * A sent change reaches the truth in two writes, the base store's and the row's status, and no
 * store makes them atomic. Meanwhile a fetch that started before the send can land with a value
 * that lacks the change. So a view shows the change from its [CommittedMutation] record in place of
 * its row. Two cases fall outside the records, which is why [apply] must be idempotent, as
 * [checkIdempotent] describes. With several lines on one value, a change whose commit write failed
 * can be carried into the truth by another line's commit and then applied again by its own retry.
 *
 * The query's fetch and the outbox's commit both write a key's truth, and they take turns on the
 * key's [Base.lock].
 */
@OptIn(DelicateDataLayerApi::class, ExperimentalAtomicApi::class, ExperimentalUuidApi::class)
internal class RealOptimisticQueryStores<K : Any, T, M>(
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
   * Hears an [apply] that is not idempotent, an [apply] that throws, a failed commit, a failure to
   * read the row list, and a cleanup that failed after a fetch write.
   */
  private val onFailure: (Throwable) -> Unit,
  /**
   * The context each view computes its overlay in: the data scope's dispatcher with no job
   * attached, so [apply] never runs on a collector's thread, such as the main thread.
   */
  private val context: CoroutineContext,
) : OptimisticQueryStores<K, T, M> {
  private val state = MutableStateFlow(OptimisticState<K, T, M>())
  private val projection = OptimisticProjection<K, T, M>(apply, ::reportApply)
  // Whether an apply that is not idempotent has been reported. Once is enough to fix it.
  private val reportedApply = AtomicBoolean(false)
  private val idempotenceChecks = AtomicInt(0)
  // One base store per key, shared by the key's views and its commits, so a store that keeps state
  // of its own, like one that caches what it loaded, sees every write. Kept for as long as this set
  // lives, as optimisticStores promises. Updated by compare-and-set only.
  private val bases = AtomicReference(persistentHashMapOf<K, Base<T>>())
  // Changes whose rows are still being written, by key, so a write or clear can wait for the ones
  // requested before it. Each entry goes once its row write settles, so an idle set keeps none.
  // Updated by compare-and-set only.
  private val storing = AtomicReference(persistentHashMapOf<K, PersistentSet<Storing>>())
  // The changes whose commit wrote the truth while their rows may still be owed, each with whether
  // the row list has shown the row since, so a commit that runs again after its row write failed
  // never applies the change twice. An entry has no expiry, since retries can run for any time. It
  // goes once the row is done: when the engine marks it committed, when the list showed the row and
  // then lacks it, or when a commit finds the row done or gone. Updated by compare-and-set only.
  private val landed = AtomicReference(persistentHashMapOf<EntryId, Boolean>())
  // Only changes made locally since the last save are known not to overlap a server write.
  private val mutatedHere = AtomicReference(LocalChanges<K>())

  // Runs the shared row subscription and the watchers that follow handles. It has no job of the
  // data scope's, so views keep reading the rows after that scope stops.
  private val sharing = CoroutineScope(context + SupervisorJob())

  /**
   * The shared subscription to the row list. It writes each list into [state] and emits nothing.
   * [OptimisticState.watching] is set before the store is read and cleared once it stops, so a
   * store read can tell whether a list read before it may still arrive.
   *
   * A store that fails to list its rows is reported and read again after a pause. Views keep the
   * last list meanwhile, and emit nothing before the first one. Once nothing collects, the list in
   * [state] is dropped, since nothing keeps it current.
   */
  private val rowWatch: SharedFlow<Unit> =
    flow<Unit> {
        edit { it.copy(watching = true) }
        rows.entries().collect { list ->
          val now = clock.now()
          edit { it.withRows(list, now) }
          forgetLanded(list)
        }
      }
      .retryWhen { cause, attempt ->
        onFailure(cause)
        delay(storeRetry(attempt))
        true
      }
      .onCompletion { edit { it.withoutRows() } }
      .shareIn(sharing, SharingStarted.WhileSubscribed())

  /** Keeps [rowWatch] running for as long as it is collected. It emits once, on subscription. */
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
   * This set as the handle of its outbox. It makes no change on insert and undoes none on revert,
   * since views read both from the rows. It commits each sent change into the truth.
   *
   * A live commit runs right after the send, before the row is marked Sent. A row sent while no
   * handle was attached, like in a background drain, is committed from its stored answer once this
   * set attaches.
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
     * Settles the change Dropped, so no view shows it again however late the list is. The watcher
     * in [mutate] then finds it settled and leaves it Dropped when its handle settles Cancelled.
     */
    override fun superseded(id: EntryId, payload: KeyedMutation<K, M>) {
      val now = clock.now()
      edit { it.dropping(id, payload, now) }
      mutatedHere.update { it.removing(id) }
    }
  }

  /** Forgets each landed commit whose row [list] no longer shows after it showed it. */
  private fun forgetLanded(list: List<OutboxEntry<KeyedMutation<K, M>>>) {
    if (landed.load().isEmpty()) {
      return
    }
    val ids = list.mapTo(HashSet()) { it.id }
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
   * row's write is registered in [storing] before the change is recorded, so a clear that finds the
   * change also waits for its row, even while this call has not enqueued it yet. A refused
   * [ordering] throws before the change is recorded, so no collector sees it. An enqueue that
   * throws anyway forgets the change. A rejected change fails its stored milestone, so it is
   * forgotten like a change whose row could not be stored.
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
    mutatedHere.update { it.adding(key, id) }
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
        if (owner.isActive) MutationStatus.Dropped else MutationStatus.HandedOff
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
    if (kind == MutationStatus.Dropped) mutatedHere.update { it.removing(change) }
    val now = clock.now()
    val timer = if (kind == MutationStatus.HandedOff) expiryTimer(change) else null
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
   * A timer, not yet started, that forgets [change] [RECORD_LIFETIME] from now if it is still the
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
      if (remaining.isEmpty()) all.removing(key) else all.putting(key, remaining)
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
          .map { row -> row.toPending() }
      }
      .distinctUntilChanged()

  override val pendingCount: Flow<Int> =
    snapshots
      .map { state -> state.rows.orEmpty().count { state.listsPending(it) } }
      .distinctUntilChanged()

  /**
   * Whether [pending] and [pendingCount] list [row]: the server has not confirmed its change, and
   * the set does not know the change as Dropped. So a discard hides the row as it hides the change
   * in views.
   */
  private fun OptimisticState<K, T, M>.listsPending(
    row: OutboxEntry<KeyedMutation<K, M>>
  ): Boolean = row.status != OutboxStatus.Sent && known[row.id]?.kind != MutationStatus.Dropped

  /**
   * Puts a provisional Pending mark of this call on row [id]'s change, so views show it from now,
   * then requeues the row. When the new attempt ends, the call's mark goes and the change settles
   * by the outcome, in one update. If the requeue itself fails, like on a store error, only the
   * mark goes, and the view falls back to the change's settled state, whatever happened meanwhile.
   */
  override fun retry(id: EntryId): Operation = retry(id, null)

  private fun retry(id: EntryId, key: K?): Operation {
    val mark = MutationMark(MutationStatus.Pending)
    val change = mark(id, mark)
    val operation =
      outbox.retryOwned(id) {
        require(key == null || key == it.key) { "Row $id belongs to another key" }
      }
    if (change != null) {
      sharing.launch {
        val outcome = operation.await()
        // A send that failed for good fails with a PermanentFailure. Any other failure means the
        // requeue itself failed, so the row is as it was.
        if (outcome is OperationState.Failed && outcome.cause !is PermanentFailure) {
          edit { it.unmarking(change, mark) }
        } else {
          settle(change, outcome.kindAfter(), mark)
        }
      }
    }
    return operation
  }

  /**
   * Puts a provisional Dropped mark of this call on row [id]'s change, so no view shows it from now
   * however late the list is, then discards the row. Once the discard succeeds, the change settles
   * Dropped. If it fails, as when the row already sends, only the call's mark goes.
   */
  override fun discard(id: EntryId): Operation = discard(id, null)

  private fun discard(id: EntryId, key: K?): Operation {
    val mark = MutationMark(MutationStatus.Dropped)
    val change = mark(id, mark)
    val operation =
      outbox.discardOwned(id) {
        require(key == null || key == it.key) { "Row $id belongs to another key" }
      }
    if (change != null) {
      sharing.launch {
        if (operation.await() == OperationState.Succeeded) {
          settle(change, MutationStatus.Dropped, mark)
          mutatedHere.update { it.removing(change) }
        } else {
          edit { it.unmarking(change, mark) }
        }
      }
    }
    return operation
  }

  /**
   * Puts [mark] on row [id]'s change and returns the change, or null when the set cannot tell or
   * leaves the change unmarked. The set finds the change by the row id that the list or its own
   * knowledge holds.
   *
   * A change with a commit record gets no mark, since the record decides its view. A lagging list
   * can still show the row of such a change, and a mark would start an entry that nothing forgets.
   * A change whose row the list shows Sent gets none either, since the server has it. A retry would
   * settle it Sent, which shows it where the list would not, like over a truth fetched after its
   * send, and a discard would hide it until the discard fails. A retry adds no mark when the change
   * is Dropped, since Dropped is final, or when the newest mark is a running discard's, so the
   * retry cannot show the change while the discard settles.
   */
  private fun mark(id: EntryId, mark: MutationMark): EntryId? {
    var change: EntryId? = null
    edit { s ->
      change = id.takeUnless {
        (it !in s.known && it !in s.listed) ||
          s.listed[it]?.status == OutboxStatus.Sent ||
          it in s.committed ||
          (mark.kind == MutationStatus.Pending && s.known[it]?.kind == MutationStatus.Dropped)
      }
      change?.let { s.marking(it, mark) } ?: s
    }
    return change
  }

  /**
   * Moves the change in [payload], row [id], into the truth after a successful send that finished
   * at [sentAt]. [result] is the server's answer, or null when a stored answer could not be
   * decoded. It does nothing unless the row's status is still [expected], and for a Sent row,
   * unless it is not committed yet. So a commit repeated after a crash, or one that a clear
   * overtook, does nothing more and returns false. Otherwise it returns true.
   *
   * A server answer replaces the truth as fresh data. Otherwise the change is applied to the truth
   * with the earlier sent changes a fetch may have dropped put back, and the truth keeps its fetch
   * time. Either write is marked stale when a save's answer landed on the key while the change
   * could still reach the server, or when this set did not make the change in this process, since a
   * save may have landed where it was made. A truth fetched after the send already holds the
   * change, so it stays as it is, and the record keeps no value, since that truth may lack another
   * line's change whose write is owed.
   *
   * Two failures end the commit without the change written, since a retry cannot fix them, and both
   * mark the truth stale, so the next fetch brings the server's value with the change in it. An
   * [apply] that throws is reported, and the change settles Dropped. An unknown answer leaves a
   * record without a value, which puts the change back on every truth fetched before the send until
   * a fetch from after the send replaces it, or until the record expires and the stale mark alone
   * corrects the value. A fetch from before the send that lands later keeps the stale mark, as
   * [KeyStore.land] describes. A stale mark that fails throws, so the commit runs again.
   *
   * The record replaces what the set knew of the change in one update, found by the row id, so this
   * holds even when the row sent before its insert returned.
   *
   * This runs on the key's lock, so no fetch through a view lands between the read and the write.
   * Another writer that shares the base store can, so the write keeps a value fetched after the
   * send, by the same rule.
   */
  private suspend fun commit(
    id: EntryId,
    payload: KeyedMutation<K, M>,
    result: Delivery<T>?,
    sentAt: Instant,
    expected: OutboxStatus,
  ): Boolean {
    val key = payload.key
    val change = id
    val base = baseFor(key)
    base.lock.withLock {
      val row = rows.entry(id).first()
      if (
        row == null || row.status != expected || (expected == OutboxStatus.Sent && row.committed)
      ) {
        landed.update { it.removing(change) }
        mutatedHere.update { it.removing(change) }
        return false
      }
      // A save's answer landed while this change could still reach the server, so the order of the
      // two is unknown. A change this set did not make in this process may have overlapped a save
      // that it never saw, like one in an earlier process.
      val overlapsSave = change !in mutatedHere.load().keys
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
        // MutationMark it stale first, so a mark that fails throws before the record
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
      // An invalidate since a commit for this answer failed marked the answer on record stale
      val stale =
        state.value.slice(key)?.committed.orEmpty().any {
          it.change == change && it.truth?.invalidated == true
        }
      val next =
        when {
          result is Delivery.Replaced ->
            Fetched(result.value, sentAt, invalidated = stale || overlapsSave)
          // The record keeps no value. The stored truth may lack a change of another line whose
          // commit write is still owed, and a record with a value tells views that the truth holds
          // every record before it. Without one, views judge the other records as they did before
          // this commit.
          alreadyFetched -> null
          else -> {
            val folded =
              try {
                projection.applied(projection.withSent(current, sent), payload.mutation)
              } catch (e: Exception) {
                // MutationMark it stale first, so a mark that fails throws and the commit runs
                // again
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
            if (overlapsSave && folded != null && !folded.invalidated) {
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
      // This record's value tells views that the store holds every change before it too, so the
      // key's older records need only what a slow fetch folds back in. A record without a value
      // comes from a commit that wrote nothing, so it changes no other record, and an older record
      // whose write landed stays held by its own value.
      if (record.hasValue) {
        edit { s ->
          s.updatingRecords(key) {
            if (it.change != change) {
              it.withoutValue(newerAnswer = replaced)
            } else {
              it
            }
          }
        }
      }
    }
    return true
  }

  /**
   * Reports [mutation], row [change]'s, once per set if applying it again to [folded], which
   * already holds it, changes the value. The report names the row id, since a payload can hold
   * private data. Only the first [IDEMPOTENCE_CHECKS] commits of the set that fold a change run it.
   * An [apply] that throws here is reported as a failed check, since the truth holds the change.
   *
   * Two cases fall outside the records and pass [apply] such a value, and the store cannot tell: a
   * fetch that overlapped the send but read the server after it took the change, and a restart
   * between the truth write and the row's status. With several lines on one value, a change whose
   * commit write failed can be carried into the truth by another line's commit and then applied
   * again by its own retry. So a change that fails this would show twice. A change the server
   * answers with a value is never folded, so nothing checks it, and a counter shows twice until a
   * server answer replaces the truth.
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
            "already holds the change, it changed the value again. A store built with send " +
            "needs a change that is safe to apply again, so make apply return such a value " +
            "unchanged, like an append that skips an item already there. Or build the store " +
            "with exchange, where the value is an estimate until the server's answer corrects it."
        )
      )
    }
  }

  /**
   * Prunes after a truth for [key] fetched at [fetchedAt], as [OptimisticState.confirming]
   * describes. [also] runs in the same update, like adding a commit's record.
   *
   * While no shared subscription runs, a confirmed record that the list has not passed gets a store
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
      also(
        s.confirming(
          key,
          fetchedAt,
          now,
          settledRows = settled.takeUnless { s.watching },
          active = { k, sentAt -> bases.load()[k]?.requests?.load()?.any { it <= sentAt } == true },
        )
      )
    }
  }

  /**
   * Discards [key]'s unconfirmed rows, sending ones included, by writing their status. It adds each
   * row to [discarded] once its write landed or it found the row done or gone, so a caller still
   * knows which rows went when this throws part way. That works whether or not the outbox still
   * runs, like after a logout cancelled its scope. Handles settle Cancelled through the row, and
   * the outbox moves the key on.
   *
   * A row left sending by a stopped owner would send again under the next owner, so it goes too. A
   * drain still sending it finds the row discarded, and its [commit] does nothing. The drainer can
   * move a row meanwhile, so each compare-and-set retries until it wins or the row is settled. A
   * row cannot become Sent and committed meanwhile, since that waits for [commit], which needs the
   * caller's lock. A Sent row that waits for its commit is marked committed without one, so the old
   * change never reaches the cleared truth. The same write drops the row's stored answer, since no
   * commit reads it now.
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
      var current: OutboxEntry<KeyedMutation<K, M>>? = row
      while (current != null && !current.isDone) {
        val dropped =
          if (current.status == OutboxStatus.Sent) {
            current.copy(committed = true, reply = null)
          } else {
            current.copy(status = OutboxStatus.Discarded, reverted = true)
          }
        if (rows.update(dropped, expected = current.status)) {
          break
        }
        current = rows.entry(row.id).first()
      }
      discarded[row.id] = row
    }
  }

  /**
   * Reports that [apply] threw [e] for [change], once for as long as the set remembers it: until
   * the set forgets the change and the list no longer shows its row. [OptimisticState.reported]
   * keeps that entry, so a new collector does not report it again. The decision is made on the
   * current state, so a view that runs late never reports a change the set already forgot.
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

  private fun OutboxEntry<KeyedMutation<K, M>>.toPending() =
    PendingMutation(id, payload.mutation, status, attempts, lastError, retryAt)

  /** [key]'s view: the truth with the key's sent, stored and local changes on top. */
  private inner class KeyStore(private val key: K, private val base: Base<T>) :
    OptimisticQueryStore<T, M>, OptimisticView<T> {
    private val truth = base.store

    override fun beginRequest(): AutoCloseable {
      val start = clock.now()
      base.requests.update { it.adding(start) }
      return AutoCloseable { base.requests.update { it.removing(start) } }
    }

    // A value is unconfirmed while its plan applies a change on top of the truth that waits, sends,
    // or was sent and is not in the truth yet. A change committed with an unknown answer is not: it
    // shows as an estimate on a truth marked stale, which only a fetch replaces.
    override val shown: Flow<ShownValue<T>> = flow {
      // What this collection's last overlay was given and planned. The overlay reads only the
      // truth and the key's slice, so the same truth and slice instance give the last value again,
      // or a value that the next truth replaces, and are skipped by an identity check. A slice
      // change that leaves the plan as it was, like a row that moves from Queued to Sending, runs
      // no apply. A state without rows runs no overlay and keeps these, so the next list compares
      // against the inputs of the last value sent.
      var lastEmitted: Fetched<T>? = null
      var lastSlice: KeySlice<K, T, M>? = null
      var lastPlan: OptimisticProjection.Plan<T, M>? = null
      // The combine collects the truth and the state in two coroutines, so the state it passes can
      // be older or newer than the truth it passes. So the state only wakes the view, and the
      // overlay reads the newest state, which holds every record and fold mark of the truths this
      // collection has seen, since each lands in the state before its truth write.
      val views =
        combineTransform(truth.data, state, watching) { emitted, _, _ ->
          val current = state.value
          if (current.rows == null) {
            return@combineTransform
          }
          val slice = current.slice(key)
          if (lastPlan != null && emitted === lastEmitted && slice === lastSlice) {
            return@combineTransform
          }
          val plan = projection.plan(emitted, slice)
          lastEmitted = emitted
          lastSlice = slice
          if (plan == lastPlan) {
            return@combineTransform
          }
          lastPlan = plan
          emit(ShownValue(projection.project(plan), unconfirmed = plan.changes.any { it.waits }))
        }
      emitAll(views)
    }
      .distinctUntilChanged()
      .flowOn(context)

    override val data: Flow<Fetched<T>?> = shown.map { it.fetched }.distinctUntilChanged()

    /** The query's fetch write, as [land] describes. */
    override suspend fun writeFetched(fetched: Fetched<T>, keepsStored: KeepsStored) {
      land(fetched, keepsStored)
    }

    /** The answer of a query's save, as [land] describes. */
    override suspend fun writeSaved(fetched: Fetched<T>, keepsStored: KeepsStored) {
      land(fetched, keepsStored, saved = true)
    }

    /**
     * [invalidate] after a failed save, which the server may still hold, so this key's changes that
     * have not committed are marked as [markSavedOver] describes too.
     */
    override suspend fun saveFailed() {
      base.lock.withLock {
        markSavedOver()
        invalidateHeld()
      }
    }

    /** [writeFetched] for a value that is gone. */
    override suspend fun clearFetched(keepsStored: KeepsStored) {
      land(null, keepsStored)
    }

    /**
     * Stores [fetched], or removes the truth when it is null, unless [keepsStored] says the truth
     * should stay, like for a value older than a commit. It first waits until the changes requested
     * before it are stored, so the value it publishes carries them. The truth's own conditional
     * write or removal checks again, for a writer that shares the base store without this lock.
     *
     * The value may lack a send that finished after the fetch started, which only its in-memory
     * record shows. So the truth takes those changes too, as [withSent] puts them back, and a
     * restart still shows them. A [fetched] marked invalidated lands marked, whatever the sent
     * changes do to its value. So does one that lands while a change sent since its fetch has an
     * unknown answer, since its value may be an estimate.
     *
     * A [saved] value is a save's answer, a write of its own on the server. A change sent since the
     * save began can reach the server before or after it, so the truth then ends marked stale,
     * whether the save's answer lands or a newer kept value stays, and so does the change's record.
     * The changes of this key that have not committed are marked as [markSavedOver] describes,
     * since the server may order them either way against the save.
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
          markSavedOver()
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
          // A value that is gone or never fetched counts as older than every send
          val sentSince =
            state.value.slice(key)?.committed.orEmpty().filter { record ->
              fetched?.fetchedAt.let { it == null || record.sentAt >= it }
            }
          val folded = projection.withSent(fetched, sentSince)
          // A server answer on record replaces the fetched value with its own, which is not
          // stale. A write marked stale stays stale all the same. So does a write while a change
          // sent since its fetch has an unknown answer, so the truth never holds an estimate as
          // fresh.
          // A save's answer can be newer or older than a change sent since it began, so with one
          // on record the truth is stale too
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
     * Marks each change of this key in [mutatedHere] as one that a save overlapped. It runs on the
     * key's lock, so no commit of this key runs meanwhile. A change from elsewhere counts as
     * overlapped already.
     */
    private fun markSavedOver() {
      mutatedHere.update { it.afterSave(key) }
    }

    /**
     * The prune after a write of [fetched], and nothing after a clear. The prune only cleans up, so
     * a prune that fails, like on a row read error, is reported to [onFailure] and the write still
     * succeeds. What it would have dropped waits for a later prune or its expiry.
     */
    private suspend fun pruneAfter(fetched: Fetched<T>?) {
      if (fetched != null) {
        runCatchingCancellable { prune(key, fetched.fetchedAt) }.onFailure(onFailure)
      }
    }

    /**
     * Discards the key's rows, then in one update drops its records and settles Dropped each change
     * whose row it discarded and each change whose record it dropped, so no view shows one after
     * this returns however late the list is. A change stored after the rows were read keeps its row
     * and its state.
     *
     * Each change the set knew of when this began goes too, also when the store no longer holds its
     * row, like after a logout deleted every row.
     *
     * When a row write fails or the caller is cancelled part way, each change whose row it already
     * discarded settles Dropped before this throws. The key's records, the other changes and the
     * truth stay as they are, and a second clear finishes the job.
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
     * Marks the truth stale on the key's lock, so a commit that read the truth before this cannot
     * write it back fresh. A server answer on record shows in place of a truth fetched before its
     * send, like while its commit's write is still owed, so it takes the mark too.
     */
    override suspend fun invalidate() {
      base.lock.withLock { invalidateHeld() }
    }

    /** [invalidate] for a caller that holds the key's lock. */
    private suspend fun invalidateHeld() {
      truth.invalidate()
      edit { s -> s.updatingRecords(key) { it.invalidated() } }
    }

    override fun mutate(
      mutation: M,
      ordering: OutboxOrdering,
      rejectKey: String?,
    ): OutboxOperation = this@RealOptimisticQueryStores.mutate(key, mutation, ordering, rejectKey)

    override val pending: Flow<List<PendingMutation<M>>> =
      this@RealOptimisticQueryStores.pending(key)

    override fun retry(id: EntryId): Operation =
      otherKey(id) ?: this@RealOptimisticQueryStores.retry(id, key)

    override fun discard(id: EntryId): Operation =
      otherKey(id) ?: this@RealOptimisticQueryStores.discard(id, key)

    /**
     * A failed handle when the set knows row [id] belongs to another key, else null. The outbox
     * validates persisted ownership on the row lane before making a change.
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
    val requests = AtomicReference(persistentListOf<Instant>())
  }

  private class LocalChanges<K : Any>(
    val keys: PersistentMap<EntryId, K> = persistentHashMapOf(),
    val ids: PersistentMap<K, PersistentSet<EntryId>> = persistentHashMapOf(),
  ) {
    fun adding(key: K, id: EntryId) =
      LocalChanges(
        keys.putting(id, key),
        ids.putting(key, (ids[key] ?: persistentHashSetOf()).adding(id)),
      )

    fun removing(id: EntryId): LocalChanges<K> {
      val key = keys[id] ?: return this
      val remaining = ids.getValue(key).removing(id)
      return LocalChanges(
        keys.removing(id),
        if (remaining.isEmpty()) ids.removing(key) else ids.putting(key, remaining),
      )
    }

    fun afterSave(key: K): LocalChanges<K> {
      val changes = ids[key] ?: return this
      return LocalChanges(
        keys.builder().apply { changes.forEach { remove(it) } }.build(),
        ids.removing(key),
      )
    }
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
 * How many sent changes a set still has on record. For tests, which cannot see pruning otherwise.
 */
internal val OptimisticQueryStores<*, *, *>.committedRecords: Int
  get() = (this as RealOptimisticQueryStores<*, *, *>).committedRecords

/**
 * How many of a set's records keep a copy of the value. For tests, which cannot see it otherwise.
 */
internal val OptimisticQueryStores<*, *, *>.committedValues: Int
  get() = (this as RealOptimisticQueryStores<*, *, *>).committedValues

/** How many landed commits a set remembers. For tests, which cannot see a leak otherwise. */
internal val OptimisticQueryStores<*, *, *>.landedCommits: Int
  get() = (this as RealOptimisticQueryStores<*, *, *>).landedCommits

/** How many changes a set remembers apart from its records. For tests. */
internal val OptimisticQueryStores<*, *, *>.knownChanges: Int
  get() = (this as RealOptimisticQueryStores<*, *, *>).knownChanges

/** How many reported apply failures a set remembers. For tests. */
internal val OptimisticQueryStores<*, *, *>.reportedApplies: Int
  get() = (this as RealOptimisticQueryStores<*, *, *>).reportedApplies
