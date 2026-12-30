// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.doesNotContain
import assertk.assertions.each
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isLessThan
import assertk.assertions.isLessThanOrEqualTo
import assertk.assertions.isNotEmpty
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import assertk.assertions.isTrue
import assertk.assertions.messageContains
import dev.zacsweers.fieldspottr.data.core.impl.MAX_ERROR_CHARS
import dev.zacsweers.fieldspottr.data.core.impl.keysSuperseding
import dev.zacsweers.fieldspottr.data.core.impl.rowsFollowed
import dev.zacsweers.fieldspottr.data.core.impl.timersHeld
import dev.zacsweers.fieldspottr.data.core.testing.LaggingOutboxStores
import dev.zacsweers.fieldspottr.data.core.testing.RecordingEventListeners
import dev.zacsweers.fieldspottr.data.core.testing.TestClock
import dev.zacsweers.fieldspottr.data.core.testing.TestDataScope
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.TestSend
import dev.zacsweers.fieldspottr.data.core.testing.assertCancelled
import dev.zacsweers.fieldspottr.data.core.testing.assertFailed
import dev.zacsweers.fieldspottr.data.core.testing.assertQueued
import dev.zacsweers.fieldspottr.data.core.testing.assertRunning
import dev.zacsweers.fieldspottr.data.core.testing.assertSucceeded
import dev.zacsweers.fieldspottr.data.core.testing.awaitCancelled
import dev.zacsweers.fieldspottr.data.core.testing.awaitFailed
import dev.zacsweers.fieldspottr.data.core.testing.awaitSucceeded
import dev.zacsweers.fieldspottr.data.core.testing.discardDirectly
import dev.zacsweers.fieldspottr.data.core.testing.frozenClock
import dev.zacsweers.fieldspottr.data.core.testing.insertNew
import dev.zacsweers.fieldspottr.data.core.testing.testClock
import dev.zacsweers.fieldspottr.data.core.testing.testDataScope
import dev.zacsweers.fieldspottr.data.core.testing.testDataScopeFactory
import kotlin.concurrent.Volatile
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.serializer

class OutboxTest {

  @Test
  fun `tiny exponential intervals grow all the way to the cap`() {
    val policy = RetryPolicy.exponential(initial = 1.nanoseconds)
    val cause = IllegalStateException()
    assertThat(policy.delayAfter(40, cause)).isEqualTo(5.minutes)
    assertThat(policy.delayAfter(Int.MAX_VALUE - 1, cause)).isEqualTo(5.minutes)
    assertThat(RetryPolicy.exponential(initial = 0.seconds).delayAfter(Int.MAX_VALUE - 1, cause))
      .isEqualTo(0.seconds)
  }

  @Test
  fun `invalid retry budgets and delays are rejected`() {
    assertFailsWith<IllegalArgumentException> { RetryPolicy(0) { 1.seconds } }
    assertFailsWith<IllegalArgumentException> { RetryPolicy.exponential(maxAttempts = 0) }
    assertFailsWith<IllegalArgumentException> { RetryPolicy.exponential(initial = (-1).seconds) }
    assertFailsWith<IllegalArgumentException> { RetryPolicy.exponential(max = (-1).seconds) }
    assertFailsWith<IllegalArgumentException> { RetryPolicy(maxDelay = (-1).seconds) { 1.seconds } }
  }

  @Test
  fun `custom retry policy follows its retryable predicate`() {
    val policy = RetryPolicy(retryable = { it !is IllegalArgumentException }) { 1.seconds }
    assertThat(policy.delayAfter(1, IllegalStateException())).isEqualTo(1.seconds)
    assertThat(policy.delayAfter(1, IllegalArgumentException())).isNull()
  }

  private val send = TestSend<String>()
  private lateinit var data: TestDataScope

  /**
   * The handle on outbox [Changes] in a new [data] scope, whose sender sends with [send] by
   * [retry]. [apply] runs for every enqueue, and [send] records each revert.
   */
  private fun TestScope.outbox(
    online: Boolean = true,
    retry: RetryPolicy = RetryPolicy(maxAttempts = 3) { 1.seconds },
    apply: suspend (payload: String, id: EntryId) -> Unit = { _, _ -> },
  ): Outbox<String> {
    data =
      testDataScope(
        clock = testClock(START),
        online = online,
        senders = setOf(Changes.sender(retry = retry, send = send)),
      )
    return data.outbox(Changes, apply = apply, revert = send::revert)
  }

  /**
   * A data scope whose outbox [Rows] keeps its rows in [rows] and sends them with [send] by
   * [retry], or by the factory's policy when that's null.
   */
  private fun TestScope.dataOver(
    rows: OutboxStore<String>,
    online: Boolean = true,
    retry: RetryPolicy? = null,
    clock: TestClock = testClock(),
  ): TestDataScope =
    testDataScope(
      clock = clock,
      online = online,
      senders = setOf(Rows.sender(store = rows, retry = retry, send = send)),
    )

  @Test
  fun `an enqueued row applies its change before it inserts and sends`() = runTest {
    var applied = false
    val outbox = outbox(apply = { _, _ -> applied = true })

    val handle = outbox.enqueue("a")

    assertThat(handle.await()).isEqualTo(OperationState.Succeeded)
    assertThat(applied).isTrue()
    assertThat(send.sent).containsExactly("a")
    assertThat(outbox.entries.first()).isEmpty()
  }

  @Test
  fun `rows on one key send in order and other keys do not wait`() = runTest {
    send.hold("a")
    val outbox = outbox()

    outbox.enqueue("a", key = "k")
    val b = outbox.enqueue("b", key = "k")
    val c = outbox.enqueue("c", key = "other")

    assertThat(c.await()).isEqualTo(OperationState.Succeeded)
    assertThat(send.sent).containsExactly("c")
    send.release("a")
    assertThat(b.await()).isEqualTo(OperationState.Succeeded)
    assertThat(send.sent).containsExactly("c", "a", "b")
  }

  @Test
  fun `a serial row stores the whole queue's key and a keyed row stores its own key`() = runTest {
    val outbox = outbox(online = false)

    outbox.enqueue("a", OutboxOrdering.Serial)
    outbox.enqueue("b", OutboxOrdering.Keyed("a"))
    outbox.enqueue("c", key = "a")

    val rows = outbox.entries.first { it.size == 3 }
    assertThat(rows.map { it.payload to it.key }).containsExactly("a" to "", "b" to "a", "c" to "a")
  }

  @OptIn(DelicateDataLayerApi::class)
  @Test
  fun `a concurrent row stores its id as its key and sends while another head backs off`() =
    runTest {
      send.failure = { payload, _ -> IllegalStateException("Transient").takeIf { payload == "a" } }
      val outbox = outbox(retry = RetryPolicy(maxAttempts = 3) { 5.minutes })
      val a = outbox.enqueue("a")
      outbox.entries.first { rows -> rows.any { it.retryAt != null } }
      send.hold("b")

      val b = outbox.enqueue("b", OutboxOrdering.Concurrent)

      val row =
        outbox.entries
          .first { rows -> rows.any { it.payload == "b" } }
          .single {
            it.payload == "b"
          }
      assertThat(row.key).isEqualTo(b.id.value)
      send.release("b")
      b.awaitSucceeded()
      a.assertQueued()
      assertThat(send.sent).containsExactly("b")
    }

  @Test
  fun `a reject key refuses a call while its entry is queued or sending or failed`() = runTest {
    var applied = 0
    val outbox = outbox(online = false, apply = { _, _ -> applied++ })
    val holder = outbox.enqueue("a", rejectKey = "k")
    holder.stored.awaitSucceeded()

    assertRefused(outbox, "queued")
    send.hold("a")
    send.failPermanently()
    data.online.value = true
    outbox.entries.first { it.single().status == OutboxStatus.Sending }
    assertRefused(outbox, "sending")
    send.release("a")
    holder.awaitFailed<PermanentFailure>()
    assertRefused(outbox, "failed")
    runCurrent()

    assertThat(applied).isEqualTo(1)
    assertThat(send.reverted).containsExactly("a")
    assertThat(outbox.entries.first().map { it.payload }).containsExactly("a")
    assertThat(data.actionFailures.take().single()).isInstanceOf<PermanentFailure>()
    data.assertNoFailures()
  }

  @Test
  fun `a reject key is free again once its entry is discarded or sent`() = runTest {
    val outbox = outbox(online = false)
    val discarded = outbox.enqueue("a", rejectKey = "k")
    discarded.stored.awaitSucceeded()
    outbox.discard(discarded.id).awaitSucceeded()

    val sent = outbox.enqueue("b", rejectKey = "k")
    sent.stored.awaitSucceeded()
    data.online.value = true
    sent.awaitSucceeded()
    outbox.enqueue("c", rejectKey = "k").awaitSucceeded()

    assertThat(send.sent).containsExactly("b", "c")
    data.assertNoFailures()
  }

  @Test
  fun `a reject key refuses a call on another line`() = runTest {
    val outbox = outbox(online = false)
    outbox.enqueue("a", OutboxOrdering.Keyed("x"), "k").stored.awaitSucceeded()

    assertRefused(outbox, "serial")
    assertRefused(outbox, "keyed", OutboxOrdering.Keyed("y"))

    data.assertNoFailures()
  }

  @Test
  fun `a reject key refuses a call in a new data scope over the same rows`() = runTest {
    val scopes = testDataScopeFactory(online = false)
    val owner =
      CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
    val first = scopes.create(owner, setOf(Notes.sender(send = send))).outbox(Notes)
    first.enqueue("a", rejectKey = "k").stored.awaitSucceeded()
    owner.cancel()
    runCurrent()

    val later = scopes.create(backgroundScope, setOf(Notes.sender(send = send))).outbox(Notes)
    assertRefused(later, "b")

    assertThat(scopes.outboxStore<String>("notes").entries().first().map { it.payload })
      .containsExactly("a")
    scopes.assertNoFailures()
  }

  @Test
  fun `a reject key refuses a call at once while the holder's insert has not returned`() = runTest {
    val stores = LaggingOutboxStores(insertReturnsAfter = 10.seconds)
    val rows = stores.open(Rows.name, Rows.serializer)
    val outbox = dataOver(rows, online = false).outbox(Rows)
    val holder = outbox.enqueue("a", rejectKey = "k")
    runCurrent()

    val refused = outbox.enqueue("b", rejectKey = "k")

    assertThat(refused.assertFailed<CommandRejectedException>().key).isEqualTo("k")
    assertThat(refused.stored.assertFailed<CommandRejectedException>().key).isEqualTo("k")
    holder.stored.awaitSucceeded()
    runCurrent()
    assertThat(rows.entries().first().map { it.payload }).containsExactly("a")
  }

  @Test
  fun `a queue write and a reject write never refuse each other`() = runTest {
    val outbox = outbox(online = false)

    outbox.enqueue("a").stored.awaitSucceeded()
    outbox.enqueue("b", rejectKey = "k").stored.awaitSucceeded()
    outbox.enqueue("c").stored.awaitSucceeded()
    runCurrent()

    assertThat(outbox.entries.first().map { it.payload }).containsExactly("a", "b", "c")
    data.assertNoFailures()
  }

  @Test
  fun `an apply that throws its own CommandRejectedException is reported`() = runTest {
    val own = CommandRejectedException("k")
    val outbox = outbox(online = false, apply = { _, _ -> throw own })

    val handle = outbox.enqueue("a", rejectKey = "k")

    assertThat(handle.awaitFailed<CommandRejectedException>()).isSameInstanceAs(own)
    runCurrent()
    assertThat(data.actionFailures.take()).containsExactly(own)
    assertThat(outbox.entries.first()).isEmpty()
  }

  /**
   * Enqueues [payload] in [outbox] with reject key "k" on [ordering], and passes when the call is
   * refused: its handle and its stored milestone fail with that key, and no entry for [payload] is
   * stored.
   */
  private suspend fun TestScope.assertRefused(
    outbox: Outbox<String>,
    payload: String,
    ordering: OutboxOrdering = OutboxOrdering.Serial,
  ) {
    val handle = outbox.enqueue(payload, ordering, "k")
    assertThat(handle.awaitFailed<CommandRejectedException>().key).isEqualTo("k")
    assertThat(handle.stored.awaitFailed<CommandRejectedException>().key).isEqualTo("k")
    runCurrent()
    assertThat(outbox.entries.first().map { it.payload }).doesNotContain(payload)
  }

  @Test
  fun `a failed apply inserts nothing and fails the handle`() = runTest {
    val outbox = outbox(apply = { _, _ -> error("apply failed") })

    val handle = outbox.enqueue("a")

    assertThat(handle.await()).isInstanceOf<OperationState.Failed>()
    assertThat(outbox.entries.first()).isEmpty()
    assertThat(send.sent).isEmpty()
  }

  @Test
  fun `a transient failure backs off and then sends`() = runTest {
    send.failTransiently()
    val outbox = outbox()

    val handle = outbox.enqueue("a")
    val waiting = outbox.entries.first { it.singleOrNull()?.retryAt != null }.single()
    assertThat(waiting.attempts).isEqualTo(1)
    assertThat(waiting.retryAt).isEqualTo(START + 1.seconds)

    // The deadline on the row and the timer that wakes the drain both follow virtual time
    advanceTimeBy(1.seconds)
    runCurrent()

    assertThat(handle.await()).isEqualTo(OperationState.Succeeded)
    assertThat(send.sent).containsExactly("a")
  }

  @Test
  fun `a permanent failure fails the row and reverts it once`() = runTest {
    send.failPermanently()
    val outbox = outbox()

    assertThat(outbox.enqueue("a").await()).isInstanceOf<OperationState.Failed>()

    assertThat(send.reverted).containsExactly("a")
    assertThat(outbox.entries.first().single().status).isInstanceOf<OutboxStatus.Failed>()
  }

  @Test
  fun `running out of attempts fails the row`() = runTest {
    send.failure = { _, _ -> IllegalStateException("flaky") }
    val outbox = outbox(retry = RetryPolicy(maxAttempts = 1) { 1.seconds })

    assertThat(outbox.enqueue("a").await()).isInstanceOf<OperationState.Failed>()

    assertThat(send.reverted).containsExactly("a")
  }

  @Test
  fun `retry of a reverted entry applies its change again and requeues it`() = runTest {
    send.failPermanently()
    val applied = mutableListOf<Pair<String, EntryId>>()
    val outbox = outbox(apply = { payload, id -> applied += payload to id })
    val id = outbox.enqueueRejected("a")
    assertThat(send.reverted).containsExactly("a")

    // Offline, so the requeued entry waits where the test can read it
    data.online.value = false
    outbox.retry(id)
    runCurrent()

    assertThat(applied).containsExactly("a" to id, "a" to id)
    val requeued = outbox.entries.first().single()
    assertThat(requeued.status).isEqualTo(OutboxStatus.Queued)
    assertThat(requeued.attempts).isEqualTo(0)
    assertThat(requeued.reverted).isFalse()
    assertThat(send.reverted).containsExactly("a")
  }

  @Test
  fun `a retried entry that sends keeps its change applied`() = runTest {
    send.failPermanently()
    data = dataOver(inMemoryOutboxStore())
    val log = mutableListOf<String>()
    val outbox = data.loggedOutbox(log)
    val id = outbox.enqueueRejected("a")

    send.succeed()

    assertThat(outbox.retry(id).await()).isEqualTo(OperationState.Succeeded)
    runCurrent()
    assertThat(send.sent).containsExactly("a")
    assertThat(log).containsExactly("apply a", "revert a", "apply a")
  }

  @Test
  fun `each rejection of a retried entry reverts the change its retry applied`() = runTest {
    send.failPermanently()
    val rows = inMemoryOutboxStore<String>()
    data = dataOver(rows)
    val log = mutableListOf<String>()
    val outbox = data.loggedOutbox(log)
    val id = outbox.enqueueRejected("a")

    outbox.retry(id).awaitFailed<PermanentFailure>()
    runCurrent()
    assertThat(log).containsExactly("apply a", "revert a", "apply a", "revert a")
    assertThat(rows.entry(id).first()?.reverted).isEqualTo(true)

    // The last rejection already reverted the change, so the discard has nothing to undo
    outbox.discard(id).awaitSucceeded()
    assertThat(log).containsExactly("apply a", "revert a", "apply a", "revert a")
  }

  @Test
  fun `discarding a retried entry that waits reverts the change its retry applied`() = runTest {
    send.failPermanently()
    data = dataOver(inMemoryOutboxStore())
    val log = mutableListOf<String>()
    val outbox = data.loggedOutbox(log)
    val id = outbox.enqueueRejected("a")
    data.online.value = false
    val retried = outbox.retry(id)
    runCurrent()
    retried.assertQueued()

    outbox.discard(id).awaitSucceeded()

    retried.assertCancelled()
    assertThat(log).containsExactly("apply a", "revert a", "apply a", "revert a")
  }

  @Test
  fun `a retry that ends a backoff keeps the attempt count and applies nothing`() = runTest {
    send.failTransiently()
    val rows = inMemoryOutboxStore<String>()
    data = dataOver(rows, retry = RetryPolicy { 5.minutes }, clock = testClock(START))
    val log = mutableListOf<String>()
    val outbox = data.loggedOutbox(log)
    val id = outbox.enqueue("a").id
    runCurrent()
    data.online.value = false

    outbox.retry(id)
    runCurrent()

    val waiting = checkNotNull(rows.entry(id).first())
    assertThat(waiting.status).isEqualTo(OutboxStatus.Queued)
    assertThat(waiting.retryAt).isNull()
    assertThat(waiting.attempts).isEqualTo(1)
    assertThat(log).containsExactly("apply a")
  }

  @Test
  fun `a retry whose apply throws leaves the entry failed and reverted`() = runTest {
    send.failPermanently()
    val rows = inMemoryOutboxStore<String>()
    data = dataOver(rows)
    val log = mutableListOf<String>()
    val own = TestFailures()
    val outbox =
      data.outbox(
        Rows,
        apply = { payload, _ ->
          if (log.isNotEmpty()) {
            error("apply failed")
          }
          log += "apply $payload"
        },
        revert = { payload, _ -> log += "revert $payload" },
        onFailure = own,
      )
    val id = outbox.enqueueRejected("a")
    val failed = rows.entry(id).first()

    assertThat(outbox.retry(id).awaitFailed<IllegalStateException>().message)
      .isEqualTo("apply failed")
    runCurrent()

    assertThat(own.take().map { it.message }).containsExactly("apply failed")
    assertThat(rows.entry(id).first()).isEqualTo(failed)
    assertThat(failed?.status).isNotNull().isInstanceOf<OutboxStatus.Failed>()
    assertThat(failed?.reverted).isEqualTo(true)
    // The change that never landed isn't undone
    assertThat(log).containsExactly("apply a", "revert a")
    assertThat(send.attempts).containsExactly("a")
  }

  @Test
  fun `a retry whose requeue write fails reverts the change it applied`() = runTest {
    send.failPermanently()
    val stores = LaggingOutboxStores()
    val rows = stores.open(Rows.name, Rows.serializer)
    data = dataOver(rows)
    val log = mutableListOf<String>()
    val outbox = data.loggedOutbox(log)
    val id = outbox.enqueueRejected("a")
    val failed = rows.entry(id).first()

    stores.failRequeues = true
    outbox.retry(id).awaitFailed<IllegalStateException>()

    assertThat(log).containsExactly("apply a", "revert a", "apply a", "revert a")
    assertThat(rows.entry(id).first()).isEqualTo(failed)
    assertThat(failed?.reverted).isEqualTo(true)

    // The entry can still be retried once the store works
    stores.failRequeues = false
    send.succeed()
    outbox.retry(id).awaitSucceeded()
    assertThat(log).containsExactly("apply a", "revert a", "apply a", "revert a", "apply a")
  }

  @Test
  fun `a retry whose entry another writer discards meanwhile reverts the change it applied`() =
    runTest {
      send.failPermanently()
      val rows = inMemoryOutboxStore<String>()
      data = dataOver(rows)
      val log = mutableListOf<String>()
      val outbox =
        data.outbox(
          Rows,
          apply = { payload, id ->
            // The retry read the row as failed and hasn't requeued it yet
            if (log.isNotEmpty()) {
              rows.discardDirectly(id)
            }
            log += "apply $payload"
          },
          revert = { payload, _ -> log += "revert $payload" },
        )
      val id = outbox.enqueueRejected("a")

      outbox.retry(id).awaitCancelled()

      assertThat(log).containsExactly("apply a", "revert a", "apply a", "revert a")
      assertThat(send.attempts).containsExactly("a")
    }

  @Test
  fun `a retry whose owner stops during its apply still requeues the entry`() = runTest {
    send.failPermanently()
    val rows = inMemoryOutboxStore<String>()
    val scopes = testDataScopeFactory()
    val owner =
      CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
    val applying = CompletableDeferred<Unit>()
    val finishApply = CompletableDeferred<Unit>()
    val log = mutableListOf<String>()
    val outbox =
      scopes
        .create(owner, setOf(Rows.sender(store = rows, send = send)))
        .outbox(
          Rows,
          apply = { payload, _ ->
            if (log.isNotEmpty()) {
              applying.complete(Unit)
              finishApply.await()
            }
            log += "apply $payload"
          },
          revert = { payload, _ -> log += "revert $payload" },
        )
    val id = outbox.enqueueRejected("a")

    outbox.retry(id)
    applying.await()
    owner.cancel()
    finishApply.complete(Unit)
    runCurrent()

    val row = checkNotNull(rows.entry(id).first())
    assertThat(row.status).isEqualTo(OutboxStatus.Queued)
    assertThat(row.reverted).isFalse()
    assertThat(log).containsExactly("apply a", "revert a", "apply a")
  }

  @Test
  fun `a retry whose owner stops before its requeue write fails still reverts the change`() =
    runTest {
      send.failPermanently()
      val rows = inMemoryOutboxStore<String>()
      val requeuing = CompletableDeferred<Unit>()
      val failRequeue = CompletableDeferred<Unit>()
      val failingRequeue =
        object : OutboxStore<String> by rows {
          override suspend fun update(entry: OutboxEntry<String>, expected: OutboxStatus): Boolean {
            if (expected is OutboxStatus.Failed) {
              requeuing.complete(Unit)
              failRequeue.await()
              throw IllegalStateException("Disk full")
            }
            return rows.update(entry, expected)
          }
        }
      val owner =
        CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
      val log = mutableListOf<String>()
      val outbox =
        testDataScopeFactory()
          .create(owner, setOf(Rows.sender(store = failingRequeue, send = send)))
          .loggedOutbox(log)
      val id = outbox.enqueueRejected("a")

      outbox.retry(id)
      requeuing.await()
      owner.cancel()
      failRequeue.complete(Unit)
      runCurrent()

      val row = checkNotNull(rows.entry(id).first())
      assertThat(row.status).isInstanceOf<OutboxStatus.Failed>()
      assertThat(row.reverted).isTrue()
      assertThat(log).containsExactly("apply a", "revert a", "apply a", "revert a")
    }

  /**
   * A retry waits in its read of the sending row while the owner stops and the send fails. The
   * drain then writes the failure itself and starts the revert, and the store answers the read
   * before that revert ends without a check for cancellation.
   */
  @Test
  fun `a retry never applies a change while its owner stops and the revert still runs`() = runTest {
    send.hold("a")
    send.failPermanently()
    val rows = inMemoryOutboxStore<String>()
    val reading = CompletableDeferred<Unit>()
    val finishRead = CompletableDeferred<Unit>()
    var holdNextRead = false
    val slowRead =
      object : OutboxStore<String> by rows {
        override fun entry(id: EntryId): Flow<OutboxEntry<String>?> {
          if (!holdNextRead) {
            return rows.entry(id)
          }
          holdNextRead = false
          // Unlike a flow builder, this doesn't check for cancellation before it emits
          return object : Flow<OutboxEntry<String>?> {
            override suspend fun collect(collector: FlowCollector<OutboxEntry<String>?>) {
              val row =
                withContext(NonCancellable) {
                  reading.complete(Unit)
                  finishRead.await()
                  rows.entry(id).first()
                }
              collector.emit(row)
            }
          }
        }
      }
    val sender =
      Rows.sender(store = slowRead) { payload, id ->
        withContext(NonCancellable) { send(payload, id) }
      }
    val owner =
      CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
    val reverting = CompletableDeferred<Unit>()
    val finishRevert = CompletableDeferred<Unit>()
    val log = mutableListOf<String>()
    val outbox =
      testDataScopeFactory()
        .create(owner, setOf(sender))
        .outbox(
          Rows,
          apply = { payload, _ -> log += "apply $payload" },
          revert = { payload, _ ->
            reverting.complete(Unit)
            finishRevert.await()
            log += "revert $payload"
          },
        )
    val id = outbox.enqueue("a").id
    runCurrent()

    holdNextRead = true
    outbox.retry(id)
    reading.await()
    send.release("a")
    runCurrent()
    owner.cancel()
    reverting.await()
    finishRead.complete(Unit)
    runCurrent()
    finishRevert.complete(Unit)
    runCurrent()

    val row = checkNotNull(rows.entry(id).first())
    assertThat(row.status).isInstanceOf<OutboxStatus.Failed>()
    assertThat(row.reverted).isTrue()
    assertThat(log).containsExactly("apply a", "revert a")
  }

  @Test
  fun `a retry after a restart applies the change through the new handle`() = runTest {
    send.failPermanently()
    val scopes = testDataScopeFactory()
    val owner =
      CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
    val before = mutableListOf<String>()
    val first = scopes.create(owner, setOf(Rows.sender(send = send))).loggedOutbox(before)
    val id = first.enqueueRejected("a")
    owner.cancel()
    runCurrent()

    val after = mutableListOf<String>()
    val later = scopes.create(backgroundScope, setOf(Rows.sender(send = send))).loggedOutbox(after)
    runCurrent()
    // The entry was reverted before the restart, so attaching runs nothing
    assertThat(after).isEmpty()
    send.succeed()
    later.retry(id).awaitSucceeded()

    assertThat(before).containsExactly("apply a", "revert a")
    assertThat(after).containsExactly("apply a")
    assertThat(send.sent).containsExactly("a")
  }

  /** Enqueues [payload], waits until the server has rejected it, and returns its id. */
  private suspend fun Outbox<String>.enqueueRejected(payload: String): EntryId {
    val handle = enqueue(payload)
    handle.awaitFailed<PermanentFailure>()
    return handle.id
  }

  /** The handle on [Rows] in this scope. [log] gets each apply and revert, in order. */
  private fun DataScope.loggedOutbox(log: MutableList<String>): Outbox<String> =
    outbox(
      Rows,
      apply = { payload, _ -> log += "apply $payload" },
      revert = { payload, _ -> log += "revert $payload" },
    )

  @Test
  fun `an enqueue handle reports a retry that raced its insert`() = runTest {
    // The row is stored at once, and its insert returns ten seconds later
    val stores = LaggingOutboxStores(insertReturnsAfter = 10.seconds)
    val rows = stores.open(Rows.name, Rows.serializer)
    val outbox = dataOver(rows).outbox(Rows, revert = send::revert)
    runCurrent()
    send.failPermanently()

    val handle = outbox.enqueue("a")
    runCurrent()
    // The row sent and failed for good before its insert returned
    assertThat(checkNotNull(rows.entry(handle.id).first()).status)
      .isInstanceOf<OutboxStatus.Failed>()
    handle.assertQueued()

    send.succeed()
    outbox.retry(handle.id).awaitSucceeded()
    assertThat(testScheduler.currentTime).isLessThan(10_000)
    assertThat(send.sent).containsExactly("a")

    // The handle follows the retry's attempt once the insert returns
    handle.awaitSucceeded()
    assertThat(send.attempts).containsExactly("a", "a")
  }

  @Test
  fun `discard reverts a queued row and cancels its handle`() = runTest {
    val outbox = outbox(online = false)
    val handle = outbox.enqueue("a")
    val id = outbox.entries.first { it.isNotEmpty() }.single().id

    assertThat(outbox.discard(id).await()).isEqualTo(OperationState.Succeeded)

    assertThat(send.reverted).containsExactly("a")
    assertThat(handle.await()).isEqualTo(OperationState.Cancelled)
    assertThat(outbox.entries.first()).isEmpty()
  }

  @Test
  fun `a superseding entry discards a waiting superseding entry before it on its line`() = runTest {
    val outbox = outbox(online = false)
    val first = outbox.enqueue("a", Superseding)
    first.stored.awaitSucceeded()

    val second = outbox.enqueue("b", Superseding)
    first.awaitCancelled()
    runCurrent()

    assertThat(send.reverted).containsExactly("a")
    assertThat(data.outboxStore<String>(Changes.name).entry(first.id).first()?.status)
      .isEqualTo(OutboxStatus.Discarded)
    data.online.value = true
    second.awaitSucceeded()
    assertThat(send.sent).containsExactly("b")
    assertThat(send.reverted).containsExactly("a")
    data.assertNoFailures()
  }

  @Test
  fun `three superseding entries enqueued offline send only the newest`() = runTest {
    val outbox = outbox(online = false)

    val a = outbox.enqueue("a", Superseding)
    val b = outbox.enqueue("b", Superseding)
    val c = outbox.enqueue("c", Superseding)
    a.awaitCancelled()
    b.awaitCancelled()
    data.online.value = true
    c.awaitSucceeded()

    assertThat(send.sent).containsExactly("c")
    assertThat(send.reverted).containsExactly("a", "b")
    data.assertNoFailures()
  }

  @Test
  fun `a superseding entry leaves one before it that sends and sends after it`() = runTest {
    send.hold("a")
    val outbox = outbox()
    val a = outbox.enqueue("a", Superseding)
    outbox.entries.first { rows -> rows.any { it.status == OutboxStatus.Sending } }

    val b = outbox.enqueue("b", Superseding)
    b.stored.awaitSucceeded()
    runCurrent()

    a.assertRunning()
    send.release("a")
    a.awaitSucceeded()
    b.awaitSucceeded()
    assertThat(send.sent).containsExactly("a", "b")
    assertThat(send.reverted).isEmpty()
    data.assertNoFailures()
  }

  @Test
  fun `a superseding entry leaves a failed one before it as it is`() = runTest {
    val outbox = outbox()
    // Offline once the send ends, so the drain stops before it reads the line again
    send.failure = { payload, _ ->
      data.online.value = false
      PermanentFailure("Rejected $payload")
    }
    val a = outbox.enqueue("a", Superseding)
    a.awaitFailed<PermanentFailure>()
    send.succeed()

    val b = outbox.enqueue("b", Superseding)
    b.stored.awaitSucceeded()
    runCurrent()

    val rows = data.outboxStore<String>(Changes.name)
    assertThat(checkNotNull(rows.entry(a.id).first()).status).isInstanceOf<OutboxStatus.Failed>()
    data.online.value = true
    b.awaitSucceeded()
    assertThat(checkNotNull(rows.entry(a.id).first()).status).isInstanceOf<OutboxStatus.Failed>()
    assertThat(send.sent).containsExactly("b")
    assertThat(send.reverted).containsExactly("a")
  }

  @Test
  fun `a superseding entry does not reach past a waiting entry of another mode`() = runTest {
    val outbox = outbox(online = false)

    val a = outbox.enqueue("a", Superseding)
    val b = outbox.enqueue("b", key = "k")
    val c = outbox.enqueue("c", Superseding)
    c.stored.awaitSucceeded()
    runCurrent()
    data.online.value = true
    c.awaitSucceeded()

    a.assertSucceeded()
    b.assertSucceeded()
    assertThat(send.sent).containsExactly("a", "b", "c")
    assertThat(send.reverted).isEmpty()
    data.assertNoFailures()
  }

  @Test
  fun `a superseding entry leaves a superseding entry on another line`() = runTest {
    val outbox = outbox(online = false)

    val a = outbox.enqueue("a", Superseding)
    val b = outbox.enqueue("b", OutboxOrdering.Supersede("other"))
    b.stored.awaitSucceeded()
    runCurrent()
    data.online.value = true

    a.awaitSucceeded()
    b.awaitSucceeded()
    // Lines never wait on each other, so either may send first
    assertThat(send.sent.toSet()).isEqualTo(setOf("a", "b"))
    assertThat(send.reverted).isEmpty()
    data.assertNoFailures()
  }

  @Test
  fun `a superseding entry does not discard one stored before a restart`() = runTest {
    val scopes = testDataScopeFactory(online = false)
    val owner =
      CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
    val first = scopes.create(owner, setOf(Notes.sender(send = send))).outbox(Notes)
    first.enqueue("a", Superseding).stored.awaitSucceeded()
    owner.cancel()
    runCurrent()

    val later =
      scopes
        .create(backgroundScope, setOf(Notes.sender(send = send)))
        .outbox(Notes, revert = send::revert)
    later.enqueue("b", Superseding).stored.awaitSucceeded()
    runCurrent()
    scopes.online.value = true
    scopes.outboxStore<String>("notes").entries().first { it.isEmpty() }

    assertThat(send.sent).containsExactly("a", "b")
    assertThat(send.reverted).isEmpty()
    scopes.assertNoFailures()
  }

  @Test
  fun `a superseded entry whose discard fails on the store stays and both send in order`() =
    runTest {
      val stores = LaggingOutboxStores()
      stores.failDiscards = true
      val data = dataOver(stores.open(Rows.name, Rows.serializer), online = false)
      val outbox = data.outbox(Rows, revert = send::revert)

      val a = outbox.enqueue("a", Superseding)
      val b = outbox.enqueue("b", Superseding)
      b.stored.awaitSucceeded()
      runCurrent()

      assertThat(data.actionFailures.take().single().message).isEqualTo("Disk error")
      a.assertQueued()
      data.online.value = true
      b.awaitSucceeded()
      a.assertSucceeded()
      assertThat(send.sent).containsExactly("a", "b")
      assertThat(send.reverted).isEmpty()
    }

  /**
   * The first owner stops while a's send is in flight. The next owner's sender sends a with no
   * handle attached, so a waits for a handle's commit, and then starts b's send. A handle that
   * attaches during that send commits a without waiting for it. b commits after a once the server
   * takes it, and each commits once.
   */
  @Test
  fun `a handle that attaches during a send commits an entry sent before it`() = runTest {
    val listeners = RecordingEventListeners()
    val scopes = testDataScopeFactory(listeners = listeners)
    val owner =
      CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
    val first = scopes.create(owner, setOf(Notes.sender(send = send))).outbox(Notes)
    send.hold("a")
    val a = first.enqueue("a")
    val b = first.enqueue("b")
    b.stored.awaitSucceeded()
    runCurrent()
    owner.cancel()
    runCurrent()

    val later = scopes.create(backgroundScope, setOf(Notes.sender(send = send)))
    send.hold("b")
    send.release("a")
    runCurrent()
    val rows = scopes.outboxStore<String>("notes")
    assertThat(rows.owed().map { it.id }, "owed before a handle attaches").containsExactly(a.id)

    val _ = later.outbox(Notes)
    runCurrent()
    assertThat(rows.owed(), "owed once a handle attached").isEmpty()

    send.release("b")
    runCurrent()
    assertThat(listeners.of("outbox notes").filter { it.startsWith("committed") })
      .containsExactly("committed ${a.id.value}", "committed ${b.id.value}")
    assertThat(send.sent).containsExactly("a", "b")
    scopes.assertNoFailures()
  }

  /**
   * Like the test above, but the server rejects a for good with no handle attached, so a waits for
   * a handle's revert. A handle that attaches during b's send reverts a without waiting for it.
   */
  @Test
  fun `a handle that attaches during a send reverts an entry that failed before it`() = runTest {
    val scopes = testDataScopeFactory()
    val owner =
      CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
    val first = scopes.create(owner, setOf(Notes.sender(send = send))).outbox(Notes)
    send.hold("a")
    first.enqueue("a")
    first.enqueue("b").stored.awaitSucceeded()
    runCurrent()
    owner.cancel()
    runCurrent()

    send.failure = { payload, _ ->
      if (payload == "a") {
        PermanentFailure("Rejected a")
      } else {
        null
      }
    }
    val later = scopes.create(backgroundScope, setOf(Notes.sender(send = send)))
    send.hold("b")
    send.release("a")
    runCurrent()
    assertThat(send.reverted, "reverts before a handle attaches").isEmpty()

    val _ = later.outbox(Notes, revert = send::revert)
    runCurrent()
    assertThat(send.reverted, "reverts once a handle attached").containsExactly("a")

    send.release("b")
    runCurrent()
    assertThat(send.sent).containsExactly("b")
  }

  /**
   * a fails for now and backs off, then fails for good once its wait ends. A failed entry no longer
   * backs off, so it lists no retry time.
   */
  @Test
  fun `an entry that fails for good after a backoff lists no retry time`() = runTest {
    send.failTransiently(times = 2)
    val outbox = outbox(retry = RetryPolicy(maxAttempts = 2) { 1.seconds })

    outbox.enqueue("a").awaitFailed<PermanentFailure>()
    runCurrent()

    val failed = outbox.entries.first().single()
    assertThat(failed.status).isInstanceOf<OutboxStatus.Failed>()
    assertThat(failed.retryAt).isNull()
  }

  @Test
  fun `a line that drained keeps no superseding entry`() = runTest {
    val outbox = outbox()

    outbox.enqueue("a", Superseding).awaitSucceeded()
    runCurrent()

    assertThat(outbox.keysSuperseding).isEqualTo(0)
    data.assertNoFailures()
  }

  @Test
  fun `rows wait for the network`() = runTest {
    val outbox = outbox(online = false)

    val handle = outbox.enqueue("a")
    outbox.entries.first { it.isNotEmpty() }
    testScheduler.runCurrent()
    assertThat(send.sent).isEmpty()

    data.online.value = true
    assertThat(handle.await()).isEqualTo(OperationState.Succeeded)
    assertThat(send.sent).containsExactly("a")
  }

  @Test
  fun `operation re-attaches to a row by id`() = runTest {
    send.hold("a")
    val outbox = outbox()
    outbox.enqueue("a")
    val id = outbox.entries.first { it.isNotEmpty() }.single().id

    val reattached = outbox.operation(id)
    send.release("a")

    assertThat(reattached.await()).isEqualTo(OperationState.Succeeded)
    assertThat(outbox.operation(EntryId("unknown")).await()).isEqualTo(OperationState.Cancelled)
  }

  @Test
  fun `a rejected insert undoes the optimistic change`() = runTest {
    val rows = inMemoryOutboxStore<String>()
    // Stores nothing and throws, like a full disk
    val full =
      object : OutboxStore<String> by rows {
        override suspend fun insert(
          id: EntryId,
          key: String,
          payload: String,
          rejectKey: String?,
        ): Unit = throw IllegalStateException("Disk full")
      }
    var applied = false
    val outbox =
      dataOver(full)
        .outbox(Rows, apply = { _, _ -> applied = true }, revert = { _, _ -> applied = false })

    val handle = outbox.enqueue("a")
    handle.awaitFailed<IllegalStateException>()

    // Nothing was stored, so the stored milestone failed too
    handle.stored.assertFailed<IllegalStateException>()
    assertThat(applied).isFalse()
    assertThat(rows.entries().first()).isEmpty()
  }

  @Test
  fun `the stored milestone settles once the row is in and before the send`() = runTest {
    val outbox = outbox(online = false)

    val handle = outbox.enqueue("a")
    handle.stored.awaitSucceeded()

    // The row waits for the network, and the handle still follows it
    handle.assertQueued()
    assertThat(send.attempts).isEmpty()
    data.online.value = true
    handle.awaitSucceeded()
  }

  @Test
  fun `an enqueue whose owner stopped before the write cancels the stored milestone`() = runTest {
    val scopes = testDataScopeFactory(online = false)
    val owner =
      CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
    val outbox = scopes.create(owner, setOf(Notes.sender(send = send))).outbox(Notes)
    owner.cancel()

    val handle = outbox.enqueue("a")

    handle.stored.awaitCancelled()
    handle.awaitCancelled()
    assertThat(scopes.outboxStore<String>("notes").entries().first()).isEmpty()
  }

  @Test
  fun `stopping the owner cancels its pending handles and keeps the rows`() = runTest {
    val scopes = testDataScopeFactory(online = false)
    val owner =
      CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
    val outbox = scopes.create(owner, setOf(Notes.sender(send = send))).outbox(Notes)
    val handle = outbox.enqueue("a")
    val rows = scopes.outboxStore<String>("notes").entries()
    rows.first { it.isNotEmpty() }
    val attached = outbox.operation(handle.id)

    owner.cancel()
    runCurrent()

    handle.assertCancelled()
    attached.assertCancelled()
    outbox.operation(handle.id).assertCancelled()
    assertThat(outbox.rowsFollowed).isEqualTo(0)
    // The row is in, so the stored milestone stands, and the next owner sends it
    handle.stored.assertSucceeded()
    assertThat(rows.first().single().id).isEqualTo(handle.id)
  }

  @Test
  fun `a handle whose row cannot be read is reported and still settles by its send`() = runTest {
    val rows = inMemoryOutboxStore<String>()
    val unreadable =
      object : OutboxStore<String> by rows {
        override fun entry(id: EntryId): Flow<OutboxEntry<String>?> = flow {
          throw IllegalStateException("Corrupt row")
        }
      }
    val data = dataOver(unreadable)
    val outbox = data.outbox(Rows)

    // A failed read says nothing about the row, so it never settles the handle
    outbox.enqueue("a").awaitSucceeded()

    assertThat(send.sent).containsExactly("a")
    assertThat(data.actionFailures.take().map { it.message }.distinct())
      .containsExactly("Corrupt row")
  }

  @Test
  fun `discarding a head that is backing off sends the next row now`() = runTest {
    send.failure = { payload, _ -> IllegalStateException("Transient").takeIf { payload == "a" } }
    val outbox = outbox(retry = RetryPolicy(maxAttempts = 3) { 5.minutes })
    outbox.enqueue("a", key = "k")
    val b = outbox.enqueue("b", key = "k")
    val a = outbox.entries.first { rows -> rows.any { it.retryAt != null } }.first()

    val discarded = outbox.discard(a.id)
    // No time passes, so only the discard can wake the key
    testScheduler.runCurrent()

    discarded.assertSucceeded()
    b.assertSucceeded()
    assertThat(send.sent).containsExactly("b")
  }

  @Test
  fun `discarding a head while its backoff is written sends the next row now`() = runTest {
    send.failure = { payload, _ -> IllegalStateException("Transient").takeIf { payload == "a" } }
    val rows = inMemoryOutboxStore<String>()
    val published = CompletableDeferred<Unit>()
    val finishWrite = CompletableDeferred<Unit>()
    // Shows the backoff before the write returns, like a database that notifies inside its
    // transaction
    val slow =
      object : OutboxStore<String> by rows {
        override suspend fun update(entry: OutboxEntry<String>, expected: OutboxStatus): Boolean {
          val wrote = rows.update(entry, expected)
          if (entry.retryAt != null && !published.isCompleted) {
            published.complete(Unit)
            finishWrite.await()
          }
          return wrote
        }
      }
    val outbox = dataOver(slow, retry = RetryPolicy(maxAttempts = 3) { 5.minutes }).outbox(Rows)
    val a = outbox.enqueue("a", key = "k")
    val b = outbox.enqueue("b", key = "k")
    published.await()

    val discarded = outbox.discard(rows.entries().first().first { it.payload == "a" }.id)
    testScheduler.runCurrent()
    finishWrite.complete(Unit)
    // No time passes, so the backoff written for the discarded row must not hold the key
    testScheduler.runCurrent()

    discarded.assertSucceeded()
    a.assertCancelled()
    b.assertSucceeded()
    assertThat(send.sent).containsExactly("b")
  }

  @Test
  fun `a discard whose owner stops during its write still undoes the change`() = runTest {
    val rows = inMemoryOutboxStore<String>()
    val pausing = PauseAfterRevertedWrite(rows)
    val scopes = testDataScopeFactory(online = false)
    val owner =
      CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
    var undone = 0
    val outbox =
      scopes
        .create(owner, setOf(Rows.sender(store = pausing, send = send)))
        .outbox(Rows, revert = { _, _ -> undone++ })
    outbox.enqueue("a")
    val id = rows.entries().first { it.isNotEmpty() }.single().id

    outbox.discard(id)
    pausing.written.await()
    owner.cancel()
    pausing.finish.complete(Unit)
    testScheduler.runCurrent()

    // The row says reverted, so the undo ran
    assertThat(undone).isEqualTo(1)
    assertThat(rows.entry(id).first()?.reverted).isEqualTo(true)
  }

  @Test
  fun `a rejection whose owner stops during its write still undoes the change`() = runTest {
    send.failPermanently()
    val rows = inMemoryOutboxStore<String>()
    val pausing = PauseAfterRevertedWrite(rows)
    val scopes = testDataScopeFactory()
    val owner =
      CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
    var undone = 0
    scopes
      .create(owner, setOf(Rows.sender(store = pausing, send = send)))
      .outbox(Rows, revert = { _, _ -> undone++ })
      .enqueue("a")

    pausing.written.await()
    owner.cancel()
    pausing.finish.complete(Unit)
    testScheduler.runCurrent()
    assertThat(undone).isEqualTo(1)

    // A fresh owner sees the row as failed and reverted, and a discard doesn't undo it twice
    val fresh =
      scopes
        .create(backgroundScope, setOf(Rows.sender(store = rows, send = send)))
        .outbox(Rows, revert = { _, _ -> undone++ })
    val id = rows.entries().first().single().id
    fresh.discard(id).awaitSucceeded()
    assertThat(undone).isEqualTo(1)
  }

  @Test
  fun `a store that fails to report its rows once still sends them`() = runTest {
    val rows = inMemoryOutboxStore<String>()
    rows.insertNew("k", "a")
    var failNextRead = true
    // The watcher reads the heads
    val flaky =
      object : OutboxStore<String> by rows {
        override fun heads(): Flow<List<OutboxEntry<String>>> = flow {
          if (failNextRead) {
            failNextRead = false
            throw IllegalStateException("Disk busy")
          }
          emitAll(rows.heads())
        }
      }
    val data = dataOver(flaky)

    val _ = data.outbox(Rows)
    testScheduler.runCurrent()
    data.actionFailures.assertSingle<IllegalStateException>()
    testScheduler.advanceTimeBy(1.minutes)
    testScheduler.runCurrent()

    assertThat(send.sent).containsExactly("a")
  }

  @Test
  fun `a handle keeps its own attempt's result when a retry succeeds first`() = runTest {
    send.failPermanently()
    val rows = inMemoryOutboxStore<String>()
    val firstView = CompletableDeferred<Unit>()
    var holdNextView = true
    // Holds the first view of a row, like an observer that falls behind
    val slowView =
      object : OutboxStore<String> by rows {
        override fun entry(id: EntryId): Flow<OutboxEntry<String>?> = flow {
          if (holdNextView) {
            holdNextView = false
            firstView.await()
          }
          emitAll(rows.entry(id))
        }
      }
    val outbox = dataOver(slowView).outbox(Rows, revert = send::revert)
    val original = outbox.enqueue("a")
    testScheduler.runCurrent()

    send.succeed()
    val retried = outbox.retry(rows.entries().first().single().id)
    testScheduler.runCurrent()
    firstView.complete(Unit)
    testScheduler.runCurrent()

    retried.assertSucceeded()
    original.assertFailed<PermanentFailure>()
  }

  @Test
  fun `a retry started while the failed status is written reports its own result`() = runTest {
    send.failPermanently()
    val rows = inMemoryOutboxStore<String>()
    val failedShown = CompletableDeferred<Unit>()
    val finishFailed = CompletableDeferred<Unit>()
    // Publishes the failed status, then pauses before the update returns
    val slowFailure =
      object : OutboxStore<String> by rows {
        override suspend fun update(entry: OutboxEntry<String>, expected: OutboxStatus): Boolean {
          val updated = rows.update(entry, expected)
          if (entry.status is OutboxStatus.Failed && failedShown.complete(Unit)) {
            finishFailed.await()
          }
          return updated
        }
      }
    val outbox = dataOver(slowFailure).outbox(Rows, revert = send::revert)
    val original = outbox.enqueue("a")
    failedShown.await()

    send.succeed()
    val retried = outbox.retry(rows.entries().first().single().id)
    testScheduler.runCurrent()
    finishFailed.complete(Unit)
    testScheduler.runCurrent()

    original.assertFailed<PermanentFailure>()
    retried.assertSucceeded()
    assertThat(send.sent).containsExactly("a")
  }

  @Test
  fun `a retry whose requeue throws fails with that exception`() = runTest {
    send.failTransiently()
    val rows = inMemoryOutboxStore<String>()
    val diskFull = IllegalStateException("Disk full")
    var failUpdates = false
    val failingRequeue =
      object : OutboxStore<String> by rows {
        override suspend fun update(entry: OutboxEntry<String>, expected: OutboxStatus): Boolean {
          if (failUpdates) {
            throw diskFull
          }
          return rows.update(entry, expected)
        }
      }
    data = dataOver(failingRequeue, clock = testClock(START))
    val outbox = data.outbox(Rows, revert = send::revert)
    outbox.enqueue("a")
    testScheduler.runCurrent()
    // Backing off after the failed attempt, and offline, so nothing else touches the row
    data.online.value = false
    assertThat(rows.entries().first().single().retryAt).isNotNull()

    failUpdates = true
    val retried = outbox.retry(rows.entries().first().single().id)
    testScheduler.runCurrent()

    assertThat(retried.awaitFailed<IllegalStateException>()).isSameInstanceAs(diskFull)
    assertThat(data.actionFailures.take()).containsExactly(diskFull)
  }

  @Test
  fun `a retried row sends after a later row the drain already read`() = runTest {
    val rows = inMemoryOutboxStore<String>()
    val (a, b) = failedThenQueued(rows)
    val claimReached = CompletableDeferred<Unit>()
    val finishClaim = CompletableDeferred<Unit>()
    // Pauses the drain's claim of b, after the drain read b as the head
    val slowClaim =
      object : OutboxStore<String> by rows {
        override suspend fun update(entry: OutboxEntry<String>, expected: OutboxStatus): Boolean {
          if (
            entry.id == b && entry.status == OutboxStatus.Sending && claimReached.complete(Unit)
          ) {
            finishClaim.await()
          }
          return rows.update(entry, expected)
        }
      }
    val data = dataOver(slowClaim)
    val outbox = data.outbox(Rows, revert = send::revert)
    claimReached.await()

    val retried = outbox.retry(a)
    runCurrent()

    // a is the stored head again, but the drain already read b
    assertThat(rows.head("k")?.id).isEqualTo(a)
    assertThat(rows.entry(b).first()?.status).isEqualTo(OutboxStatus.Queued)
    assertThat(send.attempts).isEmpty()

    finishClaim.complete(Unit)
    retried.awaitSucceeded()

    assertThat(send.sent).containsExactly("b", "a")
    data.assertNoFailures()
  }

  @Test
  fun `a retried row sends before a later row the drain has not read`() = runTest {
    val rows = inMemoryOutboxStore<String>()
    val (a, _) = failedThenQueued(rows)
    // Offline, so the drain reads no head before the requeue
    val data = dataOver(rows, online = false)
    val outbox = data.outbox(Rows, revert = send::revert)

    val retried = outbox.retry(a)
    rows.entry(a).first { it?.status == OutboxStatus.Queued }
    data.online.value = true
    retried.awaitSucceeded()
    rows.entries().first { it.isEmpty() }

    assertThat(send.sent).containsExactly("a", "b")
    data.assertNoFailures()
  }

  /**
   * Stores an older row a that failed and was reverted, then a later Queued row b, both on key k.
   * Returns their ids.
   */
  private suspend fun failedThenQueued(rows: OutboxStore<String>): Pair<EntryId, EntryId> {
    val a = rows.insertNew("k", "a")
    val b = rows.insertNew("k", "b")
    val queued = checkNotNull(rows.entry(a).first())
    val failed = queued.copy(status = OutboxStatus.Failed("Rejected"), reverted = true)
    assertThat(rows.update(failed, expected = OutboxStatus.Queued)).isTrue()
    return a to b
  }

  @Test
  fun `a send that cannot be retried fails once and the next row sends`() = runTest {
    val rejected = IllegalArgumentException("400 Bad Request")
    send.failure = { payload, _ -> rejected.takeIf { payload == "a" } }
    data =
      testDataScope(
        clock = testClock(START),
        retry = RetryPolicy.exponential(retryable = { it !is IllegalArgumentException }),
        senders = setOf(Changes.sender(send = send)),
      )
    val outbox = data.outbox(Changes, revert = send::revert)

    val first = outbox.enqueue("a", key = "k")
    val second = outbox.enqueue("b", key = "k")

    val failure = first.awaitFailed<PermanentFailure>()
    assertThat(failure.message).isEqualTo(rejected.toString())
    assertThat(failure.cause).isSameInstanceAs(rejected)
    second.awaitSucceeded()
    assertThat(data.actionFailures.take()).containsExactly(rejected)
    assertThat(send.attempts("a")).isEqualTo(1)
    assertThat(send.reverted).containsExactly("a")
    assertThat(send.sent).containsExactly("b")
  }

  @Test
  fun `a row whose drain went offline mid read stays queued`() = runTest {
    send.failure = { _, _ -> IllegalStateException("No network") }
    val rows = inMemoryOutboxStore<String>()
    val paused = CompletableDeferred<Unit>()
    val resume = CompletableDeferred<Unit>()
    var pauseNextRead = false
    val slowRead =
      object : OutboxStore<String> by rows {
        override suspend fun head(key: String): OutboxEntry<String>? {
          if (pauseNextRead) {
            pauseNextRead = false
            paused.complete(Unit)
            resume.await()
          }
          return rows.head(key)
        }
      }
    val data = dataOver(slowRead, retry = RetryPolicy(maxAttempts = 1) { 1.seconds })
    val outbox = data.outbox(Rows, revert = send::revert)
    testScheduler.runCurrent()

    // The drain for the new row pauses in its read of the head
    pauseNextRead = true
    val handle = outbox.enqueue("a")
    paused.await()
    data.online.value = false
    testScheduler.runCurrent()
    resume.complete(Unit)
    testScheduler.runCurrent()

    assertThat(send.attempts).isEmpty()
    assertThat(send.reverted).isEmpty()
    handle.assertQueued()
    send.succeed()
    data.online.value = true
    testScheduler.runCurrent()
    handle.assertSucceeded()
  }

  /**
   * Pauses the first update that marks a row reverted, after it commits and before it returns, like
   * a database that notifies inside its transaction.
   */
  private class PauseAfterRevertedWrite(private val rows: OutboxStore<String>) :
    OutboxStore<String> by rows {
    val written = CompletableDeferred<Unit>()
    val finish = CompletableDeferred<Unit>()

    override suspend fun update(entry: OutboxEntry<String>, expected: OutboxStatus): Boolean {
      val wrote = rows.update(entry, expected)
      if (entry.reverted && !written.isCompleted) {
        written.complete(Unit)
        finish.await()
      }
      return wrote
    }
  }

  @Test
  fun `discarding a row behind a backing-off head keeps the head waiting`() = runTest {
    send.failure = { payload, _ -> IllegalStateException("Transient").takeIf { payload == "a" } }
    val outbox = outbox(retry = RetryPolicy(maxAttempts = 3) { 5.minutes })
    val a = outbox.enqueue("a", key = "k")
    val b = outbox.enqueue("b", key = "k")
    val c = outbox.enqueue("c", key = "k")
    val rows = outbox.entries.first { rows -> rows.any { it.retryAt != null } }

    outbox.discard(rows.single { it.payload == "b" }.id)
    testScheduler.runCurrent()

    b.assertCancelled()
    a.assertQueued()
    c.assertQueued()
    assertThat(send.attempts).containsExactly("a")
  }

  @Test
  fun `a drain whose read of the head fails tries again on its own`() = runTest {
    val rows = inMemoryOutboxStore<String>()
    val id = rows.insertNew("k", "a")
    var failNextRead = true
    // The drain reads its key's head, and the watcher reads every head without this
    val flaky =
      object : OutboxStore<String> by rows {
        override suspend fun head(key: String): OutboxEntry<String>? {
          if (failNextRead) {
            failNextRead = false
            throw IllegalStateException("Disk busy")
          }
          return rows.head(key)
        }
      }

    assertDrainRecovers(flaky, id)
  }

  @Test
  fun `a drain whose claim of the head fails tries again on its own`() = runTest {
    val rows = inMemoryOutboxStore<String>()
    val id = rows.insertNew("k", "a")
    var failClaim = true
    val flaky =
      object : OutboxStore<String> by rows {
        override suspend fun update(entry: OutboxEntry<String>, expected: OutboxStatus): Boolean {
          if (failClaim && entry.status == OutboxStatus.Sending) {
            failClaim = false
            throw IllegalStateException("Disk busy")
          }
          return rows.update(entry, expected)
        }
      }

    assertDrainRecovers(flaky, id)
  }

  @Test
  fun `a send whose write of its wait fails still waits before it sends again`() = runTest {
    send.failTransiently()
    val rows = inMemoryOutboxStore<String>()
    var failWait = true
    // Only the write after a failed send carries a deadline
    val flaky =
      object : OutboxStore<String> by rows {
        override suspend fun update(entry: OutboxEntry<String>, expected: OutboxStatus): Boolean {
          if (failWait && entry.retryAt != null) {
            failWait = false
            throw IllegalStateException("Disk full")
          }
          return rows.update(entry, expected)
        }
      }
    val listeners = RecordingEventListeners()
    val retry = RetryPolicy(maxAttempts = 3) { 10.seconds }
    val data =
      testDataScope(
        clock = testClock(START),
        senders = setOf(Rows.sender(store = flaky, retry = retry, send = send)),
        listeners = listeners,
      )
    val handle = data.outbox(Rows, revert = send::revert).enqueue("a")
    testScheduler.runCurrent()

    assertThat(send.attempts).containsExactly("a")
    assertThat(data.actionFailures.assertSingle<IllegalStateException>())
      .messageContains("Disk full")
    val waiting = rows.entries().first().single()
    assertThat(waiting.status).isEqualTo(OutboxStatus.Queued)
    assertThat(waiting.attempts).isEqualTo(1)
    assertThat(waiting.retryAt).isEqualTo(START + 10.seconds)
    handle.assertQueued()

    // Past the drain's pause after the store failure
    testScheduler.advanceTimeBy(2.seconds)
    testScheduler.runCurrent()
    assertThat(send.attempts).containsExactly("a")

    testScheduler.advanceTimeBy(8.seconds)
    testScheduler.runCurrent()
    handle.assertSucceeded()
    val id = handle.id.value
    assertThat(listeners.of("outbox rows").filter { it.startsWith("send ") })
      .containsExactly("send $id #1", "send $id #2")
  }

  @Test
  fun `a send whose write of its wait keeps failing sends again once the write lands`() = runTest {
    send.failTransiently()
    val rows = inMemoryOutboxStore<String>()
    var failWaits = true
    val flaky =
      object : OutboxStore<String> by rows {
        override suspend fun update(entry: OutboxEntry<String>, expected: OutboxStatus): Boolean {
          if (failWaits && entry.retryAt != null) {
            throw IllegalStateException("Disk full")
          }
          return rows.update(entry, expected)
        }
      }
    val retry = RetryPolicy(maxAttempts = 3) { 10.seconds }
    data = dataOver(flaky, retry = retry, clock = testClock(START))
    val handle = data.outbox(Rows, revert = send::revert).enqueue("a")
    testScheduler.runCurrent()

    // Longer than the policy's wait
    testScheduler.advanceTimeBy(30.seconds)
    testScheduler.runCurrent()
    assertThat(send.attempts).containsExactly("a")
    val reports = data.actionFailures.take()
    assertThat(reports).isNotEmpty()
    assertThat(reports).each { it.messageContains("Disk full") }

    failWaits = false
    // The longest pause after a store failure
    testScheduler.advanceTimeBy(1.minutes)
    testScheduler.runCurrent()
    handle.assertSucceeded()
    assertThat(send.attempts).containsExactly("a", "a")
    data.assertNoFailures()
  }

  @Test
  fun `a claim that throws once the wait is over does not wait again`() = runTest {
    val rows = inMemoryOutboxStore<String>()
    var claimThrewAt: Long? = null
    val failingClaim =
      object : OutboxStore<String> by rows {
        override suspend fun update(entry: OutboxEntry<String>, expected: OutboxStatus): Boolean {
          val claim = entry.status == OutboxStatus.Sending && expected == OutboxStatus.Queued
          if (claim && entry.attempts == 1 && claimThrewAt == null) {
            claimThrewAt = testScheduler.currentTime
            throw IllegalStateException("Disk error")
          }
          return rows.update(entry, expected)
        }
      }
    val sendTimes = mutableListOf<Long>()
    send.failTransiently(times = 1)
    // The clock stands still, so only the policy's bound ends the wait and the deadline stays ahead
    val retry = RetryPolicy(maxDelay = 5.minutes) { 5.minutes }
    val _ =
      DataScope.Factory(
          onFailure = TestFailures(),
          online = MutableStateFlow(true),
          clock = frozenClock(START),
        )
        .create(
          backgroundScope,
          setOf(
            Rows.sender(store = failingClaim, retry = retry) { payload, id ->
              sendTimes += testScheduler.currentTime
              send(payload, id)
            }
          ),
        )
    rows.insertNew("k", "a")
    runCurrent()
    check(sendTimes == listOf(0L)) { "setup: the first send did not run at once" }

    advanceTimeBy(15.minutes)
    runCurrent()

    val threwAt = checkNotNull(claimThrewAt) { "setup: the claim never threw" }
    assertThat(sendTimes).hasSize(2)
    assertThat(sendTimes[1] - threwAt).isLessThanOrEqualTo(5.seconds.inWholeMilliseconds)
  }

  /** The drain fails once with the watcher healthy, so no new row or reconnect starts another. */
  private fun TestScope.assertDrainRecovers(rows: OutboxStore<String>, id: EntryId) {
    val data = dataOver(rows)
    val handle = data.outbox(Rows).operation(id)
    testScheduler.runCurrent()
    data.actionFailures.assertSingle<IllegalStateException>()
    handle.assertQueued()

    testScheduler.advanceTimeBy(1.minutes)
    testScheduler.runCurrent()
    handle.assertSucceeded()
    assertThat(send.sent).containsExactly("a")
  }

  @Test
  fun `an enqueue and a reconnect send while the watcher pauses after a store failure`() = runTest {
    val rows = inMemoryOutboxStore<String>()
    rows.insertNew("stored", "a")
    var failNextRead = true
    // The watcher reads the heads
    val flaky =
      object : OutboxStore<String> by rows {
        override fun heads(): Flow<List<OutboxEntry<String>>> = flow {
          if (failNextRead) {
            failNextRead = false
            throw IllegalStateException("Disk busy")
          }
          emitAll(rows.heads())
        }
      }
    val data = dataOver(flaky)
    val outbox = data.outbox(Rows)
    testScheduler.runCurrent()
    data.actionFailures.assertSingle<IllegalStateException>()

    // No virtual time passes, so the watcher's pause hasn't ended
    outbox.enqueue("b", key = "new")
    testScheduler.runCurrent()
    assertThat(send.sent).containsExactly("b")
    data.online.value = false
    testScheduler.runCurrent()
    data.online.value = true
    testScheduler.runCurrent()

    assertThat(send.sent).containsExactly("b", "a")
  }

  @Test
  fun `a reconnect sends a row whose saved deadline passed while offline`() = runTest {
    send.failTransiently()
    val outbox = outbox(retry = RetryPolicy(maxAttempts = 3) { 5.minutes })
    val handle = outbox.enqueue("a")
    testScheduler.runCurrent()
    data.online.value = false
    testScheduler.runCurrent()

    // Wall time passes the deadline while the timer still waits, like while the device sleeps
    data.clock.shift(10.minutes)
    data.online.value = true
    testScheduler.runCurrent()

    handle.assertSucceeded()
    assertThat(send.attempts("a")).isEqualTo(2)
  }

  @Test
  fun `a row left sending resends at once despite a later deadline`() = runTest {
    val rows = inMemoryOutboxStore<String>()
    val id = rows.insertNew("k", "a")
    val row = checkNotNull(rows.entry(id).first())
    // A process claimed the row with a deadline ahead and died during the send
    val sending = row.copy(status = OutboxStatus.Sending, retryAt = START + 5.minutes)
    assertThat(rows.update(sending, expected = OutboxStatus.Queued)).isTrue()

    val _ = dataOver(rows, clock = testClock(START)).outbox(Rows)
    runCurrent()

    assertThat(send.sent).containsExactly("a")
  }

  @Test
  fun `a clock moved back keeps a backing-off row waiting for its deadline`() = runTest {
    send.failTransiently()
    val outbox = outbox(retry = RetryPolicy(maxAttempts = 3) { 5.minutes })
    val handle = outbox.enqueue("a")
    testScheduler.runCurrent()

    data.clock.shift(-4.minutes)
    testScheduler.advanceTimeBy(5.minutes)
    testScheduler.runCurrent()
    assertThat(send.attempts("a")).isEqualTo(1)

    testScheduler.advanceTimeBy(4.minutes)
    testScheduler.runCurrent()
    handle.assertSucceeded()
  }

  @Test
  fun `a data scope whose outbox fails to build leaves its name free`() = runTest {
    val rows = InMemoryOutboxStores()
    var failToOpen = true
    val stores =
      object : OutboxStores {
        override fun <E> open(name: String, serializer: KSerializer<E>): OutboxStore<E> {
          val opened = rows.open(name, serializer)
          return object : OutboxStore<E> by opened {
            override fun entries(): Flow<List<OutboxEntry<E>>> {
              if (failToOpen) {
                failToOpen = false
                throw IllegalStateException("Rows did not open")
              }
              return opened.entries()
            }
          }
        }

        override suspend fun clearAll() = rows.clearAll()
      }
    val factory = DataScope.Factory(onFailure = {}, stores = stores)
    val senders = setOf(Notes.sender(send = send))

    assertFailsWith<IllegalStateException> { factory.create(backgroundScope, senders) }
    factory.create(backgroundScope, senders).outbox(Notes).enqueue("a").awaitSucceeded()

    assertThat(send.sent).containsExactly("a")
    // Once built, it still keeps the name from a second data scope
    assertFailsWith<IllegalStateException> { factory.create(backgroundScope, senders) }
  }

  @Test
  fun `a name stays claimed until an engine stopped by a failed build has finished`() = runTest {
    val rows = InMemoryOutboxStores()
    val reading = CompletableDeferred<Unit>()
    val cleanup = CompletableDeferred<Unit>()
    val stores =
      object : OutboxStores {
        override fun <E> open(name: String, serializer: KSerializer<E>): OutboxStore<E> {
          val opened = rows.open(name, serializer)
          return object : OutboxStore<E> by opened {
            override fun entries(): Flow<List<OutboxEntry<E>>> {
              check(name != Broken.name) { "Rows did not open" }
              // The first read of the rows ignores cancellation until the test lets it finish
              return flow {
                reading.complete(Unit)
                withContext(NonCancellable) { cleanup.await() }
                emitAll(opened.entries())
              }
            }
          }
        }

        override suspend fun clearAll() = rows.clearAll()
      }
    val factory = DataScope.Factory(onFailure = {}, stores = stores)
    val eager = backgroundScope + UnconfinedTestDispatcher(testScheduler)

    assertFailsWith<IllegalStateException> {
      factory.create(eager, setOf(Notes.sender(send = send), Broken.sender(send = send)))
    }
    assertThat(reading.isCompleted).isTrue()
    assertFailsWith<IllegalStateException> {
      factory.create(backgroundScope, setOf(Notes.sender(send = send)))
    }
    cleanup.complete(Unit)
    runCurrent()

    factory
      .create(backgroundScope, setOf(Notes.sender(send = send)))
      .outbox(Notes)
      .enqueue("a")
      .awaitSucceeded()
    assertThat(send.sent).containsExactly("a")
  }

  @Test
  fun `two senders with one name in one data scope throw`() = runTest {
    val other = TestSend<String>()

    assertFailsWith<IllegalArgumentException> {
      testDataScope(senders = setOf(Notes.sender(send = send), Notes.sender(send = other)))
    }
  }

  @Test
  fun `a name whose sender runs in another data scope is free once that scope ends`() = runTest {
    val scopes = testDataScopeFactory()
    val owner =
      CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
    val _ = scopes.create(owner, setOf(Notes.sender(send = send)))

    assertFailsWith<IllegalStateException> {
      scopes.create(backgroundScope, setOf(Notes.sender(send = send)))
    }
    owner.cancel()
    runCurrent()

    scopes
      .create(backgroundScope, setOf(Notes.sender(send = send)))
      .outbox(Notes)
      .enqueue("a")
      .awaitSucceeded()
    assertThat(send.sent).containsExactly("a")
  }

  @Test
  fun `a handle needs a sender for its key and takes one handle per key`() = runTest {
    val data = testDataScope(senders = setOf(Notes.sender(send = send)))

    assertFailsWith<IllegalStateException> { data.outbox(Changes) }
    val _ = data.outbox(Notes)
    assertFailsWith<IllegalStateException> { data.outbox(Notes) }
  }

  @Test
  fun `a permanent failure is reported once and the handle carries it`() = runTest {
    val rejected = PermanentFailure("409 Conflict")
    send.failure = { _, _ -> rejected }
    val rows = inMemoryOutboxStore<String>()
    val scopes = testDataScopeFactory()
    val owner =
      CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
    val outbox = scopes.create(owner, setOf(Rows.sender(store = rows, send = send))).outbox(Rows)

    val handle = outbox.enqueue("a")

    assertThat(handle.awaitFailed<PermanentFailure>()).isSameInstanceAs(rejected)
    assertThat(scopes.actionFailures.take()).containsExactly(rejected)
    // Re-attached in the same process, it still carries the exception
    val id = rows.entries().first().single().id
    assertThat(outbox.operation(id).awaitFailed<PermanentFailure>()).isSameInstanceAs(rejected)
    // A later owner, like after a restart, knows only the stored text
    owner.cancel()
    val later =
      scopes.create(backgroundScope, setOf(Rows.sender(store = rows, send = send))).outbox(Rows)
    val reattached = later.operation(id).awaitFailed<PermanentFailure>()
    assertThat(reattached.message).isEqualTo(rejected.toString())
    scopes.assertNoFailures()
  }

  @Test
  fun `running out of attempts reports the last failure and the handle carries it`() = runTest {
    val flaky = IllegalStateException("503")
    send.failure = { _, _ -> flaky }
    val outbox = outbox(retry = RetryPolicy(maxAttempts = 1) { 1.seconds })

    val failure = outbox.enqueue("a").awaitFailed<PermanentFailure>()

    assertThat(failure.cause).isSameInstanceAs(flaky)
    assertThat(data.actionFailures.take()).containsExactly(flaky)
    assertThat(send.reverted).containsExactly("a")
  }

  /**
   * A failure text longer than an entry keeps, with an emoji across the cut. The cut drops the
   * whole emoji, and a handle attached later still gets the exception, which the outbox matches by
   * that text.
   */
  @Test
  fun `a long failure text is cut and a later handle still carries the exception`() = runTest {
    val prefix = IllegalStateException("").toString().length
    val flaky =
      IllegalStateException("x".repeat(MAX_ERROR_CHARS - 1 - prefix) + "😀" + "y".repeat(100))
    send.failure = { _, _ -> flaky }
    val outbox = outbox(retry = RetryPolicy(maxAttempts = 2) { 1.seconds })

    val failure = outbox.enqueue("a").awaitFailed<PermanentFailure>()

    val kept = flaky.toString().take(MAX_ERROR_CHARS - 1)
    val entry = outbox.entries.first().single()
    assertThat(entry.status).isEqualTo(OutboxStatus.Failed(kept))
    assertThat(entry.lastError).isEqualTo(kept)
    assertThat(outbox.operation(entry.id).awaitFailed<PermanentFailure>()).isSameInstanceAs(failure)
  }

  @Test
  fun `the default policy keeps retrying with no attempt limit`() = runTest {
    val policy = RetryPolicy.exponential()
    val failure = IllegalStateException("503")

    assertThat(policy.delayAfter(1, failure)).isEqualTo(1.seconds)
    assertThat(policy.delayAfter(4, failure)).isEqualTo(8.seconds)
    assertThat(policy.delayAfter(1_000, failure)).isEqualTo(5.minutes)
    assertThat(policy.maxDelay).isEqualTo(5.minutes)
    assertThat(RetryPolicy.exponential(maxAttempts = 3).delayAfter(3, failure)).isEqualTo(null)
  }

  @Test
  fun `a policy can wait as long as the failure asks`() = runTest {
    send.failure = { _, attempt -> RateLimited(2.minutes).takeIf { attempt == 1 } }
    val policy =
      object : RetryPolicy {
        override fun delayAfter(attempt: Int, failure: Throwable) =
          (failure as? RateLimited)?.retryAfter ?: 1.seconds
      }
    val outbox = outbox(retry = policy)

    val handle = outbox.enqueue("a")
    val waiting = outbox.entries.first { it.singleOrNull()?.retryAt != null }.single()

    assertThat(waiting.retryAt).isEqualTo(START + 2.minutes)
    advanceTimeBy(2.minutes)
    runCurrent()
    handle.assertSucceeded()
  }

  @Test
  fun `a policy that throws is reported and the row retries`() = runTest {
    val broken = IllegalStateException("Policy bug")
    send.failTransiently()
    val outbox =
      outbox(
        retry =
          object : RetryPolicy {
            override fun delayAfter(attempt: Int, failure: Throwable): Nothing = throw broken
          }
      )

    val handle = outbox.enqueue("a")
    runCurrent()
    assertThat(data.actionFailures.take()).containsExactly(broken)
    handle.assertQueued()

    advanceTimeBy(1.minutes)
    runCurrent()
    handle.assertSucceeded()
    assertThat(send.reverted).isEmpty()
  }

  @Test
  fun `a deadline far ahead waits no longer than the policy's bound`() = runTest {
    val rows = inMemoryOutboxStore<String>()
    val id = rows.insertNew("k", "a")
    val row = checkNotNull(rows.entry(id).first())
    // Written while the device clock was an hour ahead
    assertThat(rows.update(row.copy(attempts = 1, retryAt = START + 1.hours), OutboxStatus.Queued))
      .isTrue()
    val factory = testDataScopeFactory(clock = testClock(START))
    val outbox =
      factory
        .create(
          backgroundScope,
          setOf(
            Rows.sender(store = rows, retry = RetryPolicy.exponential(max = 5.minutes), send = send)
          ),
        )
        .outbox(Rows)
    val handle = outbox.operation(id)
    runCurrent()

    assertThat(factory.backlog.first()).isEqualTo(OutboxBacklog.BackingOff(START + 5.minutes))
    advanceTimeBy(5.minutes - 1.seconds)
    runCurrent()
    handle.assertQueued()
    advanceTimeBy(1.seconds)
    runCurrent()
    handle.assertSucceeded()
  }

  @Test
  fun `a clock set back waits no longer than the policy's bound`() = runTest {
    send.failTransiently()
    val outbox = outbox(retry = RetryPolicy.exponential(initial = 5.minutes, max = 5.minutes))
    val handle = outbox.enqueue("a")
    runCurrent()

    data.clock.shift(-4.minutes)
    advanceTimeBy(5.minutes)
    runCurrent()

    handle.assertSucceeded()
    assertThat(send.attempts("a")).isEqualTo(2)
  }

  @Test
  fun `a row another writer inserts is sent`() = runTest {
    val rows = inMemoryOutboxStore<String>()
    val _ = dataOver(rows).outbox(Rows)
    runCurrent()

    rows.insertNew("k", "a")
    runCurrent()

    assertThat(send.sent).containsExactly("a")
    assertThat(rows.entries().first()).isEmpty()
  }

  @Test
  fun `handles whose rows another writer discards settle cancelled`() = runTest {
    val rows = inMemoryOutboxStore<String>()
    val outbox = dataOver(rows, online = false).outbox(Rows)
    val a = outbox.enqueue("a", key = "k")
    val b = outbox.enqueue("b", key = "k")
    val c = outbox.enqueue("c", key = "other")
    runCurrent()

    // Like an optimistic store's clear, which writes the rows itself
    for (row in rows.entries().first().filter { it.key == "k" }) {
      assertThat(rows.update(row.copy(status = OutboxStatus.Discarded), OutboxStatus.Queued))
        .isTrue()
    }
    runCurrent()

    a.assertCancelled()
    b.assertCancelled()
    c.assertQueued()
  }

  @Test
  fun `a handle whose row another writer discards behind a queued row settles cancelled`() =
    runTest {
      val rows = inMemoryOutboxStore<String>()
      val outbox = dataOver(rows, online = false).outbox(Rows)
      val a = outbox.enqueue("a", key = "k")
      val b = outbox.enqueue("b", key = "k")
      runCurrent()

      // The key's head stays a, so nothing about the heads changes
      rows.discardDirectly(b.id)
      runCurrent()

      b.assertCancelled()
      a.assertQueued()
      assertThat(outbox.rowsFollowed).isEqualTo(1)
    }

  @Test
  fun `a handle whose row another writer discards behind a backing-off head settles cancelled`() =
    runTest {
      send.failure = { payload, _ -> IllegalStateException("Transient").takeIf { payload == "a" } }
      val rows = inMemoryOutboxStore<String>()
      val outbox = dataOver(rows, retry = RetryPolicy(maxAttempts = 3) { 5.minutes }).outbox(Rows)
      val a = outbox.enqueue("a", key = "k")
      val b = outbox.enqueue("b", key = "k")
      outbox.entries.first { all -> all.any { it.retryAt != null } }

      rows.discardDirectly(b.id)
      runCurrent()

      b.assertCancelled()
      a.assertQueued()
      assertThat(send.attempts).containsExactly("a")
    }

  @Test
  fun `a handle whose first read is held while another writer discards its row settles cancelled`() =
    runTest {
      val rows = inMemoryOutboxStore<String>()
      val readTaken = CompletableDeferred<Unit>()
      val returnRead = CompletableDeferred<Unit>()
      var holdReads = false
      // Returns the row as it was, a little late, like a value crossing threads
      val lagging =
        object : OutboxStore<String> by rows {
          override fun entry(id: EntryId): Flow<OutboxEntry<String>?> = flow {
            val row = rows.entry(id).first()
            if (holdReads) {
              holdReads = false
              readTaken.complete(Unit)
              returnRead.await()
            }
            emit(row)
          }
        }
      val outbox = dataOver(lagging, online = false).outbox(Rows)
      val a = outbox.enqueue("a", key = "k")
      runCurrent()

      holdReads = true
      val b = outbox.enqueue("b", key = "k")
      readTaken.await()
      // b's first read holds the queued row while another writer discards it behind a
      rows.discardDirectly(b.id)
      runCurrent()
      b.assertCancelled()
      returnRead.complete(Unit)
      runCurrent()

      // The stale read doesn't move the handle back
      b.assertCancelled()
      a.assertQueued()
      assertThat(outbox.rowsFollowed).isEqualTo(1)
    }

  @Test
  fun `an older change does not settle a retried row that another writer then discards`() =
    runTest {
      send.failPermanently()
      val rows = inMemoryOutboxStore<String>()
      val deliver = CompletableDeferred<Unit>()
      var holdChanges = false
      // Delivers each change once deliver completes, like a watcher that lags
      val lagging =
        object : OutboxStore<String> by rows {
          override fun changes(): Flow<OutboxChange> =
            rows.changes().onEach {
              if (holdChanges) {
                deliver.await()
              }
            }
        }
      val data = dataOver(lagging)
      val outbox = data.outbox(Rows, revert = send::revert)
      runCurrent()
      holdChanges = true
      val original = outbox.enqueue("a")
      original.awaitFailed<PermanentFailure>()

      // The retry waits offline, and the change that named the failed row arrives after it
      data.online.value = false
      val retried = outbox.retry(original.id)
      runCurrent()
      deliver.complete(Unit)
      runCurrent()
      retried.assertQueued()

      // A discard by another writer ends the retried attempt
      rows.discardDirectly(original.id)
      runCurrent()
      retried.assertCancelled()
      original.assertFailed<PermanentFailure>()
    }

  @Test
  fun `a watch of changes that fails hears a discard made meanwhile once it watches again`() =
    runTest {
      val rows = inMemoryOutboxStore<String>()
      var breakWatch = CompletableDeferred<Unit>()
      var failWatches = false
      // A watch fails once the breakWatch it started with completes. A new watch fails at once
      // while failWatches is set.
      val flaky =
        object : OutboxStore<String> by rows {
          override fun changes(): Flow<OutboxChange> = flow {
            if (failWatches) {
              throw IllegalStateException("database is locked")
            }
            val broken = breakWatch
            val failure =
              flow<OutboxChange> {
                broken.await()
                throw IllegalStateException("database is locked")
              }
            emitAll(merge(rows.changes(), failure))
          }
        }
      val data = dataOver(flaky, online = false)
      val outbox = data.outbox(Rows)
      val a = outbox.enqueue("a", key = "k")
      val b = outbox.enqueue("b", key = "k")
      runCurrent()

      // The watch fails, and so does the next one, while another writer discards b behind a
      failWatches = true
      val broken = breakWatch
      breakWatch = CompletableDeferred()
      broken.complete(Unit)
      runCurrent()
      rows.discardDirectly(b.id)
      advanceTimeBy(1.seconds)
      runCurrent()
      b.assertQueued()
      assertThat(data.actionFailures.take()).hasSize(2)

      // The next watch works. It starts with Unknown, which rechecks every followed row.
      failWatches = false
      advanceTimeBy(2.seconds)
      runCurrent()

      b.assertCancelled()
      a.assertQueued()
      assertThat(outbox.rowsFollowed).isEqualTo(1)
    }

  @Test
  fun `a recheck whose read failed settles a row behind a queued head once reads work again`() =
    runTest {
      val rows = inMemoryOutboxStore<String>()
      var failReads = false
      val flaky =
        object : OutboxStore<String> by rows {
          override fun entry(id: EntryId): Flow<OutboxEntry<String>?> = flow {
            if (failReads) {
              throw IllegalStateException("database is locked")
            }
            emitAll(rows.entry(id))
          }
        }
      val data = dataOver(flaky, online = false)
      val outbox = data.outbox(Rows)
      val a = outbox.enqueue("a", key = "k")
      val b = outbox.enqueue("b", key = "k")
      runCurrent()

      // Another writer discards b while row reads fail, so the recheck learns nothing
      failReads = true
      rows.discardDirectly(b.id)
      runCurrent()
      b.assertQueued()
      assertThat(data.actionFailures.take()).isNotEmpty()

      // No other write comes, so only the recheck's own retry can settle b
      failReads = false
      advanceTimeBy(1.seconds)
      runCurrent()

      b.assertCancelled()
      a.assertQueued()
      assertThat(outbox.rowsFollowed).isEqualTo(1)
    }

  @Test
  fun `handles of rows a logout clears settle cancelled`() = runTest {
    val stores = InMemoryOutboxStores()
    val scopes = testDataScopeFactory(online = false, stores = stores)
    val outbox = scopes.create(backgroundScope, setOf(Notes.sender(send = send))).outbox(Notes)
    val a = outbox.enqueue("a", key = "k")
    val b = outbox.enqueue("b", key = "k")
    runCurrent()

    stores.clearAll()
    runCurrent()

    a.assertCancelled()
    b.assertCancelled()
  }

  @Test
  fun `a re-attached handle whose row is cleared during its first read settles cancelled`() =
    runTest {
      val stores = InMemoryOutboxStores()
      val rows = stores.open("notes", String.serializer())
      val readTaken = CompletableDeferred<Unit>()
      val returnRead = CompletableDeferred<Unit>()
      var holdReads = false
      // Returns the row as it was, a little late, like a value crossing threads
      val lagging =
        object : OutboxStore<String> by rows {
          override fun entry(id: EntryId): Flow<OutboxEntry<String>?> = flow {
            val row = rows.entry(id).first()
            if (holdReads) {
              holdReads = false
              readTaken.complete(Unit)
              returnRead.await()
            }
            emit(row)
          }
        }
      // Left by an earlier process
      val id = rows.insertNew("k", "a")
      val outbox = dataOver(lagging, online = false).outbox(Rows)
      runCurrent()

      holdReads = true
      val handle = outbox.operation(id)
      readTaken.await()
      // A logout clears the rows while the read is on its way back
      stores.clearAll()
      runCurrent()
      returnRead.complete(Unit)
      runCurrent()

      handle.assertCancelled()
      assertThat(outbox.rowsFollowed).isEqualTo(0)
    }

  @Test
  fun `a recheck whose read fails does not fail a handle whose row then sends`() = runTest {
    val rows = inMemoryOutboxStore<String>()
    var failReads = false
    val extra = MutableSharedFlow<OutboxChange>()
    val flaky =
      object : OutboxStore<String> by rows {
        override fun entry(id: EntryId): Flow<OutboxEntry<String>?> = flow {
          if (failReads) {
            throw IllegalStateException("database is locked")
          }
          emitAll(rows.entry(id))
        }

        override fun changes(): Flow<OutboxChange> = merge(rows.changes(), extra)
      }
    val data = dataOver(flaky, online = false)
    val outbox = data.outbox(Rows)
    val a = outbox.enqueue("a", key = "k")
    runCurrent()

    // A store may name a row that no write ended. The recheck's read fails, and the row stays
    // queued.
    failReads = true
    extra.emit(OutboxChange.Rows(setOf(a.id)))
    runCurrent()
    a.assertQueued()
    assertThat(data.actionFailures.take()).isNotEmpty()

    failReads = false
    data.online.value = true
    runCurrent()

    assertThat(send.sent).containsExactly("a")
    a.assertSucceeded()
  }

  @Test
  fun `a recheck whose read failed settles its handles once reads work again`() = runTest {
    val rows = inMemoryOutboxStore<String>()
    var failReads = false
    val flaky =
      object : OutboxStore<String> by rows {
        override fun entry(id: EntryId): Flow<OutboxEntry<String>?> = flow {
          if (failReads) {
            throw IllegalStateException("database is locked")
          }
          emitAll(rows.entry(id))
        }
      }
    val data = dataOver(flaky, online = false)
    val outbox = data.outbox(Rows)
    val a = outbox.enqueue("a", key = "k")
    val b = outbox.enqueue("b", key = "k")
    runCurrent()

    // Another writer discards the key's rows while row reads fail, so the recheck learns nothing
    failReads = true
    for (row in rows.entries().first()) {
      assertThat(rows.update(row.copy(status = OutboxStatus.Discarded), OutboxStatus.Queued))
        .isTrue()
    }
    runCurrent()
    a.assertQueued()
    assertThat(data.actionFailures.take()).isNotEmpty()

    // No other write comes, so only the recheck's own retry can settle them
    failReads = false
    advanceTimeBy(1.seconds)
    runCurrent()

    a.assertCancelled()
    b.assertCancelled()
    assertThat(outbox.rowsFollowed).isEqualTo(0)
  }

  @Test
  fun `a handle whose first read lags still carries the exception send threw`() = runTest {
    val rows = inMemoryOutboxStore<String>()
    val failedWritten = CompletableDeferred<Unit>()
    val finishWrite = CompletableDeferred<Unit>()
    val returnRead = CompletableDeferred<Unit>()
    val slow =
      object : OutboxStore<String> by rows {
        // Holds the drain between its Failed write and the settle
        override suspend fun update(entry: OutboxEntry<String>, expected: OutboxStatus): Boolean {
          val wrote = rows.update(entry, expected)
          if (entry.status is OutboxStatus.Failed) {
            failedWritten.complete(Unit)
            finishWrite.await()
          }
          return wrote
        }

        // The handle's one read waits, like a read queued behind other handles' reads
        override fun entry(id: EntryId): Flow<OutboxEntry<String>?> = flow {
          returnRead.await()
          emitAll(rows.entry(id))
        }
      }
    val rejection = PermanentFailure("rejected")
    send.failure = { _, _ -> rejection }
    val outbox = dataOver(slow).outbox(Rows, revert = send::revert)

    val handle = outbox.enqueue("a")
    failedWritten.await()
    returnRead.complete(Unit)
    runCurrent()
    finishWrite.complete(Unit)
    runCurrent()

    assertThat(handle.assertFailed<PermanentFailure>()).isSameInstanceAs(rejection)
  }

  @Test
  fun `a fired timer whose row was discarded elsewhere is dropped`() = runTest {
    val rows = inMemoryOutboxStore<String>()
    send.failure = { _, _ -> IllegalStateException("flaky") }
    val outbox =
      dataOver(rows, retry = RetryPolicy { 1.seconds }).outbox(Rows, revert = send::revert)
    outbox.enqueue("a", key = "k")
    runCurrent()
    val row = rows.entries().first().single()
    assertThat(outbox.timersHeld).isEqualTo(1)

    // As an optimistic store's clear discards a key's rows, through the store
    assertThat(rows.update(row.copy(status = OutboxStatus.Discarded, reverted = true), row.status))
      .isTrue()
    advanceTimeBy(5.seconds)
    runCurrent()

    assertThat(outbox.timersHeld).isEqualTo(0)
    assertThat(outbox.rowsFollowed).isEqualTo(0)
  }

  @Test
  fun `a timer that fired offline for a row discarded elsewhere is dropped on reconnect`() =
    runTest {
      val rows = inMemoryOutboxStore<String>()
      send.failure = { _, _ -> IllegalStateException("flaky") }
      val data = dataOver(rows, retry = RetryPolicy { 1.seconds })
      val outbox = data.outbox(Rows, revert = send::revert)
      outbox.enqueue("a", key = "k")
      runCurrent()
      val row = rows.entries().first().single()

      data.online.value = false
      assertThat(
          rows.update(row.copy(status = OutboxStatus.Discarded, reverted = true), row.status)
        )
        .isTrue()
      advanceTimeBy(5.seconds)
      runCurrent()
      data.online.value = true
      runCurrent()

      assertThat(outbox.timersHeld).isEqualTo(0)
    }

  @Test
  fun `a network drop that ends before the watcher sees it still sends the row`() = runTest {
    val rows = inMemoryOutboxStore<String>()
    val online = DropOnce(MutableStateFlow(true))
    val failures = TestFailures()
    val _ =
      DataScope.Factory(onFailure = failures, online = online, clock = testClock())
        .create(backgroundScope, setOf(Rows.sender(store = rows, send = send)))
    runCurrent()

    // The drain this row starts reads the network as down, and no collector ever sees the drop
    online.drop = true
    rows.insertNew("k", "a")
    runCurrent()

    assertThat(send.sent).containsExactly("a")
    failures.assertNone()
  }

  @Test
  fun `a reconnect right after a failed send read the network down still sends the row`() =
    runTest {
      val rows = inMemoryOutboxStore<String>()
      val id = rows.insertNew("k", "a")
      // The watcher hears of the row once and of no later change, so only the drain can send again
      val silent =
        object : OutboxStore<String> by rows {
          override fun heads(): Flow<List<OutboxEntry<String>>> = flow {
            emit(rows.heads().first())
            awaitCancellation()
          }
        }
      val online = DropOnce(MutableStateFlow(true))
      // The read that follows the failure sees the network down, and every later one sees it up
      send.failure = { _, attempt ->
        if (attempt == 1) {
          online.drop = true
          IllegalStateException("Connection lost")
        } else {
          null
        }
      }
      val clock = testClock(START)
      val listeners = RecordingEventListeners()
      val _ =
        DataScope.Factory(
            onFailure = TestFailures(),
            online = online,
            clock = clock,
            retry = RetryPolicy { 10.seconds },
            listeners = listeners,
          )
          .create(backgroundScope, setOf(Rows.sender(store = silent, send = send)))
      // No time passes, and no collector sees the network change
      runCurrent()

      assertThat(send.sent).containsExactly("a")
      // The number repeats, so the engine took the failure as offline
      assertThat(listeners.of("outbox rows").filter { it.startsWith("send ") })
        .containsExactly("send ${id.value} #1", "send ${id.value} #1")
      assertThat(clock.now()).isEqualTo(START)
    }

  @Test
  fun `a send that fails offline and whose write back fails sends again on reconnect`() = runTest {
    val rows = inMemoryOutboxStore<String>()
    val online = MutableStateFlow(true)
    var failRequeue = true
    val flaky =
      object : OutboxStore<String> by rows {
        override suspend fun update(entry: OutboxEntry<String>, expected: OutboxStatus): Boolean {
          if (failRequeue && entry.status == OutboxStatus.Queued) {
            failRequeue = false
            throw IllegalStateException("Disk full")
          }
          return rows.update(entry, expected)
        }
      }
    send.failure = { _, attempt ->
      if (attempt == 1) {
        online.value = false
        IllegalStateException("Connection lost")
      } else {
        null
      }
    }
    val handle = outboxOver(flaky, online).enqueue("a")
    runCurrent()
    check(!failRequeue) { "setup: the write back to Queued never ran" }

    // Past the drain's pause after the store failure
    advanceTimeBy(1.minutes)
    val waiting = rows.entries().first().single()
    assertThat(waiting.status).isEqualTo(OutboxStatus.Queued)
    assertThat(waiting.attempts).isEqualTo(0)
    assertThat(waiting.retryAt).isNull()
    assertThat(send.attempts("a")).isEqualTo(1)

    online.value = true
    runCurrent()
    handle.assertSucceeded()
    assertThat(send.attempts("a")).isEqualTo(2)
  }

  @Test
  fun `a retry that read the row before a failed send keeps the newer attempt count`() = runTest {
    send.failure = { _, _ -> IllegalStateException("Busy") }
    val rows = inMemoryOutboxStore<String>()
    val a = rows.insertNew("k", "a")
    val requeueReached = CompletableDeferred<Unit>()
    val finishRequeue = CompletableDeferred<Unit>()
    // Pauses the retry's write, after the retry read the row as backing off
    val slowRequeue =
      object : OutboxStore<String> by rows {
        override suspend fun update(entry: OutboxEntry<String>, expected: OutboxStatus): Boolean {
          val requeue =
            entry.status == OutboxStatus.Queued &&
              entry.retryAt == null &&
              expected == OutboxStatus.Queued
          if (requeue && requeueReached.complete(Unit)) {
            finishRequeue.await()
          }
          return rows.update(entry, expected)
        }
      }
    val data = dataOver(slowRequeue, retry = RetryPolicy(maxAttempts = 5) { 5.seconds })
    val outbox = data.outbox(Rows, revert = send::revert)
    runCurrent()
    // The first attempt failed, so the row backs off
    assertThat(send.attempts("a")).isEqualTo(1)

    outbox.retry(a)
    requeueReached.await()
    // The backoff ends, and the drain sends the row again while the retry's write waits
    advanceTimeBy(5.seconds)
    runCurrent()
    assertThat(send.attempts("a")).isEqualTo(2)
    finishRequeue.complete(Unit)
    runCurrent()

    // The retry's copy of the row, read before the second attempt, didn't replace its count
    assertThat(rows.entry(a).first()?.attempts).isEqualTo(send.attempts("a"))
  }

  @Test
  fun `discarding a head the drain is about to wait on sends the next row now`() = runTest {
    val clock = testClock(START)
    val rows = inMemoryOutboxStore<String>()
    val head = rows.insertNew("k", "a")
    rows.insertNew("k", "b")
    // The head backs off for an hour and has no timer yet, as after a restart
    val waiting = checkNotNull(rows.entry(head).first()).copy(retryAt = START + 1.hours)
    assertThat(rows.update(waiting, expected = OutboxStatus.Queued)).isTrue()
    val attaching = CompletableDeferred<Unit>()
    val lookupReached = CompletableDeferred<Unit>()
    val finishLookup = CompletableDeferred<Unit>()
    val slow =
      object : OutboxStore<String> by rows {
        // The watcher hears of the first heads only, as while the store fails to list them
        override fun heads(): Flow<List<OutboxEntry<String>>> = flow {
          emit(rows.heads().first())
          awaitCancellation()
        }

        // The handle stays not ready, so the drain reads the key's owed rows after the head
        override suspend fun owed(): List<OutboxEntry<String>> {
          attaching.await()
          return rows.owed()
        }

        override suspend fun owed(key: String): List<OutboxEntry<String>> {
          lookupReached.complete(Unit)
          finishLookup.await()
          return rows.owed(key)
        }
      }
    val outbox = dataOver(slow, clock = clock).outbox(Rows, revert = send::revert)
    // The drain read the backing-off row as the head and hasn't started its timer
    lookupReached.await()

    val discarded = outbox.discard(head)
    runCurrent()
    finishLookup.complete(Unit)
    // No time passes and the watcher is silent, so only the discard can wake the key
    runCurrent()

    discarded.assertSucceeded()
    assertThat(send.reverted).containsExactly("a")
    assertThat(send.sent).containsExactly("b")
    attaching.complete(Unit)
  }

  @Test
  fun `a retry during the claim of a backing-off row leaves no deadline after an offline requeue`() =
    runTest {
      val rows = inMemoryOutboxStore<String>()
      val id = rows.insertNew("k", "a")
      // The row backs off with a deadline that has passed, as after a restart
      val waiting =
        checkNotNull(rows.entry(id).first()).copy(attempts = 1, retryAt = START - 1.minutes)
      assertThat(rows.update(waiting, expected = OutboxStatus.Queued)).isTrue()
      val online = MutableStateFlow(true)
      val claimReached = CompletableDeferred<Unit>()
      val finishClaim = CompletableDeferred<Unit>()
      // Holds the claim after the drain read the head, and drops the network once it's written
      val slowClaim =
        object : OutboxStore<String> by rows {
          override suspend fun update(entry: OutboxEntry<String>, expected: OutboxStatus): Boolean {
            if (entry.status != OutboxStatus.Sending || claimReached.isCompleted) {
              return rows.update(entry, expected)
            }
            claimReached.complete(Unit)
            finishClaim.await()
            val wrote = rows.update(entry, expected)
            online.value = false
            return wrote
          }
        }
      val outbox = outboxOver(slowClaim, online)

      claimReached.await()
      outbox.retry(id)
      runCurrent()
      assertThat(rows.entry(id).first()?.retryAt).isNull()
      finishClaim.complete(Unit)
      runCurrent()

      // The requeue leaves the deadline cleared, as the retry did
      val row = checkNotNull(rows.entry(id).first())
      assertThat(row.status).isEqualTo(OutboxStatus.Queued)
      assertThat(row.retryAt).isNull()
      assertThat(send.attempts).isEmpty()
    }

  @Test
  fun `a row left sending with a later deadline sends at once after a drop during its claim`() =
    runTest {
      val rows = inMemoryOutboxStore<String>()
      val id = rows.insertNew("k", "a")
      // A process claimed the row with a deadline ahead, as after the clock moved back, and died
      val left =
        checkNotNull(rows.entry(id).first())
          .copy(status = OutboxStatus.Sending, attempts = 1, retryAt = START + 5.minutes)
      assertThat(rows.update(left, expected = OutboxStatus.Queued)).isTrue()

      // The row may have reached the server, so it stays Sending
      val sentIds = assertSendsAtOnceAfterDropDuringClaim(rows, afterDrop = OutboxStatus.Sending)

      assertThat(sentIds).containsExactly(id)
      // The time offline counted no attempt
      assertThat(rows.entry(id).first()?.attempts).isEqualTo(1)
    }

  @Test
  fun `a queued row sends at once after a drop during its claim`() = runTest {
    val rows = inMemoryOutboxStore<String>()
    val id = rows.insertNew("k", "a")

    val sentIds = assertSendsAtOnceAfterDropDuringClaim(rows, afterDrop = OutboxStatus.Queued)

    assertThat(sentIds).containsExactly(id)
    assertThat(rows.entry(id).first()?.attempts).isEqualTo(0)
  }

  /**
   * Starts an outbox over [rows] whose network drops right after its first claim is written, checks
   * that the row is [afterDrop] and unsent, then reconnects with no virtual time passing. Returns
   * the ids sent, in order.
   */
  private suspend fun TestScope.assertSendsAtOnceAfterDropDuringClaim(
    rows: OutboxStore<String>,
    afterDrop: OutboxStatus,
  ): List<EntryId> {
    val online = MutableStateFlow(true)
    var claimed = false
    val dropOnClaim =
      object : OutboxStore<String> by rows {
        override suspend fun update(entry: OutboxEntry<String>, expected: OutboxStatus): Boolean {
          val wrote = rows.update(entry, expected)
          if (entry.status == OutboxStatus.Sending && !claimed) {
            claimed = true
            online.value = false
          }
          return wrote
        }
      }
    val sentIds = mutableListOf<EntryId>()
    val _ =
      DataScope.Factory(onFailure = TestFailures(), online = online, clock = testClock(START))
        .create(
          backgroundScope,
          setOf(
            Rows.sender(store = dropOnClaim) { payload, id ->
              sentIds += id
              send(payload, id)
            }
          ),
        )
    runCurrent()
    assertThat(claimed).isTrue()
    assertThat(rows.entries().first().single().status).isEqualTo(afterDrop)
    assertThat(sentIds).isEmpty()

    online.value = true
    runCurrent()
    assertThat(rows.entries().first().single().status).isEqualTo(OutboxStatus.Sent)
    return sentIds
  }

  @Test
  fun `a row left sending cannot be discarded after a drop during its claim`() = runTest {
    val rows = inMemoryOutboxStore<String>()
    val id = rows.insertNew("k", "a")
    // A process claimed the row and died, and the server may have taken its send
    val left = checkNotNull(rows.entry(id).first()).copy(status = OutboxStatus.Sending)
    check(rows.update(left, expected = OutboxStatus.Queued)) { "setup: the row was not claimed" }
    val online = MutableStateFlow(true)
    var dropped = false
    val dropOnClaim =
      object : OutboxStore<String> by rows {
        override suspend fun update(entry: OutboxEntry<String>, expected: OutboxStatus): Boolean {
          val wrote = rows.update(entry, expected)
          val reclaim = entry.status == OutboxStatus.Sending && expected == OutboxStatus.Sending
          if (reclaim && !dropped) {
            dropped = true
            online.value = false
          }
          return wrote
        }
      }
    val outbox = outboxOver(dropOnClaim, online)
    runCurrent()
    check(dropped) { "setup: the drain never claimed the row" }

    assertThat(rows.entry(id).first()?.status).isEqualTo(OutboxStatus.Sending)
    assertThat(outbox.discard(id).await()).isInstanceOf<OperationState.Failed>()
    assertThat(rows.entry(id).first()?.status).isEqualTo(OutboxStatus.Sending)
    assertThat(send.attempts).isEmpty()
    assertThat(send.reverted).isEmpty()
  }

  @Test
  fun `a recheck that read a queued row never moves a sending row's handle back`() = runTest {
    val rows = inMemoryOutboxStore<String>()
    val id = rows.insertNew("k", "a")
    val named = MutableSharedFlow<OutboxChange>(extraBufferCapacity = 1)
    var holdNextRead = false
    val readHeld = CompletableDeferred<Unit>()
    val finishRead = CompletableDeferred<Unit>()
    // Holds a row read after it read the row, and lets the test name a row as changed
    val slowRead =
      object : OutboxStore<String> by rows {
        override fun entry(id: EntryId): Flow<OutboxEntry<String>?> = flow {
          val row = rows.entry(id).first()
          if (holdNextRead) {
            holdNextRead = false
            readHeld.complete(Unit)
            finishRead.await()
          }
          emit(row)
        }

        override fun changes(): Flow<OutboxChange> = merge(rows.changes(), named)
      }
    val online = MutableStateFlow(false)
    val handle = outboxOver(slowRead, online).operation(id)
    val states = statesOf(handle)
    runCurrent()

    // A change names the row, and its recheck reads it Queued and waits
    holdNextRead = true
    named.emit(OutboxChange.Rows(setOf(id)))
    readHeld.await()
    // The drain claims the row and holds in its send
    send.hold("a")
    online.value = true
    runCurrent()
    assertThat(handle.state.value).isEqualTo(OperationState.Running)
    finishRead.complete(Unit)
    runCurrent()
    assertThat(handle.state.value).isEqualTo(OperationState.Running)
    send.release("a")
    runCurrent()

    assertThat(states)
      .containsExactly(OperationState.Queued, OperationState.Running, OperationState.Succeeded)
  }

  @Test
  fun `a handle shows queued again while its row backs off`() = runTest {
    send.failTransiently()
    val handle = outbox().enqueue("a")
    val states = statesOf(handle)
    runCurrent()
    assertThat(handle.state.value).isEqualTo(OperationState.Queued)

    advanceTimeBy(1.seconds)
    runCurrent()

    assertThat(states)
      .containsExactly(
        OperationState.Queued,
        OperationState.Running,
        OperationState.Queued,
        OperationState.Running,
        OperationState.Succeeded,
      )
  }

  /** Every state [handle] shows from now on, collected at once in the test's background. */
  private fun TestScope.statesOf(handle: Operation): List<OperationState> {
    val states = mutableListOf<OperationState>()
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
      handle.state.collect { states += it }
    }
    return states
  }

  /** The handle on outbox [Rows] over [rows] in a data scope that reads [online], at [START]. */
  private fun TestScope.outboxOver(
    rows: OutboxStore<String>,
    online: MutableStateFlow<Boolean>,
  ): Outbox<String> =
    DataScope.Factory(onFailure = TestFailures(), online = online, clock = testClock(START))
      .create(backgroundScope, setOf(Rows.sender(store = rows, send = send)))
      .outbox(Rows, revert = send::revert)

  /** A rejection that says when to try again, like a 429 with a `Retry-After` header. */
  private class RateLimited(val retryAfter: Duration) : Exception("429 Too Many Requests")

  /**
   * [state] with one read of [value] that reports the network down, as a drain reads it during a
   * drop that ends before any collector runs. Collectors follow [state] alone.
   */
  @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
  private class DropOnce(private val state: StateFlow<Boolean>) : StateFlow<Boolean> by state {
    @Volatile var drop = false

    override val value: Boolean
      get() =
        if (drop) {
          drop = false
          false
        } else {
          state.value
        }
  }

  private companion object {
    val START = Instant.parse("2026-06-10T12:00:00Z")
    val Changes = OutboxKey<String>("changes")
    val Notes = OutboxKey<String>("notes")
    val Broken = OutboxKey<String>("broken")
    /** The outbox of tests that keep its rows in a store of their own. */
    val Rows = OutboxKey<String>("rows")
    /** The line "k", where each entry supersedes a waiting one before it that did the same. */
    val Superseding = OutboxOrdering.Supersede("k")
  }
}
