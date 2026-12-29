// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import dev.zacsweers.fieldspottr.data.core.testing.RaceLog
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.test.Test
import kotlinx.coroutines.launch

/**
 * Capped in-memory stores while a collector comes or goes as another key's write passes the cap, in
 * every order of their threads.
 */
class InMemoryQueryStoreRaceTest {
  @Test
  fun `a key whose collector saw its value keeps it while a write passes the cap`() = raceTest {
    val stores = QueryStore.inMemoryByKey<String, Int>(maxEntries = 1)
    stores("a").update { Fetched(1, clock.now()) }
    val seen = RaceLog<Fetched<Int>?>()

    val _ = actor { stores("a").data.collect { seen.add(it) } }
    val _ = actor { stores("b").update { Fetched(2, clock.now()) } }

    after {
      val first = seen.all.first()
      if (first != null) {
        // The collector counted before its first read, so the write couldn't drop its key
        assertThat(seen.all).containsExactly(first)
        assertThat(stores("a").data.value).isNotNull()
      } else {
        // The write dropped the key before the collector came
        assertThat(stores("a").data.value).isNull()
      }
      assertThat(stores("b").data.value?.value).isEqualTo(2)
    }
  }

  @Test
  fun `a collector that leaves as another key is written leaves one value`() = raceTest {
    val stores = QueryStore.inMemoryByKey<String, Int>(maxEntries = 1)
    stores("a").update { Fetched(1, clock.now()) }
    val collector = scope.launch { stores("a").data.collect {} }
    // Counted as a collector before the race starts
    idle()

    val _ = actor { collector.cancel() }
    val _ = actor { stores("b").update { Fetched(2, clock.now()) } }

    after {
      // Whichever came first, the store is back within its cap and keeps the newer value
      assertThat(stores.isCollected("a")).isFalse()
      assertThat(stores.size).isEqualTo(1)
      assertThat(stores("b").data.value?.value).isEqualTo(2)
    }
  }
}
