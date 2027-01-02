// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.isEqualTo
import dev.zacsweers.fieldspottr.data.core.testing.RaceLog
import dev.zacsweers.fieldspottr.data.core.testing.RaceScope
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.updateAndFetch
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch

/**
 * A query's save beside the send and commit of a change to the same value. The two requests always
 * overlap, so the store can't tell which one the server took last. The save's answer and the
 * change's commit land in either order.
 */
@OptIn(ExperimentalAtomicApi::class)
class OptimisticSaveChangeRaceTest {
  // Lincheck 4.0 can't rewrite the reader that every outbox handle starts, so the checker would try
  // no thread switch inside it. This one runs as rounds everywhere.
  @Test
  fun `a save that overlaps an acknowledged change keeps the change and ends stale`() =
    raceTest(modelChecked = false) {
      val race = Requests(this)
      val rows =
        race.run(
          SavedTags,
          SavedTags.sender { add, _ ->
            val _ = race.send(add)
          },
        )
      after {
        race.finish()
        // The commit adds the change to the save's answer, or the answer gets it put back
        assertThat(rows.data.value?.value).isEqualTo(SAVED + "b")
        assertThat(rows.data.value?.invalidated).isEqualTo(true)
      }
    }

  // Runs as rounds for the same reason as the race above
  @Test
  fun `a save that overlaps a change with an answer keeps that answer and ends stale`() =
    raceTest(modelChecked = false) {
      val race = Requests(this)
      val rows = race.run(SavedReplyingTags, SavedReplyingTags.sender { add, _ -> race.send(add) })
      after {
        race.finish()
        // The save began before the send ended, so the send's answer is the newer one
        assertThat(rows.data.value?.value).isEqualTo(race.answers.all.single())
        assertThat(rows.data.value?.invalidated).isEqualTo(true)
      }
    }

  /** The server's tag list, which a change adds to and a save replaces, and the two requests. */
  private class Requests(private val race: RaceScope) {
    private val failures = TestFailures()
    private val server = AtomicReference(listOf("a"))
    // Each request waits until the other one has begun, so they always overlap
    private val sending = CompletableDeferred<Unit>()
    private val saving = CompletableDeferred<Unit>()
    // Holds the first write of the base, and with it the lock that the key's writers take turns on
    private val firstWrite = CompletableDeferred<Unit>()
    private val handles = RaceLog<Operation>()
    /** What the server answered to each send. */
    val answers = RaceLog<List<String>>()

    suspend fun send(add: Add): List<String> {
      val _ = sending.complete(Unit)
      saving.await()
      val answer = server.updateAndFetch { it + add.tag }
      answers.add(answer)
      return answer
    }

    private suspend fun save(): List<String> {
      val _ = saving.complete(Unit)
      sending.await()
      server.store(SAVED)
      return SAVED
    }

    /** Adds the actors, for a change that [sender] sends. Returns the base row's store. */
    fun run(
      key: OutboxKey<Add, List<String>>,
      sender: OutboxSender<Add>,
    ): InMemoryQueryStore<List<String>> {
      val rows = QueryStore.inMemory(Fetched(listOf("a"), race.clock.now()))
      val base =
        object : QueryStore<List<String>> by rows {
          override suspend fun writeFetched(
            fetched: Fetched<List<String>>,
            keepsStored: KeepsStored,
          ) {
            firstWrite.await()
            rows.writeFetched(fetched, keepsStored)
          }
        }
      val data =
        DataScope.Factory(onFailure = failures, clock = race.clock)
          .create(race.scope, setOf(sender))
      val store = data.optimisticStore(key, base = base, apply = ::addOnce)
      val query = data.query(store, Freshness.NeverStale) { error("Nothing fetches here") }
      // A slow write of the row that's there already. The commit and the save's answer both queue
      // behind it, so each one finds out about the other only once it has its turn.
      val _ =
        race.scope.launch { store.writeFetched(checkNotNull(rows.data.value)) { _, _ -> false } }
      race.idle()

      val _ = race.actor { handles.add(query.mutate(Add("b"))) }
      val _ = race.actor { handles.add(query.save { save() }) }
      return rows
    }

    /** Lets the writers go on, and checks that the change and the save both succeed. */
    fun finish() {
      val _ = firstWrite.complete(Unit)
      race.idle()
      assertThat(handles.all.map { it.state.value })
        .isEqualTo(listOf(OperationState.Succeeded, OperationState.Succeeded))
      failures.assertNone()
    }
  }

  private companion object {
    val SAVED = listOf("a", "s")
  }
}

/** The tag list's outbox, whose server only acknowledges. */
private val SavedTags = OutboxKey<Add>("savedTags")

/** The tag list's outbox, whose server answers with the list it holds. */
private val SavedReplyingTags = OutboxKey.replying<Add, List<String>>("savedReplyingTags")
