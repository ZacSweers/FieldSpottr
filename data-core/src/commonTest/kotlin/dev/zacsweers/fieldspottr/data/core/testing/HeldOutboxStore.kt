// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.testing

import dev.zacsweers.fieldspottr.data.core.EntryId
import dev.zacsweers.fieldspottr.data.core.OutboxEntry
import dev.zacsweers.fieldspottr.data.core.OutboxStatus
import dev.zacsweers.fieldspottr.data.core.OutboxStore

/**
 * Outbox rows over [delegate] whose inserts and head reads a test can hold, so it decides what
 * happens while an enqueue waits for its insert or a drain holds the head it read.
 *
 * An insert parks before it stores its row. A head read parks after it read, since a drain that
 * acts on an old read is the case worth testing.
 *
 * It also keeps each row's status as the last write left it, for a test to read without suspending.
 */
internal class HeldOutboxStore<E>(private val delegate: OutboxStore<E>) :
  OutboxStore<E> by delegate {
  /** Whether every insert parks until [releaseInsert]. */
  var holdInserts = false

  private val inserts = HashMap<E, Gate>()
  private val armed = HashSet<String>()
  private val heads = HashMap<String, Gate>()
  private val emptyHeads = HashSet<String>()
  private val keys = HashMap<E, String>()
  private val ids = HashMap<E, EntryId>()
  private val statuses = HashMap<EntryId, OutboxStatus>()

  /** The row key of the row for [payload], once its insert was called. */
  fun keyOf(payload: E): String? = keys[payload]

  /** The status of the row for [payload], or null while it isn't stored. */
  fun statusOf(payload: E): OutboxStatus? = ids[payload]?.let { statuses[it] }

  fun insertWaiting(payload: E): Boolean = inserts[payload]?.waiting == true

  /** Lets the parked insert of [payload] store its row and return. */
  fun releaseInsert(payload: E) {
    inserts.remove(payload)?.open()
  }

  /**
   * Lets every parked insert go on. The outbox calls [insert] inside a non-cancellable block, so a
   * test calls this once it has cancelled its scope, or the coroutine stays parked.
   */
  fun releaseInserts() {
    val parked = inserts.values.toList()
    inserts.clear()
    parked.forEach(Gate::open)
  }

  /** Makes the next head read of [key] park, with what it read, until [releaseHead]. */
  fun holdNextHead(key: String) {
    val _ = armed.add(key)
  }

  fun headWaiting(key: String): Boolean = heads[key]?.waiting == true

  /** Whether the parked head read of [key] found no row. */
  fun headWaitingIsEmpty(key: String): Boolean = headWaiting(key) && key in emptyHeads

  /** Lets the parked head read of [key] return what it read before it parked. */
  fun releaseHead(key: String) {
    heads.remove(key)?.open()
  }

  override suspend fun insert(id: EntryId, key: String, payload: E, rejectKey: String?) {
    keys[payload] = key
    if (holdInserts) {
      val gate = Gate()
      inserts[payload] = gate
      gate.pass()
    }
    delegate.insert(id, key, payload, rejectKey)
    ids[payload] = id
    statuses[id] = OutboxStatus.Queued
  }

  override suspend fun update(entry: OutboxEntry<E>, expected: OutboxStatus): Boolean {
    val written = delegate.update(entry, expected)
    if (written) {
      statuses[entry.id] = entry.status
    }
    return written
  }

  override suspend fun head(key: String): OutboxEntry<E>? {
    val read = delegate.head(key)
    if (armed.remove(key)) {
      if (read == null) {
        val _ = emptyHeads.add(key)
      } else {
        val _ = emptyHeads.remove(key)
      }
      val gate = Gate()
      heads[key] = gate
      gate.pass()
    }
    return read
  }
}
