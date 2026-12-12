// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.impl

import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * A state derived on demand, so its handle needs no scope. [current] reads it, and [changes] emits
 * it. It keeps no job and no copy of the value.
 */
@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
internal class DerivedState<T>(
  private val current: () -> T,
  private val changes: Flow<T>,
) : StateFlow<T> {
  override val value: T
    get() = current()

  override val replayCache: List<T>
    get() = listOf(value)

  override suspend fun collect(collector: FlowCollector<T>): Nothing {
    changes.distinctUntilChanged().collect(collector)
    // Some sources complete after a terminal state. StateFlow collectors stay subscribed.
    awaitCancellation()
  }
}
