// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.impl

import dev.zacsweers.fieldspottr.data.core.FetchStatus
import dev.zacsweers.fieldspottr.data.core.Fetched
import dev.zacsweers.fieldspottr.data.core.Operation
import dev.zacsweers.fieldspottr.data.core.OperationState
import dev.zacsweers.fieldspottr.data.core.QueryState
import dev.zacsweers.fieldspottr.data.core.sameFetched
import dev.zacsweers.fieldspottr.data.core.sameState
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.produce
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select

/**
 * A store can publish an answer before its write returns or deliver an old read after it returns.
 * Track the current write for the first case and the last completed revision for the second.
 *
 * Returns one collector's flow of query states, which pairs each value from [read] with [progress]
 * and skips repeats. [startWatching] gets the first value and returns the check to show as
 * `Fetching` until it starts a fetch or settles, or null for none. [stopWatching] runs when the
 * collection ends after [startWatching] ran.
 */
internal fun <T> observeQuery(
  progress: StateFlow<QueryProgress<T>>,
  read: () -> Flow<ShownValue<T>>,
  startWatching: ((Fetched<T>?) -> Operation?)? = null,
  stopWatching: () -> Unit = {},
): Flow<QueryState<T>> = flow {
  coroutineScope {
    var revision = progress.value.revision
    var reads = subscribe(read())
    val first = reads.receive()
    val check = startWatching?.invoke(first.fetched)
    try {
      // A stale first value shows Fetching until the check starts a fetch or decides to skip it.
      var checking = check?.let { operation ->
        launch { operation.state.first { it is OperationState.Terminal } }
      }
      val changes = progress.map { Unit }.conflate().produceIn(this)
      var latest: ShownValue<T>? = first
      var visibleWrite = progress.value.write?.takeIf { it.isVisible(null, first) }

      while (true) {
        val current = progress.value
        if (current.status is FetchStatus.Fetching) {
          checking = null
        }

        if (revision != current.revision) {
          revision = current.revision
          checking = null
          val snapshot = current.snapshot
          if (snapshot == null || !snapshot.matches(latest)) {
            // Ignore any buffered values from the old subscription. With no snapshot, wait for
            // the new read before publishing Idle. ShownValue(null, false) is a valid empty read.
            reads = subscribe(read(), reads)
            // A value read since this write can be newer than the snapshot, like an edit made
            // after the snapshot's read began, so it stays until the new read. The fetch times
            // count too, since isVisible can take another writer's row for the answer.
            if (visibleWrite?.revision != revision || !latest.isAsNewAs(snapshot)) {
              latest = snapshot
              visibleWrite = null
            }
          }
        }
        if (current.write !== visibleWrite) {
          visibleWrite = null
        }
        latest?.let { emit(current.state(it, visibleWrite, checking != null)) }

        select<Unit> {
          changes.onReceive {}
          checking?.onJoin { checking = null }
          reads.onReceive { next ->
            val write = progress.value.write
            if (write?.isVisible(latest, next) == true) {
              visibleWrite = write
            }
            latest = next
          }
        }
      }
    } finally {
      stopWatching()
    }
  }
}
  .distinctUntilChanged(::sameState)

private fun ShownValue<*>.matches(other: ShownValue<*>?): Boolean =
  other != null && unconfirmed == other.unconfirmed && sameFetched(fetched, other.fetched)

/** Whether both values were fetched, and the fetch of [other] didn't begin after this one's. */
private fun ShownValue<*>?.isAsNewAs(other: ShownValue<*>?): Boolean {
  val time = this?.fetched?.fetchedAt
  val otherTime = other?.fetched?.fetchedAt
  return time != null && otherTime != null && time >= otherTime
}

/** Keep a keyed store pinned until the replacement subscription has acquired its first value. */
private fun <T> CoroutineScope.subscribe(
  values: Flow<T>,
  previous: ReceiveChannel<T>? = null,
): ReceiveChannel<T> = produce {
  var retiring = previous
  try {
    values.collect { value ->
      retiring?.cancel()
      retiring = null
      send(value)
    }
  } finally {
    retiring?.cancel()
  }
  // A finite store can still be read again on the next write.
  awaitCancellation()
}

/**
 * What every collector of a query's state reads beside the store. [revision] counts the completed
 * writes, and only a completed write moves it. [snapshot] is what the store showed right after that
 * write, read while the query had a watcher. A new status or the last observer leaving clears it.
 *
 * A collector that sees a new [revision] reads the store again unless [snapshot] matches its value.
 * Until then it shows [snapshot], or its own value if it saw this write and that value comes from
 * no older fetch.
 */
internal data class QueryProgress<T>(
  val status: FetchStatus,
  val saves: Int = 0,
  val write: QueryWrite<T>? = null,
  val revision: Long = 0,
  val snapshot: ShownValue<T>? = null,
) {
  fun state(value: ShownValue<T>, visibleWrite: QueryWrite<T>?, checking: Boolean): QueryState<T> {
    val displayedStatus =
      when {
        visibleWrite != null -> FetchStatus.Idle
        checking -> FetchStatus.Fetching(forced = false)
        else -> status
      }
    val pendingSaves =
      if (visibleWrite?.isSave == true) {
        saves - 1
      } else {
        saves
      }
    return QueryState(value.fetched, displayedStatus, value.unconfirmed || pendingSaves > 0)
  }
}

/** A single response being written, including stores which transform the response on write. */
@OptIn(ExperimentalAtomicApi::class)
internal class QueryWrite<T>(
  private val answer: Fetched<T>,
  val isSave: Boolean,
  private val clock: Clock,
) {
  private val fetchedAt = checkNotNull(answer.fetchedAt)
  // Durable stores can round timestamps to whole milliseconds.
  private val writtenAt = fetchedAt.toEpochMilliseconds()
  /** The [QueryProgress.revision] that this write completed as, or 0 when it didn't complete. */
  @Volatile var revision: Long = 0
  private val checked = AtomicBoolean(false)
  // Whether the record that the store's last check found has the answer's own millisecond
  private val tied = AtomicBoolean(false)

  /**
   * A stored record newer than the answer and not dated ahead of the clock stays, unless it's
   * invalidated and the answer isn't. An equal time is this answer's own or as new, so the answer
   * replaces it. An outdated answer is stale itself, so it also keeps a newer invalidated value.
   *
   * It also notes whether the stored record has the answer's own millisecond, for [isVisible].
   */
  fun keepsStored(storedAt: Instant?, invalidated: Boolean): Boolean {
    tied.store(storedAt?.toEpochMilliseconds() == writtenAt)
    checked.store(true)
    return (answer.invalidated || !invalidated) &&
      storedAt != null &&
      storedAt > fetchedAt &&
      storedAt <= clock.now()
  }

  /**
   * Whether [next], read after [previous], shows this write's answer, so a collector shows `Idle`
   * with it. A record older than the answer is from before the write.
   *
   * Against a known [previous], a record that appeared, went away or changed its fetch time counts
   * as shown, since it holds nothing older than the answer. If the time and value are equal, only
   * the flag changed. A flag that was set is a late invalidation, which doesn't count. Only a write
   * clears the flag, so a record with a cleared flag goes to the last check like every other one.
   *
   * In that check the record must carry the answer's time and flag. It must also carry the answer's
   * value until the store has checked the write, which may round the value or overlay pending
   * mutations.
   *
   * With no [previous], a late read of the record that the write replaces looks like the answer
   * when both have the same millisecond. So when the store's check found such a record, the record
   * must carry the answer's value in the last check.
   */
  fun isVisible(previous: ShownValue<T>?, next: ShownValue<T>): Boolean {
    val record = next.fetched
    val before = previous?.fetched
    val at = record?.fetchedAt?.toEpochMilliseconds()
    if (at != null && at < writtenAt) {
      return false
    }

    if (previous != null) {
      if (record == null || before == null) {
        return record !== before
      }
      if (record.fetchedAt != before.fetchedAt) {
        return true
      }
      // A delayed invalidation can have the same timestamp as the answer, so a flag that was set
      // doesn't count. Only a write clears the flag, so a flag that was cleared goes on to the last
      // check.
      if (record.value == before.value && (record.invalidated || !before.invalidated)) {
        return false
      }
    }

    // Once the store checks the write, it can round the value or overlay pending mutations. With
    // nothing to compare, the time must also tell the answer from the record it replaced.
    val valueCanDiffer = checked.load() && (previous != null || !tied.load())
    return record != null &&
      at == writtenAt &&
      record.invalidated == answer.invalidated &&
      (valueCanDiffer || record.value == answer.value)
  }
}
