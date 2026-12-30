// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.impl

import dev.zacsweers.fieldspottr.data.core.RetryPolicy
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/**
 * How many fetches the query started on its own failed in a row, the [window] the last one opened,
 * when the next fetch may start, and whether the last failure happened while offline. [keep] is the
 * policy's longest wait, as [HoldOffWindow.keep] describes. [cause] is what the last failure it
 * counted threw, for a query built while the record still holds off, which has no status of its own
 * to show yet.
 *
 * A [declined] record is one whose policy declined the last failure. It holds off until a success
 * clears it, so its [window], [keep] and [until] mean nothing.
 */
internal class HoldOff(
  val failures: Int,
  val window: Duration,
  val keep: Duration,
  val until: Instant,
  val offline: Boolean,
  val cause: Throwable,
  val declined: Boolean = false,
) {
  /**
   * Whether this record no longer matters at [now]. That's so once its window ended more than
   * [keep] ago, and a failure after that starts the count again at 1. It's also so when [until]
   * lies further ahead of [now] than the window itself, which only a clock set back can cause. That
   * way the record never holds longer than its window.
   *
   * A keyed set thus keeps records only for keys that failed within about one window plus [keep]. A
   * [declined] record is never spent.
   */
  fun isSpent(now: Instant): Boolean = !declined && (now - until > keep || until - now > window)
}

/**
 * The hold-off after one failure: its [length], and how long after it ends the record still counts
 * the failures in a row. [keep] is the policy's longest wait, so a failure inside it moves on to
 * the policy's next wait, even after a zero wait.
 */
internal class HoldOffWindow(val length: Duration, val keep: Duration)

/**
 * When the fetches that a query starts on its own may run again after they failed. Each failure in
 * a row opens the window [holdOffWindow] gives for it, and a success clears it. Nothing retries
 * when the window ends. The next collector or reconnect does.
 *
 * When the policy declines a failure, the record holds off until a success clears it. A spent
 * record, as [HoldOff.isSpent] describes, counts as cleared, and subclasses drop such records in
 * [load] and [store].
 *
 * A query calls those two only from commands on its own key, so one call at a time. It also reads
 * the record once when it's built, for its first status. In a keyed set that read can run beside
 * the commands of another query for the key, so it goes through [peek], which changes nothing.
 * Subclasses decide where the record lives, like a keyed set's map that outlives each key's query.
 */
internal abstract class FetchHoldOff {
  /** The record that isn't spent at [now], or null. Drops a spent one. */
  protected abstract fun load(now: Instant): HoldOff?

  /** The record, spent or not, or null. Drops nothing, so any thread may call it at any time. */
  protected abstract fun peek(): HoldOff?

  /** Replaces the record with [next], or clears it when null. */
  protected abstract fun store(next: HoldOff?, now: Instant)

  /**
   * Whether a fetch the query starts on its own at [now] must wait. A failure made offline never
   * holds once the device is [online] again, so a screen that returns after a reconnect it missed
   * fetches at once. That includes a failure the policy declined.
   */
  fun holdsOff(now: Instant, online: Boolean): Boolean = load(now)?.holds(now, online) == true

  /**
   * Whether the policy declined the last failure, so even the check after a reconnect must wait.
   * The offline rule of [holdsOff] applies here too.
   */
  fun declines(now: Instant, online: Boolean): Boolean =
    load(now)?.let { it.declined && it.holds(now, online) } == true

  /**
   * The last failure the record counted, while the record still holds back the fetches the query
   * starts on its own at [now], as [holdsOff] decides. Null once nothing holds them back, since the
   * next check fetches then and shows its own outcome. It reads the record once, so the decision
   * and the cause come from one record, even when another key's eviction drops it in a keyed set.
   *
   * This leaves a spent record in place. A caller that builds a keyed query can lose the race for
   * the key, and the winner can record a failure after the loser read [now]. The clock then looks
   * set back to the loser, and dropping the record would end the winner's hold-off.
   */
  fun heldFailure(now: Instant, online: Boolean): Throwable? =
    peek()?.takeIf { !it.isSpent(now) && it.holds(now, online) }?.cause

  /**
   * Whether this record makes a fetch the query starts on its own wait, as [holdsOff] describes.
   */
  private fun HoldOff.holds(now: Instant, online: Boolean): Boolean {
    if (offline && online) {
      return false
    }
    return declined || now < until
  }

  /**
   * Records a failure at [now] that threw [cause], made while [offline] or not, and returns the
   * record it stored. [window] gives the hold-off for the count of failures in a row, this one
   * included, or null when the policy declines it. When [window] throws, this records nothing.
   *
   * The count goes on from a declined record. Only a failure made offline or a dropped keyed record
   * lets a fetch the query starts on its own reach one.
   */
  fun failed(
    now: Instant,
    offline: Boolean,
    cause: Throwable,
    window: (failures: Int) -> HoldOffWindow?,
  ): HoldOff {
    val failures = (load(now)?.failures ?: 0) + 1
    val next = window(failures)
    val record =
      if (next == null) {
        HoldOff(failures, Duration.ZERO, Duration.ZERO, now, offline, cause, declined = true)
      } else {
        HoldOff(failures, next.length, next.keep, now + next.length, offline, cause)
      }
    store(record, now)
    return record
  }

  /** Records a fetch that succeeded at [now], which clears the window or the decline. */
  fun succeeded(now: Instant) {
    if (load(now) != null) {
      store(null, now)
    }
  }

  companion object {
    /** A record of its own, for a query that isn't part of a keyed set. */
    fun inMemory(): FetchHoldOff = InMemoryHoldOff()
  }
}

/**
 * The hold-off after the [failures]th failure in a row, which threw [failure], or null when the
 * policy declines it. Its length is the policy's wait, cut to its [RetryPolicy.maxDelay]. A
 * negative wait counts as zero, which holds off nothing. The record keeps counting for the bound,
 * or for [UNBOUNDED_HOLD_OFF] when the policy sets none.
 *
 * An [Exception] from the policy goes to [onFailure]. The fetch then holds off for a window that
 * ends, so a bug in a policy never stops a query's own fetches for good:
 * - When [RetryPolicy.delayAfter] throws, the window is the bound, or [UNBOUNDED_HOLD_OFF] when the
 *   policy sets none.
 * - When [RetryPolicy.maxDelay] throws, the bound is unknown, so both the length and the time the
 *   record keeps counting are [UNBOUNDED_HOLD_OFF].
 *
 * Any other throw, like the `NotImplementedError` of `TODO()`, passes through to the caller.
 */
internal fun RetryPolicy.holdOffWindow(
  failures: Int,
  failure: Throwable,
  onFailure: (Throwable) -> Unit,
): HoldOffWindow? {
  val bound =
    try {
      maxDelay.coerceAtLeast(Duration.ZERO)
    } catch (e: Exception) {
      onFailure(e)
      return HoldOffWindow(UNBOUNDED_HOLD_OFF, UNBOUNDED_HOLD_OFF)
    }
  val keep =
    if (bound.isInfinite()) {
      UNBOUNDED_HOLD_OFF
    } else {
      bound
    }
  val wait =
    try {
      delayAfter(failures, failure) ?: return null
    } catch (e: Exception) {
      onFailure(e)
      return HoldOffWindow(keep, keep)
    }
  return HoldOffWindow(minOf(wait.coerceAtLeast(Duration.ZERO), bound), keep)
}

/**
 * The longest wait of a policy that sets no bound or whose bound throws. A record keeps counting
 * failures this long after its window ends, and a policy that throws holds off this long.
 */
internal val UNBOUNDED_HOLD_OFF = 1.hours

@OptIn(ExperimentalAtomicApi::class)
private class InMemoryHoldOff : FetchHoldOff() {
  // Atomic for visibility only, since commands on one key can run on different threads
  private val current = AtomicReference<HoldOff?>(null)

  override fun load(now: Instant): HoldOff? {
    val record = current.load() ?: return null
    if (record.isSpent(now)) {
      current.store(null)
      return null
    }
    return record
  }

  override fun peek(): HoldOff? = current.load()

  override fun store(next: HoldOff?, now: Instant) {
    current.store(next)
  }
}
