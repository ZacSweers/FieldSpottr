// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.impl

import dev.zacsweers.fieldspottr.data.core.DelicateDataLayerApi
import dev.zacsweers.fieldspottr.data.core.FetchStatus
import dev.zacsweers.fieldspottr.data.core.Fetched
import dev.zacsweers.fieldspottr.data.core.KeyedDataQueries
import dev.zacsweers.fieldspottr.data.core.NonJoiningAdmission
import dev.zacsweers.fieldspottr.data.core.Operation
import dev.zacsweers.fieldspottr.data.core.QueryState
import dev.zacsweers.fieldspottr.data.core.SaveScope
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.concurrent.atomics.update
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.PersistentSet
import kotlinx.collections.immutable.persistentHashMapOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

/** How many keys still hold a query. For tests, which can't see eviction any other way. */
internal val KeyedDataQueries<*, *>.keysHeld: Int
  get() = (this as RealKeyedDataQueries<*, *>).keysHeld

/** How many keys have a hold-off record. For tests, which can't see the records any other way. */
internal val KeyedDataQueries<*, *>.holdOffsHeld: Int
  get() = (this as RealKeyedDataQueries<*, *>).holdOffsHeld

/** How many keys the newest invalidateAll() remembers. For tests, which can't see the set. */
internal val KeyedDataQueries<*, *>.keysRemembered: Int
  get() = (this as RealKeyedDataQueries<*, *>).keysRemembered

/** How many keys owe a stale mark that failed. For tests, which can't see the set. */
internal val KeyedDataQueries<*, *>.keysOwingMarks: Int
  get() = (this as RealKeyedDataQueries<*, *>).keysOwingMarks

/**
 * What a key's query gets from its set, beside the holds on its entry: the hold-off record, and the
 * stale mark rule of [KeyedDataQueries.invalidateAll] and of a failed stale mark. Both outlive the
 * query.
 */
internal class KeyContext(
  val holds: QueryHolds,
  val holdOff: FetchHoldOff,
  val staleMark: StaleMark,
)

/**
 * The newest [KeyedDataQueries.invalidateAll] call: its clock time [at], its [ticket], and the keys
 * that have written a fetch started after it that the time rule alone would still read as stale.
 * The mark no longer covers those keys.
 */
private class AllInvalidated<K : Any>(
  val at: Instant,
  val ticket: Long,
  val refreshed: PersistentSet<K>,
)

/**
 * [KeyedDataQueries] that builds each key's query with [build] on first use and drops it once no
 * caller and no unfinished work holds it, as [KeyEntry] describes. [build] gets the holds the query
 * takes on its entry, and records this set keeps for the key across queries. [clock] times
 * [invalidateAll] calls, and [onInvalidateAll] hears each one first, for a store set that must mark
 * keys with no query.
 */
@OptIn(ExperimentalAtomicApi::class, DelicateDataLayerApi::class)
internal class RealKeyedDataQueries<K : Any, T>(
  private val clock: Clock,
  private val onInvalidateAll: (() -> Unit)? = null,
  private val build: (key: K, context: KeyContext) -> RealDataQuery<T>,
) : KeyedDataQueries<K, T> {
  private val entries = AtomicReference(persistentHashMapOf<K, KeyEntry<T>>())
  // A rebuilt query must still respect the last failure's retry window or decline.
  private val holdOffs = AtomicReference(HoldOffs<K>())
  private val allInvalidated = AtomicReference<AllInvalidated<K>?>(null)
  // Orders invalidateAll() calls and fetch starts across keys, since clock times can tie
  private val tickets = AtomicLong(0)
  // A failed invalidation still forces a fetch if the key's query is rebuilt.
  private val marksOwed = AtomicReference(persistentSetOf<K>())

  val keysHeld: Int
    get() = entries.load().size

  /** How many keys have a hold-off record. For tests, which check that spent records go. */
  val holdOffsHeld: Int
    get() = holdOffs.load().size

  /** How many keys the newest invalidateAll() remembers. For tests, which check the set's bound. */
  val keysRemembered: Int
    get() = allInvalidated.load()?.refreshed?.size ?: 0

  /** How many keys owe a stale mark that failed. For tests, which check the set's bound. */
  val keysOwingMarks: Int
    get() = marksOwed.load().size

  override fun state(key: K): Flow<QueryState<T>> = heldFlow(key) { it.state }

  override fun stateAutoFetch(key: K): Flow<QueryState<T>> = heldFlow(key) { it.stateAutoFetch }

  override fun data(key: K): Flow<Fetched<T>?> = heldFlow(key) { it.data }

  override fun status(key: K): Flow<FetchStatus> = heldFlow(key) { it.status }

  override fun requestFetch(key: K, force: Boolean): Operation =
    command(key) { it.requestFetch(force) }

  override fun invalidate(key: K): Operation = command(key) { it.invalidate() }

  override fun save(
    key: K,
    admission: NonJoiningAdmission,
    afterSave: (suspend () -> Unit)?,
    write: suspend SaveScope<T>.() -> T,
  ): Operation = command(key) { it.save(admission, afterSave, write) }

  /** Collects the flow [select] picks from [key]'s query, holding its entry while collected. */
  private fun <R> heldFlow(key: K, select: (RealDataQuery<T>) -> Flow<R>): Flow<R> = flow {
    val entry = acquire(key)
    try {
      emitAll(select(entry.query))
    } finally {
      entry.release()
    }
  }

  /** Starts [start] on [key]'s query, holding its entry until the operation settles. */
  private inline fun command(key: K, start: (RealDataQuery<T>) -> Operation): Operation {
    val entry = acquire(key)
    try {
      return start(entry.query).also(entry::holdUntilSettled)
    } finally {
      entry.release()
    }
  }

  /**
   * Records the call before it lists the keys in use, so a key whose query is built or dropped
   * meanwhile is covered either way.
   */
  override fun invalidateAll(): Operation {
    // Before the record's time. A commit that read the store set's mark before this call had
    // finished its send by that time, so the time rule reads its answer as stale. A commit that
    // reads the mark after this call writes its answer stale itself.
    onInvalidateAll?.invoke()
    markAllStale()
    return invalidate(entries.load().keys)
  }

  /**
   * Records an invalidateAll() call in [allInvalidated], which makes every key's data stale until a
   * later fetch, as [KeyStaleMark] describes. A new record forgets which keys fetched since the
   * last call. The record with the higher ticket wins, so an older call on another thread that
   * stores last never undoes a newer one.
   */
  private fun markAllStale() {
    val ticket = tickets.incrementAndFetch()
    val record = AllInvalidated<K>(clock.now(), ticket, persistentSetOf())
    allInvalidated.update { current ->
      if (current != null && current.ticket > ticket) {
        current
      } else {
        record
      }
    }
  }

  override fun requestFetchAll(force: Boolean): Operation = requestFetch(entries.load().keys, force)

  /** The entry for [key], held until [KeyEntry.release]. Builds it on first use. */
  private fun acquire(key: K): KeyEntry<T> {
    while (true) {
      val current = entries.load()
      val entry = current[key]
      if (entry == null) {
        // The new entry already holds this caller's reference. A losing copy starts no work.
        val created =
          KeyEntry(
            build = { holds ->
              val context = KeyContext(holds, KeyHoldOff(key), KeyStaleMark(key))
              build(key, context)
            },
            onDropped = { remove(key, it) },
          )
        if (entries.compareAndSet(current, current.putting(key, created))) {
          return created
        }
      } else if (entry.tryAcquire()) {
        return entry
      } else {
        // The last holder released the key before this caller could acquire it.
        remove(key, entry)
      }
    }
  }

  /**
   * [key]'s view of [allInvalidated]. Until a fetch that started after the newest call writes, the
   * key's data counts as stale when it was fetched at or before the call's time, or when that time
   * is ahead of the clock, since a clock set back can't order the two. Before the first call,
   * fetches take no tickets and the set tracks nothing.
   *
   * A fetch that started after the call can write a value that this time rule still reads as stale,
   * which only a clock set back or a tie can cause. The set then remembers the key, and from then
   * on freshness alone judges its data. So the set remembers no keys while the clock moves forward.
   *
   * The set remembers at most [MAX_REMEMBERED_KEYS] keys. When a new one would pass that cap, it
   * forgets the key remembered longest ago, and the time rule applies to that key again. So its
   * data counts as stale and its next check fetches once more. The cap costs an extra fetch, never
   * stale data shown as fresh.
   *
   * A failed stale mark puts the key in [marksOwed], and its data counts as stale until its query
   * writes. The set keeps at most [MAX_OWED_MARKS] such keys. When a new one would pass that cap,
   * it records an invalidateAll() call before it forgets them, so every key's data counts as stale
   * in their place. That cap costs fetches. As with invalidateAll(), data fetched before a clock
   * set back can still read as fresh.
   */
  private inner class KeyStaleMark(private val key: K) : StaleMark {
    override fun fetchStarted(): Long =
      if (allInvalidated.load() == null) {
        0
      } else {
        tickets.incrementAndFetch()
      }

    override fun fetchWritten(started: Long, fetchedAt: Instant, now: Instant) {
      marksOwed.update { it.removing(key) }
      allInvalidated.update { current ->
        val remembers =
          current != null &&
            started > current.ticket &&
            key !in current.refreshed &&
            byTime(current, fetchedAt, now)
        if (remembers) {
          var refreshed = current.refreshed.adding(key)
          // Insertion ordered, so the first is the key remembered longest ago
          if (refreshed.size > MAX_REMEMBERED_KEYS) {
            refreshed = refreshed.removing(refreshed.first())
          }
          AllInvalidated(current.at, current.ticket, refreshed)
        } else {
          current
        }
      }
    }

    override fun markFailed() {
      marksOwed.update { owed ->
        val next = owed.adding(key)
        if (next.size > MAX_OWED_MARKS) {
          // Recorded before the keys go, so none of them reads as fresh in between. An update that
          // runs again records again, which only costs fetches.
          markAllStale()
          persistentSetOf()
        } else {
          next
        }
      }
    }

    override fun isStale(fetchedAt: Instant, now: Instant): Boolean {
      if (key in marksOwed.load()) {
        return true
      }
      val current = allInvalidated.load() ?: return false
      if (key in current.refreshed) {
        return false
      }
      return byTime(current, fetchedAt, now)
    }

    /** The time rule alone: fetched at or before the call, or the call ahead of the clock. */
    private fun byTime(current: AllInvalidated<K>, fetchedAt: Instant, now: Instant): Boolean =
      fetchedAt <= current.at || current.at > now
  }

  private fun remove(key: K, entry: KeyEntry<T>) {
    entries.update {
      if (it[key] === entry) {
        it.removing(key)
      } else {
        it
      }
    }
  }

  /**
   * [key]'s hold-off record in [holdOffs]. A cleared record leaves the map. Every [load] or [store]
   * also drops the expired records of all keys, so keys that fail and are never fetched again don't
   * stay for the life of the process.
   *
   * Only [key]'s own record also goes when a clock set back makes it spent. A record that another
   * key stored while a slow policy ran must survive the sweep. Declined records are never spent, so
   * [HoldOffs] keeps at most [MAX_DECLINED_HOLD_OFFS] of them.
   */
  private inner class KeyHoldOff(private val key: K) : FetchHoldOff() {
    override fun load(now: Instant): HoldOff? {
      holdOffs.update { current ->
        val fresh = current.withoutSpent(now)
        if (fresh[key]?.isSpent(now) == true) {
          fresh.storing(key, null)
        } else {
          fresh
        }
      }
      return holdOffs.load()[key]
    }

    override fun peek(): HoldOff? = holdOffs.load()[key]

    override fun store(next: HoldOff?, now: Instant) {
      holdOffs.update { it.withoutSpent(now).storing(key, next) }
    }
  }
}

/**
 * A keyed set's hold-off records. [windows] holds the records with a window, which time prunes.
 * [declined] holds the records whose policy declined, oldest decline first. A key is in at most one
 * of the two maps.
 *
 * Time never prunes the declined records, so a new one past [MAX_DECLINED_HOLD_OFFS] drops the one
 * declined longest ago. That key's next check fetches on its own once more, and a failure it then
 * declines records it again.
 */
private class HoldOffs<K>(
  val windows: PersistentMap<K, HoldOff> = persistentHashMapOf(),
  val declined: PersistentMap<K, HoldOff> = persistentMapOf(),
  // A removal may leave an earlier bound. The next sweep recalculates it once.
  private val earliestExpiry: Instant = Instant.DISTANT_FUTURE,
) {
  val size: Int
    get() = windows.size + declined.size

  operator fun get(key: K): HoldOff? = windows[key] ?: declined[key]

  /** These records with [key]'s replaced by [next], or cleared when null. */
  fun storing(key: K, next: HoldOff?): HoldOffs<K> {
    val windows = windows.removing(key)
    // Removed first, so a key declined again moves to the end
    var declined = declined.removing(key)
    return when {
      next == null -> HoldOffs(windows, declined, earliestExpiry)
      next.declined -> {
        declined = declined.putting(key, next)
        if (declined.size > MAX_DECLINED_HOLD_OFFS) {
          declined = declined.removing(declined.keys.first())
        }
        HoldOffs(windows, declined, earliestExpiry)
      }
      else ->
        HoldOffs(
          windows.putting(key, next),
          declined,
          minOf(earliestExpiry, next.until + next.keep),
        )
    }
  }

  /**
   * These records without the expired windows. It skips the clock set back rule of
   * [HoldOff.isSpent], so a record that another key stored while a slow policy ran survives.
   */
  fun withoutSpent(now: Instant): HoldOffs<K> {
    if (now <= earliestExpiry || windows.isEmpty()) {
      return this
    }
    val kept = windows.builder().apply { values.removeAll { now - it.until > it.keep } }.build()
    return HoldOffs(
      kept,
      declined,
      kept.values.minOfOrNull { it.until + it.keep } ?: Instant.DISTANT_FUTURE,
    )
  }
}

/** The most declined hold-off records a keyed set keeps, as [HoldOffs] describes. */
internal const val MAX_DECLINED_HOLD_OFFS = 1024

/**
 * The most keys an [KeyedDataQueries.invalidateAll] record remembers as fetched after it, as the
 * set's stale mark describes. A key it forgets counts as stale again.
 */
internal const val MAX_REMEMBERED_KEYS = 1024

/**
 * The most keys a keyed set remembers as owing a stale mark that failed, as its stale mark
 * describes. Past it, every key's data counts as stale.
 */
internal const val MAX_OWED_MARKS = 1024

/**
 * A key's query and what holds it: each caller from acquire to release, the query's watcher while
 * it runs, and each operation started until its command finishes, automatic checks and cancelled
 * commands included. The last release drops the entry, so a key's next query never runs beside
 * unfinished work from the last one, and nothing has to look for idle entries later.
 */
@OptIn(ExperimentalAtomicApi::class)
private class KeyEntry<T>(
  build: (QueryHolds) -> RealDataQuery<T>,
  private val onDropped: (KeyEntry<T>) -> Unit,
) : QueryHolds {
  // The creator owns the first hold. Once the count reaches zero the entry can't be revived.
  private val holds = AtomicInt(1)
  val query = build(this)

  override fun tryAcquire(): Boolean {
    while (true) {
      val count = holds.load()
      if (count == 0) {
        return false
      }
      if (holds.compareAndSet(count, count + 1)) {
        return true
      }
    }
  }

  /**
   * Holds the entry until [operation]'s command finishes, cancelled or not. Only called while a
   * caller holds the entry, so it never revives a dropped one.
   */
  override fun holdUntilSettled(operation: Operation) {
    holds.update { it + 1 }
    operation.invokeOnSettled(::release)
  }

  /** Lets go of one hold, and drops the entry when it was the last. */
  override fun release() {
    if (holds.decrementAndFetch() == 0) {
      onDropped(this)
    }
  }
}
