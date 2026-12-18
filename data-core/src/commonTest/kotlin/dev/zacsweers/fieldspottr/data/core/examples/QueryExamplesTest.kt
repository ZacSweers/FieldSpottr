// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.examples

import dev.zacsweers.fieldspottr.data.core.DataScope
import dev.zacsweers.fieldspottr.data.core.Fetched
import dev.zacsweers.fieldspottr.data.core.Freshness
import dev.zacsweers.fieldspottr.data.core.Operation
import dev.zacsweers.fieldspottr.data.core.OutboxKey
import dev.zacsweers.fieldspottr.data.core.QueryStore
import dev.zacsweers.fieldspottr.data.core.awaitOrThrow
import dev.zacsweers.fieldspottr.data.core.combineQueries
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
