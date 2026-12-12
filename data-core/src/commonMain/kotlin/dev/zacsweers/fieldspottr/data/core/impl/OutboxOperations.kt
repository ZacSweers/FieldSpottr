// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.impl

import dev.zacsweers.fieldspottr.data.core.Admission
import dev.zacsweers.fieldspottr.data.core.CommandRejectedException
import dev.zacsweers.fieldspottr.data.core.DelicateDataLayerApi
import dev.zacsweers.fieldspottr.data.core.EntryId
import dev.zacsweers.fieldspottr.data.core.Operation
import dev.zacsweers.fieldspottr.data.core.OperationState
import dev.zacsweers.fieldspottr.data.core.Ordering
import dev.zacsweers.fieldspottr.data.core.OutboxChange
import dev.zacsweers.fieldspottr.data.core.OutboxEntry
import dev.zacsweers.fieldspottr.data.core.OutboxOperation
import dev.zacsweers.fieldspottr.data.core.OutboxStatus
import dev.zacsweers.fieldspottr.data.core.OutboxStore
import dev.zacsweers.fieldspottr.data.core.PermanentFailure
import dev.zacsweers.fieldspottr.data.core.runCatchingCancellable
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.fetchAndUpdate
import kotlin.concurrent.atomics.update
import kotlin.time.Duration
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.PersistentSet
import kotlinx.collections.immutable.persistentHashMapOf
import kotlinx.collections.immutable.persistentHashSetOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Tracks one attempt per operation. Only the owner can advance or settle a followed row. */
@OptIn(ExperimentalAtomicApi::class, DelicateDataLayerApi::class)
internal class OutboxOperations<E>(
  private val scope: CoroutineScope,
  private val store: OutboxStore<E>,
  private val actions: RealActionRunner,
  private val backlog: BacklogTracker,
  private val onFailure: (Throwable) -> Unit,
  private val onRow: suspend (EntryId, suspend () -> Boolean) -> Boolean,
) {
  // The unsettled handles following each row's current attempt, so the attempt's outcome reaches
  // them and a recheck finds them
  private val follows = AtomicReference(Follows())
  // Set once the scope stops, so a handle that starts following later settles at once
  private val stopped = AtomicBoolean(false)
  // Bounds the handles' row reads in flight
  private val rowReads = Semaphore(MAX_ROW_READS)
  // The outcome of each row this outbox failed for good, until a retry or discard moves the row on,
  // so a handle that reads the row in this process carries the exception send threw. It keeps the
  // newest MAX_REMEMBERED_FAILURES, oldest first.
  private val failedRows = AtomicReference(persistentMapOf<EntryId, FailedRow>())
  // Rows whose recheck failed to read them, with the pause before the next recheck and whether one
  // is scheduled. Cleared by a recheck that reads its row.
  private val rechecks = AtomicReference(persistentHashMapOf<EntryId, Recheck>())
  // Rows with a recheck running, and whether another was asked for meanwhile
  private val checking = AtomicReference(persistentHashMapOf<EntryId, Boolean>())

  fun operation(id: EntryId): Operation {
    val state = MutableStateFlow<OperationState>(OperationState.Queued)
    // Before the first read, so a change after the read reaches the handle through a recheck
    follow(id, state)
    val handle = latched(state, id) { stateOf(id, readRow(id)) }
    return Operation.of(handle)
  }

  /**
   * A handle on row [id]: Queued until [write] reports the row through [Attempt.started], then the
   * outcome of that row's current attempt. A command that settles Cancelled after its row was
   * written still follows the row.
   *
   * With a [rejectKey], the command runs with a [RejectKey] of it as its reject key. A call the
   * runner rejects returns a handle that has already failed with [rejection], the caller's form of
   * the key. No caller can build a [RejectKey], so an apply's own [CommandRejectedException] never
   * reads as a rejection.
   */
  fun tracked(
    id: EntryId,
    ordering: Ordering,
    rejectKey: String? = null,
    rejection: CommandRejectedException? = null,
    write: suspend (attempt: Attempt) -> Unit,
  ): OutboxOperation {
    val attempt = Attempt(id, MutableStateFlow(OperationState.Queued))
    val runnerKey = rejectKey?.let(::RejectKey)
    val admission = runnerKey?.let(Admission::Reject) ?: Admission.Queue
    val written = actions.run(ordering, admission) { write(attempt) }
    // A rejected handle is not the runner's, so it has no command to settle
    val refused = (written.state.value as? OperationState.Failed)?.cause
    if (rejection != null && (refused as? CommandRejectedException)?.key == runnerKey) {
      attempt.rejected(rejection)
      val stored = Operation.of(attempt.stored.asStateFlow())
      return RowOperation(id, attempt.state.asStateFlow(), stored)
    }
    // A write that ends without reporting a row stored nothing, whether it failed or was cancelled
    // before the insert. The state is terminal by the time the command settles.
    written.invokeOnSettled {
      if (attempt.stored.value != OperationState.Succeeded) {
        attempt.stored.update { it.settledOr(written.state.value) }
      }
    }
    val state =
      latched(attempt.state, id) {
        val done = written.await()
        if (attempt.stored.value == OperationState.Succeeded) {
          stateOf(id, readRow(id))
        } else {
          done
        }
      }
    return RowOperation(id, state, Operation.of(attempt.stored.asStateFlow()))
  }

  /** Where a write reports its row, so the handle follows that row's current attempt. */
  inner class Attempt(val id: EntryId, val state: MutableStateFlow<OperationState>) {
    // Whether the row is in the store, for the handle's stored milestone. It succeeds once the
    // write reports the row, and otherwise ends as the write did.
    val stored = MutableStateFlow<OperationState>(OperationState.Queued)

    /** Follows row [id] before anything can settle the attempt, then records it. */
    fun started() {
      follow(id, state)
      stored.value = OperationState.Succeeded
    }

    /**
     * Fails the handle and [stored] with [cause] for a call that stored nothing. Both are terminal,
     * so nothing that settles the write later changes them.
     */
    fun rejected(cause: CommandRejectedException) {
      val failed = OperationState.Failed(cause)
      stored.value = failed
      state.value = failed
    }
  }

  /** A handle over a row's current attempt, with [stored] over the write that put the row in. */
  private class RowOperation(
    override val id: EntryId,
    override val state: StateFlow<OperationState>,
    override val stored: Operation,
  ) : OutboxOperation

  /**
   * [state], after one read of its row by [firstRead] in the outbox's scope. A read that finds the
   * row settled settles the handle. A read that throws is reported and tried again after a pause,
   * until it works or the handle has settled another way. If the scope stops first, the handle
   * settles Cancelled.
   */
  private fun latched(
    state: MutableStateFlow<OperationState>,
    id: EntryId,
    firstRead: suspend () -> OperationState,
  ): StateFlow<OperationState> {
    val reader = scope.launch {
      var pause = STORE_RETRY_FIRST
      var read: OperationState
      while (true) {
        val result = runCatchingCancellable { firstRead() }
        read = result.getOrNull() ?: OperationState.Queued
        val failure = result.exceptionOrNull() ?: break
        onFailure(failure)
        if (state.value is OperationState.Terminal) {
          break
        }
        delay(pause)
        pause = nextStoreRetry(pause)
      }
      // The drain may have moved the handle on already, and a stale read must not move it back
      state.update { current ->
        when {
          current is OperationState.Terminal -> current
          read is OperationState.Terminal || current == OperationState.Queued -> read
          else -> current
        }
      }
      if (state.value is OperationState.Terminal) {
        backlog.ended(id)
        unfollow(id, state)
      }
    }
    // Also runs when the scope had already stopped, so the reader never started
    reader.invokeOnCompletion { cause ->
      if (cause != null) {
        state.update { it.settledOr(OperationState.Cancelled) }
        unfollow(id, state)
      }
    }
    return state.asStateFlow()
  }

  /**
   * Rechecks the followed rows that [OutboxStore.changes] names. Each subscription starts with
   * [OutboxChange.Unknown], which rechecks every followed row, so a change made while the store was
   * not watched still reaches its handles. A store that fails to report its changes is reported and
   * watched again after a pause.
   */
  suspend fun watchChanges() {
    var pause = STORE_RETRY_FIRST
    while (true) {
      runCatchingCancellable {
          store.changes().collect { change ->
            pause = STORE_RETRY_FIRST
            val followed = follows.load().byRow
            when (change) {
              OutboxChange.Unknown -> followed.keys.forEach(::recheck)
              is OutboxChange.Rows ->
                for (id in change.ids) {
                  if (id in followed) {
                    recheck(id)
                  }
                }
            }
          }
        }
        .onFailure(onFailure)
      delay(pause)
      pause = nextStoreRetry(pause)
    }
  }

  /**
   * Reads row [id] again and settles its handles if something else settled or removed the row, like
   * a discard by an optimistic store's clear or a logout's clearAll. It only settles handles, and
   * leaves a row that has not settled to the drain. One recheck of a row runs at a time, and a
   * request that comes meanwhile runs once more after it, so a burst of changes to one row costs at
   * most two reads.
   */
  private fun recheck(id: EntryId) {
    val before = checking.fetchAndUpdate { it.putting(id, it.containsKey(id)) }
    if (before.containsKey(id)) {
      return
    }
    scope.launch {
      do {
        recheckOnce(id)
        val again = checking.fetchAndUpdate { current ->
          if (current[id] == true) {
            current.putting(id, false)
          } else {
            current.removing(id)
          }
        }
      } while (again[id] == true)
    }
  }

  /**
   * The read runs off the row's key, so a slow read never holds up the drain. A row read as settled
   * or gone is read again on its key and settled there, so a [retry] never lands between that read
   * and the settle, and a handle of the retry's new attempt never hears of an older change.
   *
   * A read that throws settles nothing. It is reported, and the row is rechecked after a pause, so
   * its handles settle once reads work even when no other write comes.
   */
  private suspend fun recheckOnce(id: EntryId) {
    if (id !in follows.load().byRow) {
      // No handle waits for the row any more, so its pause goes too
      recheckedAll(id)
      return
    }
    val state = readState(id)
    if (state == null) {
      recheckLater(id)
      return
    }
    // The drain shows a row's progress itself, and its claim is not on the row's key, so a read
    // off the drain's order could show a state the drain already moved past
    if (state !is OperationState.Terminal) {
      recheckedAll(id)
      return
    }
    val settled =
      onRow(id) {
        when (val again = readState(id)) {
          null -> false
          is OperationState.Terminal -> {
            settleFollowers(id, again)
            true
          }
          else -> true
        }
      }
    if (settled) {
      recheckedAll(id)
    } else {
      recheckLater(id)
    }
  }

  /** Schedules one more recheck of row [id] after a pause, unless one is already due. */
  private fun recheckLater(id: EntryId) {
    val before = rechecks.fetchAndUpdate { current ->
      val last = current[id]
      if (last?.due == true) {
        current
      } else {
        val pause = nextStoreRetry(last?.pause)
        current.putting(id, Recheck(pause, due = true))
      }
    }
    if (before[id]?.due == true) {
      return
    }
    val pause = rechecks.load()[id]?.pause ?: STORE_RETRY_FIRST
    scope.launch {
      delay(pause)
      rechecks.update { current ->
        current[id]?.let { current.putting(id, Recheck(it.pause, due = false)) } ?: current
      }
      recheck(id)
    }
  }

  /** Clears row [id]'s pause after a recheck that read the row, unless a recheck is due. */
  private fun recheckedAll(id: EntryId) {
    rechecks.update { current ->
      if (current[id]?.due == false) {
        current.removing(id)
      } else {
        current
      }
    }
  }

  /**
   * Row [id], read once for a handle. At most [MAX_ROW_READS] such reads run at once, so many
   * handles made together, like for a burst of enqueues on many keys, never hold as many store
   * subscriptions.
   */
  private suspend fun readRow(id: EntryId): OutboxEntry<E>? = rowReads.withPermit {
    store.entry(id).first()
  }

  /** Row [id] as a handle's state, or null after reporting a read that threw. */
  private suspend fun readState(id: EntryId): OperationState? = runCatchingCancellable {
    stateOf(id, readRow(id))
  }
    .getOrElse {
      onFailure(it)
      null
    }

  /**
   * [row], row [id] as read, as a handle's state. A Failed row that [failedRows] remembers gives
   * the outcome with the exception send threw. Otherwise only the stored text is known.
   */
  private fun stateOf(id: EntryId, row: OutboxEntry<E>?): OperationState {
    val status = row?.status
    if (status is OutboxStatus.Failed) {
      // The stored text matches only while the row still holds this failure
      failedRows
        .load()[id]
        ?.takeIf { it.status == status }
        ?.let {
          return it.outcome
        }
    }
    return row.toOperationState()
  }

  /** Remembers [failed] for row [id], dropping the oldest beyond the limit. */
  fun remember(id: EntryId, status: OutboxStatus.Failed, outcome: OperationState.Failed) {
    val failed = FailedRow(status, outcome)
    failedRows.update { current ->
      var next = current.removing(id).putting(id, failed)
      while (next.size > MAX_REMEMBERED_FAILURES) {
        next = next.removing(next.keys.first())
      }
      next
    }
  }

  /** Forgets row [id]'s outcome, once the row has moved on from it. */
  fun forget(id: EntryId) {
    failedRows.update { it.removing(id) }
  }

  /** How many rows handles follow. For tests, which cannot see a leak otherwise. */
  internal val rowsFollowed: Int
    get() = follows.load().byRow.size

  /** Follows row [id] with [state]. After the scope stopped, [state] settles Cancelled at once. */
  private fun follow(id: EntryId, state: MutableStateFlow<OperationState>) {
    follows.update { it.following(id, state) }
    if (stopped.load()) {
      state.update { it.settledOr(OperationState.Cancelled) }
      unfollow(id, state)
    }
  }

  private fun unfollow(id: EntryId, state: MutableStateFlow<OperationState>) {
    follows.update { it.unfollowing(id, state) }
  }

  /** Shows [state], which is not terminal, on every handle following row [id]. */
  fun showFollowers(id: EntryId, state: OperationState) {
    follows.load().byRow[id]?.forEach { follower ->
      follower.update { it.settledOr(state) }
    }
  }

  /**
   * Settles every handle following row [id]'s current attempt with its [outcome], and forgets them,
   * so a later attempt's handles start fresh.
   */
  fun settleFollowers(id: EntryId, outcome: OperationState) {
    backlog.ended(id)
    val settled = follows.fetchAndUpdate { it.forgetting(id) }.byRow[id] ?: return
    settled.forEach { state -> state.update { it.settledOr(outcome) } }
  }

  /**
   * Settles every handle Cancelled once the scope stops, and stops hearing of rows the store cannot
   * decode. The rows stay for the next owner, which hears of the rows the store meets after this.
   */
  fun stop() {
    stopped.store(true)
    val all = follows.exchange(Follows())
    for (followers in all.byRow.values) {
      followers.forEach { state -> state.update { it.settledOr(OperationState.Cancelled) } }
    }
  }

  /** A stored reject key as the runner's reject key, so only the runner's rejection carries it. */
  private data class RejectKey(val key: String)

  /** A row's Failed [status] as written, and the outcome with the exception send threw. */
  private class FailedRow(val status: OutboxStatus.Failed, val outcome: OperationState.Failed)

  /** A row's recheck pause, and whether a recheck after it is scheduled. */
  private class Recheck(val pause: Duration, val due: Boolean)

  /** Every handle that follows a row's current attempt, by row. */
  private class Follows(
    val byRow: PersistentMap<EntryId, PersistentSet<MutableStateFlow<OperationState>>> =
      persistentHashMapOf()
  ) {
    fun following(id: EntryId, state: MutableStateFlow<OperationState>): Follows =
      Follows(byRow.putting(id, (byRow[id] ?: persistentHashSetOf()).adding(state)))

    fun unfollowing(id: EntryId, state: MutableStateFlow<OperationState>): Follows {
      val rest = byRow[id]?.removing(state) ?: return this
      return if (rest.isEmpty()) {
        forgetting(id)
      } else {
        Follows(byRow.putting(id, rest))
      }
    }

    fun forgetting(id: EntryId): Follows = Follows(byRow.removing(id))
  }
}

// The most row reads for handles that run at once
private const val MAX_ROW_READS = 4

// The most failures for good an outbox remembers with the exception send threw
private const val MAX_REMEMBERED_FAILURES = 64

/** This state if it is terminal, else [next]. A settled handle never changes again. */
private fun OperationState.settledOr(next: OperationState): OperationState =
  if (this is OperationState.Terminal) {
    this
  } else {
    next
  }

private fun OutboxEntry<*>?.toOperationState(): OperationState =
  when (val status = this?.status) {
    OutboxStatus.Queued -> OperationState.Queued
    OutboxStatus.Sending -> OperationState.Running
    OutboxStatus.Sent -> OperationState.Succeeded
    is OutboxStatus.Failed -> OperationState.Failed(PermanentFailure(status.cause))
    // Discarded, or pruned before this view saw it
    OutboxStatus.Discarded,
    null -> OperationState.Cancelled
  }
