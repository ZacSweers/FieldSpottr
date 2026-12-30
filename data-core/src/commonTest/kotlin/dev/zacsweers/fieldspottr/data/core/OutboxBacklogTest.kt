// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.doesNotContain
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import dev.zacsweers.fieldspottr.data.core.OutboxBacklog.BackingOff
import dev.zacsweers.fieldspottr.data.core.OutboxBacklog.Empty
import dev.zacsweers.fieldspottr.data.core.OutboxBacklog.Ready
import dev.zacsweers.fieldspottr.data.core.impl.BacklogReport
import dev.zacsweers.fieldspottr.data.core.impl.RealDataScopeFactory
import dev.zacsweers.fieldspottr.data.core.testing.LaggingOutboxStores
import dev.zacsweers.fieldspottr.data.core.testing.RecordingOutboxScheduler
import dev.zacsweers.fieldspottr.data.core.testing.TestDataScopeFactory
import dev.zacsweers.fieldspottr.data.core.testing.TestSend
import dev.zacsweers.fieldspottr.data.core.testing.awaitSucceeded
import dev.zacsweers.fieldspottr.data.core.testing.insertNew
import dev.zacsweers.fieldspottr.data.core.testing.testClock
import dev.zacsweers.fieldspottr.data.core.testing.testDataScopeFactory
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.withIndex
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.serializer

/**
 * The backlog flow is a state, so it can skip a value that another replaces at once. These tests
 * wait on it for a state that lasts, and check the exact sequence on the scheduler, which hears
 * every change.
 */
class OutboxBacklogTest {
  private val send = TestSend<String>()
  private val scheduler = RecordingOutboxScheduler()

  private fun TestScope.factory(online: Boolean = true): TestDataScopeFactory =
    testDataScopeFactory(clock = testClock(START), online = online, scheduler = scheduler)

  @Test
  fun `a row that waits is reported and the backlog clears once it sends`() = runTest {
    val factory = factory(online = false)
    val data = factory.create(backgroundScope, setOf(Changes.sender(send = send)))
    val outbox = data.outbox(Changes)
    runCurrent()
    // An outbox with nothing to send schedules nothing
    assertThat(factory.backlog.first()).isEqualTo(Empty)
    assertThat(scheduler.calls).isEmpty()

    outbox.enqueue("a")
    factory.backlog.first { it == Ready }
    assertThat(scheduler.calls).containsExactly(Ready)

    data.online.value = true
    factory.backlog.first { it == Empty }
    // The scheduler never hears that the backlog is empty, as its KDoc explains
    assertThat(scheduler.calls).containsExactly(Ready)
    assertThat(send.sent).containsExactly("a")
  }

  @Test
  fun `consecutive ready reports reach the scheduler once and a row after empty again`() = runTest {
    val factory = factory(online = false)
    val data = factory.create(backgroundScope, setOf(Changes.sender(send = send)))
    val outbox = data.outbox(Changes)
    runCurrent()

    // Each enqueue reports the backlog, and it stays Ready, so the scheduler hears it once
    outbox.enqueue("a", key = "a")
    outbox.enqueue("b", key = "b")
    runCurrent()
    assertThat(scheduler.calls).containsExactly(Ready)

    data.online.value = true
    factory.backlog.first { it == Empty }
    data.online.value = false
    runCurrent()
    // After the backlog emptied, a drain may already be finishing, so a new row is told again
    outbox.enqueue("c")
    factory.backlog.first { it == Ready }
    assertThat(scheduler.calls).containsExactly(Ready, Ready)
  }

  /**
   * a fails for now and backs off, then the network drops and the deadline passes. The wait is
   * over, so a can send once the network is back, and the scheduler hears Ready.
   */
  @Test
  fun `a backoff that ends while offline reports ready`() = runTest {
    send.failTransiently()
    val factory = factory()
    val data =
      factory.create(
        backgroundScope,
        setOf(Changes.sender(retry = RetryPolicy(maxAttempts = 3) { 1.minutes }, send = send)),
      )
    val outbox = data.outbox(Changes)

    outbox.enqueue("a")
    factory.backlog.first { it == BackingOff(START + 1.minutes) }
    data.online.value = false
    runCurrent()
    advanceTimeBy(1.minutes)
    runCurrent()

    assertThat(factory.backlog.first()).isEqualTo(Ready)
    assertThat(scheduler.calls.last()).isEqualTo(Ready)
  }

  @Test
  fun `a failed send reports when its backoff ends and then reports ready again`() = runTest {
    send.failTransiently()
    val factory = factory()
    val outbox =
      factory
        .create(
          backgroundScope,
          setOf(Changes.sender(retry = RetryPolicy(maxAttempts = 3) { 1.minutes }, send = send)),
        )
        .outbox(Changes)

    val handle = outbox.enqueue("a")
    factory.backlog.first { it == BackingOff(START + 1.minutes) }
    assertThat(scheduler.calls).containsExactly(Ready, BackingOff(START + 1.minutes))

    // The deadline on the row and the timer that wakes the drain both follow virtual time. The
    // retry is held, so the row's Sending state lasts long enough to be read.
    send.hold("a")
    advanceTimeBy(1.minutes)
    runCurrent()
    factory.backlog.first { it == Ready }
    assertThat(scheduler.calls).containsExactly(Ready, BackingOff(START + 1.minutes), Ready)

    send.release("a")
    handle.awaitSucceeded()
    factory.backlog.first { it == Empty }
    assertThat(send.sent).containsExactly("a")
  }

  @Test
  fun `a send that fails offline leaves the backlog ready`() = runTest {
    send.failTransiently(times = 2)
    val factory = factory()
    val data =
      factory.create(
        backgroundScope,
        setOf(Changes.sender(retry = RetryPolicy(maxAttempts = 3) { 1.minutes }, send = send)),
      )
    data.outbox(Changes).enqueue("a")
    // The first send fails online, so the scheduler last heard of a backoff
    factory.backlog.first { it == BackingOff(START + 1.minutes) }

    send.hold("a")
    advanceTimeBy(1.minutes)
    runCurrent()
    data.online.value = false
    send.release("a")
    runCurrent()

    check(send.attempts("a") == 2) { "setup: the second send did not run" }
    assertThat(factory.backlog.first()).isEqualTo(Ready)
    assertThat(scheduler.calls).containsExactly(Ready, BackingOff(START + 1.minutes), Ready)
  }

  @Test
  fun `the backlog is ready if any outbox is and otherwise the earliest backoff`() = runTest {
    send.failTransiently()
    val factory = factory()
    val data =
      factory.create(
        backgroundScope,
        setOf(
          Slow.sender(retry = RetryPolicy(maxAttempts = 3) { 5.minutes }, send = send),
          Quick.sender(retry = RetryPolicy(maxAttempts = 3) { 1.minutes }, send = send),
        ),
      )
    val slow = data.outbox(Slow)
    val quick = data.outbox(Quick)

    slow.enqueue("a")
    factory.backlog.first { it == BackingOff(START + 5.minutes) }
    quick.enqueue("b")
    factory.backlog.first { it == BackingOff(START + 1.minutes) }

    advanceTimeBy(1.minutes)
    runCurrent()
    // b sent on its retry, so a's deadline is the earliest again
    factory.backlog.first { it == BackingOff(START + 5.minutes) }
    assertThat(send.sent).containsExactly("b")

    // A row that can send now outranks a backoff, and sending it goes back to the backoff
    send.succeed()
    quick.enqueue("c").awaitSucceeded()
    factory.backlog.first { it == BackingOff(START + 5.minutes) }
    assertThat(scheduler.calls.takeLast(2)).containsExactly(Ready, BackingOff(START + 5.minutes))
  }

  @Test
  fun `an outbox whose scope ends leaves the backlog while its rows keep the work`() = runTest {
    val factory = factory(online = false)
    val owner =
      CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
    factory.create(owner, setOf(Changes.sender(send = send))).outbox(Changes).enqueue("a")
    factory.backlog.first { it == Ready }

    owner.cancel()

    // Nothing runs, so nothing counts, and the row stays for the next owner
    factory.backlog.first { it == Empty }
    assertThat(scheduler.calls).containsExactly(Ready)
    assertThat(factory.outboxStore<String>(Changes.name).entries().first()).hasSize(1)
  }

  @Test
  fun `a scheduler that throws is reported and holds up neither the drain nor the next report`() =
    runTest {
      val failing = IllegalStateException("WorkManager not initialized")
      val heard = mutableListOf<OutboxBacklog.Waiting>()
      val throwing =
        object : OutboxScheduler {
          override fun rowsWaiting(backlog: OutboxBacklog.Waiting) {
            heard += backlog
            throw failing
          }
        }
      val factory =
        testDataScopeFactory(clock = testClock(START), online = false, scheduler = throwing)
      val data = factory.create(backgroundScope, setOf(Changes.sender(send = send)))
      val outbox = data.outbox(Changes)

      val first = outbox.enqueue("a")
      factory.backlog.first { it == Ready }
      data.online.value = true
      first.awaitSucceeded()
      factory.backlog.first { it == Empty }
      // The backlog still moves, and the next change is reported again
      outbox.enqueue("b").awaitSucceeded()

      assertThat(send.sent).containsExactly("a", "b")
      // Every call threw, so each report while rows waited made the call again
      assertThat(heard.distinct()).containsExactly(Ready)
      assertThat(data.actionFailures.all).isEqualTo(heard.map { failing })
    }

  @Test
  fun `awaitDrained waits for sends and returns the backoff the rows left wait for`() = runTest {
    val factory = factory()
    assertThat(factory.awaitDrained()).isEqualTo(Empty)

    send.hold("a")
    val outbox =
      factory
        .create(
          backgroundScope,
          setOf(Changes.sender(retry = RetryPolicy(maxAttempts = 3) { 5.minutes }, send = send)),
        )
        .outbox(Changes)
    outbox.enqueue("a")
    val drained = async { factory.awaitDrained() }
    runCurrent()
    assertThat(drained.isCompleted).isFalse()
    send.release("a")
    assertThat(drained.await()).isEqualTo(Empty)

    send.failTransiently()
    outbox.enqueue("b")
    runCurrent()
    assertThat(factory.awaitDrained()).isEqualTo(BackingOff(START + 5.minutes))
  }

  @Test
  fun `an outbox that fails to build leaves the backlog reporting`() = runTest {
    val factory = factory()
    val rows = factory.outboxStore<String>(Changes.name)
    var failToOpen = true
    val flaky =
      object : OutboxStore<String> by rows {
        override fun entries(): Flow<List<OutboxEntry<String>>> {
          if (failToOpen) {
            failToOpen = false
            throw IllegalStateException("Rows did not open")
          }
          return rows.entries()
        }
      }

    val senders = setOf(Flaky.sender(store = flaky, send = send))

    assertFailsWith<IllegalStateException> { factory.create(backgroundScope, senders) }
    val _ = factory.create(backgroundScope, senders).outbox(Flaky)
    runCurrent()

    // Only the outbox that was built counts, so the backlog still reports
    assertThat(withTimeoutOrNull(1.minutes) { factory.backlog.first() }).isEqualTo(Empty)
  }

  @Test
  fun `a backoff whose deadline passed on the wall clock waits for the send`() = runTest {
    val factory = factory()
    val outbox =
      factory
        .create(
          backgroundScope,
          setOf(Changes.sender(retry = RetryPolicy(maxAttempts = 3) { 5.minutes }, send = send)),
        )
        .outbox(Changes)
    send.failTransiently()
    val handle = outbox.enqueue("a")
    runCurrent()
    assertThat(factory.backlog.first()).isEqualTo(BackingOff(START + 5.minutes))

    // Wall time passes the deadline while the timer's own delay runs, like in deep sleep
    factory.clock.shift(6.minutes)
    val drained = async { factory.awaitDrained() }
    runCurrent()
    assertThat(drained.isCompleted).isFalse()
    advanceTimeBy(1.minutes)
    runCurrent()

    // The timer reads the wall clock within a minute of waking, so the row sends then
    assertThat(drained.isCompleted).isTrue()
    assertThat(drained.await()).isEqualTo(Empty)
    handle.awaitSucceeded()
  }

  @Test
  fun `a waiter after a row is stored sees work owed while the watcher lags`() = runTest {
    val rows = inMemoryOutboxStore<String>()
    val catchUp = CompletableDeferred<Unit>()
    // The heads after the first list wait, like a database whose notifications fall behind
    val lagging =
      object : OutboxStore<String> by rows {
        override fun heads(): Flow<List<OutboxEntry<String>>> =
          rows.heads().withIndex().onEach { if (it.index > 0) catchUp.await() }.map { it.value }
      }
    val factory = factory()
    val outbox =
      factory
        .create(backgroundScope, setOf(Flaky.sender(store = lagging, send = send)))
        .outbox(Flaky)
    runCurrent()
    assertThat(factory.backlog.first()).isEqualTo(Empty)
    send.hold("a")

    val handle = outbox.enqueue("a")
    handle.stored.awaitSucceeded()
    val drained = async { factory.awaitDrained() }
    runCurrent()
    assertThat(drained.isCompleted).isFalse()

    // Once the row sends and the watcher catches up, the wait ends
    send.release("a")
    handle.awaitSucceeded()
    catchUp.complete(Unit)
    assertThat(drained.await()).isEqualTo(Empty)
  }

  @Test
  fun `a scheduler call that threw is made again on the next equal report`() = runTest {
    val failing = IllegalStateException("WorkManager not initialized")
    var throwNext = true
    val heard = mutableListOf<OutboxBacklog.Waiting>()
    val throwsOnce =
      object : OutboxScheduler {
        override fun rowsWaiting(backlog: OutboxBacklog.Waiting) {
          heard += backlog
          if (throwNext) {
            throwNext = false
            throw failing
          }
        }
      }
    val factory =
      testDataScopeFactory(clock = testClock(START), online = false, scheduler = throwsOnce)
    val data = factory.create(backgroundScope, setOf(Changes.sender(send = send)))
    val outbox = data.outbox(Changes)

    outbox.enqueue("a", key = "a").stored.awaitSucceeded()
    runCurrent()
    outbox.enqueue("b", key = "b").stored.awaitSucceeded()
    runCurrent()

    // The first call threw, so the backlog that stayed Ready was told again, and then only once
    assertThat(heard).containsExactly(Ready, Ready)
    assertThat(data.actionFailures.all).containsExactly(failing)
  }

  @Test
  fun `a scheduler hears of new rows when the backlog emptied while its last call ran`() = runTest {
    val heard = mutableListOf<OutboxBacklog.Waiting>()
    var duringCall: () -> Unit = {}
    val busy =
      object : OutboxScheduler {
        override fun rowsWaiting(backlog: OutboxBacklog.Waiting) {
          heard += backlog
          duringCall()
        }
      }
    val factory =
      DataScope.Factory(onFailure = { throw it }, scheduler = busy, clock = testClock(START))
        as RealDataScopeFactory
    val report = factory.track(backgroundScope)
    // Unconfined, so it sees each report before the next one
    val seen = mutableListOf<OutboxBacklog>()
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
      factory.backlog.collect { seen += it }
    }
    // The rows are sent before the call returns, which ends a drain, and then a new row waits
    duringCall = {
      duringCall = {}
      report(BacklogReport(Empty, writes = 1))
      report(BacklogReport(Ready, writes = 2))
    }

    report(BacklogReport(Ready, writes = 1))

    assertThat(seen).containsExactly(Ready, Empty, Ready)
    assertThat(heard).containsExactly(Ready, Ready)
  }

  /**
   * The call for a backoff threw, and then that outbox emptied while another one hasn't read its
   * rows. No known row waits then, so the factory has nothing to tell the scheduler.
   */
  @Test
  fun `a scheduler call that threw is not made again once no known row waits`() = runTest {
    val failing = IllegalStateException("WorkManager not initialized")
    var throwNext = true
    val heard = mutableListOf<OutboxBacklog.Waiting>()
    val throwsOnce =
      object : OutboxScheduler {
        override fun rowsWaiting(backlog: OutboxBacklog.Waiting) {
          heard += backlog
          if (throwNext) {
            throwNext = false
            throw failing
          }
        }
      }
    val failures = mutableListOf<Throwable>()
    val factory =
      DataScope.Factory(
        onFailure = { failures += it },
        scheduler = throwsOnce,
        clock = testClock(START),
      ) as RealDataScopeFactory
    val report = factory.track(backgroundScope)
    // Another outbox, which hasn't read its rows
    val _ = factory.track(backgroundScope)

    report(BacklogReport(BackingOff(START + 5.minutes), writes = 0))
    report(BacklogReport(Empty, writes = 1))

    assertThat(heard).containsExactly(BackingOff(START + 5.minutes))
    assertThat(failures).containsExactly(failing)
  }

  /**
   * An outbox's rows are sent, which ends a drain, and then a new row waits, all while another
   * outbox hasn't read its rows. The scheduler hears of the new row.
   */
  @Test
  fun `a scheduler hears of new rows after an outbox emptied while another has not read its heads`() =
    runTest {
      val factory =
        DataScope.Factory(onFailure = { throw it }, scheduler = scheduler, clock = testClock(START))
          as RealDataScopeFactory
      val report = factory.track(backgroundScope)
      // Another outbox, which hasn't read its rows
      val _ = factory.track(backgroundScope)

      report(BacklogReport(Ready, writes = 1))
      report(BacklogReport(Empty, writes = 1))
      report(BacklogReport(Ready, writes = 2))

      assertThat(scheduler.calls).containsExactly(Ready, Ready)
    }

  /**
   * The owner stops after a retry's write dropped a backing-off row's deadline and before that
   * write returned, as a store that writes on another dispatcher allows. The row list is late, so
   * only the retry itself can report the row. It waits with no deadline for the next owner, so the
   * scheduler hears that it's ready.
   */
  @Test
  fun `a retry that ends a backoff still tells the scheduler when its owner stops as its write returns`() =
    runTest {
      val factory = factory()
      val owner =
        CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
      val rows =
        LaggingOutboxStores(updateReturnsAfter = 1.seconds).open(Flaky.name, String.serializer())
      val outbox =
        factory
          .create(
            owner,
            setOf(
              Flaky.sender(
                store = rows.withLateHeads(),
                retry = RetryPolicy(maxAttempts = 3) { 5.hours },
                send = send,
              )
            ),
          )
          .outbox(Flaky)
      runCurrent()
      send.failTransiently()
      val first = outbox.enqueue("a")
      runCurrent()
      // Long enough for the late row lists to show the wait
      advanceTimeBy(1.hours)
      runCurrent()
      val until =
        checkNotNull(rows.entry(first.id).first()?.retryAt) { "setup: the row is not backing off" }
      check(scheduler.calls == listOf(Ready, BackingOff(until))) {
        "setup: the scheduler heard ${scheduler.calls}"
      }

      val retried = outbox.retry(first.id)
      advanceTimeBy(0.5.seconds)
      check(rows.entry(first.id).first()?.retryAt == null) {
        "setup: the retry's write did not land"
      }
      owner.cancel()
      advanceTimeBy(1.seconds)
      runCurrent()

      assertThat(retried.state.value).isEqualTo(OperationState.Cancelled)
      assertThat(scheduler.calls).containsExactly(Ready, BackingOff(until), Ready)
    }

  @Test
  fun `a known deadline reaches the scheduler while another outbox has not read its heads`() =
    runTest {
      val factory = factory()
      // A row stored by an earlier process backs off for five minutes
      val waiting = factory.outboxStore<String>(Changes.name)
      val id = waiting.insertNew("k", "a")
      val row = checkNotNull(waiting.entry(id).first()).copy(retryAt = START + 5.minutes)
      assertThat(waiting.update(row, expected = OutboxStatus.Queued)).isTrue()
      // The other outbox's first read of its heads waits
      val rows = inMemoryOutboxStore<String>()
      val firstRead = CompletableDeferred<Unit>()
      val slow =
        object : OutboxStore<String> by rows {
          override fun heads(): Flow<List<OutboxEntry<String>>> = flow {
            firstRead.await()
            emitAll(rows.heads())
          }
        }

      val _ =
        factory.create(
          backgroundScope,
          setOf(Changes.sender(send = send), Flaky.sender(store = slow, send = send)),
        )
      runCurrent()

      assertThat(scheduler.calls).containsExactly(BackingOff(START + 5.minutes))
      // The backlog stays unknown, so no waiter takes it as drained
      assertThat(withTimeoutOrNull(1.minutes) { factory.backlog.first() }).isNull()
      assertThat(withTimeoutOrNull(1.minutes) { factory.awaitDrained() }).isNull()

      firstRead.complete(Unit)
      assertThat(factory.backlog.first()).isEqualTo(BackingOff(START + 5.minutes))
      // The combined result equals what the scheduler already took
      assertThat(scheduler.calls).containsExactly(BackingOff(START + 5.minutes))
    }

  @Test
  fun `a waiting collector sees a backoff turn ready at its deadline while offline`() = runTest {
    send.failTransiently()
    val factory = factory()
    val data =
      factory.create(
        backgroundScope,
        setOf(Changes.sender(retry = RetryPolicy(maxAttempts = 3) { 5.minutes }, send = send)),
      )
    data.outbox(Changes).enqueue("a")
    factory.backlog.first { it == BackingOff(START + 5.minutes) }
    data.online.value = false
    runCurrent()

    val ready = async { factory.backlog.first { it == Ready } }
    advanceTimeBy(4.minutes)
    runCurrent()
    assertThat(ready.isCompleted).isFalse()
    // No row changes and the network stays down, so only the clock moves the backlog
    advanceTimeBy(1.minutes)
    runCurrent()

    assertThat(ready.isCompleted).isTrue()
    assertThat(send.attempts("a")).isEqualTo(1)
  }

  @Test
  fun `an insert that returns after its row was sent leaves the backlog empty`() = runTest {
    val rows =
      LaggingOutboxStores(insertReturnsAfter = 1.seconds).open(Changes.name, String.serializer())
    val factory = factory()
    val outbox =
      factory
        .create(backgroundScope, setOf(Changes.sender(store = rows, send = send)))
        .outbox(Changes)
    runCurrent()

    val handle = outbox.enqueue("a")
    runCurrent()
    check(send.sent == listOf("a")) { "setup: the row did not send before its insert returned" }
    check(handle.stored.state.value !is OperationState.Terminal) {
      "setup: the insert returned before the send"
    }
    advanceTimeBy(2.seconds)
    runCurrent()
    check(handle.stored.state.value == OperationState.Succeeded) {
      "setup: the insert did not return"
    }

    assertThat(factory.backlog.first()).isEqualTo(Empty)
    assertThat(withTimeoutOrNull(1.minutes) { factory.awaitDrained() }).isEqualTo(Empty)
  }

  @Test
  fun `the read after a stored row reports last even when it runs at once`() = runTest {
    val factory = factory()
    // Runs whatever a step wakes inside that step, so the watcher reads the heads again as soon as
    // the enqueue asks for it
    val inline =
      object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
      }
    val scope = CoroutineScope(inline + Job(backgroundScope.coroutineContext.job))
    val outbox =
      factory
        .create(scope, setOf(Flaky.sender(store = inMemoryOutboxStore(), send = send)))
        .outbox(Flaky)

    // The row is stored and sent before the enqueue reports it, so that report has to give way
    outbox.enqueue("a").awaitSucceeded()

    assertThat(send.sent).containsExactly("a")
    assertThat(factory.backlog.first()).isEqualTo(Empty)
  }

  @Test
  fun `a retry of a failed row keeps the backlog ready while its send runs with a late row list`() =
    runTest {
      val factory = factory()
      val outbox =
        factory
          .create(
            backgroundScope,
            setOf(Flaky.sender(store = inMemoryOutboxStore<String>().withLateHeads(), send = send)),
          )
          .outbox(Flaky)
      runCurrent()
      send.failPermanently()
      val first = outbox.enqueue("a")
      runCurrent()
      advanceTimeBy(1.hours)
      runCurrent()
      check(first.state.value is OperationState.Failed) { "setup: the row did not fail" }
      check(factory.backlog.first() == Empty) { "setup: the backlog did not read empty" }

      send.succeed()
      send.hold("a")
      val retried = outbox.retry(first.id)
      runCurrent()
      check(send.attempts("a") == 2) { "setup: the retried send did not start" }
      check(retried.state.value !is OperationState.Terminal) { "setup: the retry already settled" }

      val drained = async { factory.awaitDrained() }
      runCurrent()
      assertThat(factory.backlog.first()).isEqualTo(Ready)
      assertThat(drained.isCompleted).isFalse()

      send.release("a")
      retried.awaitSucceeded()
      assertThat(drained.await()).isEqualTo(Empty)
    }

  @Test
  fun `a row stored behind a head that backs off reads as backing off`() = runTest {
    val factory = factory()
    val outbox =
      factory
        .create(
          backgroundScope,
          setOf(Changes.sender(retry = RetryPolicy(maxAttempts = 3) { 5.minutes }, send = send)),
        )
        .outbox(Changes)
    send.failure = failFirstSendOf("a")
    outbox.enqueue("a")
    runCurrent()
    check(factory.backlog.first() == BackingOff(START + 5.minutes)) {
      "setup: the head does not back off"
    }

    val later = outbox.enqueue("b")
    runCurrent()
    check(later.stored.state.value == OperationState.Succeeded) { "setup: b is not stored" }

    assertThat(factory.backlog.first()).isEqualTo(BackingOff(START + 5.minutes))
  }

  @Test
  fun `a discard of a backing off head keeps the backlog ready with a late row list`() = runTest {
    val factory = factory()
    val outbox =
      factory
        .create(
          backgroundScope,
          setOf(
            Flaky.sender(
              store = inMemoryOutboxStore<String>().withLateHeads(),
              retry = RetryPolicy(maxAttempts = 3) { 1.hours },
              send = send,
            )
          ),
        )
        .outbox(Flaky)
    runCurrent()
    send.failure = failFirstSendOf("a")
    val head = outbox.enqueue("a")
    outbox.enqueue("b")
    runCurrent()
    advanceTimeBy(30.minutes)
    runCurrent()
    check(factory.backlog.first() == BackingOff(START + 1.hours)) {
      "setup: the head does not back off"
    }
    check(send.attempts == listOf("a")) { "setup: b sent before the discard" }

    send.hold("b")
    outbox.discard(head.id)
    runCurrent()
    check(send.attempts == listOf("a", "b")) { "setup: b did not start sending" }

    val drained = async { factory.awaitDrained() }
    runCurrent()
    assertThat(factory.backlog.first()).isEqualTo(Ready)
    assertThat(drained.isCompleted).isFalse()

    send.release("b")
    assertThat(drained.await()).isEqualTo(Empty)
  }

  @Test
  fun `a heads list read before an insert returns does not report the backlog empty`() = runTest {
    val rows = inMemoryOutboxStore<String>()
    val aSent = CompletableDeferred<Unit>()
    val store =
      object : OutboxStore<String> by rows {
        override suspend fun update(entry: OutboxEntry<String>, expected: OutboxStatus): Boolean {
          val wrote = rows.update(entry, expected)
          if (entry.payload == "a" && entry.status == OutboxStatus.Sent) {
            aSent.complete(Unit)
          }
          return wrote
        }

        // The insert of b returns in the same instant as the Sent write of a
        override suspend fun insert(id: EntryId, key: String, payload: String, rejectKey: String?) {
          if (payload == "b") {
            aSent.await()
          }
          rows.insert(id, key, payload, rejectKey)
        }
      }
    val factory = factory()
    val outbox =
      factory.create(backgroundScope, setOf(Flaky.sender(store = store, send = send))).outbox(Flaky)
    runCurrent()
    val seen = mutableListOf<OutboxBacklog>()
    backgroundScope.launch { factory.backlog.collect { seen += it } }
    send.hold("a")
    send.hold("b")
    outbox.enqueue("a")
    val later = outbox.enqueue("b", key = "x")
    runCurrent()
    val drained = async { factory.awaitDrained() }
    runCurrent()
    check(!drained.isCompleted) { "setup: the backlog read drained while a was sending" }
    seen.clear()

    send.release("a")
    runCurrent()
    check(later.stored.state.value == OperationState.Succeeded) { "setup: b is not stored" }
    check(send.attempts == listOf("a", "b")) { "setup: b did not start sending" }

    // The send of b is held, so nothing is drained
    assertThat(drained.isCompleted).isFalse()
    assertThat(seen).doesNotContain(Empty)

    send.release("b")
    assertThat(drained.await()).isEqualTo(Empty)
  }

  /** A send failure for the first attempt of [payload] only. */
  private fun failFirstSendOf(payload: String): (String, Int) -> Throwable? = { sent, attempt ->
    if (sent == payload && attempt == 1) {
      IllegalStateException("Transient send failure")
    } else {
      null
    }
  }

  /**
   * These rows, with each heads list after the first of a subscription ten minutes late, like a
   * database whose notifications fall behind.
   */
  private fun OutboxStore<String>.withLateHeads(): OutboxStore<String> {
    val rows = this
    return object : OutboxStore<String> by rows {
      override fun heads(): Flow<List<OutboxEntry<String>>> =
        rows
          .heads()
          .withIndex()
          .onEach {
            if (it.index > 0) {
              delay(10.minutes)
            }
          }
          .map { it.value }
    }
  }
}

private val START = Instant.fromEpochSeconds(1_700_000_000)
private val Changes = OutboxKey<String>("test")
private val Slow = OutboxKey<String>("slow")
private val Quick = OutboxKey<String>("quick")
private val Flaky = OutboxKey<String>("flaky")
