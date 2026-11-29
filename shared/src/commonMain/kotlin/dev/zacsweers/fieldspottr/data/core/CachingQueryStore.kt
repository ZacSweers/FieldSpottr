// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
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
 * [backing] in order, and may skip intermediate values when writes arrive faster than saves. Each
 * write or clear that changes the record is saved, also when it repeats the value before it, so a
 * caller can retry after a failed save. A save or a load that fails goes to
 * [DataScope.reportFailure], timeouts included, and readers keep the value in memory. A failed load
 * counts as an empty record.
 *
 * Cancelling [scope] cancels the calls that wait for the load, and every later collect of [data]
 * and every later edit, since nothing would save an edit then. It can drop a pending save.
 */
class CachingQueryStore<T>(private val backing: QueryStore<T>, private val scope: DataScope) :
  QueryStore<T> {
  // Null until the load publishes the saved record, so a loaded empty record stays apart
  private val memory = MutableStateFlow<Record<T>?>(null)

  // Completes once memory holds the loaded record. A child of the owner's job, so stopping the
  // owner cancels it, and with it every call that waits for the load.
  private val ready = CompletableDeferred<Unit>(scope.scope.coroutineContext[Job])

  init {
    scope.scope.launch {
      val loaded = Record(attempt { backing.data.first() })
      memory.value = loaded
      ready.complete(Unit)
      save(after = loaded)
    }
  }

  /** The current value, or null while loading or when nothing is stored. Never suspends. */
  val cached: T?
    get() = memory.value?.fetched?.value

  override val data: Flow<Fetched<T>?> = flow {
    awaitReady()
    emitAll(memory.filterNotNull().map { it.fetched })
  }

  override suspend fun writeFetched(fetched: Fetched<T>, keepsStored: KeepsStored) {
    edit { current ->
      if (current != null && keepsStored(current.fetchedAt, current.invalidated)) {
        null
      } else {
        Record(fetched)
      }
    }
  }

  override suspend fun clearFetched(keepsStored: KeepsStored) {
    edit { current ->
      if (current != null && keepsStored(current.fetchedAt, current.invalidated)) {
        null
      } else {
        Record(null)
      }
    }
  }

  override suspend fun invalidate() {
    edit { current -> current?.let { Record(it.copy(invalidated = true)) } }
  }

  /**
   * Waits for the load, then applies [change] to the record in memory in one update. [change]
   * returns the record to publish, or null to keep the current one. Each published record is a new
   * instance, so the saver saves it even when it holds the same value as the record before. It may
   * run more than once.
   */
  private suspend fun edit(change: (current: Fetched<T>?) -> Record<T>?) {
    awaitReady()
    memory.update { record -> change(checkNotNull(record).fetched) ?: record }
  }

  /**
   * Waits for the load. Throws [CancellationException] when the owner stops first, or has stopped
   * since, because nothing would save an edit then.
   */
  private suspend fun awaitReady() {
    ready.await()
    scope.scope.coroutineContext.ensureActive()
  }

  /**
   * Saves each record that follows [after] to [backing], one at a time and in order. The state flow
   * keeps only its newest record, so records that change during a save are skipped. [after] is what
   * [backing] already holds, so it is not written back, and a file the load migrated keeps its
   * bytes. A failed save leaves the saver running for the next edit.
   */
  private suspend fun save(after: Record<T>) {
    var saved = after
    memory.filterNotNull().collect { record ->
      if (record === saved) {
        return@collect
      }
      saved = record
      val fetched = record.fetched
      attempt {
        if (fetched == null) {
          backing.clear()
        } else {
          backing.write(fetched)
        }
      }
    }
  }

  /**
   * Runs [call] on [backing], or returns null when it fails. A [CancellationException] while this
   * coroutine is still active, like a timeout inside [backing], is a failure of the call. So every
   * failure goes to [DataScope.reportFailure] while the owner runs, and once the owner has stopped,
   * this throws its cancellation.
   */
  private suspend inline fun <R> attempt(call: () -> R): R? =
    try {
      call()
    } catch (e: Throwable) {
      currentCoroutineContext().ensureActive()
      scope.reportFailure(e)
      null
    }

  /**
   * The record in memory once loaded, null when nothing is stored. It compares by identity, so
   * every edit the store accepts reaches the saver as a change.
   */
  private class Record<T>(val fetched: Fetched<T>?)
}
