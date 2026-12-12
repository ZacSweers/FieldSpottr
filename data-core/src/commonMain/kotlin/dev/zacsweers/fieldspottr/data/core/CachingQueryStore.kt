// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A [CachingQueryStore] over this store, which loads and saves in [scope]. */
fun <T> QueryStore<T>.cachedIn(scope: DataScope): CachingQueryStore<T> =
  CachingQueryStore(this, scope)

/** The synchronous state of a [CachingQueryStore]. */
sealed interface CacheSnapshot<out T> {
  /** Still waiting for the first read. */
  data object Loading : CacheSnapshot<Nothing>

  /** The read found no record or failed. */
  data object Empty : CacheSnapshot<Nothing>

  /** A record is available. Its value may itself be null. */
  data class Loaded<T>(val fetched: Fetched<T>) : CacheSnapshot<T>
}

/**
 * Loads [backing] once, then serves reads and accepts edits in memory. Share one instance per
 * backing store. Changes made directly to [backing] after the load will not appear here.
 *
 * Edits wait for the load and return when visible in memory. A single saver in [scope] writes the
 * newest queued edit after each save. Call [flush] to wait for persistence before stopping the
 * scope. Cancellation can lose pending edits and prevents new collections and edits.
 *
 * The scope reports load and save failures. A failed load starts empty. A failed save leaves the
 * edit in memory and the saver available for another write, even of the same value.
 */
class CachingQueryStore<T>(private val backing: QueryStore<T>, private val scope: DataScope) :
  QueryStore<T> {
  private val memory = MutableStateFlow<Record<T>?>(null)
  private val ready = CompletableDeferred<Unit>(scope.scope.coroutineContext[Job])
  // Only publication and claiming a batch need the lock. Never hold it across backing I/O.
  private val lock = Mutex()
  private var pending: CompletableDeferred<Result<Unit>>? = null
  private val saver =
    scope.scope.launch {
      val loaded = runCatchingCancellable { backing.data.first() }.onFailure(scope::reportFailure)
      memory.value = Record(loaded.getOrNull(), null)
      ready.complete(Unit)
      save()
    }

  /** Inspect the full record synchronously, distinguishing absence from a stored null. */
  val snapshot: CacheSnapshot<T>
    get() {
      val record = memory.value ?: return CacheSnapshot.Loading
      return record.fetched?.let { CacheSnapshot.Loaded(it) } ?: CacheSnapshot.Empty
    }

  /**
   * Wait for the latest accepted edit or its coalesced replacement. Rethrow the save failure
   * without stopping the saver. Cancelling this call leaves the save running.
   */
  suspend fun flush() {
    awaitReady()
    memory.value?.saved?.await()?.getOrThrow()
  }

  /** The current value, or null while loading or when nothing is stored. Never suspends. */
  val cached: T?
    get() = memory.value?.fetched?.value

  override val data: Flow<Fetched<T>?> = flow {
    awaitReady()
    emitAll(memory.filterNotNull().map { it.fetched })
  }

  override suspend fun writeFetched(fetched: Fetched<T>, keepsStored: KeepsStored) {
    edit(keepsStored) { fetched }
  }

  override suspend fun clearFetched(keepsStored: KeepsStored) {
    edit(keepsStored) { null }
  }

  override suspend fun invalidate() {
    edit(keepsStored = { _, _ -> false }, requiresRecord = true) { it?.copy(invalidated = true) }
  }

  private suspend fun edit(
    keepsStored: KeepsStored,
    requiresRecord: Boolean = false,
    change: (Fetched<T>?) -> Fetched<T>?,
  ) {
    awaitReady()
    lock.withLock {
      val current = checkNotNull(memory.value).fetched
      if (requiresRecord && current == null) return
      if (current != null && keepsStored(current.fetchedAt, current.invalidated)) return
      val saved = pending ?: CompletableDeferred<Result<Unit>>(saver).also { pending = it }
      memory.value = Record(change(current), saved)
    }
  }

  private suspend fun awaitReady() {
    ready.await()
    saver.ensureActive()
  }

  private suspend fun save() {
    memory.filterNotNull().collect { record ->
      val saved = record.saved ?: return@collect
      lock.withLock {
        // A newer edit in the same batch will complete the same waiters.
        if (record !== memory.value) return@collect
        pending = null
      }
      val result = runCatchingCancellable {
        val fetched = record.fetched
        if (fetched == null) backing.clear() else backing.write(fetched)
      }
      saved.complete(result)
      result.onFailure(scope::reportFailure)
    }
  }

  private class Record<T>(
    val fetched: Fetched<T>?,
    val saved: CompletableDeferred<Result<Unit>>?,
  )
}
