// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import dev.zacsweers.fieldspottr.data.core.impl.runCatchingCancellable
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
  /** The loaded record, or null while [Loading] or [Empty]. */
  val fetched: Fetched<T>?
    get() = null

  /** The loaded value, or null while [Loading], [Empty], or when the stored value is null. */
  val value: T?
    get() = fetched?.value

  /** Still waiting for the first read. */
  data object Loading : CacheSnapshot<Nothing>

  /** No record is stored, or the load failed. */
  data object Empty : CacheSnapshot<Nothing>

  /** A record is available. Its value may itself be null. */
  data class Loaded<out T>(override val fetched: Fetched<T>) : CacheSnapshot<T>
}

/**
 * Loads [backing] once, then serves reads and accepts edits in memory. Build one with [cachedIn]
 * and share one instance per backing store. Changes made directly to [backing] after the load won't
 * appear here.
 *
 * Edits wait for the load, then return once they're visible in memory. A single saver in [scope]
 * writes the newest queued edit after each save.
 *
 * Before you stop the scope, call [flush] to wait for persistence. Cancellation can lose pending
 * edits, and it prevents new collections and edits.
 *
 * The scope reports load and save failures. After a failed load, the cache starts empty. After a
 * failed save, the edit stays in memory and the saver can take another write, even of the same
 * value.
 */
class CachingQueryStore<T>
internal constructor(private val backing: QueryStore<T>, private val scope: DataScope) :
  QueryStore<T> {
  // Null until the load publishes the record. The load and edit write it, and edit holds the lock
  // while it does.
  private val memory = MutableStateFlow<Record<T>?>(null)

  // Completes once memory holds the loaded record. A child of the owner's job, so stopping the
  // owner cancels it.
  private val ready = CompletableDeferred<Unit>(scope.scope.coroutineContext[Job])
  // Only publication and claiming a batch need the lock. Never hold it across backing I/O.
  private val lock = Mutex()

  // The save result that the edits of the unclaimed batch share. Edit creates it, and the saver
  // clears it when it claims the batch, both under the lock.
  private var pending: CompletableDeferred<Result<Unit>>? = null
  private val saver =
    scope.scope.launch {
      val loaded = runCatchingCancellable { backing.data.first() }.onFailure(scope::reportFailure)
      memory.value = Record(loaded.getOrNull(), null)
      ready.complete(Unit)
      save()
    }

  /** The current record, read without suspending. It tells a stored null from no record. */
  val snapshot: CacheSnapshot<T>
    get() {
      val record = memory.value ?: return CacheSnapshot.Loading
      return record.fetched?.let { CacheSnapshot.Loaded(it) } ?: CacheSnapshot.Empty
    }

  /**
   * Waits for the save of the latest accepted edit or its coalesced replacement. Throws that save's
   * failure, and the saver keeps running for later edits. Cancelling this call leaves the save
   * running.
   */
  suspend fun flush() {
    awaitReady()
    memory.value?.saved?.await()?.getOrThrow()
  }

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

  /**
   * Waits for the load, then publishes [change] of the current record and adds it to the unclaimed
   * save batch. Keeps the current record when [keepsStored] says so, or when [requiresRecord] is
   * set and no record is stored. Returns once the edit is visible in memory.
   */
  private suspend fun edit(
    keepsStored: KeepsStored,
    requiresRecord: Boolean = false,
    change: (Fetched<T>?) -> Fetched<T>?,
  ) {
    awaitReady()
    lock.withLock {
      val current = checkNotNull(memory.value).fetched
      if (requiresRecord && current == null) {
        return
      }
      if (current != null && keepsStored(current.fetchedAt, current.invalidated)) {
        return
      }
      val saved = pending ?: CompletableDeferred<Result<Unit>>(saver).also { pending = it }
      memory.value = Record(change(current), saved)
    }
  }

  /**
   * Waits for the load. Throws CancellationException when the owner stops first, or has stopped
   * since, because nothing would save an edit then.
   */
  private suspend fun awaitReady() {
    ready.await()
    saver.ensureActive()
  }

  /**
   * Saves each edited record to [backing], one batch at a time and in order. The loaded record has
   * no save result, so it isn't written back. A failed save completes its waiters with the failure
   * and leaves the saver running for the next edit.
   */
  private suspend fun save() {
    memory.filterNotNull().collect { record ->
      val saved = record.saved ?: return@collect
      lock.withLock {
        // A newer edit in the same batch will complete the same waiters.
        if (record !== memory.value) {
          return@collect
        }
        pending = null
      }
      val result = runCatchingCancellable {
        val fetched = record.fetched
        if (fetched == null) {
          backing.clear()
        } else {
          backing.write(fetched)
        }
      }
      saved.complete(result)
      result.onFailure(scope::reportFailure)
    }
  }

  /**
   * A record in memory and the save result its edit waits on. It compares by identity, so every
   * edit the store accepts reaches the saver as a change.
   */
  private class Record<T>(
    val fetched: Fetched<T>?,
    val saved: CompletableDeferred<Result<Unit>>?,
  )
}
