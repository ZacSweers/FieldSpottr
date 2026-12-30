// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import dev.zacsweers.fieldspottr.data.core.testing.RecordingEventListeners
import dev.zacsweers.fieldspottr.data.core.testing.TestDataScope
import dev.zacsweers.fieldspottr.data.core.testing.TestSend
import dev.zacsweers.fieldspottr.data.core.testing.awaitFailed
import dev.zacsweers.fieldspottr.data.core.testing.awaitSucceeded
import dev.zacsweers.fieldspottr.data.core.testing.insertNew
import dev.zacsweers.fieldspottr.data.core.testing.testDataScope
import dev.zacsweers.fieldspottr.data.core.testing.testDataScopeFactory
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** What an [OutboxListener] hears from an outbox's entries and sends. */
class OutboxListenerTest {
  private val listeners = RecordingEventListeners()
  private val send = TestSend<String>()

  private fun TestScope.data(online: Boolean = true): TestDataScope =
    testDataScope(
      online = online,
      senders =
        setOf(Changes.sender(retry = RetryPolicy(maxAttempts = 3) { 1.seconds }, send = send)),
      listeners = listeners,
    )

  private fun TestScope.outbox(online: Boolean = true): Outbox<String> =
    data(online).outbox(Changes, revert = send::revert)

  private val heard: List<String>
    get() = listeners.of("outbox changes")

  @Test
  fun `a sent entry reports its queue and send and commit`() = runTest {
    val outbox = outbox()

    val a = outbox.enqueue("a", key = "k")
    a.awaitSucceeded()
    // The commit report comes once the drain goes on after the handle settled
    runCurrent()

    val id = a.id.value
    assertThat(heard)
      .containsExactly("queued $id", "send $id #1", "sent $id #1 Accepted", "committed $id")
  }

  @Test
  fun `a send that fails for now reports its retry and sends again`() = runTest {
    val outbox = outbox()
    send.failTransiently(times = 1)

    val a = outbox.enqueue("a", key = "k")
    runCurrent()
    val id = a.id.value
    assertThat(heard).containsExactly("queued $id", "send $id #1", "sent $id #1 RetryScheduled")
    advanceTimeBy(1.seconds)
    a.awaitSucceeded()
    runCurrent()

    assertThat(heard.drop(3))
      .containsExactly("send $id #2", "sent $id #2 Accepted", "committed $id")
  }

  @Test
  fun `a send that fails offline reports its retry and sends again under the same number`() =
    runTest {
      val data = data()
      val outbox = data.outbox(Changes, revert = send::revert)
      send.hold("a")
      val a = outbox.enqueue("a", key = "k")
      runCurrent()
      data.online.value = false
      send.failTransiently(times = 1)
      send.release("a")
      runCurrent()

      val id = a.id.value
      assertThat(heard).containsExactly("queued $id", "send $id #1", "sent $id #1 RetryScheduled")
      data.online.value = true
      a.awaitSucceeded()
      runCurrent()

      assertThat(heard.drop(3))
        .containsExactly("send $id #1", "sent $id #1 Accepted", "committed $id")
    }

  @Test
  fun `a rejected entry reports a failed send and a retry counts from one again`() = runTest {
    val outbox = outbox()
    send.failPermanently()

    val a = outbox.enqueue("a", key = "k")
    a.awaitFailed<PermanentFailure>()
    send.succeed()
    outbox.retry(a.id).awaitSucceeded()

    val id = a.id.value
    assertThat(heard.take(5))
      .containsExactly(
        "queued $id",
        "send $id #1",
        "sent $id #1 Failed",
        "send $id #1",
        "sent $id #1 Accepted",
      )
  }

  @Test
  fun `a discarded entry and a superseded one report their discard`() = runTest {
    val outbox = outbox(online = false)
    val superseding = OutboxOrdering.Supersede("s")

    val a = outbox.enqueue("a", key = "k")
    runCurrent()
    outbox.discard(a.id).awaitSucceeded()
    val b = outbox.enqueue("b", superseding)
    outbox.enqueue("c", superseding)
    runCurrent()

    assertThat(heard.filter { it.startsWith("discarded") })
      .containsExactly("discarded ${a.id.value}", "discarded ${b.id.value}")
  }

  @Test
  fun `an entry stored before the scope reports no queue and commits once a handle attaches`() =
    runTest {
      val rows = inMemoryOutboxStore<String>()
      val id = rows.insertNew("k", "a")
      val data =
        testDataScope(
          senders = setOf(Changes.sender(store = rows, send = send)),
          listeners = listeners,
        )
      runCurrent()
      assertThat(heard).containsExactly("send ${id.value} #1", "sent ${id.value} #1 Accepted")

      val _ = data.outbox(Changes, revert = send::revert)
      runCurrent()

      assertThat(heard.last()).isEqualTo("committed ${id.value}")
    }

  @Test
  fun `a send stopped with its owner reports cancelled`() = runTest {
    val owner =
      CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
    val data =
      testDataScopeFactory(listeners = listeners).create(owner, setOf(Changes.sender(send = send)))
    val outbox = data.outbox(Changes, revert = send::revert)
    send.hold("a")

    val a = outbox.enqueue("a", key = "k")
    runCurrent()
    owner.cancel()
    runCurrent()

    val id = a.id.value
    assertThat(heard).containsExactly("queued $id", "send $id #1", "sent $id #1 Cancelled")
  }

  private companion object {
    val Changes = OutboxKey<String>("changes")
  }
}
