// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch

/** Edits and flushes of a caching store against its saver, in every order of their threads. */
class CachingQueryStoreRaceTest {
  @Test
  fun `of two callers that edit and flush at once each finds its edit or a later one saved`() =
    raceTest {
      val failures = TestFailures()
      val data = DataScope.Factory(onFailure = failures, clock = clock).create(scope)
      val backing = QueryStore.inMemory<String>()
      val store = backing.cachedIn(data)
      idle()
      // Each caller returns what the backing store held when its flush returned
      val callers =
        listOf("a", "b").associateWith { value ->
          actor {
            store.write(value, clock.now())
            store.flush()
            backing.data.value?.value
          }
        }

      after {
        // The edits run one at a time, so memory ends with the later one
        val last = store.snapshot.value
        assertThat(last).isNotNull()
        // No edit follows it, so its caller must have seen this one. The other may see either.
        assertThat(callers.getValue(checkNotNull(last)).result).isEqualTo(last)
        callers.values.forEach { assertThat(it.result).isNotNull() }
        assertThat(backing.data.value?.value).isEqualTo(last)
        failures.assertNone()
      }
    }

  @Test
  fun `flush waits for an edit made while the saver takes the edit before it`() = raceTest {
    val failures = TestFailures()
    val data = DataScope.Factory(onFailure = failures, clock = clock).create(scope)
    val backing = QueryStore.inMemory<String>()
    val release = CompletableDeferred<Unit>()
    val slowToSave =
      QueryStore.of(
        backing.data,
        write = { fetched, keepsStored ->
          release.await()
          backing.writeFetched(fetched, keepsStored)
        },
        clear = { keepsStored -> backing.clearFetched(keepsStored) },
        invalidate = { backing.invalidate() },
      )
    val store = slowToSave.cachedIn(data)
    idle()
    // The saver waits in the first save, so the second edit is still queued
    listOf("first", "second").forEach { value ->
      val _ = scope.launch { store.write(value, clock.now()) }
      idle()
    }

    // The saver ends the first save here and takes the second edit
    val _ = actor { release.complete(Unit) }
    val editor = actor {
      store.write("third", clock.now())
      store.flush()
      backing.data.value?.value
    }

    after {
      assertThat(editor.result).isEqualTo("third")
      assertThat(store.snapshot.value).isEqualTo("third")
      failures.assertNone()
    }
  }

  @Test
  fun `flush saves an edit made while the load finishes`() = raceTest {
    val failures = TestFailures()
    val data = DataScope.Factory(onFailure = failures, clock = clock).create(scope)
    val backing = QueryStore.inMemory(Fetched("stored", clock.now()))
    val loaded = CompletableDeferred<Unit>()
    val slowToLoad =
      QueryStore.of(
        flow {
          loaded.await()
          emitAll(backing.data)
        },
        write = { fetched, keepsStored -> backing.writeFetched(fetched, keepsStored) },
        clear = { keepsStored -> backing.clearFetched(keepsStored) },
        invalidate = { backing.invalidate() },
      )
    val store = slowToLoad.cachedIn(data)
    idle()

    val _ = actor { loaded.complete(Unit) }
    val editor = actor {
      store.write("edited", clock.now())
      store.flush()
      backing.data.value?.value
    }

    after {
      assertThat(editor.result).isEqualTo("edited")
      assertThat(store.snapshot.value).isEqualTo("edited")
      failures.assertNone()
    }
  }
}
