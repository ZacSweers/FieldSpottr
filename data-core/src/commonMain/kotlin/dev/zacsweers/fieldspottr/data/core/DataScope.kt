// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import dev.zacsweers.fieldspottr.data.core.impl.RealDataScopeFactory
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer

/**
 * Owns queries, action runners and outboxes. For reads and one-shot writes use `DataScope(scope,
 * onFailure)`. Use [Factory] to register senders, persist queued changes or customize network
 * state, clocks, listeners and retries.
 *
 * Create one scope per owner. Cancelling [scope] stops its work.
 *
 * Each registered sender can drain stored entries before a repository attaches. To manage local
 * state, create one [outbox], [optimisticStore] or [optimisticStores] handle per [OutboxKey] in the
 * scope.
 */
@SubclassOptInRequired(DelicateDataLayerApi::class)
interface DataScope {
  /**
   * The coroutine scope everything here runs in, for operators that need one, like `shareIn`.
   * Cancelling it stops this data scope's runners, queries and outbox drains.
   */
  val scope: CoroutineScope

  /**
   * A new runner in this scope. Build one per owner and keep it, since commands on one runner share
   * its [Ordering.Serial] line and its keys. [listener] hears its commands. Failed commands go to
   * [onFailure], so a repository can log them under its own name, or to the factory's `onFailure`
   * handler when it's null.
   */
  fun newActionRunner(
    listener: ActionListener = ActionListener.None,
    onFailure: ((Throwable) -> Unit)? = null,
  ): ActionRunner

  /**
   * A new [QueryGroup] for queries and writes of this data scope. Each write and save of the group
   * first gives the group's requests in flight up to [waitForFetches] to store their answers, as
   * [QueryGroup] describes. Zero waits for none.
   *
   * [listener] hears the group's writes as commands. Failed writes go to [onFailure], or to the
   * factory's `onFailure` handler when it's null, as with [newActionRunner].
   *
   * @throws IllegalArgumentException if [waitForFetches] is negative or infinite
   */
  fun newQueryGroup(
    waitForFetches: Duration = Duration.ZERO,
    listener: ActionListener = ActionListener.None,
    onFailure: ((Throwable) -> Unit)? = null,
  ): QueryGroup

  /**
   * Runs [block] as a write of [group], as [QueryGroup] describes. In [block], send the change to
   * the server, then edit the stored data once the server has answered. Until [block] returns, no
   * other write or save of the group runs, and none of its queries stores an answer.
   *
   * Skip a value that isn't stored, since its next fetch brings it. Make each edit in one update,
   * since an `invalidate()` can still mark the stored data meanwhile. [admission] works as in
   * [ActionRunner.run].
   */
  @IgnorableReturnValue
  fun write(
    group: QueryGroup,
    admission: Admission = Admission.Queue,
    block: suspend () -> Unit,
  ): Operation

  /**
   * Passes [failure] to the factory's `onFailure` handler, for work over this data scope that has
   * no handler of its own, like a [CachingQueryStore] save that fails. An exception from the
   * handler never reaches the caller. It goes where every exception from the factory's handlers
   * goes.
   */
  fun reportFailure(failure: Throwable)

  /**
   * A query over [store] that fills it with [fetch]. Its work runs on this scope's dispatcher,
   * usually `Dispatchers.Default`, which suits decoding a response. If your fetch blocks a thread,
   * move that part to an IO dispatcher with `withContext`.
   *
   * @param retry sets how long the fetches the query starts on its own hold off after failures, as
   *   [DataQuery.stateAutoFetch] describes. Null uses the factory's `fetchRetry` policy.
   * @param onFailure hears every failure this query reports, failed fetches included. Null uses the
   *   factory's handlers.
   * @param listener hears its commands and fetches.
   * @param group orders this query's fetches with the group's writes, as [QueryGroup] describes.
   *   Build a group's queries once, before its first write.
   */
  fun <T> query(
    store: QueryStore<T>,
    freshness: Freshness,
    retry: RetryPolicy? = null,
    onFailure: ((Throwable) -> Unit)? = null,
    listener: QueryListener = QueryListener.None,
    group: QueryGroup? = null,
    fetch: suspend () -> T,
  ): DataQuery<T>

  /**
   * One query per key over that key's [store]. Every caller for a key shares its query, so they
   * share its fetches and its status.
   *
   * [freshness] can differ per key, like a shorter window for today than for later dates.
   * [maxFetches] caps the fetches in flight across all keys, but not the store writes. [retry] and
   * [onFailure] work as in [query], for every key. [listener] builds the listener of each key's
   * query.
   *
   * The set drops a key's query once no caller uses it and no work for it is queued or running. The
   * key's data stays in its store, so the next query for the key starts from it.
   *
   * The set calls [listener] each time it builds a key's query, including when it rebuilds one it
   * dropped. Callers that race to build a key's query can each call [listener], but only one of
   * those queries runs and reports. If [listener] throws, the call that builds the query fails.
   *
   * [group] orders the fetches of every key with the group's writes, as [QueryGroup] describes.
   * Build a group's queries once, before its first write.
   *
   * Set [maxFetches] higher than the number of keys that can wait for another key's data at once. A
   * fetch that waits keeps its permit, so with too few permits those fetches can wait forever. In a
   * group this can happen in more cases, since a refresh replaces a running fetch more often, and
   * its permit then goes to the next key in line.
   */
  fun <K : Any, T> keyed(
    store: (key: K) -> QueryStore<T>,
    freshness: (key: K) -> Freshness,
    maxFetches: Int = Int.MAX_VALUE,
    retry: RetryPolicy? = null,
    onFailure: ((Throwable) -> Unit)? = null,
    listener: (key: K) -> QueryListener = { QueryListener.None },
    group: QueryGroup? = null,
    fetch: suspend (key: K) -> T,
  ): KeyedDataQueries<K, T>

  /** [keyed] with one [freshness] rule for every key. */
  fun <K : Any, T> keyed(
    store: (key: K) -> QueryStore<T>,
    freshness: Freshness,
    maxFetches: Int = Int.MAX_VALUE,
    retry: RetryPolicy? = null,
    onFailure: ((Throwable) -> Unit)? = null,
    listener: (key: K) -> QueryListener = { QueryListener.None },
    group: QueryGroup? = null,
    fetch: suspend (key: K) -> T,
  ): KeyedDataQueries<K, T> =
    keyed(store, { freshness }, maxFetches, retry, onFailure, listener, group, fetch)

  /** A query over [store] that also has the store's mutations and pending changes. */
  fun <T, M> query(
    store: OptimisticQueryStore<T, M>,
    freshness: Freshness,
    retry: RetryPolicy? = null,
    onFailure: ((Throwable) -> Unit)? = null,
    listener: QueryListener = QueryListener.None,
    fetch: suspend () -> T,
  ): OptimisticDataQuery<T, M> =
    OptimisticQuery(query<T>(store, freshness, retry, onFailure, listener, fetch = fetch), store)

  /** [keyed] over an optimistic store set. The result also exposes the set's [KeyedMutations]. */
  fun <K : Any, T, M> keyed(
    store: OptimisticQueryStores<K, T, M>,
    freshness: (key: K) -> Freshness,
    maxFetches: Int = Int.MAX_VALUE,
    retry: RetryPolicy? = null,
    onFailure: ((Throwable) -> Unit)? = null,
    listener: (key: K) -> QueryListener = { QueryListener.None },
    fetch: suspend (key: K) -> T,
  ): KeyedOptimisticDataQueries<K, T, M> =
    KeyedOptimisticQueries(
      keyed<K, T>(store, freshness, maxFetches, retry, onFailure, listener, fetch = fetch),
      store,
    )

  /** [keyed] over an optimistic store set, with one [freshness] rule for every key. */
  fun <K : Any, T, M> keyed(
    store: OptimisticQueryStores<K, T, M>,
    freshness: Freshness,
    maxFetches: Int = Int.MAX_VALUE,
    retry: RetryPolicy? = null,
    onFailure: ((Throwable) -> Unit)? = null,
    listener: (key: K) -> QueryListener = { QueryListener.None },
    fetch: suspend (key: K) -> T,
  ): KeyedOptimisticDataQueries<K, T, M> =
    keyed(store, { freshness }, maxFetches, retry, onFailure, listener, fetch = fetch)

  /**
   * Queue writes with [Outbox.enqueue] and manage their local effects with [apply] and [revert].
   * Register a [sender] with [Factory.create] using the same [key]. Keep the handle in the
   * repository that owns the data.
   *
   * ```kotlin
   * @Serializable data class NoteChange(val text: String)
   * internal val NotesOutboxKey = OutboxKey<NoteChange>("notes")
   *
   * val sender = NotesOutboxKey.sender { change, id ->
   *   api.save(change, idempotencyKey = id.value)
   * }
   * val data = factory.create(ownerScope, setOf(sender))
   *
   * private val notes = MutableStateFlow<Map<EntryId, NoteChange>>(emptyMap())
   * private val outbox =
   *   data.outbox(
   *     NotesOutboxKey,
   *     apply = { change, id -> notes.update { it + (id to change) } },
   *     revert = { _, id -> notes.update { it - id } },
   *   )
   *
   * fun save(change: NoteChange): OutboxOperation = outbox.enqueue(change)
   * ```
   *
   * Keying notes by [EntryId] lets you undo one addition even if two notes have identical text.
   *
   * The map lives in memory, and attaching after a restart doesn't replay [apply]. To restore the
   * list, load the saved notes and add only queued or sending changes from [Outbox.entries]. With a
   * durable base and queue, [optimisticStore] handles this for you.
   *
   * A handle lives until the data scope ends. Creating another handle for this name throws, as does
   * a missing sender or a mismatch in payload or reply type. Share the repository across screens so
   * they use the same handle.
   *
   * @param apply runs before insertion, and again when [Outbox.retry] requeues a failed entry whose
   *   revert ran. If it throws, the operation fails without storing anything or reverting, so make
   *   the local edit last. Once admitted, the apply and the write after it can finish after the
   *   owner stops, so avoid waiting for other jobs in the scope.
   * @param revert undoes the edit if insertion or a retry's requeue fails, the entry fails
   *   permanently or the user discards it. It runs at most once for each time the change was
   *   applied. A failure before attachment can trigger a revert after restart, so rely only on the
   *   payload and ID.
   * @param onFailure receives errors from these callbacks and from enqueue, retry and discard.
   *   Defaults to the factory handler. The sender reports delivery failures separately.
   */
  fun <E> outbox(
    key: OutboxKey<E, *>,
    apply: suspend (payload: E, id: EntryId) -> Unit = { _, _ -> },
    revert: suspend (payload: E, id: EntryId) -> Unit = { _, _ -> },
    onFailure: ((Throwable) -> Unit)? = null,
  ): Outbox<E>

  /**
   * Combine the confirmed value in [base] with queued changes for [key]. Pass the result directly
   * to [query] for both [DataQuery.save] and [Mutations.mutate], or use it as a standalone store.
   * The same ownership rules apply as for [outbox]. A sender that returns a replacement value
   * requires a matching reply type and [OutboxOrdering.Serial].
   *
   * For the favorites sender in [OutboxKey], set membership explicitly so applying a change twice
   * has the same effect as applying it once.
   *
   * ```kotlin
   * private val store =
   *   data.optimisticStore(
   *     FavoritesOutboxKey,
   *     base = QueryStore.inMemory<Set<String>>(),
   *     apply = { current, change ->
   *       if (change.on) {
   *         current.orEmpty() + change.group
   *       } else {
   *         current.orEmpty() - change.group
   *       }
   *     },
   *   )
   *
   * val favorites = data.query(store, Freshness.staleAfter(1.hours), fetch = api::favorites)
   *
   * fun setFavorite(group: String, on: Boolean) = favorites.mutate(FavoriteChange(group, on))
   * fun replaceAll(groups: Set<String>) = favorites.save { api.replaceFavorites(groups) }
   * ```
   *
   * Here `replaceFavorites` returns the complete set. A single toggle goes through the outbox so
   * the user sees it while offline.
   *
   * @param apply returns the value after the change. A null input means nothing is stored or the
   *   stored value is null, and a null result removes the value. It must be cheap and have no side
   *   effects, because the store calls it whenever the base value or pending entries change.
   *
   *   With [Delivery.Acknowledged], the store applies the change to the base on commit. An
   *   overlapping fetch or a replay after a restart can already include that change. Use an
   *   idempotent operation such as setting a field. The first 16 commits check this by applying the
   *   change a second time.
   *
   *   With [Delivery.Replaced], the response becomes the base. [apply] then runs only for
   *   outstanding changes, so [OutboxKey.replying] can support an increment. A fetch that already
   *   includes an outstanding increment can briefly show it twice until the replacement arrives.
   *
   *   If [apply] throws, the store skips that change. It reports the failure once for as long as it
   *   remembers the change. A failure during commit also marks the base stale for the next fetch.
   *   The operation still succeeds because the server accepted the change. It succeeds once the
   *   store's first try at the commit has returned or thrown, or at once when that commit waits
   *   behind an older change's.
   *
   * @param onFailure receives errors from [apply], local commits, reply decoding and store
   *   operations. Defaults to the factory handler. The sender reports delivery failures separately.
   */
  fun <T, M> optimisticStore(
    key: OutboxKey<M, T>,
    base: QueryStore<T>,
    apply: (current: T?, mutation: M) -> T?,
    onFailure: ((Throwable) -> Unit)? = null,
  ): OptimisticQueryStore<T, M>

  /**
   * Create an [optimisticStore] for each key of a [keyed] query. Each [KeyedMutation] includes both
   * the key and the change, so a single sender can handle every key.
   *
   * ```kotlin
   * internal val PermitsOutboxKey = OutboxKey<KeyedMutation<String, Boolean>>("permits")
   * val sender = PermitsOutboxKey.sender { change, id ->
   *   api.setPermit(change.key, change.mutation, idempotencyKey = id.value)
   * }
   * val data = factory.create(ownerScope, setOf(sender))
   * val stores = data.optimisticStores(
   *   PermitsOutboxKey,
   *   base = QueryStore.inMemoryByKey<String, Boolean>(),
   *   apply = { _, enabled -> enabled },
   * )
   * val permits = data.keyed(stores, Freshness.staleAfter(1.hours), fetch = api::permit)
   *
   * fun enable(area: String) = permits.mutate(area, true)
   * ```
   *
   * The set calls [base] once per key and keeps that store for as long as the set lives. For keys
   * without bound, like thread ids, return small views over one bounded source, like
   * [QueryStore.inMemoryByKey] or a database table.
   *
   * [keySerializer] encodes each key, and each key's encoded form orders its entries. Keys that are
   * equal must encode to the same form, so they share one order. When equal keys can serialize
   * differently, like a key with a `Set` field, pass a serializer that writes them the same way.
   *
   * [apply] and [onFailure] work as in [optimisticStore]. So an acknowledged change must give the
   * same value when [apply] runs it twice, like setting a star, or adding an item only when its id
   * is absent.
   */
  fun <K : Any, T, M> optimisticStores(
    key: OutboxKey<KeyedMutation<K, M>, T>,
    base: (key: K) -> QueryStore<T>,
    keySerializer: KSerializer<K>,
    apply: (current: T?, mutation: M) -> T?,
    onFailure: ((Throwable) -> Unit)? = null,
  ): OptimisticQueryStores<K, T, M>

  /**
   * Builds data scopes that share their failure handlers, clock, outbox store set, network state,
   * outbox scheduler and default retry policies.
   */
  @SubclassOptInRequired(DelicateDataLayerApi::class)
  interface Factory {
    /**
     * A data scope whose work runs in [scope] and stops when it's cancelled. It drains the outbox
     * of each of [senders] from now on, so entries stored before a restart send before any
     * repository builds a handle. A handle built later in the data scope joins its key's sender.
     *
     * Each sender's [OutboxKey.name] names its entries. This call throws when two of [senders]
     * share a name. It also throws while a sender with the same name, over the factory's
     * [OutboxStores], runs in another data scope from this factory. For a sender with a store of
     * its own, the factory checks only within this call, since nothing else knows its store.
     *
     * Entries under a name that has no sender wait in their store until you create a data scope
     * with a sender for that name.
     */
    fun create(scope: CoroutineScope, senders: Set<OutboxSender<*>> = emptySet()): DataScope

    /**
     * What this factory's running outboxes still have to send. An outbox runs from the creation of
     * a data scope with its sender until that scope ends.
     *
     * The backlog is [OutboxBacklog.Ready] if any entry can send now, including one whose backoff
     * deadline has passed. Otherwise it's the earliest [OutboxBacklog.BackingOff], or
     * [OutboxBacklog.Empty].
     *
     * It emits [OutboxBacklog.Ready] as soon as one outbox has an entry to send. Any other state
     * waits until every running outbox has read its entries. After that it emits on each change.
     *
     * Only running outboxes count, so the backlog leaves out entries under a name with no sender in
     * a created data scope. Entries that wait for a handle to commit or revert them count as sent.
     * The factory's [OutboxScheduler] hears only the [OutboxBacklog.Waiting] states, and it can
     * hear a backoff before this flow emits one.
     */
    val backlog: Flow<OutboxBacklog>

    companion object {
      /**
       * Builds the factory an app or a test hands its repositories.
       *
       * Failed fetches go to [onFetchFailure], which defaults to [onFailure]. Every other failure
       * that has no handler of its own goes to [onFailure]. That covers:
       * - failed commands and outbox drains
       * - entries that fail for good or can't be decoded
       * - a store flow that fails while a query watches it
       * - query work that fails without a fetch, like an `invalidate()` whose store throws
       * - an optimistic store's `apply`, a retry policy or a scheduler that throws
       *
       * A query, runner, sender, outbox or optimistic store built with a handler of its own reports
       * there instead.
       *
       * When a handler throws, the data scope keeps running, and so does the part that reported.
       * The handler's exception goes to the `CoroutineExceptionHandler` in the context of the data
       * scope's coroutine scope when there's one, once per throw. Otherwise it goes to the
       * platform's uncaught exception handler, as any uncaught coroutine failure does. That handler
       * ends the app by default on Android and iOS, and prints the exception by default on the JVM.
       *
       * A throw from [onFailure] for a failure of the factory itself, like a scheduler that throws,
       * always goes to the platform's uncaught exception handler, since it belongs to no data
       * scope.
       *
       * Outboxes keep their entries in [stores], drain while [online] is true, and tell [scheduler]
       * when entries wait. Create scopes on `Dispatchers.Default`, not Main, as [ActionRunner]
       * explains.
       *
       * Each outbox collects [online] for as long as its data scope lives. A query collects it only
       * while its `stateAutoFetch` has a collector, and checks again on each reconnect.
       *
       * Queries also read its value while nothing collects it, such as when one records whether a
       * failed fetch ran offline. So its value must stay current with no collector, as a flow from
       * `stateIn` with `SharingStarted.Eagerly` does. A flow shared with
       * `SharingStarted.WhileSubscribed` keeps a stale value between subscribers, so a query can
       * record a failure made offline as one made online and hold off after it.
       *
       * For every sender built without a policy of its own, [retry] decides whether a failed send
       * may succeed later, like after a timeout, and how long its entry waits first. When the
       * policy declines, or send throws [PermanentFailure], the entry fails at once. Its revert
       * runs, and the next entry on its key sends. The default retries every failure with no
       * attempt limit. A send that fails offline skips the policy and sends again on reconnect,
       * unless it threw [PermanentFailure].
       *
       * For every query built without a policy of its own, [fetchRetry] sets how long the fetches
       * the query starts on its own hold off after failures, as [DataQuery.stateAutoFetch]
       * describes. When the policy declines a failure, the query stops fetching on its own until a
       * requested fetch or a save succeeds. A failure made offline stops blocking once the device
       * is back online. The default waits 1 second after the first failure in a row, doubles the
       * wait up to 1 minute, and never declines.
       *
       * [listeners] builds a listener for each outbox, as [OutboxListener.Factory] describes.
       */
      operator fun invoke(
        onFailure: (Throwable) -> Unit,
        onFetchFailure: (Throwable) -> Unit = onFailure,
        online: StateFlow<Boolean> = MutableStateFlow(true),
        stores: OutboxStores = InMemoryOutboxStores(),
        scheduler: OutboxScheduler = OutboxScheduler.None,
        clock: Clock = Clock.System,
        retry: RetryPolicy = RetryPolicy.exponential(),
        fetchRetry: RetryPolicy = RetryPolicy.exponential(initial = 1.seconds, max = 1.minutes),
        listeners: OutboxListener.Factory = OutboxListener.Factory.None,
      ): Factory =
        RealDataScopeFactory(
          onFailure = onFailure,
          onFetchFailure = onFetchFailure,
          online = online,
          stores = stores,
          scheduler = scheduler,
          clock = clock,
          retry = retry,
          fetchRetry = fetchRetry,
          listeners = listeners,
        )
    }
  }

  companion object {
    /**
     * Create a scope with default policies and in-memory outboxes. Use [Factory] for senders or
     * custom storage.
     */
    operator fun invoke(scope: CoroutineScope, onFailure: (Throwable) -> Unit): DataScope =
      Factory(onFailure).create(scope)
  }
}

/** [DataScope.optimisticStores] with the serializer for a `@Serializable` key. */
inline fun <reified K : Any, T, M> DataScope.optimisticStores(
  key: OutboxKey<KeyedMutation<K, M>, T>,
  noinline base: (key: K) -> QueryStore<T>,
  noinline apply: (current: T?, mutation: M) -> T?,
  noinline onFailure: ((Throwable) -> Unit)? = null,
): OptimisticQueryStores<K, T, M> = optimisticStores(key, base, serializer<K>(), apply, onFailure)
