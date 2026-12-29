// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.lincheck

import dev.zacsweers.fieldspottr.data.core.EntryId
import dev.zacsweers.fieldspottr.data.core.InMemoryOutboxStore
import dev.zacsweers.fieldspottr.data.core.OutboxEntry
import dev.zacsweers.fieldspottr.data.core.OutboxStatus
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource
import kotlinx.coroutines.runBlocking
import org.jetbrains.lincheck.datastructures.Operation

/**
 * Checks each write and read of an in-memory outbox store against [OutboxStoreModel] in any thread
 * order. The outbox's claim rests on this: of two claims of one queued row, exactly one returns
 * true.
 *
 * The store starts with a row in flight, id 1, and a queued row behind it on the same key, id 2. So
 * the threads race over stored rows from their first call, and a send that ends leaves an owed row.
 * Id 3 is free to insert.
 */
class InMemoryOutboxStoreLincheckTest {
  // A clock that never moves, so no settled row expires and every schedule replays
  private val store = InMemoryOutboxStore<String>(1.minutes, TestTimeSource())

  init {
    // Lincheck allows no suspend function ahead of the threads, so the rows are stored here. These
    // calls never suspend.
    runBlocking {
      insert(id = 1, key = 1)
      check(claim(id = 1))
      insert(id = 2, key = 1)
    }
  }

  /** Throws for an id that's already stored, which Lincheck counts as the call's result. */
  @Operation
  suspend fun insert(id: Int, key: Int) =
    store.insert(EntryId("id$id"), "key$key", PAYLOAD, rejectKey = null)

  /** The drain's claim of a row. */
  @Operation
  suspend fun claim(id: Int): Boolean =
    store.update(row(id, OutboxStatus.Sending), expected = OutboxStatus.Queued)

  /** A send that failed and put its row back in line. */
  @Operation
  suspend fun requeue(id: Int): Boolean =
    store.update(row(id, OutboxStatus.Queued), expected = OutboxStatus.Sending)

  /** A send that the server took. The row is owed from then on, since nothing here commits it. */
  @Operation
  suspend fun send(id: Int): Boolean =
    store.update(row(id, OutboxStatus.Sent), expected = OutboxStatus.Sending)

  /** A send that the server rejected. The row is owed from then on, since nothing reverts it. */
  @Operation
  suspend fun fail(id: Int): Boolean =
    store.update(row(id, REJECTED), expected = OutboxStatus.Sending)

  /** A caller's discard of a row that waits. */
  @Operation
  suspend fun discard(id: Int): Boolean =
    store.update(row(id, OutboxStatus.Discarded), expected = OutboxStatus.Queued)

  @Operation suspend fun head(key: Int): String? = store.head("key$key")?.describe()

  @Operation suspend fun owed(key: Int): List<String> = store.owed("key$key").map { it.describe() }

  @Operation fun clear() = store.clear()

  @Test
  fun `every write and read of an in-memory outbox store is one step`() {
    checkStructure(this::class) {
      sequentialSpecification = OutboxStoreModel::class.java
      // Hand-written scenarios only. The store's map edits are slow under the checker, and most
      // random calls name a row that they can't move. Lincheck allows no post part next to a
      // suspend function, so where a read comes last, a thread makes it.
      randomScenarios = 0
      // Two claims of one queued row
      addCustomScenario {
        parallel {
          thread { actor(InMemoryOutboxStoreLincheckTest::claim, 2) }
          thread { actor(InMemoryOutboxStoreLincheckTest::claim, 2) }
        }
      }
      // A claim against a discard
      addCustomScenario {
        parallel {
          thread { actor(InMemoryOutboxStoreLincheckTest::claim, 2) }
          thread {
            actor(InMemoryOutboxStoreLincheckTest::discard, 2)
            actor(InMemoryOutboxStoreLincheckTest::head, 1)
          }
        }
      }
      // A claimed row that goes back in line while another claim is on its way
      addCustomScenario {
        parallel {
          thread {
            actor(InMemoryOutboxStoreLincheckTest::claim, 2)
            actor(InMemoryOutboxStoreLincheckTest::requeue, 2)
          }
          thread { actor(InMemoryOutboxStoreLincheckTest::claim, 2) }
        }
      }
      // Two ends of one send, where the row is owed either way
      addCustomScenario {
        parallel {
          thread {
            actor(InMemoryOutboxStoreLincheckTest::send, 1)
            actor(InMemoryOutboxStoreLincheckTest::owed, 1)
          }
          thread {
            actor(InMemoryOutboxStoreLincheckTest::fail, 1)
            actor(InMemoryOutboxStoreLincheckTest::owed, 1)
          }
        }
      }
      // Two rows of one key that end at once
      addCustomScenario {
        parallel {
          thread {
            actor(InMemoryOutboxStoreLincheckTest::claim, 2)
            actor(InMemoryOutboxStoreLincheckTest::fail, 2)
          }
          thread {
            actor(InMemoryOutboxStoreLincheckTest::send, 1)
            actor(InMemoryOutboxStoreLincheckTest::owed, 1)
          }
        }
      }
      // Two inserts of one id, where the second throws
      addCustomScenario {
        parallel {
          thread { actor(InMemoryOutboxStoreLincheckTest::insert, 3, 1) }
          thread {
            actor(InMemoryOutboxStoreLincheckTest::insert, 3, 2)
            actor(InMemoryOutboxStoreLincheckTest::head, 2)
          }
        }
      }
      // A clear that drops the rows under a claim and an insert
      addCustomScenario {
        parallel {
          thread {
            actor(InMemoryOutboxStoreLincheckTest::clear)
            actor(InMemoryOutboxStoreLincheckTest::head, 1)
          }
          thread {
            actor(InMemoryOutboxStoreLincheckTest::claim, 2)
            actor(InMemoryOutboxStoreLincheckTest::insert, 3, 1)
          }
        }
      }
    }
  }

  // The store matches a row by id and copies the status, so the key here is never read
  private fun row(id: Int, status: OutboxStatus) =
    OutboxEntry(EntryId("id$id"), "", PAYLOAD, status)

  private fun OutboxEntry<String>.describe() = "${id.value} $key $status"

  private companion object {
    const val PAYLOAD = "payload"
  }
}

/**
 * What the store may answer, one call at a time. It keeps its own rows and its own rule for which
 * ones are owed, so a store whose [owed] is wrong in every order fails too. It starts with the rows
 * that [InMemoryOutboxStoreLincheckTest] stores.
 *
 * Lincheck pairs each function here with the test's operation of the same signature.
 */
class OutboxStoreModel {
  // Keeps insertion order, which is send order
  private val rows =
    linkedMapOf(1 to ModelRow(1, OutboxStatus.Sending), 2 to ModelRow(1, OutboxStatus.Queued))

  suspend fun insert(id: Int, key: Int) {
    require(id !in rows) { "Row $id is already stored" }
    rows[id] = ModelRow(key, OutboxStatus.Queued)
  }

  suspend fun claim(id: Int): Boolean = move(id, OutboxStatus.Queued, OutboxStatus.Sending)

  suspend fun requeue(id: Int): Boolean = move(id, OutboxStatus.Sending, OutboxStatus.Queued)

  suspend fun send(id: Int): Boolean = move(id, OutboxStatus.Sending, OutboxStatus.Sent)

  suspend fun fail(id: Int): Boolean = move(id, OutboxStatus.Sending, REJECTED)

  suspend fun discard(id: Int): Boolean = move(id, OutboxStatus.Queued, OutboxStatus.Discarded)

  suspend fun head(key: Int): String? =
    describe(key, OutboxStatus.Queued, OutboxStatus.Sending).firstOrNull()

  // Nothing commits a sent row or reverts a failed one, so each stays owed
  suspend fun owed(key: Int): List<String> = describe(key, OutboxStatus.Sent, REJECTED)

  fun clear() = rows.clear()

  private fun move(id: Int, from: OutboxStatus, to: OutboxStatus): Boolean {
    val row = rows[id]
    if (row?.status != from) {
      return false
    }
    rows[id] = row.copy(status = to)
    return true
  }

  /** [key]'s rows with one of [statuses], in the words of the test's reads. */
  private fun describe(key: Int, vararg statuses: OutboxStatus): List<String> {
    val matching = rows.filterValues { it.key == key && it.status in statuses }
    return matching.map { (id, row) -> "id$id key$key ${row.status}" }
  }

  private data class ModelRow(val key: Int, val status: OutboxStatus)
}

private val REJECTED = OutboxStatus.Failed("rejected")
