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
import dev.zacsweers.fieldspottr.data.core.Outbox
import dev.zacsweers.fieldspottr.data.core.OutboxKey
import dev.zacsweers.fieldspottr.data.core.OutboxStores
import dev.zacsweers.fieldspottr.data.core.UnreadableEntryException
import dev.zacsweers.fieldspottr.data.core.enqueue
import dev.zacsweers.fieldspottr.data.core.sender
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.StringFormat
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.modules.SerializersModule

/** A payload class whose field `on` was called `enabled` before. */
@Serializable data class Change(val group: String, val on: Boolean)

/** A [Change] as the version before the rename stored it, which no longer decodes. */
const val OLD_CHANGE = """{"group":"a","enabled":true}"""

/** The outbox called `changes`, whose stored rows hold [Change]s. */
val ChangesOutboxKey = OutboxKey<Change>("changes")

/**
 * Checks an outbox called `changes` over [stores], which hold row [old] on key `k` in a format the
 * outbox cannot decode. Rows enqueued after it, on its key and on another, send. The full list
 * leaves it out. The failure handler hears about it once. [Outbox.operation], [Outbox.retry] and
 * [Outbox.discard] treat it as a row that does not exist.
 */
suspend fun TestScope.assertUnreadableRowIsHandled(stores: OutboxStores, old: EntryId) {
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

/**
 * Checks that [stores] returns the same store for a name opened again with a new serializer object
 * of the same type, and throws for a serializer of another type.
 */
fun assertOneTypePerName(stores: OutboxStores) {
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

/** JSON behind a prefix, so a test can tell which format encoded a stored payload. */
object TaggedFormat : StringFormat {
  private const val TAG = "tagged:"

  override val serializersModule: SerializersModule = Json.serializersModule

  override fun <T> encodeToString(serializer: SerializationStrategy<T>, value: T): String =
    TAG + Json.encodeToString(serializer, value)

  override fun <T> decodeFromString(deserializer: DeserializationStrategy<T>, string: String): T =
    Json.decodeFromString(deserializer, string.removePrefix(TAG))
}
