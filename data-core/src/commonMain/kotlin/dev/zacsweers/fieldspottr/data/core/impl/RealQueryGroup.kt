// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.impl

import dev.zacsweers.fieldspottr.data.core.ActionListener
import dev.zacsweers.fieldspottr.data.core.Admission
import dev.zacsweers.fieldspottr.data.core.DataQuery
import dev.zacsweers.fieldspottr.data.core.Operation
import dev.zacsweers.fieldspottr.data.core.Ordering
import dev.zacsweers.fieldspottr.data.core.QueryGroup
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.update
import kotlin.time.Duration
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** How many runs in a row a fetch may lose to writes before it fails. */
private const val MAX_RUNS = 10

/**
 * A request of a query in a group: a forced fetch or a check. [sentIn] is the group's generation
 * when its newest run began, or null before its first run.
 */
internal abstract class GroupRequest {
  @Volatile var sentIn: Job? = null
}

/**
 * The state behind a [QueryGroup]. It belongs to [owner], the data scope that built it.
 *
 * It keeps the group's writes apart from the answers its queries store. Each write, each save and
 * each store call of a fetch holds [lock], so they run one at a time. Each write and save starts a
 * new [generation], so a fetch can tell whether one started during its request. A fetch that finds
 * one drops its answer and asks again. A dropped answer changes nothing, so a change a write made
 * to the stored rows never counts twice.
 *
 * At its turn, a write or a save first gives the requests in flight up to [waitForFetches] to store
 * their answers. The wait only makes it start later, so the rule above holds with any wait. The
 * limit keeps the group from hanging when one of those requests needs something that waits for the
 * write.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class RealQueryGroup(
  val owner: RealDataScope,
  private val waitForFetches: Duration,
  listener: ActionListener,
  onFailure: ((Throwable) -> Unit)?,
) {
  init {
    require(waitForFetches >= Duration.ZERO && waitForFetches.isFinite()) {
      "waitForFetches must be nonnegative and finite"
    }
  }

  /** Orders, admits and reports the group's writes. */
  private val writes = owner.newActionRunner(listener, onFailure, group = this)

  private val lock = Mutex()

  /**
   * Stands for the time since the newest write or save started. Each run of a fetch since then has
   * a child job, which completes when the run ends. Changes only under [lock]. Volatile only for
   * [canShare], which can't wait for the lock.
   */
  @Volatile private var generation: Job = Job()

  /**
   * The invalidate function of each query in the group, added when the query is built. Atomic,
   * since queries can be built on any thread.
   */
  private val invalidations = AtomicReference(persistentListOf<() -> Unit>())

  /** Adds a query's [invalidate] function, which [invalidateQueries] calls after a failed write. */
  fun add(invalidate: () -> Unit) {
    invalidations.update { it.adding(invalidate) }
  }

  /** Runs [block] as the group's next write. */
  fun write(admission: Admission, block: suspend () -> Unit): Operation =
    writes.run(Ordering.Serial, admission) {
      if (!change { runScoped(block) }) {
        // The block cancelled itself, so its command does too
        currentCoroutineContext().cancel()
      }
    }

  /** Completes once every write called before now has finished, or null when none is left. */
  fun pendingWrites(): Job? = writes.submitted(Ordering.Serial)

  /**
   * Runs a write or a save alone, after [awaitRequests]. [block] returns false when it cancelled
   * itself. When it fails or cancels itself, the server may still hold the change, so this marks
   * every query of the group stale. A save that cancels itself cancels its coroutine, so it marks
   * nothing, as [DataQuery.save] promises. Neither does work that its owner stopped.
   */
  suspend fun change(block: suspend () -> Boolean): Boolean {
    awaitRequests()
    return lock.withLock {
      ensureOwnerActive(owner.scope)
      generation = Job()
      var completed = false
      try {
        completed = block()
      } finally {
        if (!completed && currentCoroutineContext().isActive) {
          invalidateQueries()
        }
      }
      completed
    }
  }

  /**
   * Gives the requests in flight up to [waitForFetches] to store their answers. It reads them once,
   * so requests sent later can't hold a save back. The read takes [lock], so it comes after a save
   * that runs now. The wait goes without it, since each request needs it to store its answer.
   */
  private suspend fun awaitRequests() {
    if (waitForFetches > Duration.ZERO) {
      val requests = lock.withLock { generation.children.toList() }
      withTimeoutOrNull(waitForFetches) { requests.joinAll() }
      // A timeout hides a cancellation that came right after it
      currentCoroutineContext().ensureActive()
    }
  }

  /**
   * Sends a request of [request] with [send] and passes its answer to [store], under [lock]. If a
   * write or a save started in between, it drops the answer and asks again, at most [MAX_RUNS]
   * times. Each run waits first for the writes called before it.
   */
  suspend fun <A> fetch(request: GroupRequest, send: suspend () -> A, store: suspend (A) -> Unit) {
    repeat(MAX_RUNS) {
      pendingWrites()?.join()
      val sentIn: Job
      val run: CompletableJob
      lock.withLock {
        ensureOwnerActive(owner.scope)
        sentIn = generation
        run = Job(parent = sentIn)
        request.sentIn = sentIn
      }
      try {
        val answer = send()
        lock.withLock {
          ensureOwnerActive(owner.scope)
          if (generation === sentIn) {
            store(answer)
            return
          }
        }
      } finally {
        run.complete()
      }
    }
    error(
      "Writes overlapped this fetch $MAX_RUNS times in a row. It may start a write of its own " +
        "group each time."
    )
  }

  /**
   * Whether a request made now may share [other], which has started already. That needs no write
   * pending, and [other]'s newest run to have begun after every write so far, or not yet.
   */
  fun canShare(other: GroupRequest): Boolean =
    // The order matters. A run that hasn't begun once no write is pending will begin after all of
    // them.
    pendingWrites() == null && other.sentIn.let { it == null || it === generation }

  /**
   * Marks every query of the group stale. When a function throws, like one whose rebuilt query has
   * a store function that throws, the group reports it and still runs the others.
   */
  private fun invalidateQueries() {
    for (invalidate in invalidations.load()) {
      try {
        invalidate()
      } catch (t: Throwable) {
        owner.reportFailure(t)
      }
    }
  }
}
