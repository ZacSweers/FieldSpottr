// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.testing

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.containsExactlyInAnyOrder
import assertk.assertions.hasMessage
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import dev.zacsweers.fieldspottr.data.core.DataScope
import dev.zacsweers.fieldspottr.data.core.EntryId
import dev.zacsweers.fieldspottr.data.core.OutboxStores
import dev.zacsweers.fieldspottr.data.core.UnreadableEntryException
import dev.zacsweers.fieldspottr.data.core.enqueue
import dev.zacsweers.fieldspottr.data.core.sender
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

/**
 * The rules every [OutboxStores] set keeps. A store set implementation runs these by subclassing
 * this in a test source set, next to an [OutboxStoreContract] subclass for the stores it opens.
 */
abstract class OutboxStoresContract {
  /** A new set over empty storage. */
  protected abstract fun TestScope.newStores(): OutboxStores

  /**
   * A new set over storage that already holds one Queued row of the outbox called [outbox], with
   * [id], [key] and the encoded [payload], as an earlier version of the app left it. Null for a set
   * that keeps payloads as objects, which skips the check of a row that does not decode.
   */
  protected open suspend fun TestScope.newStoresHolding(
    outbox: String,
    id: EntryId,
    key: String,
    payload: String,
  ): OutboxStores? = null

  @Test
  fun `a name opens again for an equal payload type only`() = runTest {
    val stores = newStores()
    val first = stores.open("notes", ListSerializer(String.serializer()))

    assertSame(first, stores.open("notes", ListSerializer(String.serializer())))
    val failure =
      assertFailsWith<IllegalStateException> {
        stores.open("notes", ListSerializer(Int.serializer()))
      }
    assertContains(failure.message.orEmpty(), "notes")
    assertContains(failure.message.orEmpty(), "kotlin.String")
    assertContains(failure.message.orEmpty(), "kotlin.Int")
  }

  @Test
  fun `clearing the set empties every store it opened`() = runTest {
    val stores = newStores()
    val tags = stores.open("tags", String.serializer())
    val notes = stores.open("notes", String.serializer())
    val id = tags.insertNew("k", "a")
    notes.insertNew("k", "b")

    stores.clearAll()

    assertEquals(emptyList(), tags.entries().first())
    assertEquals(emptyList(), notes.entries().first())
    // A handle that follows the row reads it as absent, and settles Cancelled through that
    assertNull(tags.entry(id).first())
  }

  /**
   * An outbox called `changes` over a set that holds row `old` on key `k` in a format the outbox
   * cannot decode. Rows enqueued after it, on its key and on another, send. The full list leaves it
   * out. The failure handler hears about it once. An operation, retry or discard of the row treats
   * it as a row that does not exist.
   */
  @Test
  fun `a stored row that does not decode is reported once and blocks no other row`() = runTest {
    val old = EntryId("old")
    val stores =
      newStoresHolding(ChangesOutboxKey.name, old, key = "k", payload = OLD_CHANGE)
        ?: return@runTest
    val failures = TestFailures()
    val reported = CompletableDeferred<UnreadableEntryException>()
    val send = TestSend<Change>()
    val data =
      DataScope.Factory(
          onFailure = { failure ->
            failures(failure)
            if (failure is UnreadableEntryException) {
              reported.complete(failure)
            }
          },
          stores = stores,
          clock = testClock(),
        )
        .create(backgroundScope, setOf(ChangesOutboxKey.sender(send = send)))
    val outbox = data.outbox(ChangesOutboxKey, revert = send::revert)

    val sameKey = outbox.enqueue(Change("b", on = true), key = "k")
    val otherKey = outbox.enqueue(Change("c", on = false), key = "other")
    sameKey.awaitSucceeded()
    otherKey.awaitSucceeded()

    assertThat(send.sent).containsExactlyInAnyOrder(Change("b", on = true), Change("c", on = false))
    assertThat(outbox.entries.first()).isEmpty()
    val report = reported.await()
    assertThat(report.outbox).isEqualTo("changes")
    assertThat(report.id).isEqualTo(old)
    assertThat(report.cause).isNotNull().isInstanceOf<IllegalArgumentException>()

    outbox.operation(old).awaitCancelled()
    outbox.retry(old).awaitCancelled()
    assertThat(outbox.entries.first()).isEmpty()
    // Once, however many times the store read it
    failures.assertSingle<UnreadableEntryException>()
    failures.take()

    // A discard fails as for a row that does not exist, and that failure is reported too
    assertThat(outbox.discard(old).awaitFailed<IllegalStateException>()).hasMessage("$old is gone")
    assertThat(failures.take().map { it.message }).containsExactly("$old is gone")
    assertThat(send.reverted).isEmpty()
    // Only the readable rows were ever attempted
    assertThat(send.attempts).hasSize(2)
  }
}
