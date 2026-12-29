// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import kotlin.time.Duration
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * A query's stored value with the fetch status and saving flag that apply to it. A null [fetched]
 * means nothing is stored, while a [Fetched] can hold a null value. [isSaving] covers saves whose
 * response isn't visible yet and optimistic changes still awaiting confirmation. See
 * [Mutations.pending] for individual deliveries, including failures.
 */
data class QueryState<out T>(
  val fetched: Fetched<T>?,
  val status: FetchStatus,
  val isSaving: Boolean = false,
) {
  /** The stored value. Check [fetched] to tell an absent record from a stored null. */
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
   * No fetch is running. Either none has run yet, the last one succeeded or was cancelled, or a
   * [DataQuery.save] stored an answer after it failed.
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
 * Freshness decides when to fetch again. The [QueryStore] decides which values it keeps, and the
 * scope that owns the query decides how long the query lives.
 */
sealed interface Freshness {
  /**
   * Whether data fetched at [fetchedAt] is stale at [now]. The query doesn't call this for a
   * [fetchedAt] ahead of [now], or for a value that was never fetched or was invalidated. Those are
   * always stale.
   */
  fun isStale(fetchedAt: Instant, now: Instant): Boolean

  companion object {
    /** Stale once [duration] has passed since the fetch. */
    fun staleAfter(duration: Duration): Freshness = FixedFreshness(duration)

    /**
     * Never stale because of its age. A collect of [DataQuery.stateAutoFetch] fetches only when the
     * value is missing, was never fetched, was invalidated or has a fetch time ahead of the clock.
     * A forced [DataQuery.requestFetch] still fetches. Use this rule for data that changes only
     * when this app changes it.
     */
    val NeverStale: Freshness = FixedFreshness(Duration.INFINITE)

    /**
     * Stale as soon as fetched, so every collect of [DataQuery.stateAutoFetch] and every unforced
     * request fetches again unless a fetch is already in flight. After a failed fetch, the retry
     * policy can hold back the fetch of a collect. Use this rule for data that you must check on
     * every visit.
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
 * the lifetime of the owner.
 *
 * Collect [stateAutoFetch] for a screen that loads its own data, or [state] to observe work started
 * elsewhere. Both pair each value with its fetch status. Each of the four read flows is the same
 * instance on every access.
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
 * Collecting `updates` checks freshness, and pulling to refresh skips that check. Observers keep
 * the previous value while a request runs and can still show it if the request fails.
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
 * share a fetch. A forced request can also replace an unforced one, and a new invalidation can
 * require a new forced fetch.
 *
 * When a new fetch replaces a handle's fetch, the handle follows the replacement. It settles
 * `Cancelled` when its fetch ends with no replacement, like when the owner stops or the fetch
 * cancels itself. A timeout inside an active request is a failure.
 *
 * Use [save] when a write returns the full value. Pass an [OptimisticQueryStore] to
 * [DataScope.query] to also expose [OptimisticDataQuery.mutate].
 */
@SubclassOptInRequired(DelicateDataLayerApi::class)
interface DataQuery<T> : QueryView<QueryState<T>> {
  /**
   * Observe without checking freshness or starting a fetch. A successful refresh goes from the old
   * value and [FetchStatus.Fetching] to the new value and [FetchStatus.Idle]. If you combine [data]
   * and [status] yourself, you can briefly pair the old value with an idle status. A failed fetch
   * leaves existing data visible.
   *
   * The flow skips equal states. Two values count as the same when their fetch times and
   * invalidated flags match and the values are equal by `==`. So when a store emits equal values
   * again, as a database can, this flow emits nothing new.
   */
  override val state: Flow<QueryState<T>>

  /**
   * Observe as in [state] and check freshness on the first value, even for a short collection. The
   * first emission never waits for a network response. While the check is queued, stale or absent
   * data can appear with [FetchStatus.Fetching].
   *
   * Active collectors share checks when data disappears or connectivity returns. Time passing alone
   * starts no work.
   *
   * After an automatic attempt fails, [RetryPolicy] delays the next one. A null delay suspends
   * automatic attempts until an explicit request or save succeeds. Explicit requests skip the
   * delay.
   *
   * A reconnect checks stale data and failures again, including failures recorded offline. But when
   * the policy declined a failure recorded online, automatic attempts stay stopped across
   * reconnects.
   *
   * When a keyed set builds a key's query again while the key's last failure still holds off
   * fetches, the query starts with [FetchStatus.Failed] as its [status]. The set remembers at most
   * 1,024 keys whose failure the policy declined. One more makes it forget the key declined longest
   * ago, and that key can fetch on its own again.
   */
  override val stateAutoFetch: Flow<QueryState<T>>

  /**
   * The values of [state] without the status. Collecting it starts no work. It skips a value that's
   * the same as the one before, by the rule [state] describes. Use [dataAutoFetch] to also fetch
   * when the data is stale.
   */
  val data: Flow<Fetched<T>?>

  /**
   * The values of [stateAutoFetch] without the status, or null while nothing is stored. Collecting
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
   * [fetchIfStale] to check the store first.
   *
   * Forced calls share an eligible forced fetch and can replace an unforced one. After a save or
   * invalidation, a new request can't join older work. The returned handle follows the final fetch,
   * even when a replacement puts the request back in the queue.
   *
   * While the store has emitted no value, an unforced request waits for one, and so does a handle
   * queued behind it, like one from [invalidate]. A forced request doesn't wait.
   */
  override fun requestFetch(force: Boolean): Operation

  /**
   * Mark the stored record stale without clearing it or starting a fetch. Use
   * [invalidateAndRefresh] to fetch now. Call this on every query affected by an external change.
   *
   * Requests after this call can't join a fetch from before it. The mark itself runs after earlier
   * commands, and a new fetch can make it unnecessary.
   *
   * An earlier request that's still producing its answer stores that answer already marked stale.
   * If a write already reached the store, observers can see the unmarked result until the mark
   * runs.
   *
   * If the mark fails, the operation fails too, and this query stays stale until a successful fetch
   * or save. Other readers see only persisted changes.
   */
  override fun invalidate(): Operation

  /**
   * Run [write] once and store its complete response. The operation succeeds after the conditional
   * store write, or after [afterSave] when there's one. [write] can read the stored value with
   * [SaveScope.current] and end the save with [SaveScope.skip].
   *
   * Earlier commands finish first, apart from an [afterSave] that still runs, and later fetches
   * can't supersede a save. Use [Admission.Reject] to decline a duplicate save while the same
   * admission key is busy, or [Admission.RejectIfBusy] when every save can share one key.
   *
   * The query stores the response with the start of the request as its fetch time. A newer stored
   * value that's still valid wins, as [QueryStore.writeFetched] describes. Invalidation during the
   * request, or an overlapping optimistic send, can leave the result stale. Success clears the
   * fetch retry delay.
   *
   * When the request or the store write fails, the query reports the failure, fails the operation
   * and marks the data stale, because the server might have applied the change. When the owner
   * stops or [write] cancels its own coroutine, the handle settles `Cancelled` and no handler hears
   * it. Nothing is stored or marked then, unless the store write already ran.
   *
   * Awaiting a request of this query made inside [write] throws [IllegalStateException], since that
   * request runs after this save.
   *
   * [afterSave] runs once after a save that succeeded, even when a newer stored value won, and
   * reads what's stored when it runs. The handle stays `Running` until [afterSave] ends, but
   * `isSaving` ends at the store write, and later saves and fetches don't wait.
   *
   * The query runs its [afterSave] calls one at a time, in the order of their store writes. A save
   * that fails, is rejected or is cancelled skips [afterSave].
   *
   * When [afterSave] throws, the query reports the failure once and fails the operation with
   * [AfterSaveException], but it doesn't mark the stored value stale. When [afterSave] cancels
   * itself, or the data scope ends before it has finished, the operation ends `Cancelled` and the
   * store keeps its value. The save holds its reject key until [afterSave] ends.
   *
   * Use [afterSave] for work that belongs to this one save, like printing the saved revision. Work
   * that follows the stored value, like rescheduling reminders, belongs in a collector of [data],
   * which also covers a refresh and a restart.
   *
   * [afterSave] may await later requests of this query and work of its [QueryGroup]. Two other
   * waits throw [IllegalStateException]. An [afterSave] can't await a later save that has an
   * [afterSave] too, since that one waits for this one. A fetch or a [write] can't await a save
   * whose [afterSave] hasn't ended, since that [afterSave] may wait for the caller in turn.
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
 * Lets the `write` of a [DataQuery.save] read the stored value or skip the save when its turn
 * comes. Use it only inside that `write`.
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
   * be out of date. If you build a write from it, call [fetchIfStale] before the save, and send a
   * version that the server checks.
   *
   * [Fetched.invalidated] is also true for a value that was never fetched, and after an
   * invalidation that hasn't marked the store, like [KeyedDataQueries.invalidateAll] for a key not
   * in use. It says nothing about the value's age.
   *
   * Each call reads the store again, so keep the result in a `val`. It waits while the store has
   * emitted no value. A failed read fails the save, as any other failure in `write` does.
   *
   * Over an [OptimisticQueryStore] the value includes changes the server hasn't confirmed. Send an
   * edit that depends on such a change through [Mutations.mutate].
   */
  suspend fun current(): Fetched<T>?

  /**
   * Ends the save without storing anything, for a write that isn't needed. The operation settles
   * `Cancelled`, no failure handler hears it, and `afterSave` doesn't run. The stored value, its
   * fetch time and flag, and [DataQuery.status] stay as they are. Returning the stored value
   * instead would store it as newly fetched.
   *
   * Skip before the first request or store edit, since a skip marks nothing stale. Don't catch the
   * exception it throws.
   */
  fun skip(): Nothing
}

/**
 * The failure of a [DataQuery.save] that succeeded, but whose `afterSave` threw [cause]. Don't send
 * the save again.
 */
class AfterSaveException(cause: Throwable) :
  Exception("The save succeeded, and its afterSave failed", cause)

/** [QueryView.requestFetch] with `force = true`: fetches now, like a pull to refresh. */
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
