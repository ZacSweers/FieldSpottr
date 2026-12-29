// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.impl

import dev.zacsweers.fieldspottr.data.core.AfterSaveException
import dev.zacsweers.fieldspottr.data.core.DataQuery
import dev.zacsweers.fieldspottr.data.core.DelicateDataLayerApi
import dev.zacsweers.fieldspottr.data.core.FetchStatus
import dev.zacsweers.fieldspottr.data.core.Fetched
import dev.zacsweers.fieldspottr.data.core.Freshness
import dev.zacsweers.fieldspottr.data.core.NonJoiningAdmission
import dev.zacsweers.fieldspottr.data.core.OnPrevious
import dev.zacsweers.fieldspottr.data.core.Operation
import dev.zacsweers.fieldspottr.data.core.OperationState
import dev.zacsweers.fieldspottr.data.core.Ordering
import dev.zacsweers.fieldspottr.data.core.QueryListener
import dev.zacsweers.fieldspottr.data.core.QueryListener.FetchOutcome
import dev.zacsweers.fieldspottr.data.core.QueryState
import dev.zacsweers.fieldspottr.data.core.QueryStore
import dev.zacsweers.fieldspottr.data.core.RetryPolicy
import dev.zacsweers.fieldspottr.data.core.SaveScope
import dev.zacsweers.fieldspottr.data.core.sameFetched
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.concurrent.atomics.update
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext

/**
 * [DataQuery] over a runner of its own, which orders its checks, fetches and writes on one key. Its
 * watcher runs in [scope] while anyone collects [stateAutoFetch]. [holds] keeps whatever owns this
 * query alive, such as the per-key entry inside a keyed query, for as long as the watcher or a
 * request still needs it.
 */
@OptIn(ExperimentalAtomicApi::class, DelicateDataLayerApi::class)
internal class RealDataQuery<T>(
  private val store: QueryStore<T>,
  private val fetch: suspend () -> T,
  private val freshness: Freshness,
  private val clock: Clock,
  private val scope: CoroutineScope,
  /** Hears each failed fetch. */
  private val onFetchFailure: (Throwable) -> Unit,
  /**
   * Hears every other failure, like an invalidate() whose store throws, a store whose data fails
   * while the watcher collects it, or a [retry] policy that throws.
   */
  private val onFailure: (Throwable) -> Unit,
  /** The network state. A change from offline to online makes a collected query check again. */
  private val online: StateFlow<Boolean> = MutableStateFlow(true),
  /** How long automatic fetches hold off after failures, as [holdOffWindow] describes. */
  private val retry: RetryPolicy,
  /**
   * When automatic fetches may run again after failures, as [DataQuery.stateAutoFetch] describes.
   */
  private val holdOff: FetchHoldOff = FetchHoldOff.inMemory(),
  /**
   * A staleness rule the query's owner adds, like a keyed set's invalidateAll(), which also keeps a
   * stale mark that the store failed to write, as [markStale] describes.
   */
  private val staleMark: StaleMark = StaleMark.inMemory(),
  private val holds: QueryHolds = QueryHolds.None,
  /** Hears this query's commands and fetches, or null for a query with no listener. */
  private val events: Events<QueryListener>?,
  /**
   * Caps the fetches in flight across the queries that share it, or null for no cap. A fetch takes
   * a permit before it records its start ticket and fetch time, so those follow the wait. It frees
   * the permit once, right before its store write, or on any other exit. Saves take none.
   *
   * In a [group], a fetch keeps the permit while a write makes it ask again. A page that waits for
   * this one's data could otherwise take it, and both would wait for good.
   */
  private val permits: Semaphore? = null,
  /**
   * The query group that orders this query's fetches with its writes, or null. In a group, each
   * fetch and save runs through it, and its runner's commands can't await other work of the group.
   */
  private val group: RealQueryGroup? = null,
) : DataQuery<T> {
  private val optimistic = store as? OptimisticView<T>
  private val actions =
    RealActionRunner(scope, events, group, onReleasedFailure = onFailure, onFailure = ::report)
  // Private, so only this query's commands chain on it
  private val key = Any()
  private val ordering = Ordering.Keyed(key)
  // Counts the commands this query submits, so a collector can tell whether one was submitted while
  // it read the store. Only ever compared for equality, so wrapping is harmless.
  private val submissions = AtomicInt(0)
  // Orders invalidation requests, forced requests, takeovers and fetch starts, since clock times
  // can tie. Each takes the next ticket.
  private val tickets = AtomicInt(0)
  // The ticket of the newest invalidate() request. Only moves forward.
  private val lastInvalidation = AtomicInt(0)
  // The start ticket of the newest fetch that wrote. Only moves forward.
  private val lastWrite = AtomicInt(0)
  // The failure of the save whose command is settling, for report(). Only a save on this query's
  // key sets it, and the runner reports before the next command on the key starts.
  @Volatile private var failedSave: Throwable? = null
  // The settlement of the newest save that reached its follow-up. Only a save's command reads and
  // writes it, while it holds this query's key.
  @Volatile private var newestFollowUp: Job? = null
  // The ticket of the newest invalidate() request whose mark ran, skipped, or was tried by a
  // takeover. Only moves forward.
  private val lastMarked = AtomicInt(0)
  private val watching = AtomicReference<Watching?>(null)
  // A rebuilt keyed query still needs to show the failure that prevents an automatic fetch.
  private val progress = MutableStateFlow(QueryProgress<T>(heldFailure()))

  override val stateAutoFetch: Flow<QueryState<T>> = flow {
    // A quiet key at both ends of the initial read can skip the check if the data is fresh.
    val submitted = submissions.load()
    val idle = actions.isIdle(ordering)
    fun start(value: Fetched<T>?): Operation? {
      val quiet = idle && submissions.load() == submitted
      val wasOnline = online.value
      val stale = isStale(value)
      val check =
        if (quiet && !stale) {
          null
        } else {
          autoCheck()
        }
      if (check != null) {
        holds.holdUntilSettled(check)
      }
      startWatching(check, value, wasOnline)
      return if (stale) {
        check
      } else {
        null
      }
    }
    emitAll(observeQuery(progress, ::shownValues, ::start, ::stopWatching))
  }

  override val state: Flow<QueryState<T>> = observeQuery(progress, ::shownValues)

  override val data: Flow<Fetched<T>?> = store.data.distinctUntilChanged(::sameFetched)

  override val dataAutoFetch: Flow<Fetched<T>?> =
    stateAutoFetch.map { it.fetched }.distinctUntilChanged(::sameFetched)

  // A retained status flow only needs the progress, not the query or its fetch callback.
  override val status: StateFlow<FetchStatus> = progress.let { source ->
    DerivedState(current = { source.value.status }, changes = source.map { it.status })
  }

  /**
   * The store's values, each with whether it shows changes the server hasn't confirmed. Only a
   * store that's an [OptimisticView] knows that, and every other store's values are confirmed.
   */
  private fun shownValues(): Flow<ShownValue<T>> =
    optimistic?.shown ?: store.data.map { ShownValue(it, unconfirmed = false) }

  // A new command ends any write in progress. Keep its revision so lagging collectors reread.
  private fun setStatus(next: FetchStatus) {
    progress.update { it.copy(status = next, write = null, snapshot = null) }
  }

  /** The failure that holds off this query's own fetches now as a status, or `Idle`. */
  private fun heldFailure(): FetchStatus =
    holdOff.heldFailure(clock.now(), online.value)?.let { FetchStatus.Failed(it) }
      ?: FetchStatus.Idle

  /**
   * Counts an observer in, and starts the watcher for the first one, whose check is [check], whose
   * first value was [seen], and who saw the network as [wasOnline] before it queued that check.
   */
  private fun startWatching(check: Operation?, seen: Fetched<T>?, wasOnline: Boolean) {
    while (true) {
      val current = watching.load()
      if (current != null) {
        if (watching.compareAndSet(current, Watching(current.observers + 1, current.watcher))) {
          return
        }
        continue
      }
      // The job takes the block itself, which can drop check, as [watch] describes
      val watcher = scope.launch(start = CoroutineStart.LAZY, block = watch(check, seen, wasOnline))
      if (watching.compareAndSet(null, Watching(observers = 1, watcher))) {
        // The watcher takes a hold on the owner, which also covers the requests the watcher makes
        if (holds.tryAcquire()) {
          watcher.invokeOnCompletion { holds.release() }
          watcher.start()
        } else {
          watcher.cancel()
        }
        return
      }
      watcher.cancel()
    }
  }

  /**
   * Counts an observer out, and stops the watcher after the last one. Then it drops the last
   * write's snapshot, which only matters while the query has a watcher.
   */
  private fun stopWatching() {
    while (true) {
      val current = checkNotNull(watching.load())
      val next =
        if (current.observers == 1) {
          null
        } else {
          Watching(current.observers - 1, current.watcher)
        }
      if (!watching.compareAndSet(current, next)) {
        continue
      }
      if (next == null) {
        current.watcher.cancel()
        progress.update {
          if (watching.load() == null && it.snapshot != null) {
            it.copy(snapshot = null)
          } else {
            it
          }
        }
      }
      return
    }
  }

  /**
   * All observers share one watcher. Losing a fetched value queues a check after any pending
   * writes. Invalidation alone keeps the value and waits for the next collector.
   *
   * The first observer may have joined a [check] that read the store before a clear. If the watcher
   * finds the store empty, recheck only if that check succeeded and left it empty. With no initial
   * check, compare the watcher's first value to [seen].
   *
   * When a store's data fails, the watcher reports it to [onFailure] and collects again after a
   * pause that doubles from [STORE_RETRY_FIRST] up to [STORE_RETRY_MAX]. Reset that pause only once
   * collection survives that long. A store that fails after each emission still needs to back off.
   *
   * Pass the block directly to `launch` so it can release [check] and its failure after the first
   * read.
   */
  private fun watch(
    check: Operation?,
    seen: Fetched<T>?,
    wasOnline: Boolean,
  ): suspend CoroutineScope.() -> Unit {
    var firstCheck: Operation? = check
    return watcher@{
      launch { watchNetwork(wasOnline) }
      var previous: Fetched<T>? = seen
      var pause = STORE_RETRY_FIRST
      while (true) {
        val settled = launch {
          delay(pause)
          pause = STORE_RETRY_FIRST
        }
        val collected = runCatchingCancellable {
          store.data.collect { current ->
            val initial = firstCheck
            if (initial != null) {
              firstCheck = null
              val emptyAfterCheck =
                current == null &&
                  initial.await() == OperationState.Succeeded &&
                  store.data.first() == null
              if (emptyAfterCheck) {
                holds.holdUntilSettled(recheck())
              }
            } else if (lostFetch(previous, current)) {
              holds.holdUntilSettled(recheck())
            }
            previous = current
          }
        }
        // Joined, so the pause it may have reset is visible here
        settled.cancelAndJoin()
        // A store's data never completes. One that does has nothing more to show.
        val failure = collected.exceptionOrNull() ?: return@watcher
        firstCheck = null
        onFailure(failure)
        delay(pause)
        pause = nextStoreRetry(pause)
      }
    }
  }

  /**
   * Checks again each time [online] turns from false to true, as [stateAutoFetch] describes.
   *
   * The watcher starts to collect [online] some time after the first observer queued its check, and
   * that check can run and fail offline in between. So the first value counts as a reconnect when
   * it's online and [startedOnline], how that observer saw the network, is false. Changes of
   * [online] that come and go before a collector sees them are lost, as with any state flow.
   */
  private suspend fun watchNetwork(startedOnline: Boolean) {
    var wasOnline = startedOnline
    online.collect { up ->
      if (up && !wasOnline) {
        holds.holdUntilSettled(reconnectCheck())
      }
      wasOnline = up
    }
  }

  /**
   * Whether [current] has lost the fetched data that [previous] showed: it went away, or it dropped
   * to a value that was never fetched, like local changes over a truth that a capped store evicted.
   */
  private fun lostFetch(previous: Fetched<T>?, current: Fetched<T>?): Boolean {
    if (previous == null) {
      return false
    }
    if (current == null) {
      return true
    }
    return current.fetchedAt == null && previous.fetchedAt != null
  }

  override fun requestFetch(force: Boolean): Operation =
    if (force) {
      fetchNow()
    } else {
      fetchIfStale()
    }

  /**
   * Joins a forced fetch that hasn't settled, even behind checks queued after it. Else takes over a
   * started check that hasn't written yet, as [DataQuery] describes. Else fetches now.
   *
   * The search walks past queued invalidations too. A takeover across one marks the stored value
   * before its forced fetch, as [markPassed] describes. That fetch starts after the invalidate()
   * call, so the invalidation then skips its own mark. A forced request never joins a forced
   * request or takeover made before the newest invalidate() call, or a running one that [canShare]
   * rules out.
   *
   * A forced request that joins nothing replaces or cancels an older forced fetch only across the
   * checks and invalidations queued between them. So a fetch that a queued save waits for keeps
   * running, and the save reads its value.
   *
   * It replaces an older one only after a newer invalidate() call or a write of its [group], since
   * it joins any other. The older fetch's handle then follows the new one.
   */
  private fun fetchNow(): Operation {
    submissions.update { it + 1 }
    val forced = ForcedFetch(tickets.incrementAndFetch())
    return actions.runOrJoin(
      Ordering.Keyed(key, OnPrevious.Cancel),
      forced,
      joins = { entry ->
        when (val tag = entry.tag) {
          is ForcedFetch -> tag.requested > lastInvalidation.load() && canShare(entry)
          is Check ->
            entry.hasStarted &&
              tag.joinForced(
                lastInvalidation.load(),
                canShare = { canShare(entry) },
                nextTicket = { tickets.incrementAndFetch() },
              )
          else -> false
        }
      },
      passes = { it.tag is Check || it.tag === Invalidation },
    ) {
      settlingStatus { fetchOnce(forced) }
    }
  }

  /**
   * Whether a request made now may share the outcome of [entry], a [Request], as far as the [group]
   * goes. One that hasn't started yet waits for every write called before now, so it can always be
   * shared. A started one may have asked the server before a write, as [RealQueryGroup.canShare]
   * tells.
   */
  private fun canShare(entry: Entry): Boolean =
    group == null || !entry.hasStarted || group.canShare(entry.tag as Request)

  /**
   * Runs a command's [block] and never leaves [status] on `Fetching`, however it exits, its own
   * cancellation included. Most exits already set `Idle` or `Failed`. This covers the rest, like a
   * takeover that its owner's cancellation reached before the check could set its outcome.
   *
   * No other command on this query's key runs until this one has settled, and the block's child
   * coroutines have finished by the time it returns or throws, so nothing else writes [status]
   * meanwhile.
   */
  private suspend fun settlingStatus(block: suspend () -> Unit) {
    try {
      block()
    } finally {
      if (status.value is FetchStatus.Fetching) {
        setStatus(FetchStatus.Idle)
      }
    }
  }

  /**
   * Joins the newest command on this query's key when it's a forced fetch or a check that
   * [Check.servesRequest], and [canShare] allows it. Else checks the stored time and fetches if
   * stale.
   */
  private fun fetchIfStale(): Operation =
    submitCheck(CheckKind.Requested) {
      (it.tag is ForcedFetch || (it.tag as? Check)?.servesRequest == true) && canShare(it)
    }

  /**
   * A collector's check. Single flight: joins the forced fetch or check that's the newest command
   * on this query's key when [canShare] allows it, else checks the stored time and fetches if stale
   * and not held off.
   */
  private fun autoCheck(): Operation =
    submitCheck(CheckKind.Automatic) { it.tag is Request && canShare(it) }

  /**
   * Runs [mark], which marks the stored value stale, and rethrows what it throws. A mark that
   * throws may not have reached the store, so [staleMark] then reads this query's data as stale
   * until its next fetch or save writes, and a check fetches meanwhile. In a keyed set that record
   * outlives the key's query.
   */
  private inline fun markStale(mark: () -> Unit) {
    try {
      mark()
    } catch (t: Throwable) {
      staleMark.markFailed()
      throw t
    }
  }

  /**
   * Checks the stored time once the work already queued is done. It joins only a check that hasn't
   * started, which reads the store later anyway, and never work that may have read it already.
   */
  private fun recheck(): Operation =
    submitCheck(CheckKind.Automatic) { it.tag is Check && !it.hasStarted }

  /** A check of its own after a reconnect, which never joins one that may skip a failed fetch. */
  private fun reconnectCheck(): Operation = submitCheck(CheckKind.Reconnected) { false }

  /** Submits a check of [kind] on this query's key, or joins the newest command that [joins]. */
  private fun submitCheck(kind: CheckKind, joins: (Entry) -> Boolean): Operation {
    submissions.update { it + 1 }
    val check = Check(kind)
    return actions.runOrJoin(ordering, check, joins = joins) { runCheck(check) }
  }

  /**
   * Records its ticket before it queues the mark, so from that moment a fetch that started earlier
   * writes its value already marked stale, as [fetchOnce] describes. The mark skips when a fetch
   * with a later ticket has written, since marking data newer than the change would only cost
   * another fetch. Either way it then records its ticket in [lastMarked].
   */
  override fun invalidate(): Operation {
    submissions.update { it + 1 }
    val ticket = tickets.incrementAndFetch()
    lastInvalidation.update { maxOf(it, ticket) }
    return actions.runOrJoin(ordering, Invalidation, joins = { false }) {
      // A mark that failed counts as tried, so no later takeover replays it over newer data. The
      // query still reads its data as stale, as markStale describes.
      try {
        if (lastWrite.load() < ticket) {
          markStale { store.invalidate() }
        }
      } finally {
        lastMarked.update { maxOf(it, ticket) }
      }
    }
  }

  /**
   * Counts the save in before its command can start, so collectors show it from the call on.
   * Whichever comes first counts it out: the write record of its answer, in [settleWrite], or its
   * handle settling without an answer, like after a failure, a stop or a rejection.
   */
  override fun save(
    admission: NonJoiningAdmission,
    afterSave: (suspend () -> Unit)?,
    write: suspend SaveScope<T>.() -> T,
  ): Operation {
    submissions.update { it + 1 }
    val counted = AtomicBoolean(true)
    progress.update { it.copy(saves = it.saves + 1) }
    // Taken at the call, so the save waits for the group's writes called before it and no later one
    val earlierWrites = group?.pendingWrites()
    val handle =
      if (afterSave == null) {
        actions.run(ordering, admission) { saveOnce(write, counted, earlierWrites) }
      } else {
        actions.run(ordering, admission, releasable = true) {
          // Waits for the coroutines that the save started, so none of them can fail the save
          // after its follow-up ran
          if (runScoped { saveOnce(write, counted, earlierWrites) }) {
            runAfterSave(afterSave)
          } else {
            // The save cancelled itself, so its command does too
            currentCoroutineContext().cancel()
          }
        }
      }
    handle.invokeOnSettled {
      if (counted.compareAndSet(true, false)) {
        progress.update { it.copy(saves = it.saves - 1) }
      }
    }
    return handle
  }

  /**
   * Runs a fetch or save callback [request] in a scope of its own. That way, when a coroutine it
   * starts fails while the owner still runs, the failure throws here in place of cancelling the
   * command. This rethrows what [request] throws itself as the same instance, which
   * `coroutineScope` could copy. A child whose cleanup throws something else adds it as suppressed,
   * as a command's child does.
   *
   * A [request] that cancels its own scope cancels the command, which settles `Cancelled` without a
   * report, as a command that cancels itself does. A cancellation from something [request] called,
   * like a timeout, is a failure.
   */
  private suspend fun runRequest(request: suspend () -> T): T {
    var thrown: Throwable? = null
    try {
      return coroutineScope {
        try {
          request()
        } catch (t: Throwable) {
          // This scope was cancelled, by a failed child or by the request itself
          ensureActive()
          thrown = t
          throw t
        }
      }
    } catch (t: Throwable) {
      val failure = thrown
      when {
        failure != null -> {
          if (t !== failure && t !is CancellationException) {
            failure.addSuppressed(t)
          }
          throw failure
        }
        t is CancellationException -> {
          currentCoroutineContext().cancel()
          throw t
        }
        // A child that failed
        else -> throw t
      }
    }
  }

  /** The receiver of one save's write. [request] is the scope that the write runs in. */
  private inner class RealSaveScope(private val request: Job) : SaveScope<T> {
    override suspend fun current(): Fetched<T>? {
      val stored = data.first()
      if (stored == null || stored.invalidated) {
        return stored
      }
      val at = stored.fetchedAt
      // An invalidate() call marks the store only once the saves queued before it have finished
      val markWaits = lastInvalidation.load() > maxOf(lastWrite.load(), lastMarked.load())
      val marked = at == null || markWaits || staleMark.isStale(at, clock.now())
      return stored.copy(invalidated = marked)
    }

    // The cancellation ends the save even if the write catches the exception or a child throws it
    override fun skip(): Nothing {
      val skipped = CancellationException("The save was skipped")
      request.cancel(skipped)
      throw skipped
    }
  }

  /**
   * The server may have accepted a save even if [runRequest] or the local write failed. Mark the
   * value stale so the next check reconciles it. [counted] is the save's count, which the answer's
   * write record takes out. [earlierWrites] completes once the writes of the [group] called before
   * this save have finished.
   */
  private suspend fun saveOnce(
    write: suspend SaveScope<T>.() -> T,
    counted: AtomicBoolean,
    earlierWrites: Job?,
  ) {
    // Runs in the scope that runRequest makes, so a skip cancels that scope
    val request: suspend () -> T = { RealSaveScope(currentCoroutineContext().job).write() }
    try {
      if (group == null) {
        storeAnswer(requestAnswer(request), counted)
      } else {
        earlierWrites?.join()
        // The ticket and time follow the wait for the save's turn. The block returns only true, so
        // the result says nothing.
        val _ = group.change {
          storeAnswer(requestAnswer(request), counted)
          true
        }
      }
      settleWrite(counted)
    } catch (t: Throwable) {
      // A failed store write ends its write phase, and the status stays as it was
      if (progress.value.write != null) {
        setStatus(status.value)
      }
      if (currentCoroutineContext().isActive) {
        failedSave = t
        runCatchingCancellable { markStale { store.invalidate() } }.onFailure(onFailure)
      }
      throw t
    }
  }

  /**
   * Runs a save's [afterSave] once the save has succeeded. While the command still holds this
   * query's key, it takes its place behind the newest save that reached its follow-up, so
   * follow-ups run one at a time in the order of their store writes. Then it gives up the key, so
   * later fetches and saves never wait for a follow-up. It goes on once the save ahead has settled.
   *
   * When the follow-up fails, this wraps the failure in [AfterSaveException]. It goes to
   * [onFailure] without [report], since the save itself succeeded. A follow-up that cancels itself
   * cancels the command.
   */
  private suspend fun runAfterSave(afterSave: suspend () -> Unit) {
    val command = currentCommand()
    val earlier = newestFollowUp
    newestFollowUp = command.settled
    command.released.complete()
    // A command cancelled here still waits, so the follow-up behind it never passes the one ahead
    withContext(NonCancellable) { earlier?.join() }
    ensureOwnerActive(scope)
    val finished =
      try {
        runScoped(afterSave)
      } catch (t: Throwable) {
        // This command's own cancellation
        currentCoroutineContext().ensureActive()
        throw AfterSaveException(t)
      }
    if (!finished) {
      currentCoroutineContext().cancel()
    }
  }

  /**
   * Runs [check] on this query's key, so it never races a fetch. A forced request can take the
   * check over until it writes or decides not to fetch. A check taken over runs a forced fetch.
   */
  private suspend fun runCheck(check: Check) = settlingStatus {
    val fetches =
      try {
        check.isReplaced || needsFetchUnlessReplaced(check)
      } catch (t: Throwable) {
        // A check taken over while it read still owes its forced fetch, unless it was stopped
        if (check.commit()) {
          throw t
        }
        currentCoroutineContext().ensureActive()
        true
      }
    when {
      check.isReplaced -> fetchTakenOver(check)
      fetches -> fetchReplaceable(check)
      !check.commit() -> fetchTakenOver(check)
    }
  }

  /** The forced fetch of a check that a forced request took over, after [markPassed]. */
  private suspend fun fetchTakenOver(check: Check) {
    // Set before the mark, so the status shows the forced fetch from the takeover on
    setStatus(FetchStatus.Fetching(forced = true))
    markPassed(check)
    fetchOnce(check)
  }

  /**
   * Marks the stored value for the invalidate() calls a takeover passed. Their marks queue behind
   * the check it took over, so they wait for the check's forced fetch. This marks the value at the
   * takeover instead, so it shows stale until that fetch writes, as it does when a forced request
   * waits behind an invalidate() on an idle query.
   *
   * It marks only for an invalidate() call made before the takeover whose queued mark hasn't run
   * and that no later fetch has written past. A call after the takeover keeps its own turn. So a
   * takeover that cut a store read never waits on that read again, and a value another writer
   * stored after a mark stays as it is.
   *
   * The queued marks keep their turn. If the mark fails here, this reports it and the fetch still
   * runs.
   */
  private suspend fun markPassed(check: Check) {
    val newest = check.passedInvalidation
    if (newest <= maxOf(lastWrite.load(), lastMarked.load())) {
      return
    }
    runCatchingCancellable { markStale { store.invalidate() } }.onFailure(onFailure)
    lastMarked.update { maxOf(it, newest) }
  }

  /**
   * [needsFetch] for [check], or true as soon as a forced request takes [check] over. A store whose
   * data has emitted no value, like an optimistic store before its first row list, keeps the read
   * waiting. So a takeover cancels the read, and [runCheck] then runs the forced fetch. The read
   * runs in a child coroutine, so it starts at once and a value that's already there wins.
   */
  private suspend fun needsFetchUnlessReplaced(check: Check): Boolean = coroutineScope {
    val read = async(start = CoroutineStart.UNDISPATCHED) { needsFetch(check.kind) }
    select {
      read.onAwait { it }
      check.woken.onJoin {
        read.cancel()
        true
      }
    }
  }

  /** Whether a check of [kind] fetches, from the stored time, the hold-off and the last status. */
  private suspend fun needsFetch(kind: CheckKind): Boolean {
    val stale = isStale(store.data.first())
    return when (kind) {
      CheckKind.Requested -> stale
      CheckKind.Automatic -> stale && !holdOff.holdsOff(clock.now(), online.value)
      CheckKind.Reconnected ->
        (stale || status.value is FetchStatus.Failed) &&
          !holdOff.declines(clock.now(), online.value)
    }
  }

  /**
   * An unforced fetch that a forced request can replace while it runs. The fetch runs in a child
   * coroutine, so the check can wake on a takeover even while the fetch ignores cancellation.
   *
   * On a takeover the check shows the forced status at once, cancels the child, runs [markPassed],
   * waits for the child to finish, and then runs a forced fetch. The child can't write once
   * replaced, as [fetchOnce] describes, so the mark need not wait for it.
   *
   * The check and its child never write [status] at the same time. The child writes its outcome
   * only after it commits, and the check writes again only after a takeover, which stops the child
   * from committing.
   */
  private suspend fun fetchReplaceable(check: Check) {
    check.fetching = true
    // Taken over since runCheck looked, so no unforced fetch starts only to be cancelled
    if (check.isReplaced) {
      fetchTakenOver(check)
      return
    }
    setStatus(FetchStatus.Fetching(forced = false))
    var failure: Throwable? = null
    var selfCancelled = false
    coroutineScope {
      // Undispatched, so a fetch that never suspends finishes in the check's own dispatch
      val attempt =
        launch(start = CoroutineStart.UNDISPATCHED) {
          try {
            fetchOnce(check, replaceable = check)
          } catch (t: Throwable) {
            selfCancelled = !isActive && t is CancellationException
            failure = t
          }
        }
      attempt.invokeOnCompletion { check.woken.complete(Unit) }
      check.woken.await()
      if (check.isReplaced) {
        setStatus(FetchStatus.Fetching(forced = true))
        attempt.cancel()
        markPassed(check)
        attempt.join()
      }
    }
    if (check.isReplaced) {
      fetchTakenOver(check)
      return
    }
    if (selfCancelled) {
      currentCoroutineContext().cancel()
    }
    // Rethrown out here as the same instance, which coroutineScope could copy
    failure?.let { throw it }
  }

  private fun isStale(fetched: Fetched<T>?): Boolean {
    val at = fetched?.fetchedAt
    if (at == null || fetched.invalidated) {
      return true
    }
    val now = clock.now()
    // A time in the future means the clock moved back or the record is bad
    return at > now || staleMark.isStale(at, now) || freshness.isStale(at, now)
  }

  /**
   * Publish completion and the number of pending saves together. Active readers share one readback.
   */
  private suspend fun settleWrite(counted: AtomicBoolean? = null) {
    val snapshot =
      if (watching.load() != null) {
        runCatchingCancellable { shownValues().first() }.getOrNull()
      } else {
        null
      }
    val answered =
      if (counted?.compareAndSet(true, false) == true) {
        1
      } else {
        0
      }
    progress.update {
      val revision = it.revision + 1
      it.write?.revision = revision
      QueryProgress(
        status = FetchStatus.Idle,
        saves = it.saves - answered,
        revision = revision,
        // The last observer can leave during the readback.
        snapshot =
          if (watching.load() != null) {
            snapshot
          } else {
            null
          },
      )
    }
  }

  /**
   * A forced fetch runs without a [replaceable] check. An unforced fetch must commit its check
   * before it writes or reports an error, so a takeover can discard its result. Only automatic
   * fetches record a retry delay. Every success clears it.
   *
   * A fetch that started before the newest invalidate() call writes its value with the invalidated
   * flag set, as [DataQuery.invalidate] promises. The fetch decides the flag just before the write,
   * so a call after that leaves the mark to the invalidation's own turn, which is next on this key.
   *
   * In a [group], [request] notes the generation each run was sent in, and the group runs the
   * request again while writes overlap it, as [RealQueryGroup.fetch] describes. The listener hears
   * one start and one end for all of those runs. Each run takes a new ticket and fetch time. The
   * check commits right before the store call, under the group's lock, so a forced request can take
   * it over until then.
   */
  private suspend fun fetchOnce(request: Request, replaceable: Check? = null) {
    if (replaceable == null) {
      setStatus(FetchStatus.Fetching(forced = true))
    } else if (replaceable.isReplaced) {
      throw CancellationException("Replaced by a forced fetch")
    }
    permits?.acquire()
    if (!scope.isActive) {
      // Only for an owner that stopped. A fetch that was cancelled itself frees the permit below.
      permits?.release()
      ensureOwnerActive(scope)
    }
    // Freed once, right before the store write or on any other exit
    var holdsPermit = permits != null
    fun releasePermit() {
      if (holdsPermit) {
        holdsPermit = false
        permits?.release()
      }
    }
    try {
      events?.invoke { fetchStart(forced = replaceable == null) }
      val storeStep: suspend (Answer<T>) -> Unit = { answer ->
        releasePermit()
        if (replaceable != null && !replaceable.commit()) {
          throw CancellationException("Replaced by a forced fetch")
        }
        storeAnswer(answer)
      }
      if (group == null) {
        storeStep(requestAnswer(fetch))
      } else {
        group.fetch(request, send = { requestAnswer(fetch) }, store = storeStep)
      }
      settleWrite()
      events?.invoke { fetchEnd(FetchOutcome.Stored) }
    } catch (t: Throwable) {
      releasePermit()
      // Replaced by a forced fetch, whose check sets the status from here on
      if (replaceable != null && !replaceable.commit()) {
        events?.invoke { fetchEnd(FetchOutcome.Superseded) }
        throw t
      }
      // Stopped by its owner or by the fetch itself, or replaced by a newer forced fetch that
      // starts only after this one ends and then sets its own status
      if (!currentCoroutineContext().isActive) {
        setStatus(FetchStatus.Idle)
        // The runner records a replacement before it cancels this command
        val outcome =
          if (currentCommandWasReplaced()) {
            FetchOutcome.Superseded
          } else {
            FetchOutcome.Cancelled
          }
        events?.invoke { fetchEnd(outcome) }
        throw t
      }
      // Set before the hold-off, so the status names this failure whatever the policy does
      setStatus(FetchStatus.Failed(t))
      events?.invoke { fetchEnd(FetchOutcome.Failed) }
      if (replaceable != null && replaceable.kind != CheckKind.Requested) {
        try {
          val record =
            holdOff.failed(clock.now(), offline = !online.value, cause = t) { failures ->
              retry.holdOffWindow(failures, t, onFailure)
            }
          events?.invoke { holdOffStart(record.until.takeUnless { record.declined }) }
        } catch (policyError: Throwable) {
          // holdOffWindow reports an Exception itself, so only an Error, like TODO()'s, gets here.
          // The fetch's own failure is still reported, as RetryPolicy describes.
          onFetchFailure(t)
          throw policyError
        }
      }
      // The handle settles Failed and the failure reporter hears it
      throw t
    }
  }

  /** What a fetch or a save got: its [value], and the ticket, token and time it started with. */
  private class Answer<T>(
    val value: T,
    val started: Int,
    val markToken: Long,
    val fetchedAt: Instant,
  )

  /**
   * Runs a fetch or save callback [call] through [runRequest], with a new start ticket, [StaleMark]
   * token and fetch time.
   */
  private suspend fun requestAnswer(call: suspend () -> T): Answer<T> {
    val started = tickets.incrementAndFetch()
    val markToken = staleMark.fetchStarted()
    val fetchedAt = clock.now()
    return Answer(runRequest(call), started, markToken, fetchedAt)
  }

  /**
   * Writes the [answer] that a fetch or a save, whose count is [counted], got from the server, and
   * records it. In a group it runs under the group's lock, so [settleWrite], which reads the store
   * back for as long as its flow takes, runs after it.
   */
  private suspend fun storeAnswer(answer: Answer<T>, counted: AtomicBoolean? = null) {
    // Work superseded while it ran never writes, even one whose callback ignored cancellation
    currentCoroutineContext().ensureActive()
    val outdated = lastInvalidation.load() > answer.started
    val fetched = Fetched(answer.value, answer.fetchedAt, invalidated = outdated)
    val write = QueryWrite(fetched, isSave = counted != null, clock = clock)
    progress.update { it.copy(write = write) }

    // An optimistic store must reconcile a save with mutations sent during the request.
    if (write.isSave && optimistic != null) {
      optimistic.writeSaved(fetched, write::keepsStored)
    } else {
      store.writeFetched(fetched, write::keepsStored)
    }
    // Kept data is newer still, so an invalidation requested before this fetch started may skip
    lastWrite.update { maxOf(it, answer.started) }
    staleMark.fetchWritten(answer.markToken, answer.fetchedAt, clock.now())
    holdOff.succeeded(clock.now())
  }

  /**
   * Sends a failed command's [cause] to [onFetchFailure] when a fetch threw it, and to [onFailure]
   * otherwise. A failed fetch sets [status] to its failure before its command settles, and no other
   * command on this query's key starts before then, so the status still names it when the runner
   * reports. A failed save keeps the status it found, which can name the same instance, so
   * [failedSave] tells the two apart.
   */
  private fun report(cause: Throwable) {
    val save = failedSave
    failedSave = null
    when {
      save === cause -> onFailure(cause)
      (status.value as? FetchStatus.Failed)?.cause === cause -> onFetchFailure(cause)
      else -> onFailure(cause)
    }
  }

  /**
   * What a request on this query's key is, so a later request can tell whether to join it. In a
   * group it also notes the generation its newest run was sent in.
   */
  private sealed class Request : GroupRequest()

  /** A forced fetch's tag, with the ticket of its request. Its handle follows its replacement. */
  private class ForcedFetch(val requested: Int) : Request(), FollowsReplacement

  /** An invalidation's tag, which a forced request's search walks past. */
  private object Invalidation

  /** Who asked for a check, which decides when it fetches. */
  private enum class CheckKind {
    /** An explicit unforced request: fetches when stale. */
    Requested,
    /** A collector or the watcher: fetches when stale, unless failures hold it off. */
    Automatic,
    /**
     * The watcher after a reconnect: fetches when stale or when the last fetch failed, unless the
     * policy declined that failure.
     */
    Reconnected,
  }

  /**
   * A check's tag, one per command, which also lets a forced request take the check over. One
   * compare-and-set decides between the check committing and a takeover: a check commits before it
   * writes, reports a failure, or decides not to fetch, and a takeover only wins before then.
   */
  private class Check(val kind: CheckKind) : Request() {
    private val state = AtomicReference<CheckState>(CheckState.Open)

    /**
     * Completes on a takeover or once the check's fetch has finished, whichever comes first. Before
     * the check fetches, only a takeover completes it.
     */
    val woken = CompletableDeferred<Unit>()
    // Set once the check decided to fetch, so an explicit request may join it
    @Volatile var fetching = false

    val isReplaced: Boolean
      get() = state.load() is CheckState.Replaced

    /** The newest invalidate() ticket when a forced request took this check over, else 0. */
    val passedInvalidation: Int
      get() = (state.load() as? CheckState.Replaced)?.passed ?: 0

    /**
     * Whether an explicit unforced request may share this check's outcome. A check that may still
     * hold off can't, and a reconnect check holds off after a declined failure.
     */
    val servesRequest: Boolean
      get() = kind == CheckKind.Requested || fetching || isReplaced

    /**
     * Whether a forced request may share this check's outcome. The request takes over an open check
     * with a ticket from [nextTicket], so the check's forced fetch starts after every invalidation
     * requested so far, and after every write of a group.
     *
     * It joins a check taken over earlier only when that takeover came after the invalidation with
     * ticket [lastInvalidation], and [canShare] allows it. It never joins a committed check.
     */
    fun joinForced(
      lastInvalidation: Int,
      canShare: () -> Boolean,
      nextTicket: () -> Int,
    ): Boolean {
      while (true) {
        when (val current = state.load()) {
          CheckState.Open -> {
            if (state.compareAndSet(current, CheckState.Replaced(nextTicket(), lastInvalidation))) {
              woken.complete(Unit)
              return true
            }
          }
          is CheckState.Replaced -> return current.at > lastInvalidation && canShare()
          CheckState.Committed -> return false
        }
      }
    }

    /** Commits the check's own outcome. False once a forced request has taken it over. */
    fun commit(): Boolean =
      state.compareAndSet(CheckState.Open, CheckState.Committed) ||
        state.load() == CheckState.Committed
  }

  /** Where a check stands for a takeover. */
  private sealed interface CheckState {
    /** Not committed yet, so a forced request can take it over. */
    data object Open : CheckState

    /** Writing, reporting or done without a fetch, so it keeps its own outcome. */
    data object Committed : CheckState

    /**
     * Taken over by a forced request whose takeover got ticket [at], when the newest invalidate()
     * ticket was [passed].
     */
    class Replaced(val at: Int, val passed: Int) : CheckState
  }

  private class Watching(val observers: Int, val watcher: Job)
}

/**
 * Holds that keep a query's owner alive while the query still needs it. The owner is whatever
 * created the query and may drop it once it's unused, such as the per-key entry inside a keyed
 * query. A hold can be taken only while the owner is already held, so a hold never revives an owner
 * that was dropped.
 */
internal interface QueryHolds {
  /** Takes a hold, or returns false once the owner was dropped. */
  fun tryAcquire(): Boolean

  fun release()

  /** Holds the owner until [operation]'s command finishes, cancelled or not. */
  fun holdUntilSettled(operation: Operation)

  /** A query without an owner to keep. */
  object None : QueryHolds {
    override fun tryAcquire(): Boolean = true

    override fun release() {}

    override fun holdUntilSettled(operation: Operation) {}
  }
}
