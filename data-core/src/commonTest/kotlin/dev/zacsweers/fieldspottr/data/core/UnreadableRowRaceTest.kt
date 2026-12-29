// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import androidx.datastore.core.DataStore
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.containsExactlyInAnyOrder
import assertk.assertions.isEmpty
import assertk.assertions.isNull
import dev.zacsweers.fieldspottr.data.core.testing.RaceScope
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.test.Test
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf

/** Reads that meet rows they can't decode, in every order of the readers' threads. */
class UnreadableRowRaceTest {
  @Test
  fun `two reads that meet an undecodable row at once report it once`() = raceTest {
    val store = storeOf(oldRow("old"))
    val reports = TestFailures()
    val _ = store.reportTo(reports)

    val entries = actor { store.entries().first() }
    val head = actor { store.head("k") }

    after {
      assertThat(entries.result).isEmpty()
      assertThat(head.result).isNull()
      assertThat(reports.ids).containsExactly(EntryId("old"))
    }
  }

  @Test
  fun `a listener that attaches as a read meets undecodable rows hears each one once`() = raceTest {
    val store = storeOf(oldRow("first"), oldRow("second"))
    val reports = TestFailures()

    val entries = actor { store.entries().first() }
    val _ = actor { store.reportTo(reports) }

    after {
      assertThat(entries.result).isEmpty()
      assertThat(reports.ids).containsExactlyInAnyOrder(EntryId("first"), EntryId("second"))
    }
  }

  private fun RaceScope.storeOf(vararg rows: OutboxLog.Row): OutboxStore<String> =
    DataStoreOutboxStore(FixedDataStore(OutboxLog(rows.toList())), UndecodableCodec, clock = clock)

  private fun oldRow(id: String) = OutboxLog.Row(id, key = "k", payload = "old", status = "queued")

  /** Records each report in [reports], as an outbox does with its failure handler. */
  private fun OutboxStore<*>.reportTo(reports: TestFailures): AutoCloseable =
    onUndecodable { id, cause ->
      reports(UnreadableEntryException("changes", id, cause))
    }

  /** The reported rows, oldest report first. */
  private val TestFailures.ids: List<EntryId>
    get() = all.map { (it as UnreadableEntryException).id }
}

/**
 * Decodes nothing. Parsing real JSON has so many steps that the model checker would spend all its
 * schedules there and miss the few that race the report.
 */
private object UndecodableCodec : PayloadCodec<String> {
  override fun encode(payload: String) = payload

  override fun decode(encoded: String): String = throw IllegalArgumentException("Old payload")
}

/**
 * Holds one log in memory for races that only read it. A real DataStore reads its file on threads
 * that the model checker can't follow.
 */
private class FixedDataStore(private val log: OutboxLog) : DataStore<OutboxLog> {
  override val data: Flow<OutboxLog> = flowOf(log)

  override suspend fun updateData(transform: suspend (t: OutboxLog) -> OutboxLog): OutboxLog =
    error("These races only read")
}
