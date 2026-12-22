// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.examples

import dev.zacsweers.fieldspottr.data.core.DataScope
import dev.zacsweers.fieldspottr.data.core.Fetched
import dev.zacsweers.fieldspottr.data.core.Freshness
import dev.zacsweers.fieldspottr.data.core.Operation
import dev.zacsweers.fieldspottr.data.core.OperationState
import dev.zacsweers.fieldspottr.data.core.OutboxKey
import dev.zacsweers.fieldspottr.data.core.QueryStore
import dev.zacsweers.fieldspottr.data.core.awaitOrThrow
import dev.zacsweers.fieldspottr.data.core.combineQueries
import dev.zacsweers.fieldspottr.data.core.fetchIfStale
import dev.zacsweers.fieldspottr.data.core.mapState
import dev.zacsweers.fieldspottr.data.core.refresh
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runCurrent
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
  fun `a completed task counts once in a school refresh that overlaps it`() = runTest {
    val api = SchoolsApi()
    val data = DataScope(backgroundScope) { throw it }
    val repository = TaskRepository(data, api)
    repository.tasks.refresh(1).awaitOrThrow()
    repository.schools.refresh(1).awaitOrThrow()
    // A refresh of the schools asks the server before the task is done
    val answer = CompletableDeferred<Unit>()
    api.beforeAnswer = { answer.await() }
    val refresh = repository.schools.refresh(1)
    runCurrent()

    val completion = repository.completeTask(7)
    runCurrent()
    api.beforeAnswer = {}
    answer.complete(Unit)
    completion.awaitOrThrow()
    refresh.awaitOrThrow()

    // The refresh asked again after the write, so the completion counts once
    assertEquals(1, repository.schools.state(1).first().value?.single()?.completions)
    assertEquals(true, repository.tasks.state(1).first().value?.single()?.done)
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

  @Test
  fun `print a document revision once its save is stored`() = runTest {
    val api = DocumentsApi()
    val printer = Printer()
    val repository = DocumentRepository(DataScope(backgroundScope) { throw it }, api, printer)
    val revision = Revision(2, "Second draft")
    repository.saveAndPrint(revision).awaitOrThrow()
    assertEquals(revision, repository.documents.state.first().value)
    assertEquals(listOf(revision), printer.printed)
  }

  @Test
  fun `a preference that already has the wanted value sends nothing`() = runTest {
    val api = PreferenceApi()
    val repository = PreferenceRepository(DataScope(backgroundScope) { throw it }, api)
    repository.preference.refresh().awaitOrThrow()
    val on = repository.setEnabled(true)
    val again = repository.setEnabled(true)
    on.awaitOrThrow()
    assertEquals(OperationState.Cancelled, again.await())
    assertEquals(listOf(true), api.updates)
  }

  @Test
  fun `turning a preference on and quickly off again sends both`() = runTest {
    val api = PreferenceApi()
    val repository = PreferenceRepository(DataScope(backgroundScope) { throw it }, api)
    repository.preference.refresh().awaitOrThrow()
    val on = repository.setEnabled(true)
    val off = repository.setEnabled(false)
    on.awaitOrThrow()
    off.awaitOrThrow()
    assertEquals(listOf(true, false), api.updates)
    assertEquals(Preference(false), repository.preference.state.first().value)
  }

  /** The server applied the "on" while the stored value still says off, so no edit may skip. */
  @Test
  fun `a preference is sent again after a save that lost its answer`() = runTest {
    val api = PreferenceApi()
    val failures = mutableListOf<Throwable>()
    val repository = PreferenceRepository(DataScope(backgroundScope) { failures += it }, api)
    repository.preference.refresh().awaitOrThrow()
    api.losesAnswer = true
    val lost = repository.setEnabled(true).await()
    val retried = repository.setEnabled(true).await()
    assertEquals(failures.map { OperationState.Failed(it) }, listOf(lost, retried))
    api.losesAnswer = false
    repository.setEnabled(false).awaitOrThrow()
    assertEquals(listOf(true, true, false), api.updates)
    assertEquals(Preference(false), repository.preference.state.first().value)
  }

  @Test
  fun `two quick theme edits both reach a server that checks versions`() = runTest {
    val api = AppearanceApi()
    val repository = AppearanceRepository(DataScope(backgroundScope) { throw it }, api)
    val dark = repository.setTheme("dark")
    val light = repository.setTheme("light")
    dark.awaitOrThrow()
    light.awaitOrThrow()
    assertEquals(Appearance("light", fontSize = 12, version = 3), api.latest)
    assertEquals(api.latest, repository.appearance.state.first().value)
  }

  @Test
  fun `a theme edit keeps what another device changed`() = runTest {
    val api = AppearanceApi()
    val failures = mutableListOf<Throwable>()
    val repository = AppearanceRepository(DataScope(backgroundScope) { failures += it }, api)
    repository.appearance.refresh().awaitOrThrow()
    // Another device edits the font size, and the stored value still counts as fresh
    api.latest = Appearance("system", fontSize = 16, version = 2)
    val rejected = repository.setTheme("dark").await()
    assertEquals(OperationState.Failed(failures.single()), rejected)
    // The failed save marked the value stale, so the next edit loads it first
    repository.setTheme("dark").awaitOrThrow()
    assertEquals(Appearance("dark", fontSize = 16, version = 3), api.latest)
  }

  @Test
  fun `a theme edit is sent from the stored version when the fetch before it fails`() = runTest {
    val api = AppearanceApi()
    val failures = mutableListOf<Throwable>()
    val repository = AppearanceRepository(DataScope(backgroundScope) { failures += it }, api)
    repository.appearance.refresh().awaitOrThrow()
    repository.appearance.invalidate().awaitOrThrow()
    api.failsToLoad = true
    repository.setTheme("dark").awaitOrThrow()
    assertEquals(1, failures.size)
    assertEquals(Appearance("dark", fontSize = 12, version = 2), api.latest)
  }
}

private data class Task(val id: Int, val schoolIds: Set<Int>, val done: Boolean)

private data class School(val id: Int, val completions: Int)

private val FRESHNESS = Freshness.staleAfter(15.minutes)

/** A server with a page of tasks and a page of schools. A completed task counts in its schools. */
private class SchoolsApi {
  private var tasks = listOf(Task(7, schoolIds = setOf(1), done = false))
  private var schools = listOf(School(1, completions = 0))

  /** Runs after a request reads the server and before it answers, like a slow network. */
  var beforeAnswer: suspend () -> Unit = {}

  suspend fun tasks(page: Int): List<Task> = tasks.also { beforeAnswer() }

  suspend fun schools(page: Int): List<School> = schools.also { beforeAnswer() }

  fun completeTask(id: Int): Task {
    val task = tasks.first { it.id == id }.copy(done = true)
    tasks = tasks.map {
      if (it.id == id) {
        task
      } else {
        it
      }
    }
    schools = schools.map {
      if (it.id in task.schoolIds) {
        it.copy(completions = it.completions + 1)
      } else {
        it
      }
    }
    return task
  }
}

private data class Revision(val number: Int, val text: String)

/** A server that keeps the newest revision of one document. */
private class DocumentsApi {
  private var latest = Revision(1, "First draft")

  fun load(): Revision = latest

  fun save(revision: Revision): Revision {
    latest = revision
    return latest
  }
}

/** Records what it printed. */
private class Printer {
  val printed = mutableListOf<Revision>()

  fun print(revision: Revision) {
    printed += revision
  }
}

/** One document whose saved revisions print once their answer is stored. */
private class DocumentRepository(
  data: DataScope,
  private val api: DocumentsApi,
  private val printer: Printer,
) {
  val documents = data.query(QueryStore.inMemory<Revision>(), FRESHNESS) { api.load() }

  /** The handle settles once the revision is stored and printed. */
  @IgnorableReturnValue
  fun saveAndPrint(revision: Revision): Operation =
    documents.save(afterSave = { printer.print(revision) }) { api.save(revision) }
}

private data class Preference(val enabled: Boolean)

/** A server with one preference. It records each update that it applied. */
private class PreferenceApi {
  private var latest = Preference(false)
  val updates = mutableListOf<Boolean>()

  /** Whether the connection drops after the server applied an update. */
  var losesAnswer = false

  fun load(): Preference = latest

  fun updatePreference(enabled: Boolean): Preference {
    updates += enabled
    latest = Preference(enabled)
    check(!losesAnswer) { "The connection dropped" }
    return latest
  }
}

/** A toggle that sends only when the stored value differs or might be out of date. */
private class PreferenceRepository(data: DataScope, private val api: PreferenceApi) {
  val preference = data.query(QueryStore.inMemory<Preference>(), FRESHNESS) { api.load() }

  fun setEnabled(enabled: Boolean): Operation = preference.save {
    val known = current()?.takeUnless { it.invalidated }
    if (known?.value?.enabled == enabled) {
      skip()
    }
    api.updatePreference(enabled)
  }
}

private data class Appearance(val theme: String, val fontSize: Int, val version: Int)

/** A server that replaces the settings only for an edit of their latest version. */
private class AppearanceApi {
  var latest = Appearance("system", fontSize = 12, version = 1)
  var failsToLoad = false

  fun load(): Appearance {
    check(!failsToLoad) { "Offline" }
    return latest
  }

  fun replace(edited: Appearance): Appearance {
    check(edited.version == latest.version) { "Version ${edited.version} is old" }
    latest = edited.copy(version = edited.version + 1)
    return latest
  }
}

/** Settings whose edits start from the stored value, so the server has to check the version. */
private class AppearanceRepository(data: DataScope, private val api: AppearanceApi) {
  val appearance = data.query(QueryStore.inMemory<Appearance>(), FRESHNESS) { api.load() }

  fun setTheme(theme: String): Operation {
    // Tries to load an empty or stale store before the save reads it
    appearance.fetchIfStale()
    return appearance.save {
      val stored = current()?.value ?: error("The settings have not loaded")
      // The server rejects an old stored.version, like after an edit on another device
      api.replace(stored.copy(theme = theme))
    }
  }
}

/**
 * Tasks and schools in one group. Completing a task edits the stored rows of both, so the counts
 * show at once and survive a failed refresh. The group makes a school refresh that overlaps the
 * write ask again, so its answer never counts the completion a second time.
 */
private class TaskRepository(private val data: DataScope, private val api: SchoolsApi) {
  private val counts = data.newQueryGroup()
  private val taskRows = QueryStore.inMemoryByKey<Int, List<Task>>()
  private val schoolRows = QueryStore.inMemoryByKey<Int, List<School>>()
  val tasks = data.keyed(taskRows, FRESHNESS, group = counts, fetch = api::tasks)
  val schools = data.keyed(schoolRows, FRESHNESS, group = counts, fetch = api::schools)

  @IgnorableReturnValue
  fun completeTask(id: Int): Operation =
    data.write(counts) {
      val task = api.completeTask(id)
      taskRows(1).update { rows ->
        rows?.copy(
          value =
            rows.value.map {
              if (it.id == id) {
                task
              } else {
                it
              }
            }
        )
      }
      schoolRows(1).update { rows ->
        rows?.copy(
          value =
            rows.value.map {
              if (it.id in task.schoolIds) {
                it.copy(completions = it.completions + 1)
              } else {
                it
              }
            }
        )
      }
    }
}
