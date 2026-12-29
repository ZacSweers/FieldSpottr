// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import dev.zacsweers.fieldspottr.data.core.impl.keysHeld
import dev.zacsweers.fieldspottr.data.core.testing.RecordingEventListeners
import dev.zacsweers.fieldspottr.data.core.testing.TestDataScope
import dev.zacsweers.fieldspottr.data.core.testing.assertCancelled
import dev.zacsweers.fieldspottr.data.core.testing.assertFailed
import dev.zacsweers.fieldspottr.data.core.testing.assertRunning
import dev.zacsweers.fieldspottr.data.core.testing.assertSucceeded
import dev.zacsweers.fieldspottr.data.core.testing.testDataScope
import dev.zacsweers.fieldspottr.data.core.testing.testDataScopeFactory
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * The `afterSave` follow-up of [DataQuery.save] and [KeyedDataQueries.save]. A save's command gives
 * up its place on the query's key once the save has succeeded, then runs the follow-up. One handle
 * covers both steps, and the follow-ups of one query run one at a time in the order of their store
 * writes.
 */
class QueryAfterSaveTest {
  private val forever: suspend () -> Unit = { awaitCancellation() }
  private lateinit var data: TestDataScope

  /** A query over [store] in a new data scope. Its fetch answers "fetched". */
  private fun TestScope.newQuery(
    store: QueryStore<String> = QueryStore.inMemory(),
    eager: Boolean = false,
  ): DataQuery<String> {
    data = testDataScope(eager = eager)
    return data.query(store, Freshness.NeverStale) { "fetched" }
  }

  /** A scope for a data scope that a test stops. */
  private fun TestScope.newOwner(): CoroutineScope =
    CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))

  /** Every state of [handle] from now on, collected as each one is set. */
  private fun TestScope.statesOf(handle: Operation): List<OperationState> {
    val states = mutableListOf<OperationState>()
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
      handle.state.collect { states += it }
    }
    return states
  }

  private suspend fun DataQuery<String>.stored(): String? = data.first()?.value

  // One handle for both steps

  @Test
  fun `one handle covers both steps and the query is free in between`() = runTest {
    val query = newQuery()
    val gate = CompletableDeferred<Unit>()
    val seen = mutableListOf<String?>()
    val first =
      query.save(
        afterSave = {
          gate.await()
          seen += query.stored()
        }
      ) {
        "a"
      }
    val states = statesOf(first)
    runCurrent()
    first.assertRunning()
    assertThat(query.stored()).isEqualTo("a")
    assertThat(query.state.first().isSaving).isFalse()

    // Later work on the query never waits for the follow-up
    val second = query.save { "b" }
    runCurrent()
    second.assertSucceeded()
    val refresh = query.refresh()
    runCurrent()
    refresh.assertSucceeded()
    val invalidation = query.invalidate()
    runCurrent()
    invalidation.assertSucceeded()
    first.assertRunning()

    gate.complete(Unit)
    runCurrent()
    first.assertSucceeded()
    // It reads what is stored when it runs
    assertThat(seen).containsExactly("fetched")
    assertThat(states)
      .containsExactly(OperationState.Queued, OperationState.Running, OperationState.Succeeded)
    data.assertNoFailures()
  }

  @Test
  fun `the listener hears one command that ends after the follow-up`() = runTest {
    data = testDataScope()
    val events = RecordingEventListeners()
    val query =
      data.query(
        QueryStore.inMemory<String>(),
        Freshness.NeverStale,
        listener = events.query("prefs"),
      ) {
        "fetched"
      }
    val gate = CompletableDeferred<Unit>()
    val save = query.save(afterSave = { gate.await() }) { "a" }
    runCurrent()
    assertThat(events.of("query prefs")).containsExactly("queued", "start")

    gate.complete(Unit)
    runCurrent()
    assertThat(events.of("query prefs")).containsExactly("queued", "start", "end Succeeded")
    assertThat(events.all.all { it.operation === save }).isTrue()
  }

  @Test
  fun `a reject key stays taken until the follow-up ends`() = runTest {
    val query = newQuery()
    val gate = CompletableDeferred<Unit>()
    val first = query.save(Admission.Reject("tap"), afterSave = { gate.await() }) { "a" }
    runCurrent()
    assertThat(query.state.first().isSaving).isFalse()
    query.save(Admission.Reject("tap")) { "b" }.assertFailed<CommandRejectedException>()

    gate.complete(Unit)
    runCurrent()
    first.assertSucceeded()
    val next = query.save(Admission.Reject("tap")) { "c" }
    runCurrent()
    next.assertSucceeded()
    data.assertNoFailures()
  }

  // When the follow-up runs

  @Test
  fun `a failed or cancelled or rejected save skips the follow-up and settles at once`() = runTest {
    val query = newQuery()
    var ran = 0
    query.save(afterSave = forever) { "a" }
    runCurrent()
    val failed = query.save(afterSave = { ran++ }) { throw ApiFailure() }
    val cancelled =
      query.save(afterSave = { ran++ }) {
        currentCoroutineContext().cancel()
        "x"
      }
    val held = CompletableDeferred<String>()
    val holder = query.save(Admission.Reject("tap"), afterSave = { ran++ }) { held.await() }
    val rejected = query.save(Admission.Reject("tap"), afterSave = { ran++ }) { "y" }
    runCurrent()

    failed.assertFailed<ApiFailure>()
    cancelled.assertCancelled()
    rejected.assertFailed<CommandRejectedException>()
    holder.assertRunning()
    assertThat(ran).isEqualTo(0)
    data.actionFailures.assertSingle<ApiFailure>()
  }

  @Test
  fun `the follow-up runs when a newer stored value wins`() = runTest {
    val store = QueryStore.inMemory<String>()
    val query = newQuery(store)
    val request = CompletableDeferred<String>()
    var seen: String? = null
    val save = query.save(afterSave = { seen = query.stored() }) { request.await() }
    runCurrent()
    // Another writer stores a newer value while the request is out
    data.clock.shift(1.minutes)
    store.writeFetched(Fetched("newer", data.clock.now())) { _, _ -> false }

    request.complete("answer")
    runCurrent()
    save.assertSucceeded()
    assertThat(store.data.value?.value).isEqualTo("newer")
    assertThat(seen).isEqualTo("newer")
    data.assertNoFailures()
  }

  @Test
  fun `a save without a follow-up behind one with a hung follow-up settles`() = runTest {
    val query = newQuery()
    query.save(afterSave = forever) { "a" }
    val plain = query.save { "b" }
    val check = query.fetchIfStale()
    runCurrent()
    plain.assertSucceeded()
    check.assertSucceeded()
    assertThat(query.state.first().isSaving).isFalse()
    data.assertNoFailures()
  }

  // Order

  @Test
  fun `follow-ups of one query run one at a time in commit order`() = runTest {
    val query = newQuery()
    val order = mutableListOf<String>()
    var running = 0
    var most = 0
    fun followUp(name: String): suspend () -> Unit = {
      running++
      most = maxOf(most, running)
      order += "$name sees ${query.stored()}"
      delay(5.seconds)
      running--
    }
    val first = query.save(afterSave = followUp("first")) { "a" }
    val second = query.save(afterSave = followUp("second")) { "b" }
    val states = statesOf(second)
    advanceTimeBy(1.seconds)
    // The second save stored its answer while the first follow-up runs
    assertThat(query.stored()).isEqualTo("b")
    first.assertRunning()
    second.assertRunning()

    advanceTimeBy(5.seconds)
    first.assertSucceeded()
    second.assertRunning()
    advanceTimeBy(5.seconds)
    second.assertSucceeded()
    assertThat(order).containsExactly("first sees a", "second sees b")
    assertThat(most).isEqualTo(1)
    assertThat(states)
      .containsExactly(OperationState.Queued, OperationState.Running, OperationState.Succeeded)
  }

  @Test
  fun `keys run their follow-ups side by side and a key stays built until its own ends`() =
    runTest {
      data = testDataScope()
      val users =
        data.keyed<Int, String>(QueryStore.inMemoryByKey(), Freshness.NeverStale) { "fetched" }
      val gate = CompletableDeferred<Unit>()
      val order = mutableListOf<String>()
      val one =
        users.save(
          1,
          afterSave = {
            gate.await()
            order += "one"
          },
        ) {
          "a"
        }
      val two = users.save(2, afterSave = { order += "two" }) { "b" }
      val oneAgain = users.save(1, afterSave = { order += "one again" }) { "c" }
      runCurrent()
      two.assertSucceeded()
      one.assertRunning()
      oneAgain.assertRunning()
      assertThat(users.data(1).first()?.value).isEqualTo("c")
      assertThat(users.keysHeld).isEqualTo(1)

      gate.complete(Unit)
      runCurrent()
      one.assertSucceeded()
      oneAgain.assertSucceeded()
      assertThat(order).containsExactly("two", "one", "one again")
      assertThat(users.keysHeld).isEqualTo(0)
      data.assertNoFailures()
    }

  @Test
  fun `a save that its store call cancelled keeps the follow-ups in order`() = runTest {
    val memory = QueryStore.inMemory<String>()
    val store =
      object : QueryStore<String> by memory {
        override suspend fun writeFetched(fetched: Fetched<String>, keepsStored: KeepsStored) {
          memory.writeFetched(fetched, keepsStored)
          if (fetched.value == "b") {
            currentCoroutineContext().cancel()
          }
        }
      }
    val query = newQuery(store)
    val gate = CompletableDeferred<Unit>()
    val order = mutableListOf<String>()
    val first =
      query.save(
        afterSave = {
          gate.await()
          order += "a"
        }
      ) {
        "a"
      }
    val second = query.save(afterSave = { order += "b" }) { "b" }
    val third = query.save(afterSave = { order += "c" }) { "c" }
    runCurrent()
    assertThat(order).isEmpty()

    gate.complete(Unit)
    runCurrent()
    assertThat(order).containsExactly("a", "c")
    first.assertSucceeded()
    second.assertCancelled()
    third.assertSucceeded()
  }

  @Test
  fun `a save cancelled while it waits for the follow-up ahead settles after it`() = runTest {
    val owner = newOwner()
    val query =
      testDataScopeFactory().create(owner).query(
        QueryStore.inMemory<String>(),
        Freshness.NeverStale,
      ) {
        "fetched"
      }
    val order = mutableListOf<String>()
    val cleanup = CompletableDeferred<Unit>()
    val first =
      query.save(
        afterSave = {
          try {
            awaitCancellation()
          } finally {
            withContext(NonCancellable) {
              cleanup.await()
              order += "a cleaned up"
            }
          }
        }
      ) {
        "a"
      }
    val second = query.save(afterSave = { order += "b" }) { "b" }
    runCurrent()
    // Cancels the work of the data scope, which stays usable
    owner.coroutineContext.cancelChildren()
    runCurrent()
    val third = query.save(afterSave = { order += "c" }) { "c" }
    runCurrent()
    assertThat(order).isEmpty()
    // The cancelled save still waits for the follow-up ahead, so the one behind it does too
    second.assertRunning()

    cleanup.complete(Unit)
    runCurrent()
    assertThat(order).containsExactly("a cleaned up", "c")
    first.assertCancelled()
    second.assertCancelled()
    third.assertSucceeded()
  }

  @Test
  fun `a coroutine that a follow-up starts ends before the next follow-up`() = runTest {
    val query = newQuery()
    val gate = CompletableDeferred<Unit>()
    val order = mutableListOf<String>()
    query.save(
      afterSave = {
        CoroutineScope(currentCoroutineContext()).launch {
          gate.await()
          order += "child of a"
        }
      }
    ) {
      "a"
    }
    val second = query.save(afterSave = { order += "b" }) { "b" }
    runCurrent()
    assertThat(order).isEmpty()

    gate.complete(Unit)
    runCurrent()
    assertThat(order).containsExactly("child of a", "b")
    second.assertSucceeded()
    data.assertNoFailures()
  }

  // Failures

  @Test
  fun `a failed follow-up keeps the saved data fresh and has its own type`() = runTest {
    val query = newQuery()
    val save = query.save(afterSave = { throw FollowUpFailure() }) { "a" }
    runCurrent()
    assertThat(save.assertFailed<AfterSaveException>().cause)
      .isNotNull()
      .isInstanceOf<FollowUpFailure>()
    val stored = query.data.first()
    assertThat(stored?.value).isEqualTo("a")
    assertThat(stored?.invalidated).isEqualTo(false)
    data.actionFailures.assertSingle<AfterSaveException>()
    data.fetchFailures.assertNone()
    data.actionFailures.take()

    // The next save's follow-up still runs
    var ran = 0
    val next = query.save(afterSave = { ran++ }) { "b" }
    runCurrent()
    next.assertSucceeded()
    assertThat(ran).isEqualTo(1)
    data.assertNoFailures()
  }

  @Test
  fun `a timeout inside the follow-up is a failure of the follow-up`() = runTest {
    val query = newQuery()
    val save = query.save(afterSave = { withTimeout(1.seconds) { delay(1.minutes) } }) { "a" }
    advanceTimeBy(5.seconds)
    assertThat(save.assertFailed<AfterSaveException>().cause)
      .isNotNull()
      .isInstanceOf<TimeoutCancellationException>()
    assertThat(query.stored()).isEqualTo("a")
    data.actionFailures.assertSingle<AfterSaveException>()
  }

  @Test
  fun `a failed coroutine that a follow-up started is a failure of the follow-up`() = runTest {
    val query = newQuery()
    val gate = CompletableDeferred<Unit>()
    val save =
      query.save(
        afterSave = {
          CoroutineScope(currentCoroutineContext()).launch {
            gate.await()
            throw ChildFailure()
          }
        }
      ) {
        "a"
      }
    runCurrent()
    gate.complete(Unit)
    runCurrent()
    assertThat(save.assertFailed<AfterSaveException>().cause)
      .isNotNull()
      .isInstanceOf<ChildFailure>()
    data.actionFailures.assertSingle<AfterSaveException>()
    assertThat(query.data.first()?.invalidated).isEqualTo(false)
  }

  @Test
  fun `a coroutine that the store call started fails the save before its follow-up`() = runTest {
    val memory = QueryStore.inMemory<String>()
    val gate = CompletableDeferred<Unit>()
    val store =
      object : QueryStore<String> by memory {
        override suspend fun writeFetched(fetched: Fetched<String>, keepsStored: KeepsStored) {
          memory.writeFetched(fetched, keepsStored)
          CoroutineScope(currentCoroutineContext()).launch {
            gate.await()
            throw ChildFailure()
          }
        }
      }
    val query = newQuery(store)
    var ran = 0
    val save = query.save(afterSave = { ran++ }) { "a" }
    runCurrent()
    assertThat(ran).isEqualTo(0)

    gate.complete(Unit)
    runCurrent()
    save.assertFailed<ChildFailure>()
    assertThat(ran).isEqualTo(0)
    data.actionFailures.assertSingle<ChildFailure>()
  }

  @Test
  fun `a failed save with a follow-up is counted out before the next command runs`() = runTest {
    // Runs each resumed coroutine inside the call that resumed it
    val direct =
      object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
      }
    val owner = CoroutineScope(newOwner().coroutineContext + direct)
    val factory = testDataScopeFactory()
    lateinit var query: DataQuery<String>
    var seen: Boolean? = null
    query =
      factory.create(owner).query(QueryStore.inMemory<String>(), Freshness.NeverStale) {
        seen = query.state.first().isSaving
        "fetched"
      }
    val request = CompletableDeferred<String>()
    val save = query.save(afterSave = {}) { request.await() }
    val refresh = query.refresh()

    request.completeExceptionally(ApiFailure())
    runCurrent()
    save.assertFailed<ApiFailure>()
    refresh.assertSucceeded()
    assertThat(seen).isEqualTo(false)
    factory.actionFailures.assertSingle<ApiFailure>()
  }

  @Test
  fun `a failed follow-up does not take a later failed save's report`() = runTest {
    val invalidating = CompletableDeferred<Unit>()
    val resume = CompletableDeferred<Unit>()
    val memory = QueryStore.inMemory<String>()
    val store =
      object : QueryStore<String> by memory {
        override suspend fun invalidate() {
          invalidating.complete(Unit)
          resume.await()
          memory.invalidate()
        }
      }
    val shared = ApiFailure()
    var fetchFails = false
    data = testDataScope()
    val query =
      data.query(store, Freshness.NeverStale) {
        if (fetchFails) {
          throw shared
        }
        "fetched"
      }
    val gate = CompletableDeferred<Unit>()
    query.save(
      afterSave = {
        gate.await()
        throw FollowUpFailure()
      }
    ) {
      "a"
    }
    runCurrent()
    fetchFails = true
    query.refresh()
    runCurrent()
    assertThat(data.fetchFailures.take().single()).isEqualTo(shared)

    // The save fails with the instance the status still names, and waits in its stale mark
    val second = query.save { throw shared }
    runCurrent()
    assertThat(invalidating.isCompleted).isTrue()
    gate.complete(Unit)
    runCurrent()
    resume.complete(Unit)
    runCurrent()
    second.assertFailed<ApiFailure>()
    data.fetchFailures.assertNone()
    val heard = data.actionFailures.take()
    assertThat(heard.map { it::class })
      .containsExactly(AfterSaveException::class, ApiFailure::class)
  }

  @Test
  fun `a follow-up that rethrows its query's failed refresh reports as an action`() = runTest {
    val offline = ApiFailure()
    data = testDataScope()
    val query = data.query(QueryStore.inMemory<String>(), Freshness.NeverStale) { throw offline }

    val save = query.save(afterSave = { query.refresh().awaitOrThrow() }) { "a" }
    runCurrent()
    val failure = save.assertFailed<AfterSaveException>()
    assertThat(failure.cause).isEqualTo(offline)
    assertThat(data.fetchFailures.take()).containsExactly(offline)
    assertThat(data.actionFailures.take()).containsExactly(failure)
  }

  @Test
  fun `a fetch that fails with another save's follow-up failure is a fetch failure`() = runTest {
    val saved = newQuery()
    val failed = saved.save(afterSave = { throw FollowUpFailure() }) { "a" }
    runCurrent()
    data.actionFailures.assertSingle<AfterSaveException>()
    data.actionFailures.take()

    val other =
      data.query(QueryStore.inMemory<String>(), Freshness.NeverStale) {
        failed.awaitOrThrow()
        "fetched"
      }
    val refresh = other.refresh()
    runCurrent()
    refresh.assertFailed<AfterSaveException>()
    data.fetchFailures.assertSingle<AfterSaveException>()
    data.actionFailures.assertNone()
  }

  // Cancellation

  @Test
  fun `a follow-up that cancels itself settles Cancelled and keeps the data`() = runTest {
    val query = newQuery()
    val save = query.save(afterSave = { currentCoroutineContext().cancel() }) { "a" }
    runCurrent()
    save.assertCancelled()
    assertThat(query.stored()).isEqualTo("a")

    // The follow-up after it still gets its turn
    var ran = 0
    val next = query.save(afterSave = { ran++ }) { "b" }
    runCurrent()
    next.assertSucceeded()
    assertThat(ran).isEqualTo(1)
    data.assertNoFailures()
  }

  @Test
  fun `the end of the data scope during the follow-up keeps the data and settles Cancelled`() =
    runTest {
      val owner = newOwner()
      val store = QueryStore.inMemory<String>()
      val query =
        testDataScopeFactory().create(owner).query(store, Freshness.NeverStale) { "fetched" }
      val save = query.save(afterSave = forever) { "a" }
      runCurrent()

      owner.cancel()
      runCurrent()
      save.assertCancelled()
      assertThat(store.data.value?.value).isEqualTo("a")
    }

  @Test
  fun `a waiting follow-up never starts once its owner has stopped`() = runTest {
    val owner = newOwner()
    val store = QueryStore.inMemory<String>()
    // Eager, so the first follow-up unwinds inside cancel() and frees the second
    val query =
      testDataScopeFactory(eager = true).create(owner).query(store, Freshness.NeverStale) {
        "fetched"
      }
    var ran = 0
    val first = query.save(afterSave = forever) { "a" }
    val second = query.save(afterSave = { ran++ }) { "b" }

    owner.cancel()
    runCurrent()
    assertThat(ran).isEqualTo(0)
    first.assertCancelled()
    second.assertCancelled()
    assertThat(store.data.value?.value).isEqualTo("b")
  }

  // What a follow-up may await

  @Test
  fun `a follow-up may wait for its own query and for work of its query group`() = runTest {
    data = testDataScope()
    val group = data.newQueryGroup()
    val a = data.query(QueryStore.inMemory<String>(), Freshness.NeverStale, group = group) { "fa" }
    val b = data.query(QueryStore.inMemory<String>(), Freshness.NeverStale, group = group) { "fb" }
    val save =
      a.save(
        afterSave = {
          b.refresh().awaitOrThrow()
          a.save { "a2" }.awaitOrThrow()
          a.refresh().awaitOrThrow()
          data.write(group) {}.awaitOrThrow()
        }
      ) {
        "a1"
      }
    runCurrent()
    save.assertSucceeded()
    assertThat(a.stored()).isEqualTo("fa")
    assertThat(b.stored()).isEqualTo("fb")
    data.assertNoFailures()
  }

  @Test
  fun `a follow-up may await the save before it`() = runTest {
    val query = newQuery(eager = true)
    val gate = CompletableDeferred<Unit>()
    val first = query.save(afterSave = { gate.await() }) { "a" }
    val second = query.save(afterSave = { first.awaitOrThrow() }) { "b" }

    gate.complete(Unit)
    runCurrent()
    first.assertSucceeded()
    second.assertSucceeded()
    data.assertNoFailures()
  }

  @Test
  fun `a follow-up that awaits its own handle still fails at once`() = runTest {
    val query = newQuery()
    lateinit var own: Operation
    own = query.save(afterSave = { own.await() }) { "a" }
    runCurrent()
    assertThat(own.assertFailed<AfterSaveException>().cause)
      .isNotNull()
      .isInstanceOf<IllegalStateException>()
  }

  @Test
  fun `a follow-up that awaits a later save with a follow-up fails at once`() = runTest {
    val query = newQuery()
    var later: Operation? = null
    val save =
      query.save(
        afterSave = {
          val next = query.save(afterSave = {}) { "b" }
          later = next
          next.await()
        }
      ) {
        "a"
      }
    runCurrent()
    assertThat(save.assertFailed<AfterSaveException>().cause)
      .isNotNull()
      .isInstanceOf<IllegalStateException>()
    // The later save wasn't harmed, and its follow-up ran once the first had ended
    checkNotNull(later).assertSucceeded()
    assertThat(query.stored()).isEqualTo("b")
  }

  @Test
  fun `a fetch that awaits a save whose follow-up awaits the fetch fails at once`() = runTest {
    var awaited: Operation? = null
    data = testDataScope()
    val query =
      data.query(QueryStore.inMemory<String>(), Freshness.NeverStale) {
        awaited?.await()
        "fetched"
      }
    val save = query.save(afterSave = { query.refresh().awaitOrThrow() }) { "a" }
    awaited = save
    runCurrent()
    assertThat(save.assertFailed<AfterSaveException>().cause)
      .isNotNull()
      .isInstanceOf<IllegalStateException>()
    data.fetchFailures.assertSingle<IllegalStateException>()
  }

  @Test
  fun `a save that awaits a save whose follow-up has not ended fails at once`() = runTest {
    val query = newQuery()
    val first = query.save(afterSave = forever) { "a" }
    runCurrent()
    val second = query.save {
      first.await()
      "b"
    }
    runCurrent()
    second.assertFailed<IllegalStateException>()
    first.assertRunning()
    data.actionFailures.assertSingle<IllegalStateException>()
  }

  private class ApiFailure : Exception("The server refused the save")

  private class FollowUpFailure : Exception("The follow-up failed")

  private class ChildFailure : Exception("A coroutine of the follow-up failed")
}
