// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.impl

import dev.zacsweers.fieldspottr.data.core.EntryId
import dev.zacsweers.fieldspottr.data.core.Fetched
import dev.zacsweers.fieldspottr.data.core.OutboxEntry
import dev.zacsweers.fieldspottr.data.core.OutboxStatus

/** Derive the visible value from one key's stored value and immutable slice of the outbox. */
internal class OptimisticProjection<K, T, M>(
  private val apply: (T?, M) -> T?,
  private val reportApply: (EntryId, Exception, () -> String) -> Unit,
) {
  /**
   * The truth of [read] with every sent change it may lack put back, oldest first, as [sentPlan]
   * plans it. It leaves out a change whose [apply] throws.
   */
  fun withSent(read: TruthRead<T>, sent: List<CommittedMutation<K, T, M>>): Fetched<T>? =
    project(sentPlan(read, sent, ArrayList()))

  /**
   * The plan that puts back on the truth of [read] every sent change it may lack, oldest first. It
   * adds those changes to [changes] and returns the plan over them.
   *
   * The truth holds a sent change when that change's commit or a later one wrote it, since each
   * commit carries the earlier changes, or when it was fetched after the send. Comparing values
   * tells that only until another writer edits the row. From a change's landing on,
   * [CommittedMutation.landedIn] tells it.
   *
   * Any other sent change is missing: the truth came from a fetch that read the server too early,
   * or from before a commit's write. A missing server answer holds everything sent before it, so
   * the newest one replaces the truth, and only the changes after it apply again.
   */
  private fun sentPlan(
    read: TruthRead<T>,
    sent: List<CommittedMutation<K, T, M>>,
    changes: MutableList<Planned<M>>,
  ): Plan<T, M> {
    val stored = read.truth
    // The newest record whose change the store holds. Every record up to it is in the truth.
    val held = sent.indexOfLast { it.isHeldBy(stored) }
    val missing = sent.filterIndexed { index, record ->
      index > held &&
        !record.landedIn(read) &&
        stored?.fetchedAt.let { it == null || it <= record.sentAt }
    }
    val answer = missing.indexOfLast { it.replaced && it.hasValue }
    val start =
      if (answer >= 0) {
        missing[answer].truth
      } else {
        stored
      }
    // An answer after this one gave up its value to a newer answer that has since gone, which
    // leaves its change to apply again like a send's
    for (record in missing.drop(answer + 1)) {
      changes += Planned(record.change, record.mutation, waits = !record.answerUnknown)
    }
    return Plan(start, changes)
  }

  /**
   * The plan of a key's view of [read] with its [slice]. Records come first, then the list's rows
   * in queue order. The changes the set knows that the list doesn't show yet come last, in the
   * order the set learned of them. Each change applies at most once, and the table in the KDoc of
   * [RealOptimisticQueryStores] says whether it applies.
   *
   * A listed row applies in its queue position whatever the set knows of it, so a retry or a
   * discard that teaches the set a change never moves it past a newer row.
   *
   * A known change missing from the list goes last. Its insert hasn't returned or the list lags,
   * and a line's inserts run in order, so its row comes after every row of its line the list shows.
   * A row of another line can apply in either order, which is why changes on different lines must
   * commute.
   */
  fun plan(read: TruthRead<T>, slice: KeySlice<K, T, M>?): Plan<T, M> {
    if (slice == null) {
      return Plan(read.truth, emptyList())
    }
    val changes = ArrayList<Planned<M>>()
    val plan = sentPlan(read, slice.committed, changes)
    val recorded = slice.committed.mapTo(HashSet()) { it.change }
    val listed = HashSet<EntryId>(slice.rows.size)
    for (row in slice.rows) {
      val change = row.id
      listed += change
      if (change in recorded) {
        continue
      }
      val shows = slice.known[change]?.kind?.shows ?: row.shows(read.truth)
      if (shows) {
        changes += Planned(change, row.payload.mutation)
      }
    }
    for ((change, known) in slice.known) {
      if (known.kind?.shows != true || change in recorded || change in listed) {
        continue
      }
      changes += Planned(change, known.payload.mutation)
    }
    return plan
  }

  /** The value [plan] gives: its start with each of its changes applied in order. */
  fun project(plan: Plan<T, M>): Fetched<T>? {
    var result = plan.start
    for (planned in plan.changes) {
      result = appliedOrSkipped(result, planned.mutation, planned.change)
    }
    return result
  }

  /**
   * [stored] with [mutation] applied, keeping its fetch time and invalidated flag, or never fetched
   * over nothing stored. Null when the change removes the value. Throws what [apply] throws.
   */
  fun applied(stored: Fetched<T>?, mutation: M): Fetched<T>? {
    val value = apply(stored?.value, mutation) ?: return null
    return stored?.copy(value = value) ?: Fetched(value, fetchedAt = null)
  }

  /** [applied], or [stored] as it is when [apply] throws, which [reportApply] reports. */
  private fun appliedOrSkipped(stored: Fetched<T>?, mutation: M, change: EntryId): Fetched<T>? =
    try {
      applied(stored, mutation)
    } catch (e: Exception) {
      reportApply(change, e) {
        "apply threw for change ${change.value}, so the store leaves the change out"
      }
      stored
    }

  /**
   * What a view computes its value from: the value it [start]s from and the [changes] it applies on
   * top, in order. Equal plans give equal values, since [apply] reads nothing else. The start
   * compares by identity, which is cheap and never calls two different values equal.
   */
  class Plan<T, M>(
    val start: Fetched<T>?,
    val changes: List<Planned<M>>,
  ) {
    override fun equals(other: Any?): Boolean =
      other is Plan<*, *> && start === other.start && changes == other.changes

    override fun hashCode(): Int = changes.hashCode()
  }

  /**
   * One change a [Plan] applies: its row id and its mutation. [waits] is false for a change whose
   * commit ran with an unknown answer, so the server has it and only the estimate shows it.
   */
  data class Planned<M>(val change: EntryId, val mutation: M, val waits: Boolean = true)
}

/**
 * Whether a row the set knows nothing about shows its change over [stored]: a row Queued or
 * Sending, or a Sent row that waits for its commit, unless [stored] was fetched after its send and
 * so already holds it.
 */
private fun OutboxEntry<*>.shows(stored: Fetched<*>?): Boolean =
  when (status) {
    OutboxStatus.Queued,
    OutboxStatus.Sending -> true
    OutboxStatus.Sent -> {
      val sentAt = sentAt
      !committed && (sentAt == null || stored?.fetchedAt?.isAfterSend(sentAt) != true)
    }
    else -> false
  }
