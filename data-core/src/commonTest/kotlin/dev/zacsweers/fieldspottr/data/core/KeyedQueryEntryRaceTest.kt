// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import assertk.assertions.isIn
import dev.zacsweers.fieldspottr.data.core.impl.keysHeld
import dev.zacsweers.fieldspottr.data.core.testing.RaceLog
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred

/**
 * Two saves on one key of a keyed set, as the set builds and drops the key's query, in any order of
 * their threads. Each save adds to the stored text, so an edit goes missing when two queries serve
 * the key at once.
 */
class KeyedQueryEntryRaceTest {
  @Test
  fun `a save that arrives as its key is dropped still holds up the next one`() = raceTest {
    val failures = TestFailures()
    val data = DataScope.Factory(onFailure = failures, clock = clock).create(scope)
    val stores = QueryStore.inMemoryByKey<String, String>()
    val values = data.keyed(stores, Freshness.NeverStale) { it }
    val started = RaceLog<String>()
    val open = CompletableDeferred(Unit)
    val release = CompletableDeferred<Unit>()

    // Nothing holds this one, so when it runs first its end drops the key's query, unless the held
    // save took a hold in time. It starts in an actor since the query keys its commands by a plain
    // object, whose hash differs between the scenario and the actors.
    val passing = actor { values.save("k") { append("a", started, open) } }
    val held = actor { values.save("k") { append("b", started, release) } }

    after {
      assertThat(held.result.state.value).isEqualTo(OperationState.Running)
      assertThat(values.keysHeld).isEqualTo(1)

      // Goes to the query that runs the held save, whichever one that is, and waits behind it
      val next = values.save("k") { append("c", started, open) }
      idle()
      assertThat(started.all).doesNotContain("c")

      val _ = release.complete(Unit)
      idle()
      listOf(passing.result, held.result, next).forEach {
        assertThat(it.state.value).isEqualTo(OperationState.Succeeded)
      }
      assertThat(stores("k").data.value?.value).isIn("abc", "bac")
      assertThat(values.keysHeld).isEqualTo(0)
      failures.assertNone()
    }
  }

  /** Reads what's stored, waits for [release], and answers with [text] added to what it read. */
  private suspend fun SaveScope<String>.append(
    text: String,
    started: RaceLog<String>,
    release: CompletableDeferred<Unit>,
  ): String {
    started.add(text)
    val stored = current()?.value.orEmpty()
    release.await()
    return stored + text
  }
}
