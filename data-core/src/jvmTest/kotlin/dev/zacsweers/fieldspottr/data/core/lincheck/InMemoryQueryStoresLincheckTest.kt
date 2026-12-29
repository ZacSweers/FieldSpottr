// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.lincheck

import dev.zacsweers.fieldspottr.data.core.Fetched
import dev.zacsweers.fieldspottr.data.core.QueryStore
import kotlin.test.Test
import kotlin.time.Instant
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param

/**
 * Checks that each write and read of keyed in-memory query stores is one step in every thread
 * order. The stores hold one entry at most, so a write to one key drops the other key's value while
 * other callers write, edit and read it.
 *
 * Key 1 holds a value from the start, so an edit of it in any scenario has something to change.
 */
@Param(name = "key", gen = IntGen::class, conf = "1:2")
@Param(name = "value", gen = IntGen::class, conf = "1:3")
class InMemoryQueryStoresLincheckTest {
  private val stores = QueryStore.inMemoryByKey<Int, Int>(maxEntries = 1)

  init {
    stores(1).update { Fetched(0, Instant.fromEpochMilliseconds(0)) }
  }

  /** A fetch's write, which keeps a stored value with a later fetch time. */
  @Operation
  suspend fun writeFetched(@Param(name = "key") key: Int, @Param(name = "value") value: Int) {
    val fetchedAt = Instant.fromEpochMilliseconds(value.toLong())
    stores(key).writeFetched(Fetched(value, fetchedAt)) { storedAt, _ ->
      storedAt != null && storedAt > fetchedAt
    }
  }

  /** An edit in place, like an optimistic change. */
  @Operation
  fun add(@Param(name = "key") key: Int, @Param(name = "value") value: Int) =
    stores(key).update { stored -> stored?.copy(value = stored.value + value) }

  @Operation suspend fun invalidate(@Param(name = "key") key: Int) = stores(key).invalidate()

  @Operation
  suspend fun clearFetched(@Param(name = "key") key: Int) =
    stores(key).clearFetched { _, invalidated -> invalidated }

  @Operation fun read(@Param(name = "key") key: Int): String? = stores(key).data.value?.toString()

  @Operation fun size(): Int = stores.size

  @Operation(runOnce = true) fun clear() = stores.clear()

  @Test
  fun `every write and read of capped in-memory query stores is one step`() {
    checkStructure(this::class) {
      // Half the usual, since every scenario now edits and drops a stored value, which is slower
      randomScenarios = 10
      // An edit returns nothing, so only a read after both edits shows a lost one
      addCustomScenario {
        parallel {
          thread { actor(InMemoryQueryStoresLincheckTest::add, 1, 1) }
          thread { actor(InMemoryQueryStoresLincheckTest::add, 1, 1) }
        }
        post { actor(InMemoryQueryStoresLincheckTest::read, 1) }
      }
      // The write drops key 1, and an edit that races it must not put key 1 back. Lincheck allows
      // no post part next to a suspend function, so each thread reads after its own change.
      addCustomScenario {
        parallel {
          thread {
            actor(InMemoryQueryStoresLincheckTest::writeFetched, 2, 1)
            actor(InMemoryQueryStoresLincheckTest::read, 1)
          }
          thread {
            actor(InMemoryQueryStoresLincheckTest::add, 1, 1)
            actor(InMemoryQueryStoresLincheckTest::size)
          }
        }
      }
    }
  }
}
