// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** A [CachingQueryStore] over this store, which loads and saves in [scope]. */
fun <T> QueryStore<T>.cachedIn(scope: DataScope): CachingQueryStore<T> =
  CachingQueryStore(this, scope)

/**
 * A [QueryStore] that keeps [backing]'s record in memory, so [cached] reads the current value
 * without suspending. A query over it still reads the whole [Fetched] record to check freshness.
 *
 * It loads the saved record once, in [scope]. Until then [data] emits nothing, so the first
 * freshness check waits for the load, and writes wait too. It never reads [backing] again, so share
 * one instance per backing store, and do not write to [backing] past it.
 *
 * A write completes when the new value is visible in memory. [scope] then saves each change to
 * [backing] in order, and may skip intermediate values when writes arrive faster than saves. A save
 * or a load that fails goes to [DataScope.reportFailure], and readers keep the value in memory. A
 * failed load counts as an empty record. Cancelling [scope] can drop a pending save.
 */
class CachingQueryStore<T>(private val backing: QueryStore<T>, private val scope: DataScope) :
  QueryStore<T> {
  // Null while loading, so a loaded empty record and a load in progress stay apart
  private val memory = MutableStateFlow<Record<T>?>(null)

  init {
    scope.scope.launch {
      val loaded =
        Record(
          try {
            backing.data.first()
          } catch (e: CancellationException) {
            throw e
          } catch (e: Throwable) {
            scope.reportFailure(e)
            null
          }
        )
      memory.value = loaded
      save(after = loaded)
    }
  }

  /** The current value, or null while loading or when nothing is stored. Never suspends. */
  val cached: T?
    get() = memory.value?.fetched?.value

  override val data: Flow<Fetched<T>?> = memory.filterNotNull().map { it.fetched }

  override suspend fun writeFetched(fetched: Fetched<T>, keepsStored: KeepsStored) {
    update { current ->
      if (current != null && keepsStored(current.fetchedAt, current.invalidated)) {
        current
      } else {
        fetched
      }
    }
  }

  override suspend fun clearFetched(keepsStored: KeepsStored) {
    update { current ->
      if (current != null && keepsStored(current.fetchedAt, current.invalidated)) {
        current
      } else {
        null
      }
    }
  }

  override suspend fun invalidate() {
    update { it?.copy(invalidated = true) }
  }

  /**
   * Waits for the load, then changes the record in memory in one update. A [transform] that returns
   * its input leaves the record as it is, so nothing is saved. It may run more than once.
   */
  private suspend fun update(transform: (Fetched<T>?) -> Fetched<T>?) {
    memory.first { it != null }
    memory.update { record ->
      val current = checkNotNull(record).fetched
      val next = transform(current)
      if (next === current) {
        record
      } else {
        Record(next)
      }
    }
  }

  /**
   * Saves each record that follows [after] to [backing], one at a time and in order. The state flow
   * keeps only its newest record, so records that change during a save are skipped. [after] is what
   * [backing] already holds, so it is not written back, and a file the load migrated keeps its
   * bytes.
   */
  private suspend fun save(after: Record<T>) {
    var saved = after
    memory.filterNotNull().collect { record ->
      if (record === saved) {
        return@collect
      }
      saved = record
      try {
        val fetched = record.fetched
        if (fetched == null) {
          backing.clear()
        } else {
          backing.write(fetched)
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        scope.reportFailure(e)
      }
    }
  }

  /** The record in memory once loaded, null when nothing is stored. */
  private class Record<T>(val fetched: Fetched<T>?)
}
