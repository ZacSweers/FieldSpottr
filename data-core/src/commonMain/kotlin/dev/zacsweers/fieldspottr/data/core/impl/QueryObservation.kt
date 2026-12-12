// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.impl

import dev.zacsweers.fieldspottr.data.core.DataQuery
import dev.zacsweers.fieldspottr.data.core.FetchStatus
import dev.zacsweers.fieldspottr.data.core.Fetched
import dev.zacsweers.fieldspottr.data.core.Operation
import dev.zacsweers.fieldspottr.data.core.OperationState
import dev.zacsweers.fieldspottr.data.core.QueryState
import dev.zacsweers.fieldspottr.data.core.QueryStore
import dev.zacsweers.fieldspottr.data.core.sameFetched
import dev.zacsweers.fieldspottr.data.core.sameState
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Instant
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch

/**
 * Merge store reads, command progress and the first freshness check for one collector. A store can
 * publish a write before its suspend function returns, or deliver an older read after the write
 * returns. Use the completed write snapshot when available and restart lagging reads before
 * publishing an idle state.
 */
internal class QueryObservation<T>(
  private val shownValues: () -> Flow<ShownValue<T>>,
  private val progress: StateFlow<Progress<T>>,
  private val startWatching: ((Fetched<T>?) -> Operation?)?,
  private val stopWatching: () -> Unit,
) {
  // The id of the newest write record this collector has lined up with. One that settled before
  // its first read began is in that read.
  private var handled: Any? = progress.value.wrote?.id
  // Bumped to start the store read again. Values from an earlier read are dropped.
  private val reads = MutableStateFlow(0)
  // This collector's first check, set when its first status shows Fetching on its behalf
  private val speculation = MutableStateFlow<Operation?>(null)
  // Set once the first value was handled. A collector that fetches was counted in then.
  private var started = false
  private var speculative = false
  // Set once this collector showed the value of the write in progress, so it shows Idle
  private var wroteEarly = false
  // Set while a new read must deliver its first value before a new status shows
  private var rereading = false
  // The newest value from the current read, which may not be shown yet
  private var latest: Fetched<T>? = null
  // Whether the store showed [latest] with changes the server has not confirmed
  private var latestUnconfirmed = false
  private var shown: QueryState<T>? = null

  suspend fun observe(out: FlowCollector<QueryState<T>>) {
    try {
      merge(
          storeReads(),
          progress.map { StateEvent.Progressed },
          speculation.filterNotNull().take(1).map { check ->
            check.state.first { it is OperationState.Terminal }
            StateEvent.Checked
          },
        )
        .collect { event ->
          when (event) {
            is StateEvent.Value -> onValue(event, out)
            StateEvent.Progressed -> onProgress(out)
            StateEvent.Checked -> {
              // A failed check keeps its error, and the query's progress reaches this collector
              speculation.value = null
              speculative = false
              onProgress(out)
            }
          }
        }
    } finally {
      if (startWatching != null && started) {
        stopWatching()
      }
    }
  }

  /**
   * The store's values, from one collection of the store per number in [reads]. A new number starts
   * a new collection, and the one before it keeps running until the new one delivers its first
   * value. So a store that counts its collectors, like one from [QueryStore.inMemoryByKey], counts
   * this collector through the whole handoff and never drops its key in between. Each value carries
   * its read's number, and [onValue] drops the values of a read that was replaced.
   *
   * A collection ends once a newer one has delivered a value, or once it ends itself. Either way it
   * then cancels the one before it, so no older collection outlives a newer one.
   */
  private fun storeReads(): Flow<StateEvent.Value<T>> = channelFlow {
    var previous: Job? = null
    reads.collect { read ->
      val before = previous
      previous = launch {
        try {
          var first = true
          shownValues().collect { value ->
            send(StateEvent.Value(value.fetched, value.unconfirmed, read))
            if (first) {
              first = false
              before?.cancel()
            }
          }
        } finally {
          before?.cancel()
        }
      }
    }
  }

  private suspend fun onValue(event: StateEvent.Value<T>, out: FlowCollector<QueryState<T>>) {
    if (event.read != reads.value) {
      return
    }
    latest = event.value
    latestUnconfirmed = event.unconfirmed
    if (!started) {
      first(event.value, out)
      return
    }
    rereading = false
    val current = progress.value
    if (
      current.writing &&
        !current.predates(event.value) &&
        (!sameTime(event.value, shown?.fetched) ||
          (current.isWriteOf(event.value) && event.value?.value != shown?.fetched?.value))
    ) {
      wroteEarly = true
    }
    update(current, out)
  }

  /**
   * Shows the first value at once, unless a write settled while the first read ran. That write may
   * be missing from the value, so the collector first lines up with its record, as [settle] does
   * for later values. Without a record read back, nothing shows until a new read delivers its first
   * value.
   *
   * A collector that fetches first checks its own first value, since the data can go stale between
   * collectors. The check is a command of its own, so a collector that leaves after one value, like
   * `first()`, still started it. The first such collector also starts the watcher.
   */
  private suspend fun first(value: Fetched<T>?, out: FlowCollector<QueryState<T>>) {
    val check = startWatching?.invoke(value)
    started = true
    if (check != null) {
      speculative = true
      speculation.value = check
    }
    val current = progress.value
    if (current.isWriteOf(value)) {
      wroteEarly = true
    }
    update(current, out)
  }

  private suspend fun onProgress(out: FlowCollector<QueryState<T>>) {
    if (!started) {
      return
    }
    val current = progress.value
    if (current.status is FetchStatus.Fetching) {
      speculative = false
    }
    if (!current.writing) {
      wroteEarly = false
    }
    update(current, out)
  }

  /**
   * Lines this collector up with the write record in [current] when it has not yet, else shows
   * [latest] with the status [current] shows, unless a new read is still due.
   */
  private suspend fun update(current: Progress<T>, out: FlowCollector<QueryState<T>>) {
    val wrote = current.wrote
    when {
      wrote != null && wrote.id !== handled -> settle(wrote, current, out)
      // The new read's first value shows the status then
      rereading -> Unit
      else -> show(latest, current, out)
    }
  }

  /** Lines this collector up with [wrote], the write that settled the fetch [current] shows. */
  private suspend fun settle(
    wrote: Wrote<T>,
    current: Progress<T>,
    out: FlowCollector<QueryState<T>>,
  ) {
    handled = wrote.id
    speculative = false
    wroteEarly = false
    when {
      !wrote.read -> {
        rereading = true
        reads.value += 1
      }
      sameFetched(latest, wrote.snapshot) -> show(latest, current, out)
      else -> {
        latest = wrote.snapshot
        latestUnconfirmed = wrote.unconfirmed
        show(latest, current, out)
        reads.value += 1
      }
    }
  }

  /** Emits [fetched] with the status [current] shows, unless that is what was shown last. */
  private suspend fun show(
    fetched: Fetched<T>?,
    current: Progress<T>,
    out: FlowCollector<QueryState<T>>,
  ) {
    val status =
      when {
        current.writing && wroteEarly -> FetchStatus.Idle
        speculative && current.status !is FetchStatus.Fetching -> FetchStatus.Fetching(false)
        else -> current.status
      }
    // A collector that shows a save's answer early shows that save as done
    val answered = current.writing && wroteEarly && current.writingSave
    val saving =
      latestUnconfirmed ||
        if (answered) {
          current.saves > 1
        } else {
          current.saves > 0
        }
    val next = QueryState(fetched, status, saving)
    val last = shown
    if (last != null && sameState(last, next)) {
      return
    }
    shown = next
    out.emit(next)
  }
}

/**
 * What a query's fetches are doing. [writingFetched] is what a successful fetch or save writes,
 * while it writes and reads back what it wrote, or null otherwise. [wrote] is the record of the
 * last settled write, kept without its snapshot once [status] changes, or null before any write.
 * Each instance is new, so a state flow of it emits every change.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class Progress<T>(
  val status: FetchStatus,
  /** Saves called and not settled yet, a running one included. */
  val saves: Int = 0,
  val writingFetched: Fetched<T>? = null,
  /** Whether the write in progress stores a save's answer. */
  val writingSave: Boolean = false,
  val wrote: Wrote<T>? = null,
  /** Set once the store checked the keep rule of the write in progress. */
  val writingLanded: AtomicBoolean? = null,
) {
  fun releaseSnapshot(): Progress<T> =
    if (wrote?.read == true)
      Progress(status, saves, writingFetched, writingSave, wrote.released(), writingLanded)
    else this

  fun counting(by: Int): Progress<T> =
    Progress(status, saves + by, writingFetched, writingSave, wrote, writingLanded)

  /** The time of the write in progress, or null when none runs. */
  val writingAt: Instant?
    get() = writingFetched?.fetchedAt

  /** Whether a successful fetch writes now, as [writingFetched] describes. */
  val writing: Boolean
    get() = writingFetched != null

  /**
   * Whether [value] was fetched before the write in progress began, like one a lagging read
   * delivers late, so it cannot be that write's value. It compares whole milliseconds, since a
   * durable store, like a SQLite row, can keep the write's own time only to the millisecond.
   */
  fun predates(value: Fetched<*>?): Boolean {
    val at = writingAt
    val fetchedAt = value?.fetchedAt
    return at != null &&
      fetchedAt != null &&
      fetchedAt.toEpochMilliseconds() < at.toEpochMilliseconds()
  }

  /**
   * Whether [value] is the one the write in progress stores: the same flag, and the same time to
   * the millisecond, since a durable store can keep the time only that far. Once the store checked
   * the write's keep rule, that is enough, since the store's value may differ from the written one,
   * like an optimistic store's with changes on top or a store that rounds the value. Before that,
   * the value must be the written one too, so an older value with the same time does not count.
   */
  fun isWriteOf(value: Fetched<*>?): Boolean {
    val written = writingFetched ?: return false
    val writtenAt = written.fetchedAt ?: return false
    if (
      value == null ||
        value.invalidated != written.invalidated ||
        value.fetchedAt?.toEpochMilliseconds() != writtenAt.toEpochMilliseconds()
    ) {
      return false
    }
    return writingLanded?.load() == true || value.value == written.value
  }
}

/**
 * A fetch's write, settled. [snapshot] is what the store showed right after it, and [unconfirmed]
 * whether it showed changes the server has not confirmed, when [read] is true, as
 * [RealDataQuery.settleWrite] describes. [id] stays the same in a [released] copy, so a collector
 * lines up with each write once.
 */
internal class Wrote<T>(
  val snapshot: Fetched<T>?,
  val unconfirmed: Boolean,
  val read: Boolean,
  val id: Any = Any(),
) {
  /** This record without its snapshot, so a collector that lines up with it reads the store. */
  fun released(): Wrote<T> =
    if (read) {
      Wrote(null, unconfirmed = false, read = false, id)
    } else {
      this
    }
}

/** What one collector of [DataQuery.stateAutoFetch] or [DataQuery.state] reacts to. */
private sealed interface StateEvent<out T> {
  /**
   * A value from the collector's read number [read] of the store, and whether it shows changes the
   * server has not confirmed.
   */
  class Value<T>(val value: Fetched<T>?, val unconfirmed: Boolean, val read: Int) : StateEvent<T>

  /** The query's progress changed. The collector reads the newest. */
  data object Progressed : StateEvent<Nothing>

  /** The collector's first check settled. */
  data object Checked : StateEvent<Nothing>
}

/** [DataQuery.status] as a view of a query's progress, so the two never disagree. */
@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
internal class StatusView(private val progress: StateFlow<Progress<*>>) : StateFlow<FetchStatus> {
  override val value: FetchStatus
    get() = progress.value.status

  override val replayCache: List<FetchStatus>
    get() = listOf(value)

  override suspend fun collect(collector: FlowCollector<FetchStatus>): Nothing {
    progress.map { it.status }.distinctUntilChanged().collect(collector)
    // State flows never complete, so neither does this view
    awaitCancellation()
  }
}

/** Whether [a] and [b] are both absent, or have the same fetch time, whatever their flags. */
private fun sameTime(a: Fetched<*>?, b: Fetched<*>?): Boolean =
  if (a == null || b == null) {
    a == null && b == null
  } else {
    a.fetchedAt == b.fetchedAt
  }
