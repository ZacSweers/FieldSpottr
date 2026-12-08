// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.testing

import dev.zacsweers.fieldspottr.data.core.ActionListener
import dev.zacsweers.fieldspottr.data.core.EntryId
import dev.zacsweers.fieldspottr.data.core.EventListeners
import dev.zacsweers.fieldspottr.data.core.Operation
import dev.zacsweers.fieldspottr.data.core.OperationState
import dev.zacsweers.fieldspottr.data.core.OutboxListener
import dev.zacsweers.fieldspottr.data.core.QueryListener
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.update
import kotlin.time.Instant
import kotlinx.collections.immutable.persistentListOf

/**
 * An [EventListeners] that records what every listener it builds hears, for a test to assert on.
 * Its [runner] and [query] listeners record into the same list. Each event names its part, like
 * `runner sync`, `query notes 3` or `outbox changes`, and reads as short text, like `end
 * Succeeded`. It records from any thread.
 */
@OptIn(ExperimentalAtomicApi::class)
class RecordingEventListeners : EventListeners {
  /** One event: the part that heard it, what it heard as text, and the handle it carried. */
  data class Heard(val part: String, val event: String, val operation: Operation? = null)

  // Updated by compare-and-set only. Nothing observes it, so it needs no StateFlow.
  private val recorded = AtomicReference(persistentListOf<Heard>())

  /** Every event so far, oldest first. */
  val all: List<Heard>
    get() = recorded.load()

  /** What [part] heard so far, as text, oldest first. */
  fun of(part: String): List<String> = all.filter { it.part == part }.map { it.event }

  private fun record(part: String, event: String, operation: Operation? = null) {
    recorded.update { it.adding(Heard(part, event, operation)) }
  }

  /** A listener to build a runner with. It records as part `runner [name]`. */
  fun runner(name: String): ActionListener = Commands("runner $name")

  /**
   * A listener to build a query with. It records as part `query [name] [key]`, or `query [name]`
   * when [key] is null.
   */
  fun query(name: String, key: Any? = null): QueryListener {
    val part = listOfNotNull("query", name, key).joinToString(" ")
    return object : QueryListener, ActionListener by Commands(part) {
      override fun fetchStart(forced: Boolean) {
        record(
          part,
          if (forced) {
            "fetch forced"
          } else {
            "fetch"
          },
        )
      }

      override fun fetchEnd(outcome: QueryListener.FetchOutcome) {
        record(part, "fetched $outcome")
      }

      override fun holdOffStart(until: Instant?) {
        record(part, "hold off until $until")
      }
    }
  }

  override fun outbox(name: String): OutboxListener {
    val part = "outbox $name"
    return object : OutboxListener {
      override fun entryQueued(id: EntryId) {
        record(part, "queued ${id.value}")
      }

      override fun sendStart(id: EntryId, attempt: Int) {
        record(part, "send ${id.value} #$attempt")
      }

      override fun sendEnd(id: EntryId, attempt: Int, outcome: OutboxListener.SendOutcome) {
        record(part, "sent ${id.value} #$attempt $outcome")
      }

      override fun entryCommitted(id: EntryId) {
        record(part, "committed ${id.value}")
      }

      override fun entryDiscarded(id: EntryId) {
        record(part, "discarded ${id.value}")
      }
    }
  }

  /** Records the commands of [part]. A failed end reads `end Failed`, with no cause. */
  private inner class Commands(private val part: String) : ActionListener {
    override fun commandQueued(operation: Operation) {
      record(part, "queued", operation)
    }

    override fun commandStart(operation: Operation) {
      record(part, "start", operation)
    }

    override fun commandEnd(operation: Operation, state: OperationState.Terminal) {
      record(part, "end ${state::class.simpleName}", operation)
    }
  }
}
