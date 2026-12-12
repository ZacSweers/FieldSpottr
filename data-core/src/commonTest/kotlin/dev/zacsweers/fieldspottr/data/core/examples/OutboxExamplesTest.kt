// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.examples

import dev.zacsweers.fieldspottr.data.core.DataScope
import dev.zacsweers.fieldspottr.data.core.EntryId
import dev.zacsweers.fieldspottr.data.core.OutboxKey
import dev.zacsweers.fieldspottr.data.core.OutboxListener
import dev.zacsweers.fieldspottr.data.core.awaitOrThrow
import dev.zacsweers.fieldspottr.data.core.sender
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable

class OutboxExamplesTest {
  @Serializable private data class NoteChange(val text: String)

  @Test
  fun `discard one of two identical notes and send the other on reconnect`() = runTest {
    val online = MutableStateFlow(false)
    val key = OutboxKey<NoteChange>("notes")
    val server = mutableMapOf<String, NoteChange>()
    val sender = key.sender { change, id -> server[id.value] = change }
    val attempts = mutableListOf<String>()
    val listeners = OutboxListener.Factory { name ->
      object : OutboxListener {
        override fun sendEnd(id: EntryId, attempt: Int, outcome: OutboxListener.SendOutcome) {
          attempts += "send $name ${id.value} #$attempt $outcome"
        }
      }
    }
    val factory =
      DataScope.Factory(onFailure = { throw it }, online = online, listeners = listeners)
    val data = factory.create(backgroundScope, setOf(sender))
    val notes = MutableStateFlow<Map<EntryId, NoteChange>>(emptyMap())
    val outbox =
      data.outbox(
        key,
        apply = { change, id -> notes.update { it + (id to change) } },
        revert = { _, id -> notes.update { it - id } },
      )

    val change = NoteChange("Bring water")
    val first = outbox.enqueue(change)
    val second = outbox.enqueue(change)
    first.stored.awaitOrThrow()
    second.stored.awaitOrThrow()
    assertEquals(setOf(first.id, second.id), notes.value.keys)

    outbox.discard(first.id).awaitOrThrow()
    assertEquals(mapOf(second.id to change), notes.value)

    online.value = true
    second.awaitOrThrow()
    assertEquals(mapOf(second.id.value to change), server)
    assertEquals(listOf("send notes ${second.id.value} #1 Accepted"), attempts)
  }
}
