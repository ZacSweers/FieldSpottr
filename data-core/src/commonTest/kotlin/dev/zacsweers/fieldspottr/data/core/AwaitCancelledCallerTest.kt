// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import dev.zacsweers.fieldspottr.data.core.testing.awaitFailed
import dev.zacsweers.fieldspottr.data.core.testing.awaitSucceeded
import dev.zacsweers.fieldspottr.data.core.testing.testDataScope
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/**
 * A caller whose coroutine is cancelled gets a [CancellationException] from [Operation.await], also
 * when the work already settled, like a screen that closed after its delete finished. A caller that
 * is still active gets the outcome.
 */
class AwaitCancelledCallerTest {
  @Test
  fun `a cancelled caller of a settled command gets a cancellation`() = runTest {
    val runner = testDataScope().newActionRunner()
    val handle = runner.run {}
    handle.awaitSucceeded()

    assertCancelled(awaitFromCancelledCaller(handle))
    assertThat(handle.await()).isEqualTo(OperationState.Succeeded)
  }

  @Test
  fun `a cancelled caller of a settled cancellable command gets a cancellation`() = runTest {
    val runner = testDataScope().newActionRunner()
    val handle = runner.runCancellable {}
    handle.awaitSucceeded()

    assertCancelled(awaitFromCancelledCaller(handle))
    assertThat(handle.await()).isEqualTo(OperationState.Succeeded)
  }

  @Test
  fun `a cancelled caller of a failed command gets a cancellation`() = runTest {
    val data = testDataScope()
    val handle = data.newActionRunner().run { throw IllegalStateException("boom") }
    handle.awaitFailed<IllegalStateException>()
    data.actionFailures.take()

    assertCancelled(awaitFromCancelledCaller(handle))
    assertThat(handle.await()).isInstanceOf<OperationState.Failed>()
  }

  @Test
  fun `a cancelled caller of all over settled commands gets a cancellation`() = runTest {
    val runner = testDataScope().newActionRunner()
    val handle = Operation.all(runner.run {}, runner.run {})
    handle.awaitSucceeded()

    assertCancelled(awaitFromCancelledCaller(handle))
    assertThat(handle.await()).isEqualTo(OperationState.Succeeded)
  }

  @Test
  fun `a cancelled caller of a settled fetch gets a cancellation`() = runTest {
    val query = testDataScope().query(QueryStore.inMemory(), Freshness.staleAfter(1.hours)) { "a" }
    val fetch = query.refresh()
    fetch.awaitSucceeded()

    assertCancelled(awaitFromCancelledCaller(fetch))
    assertThat(fetch.await()).isEqualTo(OperationState.Succeeded)
  }

  @Test
  fun `a cancelled caller of a replaced fetch gets a cancellation`() = runTest {
    val query = testDataScope().query(QueryStore.inMemory(), Freshness.staleAfter(1.hours)) { "a" }
    val first = query.invalidateAndRefresh()
    // Replaces the first fetch before it starts, so the first handle follows this one
    query.invalidateAndRefresh().awaitSucceeded()

    assertCancelled(awaitFromCancelledCaller(first))
    assertThat(first.await()).isEqualTo(OperationState.Succeeded)
  }

  @Test
  fun `a cancelled caller of an already settled handle gets a cancellation`() = runTest {
    assertCancelled(awaitFromCancelledCaller(Operation.succeeded))
    assertThat(Operation.succeeded.await()).isEqualTo(OperationState.Succeeded)
  }

  /** What [Operation.await] gives a caller whose coroutine was cancelled before the call. */
  private suspend fun TestScope.awaitFromCancelledCaller(
    handle: Operation
  ): Result<OperationState.Terminal> {
    var outcome: Result<OperationState.Terminal>? = null
    launch {
      cancel()
      outcome = runCatching { handle.await() }
    }
      .join()
    return checkNotNull(outcome)
  }

  private fun assertCancelled(outcome: Result<OperationState.Terminal>) {
    assertThat(outcome.exceptionOrNull()).isNotNull().isInstanceOf<CancellationException>()
  }
}
