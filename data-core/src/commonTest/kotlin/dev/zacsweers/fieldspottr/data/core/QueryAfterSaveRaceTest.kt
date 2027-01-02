// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.containsExactlyInAnyOrder
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import dev.zacsweers.fieldspottr.data.core.testing.RaceLog
import dev.zacsweers.fieldspottr.data.core.testing.RecordingQueryStore
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.yield

/** Saves on one query whose `afterSave` follow-ups run beside later work, in any thread order. */
class QueryAfterSaveRaceTest {
  @Test
  fun `follow-ups run one at a time in the order of their store writes even when one throws`() =
    raceTest {
      val failures = TestFailures()
      val data = DataScope.Factory(onFailure = failures, clock = clock).create(scope)
      val store = RecordingQueryStore<String>()
      val query = data.query(store, Freshness.NeverStale) { error("Nothing fetches here") }
      val thrown = IllegalStateException("The follow-up failed")
      val steps = RaceLog<String>()

      val failing = actor {
        query.save(
          afterSave = {
            steps.add("$FAILING starts")
            yield()
            steps.add("$FAILING ends")
            throw thrown
          }
        ) {
          FAILING
        }
      }
      val healthy = actor {
        query.save(
          afterSave = {
            steps.add("$HEALTHY starts")
            yield()
            steps.add("$HEALTHY ends")
          }
        ) {
          HEALTHY
        }
      }

      after {
        val written = store.writes.map { it.value }
        assertThat(written).containsExactlyInAnyOrder(FAILING, HEALTHY)
        assertThat(steps.all).isEqualTo(written.flatMap { listOf("$it starts", "$it ends") })

        val outcome = failing.result.state.value
        assertThat(outcome).isInstanceOf<OperationState.Failed>()
        val cause = (outcome as OperationState.Failed).cause
        assertThat(cause).isInstanceOf<AfterSaveException>()
        assertThat(cause.cause).isEqualTo(thrown)
        assertThat(failures.all).containsExactly(cause)
        assertThat(healthy.result.state.value).isEqualTo(OperationState.Succeeded)
        // The throwing follow-up marks nothing stale
        assertThat(store.calls.last()).isInstanceOf<RecordingQueryStore.Call.Write<String>>()
        assertThat(store.writes.last().invalidated).isFalse()
      }
    }

  @Test
  fun `a follow-up and a later save that fail together are each reported once as actions`() =
    raceTest {
      // Each failure with the handler that heard it, in one log so their order shows too
      val heard = RaceLog<Pair<String, Throwable>>()
      val data =
        DataScope.Factory(
            onFailure = { heard.add(ACTION to it) },
            onFetchFailure = { heard.add(FETCH to it) },
            clock = clock,
          )
          .create(scope)
      // The fetch and the later save throw one instance, so the query can't tell whose failure it
      // reports from the failure alone
      val offline = IllegalStateException("offline")
      val fetched = CompletableDeferred<Unit>()
      val query =
        data.query(QueryStore.inMemory<String>(), Freshness.NeverStale) {
          fetched.complete(Unit)
          throw offline
        }
      val thrown = IllegalStateException("The follow-up failed")
      val release = CompletableDeferred<Unit>()

      val handles = actor {
        val saved =
          query.save(
            afterSave = {
              // Later work never waits for a follow-up, so the refresh gets to its fetch. If it did
              // wait, neither would end, and the property would find the handles unsettled.
              fetched.await()
              release.await()
              throw thrown
            }
          ) {
            HEALTHY
          }
        listOf(saved, query.refresh(), query.save { throw offline })
      }
      // The follow-up can fail at any point from the fetch on
      val _ = actor { release.complete(Unit) }

      after {
        val causes =
          handles.result.map { handle ->
            assertThat(handle.state.value).isInstanceOf<OperationState.Failed>()
            (handle.state.value as OperationState.Failed).cause
          }
        val (followUp, fetch, save) = causes
        assertThat(followUp).isInstanceOf<AfterSaveException>()
        assertThat(followUp.cause).isNotNull().isEqualTo(thrown)
        assertThat(fetch).isEqualTo(offline)
        assertThat(save).isEqualTo(offline)
        // The later save starts only once the refresh reported its failure and gave up its place.
        // So the order tells the two apart, though they threw one instance.
        assertThat(heard.all.filter { it.second === offline })
          .containsExactly(FETCH to offline, ACTION to offline)
        assertThat(heard.all.filter { it.second !== offline }).containsExactly(ACTION to followUp)
      }
    }

  private companion object {
    const val FAILING = "failing"
    const val HEALTHY = "healthy"
    const val ACTION = "action handler"
    const val FETCH = "fetch handler"
  }
}
