// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.testing

import dev.zacsweers.fieldspottr.data.core.Fetched
import dev.zacsweers.fieldspottr.data.core.KeepsStored
import dev.zacsweers.fieldspottr.data.core.QueryStore
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow

/**
 * An in-memory store that keeps fetch times in whole milliseconds, like a SQLite row that a store
 * reads back with `Instant.fromEpochMilliseconds`. With a clock finer than a millisecond, a write's
 * own value then reads back slightly older than the write.
 */
class MillisQueryStore<T>(initial: Fetched<T>?) : QueryStore<T> {
  private val delegate = QueryStore.inMemory(initial)

  override val data: Flow<Fetched<T>?> = delegate.data

  override suspend fun writeFetched(fetched: Fetched<T>, keepsStored: KeepsStored) {
    val millis = fetched.fetchedAt?.let { Instant.fromEpochMilliseconds(it.toEpochMilliseconds()) }
    delegate.writeFetched(fetched.copy(fetchedAt = millis), keepsStored)
  }

  override suspend fun clearFetched(keepsStored: KeepsStored) = delegate.clearFetched(keepsStored)

  override suspend fun invalidate() = delegate.invalidate()
}
