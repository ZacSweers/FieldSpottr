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
 * Register the sender when you create the scope. A repository can attach later with
 * `data.optimisticStore(FavoritesOutboxKey, ...)` as shown in [DataScope.optimisticStore].
 *
 * ```kotlin
 * @Serializable data class FavoriteChange(val group: String, val on: Boolean)
 *
 * internal val FavoritesOutboxKey = OutboxKey<FavoriteChange>("favorites")
 *
 * fun favoritesSender(api: FavoritesApi): OutboxSender<*> =
 *   FavoritesOutboxKey.sender { change, id ->
 *     api.setFavorite(change.group, change.on, idempotencyKey = id.value)
 *   }
 *
 * val data = factory.create(ownerScope, setOf(favoritesSender(api)))
 * ```
 *
 * Use one active sender per name. Keep [name] and the serialized form of queued changes stable
 * across releases. A rename strands old entries unless the store migrates them.
 *
 * @property serializer encodes each payload for storage.
 */
sealed class OutboxKey<E, out R>
private constructor(val name: String, val serializer: KSerializer<E>) {
  /** Encodes the server's answers, or null for a plain key, whose sends answer with nothing. */
  internal open val replySerializer: KSerializer<out R>?
    get() = null

  override fun toString(): String = "OutboxKey($name)"

  /**
   * An outbox key whose server answers each send with nothing. Build one with `OutboxKey(name)` and
   * its sender with [sender].
   */
  class Plain<E> internal constructor(name: String, serializer: KSerializer<E>) :
    OutboxKey<E, Nothing>(name, serializer) {
    /**
     * A sender for a server that answers each send with nothing. Delivery succeeds when [send]
     * returns. An optimistic store then applies the change to its base.
     *
     * ```kotlin
     * fun notesSender(api: NotesApi): OutboxSender<*> =
     *   NotesOutboxKey.sender { change, id -> api.save(change, idempotencyKey = id.value) }
     * ```
     *
     * @param store keeps the rows in place of the factory's store set, like rows in an app table.
     *   Nothing claims such a store across data scopes, so give each data scope its own.
     * @param retry decides whether a failed send retries and when. Null uses the factory's policy.
     * @param onFailure hears the drain's failures, as [OutboxSender] describes. Null uses the
     *   factory's handler. The handle has a handler of its own.
     * @param send delivers one payload with its entry's id. The id stays the same across attempts
     *   and restarts, so pass it to the server as the idempotency key.
     */
    fun sender(
      store: OutboxStore<E>? = null,
      retry: RetryPolicy? = null,
      onFailure: ((Throwable) -> Unit)? = null,
      send: suspend (payload: E, id: EntryId) -> Unit,
    ): OutboxSender<E> =
      OutboxSender(
        key = this,
        deliver = { payload, id ->
          send(payload, id)
          Delivery.Acknowledged
        },
        store = store,
        retry = retry,
        onFailure = onFailure,
      )
  }

  /**
   * An outbox key whose server can answer each send with a replacement value of type [R]. Build one
   * with [OutboxKey.replying] and its sender with [sender] or [deliveringSender].
   */
  class Replying<E, R>
  internal constructor(
    name: String,
    serializer: KSerializer<E>,
    internal override val replySerializer: KSerializer<R>,
  ) : OutboxKey<E, R>(name, serializer) {
    /**
     * A sender for a server that answers each send with the value it now holds. An optimistic store
     * replaces its base value with that answer as fresh data. Use it for a change that can't be
     * applied twice safely, like a counter's increment, or for an answer with fields the client
     * can't compute.
     *
     * ```kotlin
     * internal val CounterOutboxKey = OutboxKey.replying<CounterChange, Int>("counter")
     *
     * fun counterSender(api: CounterApi): OutboxSender<*> =
     *   CounterOutboxKey.sender { change, id ->
     *     api.add(change.by, idempotencyKey = id.value)
     *   }
     * ```
     *
     * [store], [retry] and [onFailure] work as in [Plain.sender].
     */
    fun sender(
      store: OutboxStore<E>? = null,
      retry: RetryPolicy? = null,
      onFailure: ((Throwable) -> Unit)? = null,
      send: suspend (payload: E, id: EntryId) -> R,
    ): OutboxSender<E> =
      OutboxSender(
        key = this,
        deliver = { payload, id -> Delivery.Replaced(send(payload, id)) },
        store = store,
        retry = retry,
        onFailure = onFailure,
      )

    /**
     * A sender for a server that answers some sends with nothing and others with a value. Return
     * [Delivery.Acknowledged] from [deliver] to have an optimistic store apply the change to its
     * base value, or [Delivery.Replaced] to replace the base value with the server's. Use [sender]
     * when every send returns a replacement value.
     *
     * ```kotlin
     * fun draftsSender(api: DraftsApi): OutboxSender<*> =
     *   DraftsOutboxKey.deliveringSender { change, id ->
     *     when (val saved = api.save(change, idempotencyKey = id.value)) {
     *       null -> Delivery.Acknowledged
     *       else -> Delivery.Replaced(saved)
     *     }
     *   }
     * ```
     *
     * [store], [retry] and [onFailure] work as in [Plain.sender].
     */
    fun deliveringSender(
      store: OutboxStore<E>? = null,
      retry: RetryPolicy? = null,
      onFailure: ((Throwable) -> Unit)? = null,
      deliver: suspend (payload: E, id: EntryId) -> Delivery<R>,
    ): OutboxSender<E> = OutboxSender(this, deliver, store, retry, onFailure)
  }

  companion object {
    /**
     * A key for the outbox called [name], whose server can answer a send with a value of type [R],
     * like the count a counter holds after an increment. Build its sender with
     * [OutboxKey.Replying.sender] or [OutboxKey.Replying.deliveringSender]. An optimistic store
     * over it needs a value type of [R].
     *
     * An entry sent while no handle can commit it keeps the answer until a handle attaches. A
     * sender over the factory's [OutboxStores] encodes it with [OutboxStores.replyCodec]. A sender
     * with a store of its own encodes it as JSON.
     *
     * ```kotlin
     * internal val CounterOutboxKey = OutboxKey.replying<CounterChange, Int>("counter")
     * ```
     */
    inline fun <reified E, reified R> replying(name: String): Replying<E, R> =
      replying(name, serializer<E>(), serializer<R>())

    /** [replying] with explicit serializers, for types without a reified serializer. */
    fun <E, R> replying(
      name: String,
      serializer: KSerializer<E>,
      replySerializer: KSerializer<R>,
    ): Replying<E, R> = Replying(name, serializer, replySerializer)
  }
}

/**
 * A key for the outbox called [name], whose server answers each send with nothing. Build its sender
 * with [OutboxKey.Plain.sender].
 *
 * ```kotlin
 * internal val NotesOutboxKey = OutboxKey<NoteChange>("notes")
 * ```
 */
inline fun <reified E> OutboxKey(name: String): OutboxKey.Plain<E> =
  OutboxKey(name, serializer<E>())

/** [OutboxKey] with an explicit [serializer], for a payload type without a reified serializer. */
fun <E> OutboxKey(name: String, serializer: KSerializer<E>): OutboxKey.Plain<E> =
  OutboxKey.Plain(name, serializer)
