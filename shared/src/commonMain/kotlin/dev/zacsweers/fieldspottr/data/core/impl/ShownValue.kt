// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.impl

import dev.zacsweers.fieldspottr.data.core.Fetched
import dev.zacsweers.fieldspottr.data.core.QueryStore
import kotlinx.coroutines.flow.Flow

/** A store value, and whether it shows changes the server has not confirmed. */
internal data class ShownValue<out T>(val fetched: Fetched<T>?, val unconfirmed: Boolean)

/**
 * A store whose values can show changes the server has not confirmed, like a key of an optimistic
 * store. [shown] emits each value of the store's data with its own flag, so a query never pairs a
 * value with the flag of another. It is internal on purpose: a store that wraps another, like one
 * that delegates with `by` and overrides its data, does not implement it, so a query over it reads
 * that store's own data and shows every value as confirmed.
 */
internal interface ShowsUnconfirmed<T> : QueryStore<T> {
  val shown: Flow<ShownValue<T>>
}
