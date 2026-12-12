// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.impl

import dev.zacsweers.fieldspottr.data.core.EntryId
import dev.zacsweers.fieldspottr.data.core.OutboxBacklog
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.update
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentHashMapOf

/**
 * Insertion can finish on either side of the heads notification. Report unseen keys immediately,
 * but never overwrite the deadline of a known head with a queued tail. A fast send may even finish
 * before insert returns, in which case the handle's first read removes the provisional report.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class BacklogTracker(private val report: (OutboxBacklog) -> Unit) {
  private class Snapshot(
    val keys: Set<String> = emptySet(),
    val observed: OutboxBacklog? = null,
    val pending: PersistentMap<EntryId, String> = persistentHashMapOf(),
  )

  private val current = AtomicReference(Snapshot())

  fun observed(keys: Set<String>, state: OutboxBacklog) {
    current.update { old ->
      val pending = old.pending.builder()
      for ((id, key) in old.pending) if (key in keys) pending.remove(id)
      Snapshot(keys, state, pending.build())
    }
    publish()
  }

  fun inserted(id: EntryId, key: String) {
    current.update { old ->
      if (key in old.keys) old else Snapshot(old.keys, old.observed, old.pending.putting(id, key))
    }
    publish()
  }

  fun ended(id: EntryId) {
    if (id !in current.load().pending) return
    current.update { old -> Snapshot(old.keys, old.observed, old.pending.removing(id)) }
    publish()
  }

  private fun publish() {
    do {
      val snapshot = current.load()
      val state = if (snapshot.pending.isEmpty()) snapshot.observed else OutboxBacklog.Ready
      if (state != null) report(state)
    } while (snapshot !== current.load())
  }
}
