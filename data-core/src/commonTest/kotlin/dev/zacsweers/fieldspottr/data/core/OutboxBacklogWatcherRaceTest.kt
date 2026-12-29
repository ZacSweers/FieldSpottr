// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import dev.zacsweers.fieldspottr.data.core.testing.RaceScope
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.TestSend
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * The backlog report of a command that wrote a row beside the reports of the outbox's watcher, in
 * any order of their threads.
 */
class OutboxBacklogWatcherRaceTest {
  // Lincheck 4.0 can't rewrite the reader that every outbox handle starts, so the checker would try
  // no thread switch inside it. This one runs as rounds everywhere.
  @Test
  fun `the backlog ends empty when a row sends before its insert returns`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val send = TestSend<String>()
      val factory = DataScope.Factory(onFailure = failures, clock = clock)
      val rows = InsertReturnsOnceSent(inMemoryOutboxStore<String>())
      val data = factory.create(scope, setOf(Changes.sender(store = rows, send = send)))
      val outbox = data.outbox(Changes)
      // The watcher finds the row on its own from here, and its drain sends the row
      idle()

      // The enqueue reports work as its insert returns, just as the watcher reads that none is left
      val stored = actor { outbox.enqueue("a").stored.await() }

      after {
        assertThat(stored.result).isEqualTo(OperationState.Succeeded)
        assertThat(send.sent).containsExactly("a")
        assertThat(currentBacklog(factory)).isEqualTo(OutboxBacklog.Empty)
        failures.assertNone()
      }
    }

  /** [rows] whose insert stores its row at once and returns once that row is marked Sent. */
  @OptIn(DelicateDataLayerApi::class)
  private class InsertReturnsOnceSent(private val rows: OutboxStore<String>) :
    OutboxStore<String> by rows {
    private val sent = CompletableDeferred<Unit>()

    override suspend fun insert(id: EntryId, key: String, payload: String, rejectKey: String?) {
      rows.insert(id, key, payload, rejectKey)
      sent.await()
    }

    override suspend fun update(entry: OutboxEntry<String>, expected: OutboxStatus): Boolean {
      val wrote = rows.update(entry, expected)
      if (entry.status == OutboxStatus.Sent) {
        val _ = sent.complete(Unit)
      }
      return wrote
    }
  }

  /** What a new collector of the factory's backlog sees first, or null when it sees nothing. */
  private fun RaceScope.currentBacklog(factory: DataScope.Factory): OutboxBacklog? {
    val seen = CompletableDeferred<OutboxBacklog>()
    val _ = scope.launch { seen.complete(factory.backlog.first()) }
    idle()
    return if (seen.isCompleted) {
      seen.getCompleted()
    } else {
      null
    }
  }

  private companion object {
    val Changes = OutboxKey<String>("changes")
  }
}
