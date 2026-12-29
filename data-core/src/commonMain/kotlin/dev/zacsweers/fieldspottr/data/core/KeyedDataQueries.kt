// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/**
 * Queries addressed by key, from [DataScope.keyed]. Nothing here hands out the [DataQuery] itself,
 * so a stale reference never keeps a dropped query alive while a new one serves the same key.
 *
 * A read by key returns a new flow on each call. Where the instance matters, hold it in a value, or
 * `remember` it by key in a composable.
 */
@SubclassOptInRequired(DelicateDataLayerApi::class)
interface KeyedDataQueries<K : Any, T> {
  /** [key]'s [DataQuery.state]. Collecting it keeps the key's query but starts no work. */
  fun state(key: K): Flow<QueryState<T>>

  /** [key]'s [DataQuery.stateAutoFetch]. Collecting this may fetch. */
  fun stateAutoFetch(key: K): Flow<QueryState<T>>

  /**
   * Every key's [state] in one map, in input order. Collecting it keeps each key's query but starts
   * no work. Duplicate keys count once, and an empty collection of keys emits one empty map.
   */
  fun state(keys: Collection<K>): Flow<Map<K, QueryState<T>>> = combinedByKey(keys) { state(it) }

  /**
   * Every key's [stateAutoFetch] in one map, in input order. Collecting this may fetch. Duplicate
   * keys count once, and an empty collection of keys emits one empty map.
   */
  fun stateAutoFetch(keys: Collection<K>): Flow<Map<K, QueryState<T>>> =
    combinedByKey(keys) { stateAutoFetch(it) }

  /** [key]'s [DataQuery.data]. Collecting it keeps the key's query but starts no work. */
  fun data(key: K): Flow<Fetched<T>?>

  /**
   * Every key's [data] in one map. Collecting it keeps each key's query but starts no work.
   * Duplicate keys count once, and an empty collection of keys emits one empty map.
   */
  fun data(keys: Collection<K>): Flow<Map<K, Fetched<T>?>> = combinedByKey(keys) { data(it) }

  /** [key]'s [DataQuery.dataAutoFetch]. Collecting this may fetch. */
  fun dataAutoFetch(key: K): Flow<Fetched<T>?> =
    stateAutoFetch(key).map { it.fetched }.distinctUntilChanged(::sameFetched)

  /**
   * Every key's [dataAutoFetch] in one map, collected in parallel so stale keys fetch at the same
   * time. Duplicate keys count once, and an empty collection of keys emits one empty map.
   */
  fun dataAutoFetch(keys: Collection<K>): Flow<Map<K, Fetched<T>?>> =
    combinedByKey(keys) { dataAutoFetch(it) }

  /** [key]'s [DataQuery.status]. Collecting it keeps the key's query but starts no fetch. */
  fun status(key: K): Flow<FetchStatus>

  /** [FetchStatus.Failed] if any key failed, else [FetchStatus.Fetching] if any is fetching. */
  fun status(keys: Collection<K>): Flow<FetchStatus> {
    val distinct = keys.distinct()
    if (distinct.isEmpty()) {
      return flowOf(FetchStatus.Idle)
    }
    return combine(distinct.map { status(it) }) { statuses ->
        statuses.firstOrNull { it is FetchStatus.Failed }
          ?: statuses.firstOrNull { it is FetchStatus.Fetching }
          ?: FetchStatus.Idle
      }
      .distinctUntilChanged()
  }

  /**
   * [DataQuery.requestFetch] for [key]. An unforced request suits work that needs a key's data
   * fresh without collecting it, like a sync.
   */
  @IgnorableReturnValue fun requestFetch(key: K, force: Boolean): Operation

  /**
   * [requestFetch] for every key. The handle settles once every request has, and fails if any
   * failed.
   */
  @IgnorableReturnValue
  fun requestFetch(keys: Collection<K>, force: Boolean): Operation =
    Operation.all(keys.distinct().map { requestFetch(it, force) })

  /**
   * [key]'s [DataQuery.invalidate]. The mark lives in the store, so it holds even though nothing is
   * collecting the key.
   */
  @IgnorableReturnValue fun invalidate(key: K): Operation

  /**
   * [DataQuery.save] on [key]'s query, which stays built until the save settles. [admission]
   * applies among [key]'s saves, so a reject key on one key never rejects another key's save.
   * `maxFetches` doesn't limit saves. Each key's `afterSave` calls run in their own order, so two
   * keys never wait for each other.
   */
  @IgnorableReturnValue
  fun save(
    key: K,
    admission: NonJoiningAdmission = Admission.Queue,
    afterSave: (suspend () -> Unit)? = null,
    write: suspend SaveScope<T>.() -> T,
  ): Operation

  /** Marks every key's stored data stale without fetching. */
  @IgnorableReturnValue
  fun invalidate(keys: Collection<K>): Operation =
    Operation.all(keys.distinct().map { invalidate(it) })

  /**
   * Marks the data of every key stale without fetching, including keys this set can't list.
   *
   * For keys in use now, with a collector or with work queued or running, the set invalidates their
   * queries, as [invalidate] does. For every other key, it records the time of the call, and a
   * value fetched at or before that time counts as stale.
   *
   * A fetch in flight now has an earlier fetch time, so its result counts as stale too. So does the
   * answer of a change that an optimistic store set hasn't committed yet, when that set is the
   * store given to [DataScope.keyed].
   *
   * The set keeps that time in memory for the rest of the process. If your store outlives the
   * process and those keys must be stale after a restart, mark the rows in the store too, for
   * example by setting their invalidated flag. The handle settles once the keys in use are marked.
   */
  @IgnorableReturnValue fun invalidateAll(): Operation

  /**
   * [requestFetch] for every key in use now, with a collector or with work queued or running. The
   * handle settles once every request has, and fails if any failed.
   */
  @IgnorableReturnValue fun requestFetchAll(force: Boolean): Operation
}

/**
 * One map of every distinct key's latest value from [flowFor]. An empty collection of keys emits
 * one empty map.
 */
private inline fun <K : Any, reified S> combinedByKey(
  keys: Collection<K>,
  flowFor: (K) -> Flow<S>,
): Flow<Map<K, S>> {
  val distinct = keys.distinct()
  if (distinct.isEmpty()) {
    return flowOf(emptyMap())
  }
  return combine(distinct.map { flowFor(it) }) { values ->
    distinct.indices.associate { i -> distinct[i] to values[i] }
  }
}

/** [KeyedDataQueries.requestFetch] for [key] with `force = true`: fetches now. */
@IgnorableReturnValue
fun <K : Any, T> KeyedDataQueries<K, T>.refresh(key: K): Operation = requestFetch(key, force = true)

/** [KeyedDataQueries.requestFetch] for [key] with `force = false`: fetches only if stale. */
@IgnorableReturnValue
fun <K : Any, T> KeyedDataQueries<K, T>.fetchIfStale(key: K): Operation =
  requestFetch(key, force = false)

/**
 * [KeyedDataQueries.invalidate] for [key], then a forced [KeyedDataQueries.requestFetch]. The
 * handle follows the fetch. A later call for [key] stops this call's fetch, and this call's handle
 * then follows the later call's fetch.
 */
@IgnorableReturnValue
fun <K : Any, T> KeyedDataQueries<K, T>.invalidateAndRefresh(key: K): Operation {
  invalidate(key)
  return refresh(key)
}

/** [refresh] for every key. The handle settles once every request has, and fails if any failed. */
@IgnorableReturnValue
fun <K : Any, T> KeyedDataQueries<K, T>.refresh(keys: Collection<K>): Operation =
  requestFetch(keys, force = true)

/** [fetchIfStale] for every key. The handle settles once every request has. */
@IgnorableReturnValue
fun <K : Any, T> KeyedDataQueries<K, T>.fetchIfStale(keys: Collection<K>): Operation =
  requestFetch(keys, force = false)

/** Invalidate and refresh each distinct key, following the fetches in input order. */
@IgnorableReturnValue
fun <K : Any, T> KeyedDataQueries<K, T>.invalidateAndRefresh(keys: Collection<K>): Operation =
  Operation.all(keys.distinct().map { invalidateAndRefresh(it) })

/** Force a fetch for each key currently in use. */
@IgnorableReturnValue
fun <K : Any, T> KeyedDataQueries<K, T>.refreshAll(): Operation = requestFetchAll(true)

/** Check freshness for each key currently in use. */
@IgnorableReturnValue
fun <K : Any, T> KeyedDataQueries<K, T>.fetchAllIfStale(): Operation = requestFetchAll(false)
