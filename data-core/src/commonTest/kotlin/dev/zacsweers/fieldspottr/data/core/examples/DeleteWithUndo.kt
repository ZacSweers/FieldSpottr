// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.examples

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import dev.zacsweers.fieldspottr.data.core.DataScope
import dev.zacsweers.fieldspottr.data.core.EntryId
import dev.zacsweers.fieldspottr.data.core.OnPrevious
import dev.zacsweers.fieldspottr.data.core.Operation
import dev.zacsweers.fieldspottr.data.core.OperationState
import dev.zacsweers.fieldspottr.data.core.Ordering
import dev.zacsweers.fieldspottr.data.core.OutboxKey
import dev.zacsweers.fieldspottr.data.core.OutboxSender
import dev.zacsweers.fieldspottr.data.core.OutboxStore
import dev.zacsweers.fieldspottr.data.core.awaitOrThrow
import dev.zacsweers.fieldspottr.data.core.enqueue
import dev.zacsweers.fieldspottr.data.core.inMemoryOutboxStore
import dev.zacsweers.fieldspottr.data.core.isSendable
import dev.zacsweers.fieldspottr.data.core.sender
import dev.zacsweers.fieldspottr.data.core.testing.TestDataScope
import dev.zacsweers.fieldspottr.data.core.testing.assertSucceeded
import dev.zacsweers.fieldspottr.data.core.testing.awaitCancelled
import dev.zacsweers.fieldspottr.data.core.testing.awaitFailed
import dev.zacsweers.fieldspottr.data.core.testing.awaitSucceeded
import dev.zacsweers.fieldspottr.data.core.testing.testDataScope
import dev.zacsweers.fieldspottr.data.core.testing.testDataScopeFactory
import kotlin.jvm.JvmInline
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

// The undo window is UI state. Only an inserted row in a durable outbox survives process death.

@Serializable @JvmInline value class NoteId(val value: String)

@Serializable
sealed interface NoteCommand {
  @Serializable data class Delete(val noteId: NoteId) : NoteCommand
}

internal val NoteOutboxKey = OutboxKey<NoteCommand>("notes")

private val UNDO_WINDOW = 5.seconds

// Deletes on the server, then removes the local note. The app data scope drains it, also before
// NoteRepository exists.
internal fun notesSender(
  api: NoteApi,
  db: NoteQueries,
  io: CoroutineDispatcher,
): OutboxSender<*> = NoteOutboxKey.sender { command, id ->
  when (command) {
    is NoteCommand.Delete -> {
      api.delete(command.noteId, idempotencyKey = id.value)
      withContext(io) { db.delete(command.noteId) }
    }
  }
}

class NoteRepository(data: DataScope, db: NoteQueries) {
  private val actions = data.newActionRunner()
  private val outbox = data.outbox(NoteOutboxKey)
  private val waiting = MutableStateFlow(emptySet<NoteId>())

  // A restart drops tentative hides. Stored deletes stay hidden until sent, discarded or failed.
  val visible: Flow<Set<NoteId>> =
    combine(db.notes, waiting, outbox.entries) { notes, undo, rows ->
      val queued =
        rows
          .filter { it.status.isSendable }
          .map { row ->
            when (val command = row.payload) {
              is NoteCommand.Delete -> command.noteId
            }
          }
      notes - undo - queued.toSet()
    }

  /**
   * Hides the note now and queues the server delete once the window passes. The handle settles
   * Cancelled when an undo won, and succeeds once the row is stored.
   */
  fun delete(noteId: NoteId): Operation {
    // Gone from every list at once. An undo cancels the wait.
    val window =
      actions.run(Ordering.Keyed(noteId, OnPrevious.Cancel)) {
        waiting.update { it + noteId }
        delay(UNDO_WINDOW)
      }
    // Waits for the window on the same key. An undo cancels only Cancel commands, so it never
    // cancels this one. A late undo waits behind it and changes nothing.
    val commit =
      actions.run(Ordering.Keyed(noteId)) {
        try {
          if (window.await() == OperationState.Succeeded) {
            outbox.enqueue(NoteCommand.Delete(noteId), key = noteId.value).stored.awaitOrThrow()
          }
        } finally {
          waiting.update { it - noteId }
        }
      }
    // Cancelled when an undo won, else how the commit ended
    return Operation.all(window, commit)
  }

  /** Cancels a delete still inside its window. The block is empty: the Cancel ordering does it. */
  fun undo(noteId: NoteId): Operation = actions.run(Ordering.Keyed(noteId, OnPrevious.Cancel)) {}
}

interface NoteApi {
  suspend fun delete(noteId: NoteId, idempotencyKey: String)
}

/** Stands in for the persisted notes table. */
class NoteQueries(noteIds: Set<NoteId>) {
  val notes = MutableStateFlow(noteIds)

  fun delete(noteId: NoteId) {
    notes.update { it - noteId }
  }
}

/** Records each server delete. */
class FakeNoteApi : NoteApi {
  val deleted = mutableListOf<NoteId>()

  override suspend fun delete(noteId: NoteId, idempotencyKey: String) {
    deleted += noteId
  }
}

class DeleteWithUndoTest {

  @Test
  fun `reopening after insertion keeps the note hidden and delivers the queued delete`() = runTest {
    val factory = testDataScopeFactory(online = false)
    val owner = Job(backgroundScope.coroutineContext[Job])
    val senders = setOf(notesSender(api, db, StandardTestDispatcher(testScheduler)))
    val first = NoteRepository(factory.create(backgroundScope + owner, senders), db)
    first.delete(NOTE).awaitSucceeded()
    owner.cancelAndJoin()
    val reopened = factory.create(backgroundScope, senders)
    assertThat(NoteRepository(reopened, db).visible.first()).isEmpty()
    assertThat(db.notes.value).isEqualTo(setOf(NOTE))
    reopened.online.value = true
    runCurrent()
    assertThat(api.deleted).containsExactly(NOTE)
    assertThat(db.notes.value).isEmpty()
  }

  @Test
  fun `restarting during undo loses the tentative hide and keeps the note`() = runTest {
    val factory = testDataScopeFactory(online = false)
    val io = StandardTestDispatcher(testScheduler)
    val owner = Job(backgroundScope.coroutineContext[Job])
    val senders = setOf(notesSender(api, db, io))
    val first = NoteRepository(factory.create(backgroundScope + owner, senders), db)
    first.delete(NOTE)
    advanceTimeBy(UNDO_WINDOW / 2)
    owner.cancelAndJoin()
    val reopened = factory.create(backgroundScope, senders)
    assertThat(NoteRepository(reopened, db).visible.first()).isEqualTo(setOf(NOTE))
    assertThat(reopened.outboxStore<NoteCommand>(NoteOutboxKey.name).entries().first()).isEmpty()
  }

  private val api = FakeNoteApi()
  private val db = NoteQueries(setOf(NOTE))
  private lateinit var data: TestDataScope

  /**
   * A repository whose outbox sends with [notesSender], or keeps its rows in [rows] and sends
   * nothing when [rows] is set.
   */
  private fun TestScope.repository(
    online: Boolean = true,
    rows: OutboxStore<NoteCommand>? = null,
  ): NoteRepository {
    val io = StandardTestDispatcher(testScheduler)
    val sender =
      if (rows == null) {
        notesSender(api, db, io)
      } else {
        NoteOutboxKey.sender(store = rows) { _, _ -> }
      }
    data = testDataScope(online = online, senders = setOf(sender))
    return NoteRepository(data, db)
  }

  @Test
  fun `an undo inside the window restores the note and queues nothing`() = runTest {
    val notes = repository()

    val delete = notes.delete(NOTE)
    runCurrent()
    assertThat(notes.visible.first()).isEmpty()

    advanceTimeBy(UNDO_WINDOW / 2)
    notes.undo(NOTE).awaitSucceeded()

    delete.awaitCancelled()
    assertThat(notes.visible.first()).isEqualTo(setOf(NOTE))
    advanceTimeBy(UNDO_WINDOW * 2)
    assertThat(data.outboxStore<NoteCommand>(NoteOutboxKey.name).entries().first()).isEmpty()
    assertThat(api.deleted).isEmpty()
  }

  @Test
  fun `an undo after the window leaves the queued deletion alone`() = runTest {
    val notes = repository(online = false)

    val delete = notes.delete(NOTE)
    delete.awaitSucceeded()
    notes.undo(NOTE).awaitSucceeded()

    // Stored and waiting for the network, and still hidden
    assertThat(notes.visible.first()).isEmpty()
    data.online.value = true
    runCurrent()
    assertThat(api.deleted).containsExactly(NOTE)
    assertThat(db.notes.value).isEmpty()
  }

  @Test
  fun `an undo while the row is stored does not cancel the deletion`() = runTest {
    val rows = rows(insert = { delay(1.seconds) })
    // Offline, so the row stays in the store
    val notes = repository(online = false, rows = rows)

    val delete = notes.delete(NOTE)
    advanceTimeBy(UNDO_WINDOW + 0.5.seconds)
    // The insert is still running
    assertThat(delete.state.value is OperationState.Terminal).isFalse()
    val undo = notes.undo(NOTE)

    delete.awaitSucceeded()
    undo.awaitSucceeded()
    assertThat(notes.visible.first()).isEmpty()
    assertThat(rows.entries().first().map { it.payload }).containsExactly(NoteCommand.Delete(NOTE))
  }

  @Test
  fun `the delete succeeds only once the row is stored`() = runTest {
    val rows = rows(insert = { delay(1.seconds) })
    // Offline, so the row stays in the store
    val notes = repository(online = false, rows = rows)

    val delete = notes.delete(NOTE)
    advanceTimeBy(UNDO_WINDOW + 0.9.seconds)
    assertThat(rows.entries().first()).isEmpty()
    assertThat(delete.state.value is OperationState.Terminal).isFalse()

    advanceTimeBy(0.2.seconds)
    assertThat(rows.entries().first().map { it.payload }).containsExactly(NoteCommand.Delete(NOTE))
    delete.assertSucceeded()
  }

  @Test
  fun `a failed insert restores the note and fails the delete with its cause`() = runTest {
    val diskFull = IllegalStateException("Disk full")
    val notes = repository(rows = rows(insert = { throw diskFull }))

    val delete = notes.delete(NOTE)

    val failure = delete.awaitFailed<IllegalStateException>()
    // Stack trace recovery on the JVM can copy the exception, with the original as its cause
    assertThat(generateSequence<Throwable>(failure) { it.cause }.toList()).contains(diskFull)
    assertThat(notes.visible.first()).isEqualTo(setOf(NOTE))
  }

  /** Rows in memory whose insert runs [insert] first. */
  private fun rows(insert: suspend () -> Unit): OutboxStore<NoteCommand> {
    val rows = inMemoryOutboxStore<NoteCommand>()
    return object : OutboxStore<NoteCommand> by rows {
      override suspend fun insert(
        id: EntryId,
        key: String,
        payload: NoteCommand,
        rejectKey: String?,
      ) {
        insert()
        rows.insert(id, key, payload, rejectKey)
      }
    }
  }

  private companion object {
    val NOTE = NoteId("note-1")
  }
}
