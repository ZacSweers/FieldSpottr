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
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param

/**
 * Checks that each write and read of an in-memory outbox store is one step in every thread order.
 * Two ids and two keys keep the callers on the same rows. The outbox's claim rests on this: of two
 * `update` calls that expect one status, exactly one returns true.
 */
@Param(name = "id", gen = IntGen::class, conf = "1:2")
@Param(name = "key", gen = IntGen::class, conf = "1:2")
class InMemoryOutboxStoreLincheckTest {
  // A clock that never moves, so no settled row expires and every schedule replays
  private val store = InMemoryOutboxStore<String>(1.minutes, TestTimeSource())

  /** Throws for an id that's already stored, which Lincheck counts as the call's result. */
  @Operation
  suspend fun insert(@Param(name = "id") id: Int, @Param(name = "key") key: Int) =
    store.insert(EntryId("id$id"), "key$key", PAYLOAD, rejectKey = null)

  /** The drain's claim of a row. */
  @Operation
  suspend fun claim(@Param(name = "id") id: Int): Boolean =
    store.update(row(id, OutboxStatus.Sending), expected = OutboxStatus.Queued)

  /** A send that failed and put its row back in line. */
  @Operation
  suspend fun requeue(@Param(name = "id") id: Int): Boolean =
    store.update(row(id, OutboxStatus.Queued), expected = OutboxStatus.Sending)

  /** A caller's discard of a row that waits. */
  @Operation
  suspend fun discard(@Param(name = "id") id: Int): Boolean =
    store.update(row(id, OutboxStatus.Discarded), expected = OutboxStatus.Queued)

  @Operation
  suspend fun head(@Param(name = "key") key: Int): String? = store.head("key$key")?.describe()

  @Operation
  suspend fun owed(@Param(name = "key") key: Int): List<String> =
    store.owed("key$key").map { it.describe() }

  @Operation(runOnce = true) fun clear() = store.clear()

  @Test
  fun `every write and read of an in-memory outbox store is one step`() {
    // Half the usual scenarios. The store's map edits are slow under the checker, and a write that
    // isn't one step fails within the first few.
    checkStructure(this::class) { randomScenarios = 10 }
  }

  // The store matches a row by id and copies the status, so the key here is never read
  private fun row(id: Int, status: OutboxStatus) =
    OutboxEntry(EntryId("id$id"), "", PAYLOAD, status)

  private fun OutboxEntry<String>.describe() = "${id.value} $key $status"

  private companion object {
    const val PAYLOAD = "payload"
  }
}
