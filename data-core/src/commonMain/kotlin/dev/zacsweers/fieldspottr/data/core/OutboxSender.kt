// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

/**
 * The server's answer to one send, from [OutboxKey.Replying.deliveringSender].
 * [OutboxKey.Plain.sender] and [OutboxKey.Replying.sender] build it automatically, so only a sender
 * that mixes both outcomes needs this type.
 */
sealed interface Delivery<out T> {
  /** Nothing. The change is applied to the truth with `apply`. */
  data object Acknowledged : Delivery<Nothing>

  /** The value the server holds now. It replaces the truth as fresh data. */
  data class Replaced<out T>(val value: T) : Delivery<T>
}

/**
 * Delivers entries for [key]. Register senders in [DataScope.Factory.create] to drain persisted
 * work before repositories attach. Each sender needs a distinct outbox name. Local commit or revert
 * can wait for a handle to attach.
 *
 * Build one with [OutboxKey.Plain.sender] for acknowledgements, [OutboxKey.Replying.sender] for a
 * full replacement, or [OutboxKey.Replying.deliveringSender] when the server supports both. Move
 * blocking work to an I/O dispatcher. Throw [PermanentFailure] to end delivery for an unrecoverable
 * rejection.
 */
class OutboxSender<E>
internal constructor(
  /** The outbox this sender drains. */
  val key: OutboxKey<E, *>,
  /** Sends one payload with its entry's id and returns the server's answer. */
  internal val deliver: suspend (payload: E, id: EntryId) -> Delivery<*>,
  /** The rows, or null to open them from the factory's [OutboxStores] by [OutboxKey.name]. */
  internal val store: OutboxStore<E>?,
  /** Decides whether a failed send retries and when, or null for the factory's policy. */
  internal val retry: RetryPolicy?,
  /**
   * Hears the drain's failures: the failure that ends an entry for good, once per entry, entries
   * that cannot be decoded, store errors in the drain and a retry policy that throws. A send that
   * fails and will retry is not reported. Null uses the factory's handler.
   */
  internal val onFailure: ((Throwable) -> Unit)?,
) {
  override fun toString(): String = "OutboxSender(${key.name})"
}
