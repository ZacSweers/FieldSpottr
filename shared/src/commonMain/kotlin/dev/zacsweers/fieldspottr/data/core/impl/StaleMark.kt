// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.impl

import dev.zacsweers.fieldspottr.data.core.KeyedDataQueries
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Instant

/**
 * A staleness rule that an owner adds on top of a query's freshness, like the one
 * [KeyedDataQueries.invalidateAll] sets for every key. The query tells it when each fetch starts
 * and when one writes, so the rule can tell fetches made after the mark from those made before it.
 * The query asks it only about values that have a fetch time and are not invalidated, since the
 * others are stale anyway.
 *
 * The query also tells it when a stale mark of the store fails, like after a save whose answer was
 * lost. The rule then reads the query's data as stale until the query's next fetch or save writes,
 * so the next check still fetches. A query's commands run one at a time, so that write started
 * after the failed mark.
 */
internal interface StaleMark {
  /** Called as a fetch starts. Returns a token that [fetchWritten] gets back if it writes. */
  fun fetchStarted(): Long

  /**
   * Called once the fetch that got [started] from [fetchStarted] has written its value, fetched at
   * [fetchedAt], at [now]. A save's answer counts as a fetch here. It ends a failed mark.
   */
  fun fetchWritten(started: Long, fetchedAt: Instant, now: Instant)

  /** Called when the store failed to mark the query's data stale, as the interface describes. */
  fun markFailed()

  /** Whether data fetched at [fetchedAt] is stale at [now] under this rule alone. */
  fun isStale(fetchedAt: Instant, now: Instant): Boolean

  companion object {
    /** A rule of its own for a query outside a keyed set, which keeps only a failed mark. */
    fun inMemory(): StaleMark = InMemoryStaleMark()
  }
}

@OptIn(ExperimentalAtomicApi::class)
private class InMemoryStaleMark : StaleMark {
  // Atomic for visibility only, since commands on one key can run on different threads
  private val owed = AtomicBoolean(false)

  override fun fetchStarted(): Long = 0

  override fun fetchWritten(started: Long, fetchedAt: Instant, now: Instant) {
    owed.store(false)
  }

  override fun markFailed() {
    owed.store(true)
  }

  override fun isStale(fetchedAt: Instant, now: Instant): Boolean = owed.load()
}
