// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

/**
 * A query with a shared optimistic store. Use [save] for one request returning the complete value,
 * or [mutate] to show a serializable change immediately and queue it for delivery. [pending] lists
 * stored changes that still need acknowledgement.
 *
 * A save's [Admission.Reject] key and a mutation's `rejectKey` never interact. The first lives in
 * memory on the query's runner, and the second is stored with the entry.
 */
@SubclassOptInRequired(DelicateDataLayerApi::class)
interface OptimisticDataQuery<T, M> : DataQuery<T>, Mutations<M>

/** One optimistic query per key. [pendingCount] counts unacknowledged entries across all keys. */
@SubclassOptInRequired(DelicateDataLayerApi::class)
interface KeyedOptimisticDataQueries<K : Any, T, M> : KeyedDataQueries<K, T>, KeyedMutations<K, M>

@OptIn(DelicateDataLayerApi::class)
internal class OptimisticQuery<T, M>(
  source: DataQuery<T>,
  mutations: Mutations<M>,
) : OptimisticDataQuery<T, M>, DataQuery<T> by source, Mutations<M> by mutations

@OptIn(DelicateDataLayerApi::class)
internal class KeyedOptimisticQueries<K : Any, T, M>(
  source: KeyedDataQueries<K, T>,
  mutations: KeyedMutations<K, M>,
) :
  KeyedOptimisticDataQueries<K, T, M>,
  KeyedDataQueries<K, T> by source,
  KeyedMutations<K, M> by mutations
