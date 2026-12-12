// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer

/**
 * Identifies a stored queue and its payload [E]. Use `OutboxKey<Change>("changes")` for
 * acknowledgements or [replying] for a typed replacement [R]. Use the same key when registering the
 * sender and creating the handle. A plain key uses `Nothing` and works with any base value.
 *
 * Keep [name] stable across releases. A rename strands old entries unless the store migrates them.
 * Use one active sender per name and preserve the serialized form of queued changes.
 *
 * @property serializer encodes each payload for storage.
 */
class OutboxKey<E, R>
@PublishedApi
internal constructor(
  val name: String,
  val serializer: KSerializer<E>,
  /** Encodes the server's answers, or null for a plain key, whose sends answer with nothing. */
  @PublishedApi internal val replySerializer: KSerializer<R>?,
) {
  override fun toString(): String = "OutboxKey($name)"

  companion object
}

/**
 * A key for the outbox called [name], whose server answers each send with nothing. Its sender is
 * built with [sender].
 *
 * ```
 * internal val NotesOutboxKey = OutboxKey<NoteChange>("notes")
 * ```
 */
inline fun <reified E> OutboxKey(name: String): OutboxKey<E, Nothing> =
  OutboxKey(name, serializer<E>())

/** [OutboxKey] with an explicit [serializer], for a payload type without a reified serializer. */
fun <E> OutboxKey(name: String, serializer: KSerializer<E>): OutboxKey<E, Nothing> =
  OutboxKey(name, serializer, replySerializer = null)

/**
 * A key for the outbox called [name], whose server can answer a send with a value of type [R], like
 * the count a counter holds after an increment. Its sender is built with [exchangingSender] or
 * [deliveringSender], and an optimistic store over it needs a value type of [R].
 *
 * An entry sent while no handle can commit it keeps the answer until a handle attaches. A sender
 * over the factory's [OutboxStores] encodes it with [OutboxStores.replyCodec]. A sender with a
 * store of its own encodes it as JSON.
 *
 * ```
 * internal val CounterOutboxKey = OutboxKey.replying<CounterChange, Int>("counter")
 * ```
 */
inline fun <reified E, reified R> OutboxKey.Companion.replying(name: String): OutboxKey<E, R> =
  replying(name, serializer<E>(), serializer<R>())

/** [replying] with explicit serializers, for types without a reified serializer. */
fun <E, R> OutboxKey.Companion.replying(
  name: String,
  serializer: KSerializer<E>,
  replySerializer: KSerializer<R>,
): OutboxKey<E, R> = OutboxKey(name, serializer, replySerializer)
