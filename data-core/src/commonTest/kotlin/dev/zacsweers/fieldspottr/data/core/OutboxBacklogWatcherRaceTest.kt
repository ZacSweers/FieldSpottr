// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import dev.zacsweers.fieldspottr.data.core.OutboxBacklog.Empty
import dev.zacsweers.fieldspottr.data.core.OutboxBacklog.Ready
import dev.zacsweers.fieldspottr.data.core.impl.AttachedOutbox
import dev.zacsweers.fieldspottr.data.core.impl.BacklogReport
import dev.zacsweers.fieldspottr.data.core.impl.RealOutbox
import dev.zacsweers.fieldspottr.data.core.impl.RowOwner
import dev.zacsweers.fieldspottr.data.core.testing.RaceScope
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.TestSend
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.update
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/**
 * A command that writes a row beside the watcher that reports the backlog, in any order of their
 * threads.
 *
 * In the first four races no send ends on its own, so a stored row stays owed until the property
 * releases it. The first three build the engine themselves and keep each report that replaces the
 * one before it, as the factory does. The factory's backlog flow skips a state that changes again
 * at once.
 */
class OutboxBacklogWatcherRaceTest {
  // Lincheck 4.0 can't rewrite the reader that every outbox handle starts, so the checker would try
  // no thread switch inside it. This one runs as rounds everywhere.
  @Test
  fun `a row stored as the outbox starts is never reported empty`() =
    raceTest(modelChecked = false) {
      val race = Reports(MutableStateFlow(true))
      race.send.hold("a")

      val _ = actor {
        // The watcher's first read finds no row and races this enqueue
        val outbox = race.start(this)
        race.enqueue(outbox, "a")
      }

      after { race.assertOwed(this, "a") }
    }

  // Runs as rounds for the same reason as the race above
  @Test
  fun `a row stored as the network changes is never reported empty`() =
    raceTest(modelChecked = false) {
      val online = MutableStateFlow(true)
      val race = Reports(online)
      race.send.hold("a")
      val outbox = race.start(this)
      idle()

      val stored = actor { race.enqueue(outbox, "a") }
      val _ = actor {
        // Each change hands the watcher the list it read last. An even count leaves the network up.
        var changes = 0
        while (changes < MAX_CHANGES && (!stored.hasEnded || changes % 2 == 1)) {
          online.value = !online.value
          changes++
          yield()
        }
      }

      after { race.assertOwed(this, "a") }
    }

  // Runs as rounds for the same reason as the race above
  @Test
  fun `a row stored as the last send ends is never reported empty`() =
    raceTest(modelChecked = false) {
      val race = Reports(MutableStateFlow(true))
      race.send.hold("a")
      race.send.hold("b")
      val outbox = race.start(this)
      val _ = scope.launch { race.enqueue(outbox, "a") }
      idle()

      // The Sent write of a leaves the watcher an empty list
      val _ = actor { race.send.release("a") }
      val _ = actor { race.enqueue(outbox, "b") }

      after { race.assertOwed(this, "b") }
    }

  // Runs as rounds for the same reason as the race above
  @Test
  fun `a wait for the drain that starts once a row is stored lasts while the row is owed`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val send = TestSend<String>()
      send.hold("a")
      val factory = DataScope.Factory(onFailure = failures, clock = clock)

      val drained = actor {
        // The watcher's first read finds no row and races this enqueue
        val outbox = factory.create(scope, setOf(Changes.sender(send = send))).outbox(Changes)
        val stored = outbox.enqueue("a").stored.await()
        check(stored == OperationState.Succeeded) { "a isn't stored: $stored" }
        factory.awaitDrained()
      }

      after {
        assertThat(drained.hasEnded, "drained while a was owed").isFalse()
        send.release("a")
        idle()
        assertThat(drained.result).isEqualTo(Empty)
        assertThat(send.sent).containsExactly("a")
        failures.assertNone()
      }
    }

  // Runs as rounds for the same reason as the race above
  @Test
  fun `the backlog ends empty when a row sends before its insert returns`() =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val send = TestSend<String>()
      val factory = DataScope.Factory(onFailure = failures, clock = clock)
      val rows = InsertReturnsOnceSent(inMemoryOutboxStore<String>())
      val data = factory.create(scope, setOf(Changes.sender(store = rows, send = send)))
      val outbox = data.outbox(Changes)
      // The watcher finds the row on its own from here, and its drain sends the row
      idle()

      // The enqueue reports work as its insert returns, just as the watcher reads that none is left
      val stored = actor { outbox.enqueue("a").stored.await() }

      after {
        assertThat(stored.result).isEqualTo(OperationState.Succeeded)
        assertThat(send.sent).containsExactly("a")
        assertThat(currentBacklog(factory)).isEqualTo(OutboxBacklog.Empty)
        failures.assertNone()
      }
    }

  /** One outbox engine and each backlog it went through, by the rule the factory goes by. */
  @OptIn(DelicateDataLayerApi::class, ExperimentalAtomicApi::class)
  private class Reports(private val online: MutableStateFlow<Boolean>) {
    val send = TestSend<String>()
    // Each BacklogReport that counted and each Stored, oldest first. Checking a report against the
    // last one and adding it is one step.
    private val log = AtomicReference<List<Any>>(emptyList())
    private val failures = TestFailures()

    fun start(race: RaceScope): AttachedOutbox<String> {
      val engine =
        RealOutbox(
          name = Changes.name,
          descriptor = Changes.serializer.descriptor,
          replyDescriptor = null,
          scope = race.scope,
          deliver = { payload, id ->
            send(payload, id)
            Delivery.Acknowledged
          },
          replyCodec = null,
          store = inMemoryOutboxStore<String>(),
          policy = RetryPolicy(maxAttempts = 3) { 1.minutes },
          online = online,
          clock = race.clock,
          onFailure = failures,
          trackBacklog = { ::report },
          events = null,
        )
      return engine.attach(NoChanges, failures)
    }

    private fun report(report: BacklogReport) {
      log.update { all ->
        val last = all.lastOrNull { it is BacklogReport } as BacklogReport?
        if (last == null || report.replaces(last)) {
          all + report
        } else {
          all
        }
      }
    }

    /** Stores [payload] on a line of its own, and logs [Stored] once its handle shows that. */
    suspend fun enqueue(outbox: AttachedOutbox<String>, payload: String) {
      val stored =
        outbox.engine.enqueue(EntryId(payload), payload, OutboxOrdering.Concurrent, "", null).stored
      val state = stored.await()
      check(state == OperationState.Succeeded) { "$payload isn't stored: $state" }
      log.update { it + Stored(payload) }
    }

    /** Checks each report since [payload] was stored, then sends it and checks the end state. */
    fun assertOwed(race: RaceScope, payload: String) {
      val all = log.load().map { (it as? BacklogReport)?.state ?: it }
      val stored = all.indexOf(Stored(payload))
      // The state when the handle showed the row stored, and each report after that
      val since =
        listOfNotNull(all.take(stored).lastOrNull { it is OutboxBacklog }) +
          all.drop(stored + 1).filterIsInstance<OutboxBacklog>()
      assertThat(all.last { it is OutboxBacklog }, "last of $all").isEqualTo(Ready)
      assertThat(since, "reports since $payload was stored in $all").doesNotContain(Empty)
      send.release(payload)
      race.idle()
      val last = log.load().last() as BacklogReport
      assertThat(last.state, "last report once sent").isEqualTo(Empty)
      failures.assertNone()
    }
  }

  private data class Stored(val payload: String)

  @OptIn(DelicateDataLayerApi::class)
  private object NoChanges : RowOwner<String> {
    override suspend fun apply(payload: String, id: EntryId) {}

    override suspend fun revert(payload: String, id: EntryId) {}

    override suspend fun commit(
      entry: OutboxEntry<String>,
      delivery: Delivery<*>?,
      sentAt: Instant,
      expected: OutboxStatus,
    ): Boolean = true
  }

  /** [rows] whose insert stores its row at once and returns once that row is marked Sent. */
  @OptIn(DelicateDataLayerApi::class)
  private class InsertReturnsOnceSent(private val rows: OutboxStore<String>) :
    OutboxStore<String> by rows {
    private val sent = CompletableDeferred<Unit>()

    override suspend fun insert(id: EntryId, key: String, payload: String, rejectKey: String?) {
      rows.insert(id, key, payload, rejectKey)
      sent.await()
    }

    override suspend fun update(entry: OutboxEntry<String>, expected: OutboxStatus): Boolean {
      val wrote = rows.update(entry, expected)
      if (entry.status == OutboxStatus.Sent) {
        val _ = sent.complete(Unit)
      }
      return wrote
    }
  }

  /** What a new collector of the factory's backlog sees first, or null when it sees nothing. */
  private fun RaceScope.currentBacklog(factory: DataScope.Factory): OutboxBacklog? {
    val seen = CompletableDeferred<OutboxBacklog>()
    val _ = scope.launch { seen.complete(factory.backlog.first()) }
    idle()
    return if (seen.isCompleted) {
      seen.getCompleted()
    } else {
      null
    }
  }

  private companion object {
    val Changes = OutboxKey<String>("changes")
    const val MAX_CHANGES = 1_000
  }
}
