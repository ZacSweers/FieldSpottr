// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.impl

import dev.zacsweers.fieldspottr.data.core.ActionListener
import dev.zacsweers.fieldspottr.data.core.ActionRunner
import dev.zacsweers.fieldspottr.data.core.Admission
import dev.zacsweers.fieldspottr.data.core.CancellableOperation
import dev.zacsweers.fieldspottr.data.core.CommandRejectedException
import dev.zacsweers.fieldspottr.data.core.DelicateDataLayerApi
import dev.zacsweers.fieldspottr.data.core.NonJoiningAdmission
import dev.zacsweers.fieldspottr.data.core.OnPrevious
import dev.zacsweers.fieldspottr.data.core.Operation
import dev.zacsweers.fieldspottr.data.core.OperationState
import dev.zacsweers.fieldspottr.data.core.Ordering
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.update
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.collections.immutable.persistentHashMapOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * [ActionRunner] over a map from each key to its newest entry that holds the key. Each entry links
 * to the one ahead of it, so a new command finds its turn by walking back along its key. A key
 * stays in the map until every command on it gave up its key. A command gives it up when it
 * settles, or earlier when it was built to, as [Entry.released] describes.
 *
 * The same map holds each reject key with the command that was accepted under it, until that
 * command settles. So one compare-and-set joins, rejects or links a new command, and a rejection
 * reads one map entry however many commands wait.
 */
@OptIn(ExperimentalAtomicApi::class, DelicateDataLayerApi::class)
internal class RealActionRunner(
  private val scope: CoroutineScope,
  /** Hears each command's queue, start and end, or null for a runner with no listener. */
  private val events: Events<ActionListener>? = null,
  /**
   * The query group whose writes or whose query's commands this runner runs, or null. No command of
   * a group may wait for another command of the same group, as [requireNotWaitingOnItself]
   * describes.
   */
  val group: RealQueryGroup? = null,
  /** Hears each failed command, except one that named an [Entry.failureHandler] of its own. */
  private val onFailure: (Throwable) -> Unit,
) : ActionRunner {
  // Each ordering key's newest entry that holds the key, and each reject key's accepted command.
  // Updated by compare-and-set only. Nothing observes it, so it needs no StateFlow.
  private val slots = AtomicReference(persistentHashMapOf<Slot, Entry>())

  /**
   * How many ordering keys and reject keys still hold a command. For tests, which can't see the map
   * any other way.
   */
  internal val keysHeld: Int
    get() = slots.load().size

  /**
   * Whether no command holds [ordering]'s key. A key leaves the map only once every command on it
   * gave up its key, so a true answer means every command submitted on it before this call has
   * finished or gave up its key. [Ordering.Concurrent] has no key and is always idle.
   */
  internal fun isIdle(ordering: Ordering): Boolean {
    val key = ordering.chainKey ?: return true
    return slots.load()[key] == null
  }

  /**
   * Completes once every command submitted on [ordering]'s key before this call gave up its key, or
   * null when none is left. It's [Entry.released] of the key's newest command, which gives up its
   * key last. Only a command cancelled while queued gives it up before the ones ahead of it, and a
   * query group's writes, the one use, have no handle that can cancel them.
   */
  internal fun submitted(ordering: Ordering): Job? =
    ordering.chainKey?.let { slots.load()[it]?.released }

  /**
   * A command tagged with its join key, which joins the newest command on its key when that one
   * carries an equal tag. A command without a join key has no tag, so nothing joins it, and that
   * includes every command from [runCancellable].
   */
  override fun run(ordering: Ordering, admission: Admission, block: suspend () -> Unit): Operation =
    run(ordering, admission, releasable = false, block)

  /**
   * [run] for a command that may give up its key before it ends when [releasable], as
   * [Entry.released] describes.
   */
  internal fun run(
    ordering: Ordering,
    admission: Admission,
    releasable: Boolean,
    block: suspend () -> Unit,
  ): Operation {
    val joinKey = (admission as? Admission.Join)?.key
    val rejectKey = (admission as? Admission.Reject)?.key
    // A later call must not share a command that has done the work its key orders
    require(joinKey == null || !releasable) { "A command that gives up its key joins nothing" }
    require(joinKey == null || ordering.chainKey != null) {
      "A join key needs an ordering with a key, and Ordering.Concurrent has none"
    }
    val joins: (Entry) -> Boolean =
      if (joinKey == null) {
        { false }
      } else {
        { it.tag == joinKey }
      }
    val entry =
      submit(
        ordering,
        joinKey,
        joins,
        passes = { false },
        cancelsPast = { true },
        cancellable = false,
        rejectKey,
        releasable,
        block,
      )
    // A settled plain handle, so no cast on it reaches a cancel
    return entry?.handle ?: Operation.failed(CommandRejectedException(checkNotNull(rejectKey)))
  }

  // A new command that joins nothing, so its entry is always the cancellable one built here
  override fun runCancellable(
    ordering: Ordering,
    admission: NonJoiningAdmission,
    block: suspend () -> Unit,
  ): CancellableOperation {
    val rejectKey = (admission as? Admission.Reject)?.key
    val entry =
      submit(
        ordering,
        tag = null,
        joins = { false },
        passes = { false },
        cancelsPast = { true },
        cancellable = true,
        rejectKey,
        releasable = false,
        block,
      ) ?: return RejectedOperation(checkNotNull(rejectKey))
    return checkNotNull(entry.cancellableHandle) {
      "A new command's entry has no cancellable handle"
    }
  }

  /**
   * Returns the handle of an unsettled command on [ordering]'s key that [joins] accepts, walking
   * back from the newest over the ones [passes] accepts. Otherwise runs [block] as a new command
   * tagged [tag]. One compare-and-set on the key's newest command decides, so a later command, like
   * a query's invalidation, lines up behind every handle returned before it. The handle can't
   * cancel the command, so a handle that other callers may join, like a query's fetch, is safe to
   * share.
   *
   * A new [OnPrevious.Cancel] command walks past only the commands of other modes that [passes]
   * accepts when it looks for the ones it replaces or cancels. So it never cancels the work that a
   * queued command it can't pass waits for, like the fetch whose value a queued save reads.
   */
  internal fun runOrJoin(
    ordering: Ordering,
    tag: Any?,
    joins: (Entry) -> Boolean,
    passes: (Entry) -> Boolean = { false },
    block: suspend () -> Unit,
  ): Operation {
    val entry =
      submit(
        ordering,
        tag,
        joins,
        passes,
        cancelsPast = passes,
        cancellable = false,
        rejectKey = null,
        releasable = false,
        block,
      )
    return checkNotNull(entry) { "A command without a reject key was rejected" }.handle
  }

  /**
   * The entry [runOrJoin] describes: the command it joined, or a new one it started. Only a new
   * entry built with [cancellable] true has a [Entry.cancellableHandle]. A new entry replaces or
   * cancels what's ahead of it as [claimPredecessors] describes, past the commands of other modes
   * that [cancelsPast] accepts.
   *
   * Returns null when [rejectKey] rejects the call: a command accepted under an equal key hasn't
   * settled. This tries the join first, since a joined call adds no command. One compare-and-set
   * takes the reject key and links the entry, so of two calls with one reject key at most one is
   * accepted, and a rejected call never changes the map.
   */
  private fun submit(
    ordering: Ordering,
    tag: Any?,
    joins: (Entry) -> Boolean,
    passes: (Entry) -> Boolean,
    cancelsPast: (Entry) -> Boolean,
    cancellable: Boolean,
    rejectKey: Any?,
    releasable: Boolean,
    block: suspend () -> Unit,
  ): Entry? {
    val key = ordering.chainKey
    val reject = rejectKey?.let(::RejectSlot)
    var entry: Entry? = null
    // Serial is a key of its own. Concurrent has none, so it takes this path only for a reject key.
    while (key != null || reject != null) {
      val current = slots.load()
      val tail = key?.let { current[it] }
      val joined = tail?.let { joinable(it, joins, passes) }
      if (joined != null) {
        // Never started, so dropping it runs nothing
        entry?.job?.cancel()
        return joined
      }
      // A holder whose handle settled may not have left the map yet, and its key is free already.
      // So a caller that awaits the handle and submits again is never rejected by the command it
      // just waited for.
      val holder = reject?.let { current[it] }
      if (holder != null && holder.state.value !is OperationState.Terminal) {
        entry?.job?.cancel()
        return null
      }
      val next =
        entry ?: newEntry(ordering, tag, cancellable, releasable, block).also { entry = it }
      // Written before the entry is published, so a newer command that finds it can walk past it
      next.predecessor = tail
      var updated = current
      if (key != null) {
        updated = updated.putting(key, next)
      }
      if (reject != null) {
        updated = updated.putting(reject, next)
      }
      if (slots.compareAndSet(current, updated)) {
        break
      }
    }
    val started = entry ?: newEntry(ordering, tag, cancellable, releasable, block)
    if (events != null) {
      val handle = started.handle
      events { commandQueued(handle) }
      // Registered after the queue report, so the end comes after it even for a command that
      // another thread already replaced. An entry dropped above reports nothing.
      started.settled.invokeOnCompletion {
        val state = started.state.value as OperationState.Terminal
        events { commandEnd(handle, state) }
      }
    }
    startLinked(started, key, reject, cancelsPast)
    return started
  }

  /** The command [joins] accepts, looking back from [newest] over the ones [passes] accepts. */
  private fun joinable(
    newest: Entry,
    joins: (Entry) -> Boolean,
    passes: (Entry) -> Boolean,
  ): Entry? {
    var cursor: Entry? = newest
    while (cursor != null && cursor.isJoinable) {
      if (joins(cursor)) {
        return cursor
      }
      if (!passes(cursor)) {
        return null
      }
      cursor = cursor.predecessor
    }
    return null
  }

  /**
   * Starts [entry] once it's linked on [key] and holds [reject], or at once when it has neither.
   */
  private fun startLinked(
    entry: Entry,
    key: ChainKey?,
    reject: RejectSlot?,
    cancelsPast: (Entry) -> Boolean,
  ) {
    // Registered once linked, so it also runs for a job that ended before then, like one whose
    // scope was already cancelled
    if (key != null) {
      entry.released.invokeOnCompletion { releaseTail(key) }
    }
    if (reject != null) {
      entry.settled.invokeOnCompletion { releaseRejectKey(reject, entry) }
    }
    claimPredecessors(entry, cancelsPast)
    entry.job?.start()
  }

  /**
   * Frees [reject] once [holder] has settled, unless a newer command took the key in the meantime,
   * which a call may do as soon as the holder's handle has settled.
   */
  private fun releaseRejectKey(reject: RejectSlot, holder: Entry) {
    slots.update { current ->
      if (current[reject] === holder) {
        current.removing(reject)
      } else {
        current
      }
    }
  }

  /**
   * Runs each time a command on [key] gives up its key. While the key's newest entry has given it
   * up, this replaces it with the nearest entry behind it that hasn't, or removes the key when no
   * such entry is left. A newest command can give it up first when it's cancelled while queued. The
   * key then stays held while an older command still runs, and the next command waits for it.
   *
   * Any command that gives up the key may do this work for it, so the result doesn't depend on the
   * order the handlers run in.
   *
   * An entry chosen here may give up the key before the compare-and-set lands, and its own call
   * then ran too early to see it as the newest. So the loop reads the key again after each write,
   * and ends only on a newest entry that holds the key or no entry. No entry that gave up the key
   * then stays reachable from [slots] as a key's newest.
   */
  private fun releaseTail(key: ChainKey) {
    while (true) {
      val current = slots.load()
      val tail = current[key]
      if (tail == null || !tail.released.isCompleted) {
        return
      }
      val next = nearestHolder(tail)
      val updated =
        if (next == null) {
          current.removing(key)
        } else {
          current.putting(key, next)
        }
      // A removed key has no entry left to check. In every other case the loop reads the key
      // again. After a lost race it sees the newer state. After a write it checks whether the
      // entry it chose gave up the key in the meantime.
      if (slots.compareAndSet(current, updated) && next == null) {
        return
      }
    }
  }

  /**
   * The nearest entry behind [newest] that hasn't given up its key, or null when every entry ahead
   * of it has. An entry that settled without starting keeps its link, so the walk passes it. An
   * entry that started cleared its link. It only started once everything ahead of it gave up the
   * key, so the walk may end there.
   */
  private fun nearestHolder(newest: Entry): Entry? {
    var cursor = newest.predecessor
    while (cursor != null && cursor.released.isCompleted) {
      cursor = cursor.predecessor
    }
    return cursor
  }

  /** An entry whose job waits to be started, so nothing runs until it's linked on its key. */
  private fun newEntry(
    ordering: Ordering,
    tag: Any?,
    cancellable: Boolean,
    releasable: Boolean,
    block: suspend () -> Unit,
  ): Entry {
    val entry = Entry(ordering.mode, tag, this, ordering.chainKey, cancellable, releasable)
    val job =
      scope.launch(Holding(entry), CoroutineStart.LAZY) {
        waitForTurn(entry)
        ensureOwnerActive(scope)
        // Superseded while waiting
        if (!entry.claim.compareAndSet(Claim.Undecided, Claim.Started)) {
          entry.state.value = OperationState.Cancelled
          return@launch
        }
        // A started entry is a boundary, so drop the history
        entry.predecessor = null
        entry.state.value = OperationState.Running
        events?.invoke { commandStart(entry.handle) }
        try {
          val finished = runScoped(block)
          // Cancelled while it ran: settles Cancelled even when the block returned normally
          ensureActive()
          entry.state.value =
            if (finished) {
              OperationState.Succeeded
            } else {
              OperationState.Cancelled
            }
        } catch (t: Throwable) {
          // Our own cancellation rethrows here
          ensureActive()
          entry.state.value = OperationState.Failed(t)
          val handler = entry.failureHandler ?: onFailure
          handler(t)
        }
      }
    entry.job = job
    // Covers every path that skips the body
    job.invokeOnCompletion { cause ->
      entry.state.update { current ->
        when {
          current is OperationState.Terminal -> current
          cause == null -> OperationState.Succeeded
          cause is CancellationException -> OperationState.Cancelled
          else -> OperationState.Failed(cause)
        }
      }
      // A caller may keep the handle for a long time. The job references the block and everything
      // it captured, and the key can be just as large, so both are cleared here. Only
      // requireNotWaitingOnItself reads the key, and await() skips that check once settled.
      entry.job = null
      entry.chainKey = null
      // Runs the callbacks waiting on the settlement first, like the reject key cleanup and, for a
      // command that holds its key until it settles, the key cleanup. A command that could give its
      // key up and didn't, like a save that failed, gives it up after them. So the next command on
      // the key starts after those callbacks ran, as it does behind any other command.
      entry.settled.complete()
      entry.released.complete()
      entry.detachHandle()
    }
    return entry
  }

  /**
   * Replaces what [entry] replaces as soon as it joins its key, so a queued block it replaces never
   * starts, even one dispatched before it. Every entry links to the one ahead before it's
   * published, so this walk reaches each one it replaces before the newer command's submit returns.
   * A Cancel command walks past the queued commands of other modes that [cancelsPast] accepts, and
   * stops at the first one it doesn't.
   */
  private fun claimPredecessors(entry: Entry, cancelsPast: (Entry) -> Boolean) {
    val mode = entry.mode
    if (mode == OnPrevious.Wait || entry.claim.load() != Claim.Undecided) {
      return
    }
    var cursor = entry.predecessor
    while (cursor != null) {
      val target = cursor
      // Before the claim and the cancel, so a handle that follows its replacement knows it when
      // its command settles cancelled
      if (mode == OnPrevious.Cancel && target.mode == OnPrevious.Cancel) {
        target.replaceWith(entry.handle)
      }
      val claim = target.claim.load()
      when {
        claim == Claim.Superseded -> Unit
        // Cancel walks past other modes that cancelsPast accepts. A run of Supersedes ends at the
        // first one.
        target.mode != mode && claim == Claim.Undecided ->
          if (mode == OnPrevious.Supersede || !cancelsPast(target)) {
            return
          }
        claim == Claim.Undecided && target.claim.compareAndSet(Claim.Undecided, Claim.Superseded) ->
          target.job?.cancel()
        // Started, perhaps just now: the boundary. Cancel stops a running one of its mode.
        else -> {
          if (mode == OnPrevious.Cancel && target.mode == OnPrevious.Cancel) {
            target.job?.cancel()
          }
          return
        }
      }
      cursor = target.predecessor
    }
  }

  /**
   * Waits for each entry ahead of [entry], newest first, until one that started has given up its
   * key. That entry only started once everything ahead of it gave up the key. [claimPredecessors]
   * already replaced or cancelled what this command replaces, so this walk only waits. A Cancel
   * command thus still waits for the commands of other modes ahead of it, and for a cancelled one
   * to finish its cleanup.
   *
   * An entry that settles without starting never runs, so nothing needs it but its link to the
   * entries ahead of it. Once one settles, this command's own link moves past it. So while this
   * command waits for a long one, no settled entry stays reachable through it or through this
   * coroutine, however many commands were replaced or cancelled meanwhile. The link stops at the
   * entry this command waits for, which is still due to run or still running.
   */
  private suspend fun waitForTurn(entry: Entry) {
    var cursor = entry.predecessor
    while (cursor != null) {
      // Returns at once for a replaced or cancelled entry, since its block never starts
      cursor.released.join()
      if (cursor.claim.load() == Claim.Started) {
        return
      }
      cursor = cursor.predecessor
      entry.predecessor = cursor
    }
  }
}

/**
 * Runs [block] in a scope of its own, so coroutines it starts finish before the command settles,
 * and one that fails fails the command instead of the runner's scope. Returns false when the block
 * cancelled that scope itself, which settles the command Cancelled without a report. A cancellation
 * from something the block called, like a timeout, is a failure like any other.
 *
 * When the block throws, this rethrows the same instance, since `coroutineScope` would rethrow a
 * copy when stack trace recovery is on. It first cancels the block's children and waits for them. A
 * child whose cleanup throws something else adds it as suppressed, so the block's exception is the
 * one reported.
 */
internal suspend fun runScoped(block: suspend () -> Unit): Boolean {
  var thrown: Throwable? = null
  try {
    coroutineScope {
      try {
        block()
      } catch (t: Throwable) {
        // A child that failed, or the block itself, cancelled this scope. coroutineScope then
        // throws the child's failure, or a cancellation.
        ensureActive()
        thrown = t
        // As coroutineScope does when its block throws. It waits for them below.
        coroutineContext.cancelChildren()
      }
    }
  } catch (t: Throwable) {
    // The command's own cancellation, which its caller settles
    currentCoroutineContext().ensureActive()
    val failure = thrown
    when {
      failure != null -> {
        if (t !== failure && t !is CancellationException) {
          failure.addSuppressed(t)
        }
        throw failure
      }
      t is CancellationException -> return false
      // A child that failed
      else -> throw t
    }
  }
  thrown?.let { throw it }
  return true
}

/**
 * One submitted command: its job, its handle state, its claim and its link to the entry ahead. It
 * keeps its runner and [tag], and its key until it settles, so a wait on its handle can be checked
 * and a later request can tell whether to join it. A query's tag says what kind of request the
 * command is, and a command from [ActionRunner.run] carries its join key.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class Entry(
  val mode: OnPrevious,
  val tag: Any?,
  val runner: RealActionRunner,
  chainKey: ChainKey?,
  cancellable: Boolean = false,
  releasable: Boolean = false,
) {
  // Cleared once the job completes
  @Volatile var chainKey: ChainKey? = chainKey
  // Set before the entry is linked. Cleared once the job completes.
  @Volatile var job: Job? = null
  // Observed. The handle is a view over it.
  val state = MutableStateFlow<OperationState>(OperationState.Queued)
  // Completes after job does, cancelled or not, so waiting on it outlives the job reference
  val settled = Job()
  // Completes once the command no longer holds its key, which the commands behind it on the key
  // wait for. It's [settled] itself, except for a command built to give its key up before it ends,
  // like a save with a follow-up, which completes it then.
  //
  // That command's handle, reject key and listener events still end when it settles. If it ends
  // while it still holds the key, like a save that failed, this completes right after [settled].
  val released =
    if (releasable) {
      Job()
    } else {
      settled
    }
  // Hears this command's failure in place of the runner's handler. Only the command's own work sets
  // it, right before it throws the failure that the handler is for. It belongs to this command
  // alone, so a command cancelled before it reports leaves nothing behind for the next one.
  @Volatile var failureHandler: ((Throwable) -> Unit)? = null
  // One CAS decides. Nothing observes it.
  val claim = AtomicReference(Claim.Undecided)
  // Written before the entry is published on its key. Moved past entries ahead that settled
  // without starting while this one waits, and cleared on start. An entry that settles without
  // starting keeps it, so walks from newer entries still reach the ones ahead of it.
  @Volatile var predecessor: Entry? = null
  private val runnerHandle =
    when {
      cancellable -> CancellableRunnerOperation(this)
      tag is FollowsReplacement -> FollowingRunnerOperation(this)
      else -> RunnerOperation(this)
    }

  val handle: Operation
    get() = runnerHandle

  /** The handle as a [CancellableOperation], or null for an entry built without one. */
  val cancellableHandle: CancellableOperation?
    get() = runnerHandle as? CancellableRunnerOperation

  /**
   * Cancels this command for [CancellableOperation.cancel]. It claims a queued command as
   * superseded, so its block never starts even when its turn comes at the same moment, and the
   * commands behind it walk past it as they do past any superseded one.
   *
   * For a running command, it cancels the job, so the command settles once its block has unwound. A
   * settled command has no job left, so nothing happens.
   */
  fun cancel() {
    if (claim.compareAndSet(Claim.Undecided, Claim.Superseded)) {
      job?.cancel()
      return
    }
    if (claim.load() == Claim.Started) {
      job?.cancel()
    }
  }

  /**
   * Gives a handle that follows its replacement the handle of the command that replaces or cancels
   * this one. A settled command keeps its outcome.
   */
  fun replaceWith(replacement: Operation) {
    if (runnerHandle is FollowingRunnerOperation && state.value !is OperationState.Terminal) {
      runnerHandle.followed = replacement
    }
  }

  /** Whether a newer command replaced or cancelled this one, for a handle that follows it. */
  val isReplaced: Boolean
    get() = (runnerHandle as? FollowingRunnerOperation)?.followed != null

  /** Whether a request may still share this command's outcome. */
  val isJoinable: Boolean
    get() = claim.load() != Claim.Superseded && state.value !is OperationState.Terminal

  /** Whether the block has started, so it may already have read what it works on. */
  val hasStarted: Boolean
    get() = claim.load() == Claim.Started

  /**
   * Lets go of the handle once the command settled and the callbacks waiting on it ran, so a kept
   * handle keeps only its own result, never the runner or the commands around it.
   */
  fun detachHandle() {
    runnerHandle.entry = null
  }
}

/**
 * A handle from [ActionRunner]. Until its command settles it knows the command, so it can tell when
 * waiting on it from inside another command would never end.
 */
@OptIn(DelicateDataLayerApi::class)
private open class RunnerOperation(entry: Entry) : Operation {
  // The command's own state, which a handle that follows a replacement doesn't show
  protected val own: StateFlow<OperationState> = entry.state.asStateFlow()
  override val state: StateFlow<OperationState>
    get() = own

  // Completes once the command has finished, cancelled or not
  val settled: Job = entry.settled
  // Cleared once the command settles. Until then only requireNotWaitingOnItself reads it.
  @Volatile var entry: Entry? = entry

  override suspend fun await(): OperationState.Terminal {
    // A settled command can no longer be waiting on anything
    (own.value as? OperationState.Terminal)?.let {
      // A cancelled caller never gets the outcome, as Operation.await describes
      currentCoroutineContext().ensureActive()
      return it
    }
    entry?.let { requireNotWaitingOnItself(it) }
    currentCoroutineContext().ensureActive()
    return own.filterIsInstance<OperationState.Terminal>().first()
  }
}

/**
 * Marks the [Entry.tag] of a command whose handle follows the command that replaces or cancels it,
 * like a query's forced fetch. No command from [ActionRunner.run] has it, so those still settle
 * `Cancelled` when replaced.
 */
internal interface FollowsReplacement

/**
 * The handle of a command tagged [FollowsReplacement]. When a newer command replaces or cancels
 * this one, the handle shows that command's state and settles as it does, even when that command
 * settled first. A command that ends cancelled with no replacement settles the handle `Cancelled`.
 */
@OptIn(DelicateDataLayerApi::class)
private class FollowingRunnerOperation(entry: Entry) : RunnerOperation(entry) {
  // The replacement's handle, which [Entry.replaceWith] sets
  @Volatile var followed: Operation? = null

  // Only a cancelled link can be bypassed. Remember the destination so the first handle releases
  // the intermediate handles, even when the caller only collects state.
  private fun advance(link: FollowingRunnerOperation, state: OperationState): Operation? {
    if (state != OperationState.Cancelled) {
      return null
    }
    val next = link.followed ?: return null
    if (link !== this) {
      followed = next
    }
    return next
  }

  // Walks the chain of replaced commands without recursion, so a long chain can't overflow the
  // stack
  private fun currentState(): OperationState {
    var link: Operation = this
    while (link is FollowingRunnerOperation) {
      val state = link.own.value
      link = advance(link, state) ?: return state
    }
    return link.state.value
  }

  override val state: StateFlow<OperationState> =
    DerivedState(
      current = ::currentState,
      changes =
        flow {
          var link: Operation = this@FollowingRunnerOperation
          while (link is FollowingRunnerOperation) {
            val step = link
            emitAll(step.own.takeWhile { advance(step, it) == null })
            link = checkNotNull(step.followed)
          }
          emitAll(link.state)
        },
    )

  // Each link runs its own await, so a wait on a command queued behind the caller fails at once
  private suspend fun awaitOwn() = super.await()

  override suspend fun await(): OperationState.Terminal {
    var link: Operation = this
    while (link is FollowingRunnerOperation) {
      val ended = link.awaitOwn()
      link = advance(link, ended) ?: return ended
    }
    return link.await()
  }
}

/**
 * A handle from [ActionRunner.runCancellable], which can also cancel its command until the command
 * settles. It reads the entry once, so a call that races the settlement finds either the entry or
 * nothing.
 */
@OptIn(DelicateDataLayerApi::class)
private class CancellableRunnerOperation(entry: Entry) :
  RunnerOperation(entry), CancellableOperation {
  override fun cancel() {
    entry?.cancel()
  }
}

/**
 * Marks a coroutine as running [entry]'s command, so a wait on that command's key can be caught.
 */
private class Holding(val entry: Entry) : AbstractCoroutineContextElement(Holding) {
  companion object Key : CoroutineContext.Key<Holding>
}

/**
 * Fails at once when a command waits on its own handle, or on a command that can only run after it
 * on the same key, since such a wait never ends. It also fails when both commands belong to one
 * query group, since a group's work waits for its writes and store calls, which can wait for the
 * caller in turn.
 *
 * A command that gave up its key, like a save in its follow-up, may await both. For such a command
 * this fails only on a later command on the key that gives it up too. A command that holds the key
 * fails when it awaits one that gave it up and hasn't settled.
 *
 * Other waits across keys or runners pass, since only a full wait-for graph could tell which of
 * those never end. [Operation.all] awaits each part in a child coroutine that keeps the caller's
 * [Holding], so each part runs this check too.
 */
@OptIn(ExperimentalAtomicApi::class)
private suspend fun requireNotWaitingOnItself(entry: Entry) {
  val holding = currentCoroutineContext()[Holding]?.entry ?: return
  // Any ordering, Concurrent included
  check(entry !== holding) {
    "A command awaited its own handle, which would never finish. Await it after the command " +
      "returns, or do not await it."
  }
  val sameKey =
    holding.runner === entry.runner && entry.chainKey != null && holding.chainKey == entry.chainKey
  // A command that gave up its key holds nothing that a later command or its group waits for.
  // Only a later command that gives the key up too waits for this one before it goes on.
  if (holding.released.isCompleted) {
    check(!sameKey || entry.released === entry.settled) {
      "A follow-up awaited a later save of its query that has a follow-up, which waits for this " +
        "one. Await it after the follow-up returns, or do not await it."
    }
    return
  }
  val group = holding.runner.group
  check(group == null || group !== entry.runner.group) {
    "Work of a query group awaited other work of the same group, which may wait for it in turn. " +
      "Await it after the work returns, or do not await it."
  }
  val claim = entry.claim.load()
  // While a command holds its key, anything not yet started on that key is queued behind it
  check(!sameKey || claim != Claim.Undecided) {
    "A command awaited a command queued behind it on the same key, which would never finish. " +
      "Await it after the command returns, or do not await it."
  }
  // And the only started command on that key that hasn't settled gave the key up
  check(!sameKey || claim != Claim.Started) {
    "A command awaited a save of its query whose follow-up has not ended, which may wait for " +
      "this command in turn. Await it after the command returns, or do not await it."
  }
}

/**
 * The handle [ActionRunner.runCancellable] returns for a call that its reject key rejected: already
 * failed, with nothing to cancel.
 */
@OptIn(DelicateDataLayerApi::class)
private class RejectedOperation(rejectKey: Any) : CancellableOperation {
  override val state: StateFlow<OperationState> =
    MutableStateFlow(OperationState.Failed(CommandRejectedException(rejectKey))).asStateFlow()

  override fun cancel() {}
}

/** A read-only handle over a state flow. The runner, queries and outboxes build theirs here. */
@OptIn(DelicateDataLayerApi::class)
internal fun Operation.Companion.of(source: StateFlow<OperationState>): Operation =
  object : Operation {
    override val state = source
  }

/**
 * Runs [handler] once this handle's command has finished, even when it was cancelled before it
 * started. [handler] must be quick and must not throw. Only handles from [ActionRunner] know when
 * their command finishes. Any other handle must have settled already, like the failed handle of a
 * rejected call, and then [handler] runs at once.
 */
internal fun Operation.invokeOnSettled(handler: () -> Unit) {
  val settled = (this as? RunnerOperation)?.settled
  if (settled == null) {
    require(state.value is OperationState.Terminal) { "$this does not come from ActionRunner" }
    handler()
    return
  }
  settled.invokeOnCompletion { handler() }
}

/**
 * Whether a newer command replaced or cancelled the command that runs this coroutine, for a command
 * that follows its replacement, like a query's forced fetch.
 */
internal suspend fun currentCommandWasReplaced(): Boolean =
  currentCoroutineContext()[Holding]?.entry?.isReplaced == true

/**
 * Cancels the work that runs this coroutine when [owner] has stopped. An owner that stops cancels
 * its work one after another. On a dispatcher that resumes at once, work that waited for other work
 * of the owner goes on when that work ends, before the owner reaches it. So each such wait calls
 * this before it goes on.
 */
internal suspend fun ensureOwnerActive(owner: CoroutineScope) {
  if (!owner.isActive) {
    currentCoroutineContext().cancel()
  }
  currentCoroutineContext().ensureActive()
}

/** The command that runs this coroutine. */
internal suspend fun currentCommand(): Entry =
  checkNotNull(currentCoroutineContext()[Holding]) { "No command runs this coroutine" }.entry

internal enum class Claim {
  Undecided,
  Started,
  Superseded,
}

/** What the runner's map is keyed by: an ordering key's chain, or a reject key. */
internal sealed interface Slot

/** The chain a command joins. Wrapping keeps [Ordering.Serial] from colliding with a caller key. */
internal sealed interface ChainKey : Slot {
  data object Serial : ChainKey

  data class Keyed(val key: Any) : ChainKey
}

/** A caller's reject key. Wrapping keeps it apart from an ordering key that equals it. */
private data class RejectSlot(val key: Any) : Slot

@OptIn(DelicateDataLayerApi::class)
internal val Ordering.chainKey: ChainKey?
  get() =
    when (this) {
      Ordering.Serial -> ChainKey.Serial
      is Ordering.Keyed -> ChainKey.Keyed(key)
      // No chain, starts at once
      Ordering.Concurrent -> null
    }

internal val Ordering.mode: OnPrevious
  get() =
    if (this is Ordering.Keyed) {
      onPrevious
    } else {
      OnPrevious.Wait
    }
