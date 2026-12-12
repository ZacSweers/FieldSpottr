// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.testing

import dev.zacsweers.fieldspottr.data.core.OutboxKey
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.StringFormat
import kotlinx.serialization.json.Json
import kotlinx.serialization.modules.SerializersModule

/** A payload class whose field `on` was called `enabled` before. */
@Serializable data class Change(val group: String, val on: Boolean)

/** A [Change] as the version before the rename stored it, which no longer decodes. */
const val OLD_CHANGE = """{"group":"a","enabled":true}"""

/** The outbox called `changes`, whose stored rows hold [Change]s. */
val ChangesOutboxKey = OutboxKey<Change>("changes")

/** JSON behind a prefix, so a test can tell which format encoded a stored payload. */
object TaggedFormat : StringFormat {
  private const val TAG = "tagged:"

  override val serializersModule: SerializersModule = Json.serializersModule

  override fun <T> encodeToString(serializer: SerializationStrategy<T>, value: T): String =
    TAG + Json.encodeToString(serializer, value)

  override fun <T> decodeFromString(deserializer: DeserializationStrategy<T>, string: String): T =
    Json.decodeFromString(deserializer, string.removePrefix(TAG))
}
