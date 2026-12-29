// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

/**
 * Marks what stays safe only when you use it as the core intends. What it means depends on where
 * you meet it:
 * - On an interface, like [DataQuery] or [Operation], only the core should implement it. The core's
 *   builders hold ordering and cancellation rules that a hand-written version can break and still
 *   compile. So implement one only where you don't need those rules, like a fake in a test.
 * - On [Ordering.Concurrent], the command gives up the runner's ordering.
 * - On [OutboxOrdering.Concurrent], the entry gives up the outbox's ordering.
 * - On `ActionRunner(...)` and `ConflatedActionRunner(...)`, the runner lives outside any data
 *   scope, so its failures skip the data scope's handler.
 */
@RequiresOptIn @Retention(AnnotationRetention.BINARY) annotation class DelicateDataLayerApi
