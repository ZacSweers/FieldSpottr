// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.testing

import dev.zacsweers.fieldspottr.data.core.EntryId
import dev.zacsweers.fieldspottr.data.core.InMemoryOutboxStores
import dev.zacsweers.fieldspottr.data.core.OutboxEntry
import dev.zacsweers.fieldspottr.data.core.OutboxStatus
import dev.zacsweers.fieldspottr.data.core.OutboxStore
import dev.zacsweers.fieldspottr.data.core.OutboxStores
import kotlin.time.Instant
import kotlinx.serialization.KSerializer

/**
 * A write an outbox asks its store for, named by what [OutboxStore.insert] and [OutboxStore.update]
 * are given. Each name follows the public store contract and the state diagram in the `Outbox`
 * KDoc, so a test can fail one write without knowing how the engine makes it.
 */
internal enum class StoreWrite {
  /** [OutboxStore.insert] of a new row. */
  Insert,

  /** A row in flight goes back to Queued with a `retryAt`, after a send that failed for now. */
  Wait,

  /** A Sent row is marked committed. */
  Commit,

  /** A row in flight becomes Sent. */
  Sent,

  /** A row in flight becomes Failed. */
  Failed;

  companion object {
    /** The name of the [OutboxStore.update] that writes [entry] over a row that was [expected]. */
    fun of(entry: OutboxEntry<*>, expected: OutboxStatus): StoreWrite? {
      val status = entry.status
      return when {
        expected == OutboxStatus.Sending &&
          status == OutboxStatus.Queued &&
          entry.retryAt != null -> Wait
        expected == OutboxStatus.Sending && status == OutboxStatus.Sent -> Sent
        expected == OutboxStatus.Sending && status is OutboxStatus.Failed -> Failed
        expected == OutboxStatus.Sent && status == OutboxStatus.Sent && entry.committed -> Commit
        else -> null
      }
    }
  }
}

/** What a [FailingOutboxStores] throws in place of [write]. */
internal class StoreFailure(val write: StoreWrite) : Exception("the store couldn't write: $write")

/** One [OutboxStore.update] that the store took: the row as written. */
internal class StoreUpdate(val id: EntryId, val status: OutboxStatus, val retryAt: Instant?)

/**
 * In-memory outbox stores whose next write of a chosen kind throws and writes nothing. Every other
 * call works, and each [failNext] fails one write.
 */
internal class FailingOutboxStores : OutboxStores {
  /** The stores without the failures, to read what is stored now. */
  val delegate = InMemoryOutboxStores()

  /** The writes that [failNext] named and the store hasn't met yet. */
  val armed: Set<StoreWrite>
    field = HashSet<StoreWrite>()

  /** Every failure thrown so far, oldest first. */
  val thrown = ArrayList<StoreFailure>()

  /** Every update the store took and wrote, oldest first. The caller owns this store. */
  val updates = ArrayList<StoreUpdate>()

  /** Makes the next [write] throw. */
  fun failNext(write: StoreWrite) {
    armed += write
  }

  private fun failIfArmed(write: StoreWrite) {
    if (armed.remove(write)) {
      val failure = StoreFailure(write)
      thrown += failure
      throw failure
    }
  }

  override fun <E> open(name: String, serializer: KSerializer<E>): OutboxStore<E> {
    val rows = delegate.open(name, serializer)
    return object : OutboxStore<E> by rows {
      override suspend fun insert(id: EntryId, key: String, payload: E, rejectKey: String?) {
        failIfArmed(StoreWrite.Insert)
        rows.insert(id, key, payload, rejectKey)
      }

      override suspend fun update(entry: OutboxEntry<E>, expected: OutboxStatus): Boolean {
        val write = StoreWrite.of(entry, expected)
        if (write != null) {
          failIfArmed(write)
        }
        val written = rows.update(entry, expected)
        if (written) {
          updates += StoreUpdate(entry.id, entry.status, entry.retryAt)
        }
        return written
      }
    }
  }

  override suspend fun clearAll() = delegate.clearAll()
}
