// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * A read-only projection of one or more queries. The sources retain their own caches, freshness
 * rules and write APIs. Collecting a view does not keep it alive after the collector stops.
 */
@SubclassOptInRequired(DelicateDataLayerApi::class)
interface QueryView<out S> {
  /** Observe changes without requesting a fetch. */
  val state: Flow<S>
  /** Observe changes and let each source fetch when stale. */
  val stateAutoFetch: Flow<S>

  /** Request every source, bypassing freshness when [force] is true. */
  @IgnorableReturnValue fun requestFetch(force: Boolean): Operation

  /** Mark every source stale without requesting a fetch. */
  @IgnorableReturnValue fun invalidate(): Operation
}

/** Project each state while retaining refresh and invalidation of the source. */
fun <S, R> QueryView<S>.mapState(transform: (S) -> R): QueryView<R> =
  DerivedView(
    state.map { transform(it) },
    stateAutoFetch.map { transform(it) },
    ::requestFetch,
    ::invalidate,
  )

/**
 * Combine the latest states of two independent queries after both have emitted. [transform] decides
 * how to represent partial results, errors and timestamps. The inputs can update independently.
 * Commands start on both sources and follow [Operation.all] in argument order.
 *
 * ```kotlin
 * val profile = profiles.view(userId)
 * val screen = combineQueries(profile, preferences) { person, options ->
 *   AccountScreenState(person, options)
 * }
 * val title = profile.mapState { it.value?.displayName }
 * val updates = screen.stateAutoFetch
 * fun refreshScreen() = screen.refresh()
 * ```
 *
 * Collecting `updates` checks each source independently. Refreshing the screen requests both
 * sources. Refreshing `title` requests only the selected profile.
 */
fun <A, B, R> combineQueries(
  first: QueryView<A>,
  second: QueryView<B>,
  transform: (A, B) -> R,
): QueryView<R> =
  DerivedView(
    combine(first.state, second.state) { a, b -> transform(a, b) },
    combine(first.stateAutoFetch, second.stateAutoFetch) { a, b -> transform(a, b) },
    { force -> Operation.all(first.requestFetch(force), second.requestFetch(force)) },
    { Operation.all(first.invalidate(), second.invalidate()) },
  )

/** Bind a key without acquiring or retaining its query until a collection or command starts. */
fun <K : Any, T> KeyedDataQueries<K, T>.view(key: K): QueryView<QueryState<T>> =
  DerivedView(
    state(key),
    stateAutoFetch(key),
    { force -> requestFetch(key, force) },
    { invalidate(key) },
  )

@OptIn(DelicateDataLayerApi::class)
private class DerivedView<S>(
  passive: Flow<S>,
  active: Flow<S>,
  private val request: (Boolean) -> Operation,
  private val mark: () -> Operation,
) : QueryView<S> {
  override val state = passive.distinctUntilChanged()
  override val stateAutoFetch = active.distinctUntilChanged()

  override fun requestFetch(force: Boolean) = request(force)

  override fun invalidate() = mark()
}
