// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.hasSize
import assertk.assertions.isEqualTo
import assertk.assertions.isSameInstanceAs
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.Test
import kotlinx.serialization.builtins.serializer

/** Callers that open one outbox store name at once, in every order of their threads. */
@OptIn(ExperimentalAtomicApi::class)
class OutboxStoresRaceTest {
  @Test
  fun `two callers that open one store name at once share one store`() = raceTest {
    val registry = OutboxStoreRegistry<OutboxStore<*>>()
    val created = AtomicInt(0)
    val openers =
      List(2) {
        actor {
          registry.open("drafts", String.serializer()) {
            val _ = created.incrementAndFetch()
            inMemoryOutboxStore<String>()
          }
        }
      }

    after {
      assertThat(openers[0].result).isSameInstanceAs(openers[1].result)
      assertThat(created.load()).isEqualTo(1)
      assertThat(registry.stores).hasSize(1)
    }
  }
}
