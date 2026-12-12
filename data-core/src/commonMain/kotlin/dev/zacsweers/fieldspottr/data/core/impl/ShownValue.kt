// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.impl

import dev.zacsweers.fieldspottr.data.core.DataQuery
import dev.zacsweers.fieldspottr.data.core.Fetched
import dev.zacsweers.fieldspottr.data.core.KeepsStored
import dev.zacsweers.fieldspottr.data.core.QueryStore
import kotlinx.coroutines.flow.Flow

/** A store value, and whether it shows changes the server has not confirmed. */
internal data class ShownValue<out T>(val fetched: Fetched<T>?, val unconfirmed: Boolean)

/**
 * A key of an optimistic store, as a query sees it. [shown] emits each value of the store's data
 * with whether it shows changes the server has not confirmed, so a query never pairs a value with
 * the flag of another. [writeSaved] is [writeFetched] for the answer of a [DataQuery.save], which
 * is a write the server may order either way against a change in flight, and [saveFailed] is
 * [invalidate] after a save that failed, which the server may still hold.
 *
 * It is internal on purpose: a store that wraps another, like one that delegates with `by` and
 * overrides its data, does not implement it, so a query over it reads that store's own data, shows
 * every value as confirmed, and writes a save's answer as a fetch's.
 */
internal interface OptimisticView<T> : QueryStore<T> {
  val shown: Flow<ShownValue<T>>

  /** Keep intervening commits until the request has finished writing its answer. */
  fun beginRequest(): AutoCloseable

  suspend fun writeSaved(fetched: Fetched<T>, keepsStored: KeepsStored)

  suspend fun saveFailed()
}
