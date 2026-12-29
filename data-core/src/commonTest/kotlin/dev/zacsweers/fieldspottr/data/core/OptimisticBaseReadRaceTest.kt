// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import dev.zacsweers.fieldspottr.data.core.testing.RaceLog
import dev.zacsweers.fieldspottr.data.core.testing.RaceScope
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/**
 * A view's older read of the base row beside the read that a landing starts. The older one took a
 * value before the commit's write and delivers it late, like a query on a busy database.
 */
@OptIn(ExperimentalAtomicApi::class)
class OptimisticBaseReadRaceTest {
  // Lincheck 4.0 can't rewrite the reader that every outbox handle starts, so the checker would try
  // no thread switch inside it. This one runs as rounds everywhere.
  @Test
  fun `an older read that delivers beside the one a landing starts never replaces its row`() =
    raceTest(modelChecked = false) {
      LateRead(this, releasedBy = Release.NewerRead).race()
    }

  // Runs as rounds for the same reason as the race above
  @Test
  fun `an older read that delivers beside a landing never takes the change out of the view`() =
    raceTest(modelChecked = false) {
      LateRead(this, releasedBy = Release.CommitWrite).race()
    }

  /** What lets the older read deliver the value it holds. */
  private enum class Release {
    /** The commit's write returned, and its landing comes next. */
    CommitWrite,
    /** The read that the landing started took its first value. */
    NewerRead,
  }

  /**
   * A tag list with one live view, whose read of the base holds the row `[a, y]`. One actor lands a
   * change that adds `b`, and another writer adds `z` to the row.
   */
  private class LateRead(private val race: RaceScope, private val releasedBy: Release) {
    private val failures = TestFailures()
    private val rows = QueryStore.inMemory(Fetched(listOf("a"), race.clock.now()))
    private val holding = AtomicBoolean(false)
    private val release = CompletableDeferred<Unit>()
    private val delivered = AtomicBoolean(false)
    /** How many collections of the base run now. */
    private val readers = AtomicInt(0)

    private val base =
      object : QueryStore<List<String>> by rows {
        override val data: Flow<Fetched<List<String>>?> = flow {
          val _ = readers.incrementAndFetch()
          try {
            var isFirst = true
            rows.data.collect { row ->
              val landed = "b" in row?.value.orEmpty()
              if (!isFirst && !landed && holding.compareAndSet(false, true)) {
                release.await()
                emit(row)
                delivered.store(true)
              } else {
                if (landed && isFirst && releasedBy == Release.NewerRead) {
                  val _ = release.complete(Unit)
                  emit(row)
                  // Works on for a moment without suspending, so the older read can deliver before
                  // the view knows that this one started. Bounded, since that read may be gone.
                  var spins = 0
                  while (!delivered.load() && spins < MAX_SPINS) {
                    spins++
                  }
                } else {
                  emit(row)
                }
              }
              isFirst = false
            }
          } finally {
            val _ = readers.decrementAndFetch()
          }
        }

        override suspend fun writeFetched(
          fetched: Fetched<List<String>>,
          keepsStored: KeepsStored,
        ) {
          rows.writeFetched(fetched, keepsStored)
          if (releasedBy == Release.CommitWrite) {
            val _ = release.complete(Unit)
            yield()
          }
        }
      }

    /** Adds the actors and the property. */
    fun race() {
      val data =
        DataScope.Factory(onFailure = failures, clock = race.clock)
          .create(race.scope, setOf(BaseReadTags.sender { _, _ -> }))
      val query =
        data.query(
          data.optimisticStore(BaseReadTags, base = base, apply = ::addOnce),
          Freshness.NeverStale,
        ) {
          error("Nothing fetches here")
        }
      val seen = RaceLog<QueryState<List<String>>>()
      val collector = race.scope.launch { query.state.collect { seen.add(it) } }
      race.idle()
      rows.update { it?.copy(value = it.value + "y") }
      race.idle()
      check(holding.load()) { "The view's read holds the row it took" }

      val change = race.actor { query.mutate(Add("b")) }
      val _ = race.actor { rows.update { it?.copy(value = it.value + "z") } }

      race.after {
        assertThat(change.result.state.value).isEqualTo(OperationState.Succeeded)
        val row = checkNotNull(rows.data.value)
        assertThat(row.value).contains("b")
        assertThat(seen.all.last().fetched).isEqualTo(row)
        assertThat(seen.all.last().isSaving).isFalse()
        val shown = seen.all.map { it.value.orEmpty() }
        assertThat(shown.dropWhile { "b" !in it }.filter { "b" !in it }).isEmpty()

        assertThat(readers.load()).isEqualTo(1)
        collector.cancel()
        race.idle()
        assertThat(readers.load()).isEqualTo(0)
        failures.assertNone()
      }
    }
  }

  private companion object {
    const val MAX_SPINS = 100_000
  }
}

private val BaseReadTags = OutboxKey<Add>("baseReadTags")
