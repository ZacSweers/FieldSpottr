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
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** How many runs in a row a fetch may lose to writes before it fails. */
private const val MAX_RUNS = 10

/**
 * A request of a query in a group: a forced fetch or a check. [noted] is the number of writes and
 * saves that had started when its newest run began, or null before its first run.
 */
internal abstract class GroupRequest {
  @Volatile var noted: Int? = null
}

/**
 * The state behind a [QueryGroup]. It belongs to [owner], the data scope that built it.
 *
 * It keeps the group's writes apart from the answers its queries store. Each write, each save and
 * each store call of a fetch holds [lock], so they run one at a time. [started] counts the writes
 * and saves, so a fetch can tell whether one started during its request. A fetch that finds one
 * drops its answer and asks again. A dropped answer changes nothing, so a change a write made to
 * the stored rows never counts twice.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class RealQueryGroup(
  val owner: RealDataScope,
  listener: ActionListener,
  onFailure: ((Throwable) -> Unit)?,
) {
  /** Orders, admits and reports the group's writes. */
  private val writes = owner.newActionRunner(listener, onFailure, group = this)

  private val lock = Mutex()

  /**
   * How many writes and saves have started. Changes only under [lock]. Volatile only for
   * [canShare], which cannot wait for the lock.
   */
  @Volatile private var started = 0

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
   * Runs a write or a save alone. [block] returns false when it cancelled itself. When it fails or
   * cancels itself, the server may still hold the change, so every query of the group is marked
   * stale. A save that cancels itself cancels its coroutine, so it marks nothing, as
   * [DataQuery.save] promises. Neither does work that its owner stopped.
   */
  suspend fun change(block: suspend () -> Boolean): Boolean = lock.withLock {
    started++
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

  /**
   * Sends a request of [request] with [send] and passes its answer to [store], under [lock]. If a
   * write or a save started in between, it drops the answer and asks again, at most [MAX_RUNS]
   * times. Each run waits first for the writes called before it.
   */
  suspend fun <A> fetch(request: GroupRequest, send: suspend () -> A, store: suspend (A) -> Unit) {
    repeat(MAX_RUNS) {
      pendingWrites()?.join()
      val before = lock.withLock { started.also { request.noted = it } }
      val answer = send()
      lock.withLock {
        if (started == before) {
          store(answer)
          return
        }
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
    // The order matters. A number that is still missing once no write is pending will come after
    // all of them.
    pendingWrites() == null && other.noted.let { it == null || it == started }

  /**
   * Marks every query of the group stale. A function that throws, like one whose rebuilt query has
   * a store function that throws, is reported, and the others still run.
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
