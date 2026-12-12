// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.impl

import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Store reads, writes and observers share the same bounded exponential retry. */
internal val STORE_RETRY_FIRST = 1.seconds
internal val STORE_RETRY_MAX = 1.minutes

internal fun nextStoreRetry(previous: Duration?): Duration =
  if (previous == null) {
    STORE_RETRY_FIRST
  } else {
    minOf(previous * 2, STORE_RETRY_MAX)
  }

internal fun storeRetry(attempt: Long): Duration =
  exponentialDelay(STORE_RETRY_FIRST, STORE_RETRY_MAX, attempt)

/**
 * [initial] doubled [doublings] times, capped at [max]. The loop ends at the cap, so a huge count
 * costs nothing.
 */
internal fun exponentialDelay(initial: Duration, max: Duration, doublings: Long): Duration {
  var delay = minOf(initial, max)
  var remaining = doublings
  while (remaining-- > 0 && delay > Duration.ZERO && delay < max) {
    delay = minOf(delay * 2, max)
  }
  return delay
}
