// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.testing

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.isTrue
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertFails
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Races that are wrong on purpose, to check that [raceTest] fails each of them. A race test only
 * means something if a throw anywhere in the race reaches the test. One race here is right and has
 * to pass, since a harness that fails a correct race is as wrong.
 */
class FailingRaceTest {
  @Test
  fun `a race fails when an actor throws and the property never reads it`() {
    val failure = assertFails {
      raceTest {
        val _ = actor { error("thrown by an actor") }
        after {}
      }
    }

    assertThat(failure.messages()).contains("thrown by an actor")
  }

  @Test
  fun `a race fails when an actor throws as the race ends`() {
    val failure = assertFails {
      raceTest {
        val never = CompletableDeferred<Unit>()
        val _ = actor {
          try {
            never.await()
          } finally {
            error("thrown by an actor's cleanup")
          }
        }
        after {}
      }
    }

    assertThat(failure.messages()).contains("thrown by an actor's cleanup")
  }

  @Test
  fun `a race passes when its end cancels what an actor waits for`() = raceTest {
    // A child of the race's scope from before the actor, so the race's cancel reaches it first and
    // the actor can hear of it while its own job is still active
    val pending = CompletableDeferred<Unit>(parent = scope.coroutineContext[Job])
    val _ = actor { pending.await() }
    after {}
  }

  @Test
  fun `a race fails when an actor is cancelled before the race ends`() {
    val failure = assertFails {
      raceTest {
        val _ = actor {
          currentCoroutineContext().cancel(CancellationException("cancelled by the actor"))
          awaitCancellation()
        }
        after {}
      }
    }

    assertThat(failure.messages()).contains("cancelled by the actor")
  }

  @Test
  fun `a race fails when an actor cancels itself and still returns`() {
    val failure = assertFails {
      raceTest {
        val _ = actor { currentCoroutineContext().cancel() }
        after {}
      }
    }

    assertThat(failure.messages()).contains("was cancelled before the race ended")
  }

  @Test
  fun `a round fails when its property gets an actor to throw a cancellation`() {
    // One round at a time, so each of them has to fail. The actor wakes on another thread, and the
    // race has to let it throw before the race begins its own cancel.
    repeat(100) {
      val failure = assertFails {
        raceRounds(rounds = 1) {
          val pending = CompletableDeferred<Unit>()
          val _ = actor { pending.await() }
          after { pending.cancel(CancellationException("cancelled by the property")) }
        }
      }

      assertThat(failure.messages()).contains("cancelled by the property")
    }
  }

  @Test
  fun `a race fails when work an actor started throws`() {
    val failure = assertFails {
      raceTest {
        val _ = actor {
          val _ = scope.launch { error("thrown by work an actor started") }
        }
        after {}
      }
    }

    assertThat(failure.messages()).contains("thrown by work an actor started")
  }

  @Test
  fun `a race fails when work of its scope outlives the cancel`() {
    val failure = assertFails {
      raceTest {
        val never = CompletableDeferred<Unit>()
        val _ = actor {
          val _ = scope.launch { withContext(NonCancellable) { never.await() } }
        }
        after {}
      }
    }

    assertThat(failure.messages()).contains("still there after the race cancelled it")
  }

  @Test
  fun `a race reports every failure that no coroutine caught`() {
    val failure = assertFails {
      raceTest {
        val _ = actor {
          val _ = scope.launch { error("first uncaught failure") }
          val _ = scope.launch { error("second uncaught failure") }
        }
        after {}
      }
    }

    val messages = failure.messages()
    assertThat(messages).contains("first uncaught failure")
    assertThat(messages).contains("second uncaught failure")
  }

  @Test
  fun `a race reports its failures when the property throws one that no coroutine caught`() {
    val thrownTwice = IllegalStateException("thrown twice")
    val failure = assertFails {
      raceTest {
        val _ = actor {
          val first = scope.launch { error("first uncaught failure") }
          first.join()
          val second = scope.launch { throw thrownTwice }
          second.join()
        }
        after { throw thrownTwice }
      }
    }

    val messages = failure.messages()
    assertThat(messages).contains("thrown twice")
    assertThat(messages).contains("first uncaught failure")
  }

  @Test
  fun `a race fails when an actor never starts`() {
    val failure = assertFails {
      raceTest {
        scope.cancel()
        val _ = actor {}
        after {}
      }
    }

    assertThat(failure.messages()).contains("never started")
  }

  @Test
  fun `a race fails when it has no actor`() {
    val failure = assertFails { raceTest { after {} } }

    assertThat(failure.messages()).contains("A race needs an actor")
  }

  @Test
  fun `a race fails when its property adds an actor`() {
    val failure = assertFails {
      raceTest {
        val _ = actor {}
        after {
          val _ = actor { error("never run") }
        }
      }
    }

    assertThat(failure.messages()).contains("before the race starts")
  }

  @Test
  fun `a race reports two failures that are equal`() {
    val failure = assertFails {
      raceTest {
        val _ = actor { throw EqualFailure(1) }
        val _ = actor { throw EqualFailure(1) }
        after { error("thrown by the property") }
      }
    }

    val reported = failure.messages().split("equal failure 1").size - 1
    assertThat(reported).isEqualTo(2)
  }

  @Test
  fun `a race keeps the property's failure first when an actor throws too`() {
    val failure = assertFails {
      raceTest {
        val _ = actor { error("thrown by an actor") }
        after { error("thrown by the property") }
      }
    }

    val messages = failure.messages()
    assertThat(messages).contains("thrown by the property")
    assertThat(messages).contains("thrown by an actor")
    assertThat(messages.indexOf("thrown by the property") < messages.indexOf("thrown by an actor"))
      .isTrue()
  }
}

/** Two of these with one code are equal, like any data class. */
private data class EqualFailure(val code: Int) : Exception("equal failure $code")

/**
 * Every message of a failure, its causes and what each of those suppressed, outermost first. The
 * rounds wrap a failure with the round's number and Lincheck wraps it with the schedule, so the
 * race's own failure sits somewhere inside.
 */
internal fun Throwable.messages(): String = buildString {
  var current: Throwable? = this@messages
  while (current != null) {
    appendLine(current.message)
    current.suppressedExceptions.forEach { appendLine(it.messages()) }
    current = current.cause
  }
}
