// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.testing

import dev.zacsweers.fieldspottr.data.core.DataScope
import dev.zacsweers.fieldspottr.data.core.DelicateDataLayerApi
import dev.zacsweers.fieldspottr.data.core.InMemoryOutboxStores
import dev.zacsweers.fieldspottr.data.core.OutboxBacklog
import dev.zacsweers.fieldspottr.data.core.OutboxListener
import dev.zacsweers.fieldspottr.data.core.OutboxScheduler
import dev.zacsweers.fieldspottr.data.core.OutboxSender
import dev.zacsweers.fieldspottr.data.core.OutboxStore
import dev.zacsweers.fieldspottr.data.core.RetryPolicy
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer

/**
 * A [DataScope.Factory] for tests, built by [testDataScopeFactory]. Use it for code that builds its
 * own data scope over a scope its owner hands it. Every data scope it creates shares its clock, its
 * network state, its failure lists and its outbox rows, like the scopes of one graph's factory.
 */
@OptIn(DelicateDataLayerApi::class)
class TestDataScopeFactory
internal constructor(
  private val delegate: DataScope.Factory,
  // A dispatcher added to the scope of every data scope this factory creates, so their work runs
  // eagerly. Null keeps whatever dispatcher each scope already has.
  private val dispatcher: CoroutineDispatcher?,
  /** The clock every query and outbox from this factory reads. */
  val clock: TestClock,
  /**
   * The network state every query and outbox from this factory reads. Set it to false to hold rows
   * in their store and to have failed fetches and sends count as offline.
   */
  val online: MutableStateFlow<Boolean>,
  /** What fetches threw. */
  val fetchFailures: TestFailures,
  /**
   * Every other failure without a handler of its own, like what commands threw on runners from
   * `newActionRunner()`, inside outboxes, and in a query's commands that failed without a fetch. A
   * query, runner, outbox or optimistic store built with its own handler reports there instead.
   */
  val actionFailures: TestFailures,
  /** The outbox rows, by outbox name. Tests read them through [outboxStore]. */
  private val outboxStores: InMemoryOutboxStores,
) : DataScope.Factory {
  /**
   * What the outboxes running from this factory still have to send, as the real factory reports.
   */
  override val backlog: Flow<OutboxBacklog>
    get() = delegate.backlog

  /**
   * A data scope over [scope], which owns how long its work lives. It drains the outbox of each of
   * [senders] from now on, as [DataScope.Factory.create] describes.
   */
  override fun create(scope: CoroutineScope, senders: Set<OutboxSender<*>>): TestDataScope {
    val target =
      if (dispatcher == null) {
        scope
      } else {
        scope + dispatcher
      }
    return TestDataScope(delegate.create(target, senders), this)
  }

  /** The rows of the outbox called [name], the same rows that outbox reads and writes. */
  fun <E> outboxStore(name: String, serializer: KSerializer<E>): OutboxStore<E> =
    outboxStores.open(name, serializer)

  /** The rows of the outbox called [name], the same rows that outbox reads and writes. */
  inline fun <reified E> outboxStore(name: String): OutboxStore<E> =
    outboxStore(name, serializer<E>())

  /** Fails the test if [fetchFailures] or [actionFailures] holds a failure. */
  fun assertNoFailures() {
    fetchFailures.assertNone()
    actionFailures.assertNone()
  }
}

/**
 * A [DataScope] for tests, built by [testDataScope] or by a [TestDataScopeFactory]. It records
 * failures, reads time from [clock] and keeps outbox rows in memory, where [outboxStore] reads
 * them. Each of these belongs to its [factory], so scopes from one factory share them.
 */
@OptIn(DelicateDataLayerApi::class)
class TestDataScope
internal constructor(private val delegate: DataScope, val factory: TestDataScopeFactory) :
  DataScope by delegate {
  /** The clock every query and outbox here reads. */
  val clock: TestClock
    get() = factory.clock

  /**
   * The network state every query and outbox here reads, as [TestDataScopeFactory.online]
   * describes.
   */
  val online: MutableStateFlow<Boolean>
    get() = factory.online

  /** What fetches threw. */
  val fetchFailures: TestFailures
    get() = factory.fetchFailures

  /**
   * Every other failure without a handler of its own, like what commands threw on runners from
   * [newActionRunner] and inside outboxes. A part built with its own handler reports there instead.
   */
  val actionFailures: TestFailures
    get() = factory.actionFailures

  /** The rows of the outbox called [name], the same rows that outbox reads and writes. */
  fun <E> outboxStore(name: String, serializer: KSerializer<E>): OutboxStore<E> =
    factory.outboxStore(name, serializer)

  /** The rows of the outbox called [name], the same rows that outbox reads and writes. */
  inline fun <reified E> outboxStore(name: String): OutboxStore<E> = factory.outboxStore(name)

  /** Fails the test if [fetchFailures] or [actionFailures] holds a failure. */
  fun assertNoFailures() {
    factory.assertNoFailures()
  }
}

/**
 * A [TestDataScopeFactory] on this test's scheduler, starting [online].
 *
 * By default each scope keeps its own dispatcher, so its work runs when the test body suspends or
 * calls `runCurrent()`. Await a handle, like with `awaitSucceeded()`, before you assert. That also
 * works for work that finishes on a real dispatcher, like database or file calls on
 * `Dispatchers.IO` or an HTTP client engine, and for tests that step through interleavings.
 *
 * With [eager], work runs as soon as it's started. A fetch, command or outbox send that doesn't
 * suspend has settled by the time the call returns, so the test can assert right after it. Work
 * started from inside another coroutine, like a collector, runs once that coroutine suspends.
 *
 * Use [eager] only when every fake stays on the test scheduler. Eager dispatch resumes work on the
 * thread that finished it, so work that finishes on a real dispatcher runs beside the test body. It
 * can also hide an ordering bug.
 */
@OptIn(ExperimentalCoroutinesApi::class)
fun TestScope.testDataScopeFactory(
  eager: Boolean = false,
  clock: TestClock = testClock(),
  online: Boolean = true,
  /** Hears when rows wait, like a [RecordingOutboxScheduler]. */
  scheduler: OutboxScheduler = OutboxScheduler.None,
  /** The retry policy of every outbox built without one, as [DataScope.Factory] describes. */
  retry: RetryPolicy = RetryPolicy.exponential(),
  /** The hold-off policy of every query built without one, as [DataScope.Factory] describes. */
  fetchRetry: RetryPolicy = RetryPolicy.exponential(initial = 1.seconds, max = 1.minutes),
  /** The outbox rows. Another factory's rows give a second writer over the same rows. */
  stores: InMemoryOutboxStores = InMemoryOutboxStores(),
  /** Builds a listener for each outbox, like a [RecordingEventListeners]. */
  listeners: OutboxListener.Factory = OutboxListener.Factory.None,
): TestDataScopeFactory {
  val onlineState = MutableStateFlow(online)
  val fetchFailures = TestFailures()
  val actionFailures = TestFailures()
  val delegate =
    DataScope.Factory(
      onFailure = actionFailures,
      onFetchFailure = fetchFailures,
      online = onlineState,
      stores = stores,
      scheduler = scheduler,
      clock = clock,
      retry = retry,
      fetchRetry = fetchRetry,
      listeners = listeners,
    )
  return TestDataScopeFactory(
    delegate,
    dispatcher =
      if (eager) {
        UnconfinedTestDispatcher(testScheduler)
      } else {
        null
      },
    clock,
    onlineState,
    fetchFailures,
    actionFailures,
    stores,
  )
}

/**
 * A [TestDataScope] over this test's `backgroundScope`, so its work ends with the test. It drains
 * the outbox of each of [senders]. The other parameters are those of [testDataScopeFactory].
 */
fun TestScope.testDataScope(
  eager: Boolean = false,
  clock: TestClock = testClock(),
  online: Boolean = true,
  scheduler: OutboxScheduler = OutboxScheduler.None,
  retry: RetryPolicy = RetryPolicy.exponential(),
  fetchRetry: RetryPolicy = RetryPolicy.exponential(initial = 1.seconds, max = 1.minutes),
  senders: Set<OutboxSender<*>> = emptySet(),
  listeners: OutboxListener.Factory = OutboxListener.Factory.None,
): TestDataScope =
  testDataScopeFactory(eager, clock, online, scheduler, retry, fetchRetry, listeners = listeners)
    .create(backgroundScope, senders)
