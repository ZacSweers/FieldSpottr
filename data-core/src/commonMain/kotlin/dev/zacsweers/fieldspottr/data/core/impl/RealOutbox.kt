// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.impl

import dev.zacsweers.fieldspottr.data.core.CommandRejectedException
import dev.zacsweers.fieldspottr.data.core.DelicateDataLayerApi
import dev.zacsweers.fieldspottr.data.core.Delivery
import dev.zacsweers.fieldspottr.data.core.EntryId
import dev.zacsweers.fieldspottr.data.core.OnPrevious
import dev.zacsweers.fieldspottr.data.core.Operation
import dev.zacsweers.fieldspottr.data.core.OperationState
import dev.zacsweers.fieldspottr.data.core.Ordering
import dev.zacsweers.fieldspottr.data.core.Outbox
import dev.zacsweers.fieldspottr.data.core.OutboxBacklog
import dev.zacsweers.fieldspottr.data.core.OutboxEntry
import dev.zacsweers.fieldspottr.data.core.OutboxListener
import dev.zacsweers.fieldspottr.data.core.OutboxListener.SendOutcome
import dev.zacsweers.fieldspottr.data.core.OutboxOperation
import dev.zacsweers.fieldspottr.data.core.OutboxOrdering
import dev.zacsweers.fieldspottr.data.core.OutboxStatus
import dev.zacsweers.fieldspottr.data.core.OutboxStore
import dev.zacsweers.fieldspottr.data.core.PayloadCodec
import dev.zacsweers.fieldspottr.data.core.PermanentFailure
import dev.zacsweers.fieldspottr.data.core.RetryPolicy
import dev.zacsweers.fieldspottr.data.core.UnreadableEntryException
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.fetchAndUpdate
import kotlin.concurrent.atomics.update
import kotlin.concurrent.atomics.updateAndFetch
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.PersistentSet
import kotlinx.collections.immutable.persistentHashMapOf
import kotlinx.collections.immutable.persistentHashSetOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.descriptors.SerialDescriptor

/**
 * A handle's side of an outbox, which [RealOutbox.attach] takes. The engine sends the rows, and the
 * handle keeps all local state. Commits for one row key run on that key's drain lane in send order.
 */
internal interface RowOwner<E> {
  /**
   * Makes the optimistic change of a row about to be inserted, and again for a failed row whose
   * change was reverted, when a retry is about to requeue it. A throw inserts or requeues nothing.
   * The owner's stop doesn't cut it off, so a change is never left half applied with no row to send
   * or undo.
   */
  suspend fun apply(payload: E, id: EntryId)

  /**
   * Undoes the optimistic change of a row that failed for good or was discarded, or whose insert or
   * requeue failed. It runs once for each [apply] it undoes.
   */
  suspend fun revert(payload: E, id: EntryId)

  /**
   * Takes a sent row into the local state, like an optimistic store that writes the change into its
   * truth. [delivery] is the server's answer, or null when the answer is unknown.
   *
   * The engine read [entry] with status [expected]. The handle checks under its own lock that the
   * row still has it, and for a Sent row that it isn't committed yet. When either check fails, like
   * after a clear, it does nothing and returns false. Otherwise it returns true.
   *
   * A throw means the commit didn't land, like on a store error. The engine then keeps the row owed
   * and calls this again later with the same row. The handle absorbs a failure that a retry can't
   * fix, like an answer it can't decode, and returns true.
   *
   * After a return the engine marks the row committed. If the process dies between the two, this
   * runs again with the same row, so a commit must be safe to repeat.
   */
  suspend fun commit(
    entry: OutboxEntry<E>,
    delivery: Delivery<*>?,
    sentAt: Instant,
    expected: OutboxStatus,
  ): Boolean

  /**
   * The engine marked row [id] committed, or lost it to a clear, so no commit for it runs again in
   * this process. A handle that kept state for a commit that may repeat lets it go here.
   */
  fun committed(id: EntryId) {}

  /**
   * The engine discarded row [id], for a discard call or because a newer entry on its line
   * superseded it. It calls this once the write that discards the row landed, before [revert] runs
   * for it. The handle hides the change here, since the discard's own handle settles Cancelled when
   * the outbox's scope stops during the write.
   */
  fun discarded(id: EntryId, payload: E) {}
}

/**
 * What one outbox still has to send, as its engine reports it to the factory. The watcher and the
 * commands report from different threads, so [writes] says which of two reports is newer whatever
 * order they come in.
 */
internal class BacklogReport(
  /** The backlog, or null while the outbox hasn't read its rows yet. */
  val state: OutboxBacklog?,
  /**
   * The count of row writes this report knows of. A list of heads carries the count it was read
   * under. A command that wrote a row carries one more than the count it read after its write.
   */
  val writes: Int,
) {
  /**
   * Whether this report takes the place of [last], the outbox's report so far. A list read before a
   * command's write carries a lower count than the command, so it never does. A list with the
   * command's count or a higher one was read after the write, so it does.
   */
  fun replaces(last: BacklogReport): Boolean = writes >= last.writes
}

/**
 * What an optimistic store set needs of its outbox: an enqueue with an id the set made, and the row
 * calls. [AttachedOutbox] provides it, and [keyedByUnit] adapts it for a single store.
 */
internal interface OwnedRows<P> {
  /** [Outbox.enqueue] with the row id [id], on the receiver's default line [line]. */
  fun enqueue(
    id: EntryId,
    payload: P,
    ordering: OutboxOrdering,
    line: String,
    rejectKey: String?,
  ): OutboxOperation

  fun retry(id: EntryId): Operation

  fun discard(id: EntryId): Operation
}

/**
 * The [Outbox] a handle builder returns. It delegates to the [engine] that the data scope runs for
 * the key's sender, and makes each row's id before the insert.
 */
@OptIn(DelicateDataLayerApi::class, ExperimentalUuidApi::class)
internal class AttachedOutbox<E>(val engine: RealOutbox<E>) : Outbox<E>, OwnedRows<E> {
  override val entries: Flow<List<OutboxEntry<E>>> = engine.entries

  override fun enqueue(
    payload: E,
    ordering: OutboxOrdering,
    rejectKey: String?,
  ): OutboxOperation =
    engine.enqueue(EntryId(Uuid.random().toString()), payload, ordering, WHOLE_QUEUE, rejectKey)

  override fun enqueue(
    id: EntryId,
    payload: E,
    ordering: OutboxOrdering,
    line: String,
    rejectKey: String?,
  ): OutboxOperation = engine.enqueue(id, payload, ordering, line, rejectKey)

  override fun retry(id: EntryId): Operation = engine.retry(id)

  override fun discard(id: EntryId): Operation = engine.discard(id)

  override fun operation(id: EntryId): Operation = engine.operation(id)
}

/**
 * The engine of one sender's outbox: its rows in a store, with one drainer per key on its runner.
 * The data scope builds it from the sender when the scope is created, and it drains from then on. A
 * handle joins it later through [attach], once per engine.
 *
 * A change costs the outbox one row per key with a waiting row: its watcher follows the store's
 * heads, and a drain reads only its key's head.
 *
 * Handles hold no store subscription of their own. Each reads its row once after it starts
 * following, and then the drain settles it with the attempt's outcome. A change the outbox didn't
 * make, like a discard by an optimistic store's clear, reaches handles through one
 * [OutboxStore.changes] subscription in [OutboxOperations.watchChanges].
 *
 * Every handle settles in one of these ways:
 * - Its first read finds the row settled or gone.
 * - The drain settles the attempt it follows.
 * - [discard] settles the row's handles Cancelled.
 * - A recheck after a change finds its row settled or gone.
 * - The scope stops.
 *
 * A failed store read settles nothing.
 */
@OptIn(ExperimentalAtomicApi::class, DelicateDataLayerApi::class)
internal class RealOutbox<E>(
  /** Names this outbox in the failures it reports. */
  private val name: String,
  /** The payload type the rows hold, so a handle's key can be checked against it. */
  val descriptor: SerialDescriptor,
  /** The type of the server's answers, or null for a plain key, also checked against a handle. */
  val replyDescriptor: SerialDescriptor?,
  /** Runs the watchers, the handles' first reads and the backoff timers. */
  private val scope: CoroutineScope,
  /** Sends one payload and returns the server's answer. */
  private val deliver: suspend (E, EntryId) -> Delivery<*>,
  /**
   * Encodes the answer of a row written owed, or null for a key whose sends answer with nothing.
   */
  private val replyCodec: PayloadCodec<Any?>?,
  /** The rows. An optimistic store set reads and writes them beside this engine. */
  val store: OutboxStore<E>,
  /** Decides whether a failed send retries and how long its row waits. */
  private val policy: RetryPolicy,
  private val online: StateFlow<Boolean>,
  /** Backoff deadlines outlive the process, so they use wall time. */
  private val clock: Clock,
  /**
   * The sender's handler. It hears the drain's failures: a store's failures to report its rows,
   * rows that fail for good, rows that can't be decoded and a retry policy that throws. The
   * handle's own handler hears its apply, revert and commit failures and its failed commands.
   */
  private val onFailure: (Throwable) -> Unit,
  /** Counts this outbox into the factory's backlog and returns where it reports its backlog. */
  trackBacklog: () -> (BacklogReport) -> Unit,
  /** Hears this outbox's entries and sends, or null for an outbox with no listener. */
  private val events: Events<OutboxListener>?,
) {
  // The drains, which report to the sender's handler
  private val drains = RealActionRunner(scope, onFailure = onFailure)
  // The handle's commands, and the steps a drain takes on a row's key. A failed command came from
  // the handle, so it reports to the handle's handler.
  private val actions = RealActionRunner(scope) { failure -> handleFailure(failure) }
  // Each AtomicReference below changes only through its atomic updates. Nothing observes them, so
  // they need no StateFlow.

  // The handle, once one attached. Set once.
  private val attached = AtomicReference<Attached<E>?>(null)
  // Keys that may hold rows owed to the handle, as OutboxEntry.isOwed defines them. Only a key's
  // own drain lane writes owed rows on it, and a settle clears the mark once they all settle.
  private val owedKeys = AtomicReference(persistentHashSetOf<String>())
  // Keys whose drain stopped because the network was down, until drainWhenBackOnline drains them
  private val offlineKeys = MutableStateFlow(persistentHashSetOf<String>())
  // Counts the commands that wrote a row and the backoffs that ended offline. The watcher reads the
  // heads again after each, and every backlog report carries a count, as BacklogReport explains.
  private val rowWrites = MutableStateFlow(0)
  // Wake-up timers for keys in backoff. The deadline itself is the row's retryAt. A timer that
  // fired stays until a drain claims its row, so a claim that throws doesn't start the wait again.
  private val waking = AtomicReference(persistentMapOf<String, Timer>())
  // How long each key whose drain failed waits to try again. A drain that finishes clears it.
  private val failing = AtomicReference(persistentMapOf<String, Duration>())
  // How long each key whose commit failed waits before it settles its owed rows again. Cleared once
  // the key's owed rows all settle.
  private val owedPauses = AtomicReference(persistentMapOf<String, Duration>())
  // Keys with a commit retry due, so each key has at most one
  private val retryDue = AtomicReference(persistentHashSetOf<String>())
  // The rows on each key that were enqueued with OutboxOrdering.Supersede and may still wait, until
  // a row with another ordering joins the key. A row leaves once it's sent, discarded or gone. One
  // that's sending or failed stays, since a failed send or a retry makes it wait again. Only the
  // key's enqueue lane puts a row here. It lives in memory, so no row stored before a restart is
  // superseded.
  private val superseding = AtomicReference(persistentHashMapOf<String, PersistentSet<EntryId>>())
  // The row of each key whose send failed and whose write of its wait threw, as that write stores
  // it. The key's next drain writes it before it sends.
  private val unwritten = AtomicReference(persistentMapOf<String, OutboxEntry<E>>())
  // The policy's bound on a wait, read once. If the policy throws here, the outbox reports it and
  // sets no bound.
  private val maxWait: Duration =
    try {
      policy.maxDelay.coerceAtLeast(Duration.ZERO)
    } catch (e: Exception) {
      onFailure(e)
      Duration.INFINITE
    }

  /** The store's rows without Sent ones, which the server already has. */
  val entries: Flow<List<OutboxEntry<E>>> =
    store
      .entries()
      .map { rows -> rows.filter { it.status != OutboxStatus.Sent } }
      .distinctUntilChanged()
  // Reports each row the store can't decode until the scope stops
  private val undecodable: AutoCloseable = store.onUndecodable { id, cause ->
    onFailure(UnreadableEntryException(name, id, cause))
  }
  // Counted once nothing above can throw, so an outbox that fails to build leaves no backlog that
  // the factory waits to hear from. An outbox that fails here stops listening too.
  private val onBacklog =
    try {
      trackBacklog()
    } catch (e: Throwable) {
      undecodable.close()
      throw e
    }

  private val operations = OutboxOperations(scope, store, actions, onFailure, ::onRow)

  init {
    scope.launch { watch() }
    scope.launch { drainWhenBackOnline() }
    scope.launch { operations.watchChanges() }
    // The watcher and drains read only heads, which are Queued or Sending. One read of every row
    // lets the store meet a Failed row that doesn't decode, so it hands that row on too. A failed
    // read goes to the handler and stops nothing.
    scope.launch { runCatchingCancellable { store.entries().first() }.onFailure(onFailure) }
    // Completes when the scope stops, even when it had stopped before this outbox was built
    scope.launch { awaitCancellation() }.invokeOnCompletion { stop() }
  }

  /**
   * Reports the backlog on every change of the heads and every network change, and starts a drain
   * for new or changed heads while online. A reconnect rechecks every head. It also reads the heads
   * again after each command that wrote a row, as [rowWritten] explains.
   *
   * When the store fails to report its heads, this reports the failure and watches again after a
   * pause, or at once on reconnect, so rows already stored still send.
   */
  @OptIn(ExperimentalCoroutinesApi::class)
  private suspend fun watch() {
    var pause = STORE_RETRY_FIRST
    while (true) {
      var previous = emptyMap<String, Head>()
      var wasUp = false
      runCatchingCancellable {
          val reads = rowWrites.flatMapLatest { writes -> store.heads().map { writes to it } }
          combine(online, reads) { up, read -> up to read }
            .collect { (up, read) ->
              val (writes, heads) = read
              pause = STORE_RETRY_FIRST
              // Offline too, so a platform can schedule a drain for when the network is back
              onBacklog(BacklogReport(backlogOf(heads), writes))
              val current = heads.associate {
                it.key to Head(it.id, it.status, it.retryAt, it.attempts)
              }
              val keys = current.keys
              if (up) {
                for ((key, head) in current) {
                  if (!wasUp || previous[key] != head) {
                    drain(key)
                  }
                }
                // A timer that fired while offline left its drain undone, and its row may be gone
                if (!wasUp) {
                  (waking.load().keys - keys).forEach(::drain)
                }
              }
              previous = current
              wasUp = up
            }
        }
        .onFailure(onFailure)
      withTimeoutOrNull(pause) { online.dropWhile { it }.first { it } }
      pause = nextStoreRetry(pause)
    }
  }

  /**
   * Drains each key in [offlineKeys] once the network is back. [watch] drains on a reconnect too,
   * but its collector of the [online] state flow never sees a drop that ends before it runs. A
   * drain that read [online] during such a drop has stopped, and nothing else would start another.
   *
   * Each wait reads the flow's value anew, since one collection of [offlineKeys] would skip a set
   * emptied here and filled again with the same keys before the collector looked.
   */
  private suspend fun drainWhenBackOnline() {
    while (true) {
      offlineKeys.first { it.isNotEmpty() }
      online.first { it }
      offlineKeys.getAndUpdate { persistentHashSetOf() }.forEach(::drain)
    }
  }

  /**
   * What [heads] still have to send. Each key waits on its head, so a key whose head backs off
   * holds its later rows too. A head in Sending counts as ready, since a restart sends it again at
   * once, and so does a backoff whose wait is over.
   */
  private fun backlogOf(heads: List<OutboxEntry<E>>): OutboxBacklog {
    val now = clock.now()
    val timers = waking.load()
    var earliest: Instant? = null
    for (head in heads) {
      val retryAt = head.retryAt
      if (head.status == OutboxStatus.Sending || retryAt == null || retryAt <= now) {
        return OutboxBacklog.Ready
      }
      val timer = timers[head.key]?.takeIf { it.waitsFor(head) }
      val until =
        when {
          timer == null -> wakeAt(retryAt, now)
          // Fired, and the drain it started hasn't claimed the row yet
          !timer.job.isActive -> return OutboxBacklog.Ready
          else -> timer.wakeAt
        }
      if (until <= now) {
        return OutboxBacklog.Ready
      }
      if (earliest == null || until < earliest) {
        earliest = until
      }
    }
    return earliest?.let { OutboxBacklog.BackingOff(it) } ?: OutboxBacklog.Empty
  }

  /**
   * Joins [owner], the handle, to this engine, and returns the handle's [Outbox]. [onFailure],
   * which is already guarded, hears the handle's failures. A second handle throws, since the engine
   * would never run its apply, revert or commit.
   *
   * It then reads the owed rows through [readOwed], which settles them. Until that read is done, a
   * drain records a sent row as owed and settles it at once, so a live commit never overtakes an
   * older owed row.
   */
  fun attach(owner: RowOwner<E>, onFailure: (Throwable) -> Unit): AttachedOutbox<E> {
    val handle = Attached(owner, onFailure)
    check(attached.compareAndSet(null, handle)) {
      "Outbox $name already has a handle in this data scope. A handle lives as long as its data " +
        "scope and cannot be released, so build one handle per key, in the one owner of its data. " +
        "An owner with a shorter life creates a data scope of its own with its senders."
    }
    scope.launch { readOwed(handle) }
    return AttachedOutbox(this)
  }

  /**
   * Reads the rows owed to [handle] once, like rows sent in an earlier process that no handle
   * committed. It marks their keys before it marks [handle] ready for live commits, then settles
   * each key through [settleKey], which reads only its own key's owed rows. A send in flight holds
   * its key's drain, so the settles start here and don't wait for it. Each key drains too, which
   * sends what waits on it. When the read fails, this reports it and tries again after a pause.
   */
  private suspend fun readOwed(handle: Attached<E>) {
    var pause = STORE_RETRY_FIRST
    while (true) {
      val read = runCatchingCancellable { store.owed() }
      val rows = read.getOrNull()
      if (rows == null) {
        read.exceptionOrNull()?.let(onFailure)
        delay(pause)
        pause = nextStoreRetry(pause)
        continue
      }
      val keys = rows.mapTo(LinkedHashSet()) { it.key }
      owedKeys.update { current -> keys.fold(current) { all, key -> all.adding(key) } }
      handle.ready = true
      keys.forEach { key -> scope.launch { settleKey(key) } }
      keys.forEach(::drain)
      return
    }
  }

  /** Reports [failure] to the handle's handler, or to the sender's when no handle is attached. */
  private fun handleFailure(failure: Throwable) {
    (attached.load()?.onFailure ?: onFailure)(failure)
  }

  /**
   * Runs the handle's apply for [payload], then inserts it as row [id], in one command. The id
   * comes first, so the handle knows it before the row exists. The row key comes from [ordering]
   * and the receiver's default [line], as [rowKeyOf] gives it.
   *
   * With [rejectKey], the stored reject key is its key on [line], as [onLine] gives it. The runner
   * rejects the call while an earlier command with that key hasn't settled, which covers a row
   * whose insert hasn't returned. The command then reads the rows once and records a rejection
   * while an unsettled row holds the key, which covers a stored row and a restart.
   *
   * With [OutboxOrdering.Supersede], once the row is in, the command discards the rows before it on
   * its key that [superseding] holds, through [discardRow].
   */
  fun enqueue(
    id: EntryId,
    payload: E,
    ordering: OutboxOrdering,
    line: String,
    rejectKey: String?,
  ): OutboxOperation {
    val owner = checkNotNull(attached.load()) { "Outbox $name has no handle" }.owner
    val rowKey = rowKeyOf(ordering, line, id)
    val rejection = rejectKey?.let(::CommandRejectedException)
    val persistedKey = rejectKey?.let { onLine(line, it) }
    return operations.tracked(id, Ordering.Keyed(Enqueue(rowKey)), persistedKey, rejection) {
      attempt ->
      if (
        rejection != null &&
          store.entries().first().any { it.rejectKey == persistedKey && !it.status.isSettled }
      ) {
        // Recorded on the attempt, so no failure handler hears of it
        attempt.rejected(rejection)
        return@tracked
      }
      // Once the change is applied, the row goes in or the change is undone, as RowOwner.apply
      // promises. An insert that throws stored nothing, so no send or revert would reach it.
      withContext(NonCancellable) {
        owner.apply(payload, id)
        rollbackOnFailure({ owner.revert(payload, id) }) {
          store.insert(id, rowKey, payload, persistedKey)
        }
        events?.invoke { entryQueued(id) }
        rowWritten()
        attempt.started()
      }
      // This key's enqueues run in order on this lane, so the map holds the superseding rows
      // before this one. Each is discarded on its own lane, and nothing waits for it.
      val supersedes = ordering is OutboxOrdering.Supersede
      val earlier =
        if (supersedes) {
          val before = superseding.fetchAndUpdate { all ->
            all.putting(rowKey, (all[rowKey] ?: persistentHashSetOf()).adding(id))
          }
          before[rowKey]
        } else {
          superseding.update { it.removing(rowKey) }
          null
        }
      earlier?.forEach { older ->
        actions.run(Ordering.Keyed(Row(older))) { discardRow(older, supersededOn = rowKey) }
      }
      // Without waiting for the watcher, which may be pausing after a store failure
      drain(rowKey)
    }
  }

  /**
   * The row key of row [id] enqueued with [ordering] on the default line [line]: [line] itself for
   * [OutboxOrdering.Serial], the id for [OutboxOrdering.Concurrent], and for [OutboxOrdering.Keyed]
   * and [OutboxOrdering.Supersede] its key on [line] as [onLine] gives it. Stored rows keep their
   * keys, so these formats never change.
   */
  private fun rowKeyOf(ordering: OutboxOrdering, line: String, id: EntryId): String =
    when (ordering) {
      OutboxOrdering.Serial -> line
      OutboxOrdering.Concurrent -> id.value
      is OutboxOrdering.Keyed -> onLine(line, ordering.key)
      is OutboxOrdering.Supersede -> onLine(line, ordering.key)
    }

  /**
   * [key] on the default line [line]: [key] itself when [line] is empty, else the length of [line],
   * `:`, [line], `/` and [key]. The length marks where [line] ends. Without it, line `notes` with
   * key `a/b` and line `notes/a` with key `b` both give `notes/a/b`. With it, they give
   * `5:notes/a/b` and `7:notes/a/b`.
   */
  private fun onLine(line: String, key: String): String =
    if (line.isEmpty()) {
      key
    } else {
      "${line.length}:$line/$key"
    }

  /**
   * Requeues row [id] on its row key, so this handle follows only the new attempt, for the reason
   * [endAttempt] gives. It starts following after the lookup and the requeue, so a store that
   * throws fails this handle with that exception. [requeue] applies a reverted change again.
   *
   * A scope that stops while the write that ends a backoff runs still reports the row, so the
   * scheduler hears of a row that waits for the next owner.
   */
  fun retry(id: EntryId): Operation =
    operations.tracked(id, Ordering.Keyed(Row(id))) { attempt ->
      val row = store.entry(id).first()
      when (row?.status) {
        is OutboxStatus.Failed -> {
          requeue(row)
          rowWritten()
        }
        // Backing off: drop the deadline, then the timer. A row that left Queued since the read no
        // longer waits for its deadline.
        OutboxStatus.Queued if row.retryAt != null -> {
          try {
            val _ = store.update(row.copy(retryAt = null), expected = OutboxStatus.Queued)
          } catch (e: CancellationException) {
            // The scope stopped during the write, which can throw this after it landed. The row
            // then waits with no deadline for the next owner, so it's reported for the scheduler.
            rowWritten()
            throw e
          }
          cancelTimer(row.key, id)
          rowWritten()
        }
        else -> Unit
      }
      // A row that's gone still gets a handle, which its first read settles Cancelled
      attempt.started()
      row?.let { drain(it.key) }
    }

  /**
   * Requeues the Failed [row], and applies its change again first if it was reverted. The new
   * attempt starts with the reverted mark cleared, so its own failure or discard reverts again. A
   * row whose revert hasn't run still shows its change, so this doesn't apply it.
   *
   * If the row isn't requeued, this undoes what it applied, so the change matches the row. A row
   * that changed or went since the read is left as it is.
   *
   * [retry] reads the row where the owner's stop cancels it. So this never starts beside a revert
   * that [endAttempt] runs off the row's key after a stop.
   */
  private suspend fun requeue(row: OutboxEntry<E>) {
    val reapplied =
      if (row.reverted) {
        checkNotNull(attached.load()) { "Outbox $name has no handle" }.owner
      } else {
        null
      }
    // The apply, the cleared mark and an undo are one step, as OutboxEntry.reverted requires
    withContext(NonCancellable) {
      reapplied?.apply(row.payload, row.id)
      operations.forget(row.id)
      val requeued =
        rollbackOnFailure({ reapplied?.revert(row.payload, row.id) }) {
          store.update(
            row.copy(
              status = OutboxStatus.Queued,
              attempts = 0,
              lastError = null,
              reverted = false,
              retryAt = null,
            ),
            expected = row.status,
          )
        }
      if (!requeued) {
        reapplied?.revert(row.payload, row.id)
      }
    }
  }

  /**
   * Reports the backlog Ready after a command wrote a row, then has the watcher read the heads
   * again. The watcher's list can lag the write, so this way a waiter that subscribes once the
   * write returned still sees work owed. A list read before the write never replaces this report,
   * as [BacklogReport.replaces] explains.
   *
   * The new read is at least as new as the write, so its report replaces this one. That holds even
   * when the write changed no head, left nothing to send, or the watcher saw the row come and go
   * before the write returned.
   *
   * The count goes up only after the report, so a new read always follows this Ready. The other way
   * around, the new read could report first, and this Ready would replace it and stay with nothing
   * left to send.
   */
  private fun rowWritten() {
    onBacklog(BacklogReport(OutboxBacklog.Ready, rowWrites.value + 1))
    rowWrites.update { it + 1 }
  }

  // Its caller doesn't own the command, so the handle can't cancel it
  fun discard(id: EntryId): Operation = actions.run(Ordering.Keyed(Row(id))) { discardRow(id) }

  /**
   * Discards row [id] and reverts its change, unless that already happened. It runs on the row's
   * lane. A row that's gone or no longer pending throws.
   *
   * With [supersededOn], a newer row on that row key replaced this one. Then this discards only a
   * Queued row, and leaves a row that's gone or no longer waits as it is. [RowOwner.discarded]
   * hears of every row whose discard landed.
   */
  private suspend fun discardRow(id: EntryId, supersededOn: String? = null) {
    val row = store.entry(id).first()
    val superseded = supersededOn != null
    if (superseded && row?.status != OutboxStatus.Queued) {
      // A row that's sending or failed may wait again, and a newer row then supersedes it
      if (row == null || row.status.isSettled) {
        stopSuperseding(supersededOn, id)
      }
      return
    }
    checkNotNull(row) { "$id is gone" }
    val pending = row.status == OutboxStatus.Queued || row.status is OutboxStatus.Failed
    // The reverted mark and the revert are one step, as OutboxEntry.reverted requires
    withContext(NonCancellable) {
      val discarded =
        pending &&
          store.update(
            row.copy(status = OutboxStatus.Discarded, reverted = true),
            expected = row.status,
          )
      if (superseded && !discarded) {
        return@withContext
      }
      check(discarded) { "$id is no longer pending" }
      stopSuperseding(row.key, id)
      events?.invoke { entryDiscarded(id) }
      attached.load()?.owner?.discarded(id, row.payload)
      operations.forget(id)
      operations.settleFollowers(id, OperationState.Cancelled)
      // A head that was backing off takes its timer along, so the next row sends now. The key
      // drains without a timer too, since a drain that read this row as the head may be about to
      // start one for it.
      cancelTimer(row.key, id)
      rowWritten()
      drain(row.key)
      // A throw fails this handle and reaches the handle's handler. The row stays Discarded.
      if (!row.reverted) {
        checkNotNull(attached.load()) { "Outbox $name has no handle" }.owner.revert(row.payload, id)
      }
    }
  }

  fun operation(id: EntryId): Operation = operations.operation(id)

  /** Drops row [id] from [key]'s [superseding] rows once it can't wait again. */
  private fun stopSuperseding(key: String, id: EntryId) {
    superseding.update { all ->
      val left = all[key]?.removing(id) ?: return@update all
      if (left.isEmpty()) {
        all.removing(key)
      } else {
        all.putting(key, left)
      }
    }
  }

  /**
   * One drainer per key, through [sendQueued]. Repeated calls coalesce. When a drain throws, like
   * on a store failure, the outbox reports it and tries again after a pause, since no new row or
   * reconnect may come to start another.
   */
  private fun drain(key: String) {
    drains.run(Ordering.Keyed(Drain(key), OnPrevious.Supersede)) {
      try {
        sendQueued(key)
      } catch (t: Throwable) {
        // Not when the owner stopped
        if (currentCoroutineContext().isActive) {
          drainLater(key)
        }
        throw t
      }
      failing.update { it.removing(key) }
    }
  }

  /** Stores [key]'s next pause in this map, as [nextStoreRetry] gives it, and returns it. */
  private fun AtomicReference<PersistentMap<String, Duration>>.nextPause(key: String): Duration =
    updateAndFetch {
      it.putting(key, nextStoreRetry(it[key]))
    }
    .getValue(key)

  private fun drainLater(key: String) {
    val pause = failing.nextPause(key)
    scope.launch {
      delay(pause)
      drain(key)
    }
  }

  /**
   * Settles [key]'s owed rows, sends its heads, then settles again. The first settle lets a row
   * owed from before, like one a handle that just attached found, commit before a newer row sends.
   * The second settles what the sends left owed. A settle needs no network, so both run offline.
   */
  private suspend fun sendQueued(key: String) {
    settleKey(key)
    sendHeads(key)
    settleKey(key)
  }

  /**
   * Sends [key]'s head until none is left, the key backs off or the network drops.
   *
   * [inSendOrder] commits owed rows by send time, so a row that will be owed records a time later
   * than every owed Sent row on [key], even when two sends read the same time or the clock was set
   * back between them.
   *
   * A call reads the latest of those times at most once, before a send, and only while no
   * [liveHandle] rules such a row out. Only this lane writes owed Sent rows on [key], so after the
   * read the call keeps the time current itself.
   *
   * The read comes before the timer check and the claim. If it throws, or the owner stops while it
   * runs, the key's timer stays and the head isn't sent, so no row is sent and then stored without
   * that send time.
   *
   * If [writeWait] couldn't store a wait, this stores it first, so the head it leaves Sending isn't
   * sent at once.
   */
  private suspend fun sendHeads(key: String) {
    // A write needs no network, so this comes before the online check
    unwritten.load()[key]?.let { writeWait(key, it) }
    var latestOwed: Instant? = null
    var readOwed = false
    while (true) {
      // The one place a drain stops for the network. The checks below come back here.
      if (!online.value) {
        offlineKeys.update { it.adding(key) }
        break
      }
      val head = store.head(key)
      if (head == null) {
        // Nothing waits on the key, so a timer left for a row that was discarded or sent
        // elsewhere goes too
        waking.load()[key]?.let { timer ->
          timer.job.cancel()
          dropTimer(key, timer)
        }
        break
      }
      if (!readOwed && liveHandle(key) == null) {
        latestOwed = latestOwedSend(key)
        readOwed = true
      }
      // The reads suspend, so the network may have dropped meanwhile
      if (!online.value) {
        continue
      }
      // A timer holds the key only while its row is still the head with the same deadline, so this
      // drops one left from a row discarded or retried meanwhile.
      //
      // Wall time can pass a timer's wake time first, like while the device sleeps, so the clock
      // decides too. A timer that fired ends the wait even when the row's deadline still lies
      // ahead, like after the clock was set back. A timer whose wait is over stays until the claim
      // lands, so a claim that throws doesn't start the wait again.
      val now = clock.now()
      val timer = waking.load()[key]
      var waited = false
      if (timer != null) {
        if (timer.waitsFor(head)) {
          if (timer.job.isActive && timer.wakeAt > now) {
            break
          }
          waited = true
        } else {
          timer.job.cancel()
          dropTimer(key, timer)
        }
      }
      val retryAt = head.retryAt
      // Still backing off, perhaps since before a restart. A row left Sending by a dead process
      // already ended its wait, so it sends at once.
      val sending = head.status == OutboxStatus.Sending
      if (retryAt != null && retryAt > now && !waited && !sending) {
        backOff(key, head.id, retryAt)
        break
      }
      // A store may not check for cancellation, and a stopped owner claims no further row
      currentCoroutineContext().ensureActive()
      // The claim checks the status only. It fails when the row was discarded since the read, and
      // the loop reads the head again. A retry of a backing-off row leaves it Queued, so the claim
      // still lands. The claim ends the row's wait, so it clears the deadline, and a deadline the
      // drain read earlier never comes back.
      val claimed = head.copy(status = OutboxStatus.Sending, retryAt = null)
      if (!store.update(claimed, expected = head.status)) {
        continue
      }
      // The wait ended with the claim, so the timer kept for it goes now
      if (timer != null && waited) {
        timer.job.cancel()
        dropTimer(key, timer)
      }
      operations.showFollowers(head.id, OperationState.Running)
      // The claim suspends too, so check the network once more. A send started offline would fail
      // for nothing. A row that was Queued goes back to Queued with no deadline, and sends at once
      // on reconnect. A row that was Sending already may have reached the server, so it stays
      // Sending, out of discard's reach, and sends again on reconnect.
      if (!online.value) {
        if (!sending) {
          // A row that a clear discarded fails the status check, and the next pass reads the head
          // again
          val _ =
            store.update(
              claimed.copy(status = OutboxStatus.Queued),
              expected = OutboxStatus.Sending,
            )
          operations.showFollowers(head.id, OperationState.Queued)
        }
        continue
      }
      // The claim may not check for cancellation either, and a stopped owner starts no send. The
      // row it claimed stays Sending and sends on the next start.
      currentCoroutineContext().ensureActive()
      val attempts = head.attempts + 1
      events?.invoke { sendStart(head.id, attempts) }
      val result =
        try {
          runCatchingCancellable { deliver(head.payload, head.id) }
        } catch (e: CancellationException) {
          // The owner stopped, which runCatchingCancellable rethrows
          events?.invoke { sendEnd(head.id, attempts, SendOutcome.Cancelled) }
          throw e
        }
      val failure = result.exceptionOrNull()
      if (failure == null) {
        events?.invoke { sendEnd(head.id, attempts, SendOutcome.Accepted) }
        val sentAt = clock.now()
        // One millisecond is the precision the stores keep
        val owedAt = latestOwed?.let { maxOf(sentAt, it + 1.milliseconds) } ?: sentAt
        delivered(head, result.getOrThrow(), sentAt, owedAt)
        // An upper bound from here on. A row committed at once isn't owed, and a later time on the
        // next owed row does no harm.
        latestOwed = owedAt
        continue
      }
      // Read once, so one value decides the whole outcome. A failure made offline spends no attempt
      // and starts no wait, so the policy isn't asked. The next pass reads the network again, so a
      // reconnect since this read still sends the row.
      if (failure !is PermanentFailure && !online.value) {
        events?.invoke { sendEnd(head.id, attempts, SendOutcome.RetryScheduled) }
        // The head may still hold the deadline of the backoff that ended before this send
        val requeued =
          head.copy(
            status = OutboxStatus.Queued,
            lastError = failure.errorText(),
            retryAt = null,
          )
        writeWait(key, requeued)
        continue
      }
      val delay =
        if (failure is PermanentFailure) {
          null
        } else {
          delayAfter(attempts, failure)
        }
      if (delay == null) {
        events?.invoke { sendEnd(head.id, attempts, SendOutcome.Failed) }
        fail(head, failure, attempts)
      } else {
        events?.invoke { sendEnd(head.id, attempts, SendOutcome.RetryScheduled) }
        val nextAt = clock.now() + delay
        val waiting =
          head.copy(
            status = OutboxStatus.Queued,
            attempts = attempts,
            lastError = failure.errorText(),
            retryAt = nextAt,
          )
        writeWait(key, waiting)
        // The next pass checks that the row is still the head before the timer holds the key
        backOff(key, head.id, nextAt)
      }
    }
  }

  /**
   * Stores [waiting], a row on [key] that waits for a backoff or the network, over its Sending row
   * through [endAttempt], and shows its handles Queued. A write that throws leaves the row Sending,
   * which a drain sends at once. So [unwritten] keeps [waiting] until a drain of [key] has stored
   * it, and the wait holds while this outbox lives.
   */
  private suspend fun writeWait(key: String, waiting: OutboxEntry<E>) {
    try {
      // A row that a clear discarded fails the status check, and has no wait to store
      val _ = endAttempt(waiting.id) { store.update(waiting, expected = OutboxStatus.Sending) }
    } catch (t: Throwable) {
      unwritten.update { it.putting(key, waiting) }
      throw t
    }
    unwritten.update { it.removing(key) }
    operations.showFollowers(waiting.id, OperationState.Queued)
  }

  /**
   * Records that [head] sent at [sentAt] with the server's answer [delivery].
   *
   * A [liveHandle] commits the row first, even if the owner stops, and then one write marks it Sent
   * and committed, with no answer kept.
   *
   * Otherwise, or when the live commit threw, this writes the row owed: Sent and not committed,
   * with the answer encoded on it and [owedAt] as its send time. After a live commit threw,
   * [settleLater] commits again. If the answer fails to encode, this reports it and the row keeps
   * [UNKNOWN_REPLY], so its commit runs with the answer unknown.
   */
  private suspend fun delivered(
    head: OutboxEntry<E>,
    delivery: Delivery<*>,
    sentAt: Instant,
    owedAt: Instant,
  ) {
    val handle = liveHandle(head.key)
    if (handle != null) {
      val committed =
        withContext(NonCancellable) {
          val took = commit(handle, head, delivery, sentAt, expected = OutboxStatus.Sending)
          if (took != null) {
            // A write that throws leaves the row Sending, so it sends and commits again, and the
            // handle keeps what it knows
            val written =
              writeSent(
                head,
                head.copy(
                  status = OutboxStatus.Sent,
                  committed = true,
                  sentAt = sentAt,
                  reply = null,
                  retryAt = null,
                ),
              )
            handle.owner.committed(head.id)
            // A row that a clear dropped reports no commit
            if (took && written) {
              events?.invoke { entryCommitted(head.id) }
            }
          }
          took != null
        }
      if (committed) {
        return
      }
    }
    val encoded = runCatching { encodeReply(head.id, delivery) }
    encoded.exceptionOrNull()?.let(onFailure)
    val owed =
      head.copy(
        status = OutboxStatus.Sent,
        committed = false,
        sentAt = owedAt,
        reply = encoded.getOrElse { UNKNOWN_REPLY },
        retryAt = null,
      )
    if (writeSent(head, owed)) {
      if (handle != null) {
        // The live commit just failed, so the key settles after a pause and not in the call below
        settleLater(head.key)
      }
      owe(head.key)
    }
  }

  /**
   * Drains [key] again after the pause in [owedPauses], so its owed rows settle once a failed
   * commit or store call can land.
   *
   * Until the retry fires, [settleKey] leaves the key's owed rows alone, whatever drains the key
   * meanwhile, like an enqueue, a later row's send or a reconnect. None of those can fix the store
   * error, so a key whose commits keep failing makes one attempt per pause, however many rows wait
   * on it.
   */
  private fun settleLater(key: String) {
    if (key in retryDue.fetchAndUpdate { it.adding(key) }) {
      return
    }
    val pause = owedPauses.nextPause(key)
    scope.launch {
      delay(pause)
      retryDue.update { it.removing(key) }
      drain(key)
    }
  }

  /**
   * The handle when it can take the outcome of a send on [key] at once: it's ready, and [owedKeys]
   * marks no owed row on [key], so nothing older has to settle first. The mark answers without a
   * store read.
   */
  private fun liveHandle(key: String): Attached<E>? =
    attached.load()?.takeIf { it.ready && key !in owedKeys.load() }

  /** The latest send time among [key]'s owed Sent rows, or null when it holds none. */
  private suspend fun latestOwedSend(key: String): Instant? =
    store.owed(key).filter { it.status == OutboxStatus.Sent }.mapNotNull { it.sentAt }.maxOrNull()

  /**
   * Writes [sent] over the Sending [head] through [endAttempt] and settles the handles that follow
   * it. Returns false when something else moved the row, like a clear.
   */
  private suspend fun writeSent(head: OutboxEntry<E>, sent: OutboxEntry<E>): Boolean =
    endAttempt(head.id) {
      val written = store.update(sent, expected = OutboxStatus.Sending)
      if (written) {
        operations.settleFollowers(head.id, OperationState.Succeeded)
        stopSuperseding(head.key, head.id)
      }
      written
    }

  /** Row [id]'s answer [delivery] as the text the row keeps, or null for an answer of nothing. */
  private fun encodeReply(id: EntryId, delivery: Delivery<*>): String? =
    when (delivery) {
      Delivery.Acknowledged -> null
      is Delivery.Replaced ->
        checkNotNull(replyCodec) { "Outbox $name has no reply codec for the answer to ${id.value}" }
          .encode(delivery.value)
    }

  /**
   * Marks [key] as holding a row owed to the handle, then settles it if a handle is attached.
   *
   * The order makes sure no owed row is missed. The caller wrote the row, and this marks the key
   * and then reads the handle. [attach] sets the handle and then reads the store. So either this
   * sees the handle and settles the row, or the attach's read finds the row and settles its key.
   *
   * With a handle, the key is marked again inside the settle step. A settle that read the key's
   * rows before the caller's write may clear the mark after it, and the row would stay owed with no
   * mark.
   */
  private suspend fun owe(key: String) {
    owedKeys.update { it.adding(key) }
    val handle = attached.load() ?: return
    onLane(Settle(key)) {
      owedKeys.update { it.adding(key) }
      settleMarked(handle, key)
    }
  }

  /**
   * [owed], one key's owed rows oldest first, with the Sent rows in the order they sent: by
   * [OutboxEntry.sentAt], and in queue order when two share a time, like rows stored by an older
   * app version. Failed rows keep their places. A retried older row can send after a newer one, and
   * the server then holds the older row's change, so its commit comes last too.
   */
  private fun inSendOrder(owed: List<OutboxEntry<E>>): List<OutboxEntry<E>> {
    val sent = owed.filter { it.status == OutboxStatus.Sent }
    if (sent.size < 2) {
      return owed
    }
    // A stable sort, so equal times keep queue order
    val bySendTime = sent.sortedBy { it.sentAt ?: Instant.DISTANT_FUTURE }.iterator()
    return owed.map { row ->
      if (row.status == OutboxStatus.Sent) {
        bySendTime.next()
      } else {
        row
      }
    }
  }

  /**
   * Settles [key]'s rows owed to the handle in the order [inSendOrder] gives, reading only [key]'s
   * owed rows. It skips a key whose commit retry is due, for the reason [settleLater] gives.
   *
   * [key]'s drain calls this, and so does a handle as it attaches, while a send may hold the drain.
   * So each settle runs as a step on the key's own lane through [onLane], and no two settles of a
   * key overlap. The checks here answer without a step for a key that owes nothing.
   */
  private suspend fun settleKey(key: String) {
    val handle = attached.load() ?: return
    if (key !in owedKeys.load() || key in retryDue.load()) {
      return
    }
    onLane(Settle(key)) { settleMarked(handle, key) }
  }

  /**
   * The settle step of [settleKey] and [owe], which checks [key]'s mark again, since a step before
   * this one may have settled the key. When a store call or commit throws, this reports it, stops
   * the key there and leaves it marked, so later rows wait until [settleLater] drains the key
   * again.
   */
  private suspend fun settleMarked(handle: Attached<E>, key: String) {
    if (key !in owedKeys.load() || key in retryDue.load()) {
      return
    }
    val settled = runCatchingCancellable {
      // A store may not check for cancellation, and a stopped owner reads and settles no more rows
      currentCoroutineContext().ensureActive()
      inSendOrder(store.owed(key)).all { row ->
        currentCoroutineContext().ensureActive()
        settleOwed(handle, row)
      }
    }
      .onFailure(onFailure)
      .getOrDefault(false)
    if (settled) {
      owedKeys.update { it.removing(key) }
      owedPauses.update { it.removing(key) }
    } else {
      settleLater(key)
    }
  }

  /** Settles one [row] owed to [handle], and returns false when its commit threw. */
  private suspend fun settleOwed(handle: Attached<E>, row: OutboxEntry<E>): Boolean =
    withContext(NonCancellable) {
      if (row.status == OutboxStatus.Sent && !row.committed) {
        val sentAt = row.sentAt ?: clock.now()
        val took =
          commit(handle, row, decodeReply(handle, row), sentAt, expected = OutboxStatus.Sent)
            ?: return@withContext false
        // The write that marks the row committed also clears the answer. A write that throws keeps
        // the row owed with its answer for the next commit, after a pause.
        val written =
          store.update(row.copy(committed = true, reply = null), expected = OutboxStatus.Sent)
        handle.owner.committed(row.id)
        // A row that a clear dropped reports no commit
        if (took && written) {
          events?.invoke { entryCommitted(row.id) }
        }
      } else if (row.status is OutboxStatus.Failed && !row.reverted) {
        onRow(row.id) {
          // The reverted mark and the revert are one step, as OutboxEntry.reverted requires. The
          // step runs in the owner's scope, which the NonCancellable above doesn't cover.
          withContext(NonCancellable) {
            // The row may have been retried or discarded since the read, and then this writes
            // nothing
            if (store.update(row.copy(reverted = true), expected = row.status)) {
              runCatchingCancellable { handle.owner.revert(row.payload, row.id) }
                .onFailure(handle.onFailure)
            }
          }
        }
      }
      true
    }

  /**
   * The answer stored on [row], or null when it's unknown. It's unknown when [UNKNOWN_REPLY] stands
   * in for one that failed to encode, which the send already reported, or when it doesn't decode,
   * which this reports to [handle]'s handler.
   */
  private fun decodeReply(handle: Attached<E>, row: OutboxEntry<E>): Delivery<*>? {
    val text = row.reply ?: return Delivery.Acknowledged
    if (text == UNKNOWN_REPLY) {
      return null
    }
    return try {
      Delivery.Replaced(checkNotNull(replyCodec) { "Outbox $name has no reply codec" }.decode(text))
    } catch (e: Exception) {
      handle.onFailure(
        IllegalStateException(
          "Outbox $name cannot decode the server's answer to row ${row.id.value}, so its handle " +
            "commits the row without it",
          e,
        )
      )
      null
    }
  }

  /**
   * [RowOwner.commit] on [handle], and whether the handle took the row, or null when it threw. The
   * handle's handler hears of a throw, and the caller keeps the row owed.
   */
  private suspend fun commit(
    handle: Attached<E>,
    row: OutboxEntry<E>,
    delivery: Delivery<*>?,
    sentAt: Instant,
    expected: OutboxStatus,
  ): Boolean? = runCatchingCancellable {
    handle.owner.commit(row, delivery, sentAt, expected)
  }
    .onFailure(handle.onFailure)
    .getOrNull()

  /**
   * Fails [head] for good after [failure] ended its [attempts]th attempt. Handles that follow the
   * attempt settle with [failure] when it's a [PermanentFailure], or else with a [PermanentFailure]
   * caused by it, so a caller can branch on its type. The sender's handler hears [failure] once.
   *
   * A [liveHandle] then reverts the row's change. Otherwise this writes the row owed, and the
   * handle reverts it in its turn among the key's owed rows.
   */
  private suspend fun fail(head: OutboxEntry<E>, failure: Throwable, attempts: Int) {
    val status = OutboxStatus.Failed(failure.errorText())
    val outcome = OperationState.Failed(failure as? PermanentFailure ?: PermanentFailure(failure))
    val handle = liveHandle(head.key)
    // One step, so the reverted mark and the revert stay together, as OutboxEntry.reverted
    // requires, and a retry of the row waits for both
    val failed =
      endAttempt(head.id) {
        // Before the write, so a handle that reads the Failed row before it settles gets this
        operations.remember(head.id, status, outcome)
        val failed =
          store.update(
            // The claim ended the row's wait, so the deadline read before it goes too
            head.copy(
              status = status,
              attempts = attempts,
              reverted = head.reverted || handle != null,
              retryAt = null,
            ),
            expected = OutboxStatus.Sending,
          )
        if (failed) {
          operations.settleFollowers(head.id, outcome)
          if (handle != null && !head.reverted) {
            runCatchingCancellable { handle.owner.revert(head.payload, head.id) }
              .onFailure(handle.onFailure)
          }
          onFailure(failure)
        } else {
          operations.forget(head.id)
        }
        failed
      }
    // After the write, so the read of the key's owed rows stops when the owner stops
    if (failed && handle == null && !head.reverted) {
      owe(head.key)
    }
  }

  /**
   * The policy's wait after [failure] ended attempt [attempt], cut to [maxWait], or null to fail
   * the row. When the policy throws, the outbox reports it and the row waits
   * [POLICY_FAILURE_DELAY], so a broken policy never drops a change.
   */
  private fun delayAfter(attempt: Int, failure: Throwable): Duration? {
    val delay =
      try {
        policy.delayAfter(attempt, failure)
      } catch (e: Exception) {
        onFailure(e)
        POLICY_FAILURE_DELAY
      }
    return delay?.coerceIn(Duration.ZERO, maxWait)
  }

  /**
   * When a wait for a deadline of [retryAt] that starts at [now] ends: at [retryAt], or after
   * [maxWait] if that comes first.
   */
  private fun wakeAt(retryAt: Instant, now: Instant): Instant =
    if (maxWait.isInfinite()) {
      retryAt
    } else {
      minOf(retryAt, now + maxWait)
    }

  /**
   * Runs [block] as a step on row [id]'s key, where [retry] and [discard] run, as [onLane] does.
   */
  private suspend fun <R> onRow(id: EntryId, block: suspend () -> R): R = onLane(Row(id), block)

  /**
   * Runs [block] as a step on [lane], a key of [actions], behind the steps already on it. It
   * returns what [block] returned, or rethrows what it threw.
   *
   * The step runs in the owner's scope. The owner's stop cancels a step that hasn't started, and
   * this then throws a CancellationException, even to a caller that waits in NonCancellable. That
   * exception also takes the place of a throw from [block] while the owner stops. A step that must
   * finish once it starts takes NonCancellable inside [block].
   */
  private suspend fun <R> onLane(lane: Any, block: suspend () -> R): R {
    val result = CompletableDeferred<Result<R>>()
    val command =
      actions.run(Ordering.Keyed(lane)) { result.complete(runCatchingCancellable { block() }) }
    // A command cancelled before it ran, like when the owner stops, left its rows as they were
    command.invokeOnSettled {
      result.complete(Result.failure(CancellationException("The owner stopped before $lane")))
    }
    return result.await().getOrThrow()
  }

  /**
   * Runs [block], the write that ends the attempt of the Sending row [id], and returns what it
   * returned. Once a send has ended, this write comes before the drain reads anything, and the
   * owner's stop doesn't cut it off. So the owner's stop leaves a row Sending only when it comes
   * after the row's claim and before its send has ended.
   *
   * A crash or a store that can't write leaves one too, and the next drain sends it again with the
   * same id. A row whose wait the store couldn't write still waits while this outbox lives, since
   * [writeWait] writes the wait again first.
   *
   * While the owner lives, [block] runs as a step on the row's key through [onRow]. So a [retry]
   * never starts between the write and the settle of the row's handles, a handle the retry
   * registers hears only the new attempt, and a retry that read the row earlier never writes its
   * old copy over this write.
   *
   * The owner's stop cancels a step that hasn't started, and the drain then runs [block] itself.
   * That's safe because the drain owns a Sending row: [retry] and [discard] leave it as it is, no
   * command starts after the stop, and a clear that discards the row fails the status check in the
   * write.
   */
  private suspend fun <R> endAttempt(id: EntryId, block: suspend () -> R): R =
    withContext(NonCancellable) {
      var started = false
      try {
        onRow(id) {
          started = true
          // The step runs in the owner's scope, which the NonCancellable above doesn't cover
          withContext(NonCancellable) { block() }
        }
      } catch (e: CancellationException) {
        if (started) {
          throw e
        }
        block()
      }
    }

  /** Wakes [key]'s drain when the backoff of its head row [id] ends. */
  private fun backOff(key: String, id: EntryId, retryAt: Instant) {
    val wakeAt = wakeAt(retryAt, clock.now())
    val wait = scope.launch(start = CoroutineStart.LAZY) { awaitClock(clock, wakeAt, maxWait) }
    val timer = Timer(id, retryAt, wakeAt, wait)
    waking.update { it.putting(key, timer) }
    timer.job.invokeOnCompletion { cause ->
      // Cancelled by retry(), by discard(), by a drain that found it stale, or by a drain once it
      // claimed the row. Each of those drains itself.
      if (cause == null) {
        // Offline, the drain claims nothing, so no head changes and the watcher would report
        // nothing. The row's wait is over, so the watcher reads the heads again and reports it.
        if (!online.value) {
          rowWrites.update { it + 1 }
        }
        drain(key)
      } else {
        dropTimer(key, timer)
      }
    }
    timer.job.start()
  }

  /** Removes [timer] from [key] unless another timer has replaced it. */
  private fun dropTimer(key: String, timer: Timer) {
    waking.update { current ->
      if (current[key] === timer) {
        current.removing(key)
      } else {
        current
      }
    }
  }

  /** Cancels [key]'s timer if it waits for row [id]. */
  private fun cancelTimer(key: String, id: EntryId) {
    val timer = waking.load()[key]?.takeIf { it.id == id } ?: return
    timer.job.cancel()
    dropTimer(key, timer)
  }

  /** How many backoff timers this outbox holds. For tests, which can't see a leak otherwise. */
  internal val timersHeld: Int
    get() = waking.load().size

  /** How many keys hold a row that a newer row may supersede. For tests, like [timersHeld]. */
  internal val keysSuperseding: Int
    get() = superseding.load().size

  internal val rowsFollowed: Int
    get() = operations.rowsFollowed

  private fun stop() {
    operations.stop()

    try {
      undecodable.close()
    } catch (e: Exception) {
      onFailure(e)
    }
  }

  /**
   * The handle joined to this engine, with its handler, already guarded. [readOwed] sets [ready].
   */
  private class Attached<E>(val owner: RowOwner<E>, val onFailure: (Throwable) -> Unit) {
    @Volatile var ready = false
  }

  // Keys on this outbox's own ActionRunners, which no other outbox shares
  private data class Enqueue(val key: String)

  /** The fields of a key's head that the watcher compares. A change in any one drains the key. */
  private data class Head(
    val id: EntryId,
    val status: OutboxStatus,
    val retryAt: Instant?,
    val attempts: Int,
  )

  private data class Drain(val key: String)

  private data class Row(val id: EntryId)

  /** The lane a key's owed rows settle on. */
  private data class Settle(val key: String)

  /**
   * A backoff timer: the head row it waits for, that row's deadline [retryAt], and [wakeAt], when
   * the wait ends, which the policy's bound can bring before [retryAt].
   */
  private class Timer(val id: EntryId, val retryAt: Instant, val wakeAt: Instant, val job: Job) {
    /**
     * Whether [head] is still the row this timer waits for, with the same deadline. Stores may keep
     * the deadline in epoch milliseconds, so the deadlines compare at that precision.
     */
    fun waitsFor(head: OutboxEntry<*>): Boolean =
      head.id == id && head.retryAt?.toEpochMilliseconds() == retryAt.toEpochMilliseconds()
  }
}

private const val WHOLE_QUEUE = ""

/**
 * What [OutboxEntry.reply] holds when the server's answer failed to encode, so the commit runs with
 * the answer unknown. The JSON and Base64 codecs never write it, since JSON never starts with `}`
 * and Base64 has no `}` and no space. An app version from before it existed fails to decode it, and
 * so it takes the same unknown-answer path.
 */
internal const val UNKNOWN_REPLY = "} unknown reply"

/**
 * How many chars of a failure's text an entry keeps. The outbox cuts a longer text, so an error
 * message never makes a stored row too large to read back.
 */
internal const val MAX_ERROR_CHARS = 16384

/**
 * The text an entry keeps of this failure, its `toString` cut to [MAX_ERROR_CHARS]. A cut inside a
 * surrogate pair drops the whole pair. Half a pair may not read back as it was stored, and the
 * outbox matches a stored failure by its text.
 */
private fun Throwable.errorText(): String {
  val text = toString()
  return if (text.length <= MAX_ERROR_CHARS) {
    text
  } else if (text[MAX_ERROR_CHARS - 1].isHighSurrogate()) {
    text.take(MAX_ERROR_CHARS - 1)
  } else {
    text.take(MAX_ERROR_CHARS)
  }
}

// The longest a backoff timer waits before it reads the wall clock again
private val TIMER_STEP = 1.minutes

// How long a row waits when the retry policy throws instead of deciding
private val POLICY_FAILURE_DELAY = 1.minutes

/**
 * Waits until [clock] reaches [deadline], or until [maxWait] has passed, whichever comes first.
 * `delay` follows a monotonic clock, which stops while an Android device sleeps, so this waits in
 * steps of at most [TIMER_STEP] and reads the clock after each. A deadline that passed during sleep
 * then fires within one step of waking. The steps add up to the time waited, so a clock set back
 * meanwhile can't stretch the wait past [maxWait].
 */
internal suspend fun awaitClock(
  clock: Clock,
  deadline: Instant,
  maxWait: Duration = Duration.INFINITE,
) {
  var waited = Duration.ZERO
  while (true) {
    val left = deadline - clock.now()
    if (left <= Duration.ZERO || waited >= maxWait) {
      return
    }
    val step = minOf(left, TIMER_STEP, maxWait - waited)
    delay(step)
    waited += step
  }
}

/** [RealOutbox.timersHeld] of this outbox's engine. */
internal val Outbox<*>.timersHeld: Int
  get() = (this as AttachedOutbox<*>).engine.timersHeld

/** [RealOutbox.rowsFollowed] of this outbox's engine. */
internal val Outbox<*>.rowsFollowed: Int
  get() = (this as AttachedOutbox<*>).engine.rowsFollowed

/** [RealOutbox.keysSuperseding] of this outbox's engine. */
internal val Outbox<*>.keysSuperseding: Int
  get() = (this as AttachedOutbox<*>).engine.keysSuperseding
