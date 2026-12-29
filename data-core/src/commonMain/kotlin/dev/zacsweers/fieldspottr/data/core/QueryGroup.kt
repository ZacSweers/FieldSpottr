// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import dev.zacsweers.fieldspottr.data.core.impl.RealQueryGroup

/**
 * Ties queries to the writes that edit their stored data, so a confirmed change is never counted
 * twice or lost. Build one with [DataScope.newQueryGroup], pass it as `group` to [DataScope.query]
 * or [DataScope.keyed], and run the writes with [DataScope.write].
 *
 * Here, completing a task raises the completion count of each school it belongs to. The write adds
 * that to the stored counts, so it shows at once and survives a failed refresh:
 * ```kotlin
 * private val counts = data.newQueryGroup()
 * private val tasks = data.keyed(taskPages, freshness, group = counts) { page -> api.tasks(page) }
 * private val schools =
 *   data.keyed(schoolPages, freshness, group = counts) { page -> api.schools(page) }
 *
 * fun completeTask(id: TaskId): Operation =
 *   data.write(counts) {
 *     val task = api.completeTask(id)
 *     rows.applyConfirmedTask(task)
 *   }
 * ```
 *
 * The answer of a school refresh that runs during the write may already count the completion.
 * Adding one to that count would count the task twice, and only the server knows whether the answer
 * includes it. So a fetch that overlaps a write of its group drops its answer and runs again after
 * the write:
 * ```
 * refresh  [ request ] dropped              [ request ][ store ]
 * write          [ api call ][ edit rows ]
 * ```
 *
 * - [DataScope.write] calls run one at a time, in call order. A write waits for the writes, saves
 *   and store calls ahead of it, and by default never for a fetch's request.
 * - A fetch waits for the [DataScope.write] calls made before it. So a refresh made after one never
 *   gets an answer or a failure from before it.
 * - A fetch that runs again keeps its handle and stays [FetchStatus.Fetching]. It costs one more
 *   request each time writes overlap it, however many were queued by then. A request that fails
 *   settles `Failed` at once.
 * - A [DataQuery.save] on a query of the group is a write too, since its callback can edit the
 *   stored data of another query. It runs after the [DataScope.write] calls made before it. Work
 *   called after it can still run first, since a save also waits for the earlier commands of its
 *   own query.
 *
 * A dropped answer is lost when the second request fails, like after the device went offline. A
 * first load then leaves no stored count for the write to raise. If keeping that answer matters
 * more than a quick write, pass `waitForFetches` to [DataScope.newQueryGroup]:
 * ```
 * refresh  [ request ][ store ]
 * write          waits         [ api call ][ edit rows ]
 * ```
 *
 * When its turn comes, a write or a save then waits until each request in flight has stored its
 * answer, failed or been cancelled, but no longer than `waitForFetches`. A request still running
 * when that wait ends counts as overlapped, as above, and no later write waits for it. A refresh
 * made after the write still replaces a running fetch, and the write then goes without that fetch's
 * answer.
 *
 * When a write or a save fails, the server may still hold the change. So the group marks all of its
 * queries stale, as [DataQuery.invalidate] and [KeyedDataQueries.invalidateAll] do. A write that
 * cancels itself does the same. A save that cancels itself marks nothing, and neither does a data
 * scope that ends.
 *
 * Build a group's queries once, before its first write. A failed write marks only the queries that
 * exist by then, and the group keeps every query built with it.
 *
 * A group has these limits:
 * - Work in a group can't wait for other work in the same group. Awaiting an unsettled handle of
 *   the group inside a write, a save, a fetch or a store call throws [IllegalStateException].
 *   Inside a write, a save or the store write of an answer, don't collect a query of the group
 *   until a fetch lands. That fetch waits for the work around the collection, so neither ever ends.
 * - When writes overlap a fetch 10 times in a row, the fetch fails with an error that says so. A
 *   fetch that starts a write of its own group in each run can end this way.
 * - A query over an [OptimisticQueryStore] can't join a group. Its outbox stores answers outside
 *   the group's order, so one from before a write could replace the write's edit.
 * - A group belongs to the data scope that built it. Every other data scope throws
 *   [IllegalArgumentException] for it.
 */
class QueryGroup internal constructor(internal val impl: RealQueryGroup)
