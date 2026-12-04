// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import dev.zacsweers.fieldspottr.data.core.testing.RecordingEventListeners
import dev.zacsweers.fieldspottr.data.core.testing.assertCancelled
import dev.zacsweers.fieldspottr.data.core.testing.assertSucceeded
import dev.zacsweers.fieldspottr.data.core.testing.testDataScope
import dev.zacsweers.fieldspottr.data.core.testing.testDataScopeFactory
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** What an [ActionListener] hears from a runner's commands. */
class ActionListenerTest {
  private val listeners = RecordingEventListeners()

  private fun TestScope.runner(): ActionRunner =
    testDataScope().newActionRunner(listener = listeners.runner("sync"))

  @Test
  fun `a command reports its queue and start and end with the caller's handle`() = runTest {
    val actions = runner()

    val handle = actions.run {}
    // Reported inside the call
    assertThat(listeners.of("runner sync")).containsExactly("queued")
    runCurrent()

    handle.assertSucceeded()
    assertThat(listeners.of("runner sync")).containsExactly("queued", "start", "end Succeeded")
    assertThat(listeners.all.map { it.operation }.distinct()).containsExactly(handle)
  }

  @Test
  fun `a command replaced before its turn ends cancelled with no start`() = runTest {
    val actions = runner()
    val release = CompletableDeferred<Unit>()
    val saving = Ordering.Keyed("draft", OnPrevious.Supersede)

    val running = actions.run(saving) { release.await() }
    runCurrent()
    val replaced = actions.run(saving) {}
    actions.run(saving) {}
    release.complete(Unit)
    runCurrent()

    assertThat(listeners.all.filter { it.operation === replaced }.map { it.event })
      .containsExactly("queued", "end Cancelled")
    assertThat(listeners.all.filter { it.operation === running }.map { it.event })
      .containsExactly("queued", "start", "end Succeeded")
  }

  @Test
  fun `a call that joins or is rejected adds no command`() = runTest {
    val actions = runner()
    val release = CompletableDeferred<Unit>()

    val first = actions.run(Ordering.Keyed("k"), Admission.Join("load")) { release.await() }
    val joined = actions.run(Ordering.Keyed("k"), Admission.Join("load")) {}
    val held = actions.run(admission = Admission.Reject("save")) { release.await() }
    val rejected = actions.run(admission = Admission.Reject("save")) {}
    release.complete(Unit)
    runCurrent()

    assertThat(joined).isEqualTo(first)
    assertThat(rejected.state.value).isInstanceOf<OperationState.Failed>()
    assertThat(listeners.all.map { it.operation }.distinct()).containsExactly(first, held)
  }

  @Test
  fun `a conflated runner from a data scope reports to the listener it was built with`() = runTest {
    testDataScope().newConflatedActionRunner(listeners.runner("search")).run {}
    runCurrent()

    assertThat(listeners.of("runner search")).containsExactly("queued", "start", "end Succeeded")
  }

  @OptIn(DelicateDataLayerApi::class)
  @Test
  fun `a conflated runner built over a scope cancels the command before it and reports both`() =
    runTest {
      val searches = ConflatedActionRunner(backgroundScope, listeners.runner("search"))

      val first = searches.run { awaitCancellation() }
      runCurrent()
      val second = searches.run {}
      runCurrent()

      first.assertCancelled()
      second.assertSucceeded()
      assertThat(listeners.all.filter { it.operation === first }.map { it.event })
        .containsExactly("queued", "start", "end Cancelled")
      assertThat(listeners.all.filter { it.operation === second }.map { it.event })
        .containsExactly("queued", "start", "end Succeeded")
    }

  @Test
  fun `a listener that throws never breaks the command and the throw is handed off`() = runTest {
    val handled = mutableListOf<Throwable>()
    val owner =
      CoroutineScope(
        backgroundScope.coroutineContext +
          SupervisorJob(backgroundScope.coroutineContext.job) +
          CoroutineExceptionHandler { _, t -> handled += t }
      )
    val ended = mutableListOf<OperationState.Terminal>()
    val throwing =
      object : ActionListener {
        override fun commandQueued(operation: Operation) {
          throw IllegalStateException("queued")
        }

        override fun commandEnd(operation: Operation, state: OperationState.Terminal) {
          ended += state
        }
      }
    val actions = testDataScopeFactory().create(owner).newActionRunner(listener = throwing)

    val handle = actions.run {}
    runCurrent()

    handle.assertSucceeded()
    assertThat(ended).containsExactly(OperationState.Succeeded)
    assertThat(handled.map { it.message }).containsExactly("queued")
  }
}
