// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import kotlin.time.Duration
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * One coherent observation of a query. [fetched] distinguishes an absent record from a stored null.
 * [status] describes fetching. [isSaving] includes saves waiting for their response to become
 * visible and optimistic changes still awaiting confirmation. See [Mutations.pending] for
 * individual deliveries, including failures.
 */
data class QueryState<out T>(
  val fetched: Fetched<T>?,
  val status: FetchStatus,
  val isSaving: Boolean = false,
) {
  /** The stored value. Inspect [fetched] to distinguish absence from a stored null. */
  val value: T?
    get() = fetched?.value

  /** When the value was fetched, or null while nothing is stored or it was never fetched. */
  val fetchedAt: Instant?
    get() = fetched?.fetchedAt

  /** Maps the value and keeps the other fields. */
  inline fun <R> map(transform: (T) -> R): QueryState<R> =
    QueryState(
      fetched?.let { Fetched(transform(it.value), it.fetchedAt, it.invalidated) },
      status,
      isSaving,
    )
}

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
 * A cached value and the request that fills it. Create one with [DataScope.query] and keep it for
 * the lifetime of the owner. Collect [stateAutoFetch] for a screen that loads its own data, or
 * [state] to observe work started elsewhere. Both pair each value with its fetch status. The four
 * read flows keep stable identities across accesses.
 *
 * ```kotlin
 * val profile = data.query(
 *   store = QueryStore.inMemory<Profile>(),
 *   freshness = Freshness.staleAfter(15.minutes),
 *   fetch = api::profile,
 * )
 * val updates = profile.stateAutoFetch
 * fun onPullToRefresh() = profile.refresh()
 * ```
 *
 * Collecting `updates` checks freshness. Pulling to refresh skips that check. Observers keep the
 * previous value while a request runs and can still show it if the request fails.
 *
 * ```
 * collect stateAutoFetch ─┐
 *                         ├─ check store ─ fresh ──> keep current value
 * fetchIfStale() ─────────┘       │ stale or absent
 *                                 v
 * refresh() ──────────────────> fetch ── success ──> conditional write ──> Idle
 *                                 └───── failure ──> Failed
 * ```
 *
 * Checks, fetches, invalidations and saves run serially on this query. Concurrent requests can
 * share a fetch. A forced request can replace an unforced request, and a new invalidation can
 * require a new forced fetch. Handles follow their replacements. A handle settles `Cancelled` when
 * its fetch ends with no replacement, like when the owner stops or the fetch cancels itself. A
 * timeout inside an active request is a failure.
 *
 * Use [save] when a write returns the full value. Pass an [OptimisticQueryStore] to
 * [DataScope.query] to also expose [OptimisticDataQuery.mutate].
 */
@SubclassOptInRequired(DelicateDataLayerApi::class)
interface DataQuery<T> : QueryView<QueryState<T>> {
  /**
   * Observe without checking freshness or starting a fetch. A successful refresh transitions from
   * the old value and [FetchStatus.Fetching] to the new value and [FetchStatus.Idle]. Combining
   * [data] and [status] yourself can briefly pair the old value with an idle status. A failed fetch
   * leaves existing data visible. Equal states are skipped. Two values count as the same when their
   * fetch times and invalidated flags match and the values are equal by `==`. So a store that emits
   * equal values again, like a database, emits nothing new.
   */
  override val state: Flow<QueryState<T>>

  /**
   * Observe as in [state] and check freshness on the first value, even for a short collection.
   * Stale or absent data can appear with [FetchStatus.Fetching] while the check is queued. The
   * first emission never waits for a network response. Active collectors share checks when data
   * disappears or connectivity returns. Time passing alone starts no work.
   *
   * After an automatic failure, [RetryPolicy] delays the next automatic attempt. A null delay
   * suspends automatic attempts until an explicit request or save succeeds. Explicit requests
   * bypass the delay. Reconnection rechecks stale data and failures, including failures recorded
   * offline. An online failure that the policy declined remains blocked across reconnects.
   *
   * A key's query built again while its window or decline still holds off starts with
   * [FetchStatus.Failed] as its [status]. A keyed set keeps the declined records of at most 1,024
   * keys. When a new one would pass that cap, the set drops the one declined longest ago, and that
   * key fetches on its own once more.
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
   * Fetches when [force] is true or the stored data is stale. Use [refresh] to force a request or
   * [fetchIfStale] to check the store first. Forced calls share an eligible forced fetch and can
   * replace an unforced one. A save or invalidation between requests prevents joining older work.
   * The returned handle follows the final fetch even if a replacement takes the original request
   * back to the queue.
   *
   * While the store has emitted no value, an unforced request waits for one, and so does a handle
   * queued behind it, like one from [invalidate]. A forced request does not wait.
   */
  override fun requestFetch(force: Boolean): Operation

  /**
   * Mark the stored record stale without clearing it or starting a fetch. Use
   * [invalidateAndRefresh] to fetch now. Call this on every query affected by an external change.
   *
   * Requests after this call cannot join a fetch from before it. The mark runs after earlier
   * commands. An earlier request still producing its answer marks it stale on write. If a write
   * already reached the store, observers can see the unmarked result until the mark runs. A new
   * fetch can make the mark unnecessary. A failed mark fails the operation and leaves this query
   * stale until a successful fetch or save. Other readers see only persisted changes.
   */
  override fun invalidate(): Operation

  /**
   * Run [write] once and store its complete response. The operation succeeds after the conditional
   * store write, or after [afterSave] when there is one. Earlier commands finish first, apart from
   * an [afterSave] that still runs, and later fetches cannot supersede a save. Use
   * [Admission.Reject] to decline a duplicate save while the same admission key is busy, or
   * [Admission.RejectIfBusy] when every save can share one key. [write] can read the stored value
   * with [SaveScope.current] and end the save with [SaveScope.skip].
   *
   * The response uses the request start time. A newer stored value wins. Invalidation during the
   * request, or an overlapping optimistic send, can leave the result stale. Success clears the
   * fetch retry delay. A failed request or store write is reported, fails the operation and marks
   * the data stale because the server might have applied the change. When the owner stops or
   * [write] cancels its own coroutine, the handle settles `Cancelled`, no handler hears it, and
   * nothing is stored or marked unless the store write already ran.
   *
   * Awaiting a request of this query made inside [write] throws [IllegalStateException], since that
   * request runs after this save.
   *
   * [afterSave] runs once after a save that succeeded, also when a newer stored value won, and
   * reads what is stored when it runs. The handle stays `Running` until it ends, while `isSaving`
   * ends at the store write, and later saves and fetches never wait for it. The [afterSave] calls
   * of this query run one at a time, in the order of their store writes. A save that fails, is
   * rejected or is cancelled skips it. When it fails, the failure is reported once, the operation
   * fails with [AfterSaveException], and the stored value is not marked stale. When it cancels
   * itself, or the data scope ends before it has finished, the operation ends `Cancelled` and the
   * store keeps its value. A reject key stays taken until it ends. Use it for work that belongs to
   * this one save, like printing the saved revision. Work that follows the stored value, like
   * rescheduling reminders, belongs in a collector of [data], which also covers a refresh and a
   * restart.
   *
   * [afterSave] may await later requests of this query and work of its [QueryGroup]. Awaiting a
   * later save that has an [afterSave] throws [IllegalStateException], since that one waits for
   * this one. So does awaiting, in a fetch or in [write], a save whose [afterSave] has not ended,
   * since it may wait for the caller in turn.
   *
   * In a [QueryGroup], a save is also a write of the group. It runs after the [DataScope.write]
   * calls made before it.
   *
   * Saves live in memory and have no replay. Use [Mutations.mutate] for a queued optimistic write
   * or [ActionRunner.run] followed by [invalidate] for a request with no full response.
   */
  @IgnorableReturnValue
  fun save(
    admission: NonJoiningAdmission = Admission.Queue,
    afterSave: (suspend () -> Unit)? = null,
    write: suspend SaveScope<T>.() -> T,
  ): Operation
}

/**
 * What the `write` of a [DataQuery.save] can use while it runs, in the query's order. Use it only
 * inside that `write`.
 *
 * ```kotlin
 * fun setEnabled(enabled: Boolean): Operation =
 *   preference.save {
 *     val known = current()?.takeUnless { it.invalidated }
 *     if (known?.value?.enabled == enabled) {
 *       skip()
 *     }
 *     api.updatePreference(enabled)
 *   }
 * ```
 */
@SubclassOptInRequired(DelicateDataLayerApi::class)
interface SaveScope<out T> {
  /**
   * Reads the value that [DataQuery.data] shows now, or null when nothing is stored, like before
   * the first fetch or after a capped store dropped the key. It starts no fetch, and the value can
   * be out of date. For a write built from it, call [fetchIfStale] before the save, and send a
   * version that the server checks.
   *
   * [Fetched.invalidated] is also true for a value that was never fetched, and after an
   * invalidation that has not marked the store, like [KeyedDataQueries.invalidateAll] for a key not
   * in use. It says nothing about the value's age.
   *
   * Each call reads the store again, so keep the result in a `val`. It waits while the store has
   * emitted no value. A failed read fails the save, as any other failure in `write` does.
   *
   * Over an [OptimisticQueryStore] the value includes changes the server has not confirmed. Send an
   * edit that depends on one through [Mutations.mutate].
   */
  suspend fun current(): Fetched<T>?

  /**
   * Ends the save without storing anything, for a write that is not needed. The operation settles
   * `Cancelled`, no failure handler hears it, and `afterSave` does not run. The stored value, its
   * fetch time and flag, and [DataQuery.status] stay as they are. Returning the stored value would
   * store it as newly fetched.
   *
   * Skip before the first request or store edit, since a skip marks nothing stale. Do not catch the
   * exception it throws.
   */
  fun skip(): Nothing
}

/**
 * Why a save's handle failed although the save itself succeeded: its `afterSave` threw [cause]. Do
 * not send the save again.
 */
class AfterSaveException(cause: Throwable) :
  Exception("The save succeeded, and its afterSave failed", cause)

/** [QueryView.requestFetch] with `force = true`: fetches now, as a pull to refresh asks. */
@IgnorableReturnValue fun QueryView<*>.refresh(): Operation = requestFetch(force = true)

/** [QueryView.requestFetch] with `force = false`: fetches only if the stored data is stale. */
@IgnorableReturnValue fun QueryView<*>.fetchIfStale(): Operation = requestFetch(force = false)

/**
 * Invalidate every source and request a forced refresh. The operation follows the refresh. Sources
 * report invalidation failures to their failure handlers. Existing data remains visible.
 */
@IgnorableReturnValue
fun QueryView<*>.invalidateAndRefresh(): Operation {
  // The mark's handle is dropped. A mark that fails is reported, and the fetch replaces it.
  invalidate()
  return refresh()
}
