// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.impl

import dev.zacsweers.fieldspottr.data.core.EntryId
import dev.zacsweers.fieldspottr.data.core.Fetched
import dev.zacsweers.fieldspottr.data.core.KeyedMutation
import dev.zacsweers.fieldspottr.data.core.OutboxEntry
import dev.zacsweers.fieldspottr.data.core.OutboxStatus
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Instant
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentHashMapOf
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.Job

/**
 * How long a record or a known change that left Pending stays when nothing proves it can go, like a
 * key that's never fetched again or a row the shared list never showed. The record exists for a
 * fetch that started before the send and lands after it, and both exist for a list that lags the
 * store. A fetch or a list running this late is far past any network timeout.
 */
internal val RECORD_LIFETIME = 10.minutes

/**
 * What the set last did or learned of a change, as the table of [RealOptimisticQueryStores] lists.
 */
internal enum class MutationStatus(val shows: Boolean) {
  Pending(shows = true),
  HandedOff(shows = true),
  Sent(shows = true),
  Failed(shows = false),
  Dropped(shows = false),
}

/**
 * What the set knows of one change. [settled] is the state it last learned, or null when only
 * provisional marks hold the entry and the list decides once they go. [marks] are the provisional
 * marks of [RealOptimisticQueryStores.retry] and [RealOptimisticQueryStores.discard] calls still
 * running, newest last. Each call removes only its own mark.
 *
 * [payload]'s key names the slice that holds the entry, [shown] says the list has shown its row,
 * and [since], when it left Pending, starts its expiry.
 *
 * The entry keeps no handle, since the outbox and the watcher in [RealOptimisticQueryStores.mutate]
 * follow the row. A slice compares entries by identity, so the set replaces an entry only when what
 * it knows of the change changes.
 */
internal class KnownMutation<K, M>(
  val settled: MutationStatus?,
  val payload: KeyedMutation<K, M>,
  val shown: Boolean = false,
  val since: Instant? = null,
  val marks: PersistentList<MutationMark> = persistentListOf(),
  val expiry: Job? = null,
) {
  /**
   * The state that decides the view: a discard's mark, else a retry's, else the settled state. A
   * discard outranks a retry made after it, since the retry can't bring a discarded row back. If
   * the discard fails, the retry's mark decides, and the change shows while its row sends.
   */
  val kind: MutationStatus?
    get() =
      if (marks.any { it.kind == MutationStatus.Dropped }) {
        MutationStatus.Dropped
      } else {
        marks.lastOrNull()?.kind ?: settled
      }

  fun copy(
    settled: MutationStatus? = this.settled,
    payload: KeyedMutation<K, M> = this.payload,
    shown: Boolean = this.shown,
    since: Instant? = this.since,
    marks: PersistentList<MutationMark> = this.marks,
    expiry: Job? = this.expiry,
  ): KnownMutation<K, M> = KnownMutation(settled, payload, shown, since, marks, expiry)

  // A pending insert or a sent row awaiting commit can take longer than the retention period.
  fun isExpired(now: Instant): Boolean =
    marks.isEmpty() &&
      settled != MutationStatus.Pending &&
      settled != MutationStatus.Sent &&
      since != null &&
      now - since >= RECORD_LIFETIME

  /**
   * Whether no mark holds this change and the list agrees with its settled state, by the forget
   * rules of the [RealOptimisticQueryStores] table, without expiry. [row] is the change's row in
   * the list, and [passed] says the list showed the row and lacks it now.
   */
  fun listAgrees(row: OutboxEntry<KeyedMutation<K, M>>?, passed: Boolean): Boolean =
    marks.isEmpty() &&
      when (settled) {
        null -> true
        MutationStatus.Pending -> false
        MutationStatus.HandedOff -> row != null || passed
        MutationStatus.Sent,
        MutationStatus.Dropped -> passed
        MutationStatus.Failed -> row?.status is OutboxStatus.Failed || passed
      }
}

/**
 * A provisional mark of one [RealOptimisticQueryStores.retry] or
 * [RealOptimisticQueryStores.discard] call. It compares by identity.
 */
internal class MutationMark(val kind: MutationStatus)

/**
 * What one key's view reads of an [OptimisticState]: the key's [rows] in the list, the [known]
 * changes of the key in the order the set learned of them, and the key's records in commit order.
 */
internal class KeySlice<K, T, M>(
  val rows: List<OutboxEntry<KeyedMutation<K, M>>> = emptyList(),
  val known: PersistentMap<EntryId, KnownMutation<K, M>> = persistentMapOf(),
  val committed: PersistentList<CommittedMutation<K, T, M>> = persistentListOf(),
) {
  val isEmpty: Boolean
    get() = rows.isEmpty() && known.isEmpty() && committed.isEmpty()

  fun copy(
    rows: List<OutboxEntry<KeyedMutation<K, M>>> = this.rows,
    known: PersistentMap<EntryId, KnownMutation<K, M>> = this.known,
    committed: PersistentList<CommittedMutation<K, T, M>> = this.committed,
  ): KeySlice<K, T, M> = KeySlice(rows, known, committed)

  /**
   * Whether [other] gives every overlay the same value: equal rows, and the same entry and record
   * instances in the same order. Entries and records never change in place.
   */
  fun sameAs(other: KeySlice<K, T, M>): Boolean {
    if (rows != other.rows || known.size != other.known.size || committed != other.committed) {
      return false
    }
    val others = other.known.entries.iterator()
    for ((change, entry) in known) {
      val next = others.next()
      if (change != next.key || entry !== next.value) {
        return false
      }
    }
    return true
  }
}

/**
 * Everything a view reads besides the truth, as one value, so each move between states is one
 * update and no view sees half of it. A plain class, so a state flow compares it by identity and
 * never walks the lists.
 *
 * Each key with rows, known changes or records has a [KeySlice] that holds its part of [rows],
 * [known] and [committed], and a key's view reads only its slice. An update keeps the old slice
 * instance of a key when the new one is [KeySlice.sameAs] it. So a change on one key costs the
 * views of other keys one identity check.
 *
 * @property rows the store's rows as the shared subscription last read them, oldest first, or null
 *   while that subscription has no list.
 * @property listed the row ids in [rows], with their rows.
 * @property watching whether the shared subscription runs, from before its first store read until
 *   it stops.
 * @property known what the set knows of each change it touched, in the order it learned of them.
 * @property committed sent changes in commit order. The order comes from [persistentMapOf], which
 *   keeps insertion order, so this map must never be a hash map.
 * @property reported the changes whose [RealOptimisticQueryStores.apply] threw and was reported,
 *   each with whether the list has shown its row since.
 */
internal class OptimisticState<K, T, M>(
  val rows: List<OutboxEntry<KeyedMutation<K, M>>>? = null,
  val listed: Map<EntryId, OutboxEntry<KeyedMutation<K, M>>> = emptyMap(),
  val watching: Boolean = false,
  val known: PersistentMap<EntryId, KnownMutation<K, M>> = persistentMapOf(),
  val committed: PersistentMap<EntryId, CommittedMutation<K, T, M>> = persistentMapOf(),
  val reported: PersistentMap<EntryId, Boolean> = persistentHashMapOf(),
  private val slices: PersistentMap<K, KeySlice<K, T, M>> = persistentHashMapOf(),
) {
  /** This state with another [watching] flag or [reported] map. No slice holds either. */
  fun copy(
    watching: Boolean = this.watching,
    reported: PersistentMap<EntryId, Boolean> = this.reported,
  ): OptimisticState<K, T, M> =
    OptimisticState(rows, listed, watching, known, committed, reported, slices)

  /** [key]'s slice, or null when the set has no rows, known changes or records for it. */
  fun slice(key: K): KeySlice<K, T, M>? = slices[key]

  /**
   * The slices with [slice] as [key]'s, or without one for [key] when [slice] is empty. A slice
   * that's [KeySlice.sameAs] the current one keeps the current instance.
   */
  private fun slicesWith(key: K, slice: KeySlice<K, T, M>): PersistentMap<K, KeySlice<K, T, M>> {
    val old = slices[key]
    return when {
      slice.isEmpty -> slices.removing(key)
      old != null && old.sameAs(slice) -> slices
      else -> slices.putting(key, slice)
    }
  }

  /**
   * This state with the values given, and every key's slice built again from them. It walks every
   * key, so it serves the updates that can touch many, like a new list.
   */
  private fun rebuilt(
    rows: List<OutboxEntry<KeyedMutation<K, M>>>? = this.rows,
    listed: Map<EntryId, OutboxEntry<KeyedMutation<K, M>>> = this.listed,
    watching: Boolean = this.watching,
    known: PersistentMap<EntryId, KnownMutation<K, M>> = this.known,
    committed: PersistentMap<EntryId, CommittedMutation<K, T, M>> = this.committed,
    reported: PersistentMap<EntryId, Boolean> = this.reported,
  ): OptimisticState<K, T, M> {
    val rowsByKey = rows.orEmpty().groupBy { it.payload.key }
    val knownByKey = HashMap<K, PersistentMap.Builder<EntryId, KnownMutation<K, M>>>()
    for ((change, entry) in known) {
      val entries =
        knownByKey.getOrPut(entry.payload.key) {
          persistentMapOf<EntryId, KnownMutation<K, M>>().builder()
        }
      entries[change] = entry
    }
    val recordsByKey = HashMap<K, PersistentList.Builder<CommittedMutation<K, T, M>>>()
    for (record in committed.values) {
      val records =
        recordsByKey.getOrPut(record.key) {
          persistentListOf<CommittedMutation<K, T, M>>().builder()
        }
      records += record
    }
    val next = persistentHashMapOf<K, KeySlice<K, T, M>>().builder()
    for (key in rowsByKey.keys + knownByKey.keys + recordsByKey.keys) {
      val slice =
        KeySlice(
          rowsByKey[key].orEmpty(),
          knownByKey[key]?.build() ?: persistentMapOf(),
          recordsByKey[key]?.build() ?: persistentListOf(),
        )
      next[key] = slices[key]?.takeIf { it.sameAs(slice) } ?: slice
    }
    return OptimisticState(rows, listed, watching, known, committed, reported, next.build())
  }

  /**
   * This state with each of [key]'s records replaced by what [transform] returns for it, or removed
   * when that's null. Other keys' records and slices stay.
   */
  fun updatingRecords(
    key: K,
    transform: (CommittedMutation<K, T, M>) -> CommittedMutation<K, T, M>?,
  ): OptimisticState<K, T, M> {
    val current = slices[key] ?: return this
    if (current.committed.isEmpty()) {
      return this
    }
    var records = committed
    val own =
      current.committed
        .mapNotNull { record ->
          val updated = transform(record)
          records =
            if (updated == null) {
              records.removing(record.change)
            } else {
              records.putting(record.change, updated)
            }
          updated
        }
        .toPersistentList()
    val slice = current.copy(committed = own)
    return OptimisticState(rows, listed, watching, known, records, reported, slicesWith(key, slice))
  }

  /** Whether the set still holds [change] in some form, or the list shows its row. */
  fun remembers(change: EntryId): Boolean =
    change in known || change in listed || change in committed

  /** This state with [entry] as what the set knows of [change], in its key's slice too. */
  fun knowing(change: EntryId, entry: KnownMutation<K, M>): OptimisticState<K, T, M> {
    val key = entry.payload.key
    val slice = slices[key] ?: KeySlice()
    return OptimisticState(
      rows,
      listed,
      watching,
      known.putting(change, entry),
      committed,
      reported,
      slicesWith(key, slice.copy(known = slice.known.putting(change, entry))),
    )
  }

  /** This state without what the set knows of [change], in its key's slice too. */
  private fun unknowing(change: EntryId): OptimisticState<K, T, M> {
    val entry = known[change] ?: return this
    val key = entry.payload.key
    val slice = slices[key] ?: KeySlice()
    return OptimisticState(
      rows,
      listed,
      watching,
      known.removing(change),
      committed,
      reported,
      slicesWith(key, slice.copy(known = slice.known.removing(change))),
    )
  }

  /**
   * A retry or discard can mark a known change or a listed row. A sent row or a commit record
   * already reflects the server's decision, even if the list lags. A retry can't mark a change that
   * settled Dropped, since that's final. While a discard still runs, the retry's mark goes on, and
   * [KnownMutation.kind] keeps the change hidden.
   */
  fun marking(change: EntryId, mark: MutationMark): OptimisticState<K, T, M> {
    if (change in committed || listed[change]?.status == OutboxStatus.Sent) {
      return this
    }
    val entry =
      known[change]
        ?: KnownMutation(
          settled = null,
          payload = (listed[change] ?: return this).payload,
          shown = true,
        )
    if (mark.kind == MutationStatus.Pending && entry.settled == MutationStatus.Dropped) {
      return this
    }
    return knowing(change, entry.copy(marks = entry.marks.adding(mark)))
  }

  /** This state without [mark] on [change]. */
  fun unmarking(change: EntryId, mark: MutationMark?): OptimisticState<K, T, M> {
    val entry = known[change] ?: return this
    if (mark == null || mark !in entry.marks) {
      return this
    }
    return knowing(change, entry.copy(marks = entry.marks.removing(mark))).normalized(change)
  }

  /**
   * This state with [change] settled in [kind] at [now], without [mark]. Dropped is final, and
   * settling Dropped removes every mark, since no call can bring a discarded row back. [timer] is
   * the expiry timer of a HandedOff change.
   */
  fun settling(
    change: EntryId,
    kind: MutationStatus,
    now: Instant,
    timer: Job?,
    mark: MutationMark?,
  ): OptimisticState<K, T, M> {
    val entry = known[change] ?: return this
    val settled =
      if (entry.settled == MutationStatus.Dropped) {
        MutationStatus.Dropped
      } else {
        kind
      }
    val marks =
      when {
        settled == MutationStatus.Dropped -> persistentListOf()
        mark != null -> entry.marks.removing(mark)
        else -> entry.marks
      }
    val next =
      entry.copy(
        settled = settled,
        // Each settle restarts the expiry, also into the same kind, so the lazy check and a
        // HandedOff timer count from the same moment. An outcome that Dropped ignores doesn't.
        since =
          if (entry.settled == MutationStatus.Dropped && kind != MutationStatus.Dropped) {
            entry.since
          } else {
            now
          },
        marks = marks,
        expiry =
          if (settled == MutationStatus.HandedOff) {
            timer ?: entry.expiry
          } else {
            null
          },
      )
    return knowing(change, next).normalized(change)
  }

  /**
   * This state with [change] settled Dropped at [now], whatever the set knew of it. The set forgets
   * it at once when the list already dropped its row, since no later call may check that.
   */
  fun dropping(
    change: EntryId,
    payload: KeyedMutation<K, M>,
    now: Instant,
  ): OptimisticState<K, T, M> {
    val entry = known[change]
    return knowing(
        change,
        KnownMutation(
          MutationStatus.Dropped,
          entry?.payload ?: payload,
          shown = entry?.shown ?: (change in listed),
          since = now,
        ),
      )
      .normalized(change)
  }

  /** This state once [change]'s expiry ran out: the list decides it once no mark holds it. */
  fun expiring(change: EntryId): OptimisticState<K, T, M> {
    val entry = known[change] ?: return this
    if (entry.marks.isEmpty()) {
      return forgetting(change)
    }
    return knowing(change, entry.copy(settled = null, expiry = null))
  }

  /**
   * This state with [change] forgotten if no mark holds it and the current list already agrees with
   * its settled state, by the forget rules of the [RealOptimisticQueryStores] table.
   */
  fun normalized(change: EntryId): OptimisticState<K, T, M> {
    val entry = known[change] ?: return this
    val row = listed[change]
    val passed = rows != null && entry.shown && row == null
    return if (entry.listAgrees(row, passed)) {
      forgetting(change)
    } else {
      this
    }
  }

  /**
   * This state without what the set knows of [change], and without its reported failure when no
   * other form of it remains.
   */
  fun forgetting(change: EntryId): OptimisticState<K, T, M> {
    if (change !in known) {
      return this
    }
    val next = unknowing(change)
    return next.copy(reported = next.trimmedReports(listOf(change)))
  }

  /** [reported] without [changes] that no form holds anymore and the list doesn't show. */
  private fun trimmedReports(changes: Collection<EntryId>): PersistentMap<EntryId, Boolean> {
    var result = reported
    for (change in changes) {
      if (change in result && !remembers(change)) {
        result = result.removing(change)
      }
    }
    return result
  }

  /**
   * This state with [list] as the rows. Each known change and record notes whether [list] shows its
   * row, and goes when the rule of the [RealOptimisticQueryStores] table says the list has caught
   * up with it, or expired at [now]. A reported failure goes once its change left every form after
   * the list showed it.
   */
  fun withRows(
    list: List<OutboxEntry<KeyedMutation<K, M>>>,
    now: Instant,
  ): OptimisticState<K, T, M> {
    val listed = list.associateBy { it.id }
    var known = known
    for ((change, entry) in this.known) {
      val row = listed[change]
      val passed = entry.shown && row == null
      if (entry.listAgrees(row, passed) || entry.isExpired(now)) {
        known = known.removing(change)
      } else if (row != null && !entry.shown) {
        known = known.putting(change, entry.copy(shown = true))
      }
    }
    var records = committed
    for ((id, record) in committed) {
      val inList = id in listed
      val passed = record.passed || (record.shown && !inList)
      val next = record.marked(shown = record.shown || inList, passed = passed)
      if (next !== record) {
        records = records.putting(id, next)
      }
    }
    var reported = reported
    for ((change, shown) in this.reported) {
      val inList = change in listed
      val held = change in known || change in records
      val heldBefore = change in this.known || change in committed
      // Gone only once it left every form now, or the list showed its row and lacks it now
      if (!inList && !held && (shown || heldBefore)) {
        reported = reported.removing(change)
      } else if (inList && !shown) {
        reported = reported.putting(change, true)
      }
    }
    return rebuilt(
      rows = list,
      listed = listed,
      known = known,
      committed = records,
      reported = reported,
    )
  }

  /**
   * This state once the shared subscription stopped, which leaves no list to trust. What the set
   * knows, its records and its reports stay.
   */
  fun withoutRows(): OptimisticState<K, T, M> =
    rebuilt(rows = null, listed = emptyMap(), watching = false)

  /** This state with [record] added in place of what the set knew of its change. */
  fun withRecord(record: CommittedMutation<K, T, M>): OptimisticState<K, T, M> {
    val marked = record.marked(shown = record.change in listed, passed = false)
    val next = unknowing(record.change)
    val slice = next.slices[record.key] ?: KeySlice()
    // A commit that runs again after a failure replaces the record the failed one left
    val others = committed.removing(record.change)
    val ownOthers =
      if (record.change in committed) {
        slice.committed.removingAll { it.change == record.change }
      } else {
        slice.committed
      }
    return OptimisticState(
      rows,
      listed,
      watching,
      next.known,
      others.putting(record.change, marked),
      reported,
      next.slicesWith(record.key, slice.copy(committed = ownOthers.adding(marked))),
    )
  }

  /**
   * This state after a truth for [key] fetched at [fetchedAt]. It marks the records of [key] that
   * the truth confirms, and drops the records and known changes that expired at [now].
   * [settledRows] holds the changes whose rows a store read found settled while no subscription
   * ran, which counts as passed.
   */
  fun confirming(
    key: K,
    fetchedAt: Instant?,
    now: Instant,
    settledRows: Set<EntryId>?,
  ): OptimisticState<K, T, M> {
    val gone = ArrayList<EntryId>()
    var records = committed
    for ((id, record) in committed) {
      if (record.isExpired(now)) {
        records = records.removing(id)
        gone += id
      } else {
        val next =
          record.marked(
            confirmed = record.confirmed || record.confirmedBy(key, fetchedAt),
            passed = record.passed || settledRows?.contains(id) == true,
          )
        if (record !== next) {
          records = records.putting(id, next)
        }
      }
    }
    var known = known
    for ((change, entry) in this.known) {
      if (entry.isExpired(now)) {
        known = known.removing(change)
        gone += change
      }
    }
    if (known === this.known && records === committed) {
      return this
    }
    val next = rebuilt(known = known, committed = records)
    return next.copy(reported = next.trimmedReports(gone))
  }
}

/**
 * A sent change: its row id [change], what the truth held after its commit, and when the send
 * finished.
 *
 * A truth fetched after [sentAt] holds the change. On a truth fetched before, a view puts the
 * change back: [truth] itself when [replaced] says the server answered with it, else the change
 * applied again. [folded] is the value the newest overlapping fetch was written as.
 *
 * [landing] is set once the row is known to hold the change. From then on the row is right as it
 * is, even when another writer edits or removes it, as [landedIn] describes.
 *
 * Records stay small. Only the newest record on a key keeps its value and its fold, and a record of
 * a server answer keeps its answer while it's the newest answer, since a slow fetch gets it back.
 * The rest keep only the change and its send time, as [withoutValue] and [marked] decide. A record
 * goes when it expires.
 *
 * [shown] says the list showed the row, [passed] that the list has moved past it, and [confirmed]
 * that a fetch from after the send landed, which marks a server answer on record stale.
 * [answerUnknown] says the outbox couldn't decode the server's answer, so a truth with this change
 * folded in is an estimate.
 */
internal class CommittedMutation<K, T, M>(
  val change: EntryId,
  val key: K,
  val mutation: M,
  val sentAt: Instant,
  val truth: Fetched<T>?,
  val replaced: Boolean,
  val folded: FoldedValue<T>? = null,
  val hasValue: Boolean = true,
  val shown: Boolean = false,
  val passed: Boolean = false,
  val confirmed: Boolean = false,
  val answerUnknown: Boolean = false,
  val landing: Landing? = null,
) {
  private fun copy(
    truth: Fetched<T>? = this.truth,
    folded: FoldedValue<T>? = this.folded,
    hasValue: Boolean = this.hasValue,
    shown: Boolean = this.shown,
    passed: Boolean = this.passed,
    confirmed: Boolean = this.confirmed,
    landing: Landing? = this.landing,
  ): CommittedMutation<K, T, M> =
    CommittedMutation(
      change,
      key,
      mutation,
      sentAt,
      truth,
      replaced,
      folded,
      hasValue,
      shown,
      passed,
      confirmed,
      answerUnknown,
      landing,
    )

  /**
   * This record with its list and fetch marks set. Once it's passed and confirmed, it drops its
   * folds and, unless it keeps a server answer, its own value, as [withoutValue] says. Only a late
   * reader would need them. Once it's confirmed, its server answer is marked stale.
   */
  fun marked(
    shown: Boolean = this.shown,
    passed: Boolean = this.passed,
    confirmed: Boolean = this.confirmed,
  ): CommittedMutation<K, T, M> {
    val next =
      if (shown == this.shown && passed == this.passed && confirmed == this.confirmed) {
        this
      } else if (passed && confirmed) {
        copy(shown = shown, passed = true, confirmed = true).withoutValue(newerAnswer = false)
      } else {
        copy(shown = shown, passed = passed, confirmed = confirmed)
      }
    // The value that confirmed this record is newer than a server answer it keeps. So the answer is
    // only a fallback from here on, and counts as stale wherever it's put back, like by a clear
    // through the store.
    return if (confirmed && !this.confirmed) {
      next.invalidated()
    } else {
      next
    }
  }

  /** Whether a truth for [key] fetched at [fetchedAt] read the server after this send. */
  fun confirmedBy(key: K, fetchedAt: Instant?): Boolean =
    this.key == key && fetchedAt != null && fetchedAt > sentAt

  /**
   * Whether [stored] already holds this change: its commit wrote it, or the newest fetch folded it
   * in. A record that gave up its value can't tell, and a newer record answers in its place. A
   * record of an unknown answer never had a value, and only a fold tells that a truth holds it. A
   * stored null is a value, so it never matches nothing stored.
   */
  fun isHeldBy(stored: Fetched<T>?): Boolean {
    return (hasValue && (truth == null) == (stored == null) && truth?.value == stored?.value) ||
      folded?.holds(stored) == true
  }

  /**
   * This record after [next], a landing in a row with its change in it. An older landing stays when
   * the row kept its fetch time, was never fetched, or was fetched after the send, since the change
   * needs no newer one there. A late reader can still have the row of the older landing, and an
   * edit may have undone the change in it.
   */
  fun landed(next: Landing): CommittedMutation<K, T, M> {
    val keepsOlder =
      landing != null &&
        (landing.isInRowFrom(next.fetchedAt) || next.fetchedAt?.isAfterSend(sentAt) == true)
    return if (keepsOlder) {
      this
    } else {
      copy(landing = next)
    }
  }

  /**
   * Whether this change landed in the row that [read] gave, so the row is right as it is. An edit
   * keeps the row's fetch time, and a row that's gone or never fetched comes from no fetch. A row
   * with another fetch time comes from another writer's fetch, which can lack the change.
   */
  fun landedIn(read: TruthRead<T>): Boolean =
    landing != null && landing.number <= read.landings && landing.isInRowFrom(read.truth?.fetchedAt)

  /** This record with its server answer marked stale. A record without one stays as it is. */
  fun invalidated(): CommittedMutation<K, T, M> =
    if (replaced && truth != null && !truth.invalidated) {
      copy(truth = truth.copy(invalidated = true))
    } else {
      this
    }

  /**
   * This record, held by [next], a fetch's value with this change folded in, from now on. [next] no
   * longer comes from after the send, so the record is no longer confirmed.
   */
  fun alsoHeldBy(next: Fetched<T>?): CommittedMutation<K, T, M> =
    copy(folded = FoldedValue(next), confirmed = false)

  /**
   * This record without its copies of the value, once a newer commit on its key is in the store or
   * the record is passed and confirmed. It always drops its folds.
   *
   * A replaced record keeps its answer, since that's the change a view puts back, until
   * [newerAnswer] says the newer commit is a server answer too. A fetch that lacks the older answer
   * lacks the newer one as well, and a view puts the newer one back in its place.
   */
  fun withoutValue(newerAnswer: Boolean): CommittedMutation<K, T, M> {
    val keepsAnswer = !hasValue || (replaced && !newerAnswer)
    return if (keepsAnswer && folded == null) {
      this
    } else if (keepsAnswer) {
      copy(folded = null)
    } else {
      copy(truth = null, folded = null, hasValue = false)
    }
  }

  /** Whether the send is old enough at [now] that no fetch from before it still runs. */
  fun isExpired(now: Instant): Boolean = now - sentAt >= RECORD_LIFETIME
}

/**
 * The point from which a key's row is known to hold a sent change: a write that brought it
 * returned, or its commit found a row fetched after the send. [number] counts the key's landings
 * from 1. [fetchedAt] is when the row was fetched, or null when it never was.
 */
internal class Landing(val number: Int, val fetchedAt: Instant?) {
  /**
   * Whether a row that was fetched at [time] can be the landed one, maybe edited since, or comes
   * from no fetch. The fetch of another query can begin in the same millisecond, so the times must
   * be equal. A store can cut the time to whole microseconds or milliseconds, so those count too.
   */
  fun isInRowFrom(time: Instant?): Boolean =
    time == null ||
      time == fetchedAt ||
      (fetchedAt != null && (time == fetchedAt.cutTo(1_000) || time == fetchedAt.cutTo(1_000_000)))

  private fun Instant.cutTo(nanos: Int): Instant = this - (nanosecondsOfSecond % nanos).nanoseconds
}

/**
 * A key's truth as one read of the base store gave it. The read began after the key's first
 * [landings] landings, so the truth can be from before any later one.
 */
internal class TruthRead<T>(val truth: Fetched<T>?, val landings: Int)

/**
 * The value a fetch was written as, or nothing stored when the folded changes removed it. It keeps
 * the value alone, without the fetch time, and tells a stored null apart from nothing stored.
 */
internal class FoldedValue<T>(written: Fetched<T>?) {
  private val present = written != null
  private val value = written?.value

  /** Whether [stored] holds this fold's value: both present with equal values, or both absent. */
  fun holds(stored: Fetched<T>?): Boolean = (stored != null) == present && stored?.value == value
}
