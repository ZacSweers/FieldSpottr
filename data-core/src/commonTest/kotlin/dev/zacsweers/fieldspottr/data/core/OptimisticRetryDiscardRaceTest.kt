// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import dev.zacsweers.fieldspottr.data.core.testing.RaceScope
import dev.zacsweers.fieldspottr.data.core.testing.TestFailures
import dev.zacsweers.fieldspottr.data.core.testing.TestSend
import dev.zacsweers.fieldspottr.data.core.testing.raceTest
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** A retry of a failed change beside a discard of it, in any order of their threads. */
@OptIn(ExperimentalCoroutinesApi::class)
class OptimisticRetryDiscardRaceTest {
  @Test
  fun `a retry beside a discard shows the change exactly when its row still sends`() =
    retryBesideDiscard(collected = true)

  @Test
  fun `a retry beside a discard with no collector shows the change exactly when its row still sends`() =
    retryBesideDiscard(collected = false)

  /**
   * The race. With [collected], a collector keeps the store's row list current. Without it the
   * store has no list, so it shows only what it knows from its own calls.
   *
   * Lincheck 4.0 can't rewrite the reader that every outbox handle starts, so the checker would try
   * no thread switch inside it. This one runs as rounds everywhere.
   */
  private fun retryBesideDiscard(collected: Boolean) =
    raceTest(modelChecked = false) {
      val failures = TestFailures()
      val send = TestSend<Add>()
      val stores = InMemoryOutboxStores()
      val truth = QueryStore.inMemory(Fetched(listOf("a"), clock.now()))
      val tags =
        DataScope.Factory(onFailure = failures, stores = stores, clock = clock)
          .create(scope, setOf(Tags.sender(send = send)))
          .optimisticStore(Tags, base = truth, apply = ::addOnce)
      if (collected) {
        val _ = scope.launch { tags.data.collect {} }
        idle()
      }
      send.failPermanently()
      val id = tags.mutate(Add("b")).id
      idle()
      val _ = failures.assertSingle<PermanentFailure>()
      failures.take()
      // A retry that wins stays in its send, so its row can't settle before the property reads it
      send.succeed()
      send.hold(Add("b"))

      val retry = actor { tags.retry(id) }
      // The discard, and what a new collector sees right after it settled
      val discard = actor {
        val outcome = tags.discard(id).await()
        outcome to tags.data.first()?.value
      }

      after {
        val (outcome, shownAfter) = discard.result
        val row = read(stores.open("tags", Add.serializer()).entry(id))
        val shown = read(tags.data)?.value
        val pending = read(tags.pending).map { it.id }
        if (outcome == OperationState.Succeeded) {
          // A retry never brings a discarded change back, not even while it finds that out
          assertThat(shownAfter).isEqualTo(listOf("a"))
          assertThat(row?.status).isEqualTo(OutboxStatus.Discarded)
          assertThat(shown).isEqualTo(listOf("a"))
          assertThat(pending).isEmpty()
          assertThat(retry.result.state.value).isEqualTo(OperationState.Cancelled)
          assertThat(send.attempts).containsExactly(Add("b"))
          failures.assertNone()
        } else {
          // The discard came after the retry's claim, so it fails and the change stays
          assertThat(outcome).isInstanceOf<OperationState.Failed>()
          val _ = failures.assertSingle<IllegalStateException>()
          assertThat(row?.status).isEqualTo(OutboxStatus.Sending)
          assertThat(shown).isEqualTo(listOf("a", "b"))
          assertThat(pending).containsExactly(id)
          assertThat(retry.result.state.value).isEqualTo(OperationState.Running)
          assertThat(send.attempts).containsExactly(Add("b"), Add("b"))

          send.release(Add("b"))
          idle()
          assertThat(retry.result.state.value).isEqualTo(OperationState.Succeeded)
          assertThat(truth.data.value?.value).isEqualTo(listOf("a", "b"))
        }
      }
    }

  /** What a new collector of [flow] sees first. */
  private fun <T> RaceScope.read(flow: Flow<T>): T {
    val seen = CompletableDeferred<T>()
    val _ = scope.launch { seen.complete(flow.first()) }
    idle()
    return seen.getCompleted()
  }

  private companion object {
    val Tags = OutboxKey<Add>("tags")
  }
}
