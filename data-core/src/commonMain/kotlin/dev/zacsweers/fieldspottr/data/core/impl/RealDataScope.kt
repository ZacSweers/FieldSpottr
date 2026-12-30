// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.impl

import dev.zacsweers.fieldspottr.data.core.ActionListener
import dev.zacsweers.fieldspottr.data.core.ActionRunner
import dev.zacsweers.fieldspottr.data.core.Admission
import dev.zacsweers.fieldspottr.data.core.DataQuery
import dev.zacsweers.fieldspottr.data.core.DataScope
import dev.zacsweers.fieldspottr.data.core.DefaultPayloadFormat
import dev.zacsweers.fieldspottr.data.core.DelicateDataLayerApi
import dev.zacsweers.fieldspottr.data.core.Delivery
import dev.zacsweers.fieldspottr.data.core.EntryId
import dev.zacsweers.fieldspottr.data.core.Freshness
import dev.zacsweers.fieldspottr.data.core.KeyedDataQueries
import dev.zacsweers.fieldspottr.data.core.KeyedMutation
import dev.zacsweers.fieldspottr.data.core.Operation
import dev.zacsweers.fieldspottr.data.core.OptimisticQueryStore
import dev.zacsweers.fieldspottr.data.core.OptimisticQueryStores
import dev.zacsweers.fieldspottr.data.core.Outbox
import dev.zacsweers.fieldspottr.data.core.OutboxBacklog
import dev.zacsweers.fieldspottr.data.core.OutboxEntry
import dev.zacsweers.fieldspottr.data.core.OutboxKey
import dev.zacsweers.fieldspottr.data.core.OutboxListener
import dev.zacsweers.fieldspottr.data.core.OutboxScheduler
import dev.zacsweers.fieldspottr.data.core.OutboxSender
import dev.zacsweers.fieldspottr.data.core.OutboxStatus
import dev.zacsweers.fieldspottr.data.core.OutboxStore
import dev.zacsweers.fieldspottr.data.core.OutboxStores
import dev.zacsweers.fieldspottr.data.core.QueryGroup
import dev.zacsweers.fieldspottr.data.core.QueryListener
import dev.zacsweers.fieldspottr.data.core.QueryStore
import dev.zacsweers.fieldspottr.data.core.RetryPolicy
import dev.zacsweers.fieldspottr.data.core.asCodec
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.update
import kotlin.coroutines.ContinuationInterceptor
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentHashMapOf
import kotlinx.collections.immutable.persistentHashSetOf
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.sync.Semaphore
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json

/**
 * The JSON that encodes a key into its rows' ordering key. It encodes defaults, so a key's ordering
 * key doesn't change when a later version changes a property's default.
 */
private val ORDER_KEY_JSON = Json { encodeDefaults = true }

/** The ordering key of a single optimistic store's rows, which all share one order. */
private const val WHOLE_QUEUE = ""

/**
 * The factory behind `DataScope.Factory(...)`: the settings every data scope from one factory
 * shares, the outbox names they have running, and what every running outbox still has to send. The
 * names live here, so scopes from one factory can't run two senders over the same rows. The
 * backlogs live here, so one combined state reaches [backlog] and the scheduler.
 */
@OptIn(ExperimentalAtomicApi::class, DelicateDataLayerApi::class)
internal class RealDataScopeFactory(
  /** Hears every failure that has no handler of its own. Each data scope guards it. */
  val onFailure: (Throwable) -> Unit,
  /** Hears failed fetches of queries built without a handler of their own. */
  val onFetchFailure: (Throwable) -> Unit,
  val online: StateFlow<Boolean>,
  val stores: OutboxStores,
  private val scheduler: OutboxScheduler,
  val clock: Clock,
  /** The policy of every outbox built without one of its own. */
  val retry: RetryPolicy,
  /** The hold-off policy of every query built without one of its own. */
  val fetchRetry: RetryPolicy,
  /** Builds the listener of each outbox. */
  val listeners: OutboxListener.Factory,
) : DataScope.Factory {
  // The names of the running outbox senders. It changes by compare-and-set only, and nothing
  // observes it, so it needs no StateFlow.
  private val runningOutboxes = AtomicReference(persistentHashSetOf<String>())
  // What the running outboxes reported. The backlog flow reads it directly, so a report shows there
  // once the call that made it returns, whatever other outboxes and the scheduler do meanwhile.
  private val reported = MutableStateFlow(ReportedBacklogs())
  // ReportedBacklogs.changes at the last result the scheduler took, so it hears each change once. A
  // call that threw took nothing, so the next report makes it again.
  private val told = AtomicInt(0)
  // One thread at a time tells the scheduler, so it hears changes in order. A report made meanwhile
  // sets dirty, and that thread then looks again.
  private val telling = AtomicBoolean(false)
  private val dirty = AtomicBoolean(false)

  // The outbox's timer follows a clock that can stop while the device sleeps. So a backoff whose
  // deadline the wall clock has passed reads as Ready, and a waiter waits for the send instead. A
  // backoff turns Ready at its deadline on its own too, so a collector that waits sees it even when
  // no row changes and no report comes, like while offline.
  @OptIn(ExperimentalCoroutinesApi::class)
  override val backlog: Flow<OutboxBacklog> =
    reported
      .map { it.combined }
      .distinctUntilChanged()
      .filterNotNull()
      .transformLatest { combined ->
        val current = combined.asOf(clock.now())
        emit(current)
        if (current is OutboxBacklog.BackingOff) {
          awaitClock(clock, current.until)
          emit(OutboxBacklog.Ready)
        }
      }
      .distinctUntilChanged()

  override fun create(scope: CoroutineScope, senders: Set<OutboxSender<*>>): DataScope =
    RealDataScope(scope, this, senders)

  /**
   * [onFailure] for failures that belong to the factory itself, like a scheduler that throws. It
   * has no scope, so a throw from [onFailure] goes to the platform's uncaught exception handler, as
   * [throwUncaught] describes.
   */
  private val onFactoryFailure: (Throwable) -> Unit = { failure ->
    try {
      onFailure(failure)
    } catch (thrown: Throwable) {
      throwUncaught(thrown)
    }
  }

  /**
   * Counts a new outbox in [scope] as running, with its backlog unknown until it first reads its
   * rows, and stops counting it when the scope completes. Returns the callback the outbox reports
   * its backlog through. A scope without a job never completes, so its outbox stays counted.
   *
   * Once this or the callback returns, [backlog] shows the report or a newer one.
   */
  fun track(scope: CoroutineScope): (BacklogReport) -> Unit {
    val token = Any()
    val report = { latest: BacklogReport ->
      reported.update { it.with(token, latest) }
      tellScheduler()
    }
    report(BacklogReport(state = null, writes = 0))
    scope.coroutineContext[Job]?.invokeOnCompletion {
      reported.update { it.without(token) }
      tellScheduler()
    }
    return report
  }

  /**
   * Tells the scheduler when the reports changed to rows that wait. An empty result counts as told
   * without a call, as [OutboxScheduler] explains.
   *
   * When the scheduler throws, [onFactoryFailure] hears of it, whichever data scope's report made
   * the call. The throw holds up neither the drain that reported nor the next report. A call counts
   * as made only once it returns, so the next report makes it again, even one with the same result.
   *
   * The backlog can empty and fill again while the scheduler runs, and a drain that saw it empty
   * may have ended. So this compares [ReportedBacklogs.changes], and the scheduler hears of the new
   * rows even though its last call said the same.
   */
  private fun tellScheduler() {
    dirty.store(true)
    while (dirty.load() && telling.compareAndSet(expectedValue = false, newValue = true)) {
      try {
        dirty.store(false)
        val current = reported.value
        if (current.changes != told.load()) {
          runCatching {
              when (val known = current.known) {
                OutboxBacklog.Empty -> Unit
                is OutboxBacklog.Waiting -> scheduler.rowsWaiting(known)
              }
              told.store(current.changes)
            }
            .onFailure(onFactoryFailure)
        }
      } finally {
        telling.store(false)
      }
    }
  }

  /**
   * Records a sender for [name] until [scope] completes or the returned release runs, whichever
   * comes first. Two senders over one name's rows would drain them on separate runners, which
   * breaks per-key send order, so a second one fails here.
   */
  fun claimOutbox(name: String, scope: CoroutineScope): () -> Unit {
    while (true) {
      val current = runningOutboxes.load()
      check(name !in current) {
        "A sender for outbox $name already runs in another data scope from this factory. Create " +
          "one data scope with each sender, or let the previous data scope's scope finish first."
      }
      if (runningOutboxes.compareAndSet(current, current.adding(name))) {
        break
      }
    }
    // Once only, so a late release never frees the name for an outbox that claimed it since
    val released = AtomicBoolean(false)
    val release = {
      if (released.compareAndSet(false, true)) {
        runningOutboxes.update { it.removing(name) }
      }
    }
    // A scope without a job never completes, so its outbox keeps the name for good
    val onScopeEnd = scope.coroutineContext[Job]?.invokeOnCompletion { release() }
    return {
      onScopeEnd?.dispose()
      release()
    }
  }
}

/**
 * The last report of each running outbox and what they add up to, as one value that each report
 * replaces, so no reader sees a result that lags its reports.
 */
private class ReportedBacklogs(
  private val byOutbox: PersistentMap<Any, BacklogReport> = persistentHashMapOf(),
  /** The combined backlog, null while a running outbox hasn't read its rows yet. */
  val combined: OutboxBacklog? = OutboxBacklog.Empty,
  /**
   * What the scheduler should know. That's [combined], and while it's unknown, the earliest backoff
   * the other outboxes reported, so a known deadline still gets its platform job. With neither, no
   * known row waits, so it's Empty, and a row that waits later counts as a change.
   */
  val known: OutboxBacklog = OutboxBacklog.Empty,
  /** Counts the changes of [known]. */
  val changes: Int = 0,
) {
  /** With [report] from [outbox], or this when the outbox already made a newer one. */
  fun with(outbox: Any, report: BacklogReport): ReportedBacklogs {
    val last = byOutbox[outbox]
    return if (last == null || report.replaces(last)) {
      next(byOutbox.putting(outbox, report))
    } else {
      this
    }
  }

  /** Without [outbox], which no longer runs. */
  fun without(outbox: Any): ReportedBacklogs = next(byOutbox.removing(outbox))

  private fun next(reports: PersistentMap<Any, BacklogReport>): ReportedBacklogs {
    val states = reports.values.map { it.state }
    val nextCombined = combinedOf(states)
    // A Ready report makes the result Ready, so an unknown result has only backoffs to tell
    val nextKnown =
      nextCombined
        ?: states.filterIsInstance<OutboxBacklog.BackingOff>().minByOrNull { it.until }
        ?: OutboxBacklog.Empty
    val nextChanges =
      if (nextKnown == known) {
        changes
      } else {
        changes + 1
      }
    return ReportedBacklogs(reports, nextCombined, nextKnown, nextChanges)
  }

  /**
   * Combines the running outboxes' backlogs: Ready if any outbox is ready, otherwise null if any
   * outbox hasn't read its rows yet, otherwise BackingOff with the earliest deadline, otherwise
   * Empty.
   */
  private fun combinedOf(states: Collection<OutboxBacklog?>): OutboxBacklog? {
    var unknown = false
    var earliest: Instant? = null
    for (state in states) {
      when (state) {
        OutboxBacklog.Ready -> return OutboxBacklog.Ready
        null -> unknown = true
        is OutboxBacklog.BackingOff ->
          if (earliest == null || state.until < earliest) {
            earliest = state.until
          }
        OutboxBacklog.Empty -> Unit
      }
    }
    return when {
      unknown -> null
      earliest != null -> OutboxBacklog.BackingOff(earliest)
      else -> OutboxBacklog.Empty
    }
  }
}

/**
 * Hands [thrown] to the platform's uncaught exception handler without failing any data scope. It
 * throws in a root coroutine that has no job and no exception handler, so the failure takes the
 * path of any uncaught coroutine failure. The coroutine starts undispatched, so this happens before
 * the call returns, on the caller's thread.
 *
 * On the JVM and Android that's the thread's uncaught exception handler, which by default ends an
 * Android app. On iOS it's the process's unhandled exception path, which by default ends the app
 * too.
 */
@OptIn(DelicateCoroutinesApi::class)
internal fun throwUncaught(thrown: Throwable) {
  GlobalScope.launch(start = CoroutineStart.UNDISPATCHED) { throw thrown }
}

/**
 * Passes [thrown], from a failure handler or a listener of a part in [scope], to the scope's
 * `CoroutineExceptionHandler` when it has one. Otherwise it goes to the platform's uncaught
 * exception handler, as [throwUncaught] describes, and the scope keeps running. An exception
 * handler that throws itself takes that path too.
 */
internal fun handOff(scope: CoroutineScope, thrown: Throwable) {
  val handler = scope.coroutineContext[CoroutineExceptionHandler]
  if (handler == null) {
    throwUncaught(thrown)
    return
  }
  try {
    handler.handleException(scope.coroutineContext, thrown)
  } catch (e: Throwable) {
    if (e !== thrown) {
      e.addSuppressed(thrown)
    }
    throwUncaught(e)
  }
}

/**
 * [handler] made safe to call from paths that must not fail, like a drain or a watcher. A throw
 * from [handler] goes to [handOff] for [scope] and never reaches the caller.
 */
internal fun guarded(scope: CoroutineScope, handler: (Throwable) -> Unit): (Throwable) -> Unit =
  { failure ->
    try {
      handler(failure)
    } catch (thrown: Throwable) {
      handOff(scope, thrown)
    }
  }

/** This backlog as it stands at [now]: a backoff whose deadline has passed can send now. */
private fun OutboxBacklog.asOf(now: Instant): OutboxBacklog =
  if (this is OutboxBacklog.BackingOff && until <= now) {
    OutboxBacklog.Ready
  } else {
    this
  }

/**
 * [DataScope] over one coroutine scope. Every runner, query and outbox gets a runner of its own in
 * that scope.
 *
 * Every failure handler reaches its parts through [guarded], once: the factory's handlers when the
 * scope is built, and each handler of its own when the part is built. So no part ever calls a
 * handler that can throw, and none has to guard it again.
 *
 * It builds an outbox engine for each of [senders] when it's built, so their rows drain from then
 * on. A handle builder attaches to the engine of its key.
 */
@OptIn(DelicateDataLayerApi::class, ExperimentalAtomicApi::class)
internal class RealDataScope(
  override val scope: CoroutineScope,
  private val factory: RealDataScopeFactory,
  senders: Set<OutboxSender<*>>,
) : DataScope {
  /** The factory's handler for every failure without a handler of its own, guarded. */
  private val defaultOnFailure = guarded(scope, factory.onFailure)
  /** The factory's handler for failed fetches, guarded. */
  private val defaultOnFetchFailure = guarded(scope, factory.onFetchFailure)
  /** Each sender's engine, by key name. */
  private val engines: Map<String, RealOutbox<*>> = engines(senders)

  /** The handler of a part built with [own], guarded, or the factory's handler when it's null. */
  private fun handlerOf(own: ((Throwable) -> Unit)?): (Throwable) -> Unit =
    if (own == null) {
      defaultOnFailure
    } else {
      guarded(scope, own)
    }

  override fun newActionRunner(
    listener: ActionListener,
    onFailure: ((Throwable) -> Unit)?,
  ): ActionRunner = newActionRunner(listener, onFailure, group = null)

  /** [newActionRunner] for the writes of [group], or for no group when it's null. */
  fun newActionRunner(
    listener: ActionListener,
    onFailure: ((Throwable) -> Unit)?,
    group: RealQueryGroup?,
  ): RealActionRunner =
    RealActionRunner(
      scope,
      eventsOf(scope, listener, ActionListener.None),
      group,
      onFailure = handlerOf(onFailure),
    )

  override fun newQueryGroup(
    waitForFetches: Duration,
    listener: ActionListener,
    onFailure: ((Throwable) -> Unit)?,
  ): QueryGroup = QueryGroup(RealQueryGroup(this, waitForFetches, listener, onFailure))

  override fun write(
    group: QueryGroup,
    admission: Admission,
    block: suspend () -> Unit,
  ): Operation = ownGroup(group).write(admission, block)

  /** [group]'s state, after a check that this data scope built it. */
  private fun ownGroup(group: QueryGroup): RealQueryGroup {
    val impl = group.impl
    require(impl.owner === this) {
      "This query group belongs to another data scope. Use a group of the data scope that builds " +
        "the queries and runs the writes."
    }
    return impl
  }

  override fun reportFailure(failure: Throwable) {
    defaultOnFailure(failure)
  }

  override fun <T> query(
    store: QueryStore<T>,
    freshness: Freshness,
    retry: RetryPolicy?,
    onFailure: ((Throwable) -> Unit)?,
    listener: QueryListener,
    group: QueryGroup?,
    fetch: suspend () -> T,
  ): DataQuery<T> {
    val groupImpl = group?.let(::ownGroup)
    val own = onFailure?.let { guarded(scope, it) }
    val query = newQuery(store, fetch, freshness, retry, own, listener, groupImpl)
    groupImpl?.add(query::invalidate)
    return query
  }

  override fun <K : Any, T> keyed(
    store: (key: K) -> QueryStore<T>,
    freshness: (key: K) -> Freshness,
    maxFetches: Int,
    retry: RetryPolicy?,
    onFailure: ((Throwable) -> Unit)?,
    listener: (key: K) -> QueryListener,
    group: QueryGroup?,
    fetch: suspend (key: K) -> T,
  ): KeyedDataQueries<K, T> {
    require(maxFetches > 0) { "maxFetches must be positive, was $maxFetches" }
    val groupImpl = group?.let(::ownGroup)
    require(groupImpl == null || store !is OptimisticQueryStores<*, *, *>) {
      OPTIMISTIC_IN_GROUP
    }
    val permits =
      if (maxFetches == Int.MAX_VALUE) {
        null
      } else {
        Semaphore(maxFetches)
      }
    // Guarded once for the set, so every key's query shares it
    val own = onFailure?.let { guarded(scope, it) }
    // The store set hears invalidateAll() itself, since the call reaches no store of a key without
    // a query. A set wrapped in another function gets no hook.
    val onInvalidateAll =
      (store as? RealOptimisticQueryStores<*, *, *>)?.let { set -> { set.markAllOverlapped() } }
    val queries =
      RealKeyedDataQueries<K, T>(factory.clock, onInvalidateAll) { key, context ->
        newQuery(
          store(key),
          { fetch(key) },
          freshness(key),
          retry,
          own,
          listener(key),
          groupImpl,
          holdOff = context.holdOff,
          staleMark = context.staleMark,
          holds = context.holds,
          permits = permits,
        )
      }
    // One function for the whole set, which also reaches keys that have no query now
    groupImpl?.add(queries::invalidateAll)
    return queries
  }

  /**
   * Builds an engine for each of [senders], keyed by name. Names must be unique.
   *
   * It first opens every sender's rows and claims each name opened from the factory's store set,
   * and only then builds the engines, so a failure in the first part leaves nothing running.
   * Opening comes before the claim, so a store that fails to open leaves its name free, and opening
   * again is harmless.
   *
   * A failure cancels the engines built before it. Once they have stopped, it releases every claim
   * made, so the caller can create the scope again. This checks a sender over a store of its own
   * only within this scope, since nothing else knows its store.
   */
  private fun engines(senders: Set<OutboxSender<*>>): Map<String, RealOutbox<*>> {
    if (senders.isEmpty()) {
      return emptyMap()
    }
    val duplicate = senders.groupBy { it.key.name }.entries.firstOrNull { it.value.size > 1 }
    require(duplicate == null) {
      "The senders for this data scope hold ${duplicate?.value?.size} senders for outbox " +
        "${duplicate?.key}. Contribute one sender per outbox name."
    }
    val releases = ArrayList<() -> Unit>()
    // A child of the scope's job, so the engines stop with the scope, and engines built before a
    // failure stop too
    val engineJob = SupervisorJob(scope.coroutineContext[Job])
    val engineScope = scope + engineJob
    try {
      val opened = senders.map { sender ->
        val store = sender.store ?: factory.stores.open(sender.key.name, sender.key.serializer)
        if (sender.store == null) {
          releases += factory.claimOutbox(sender.key.name, scope)
        }
        sender to store
      }
      return opened.associate { (sender, store) ->
        sender.key.name to newEngine(sender, store, engineScope)
      }
    } catch (t: Throwable) {
      // An engine built before the failure may still run cleanup, so its name stays claimed until
      // the engines have stopped
      engineJob.invokeOnCompletion { releases.forEach { it() } }
      engineJob.cancel()
      throw t
    }
  }

  /** The engine that drains [sender]'s rows in [store], in [engineScope]. */
  @Suppress("UNCHECKED_CAST")
  private fun <E> newEngine(
    sender: OutboxSender<E>,
    store: Any,
    engineScope: CoroutineScope,
  ): RealOutbox<E> {
    val onFailure = handlerOf(sender.onFailure)
    val replySerializer = sender.key.replySerializer as KSerializer<Any?>?
    return RealOutbox(
      name = sender.key.name,
      descriptor = sender.key.serializer.descriptor,
      replyDescriptor = sender.key.replySerializer?.descriptor,
      scope = engineScope,
      deliver = sender.deliver,
      replyCodec =
        replySerializer?.let {
          if (sender.store == null) {
            factory.stores.replyCodec(it)
          } else {
            it.asCodec(DefaultPayloadFormat)
          }
        },
      store = store as OutboxStore<E>,
      policy = sender.retry ?: factory.retry,
      online = factory.online,
      clock = factory.clock,
      onFailure = onFailure,
      trackBacklog = { factory.track(engineScope) },
      events = eventsOf(scope, factory.listeners.outbox(sender.key.name), OutboxListener.None),
    )
  }

  /**
   * The engine of [key]'s sender, checked against [key]. It throws when this scope has no sender
   * for [key], or when the sender's key differs from [key] in its payload type or its answer type.
   * Both keys must be plain, or both replying with one answer type, since a store would otherwise
   * take an answer of another type as its truth.
   */
  @Suppress("UNCHECKED_CAST")
  private fun <E> engineFor(key: OutboxKey<E, *>): RealOutbox<E> {
    val engine =
      checkNotNull(engines[key.name]) {
        "No sender for outbox ${key.name} in this data scope. Contribute ${key.name}'s sender to " +
          "the set passed to DataScope.Factory.create."
      }
    val replyDescriptor = key.replySerializer?.descriptor
    val matches =
      engine.descriptor == key.serializer.descriptor && engine.replyDescriptor == replyDescriptor
    check(matches) {
      "The sender for outbox ${key.name} has payloads of type ${engine.descriptor} and answers " +
        "of type ${engine.replyDescriptor ?: "none"}, but the handle's key has payloads of type " +
        "${key.serializer.descriptor} and answers of type ${replyDescriptor ?: "none"}, so the " +
        "handle cannot attach. Use the one OutboxKey val for both the sender and the handle."
    }
    return engine as RealOutbox<E>
  }

  override fun <E> outbox(
    key: OutboxKey<E, *>,
    apply: suspend (payload: E, id: EntryId) -> Unit,
    revert: suspend (payload: E, id: EntryId) -> Unit,
    onFailure: ((Throwable) -> Unit)?,
  ): Outbox<E> {
    val owner =
      object : RowOwner<E> {
        override suspend fun apply(payload: E, id: EntryId) = apply(payload, id)

        override suspend fun revert(payload: E, id: EntryId) = revert(payload, id)

        // A plain outbox keeps no state that a sent row changes
        override suspend fun commit(
          entry: OutboxEntry<E>,
          delivery: Delivery<*>?,
          sentAt: Instant,
          expected: OutboxStatus,
        ) = true
      }
    return engineFor(key).attach(owner, handlerOf(onFailure))
  }

  override fun <T, M> optimisticStore(
    key: OutboxKey<M, T>,
    base: QueryStore<T>,
    apply: (current: T?, mutation: M) -> T?,
    onFailure: ((Throwable) -> Unit)?,
  ): OptimisticQueryStore<T, M> {
    val engine = engineFor(key)
    val handler = handlerOf(onFailure)
    // The rows hold the change itself, so the set sees them through a view with a Unit key
    return newStores(
        rows = engine.store.keyedByUnit(),
        attach = { owner -> engine.attach(owner.forChange(), handler).keyedByUnit() },
        orderKey = { WHOLE_QUEUE },
        replies = engine.replyDescriptor != null,
        base = { base },
        apply = apply,
        onFailure = handler,
      )
      .invoke(Unit)
  }

  override fun <K : Any, T, M> optimisticStores(
    key: OutboxKey<KeyedMutation<K, M>, T>,
    base: (key: K) -> QueryStore<T>,
    keySerializer: KSerializer<K>,
    apply: (current: T?, mutation: M) -> T?,
    onFailure: ((Throwable) -> Unit)?,
  ): OptimisticQueryStores<K, T, M> {
    val engine = engineFor(key)
    val handler = handlerOf(onFailure)
    return newStores(
      rows = engine.store,
      attach = { owner -> engine.attach(owner, handler) },
      orderKey = { k -> ORDER_KEY_JSON.encodeToString(keySerializer, k) },
      replies = engine.replyDescriptor != null,
      base = base,
      apply = apply,
      onFailure = handler,
    )
  }

  /**
   * An optimistic store set over [rows] in this scope, reporting to [onFailure], guarded. [replies]
   * says whether its sender can answer with a value.
   */
  private fun <K : Any, T, M> newStores(
    rows: OutboxStore<KeyedMutation<K, M>>,
    attach: (RowOwner<KeyedMutation<K, M>>) -> OwnedRows<KeyedMutation<K, M>>,
    orderKey: (K) -> String,
    replies: Boolean,
    base: (key: K) -> QueryStore<T>,
    apply: (current: T?, mutation: M) -> T?,
    onFailure: (Throwable) -> Unit,
  ): RealOptimisticQueryStores<K, T, M> =
    RealOptimisticQueryStores(
      rows = rows,
      attach = attach,
      owner = scope,
      orderKey = orderKey,
      replies = replies,
      base = base,
      apply = apply,
      clock = factory.clock,
      onFailure = onFailure,
      // A scope with no dispatcher of its own runs on Default, so the views do too
      context = scope.coroutineContext[ContinuationInterceptor] ?: Dispatchers.Default,
    )

  /**
   * A query in this scope that hears the factory's network state. It reports to [onFailure], which
   * is already guarded, or to the factory's handlers when that's null. It holds off by [retry], or
   * by the factory's `fetchRetry` when that's null. [listener] hears its commands and fetches.
   *
   * A keyed set passes the [holdOff] record and the [staleMark] rule it keeps per key, and [holds]
   * on the key's entry. A query in [group] can't have an optimistic store, since its outbox stores
   * answers outside the group's order.
   */
  private fun <T> newQuery(
    store: QueryStore<T>,
    fetch: suspend () -> T,
    freshness: Freshness,
    retry: RetryPolicy?,
    onFailure: ((Throwable) -> Unit)?,
    listener: QueryListener,
    group: RealQueryGroup?,
    holdOff: FetchHoldOff = FetchHoldOff.inMemory(),
    staleMark: StaleMark = StaleMark.inMemory(),
    holds: QueryHolds = QueryHolds.None,
    permits: Semaphore? = null,
  ): RealDataQuery<T> {
    require(group == null || store !is OptimisticQueryStore<*, *>) { OPTIMISTIC_IN_GROUP }
    return RealDataQuery(
      store,
      fetch,
      freshness,
      factory.clock,
      scope,
      onFetchFailure = onFailure ?: defaultOnFetchFailure,
      onFailure = onFailure ?: defaultOnFailure,
      online = factory.online,
      retry = retry ?: factory.fetchRetry,
      holdOff = holdOff,
      staleMark = staleMark,
      holds = holds,
      permits = permits,
      events = eventsOf(scope, listener, QueryListener.None),
      group = group,
    )
  }
}

private const val OPTIMISTIC_IN_GROUP =
  "A query over an optimistic store cannot join a query group, since its outbox stores answers " +
    "outside the group's order."
