// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isIn
import assertk.assertions.isNotNull
import dev.zacsweers.fieldspottr.data.core.testing.RaceLog
import dev.zacsweers.fieldspottr.data.core.testing.RaceScope
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/**
 * Another writer's edit of the base row beside the commit of a sent change. The edit keeps the
 * row's fetch time. A commit reads the row and writes it in two steps, so it can overwrite an edit
 * that lands between them. An edit made once the write is in stays.
 */
@OptIn(ExperimentalAtomicApi::class)
class OptimisticRowEditRaceTest {
  // Lincheck 4.0 can't rewrite the reader that every outbox handle starts, so the checker would try
  // no thread switch inside it. This one runs as rounds everywhere.
  @Test
  fun `an edit that undoes a change beside its commit leaves the view equal to the row`() =
    raceTest(modelChecked = false) {
      val race = EditRace(this)

      val change = actor { race.query.mutate(Add("b")) }
      val editedAfterWrite = actor { race.edit { it - "b" + "z" } }

      after {
        assertThat(change.result.state.value).isEqualTo(OperationState.Succeeded)
        val row = checkNotNull(race.rows.data.value)
        if (editedAfterWrite.result) {
          assertThat(row.value).isEqualTo(listOf("a", "z"))
        } else {
          // The commit's write replaced the edit, or the edit came right after it
          assertThat(row.value).isIn(listOf("a", "b"), listOf("a", "z"))
        }
        race.assertShows(row)
        race.failures.assertNone()
      }
    }

  // Runs as rounds for the same reason as the race above
  @Test
  fun `a change never leaves the view while another writer edits the row beside its commit`() =
    raceTest(modelChecked = false) {
      val race = EditRace(this)

      val change = actor { race.query.mutate(Add("b")) }
      val editedAfterWrite = actor { race.edit { it + "z" } }

      after {
        assertThat(change.result.state.value).isEqualTo(OperationState.Succeeded)
        val shown = race.seen.all.map { it.value.orEmpty() }
        assertThat(shown.dropWhile { "b" !in it }.filter { "b" !in it }).isEmpty()
        val row = checkNotNull(race.rows.data.value)
        assertThat(row.value).contains("b")
        if (editedAfterWrite.result) {
          assertThat(row.value).isEqualTo(listOf("a", "b", "z"))
        }
        race.assertShows(row)
        race.failures.assertNone()
      }
    }

  /** A tag list over a row that holds `[a]`, with a live collector and a second writer. */
  private class EditRace(private val race: RaceScope) {
    val failures = TestFailures()
    val rows = QueryStore.inMemory(Fetched(listOf("a"), race.clock.now()))
    // Completes once the commit has read the row
    private val commitRead = CompletableDeferred<Unit>()
    private val written = AtomicBoolean(false)

    /** Gives the edit room on both sides of the commit's write. */
    private val base =
      object : QueryStore<List<String>> by rows {
        override suspend fun writeFetched(
          fetched: Fetched<List<String>>,
          keepsStored: KeepsStored,
        ) {
          val _ = commitRead.complete(Unit)
          yield()
          rows.writeFetched(fetched, keepsStored)
          written.store(true)
          yield()
        }
      }
    private val data =
      DataScope.Factory(onFailure = failures, clock = race.clock)
        .create(race.scope, setOf(RaceEditTags.sender { _, _ -> }))
    val query =
      data.query(
        data.optimisticStore(RaceEditTags, base = base, apply = ::addOnce),
        Freshness.NeverStale,
      ) {
        error("Nothing fetches here")
      }
    /** Each state the live collector saw, oldest first. */
    val seen = RaceLog<QueryState<List<String>>>()

    init {
      val _ = race.scope.launch { query.state.collect { seen.add(it) } }
      race.idle()
    }

    /**
     * Waits for the commit's read, then edits the row in one step. Returns whether the commit's
     * write was already in by then.
     */
    suspend fun edit(change: (List<String>) -> List<String>): Boolean {
      commitRead.await()
      val afterWrite = written.load()
      rows.update { it?.copy(value = change(it.value)) }
      return afterWrite
    }

    /** Checks that the live collector and a new one both show [row], with nothing saving. */
    fun assertShows(row: Fetched<List<String>>) {
      val current = CompletableDeferred<QueryState<List<String>>>()
      val _ = race.scope.launch { current.complete(query.state.first()) }
      race.idle()
      for (state in listOf(seen.all.last(), current.getCompleted())) {
        assertThat(state.fetched).isNotNull().isEqualTo(row)
        assertThat(state.isSaving).isFalse()
      }
    }
  }
}

private val RaceEditTags = OutboxKey<Add>("raceEditTags")
