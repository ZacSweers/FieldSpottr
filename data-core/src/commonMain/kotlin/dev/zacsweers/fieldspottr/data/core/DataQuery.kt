// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import kotlin.time.Duration
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * A query's stored value with the fetch status that applies to it, from [DataQuery.state].
 * [fetched] is null while nothing is stored. [isSaving] is true while a [DataQuery.save] has not
 * shown its answer or ended, as [DataQuery.save] describes, and while [fetched] shows an
 * [OptimisticQueryStore] change on top of the server's last value: one that waits, sends, or was
 * sent and is not in that value yet. Each value comes with its own flag, so a confirmed answer
 * never shows as saving.
 */
data class QueryState<out T>(
  val fetched: Fetched<T>?,
  val status: FetchStatus,
  val isSaving: Boolean = false,
) {
  /** The stored value, or null while nothing is stored. */
  val value: T?
    get() = fetched?.value

  /** When the value was fetched, or null while nothing is stored or it was never fetched. */
  val fetchedAt: Instant?
    get() = fetched?.fetchedAt
}

/** Maps the value and keeps the other fields. */
inline fun <T, R> QueryState<T>.map(transform: (T) -> R): QueryState<R> =
  QueryState(
    fetched?.let { Fetched(transform(it.value), it.fetchedAt, it.invalidated) },
    status,
    isSaving,
  )

/**
 * Whether [a] and [b] show the same thing: the same status and saving flag, and the same value by
 * [sameFetched].
 */
internal fun sameState(a: QueryState<*>, b: QueryState<*>): Boolean =
  a.status == b.status && a.isSaving == b.isSaving && sameFetched(a.fetched, b.fetched)

/** What a query's fetches are doing, from [DataQuery.status]. */
sealed interface FetchStatus {
  /**
   * No fetch is running, and the last one, if any, succeeded, or a [DataQuery.save] stored an
   * answer since.
   */
  data object Idle : FetchStatus

  /** A fetch is running. [forced] is true when a forced [DataQuery.requestFetch] started it. */
  data class Fetching(val forced: Boolean) : FetchStatus

  /**
   * The last fetch threw [cause], and no [DataQuery.save] stored an answer since. The core passes
   * it through unchanged, so a fetch that maps transport errors, like an HTTP 404, to domain errors
   * makes [cause] a domain error.
   */
  data class Failed(val cause: Throwable) : FetchStatus
}

/**
 * When a successful fetch stops counting as fresh. A fetch time ahead of the clock is always stale.
 *
 * Freshness decides when to fetch again and frees nothing. The [QueryStore] decides what it keeps,
 * and the scope that owns the query decides how long the query lives.
 */
sealed interface Freshness {
  /**
   * Whether data fetched at [fetchedAt] is stale at [now]. The query treats a [fetchedAt] ahead of
   * [now] as stale before it asks, and so is a value that was never fetched or was invalidated.
   */
  fun isStale(fetchedAt: Instant, now: Instant): Boolean

  companion object {
    /** Stale once [duration] has passed since the fetch. */
    fun staleAfter(duration: Duration): Freshness = FixedFreshness(duration)

    /**
     * Never stale once fetched, so the query fetches on the first collect of
     * [DataQuery.stateAutoFetch], then only on a forced [DataQuery.requestFetch] or after
     * [DataQuery.invalidate]. For data that changes only when this app changes it.
     */
    val NeverStale: Freshness = FixedFreshness(Duration.INFINITE)

    /**
     * Stale as soon as fetched, so every collect of [DataQuery.stateAutoFetch] fetches again unless
     * a fetch is already in flight, and so does every unforced request. For data that must be
     * checked on every visit.
     */
    val AlwaysStale: Freshness = FixedFreshness(Duration.ZERO)

    /**
     * Decides on every check, for rules that change over time or depend on when the data was
     * fetched. [isStale] must be cheap and must not suspend, since collectors call it.
     */
    fun dynamic(isStale: (fetchedAt: Instant, now: Instant) -> Boolean): Freshness =
      DynamicFreshness(isStale)
  }
}

private class FixedFreshness(private val staleAfter: Duration) : Freshness {
  override fun isStale(fetchedAt: Instant, now: Instant): Boolean = now - fetchedAt >= staleAfter
}

private class DynamicFreshness(private val rule: (fetchedAt: Instant, now: Instant) -> Boolean) :
  Freshness {
  override fun isStale(fetchedAt: Instant, now: Instant): Boolean = rule(fetchedAt, now)
}

/**
 * A [QueryStore] plus the fetch that fills it, with single-flight staleness checks. Built by
 * [DataScope.query].
 *
 * ```
 * collecting stateAutoFetch ---+
 *                              +--> joins a fetch in flight, or checks the stored
 * requestFetch(force = false) -+    value against freshness and the clock
 *                                   | stale
 *                                   v
 *                                 unforced fetch() --+
 *                                   ^ cancelled and  |
 *                                   | replaced       v
 * requestFetch(force = true) --> forced fetch() --> store.writeFetched(value, ...) --> state
 *   joins a running forced          |                                                    ^
 *   fetch                           +--> status: Fetching, then Idle or Failed ----------+
 * ```
 *
 * Checks, fetches, invalidations and saves run one at a time on the query's own key, so a check
 * never races a fetch. `fetchedAt` is the clock time just before the fetch. A fetch keeps a newer
 * stored value, like one another writer stored while it ran, as [QueryStore.writeFetched]
 * describes.
 *
 * A forced request that arrives while an unforced fetch runs cancels that fetch before it writes
 * and runs a forced fetch in its place. The unforced request's handle follows the forced fetch, so
 * a background caller never sees `Cancelled` because a user pulled to refresh. [status] shows
 * `Fetching(forced = true)` from the takeover on. A takeover while the check still reads the store
 * stops that read.
 *
 * A forced request made after a newer [invalidate] stops an older forced fetch and runs one of its
 * own. The older fetch's handle then follows the newer fetch and settles as it does, also when that
 * fetch settled before anyone awaits the handle. A handle settles `Cancelled` when its fetch ends
 * with no replacement, like when the owner stops.
 *
 * Its four read flows, [state], [stateAutoFetch], [data] and [dataAutoFetch], are each the same
 * instance on every read, so a UI toolkit that keys a collection on the flow instance, like Compose
 * `collectAsState`, does not restart it.
 */
@SubclassOptInRequired(DelicateDataLayerApi::class)
interface DataQuery<T> : QueryView<QueryState<T>> {
  /**
   * The stored value, null before the first fetch, with the fetch status that applies to it. For a
   * screen that shows the data and a loading or error state together. [data] is the same values
   * without the status.
   *
   * Collecting this never checks freshness, never fetches and starts no watcher, so nothing fetches
   * for it when the stored value goes away or the network comes back. It suits a reader that must
   * not start work, like a background job that reports, or a second screen that shows what another
   * one loads. It shows the fetches that something else starts, like a [requestFetch] or a
   * collector of [stateAutoFetch]. Use [stateAutoFetch] to also fetch when the data is stale.
   *
   * The first value comes at once with [status], unless that value is the write of a fetch that
   * still runs. Then it shows `Idle`, so no collector shows a fetch's data beside its `Fetching`.
   *
   * The status is the one that applies to the value beside it, so it can lag [status] for a moment.
   * After a fetch succeeds, this never shows `Idle` before that fetch's data, even when the store
   * delivers the write late. A refresh shows `(v1, Idle)`, then `(v1, Fetching)`, then `(v2,
   * Idle)`. A failed fetch shows `(v1, Fetching)`, then `(v1, Failed)`. Combining [data] with
   * [status] by hand can show the old value as `Idle` first over a store that delivers a write
   * late. This flow keeps no copy of the value, so a collector may read [QueryStore.data] again
   * after a fetch writes.
   *
   * It emits only when the value, its fetch time, its invalidated flag, the status or
   * [QueryState.isSaving] changes. Two values count as the same when their fetch times and flags
   * match and the values are equal by `==`. So a store that emits equal values again, like a
   * database, emits nothing new here.
   */
  override val state: Flow<QueryState<T>>

  /**
   * [state], plus a freshness check for each collector, for a screen that loads what it shows.
   * [dataAutoFetch] is the same values without the status.
   *
   * Collecting this may fetch. Each collector checks freshness on the first value it reads, even
   * one that takes one value and leaves, like `first()`, and fetches when the data is stale.
   * Collectors share one queued check. When a stored value goes away, one check runs however many
   * collectors see it. Use [state] to watch the same values and statuses without starting work.
   *
   * The first value comes at once and never waits for the check. When it is stale or absent and
   * this collector queued a check, its status shows [FetchStatus.Fetching], and it shows [status]
   * again if the check then decides not to fetch. Otherwise the first status follows [state].
   *
   * After a fetch that the query started on its own fails, the next ones it starts on its own hold
   * off for a window. Those are fetches for a collector and the recheck after the stored value goes
   * away. Requests a caller makes with [requestFetch] never widen the window and never hold off.
   * The query's [RetryPolicy] sets the window: after the nth failure in a row it is `delayAfter(n,
   * failure)`, cut to the policy's `maxDelay`. A zero wait holds off nothing. A success, also a
   * [save]'s, clears the window. Nothing retries when the window ends, so the next collector after
   * it fetches. The count of failures in a row lasts until the policy's `maxDelay` has passed since
   * the window ended, or 1 hour when that has no bound. A failure after that counts as the first
   * again.
   *
   * A policy that throws an [Exception] is reported to the failure handler, and the query holds off
   * for the policy's `maxDelay`, or for 1 hour when that has no bound or throws. A policy that
   * throws an [Error], like the `NotImplementedError` of `TODO()`, records no hold-off. The status
   * still shows the fetch's failure, and the handler for failed fetches still hears it. Then the
   * Error fails the fetch's handle and goes to the handler for other failures.
   *
   * When the policy declines a failure by returning null, no collector, recheck or reconnect
   * fetches until a [requestFetch] or a [save] succeeds, like one from a retry button. [status]
   * keeps showing the failure for such a button. In a keyed set, this also holds for a key whose
   * query was dropped and built again meanwhile. A key's query built again while its window or
   * decline still holds off starts with [FetchStatus.Failed] as its [status], with the cause that
   * the last fetch it started on its own threw. A request that fails leaves the decline in place. A
   * later failure while the decline holds goes on counting from the declined one. A keyed set keeps
   * the declined records of at most 1,024 keys. When a new one would pass that cap, the set drops
   * the one declined longest ago, and that key fetches on its own once more.
   *
   * When the network comes back, a query with a collector of this checks again, and fetches when
   * the data is stale or the last fetch failed, whatever the window says. A declined failure holds
   * off this check too. A failure made offline never holds off once the device is online again,
   * even when the policy declined it, so a collector that arrives after a reconnect fetches at
   * once. Offline, the query still fetches, so a first load fails fast and shows
   * [FetchStatus.Failed].
   */
  override val stateAutoFetch: Flow<QueryState<T>>

  /**
   * The values of [state] without the status. Collecting it starts no work. It skips a value that
   * is the same as the one before, by the rule [state] describes. Use [dataAutoFetch] to also fetch
   * when the data is stale.
   */
  val data: Flow<Fetched<T>?>

  /**
   * The values of [stateAutoFetch] without the status, or null before the first fetch. Collecting
   * it may fetch, as [stateAutoFetch] describes. It skips repeats as [data] does. Use [data] to
   * read the same values without starting work.
   */
  val dataAutoFetch: Flow<Fetched<T>?>

  /**
   * What this query's fetches are doing now. Collecting it starts no work and reads no store. It
   * can run ahead of the status in [state], as [state] describes.
   */
  val status: StateFlow<FetchStatus>

  /**
   * Fetches when [force] is true or the stored data is stale. Force it when the user asks for new
   * data, like a pull to refresh. Forced requests made at the same time share one fetch. A forced
   * request never joins an unforced fetch, since that fetch may have read the server before a write
   * the caller just made. It replaces one instead, as [DataQuery] describes. An unforced request
   * joins a fetch in flight, so it never fetches fresh data twice. No request joins across a [save]
   * called before it. The handle follows the fetch this request ran or joined, and [status] shows
   * `Fetching` while it runs. When a later forced request replaces that fetch, the handle follows
   * the replacing fetch, as [DataQuery] describes. Its state can then show `Queued` again while
   * that fetch waits for its turn.
   *
   * While the store has emitted no value, an unforced request waits for one, and so does a handle
   * queued behind it, like one from [invalidate]. A forced request does not wait.
   */
  override fun requestFetch(force: Boolean): Operation

  /**
   * Marks the stored data stale without fetching, so the next collector fetches. Call it once
   * something changed what the query reads, like after a write to the server. A write whose answer
   * is the complete value runs as a [save] instead. A write that stores another answer gives it the
   * current time as its fetch time, then calls this, so a fetch from before the write keeps that
   * value. When the data is on screen, use [invalidateAndRefresh].
   *
   * These hold from the moment the call returns, before the mark itself is stored:
   * - A fetch that started before the call stores its value already marked stale, in its one write,
   *   since that value may be from before the change.
   * - No request joins a fetch from before the call. An unforced request waits for the mark and
   *   then checks. A forced request starts a fetch of its own, and forced requests made after the
   *   call share that fetch.
   * - What is stored stays visible. Nothing is cleared.
   *
   * The mark itself runs on the query's key, after the work queued before this call, and marks
   * whatever the store holds then. It skips the mark if a fetch that started after this call has
   * already written, since that fetch read the server after the change. This happens when a forced
   * request replaces an unforced fetch queued ahead of the invalidation. That request marks the
   * stored value when it takes over, so the value shows stale until its own fetch writes. A fetch
   * that failed or was cancelled leaves the queued mark to land as usual.
   *
   * These promises cover this query's own fetches. Call this on every query that reads what
   * changed, also when queries share a store. A fetch another query began before the change
   * replaces a marked value with its own, unmarked.
   *
   * Three limits come from the store:
   * - A fetch that has already handed its value to the store when this is called cannot take it
   *   back. That write lands unmarked, and the mark follows as the next command on the query's key.
   *   A collector can see the value unmarked in between. No request acts on it, since every request
   *   waits for the mark.
   * - The mark is [QueryStore.invalidate]. A store that sets its flag in one update never loses a
   *   value another writer stores at the same time. [QueryStore.of] says what its default does.
   * - When the mark fails, the handle fails. This query still reads the data as stale until one of
   *   its fetches or saves writes, also when a keyed set builds the key's query again. Other
   *   queries and the next process read the stored value as it is.
   *
   * While the store has emitted no value, the mark can wait behind an unforced request, as
   * [requestFetch] describes.
   */
  override fun invalidate(): Operation

  /**
   * Runs [write], a request whose answer is the complete value this query reads, like a PATCH that
   * returns the saved settings, and stores that answer. Use it for a write that every collector
   * shows as saving, also one that did not start it, like a screen opened again meanwhile.
   *
   * It runs on the query's key after the work queued before it, so it waits for a fetch in flight.
   * Requests and checks made after this call run after it and never join it, so they read its
   * answer and fetch only when that is stale. A forced request never stops it or the fetch it waits
   * for. Saves run in call order, and [write] may read [data] to see the answers of the saves
   * before it.
   *
   * The answer is stored as a fetch's value, fetched at the clock time just before [write], under
   * the rule [QueryStore.writeFetched] describes. So a value another writer stored later stays, and
   * an [invalidate] call while [write] runs stores the answer marked stale. The handle succeeds
   * once the answer is stored. That counts as a successful fetch: [status] shows `Idle`, and the
   * hold-off after failed fetches ends.
   *
   * When [write] or the store write fails, the handle fails and the query's failure handler hears
   * it. Nothing retries it. The stored value stays, marked stale, since the server may hold the
   * write, like after a timeout. A mark that fails leaves the data stale for this query, as
   * [invalidate] describes. [status] stays as it was. When the owner stops or [write] cancels its
   * own coroutine, the handle settles `Cancelled`, no handler hears it, and nothing is stored or
   * marked unless the store write already ran.
   *
   * [state] and [stateAutoFetch] show [QueryState.isSaving] from this call until the answer shows
   * or the save ends without one. They never show the value before the answer as not saving, and
   * never show the answer as saving. A collector that starts while the store writes the answer
   * tells the two apart by the answer's fetch time and the store's keep rule. So for a moment it
   * can show the flag wrong when the old value has that exact time, or when an empty store stores a
   * value that differs from the answer.
   *
   * [admission] applies among this query's saves. [Admission.Reject] rejects a call while a save
   * with an equal key has not settled. A rejected call runs nothing, reports nothing and returns a
   * handle already failed with [CommandRejectedException]. It can show [QueryState.isSaving] for a
   * moment.
   *
   * Awaiting a request of this query made inside [write] throws [IllegalStateException], since that
   * request runs after this save. Queries that share the store need their own [invalidate]. Over an
   * [OptimisticQueryStore], the server may apply a change in flight before or after a save. When
   * the two overlap, the value is stored marked stale, so the next check fetches the server's. The
   * save lives in memory, so a stop after [write] returned and before the store write stores
   * nothing. For a change that shows at once and survives a restart, use
   * [OptimisticQueryStore.mutate] with an `exchangingSender`.
   */
  fun save(admission: NonJoiningAdmission = Admission.Queue, write: suspend () -> T): Operation
}

/** [DataQuery.requestFetch] with `force = true`: fetches now, as a pull to refresh asks. */
fun QueryView<*>.refresh(): Operation = requestFetch(force = true)

/** [DataQuery.requestFetch] with `force = false`: fetches only if the stored data is stale. */
fun QueryView<*>.fetchIfStale(): Operation = requestFetch(force = false)

/**
 * [DataQuery.invalidate], then a forced [DataQuery.requestFetch], for data on screen that something
 * just changed. The handle follows the fetch. The stored data keeps showing, marked stale, until
 * the fetch writes.
 *
 * A later [invalidateAndRefresh], or any forced request after a later [DataQuery.invalidate], stops
 * this call's fetch, unless a [DataQuery.save] queued between them waits for it. This call's handle
 * then follows the later fetch, so a caller that awaits it needs no fetch of its own. When this
 * call took over a running check, the later call waits for this call's fetch instead. The data
 * stays marked stale, that fetch writes its value marked stale, and this call's handle follows that
 * fetch.
 */
fun QueryView<*>.invalidateAndRefresh(): Operation {
  // The mark's handle is dropped. A mark that fails is reported, and the fetch replaces it.
  invalidate()
  return refresh()
}
