// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.examples

import dev.zacsweers.fieldspottr.data.core.DataScope
import dev.zacsweers.fieldspottr.data.core.Fetched
import dev.zacsweers.fieldspottr.data.core.Freshness
import dev.zacsweers.fieldspottr.data.core.OutboxKey
import dev.zacsweers.fieldspottr.data.core.QueryStore
import dev.zacsweers.fieldspottr.data.core.awaitOrThrow
import dev.zacsweers.fieldspottr.data.core.combineQueries
import dev.zacsweers.fieldspottr.data.core.mapState
import dev.zacsweers.fieldspottr.data.core.refresh
import dev.zacsweers.fieldspottr.data.core.sender
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable

class QueryExamplesTest {
  private data class Settings(val name: String, val notifications: Boolean)

  @Serializable private data class ChangeNotifications(val enabled: Boolean)

  @Test
  fun `save a full response and queue a partial change on the same query`() = runTest {
    var server = Settings("Alex", false)
    val online = MutableStateFlow(false)
    val key = OutboxKey<ChangeNotifications>("notifications")
    val sender = key.sender { change, _ ->
      server = server.copy(notifications = change.enabled)
    }
    val data =
      DataScope.Factory(onFailure = { throw it }, online = online)
        .create(backgroundScope, setOf(sender))
    val base = QueryStore.inMemory<Settings>()
    val store =
      data.optimisticStore(
        key,
        base,
        apply = { current, change ->
          current?.copy(notifications = change.enabled)
        },
      )
    val settings = data.query(store, Freshness.staleAfter(15.minutes)) { server }
    settings
      .save {
        server = server.copy(name = "Sam")
        server
      }
      .awaitOrThrow()
    val change = settings.mutate(ChangeNotifications(true))
    change.stored.awaitOrThrow()
    assertEquals(Settings("Sam", true), settings.state.first().value)
    assertEquals(Settings("Sam", false), server)
    assertEquals(change.id, settings.pending.first().single().id)
    online.value = true
    change.awaitOrThrow()
    assertTrue(server.notifications)
    base.data.first { it?.value == server }
  }

  @Test
  fun `combine independent sources without changing their freshness or losing missing values`() =
    runTest {
      val data = DataScope(backgroundScope) { throw it }
      val profile = data.query(QueryStore.inMemory<String>(), Freshness.NeverStale) { "Sam" }
      val alerts = data.query(QueryStore.inMemory<Boolean>(), Freshness.AlwaysStale) { true }
      val screen = combineQueries(profile, alerts) { person, preferences -> person to preferences }
      val title = screen.mapState { (person, preferences) ->
        person.value?.let {
          if (preferences.value == true) {
            "$it (alerts on)"
          } else {
            it
          }
        }
      }
      assertEquals(null, title.state.first())
      screen.refresh().awaitOrThrow()
      assertEquals("Sam (alerts on)", title.state.first())
      screen.invalidate().awaitOrThrow()
      assertTrue(screen.state.first().second.fetched!!.invalidated)
    }

  @Test
  fun `a custom store checks and writes in one update`() = runTest {
    val row = MutableStateFlow<Fetched<Int>?>(null)
    val store =
      QueryStore.of(
        data = row,
        write = { next, keep ->
          row.update { old ->
            if (old != null && keep(old.fetchedAt, old.invalidated)) {
              old
            } else {
              next
            }
          }
        },
        clear = { keep ->
          row.update { old -> old?.takeIf { keep(it.fetchedAt, it.invalidated) } }
        },
        invalidate = { row.update { it?.copy(invalidated = true) } },
      )
    store.write(Fetched(42, null))
    store.writeFetched(Fetched(0, null)) { _, _ -> true }
    store.invalidate()
    assertEquals(Fetched(42, null, invalidated = true), row.value)
    store.clear()
    assertEquals(null, row.value)
  }
}
