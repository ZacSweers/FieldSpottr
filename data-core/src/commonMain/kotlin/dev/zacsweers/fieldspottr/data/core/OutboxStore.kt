// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import dev.zacsweers.fieldspottr.data.core.impl.UNKNOWN_REPLY
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.jvm.JvmInline
import kotlin.time.Instant
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.persistentHashMapOf
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.SerialDescriptor

/** Identifies one outbox entry everywhere: in its store, in a handle and after a restart. */
@JvmInline value class EntryId(val value: String)

/**
 * Where an outbox entry stands. [Sent] and [Discarded] are final. The store prunes an entry some
 * time after [OutboxEntry.isDone] becomes true for it.
 */
sealed interface OutboxStatus {
  /** Whether this status is final: [Sent] or [Discarded]. */
  val isSettled: Boolean
    get() = this !is Unsettled

  /** Queued or Sending: the row waits to send, or is in flight. Only such a row can be a head. */
  val isSendable: Boolean
    get() = this == Queued || this == Sending

  /** A status that isn't final: [Queued], [Sending] or [Failed]. A [PendingMutation] has one. */
  sealed interface Unsettled : OutboxStatus

  /** Waiting for its turn, the network or a backoff. */
  data object Queued : Unsettled

  /** In flight. An entry found in this state at startup is sent again. */
  data object Sending : Unsettled

  /**
   * Rejected or out of attempts. Needs [Outbox.retry] or [Outbox.discard]. [cause] is the text of
   * the failure, which the outbox cuts to 16,384 chars so a long message can't outgrow a stored
   * row.
   */
  data class Failed(val cause: String) : Unsettled

  /** Delivered. */
  data object Sent : OutboxStatus

  /**
   * Dropped by [Outbox.discard], by a newer superseding entry or by [OptimisticQueryStore.clear]. A
   * send in flight during a clear can still reach the server.
   */
  data object Discarded : OutboxStatus
}

/**
 * One entry of an outbox: the payload to send, its place in the order and where its send stands.
 */
data class OutboxEntry<out E>(
  val id: EntryId,
  /** Entries with equal keys send in order. An empty key is the outbox-wide default. */
  val key: String,
  val payload: E,
  val status: OutboxStatus,
  /**
   * Failed sends so far, the last one included when the entry has failed. A send that failed while
   * the device was offline doesn't count, unless it threw [PermanentFailure].
   */
  val attempts: Int = 0,
  /** The text of the last transient failure, cut like [OutboxStatus.Failed.cause]. */
  val lastError: String? = null,
  /**
   * Whether the outbox has run, or at least attempted, the revert of this entry's optimistic
   * change. A revert runs at most once for each time the change was applied. [Outbox.retry] clears
   * the flag when it applies the change again. The outbox sets this flag and attempts the revert as
   * one step that a cancelled scope can't split, so only process death between the two can leave
   * the flag set without the revert having run.
   */
  val reverted: Boolean = false,
  /** When the current backoff ends. It lives on the entry, so a restart waits it out. */
  val retryAt: Instant? = null,
  /**
   * Whether the outbox's handle has taken this Sent entry into its local state, like an optimistic
   * store that writes the change into its base value. An entry sent while its data scope had no
   * handle for the outbox stays uncommitted until a handle attaches, so the store keeps it until
   * then.
   */
  val committed: Boolean = false,
  /**
   * When the send finished. Set on Sent entries only. A commit uses it to tell which fetches are
   * older. An entry whose commit is owed gets a time later than every owed Sent entry on its key,
   * so owed entries commit in the order they were sent.
   */
  val sentAt: Instant? = null,
  /**
   * The server's answer to a Sent entry that isn't committed yet, encoded by the outbox's reply
   * codec. Null when the server answered with nothing, as [Delivery.Acknowledged] does. An answer
   * that failed to encode leaves a marker that the JSON and Base64 codecs never write, and the
   * commit then runs with the answer unknown.
   *
   * The write that marks the entry committed also clears the answer. So a committed entry keeps no
   * answer, and an entry whose commit write failed keeps it for the next commit.
   */
  val reply: String? = null,
  /**
   * The reject key this entry was enqueued with, or null when it has none. Only the insert sets it,
   * through [OutboxStore.insert], and no update changes it. While its [status] isn't settled, as
   * [OutboxStatus.isSettled] describes, [Outbox.enqueue] rejects a call with an equal reject key.
   */
  val rejectKey: String? = null,
) {
  /**
   * Whether the entry has no work left: it's Sent and committed, or Discarded. Only such an entry
   * gets a settled time, and the store prunes it once that time is old enough.
   */
  val isDone: Boolean
    get() = (status == OutboxStatus.Sent && committed) || status == OutboxStatus.Discarded

  /**
   * Whether the entry waits for its outbox's handle: it's Sent and not committed, or Failed and its
   * revert hasn't run. A handle settles such entries when it attaches, oldest first per key.
   */
  val isOwed: Boolean
    get() =
      (status == OutboxStatus.Sent && !committed) || (status is OutboxStatus.Failed && !reverted)
}

/**
 * The stored rows of an [Outbox], one for each entry. The in-memory store is the default, and
 * [DataStoreOutboxStores] keeps rows across process death.
 *
 * The outbox drains each key on its own, so calls for different keys can run at the same time. A
 * store over a shared resource, like a database, must handle that.
 *
 * Calls run on the outbox scope's dispatcher, usually `Dispatchers.Default`, so they must not block
 * it. If your store blocks, move that work to an IO dispatcher, as [QueryStore] describes.
 */
interface OutboxStore<E> {
  /**
   * Inserts a Queued row with the id [id]. The outbox makes the id, a Uuid, before the insert, so
   * no other install or device reuses it and the handle knows it before the row exists. An id
   * already stored throws and stores nothing.
   *
   * Store [rejectKey] with the row, and return it in [OutboxEntry.rejectKey] on every read. Null
   * means the entry has none.
   *
   * Throw only when nothing was stored, since the outbox then reverts the optimistic change. So an
   * insert that starts must run to the end, even when its caller is cancelled meanwhile.
   */
  suspend fun insert(id: EntryId, key: String, payload: E, rejectKey: String? = null)

  /**
   * Writes status, attempts, lastError, reverted, retryAt, committed, sentAt and reply only if the
   * row's status is still [expected], as one compare-and-set. Returns whether it wrote. It never
   * writes a row that's gone or old enough to prune, so it returns false for one.
   */
  suspend fun update(entry: OutboxEntry<E>, expected: OutboxStatus): Boolean

  /**
   * Rows that aren't done, as [OutboxEntry.isDone] describes, oldest first, re-emitted on every
   * change. That includes Sent rows that aren't committed. A store decodes each row on its own and
   * leaves out a row it can't decode, as [onUndecodable] describes.
   */
  fun entries(): Flow<List<OutboxEntry<E>>>

  /**
   * The rows that are owed, as [OutboxEntry.isOwed] describes, oldest first, read once. A handle
   * reads these when it attaches. The default reads [entries].
   */
  suspend fun owed(): List<OutboxEntry<E>> = entries().first().filter { it.isOwed }

  /**
   * [key]'s owed rows, oldest first, read once. A handle settles one key at a time with this. The
   * default filters [owed]. A store over many rows overrides it to read only [key].
   */
  suspend fun owed(key: String): List<OutboxEntry<E>> = owed().filter { it.key == key }

  /**
   * One row, still observable after it's done until the store prunes it. Null when there's no such
   * row, or when its payload can't be decoded.
   */
  fun entry(id: EntryId): Flow<OutboxEntry<E>?>

  /**
   * Each key's head: its oldest row that's Queued or Sending, one per key, re-emitted when a head
   * changes. The order of the list is unspecified. Only a head can send or back off, so the outbox
   * watches this in place of [entries]. The store skips a row it can't decode, so the next row on
   * its key is the head.
   *
   * The default reads and decodes every row of [entries] on each change. A store over many rows
   * overrides it so that a change decodes and returns about one row per key.
   */
  fun heads(): Flow<List<OutboxEntry<E>>> =
    entries()
      .map { rows -> rows.filter { it.status.isSendable }.distinctBy { it.key } }
      .distinctUntilChanged()

  /**
   * [key]'s head as [heads] describes it, read once, or null when the key has none. A drain reads
   * this before each send. The default reads [entries].
   */
  suspend fun head(key: String): OutboxEntry<E>? =
    entries().first().firstOrNull { it.key == key && it.status.isSendable }

  /**
   * Names the rows that writes ended, so an outbox can settle the handles that follow them. A write
   * ends a row when it moves the row to Sent, Failed or Discarded, or deletes it before it has
   * settled.
   *
   * The flow starts with [OutboxChange.Unknown] once it's subscribed, so a read made after that
   * sees every change the flow doesn't name later. Then, once each write is committed, it names
   * every row the write ended. That covers writes from every caller, like an outbox, an optimistic
   * store's clear, or another data scope over the same store. It may name other changed rows too,
   * and several writes at once.
   *
   * It emits [OutboxChange.Unknown] when it can't name the rows, like after a clear of every row. A
   * settled row that the store prunes needs no name, since no handle follows a settled row.
   *
   * Use [OutboxChangeLog] to record committed transitions. Comparing conflated snapshots can miss a
   * row inserted and discarded before the next emission.
   */
  fun changes(): Flow<OutboxChange>

  /**
   * Hands [report] the id and decode error of each row that a read left out because its payload
   * doesn't decode. Rows that are done, as [OutboxEntry.isDone] describes, aren't reported. Such a
   * row never makes a read throw and never blocks its key or another key. It stays stored until
   * [OutboxStores.clearAll].
   *
   * Each store object reports such a row once, on the thread of the read that met it, so [report]
   * must not block. The default never calls it, which suits a store that keeps payloads as objects.
   *
   * A store has only one listener at a time, and a new one replaces the last. A row met before any
   * listener was set waits for the first one. Closing the result removes [report].
   *
   * If [report] throws, the store drops its exception. The listener is usually the failure handler
   * itself, so no other handler is left to tell. The read that met the row goes on, and the row
   * counts as reported.
   */
  fun onUndecodable(report: (id: EntryId, cause: Throwable) -> Unit): AutoCloseable =
    AutoCloseable {}
}

/** The rows that writes ended, from [OutboxStore.changes]. */
sealed interface OutboxChange {
  /** Committed writes ended the rows [ids], and may have changed them otherwise. */
  data class Rows(val ids: Set<EntryId>) : OutboxChange

  /**
   * Any row may have changed: the flow just started, or the store can't name the rows, like after a
   * clear of every row. A reader reads again every row it cares about.
   */
  data object Unknown : OutboxChange
}

/**
 * A store's in-memory record of the rows its writes ended, for [OutboxStore.changes]. The store
 * calls [recordUpdate], [record] or [recordAll] right after a write is committed, with no
 * suspension between the two, so a cancelled caller can't skip it. Each collector of [changes] then
 * learns of the write without reading a row.
 *
 * It records only what the store tells it, so every writer must go through the same store object,
 * as the data scopes over one [OutboxStores] set do. A write that reaches the storage another way,
 * like through a second store object over the same table, isn't named.
 *
 * It keeps a bounded history. A collector that fell further behind gets [OutboxChange.Unknown].
 */
class OutboxChangeLog {
  private val log = MutableStateFlow(Log())

  /** Records one committed write that ended the rows [ids]. */
  fun record(ids: Set<EntryId>) {
    if (ids.isNotEmpty()) {
      val snapshot = ids.toSet()
      log.update { it.adding(snapshot) }
    }
  }

  /**
   * Records one committed [OutboxStore.update] that wrote [entry] over a row whose status was
   * [expected]. It names the row only if the write moved it to Sent, Failed or Discarded.
   */
  fun recordUpdate(entry: OutboxEntry<*>, expected: OutboxStatus) {
    if (!entry.status.isSendable && entry.status != expected) {
      record(setOf(entry.id))
    }
  }

  /** Records one committed write that may have ended any row, like a clear of every row. */
  fun recordAll() {
    log.update { it.adding(null) }
  }

  /** [OutboxStore.changes] for the store that owns this record. */
  fun changes(): Flow<OutboxChange> = flow {
    var seen: Long? = null
    // A StateFlow can skip values, so each value carries the writes a collector may have missed
    log.collect { current ->
      val last = seen
      seen = current.version
      if (last == null) {
        emit(OutboxChange.Unknown)
      } else if (current.version != last) {
        val missed = current.version - last
        val writes = current.writes.takeLast(minOf(missed, current.writes.size.toLong()).toInt())
        if (writes.size < missed || null in writes) {
          emit(OutboxChange.Unknown)
        } else {
          emit(OutboxChange.Rows(writes.flatMapTo(HashSet()) { it.orEmpty() }))
        }
      }
    }
  }

  /**
   * How many writes were recorded so far, and the newest of them, oldest first. A write is the rows
   * it ended, or null when it may have ended any row.
   */
  private class Log(
    val version: Long = 0,
    val writes: PersistentList<Set<EntryId>?> = persistentListOf(),
  ) {
    fun adding(ids: Set<EntryId>?): Log {
      val kept =
        if (writes.size == MAX_RECORDED_WRITES) {
          writes.removingAt(0)
        } else {
          writes
        }
      return Log(version + 1, kept.adding(ids))
    }
  }
}

/** How many writes an [OutboxChangeLog] keeps for collectors that fall behind. */
internal const val MAX_RECORDED_WRITES = 64

/** A store an [OutboxStores] set opened for a name, with the payload type it was opened for. */
internal class OpenedStore<S>(val descriptor: SerialDescriptor, val store: S) {
  /**
   * [store], if [serializer] describes the payload type it was opened for. Otherwise it throws, as
   * [OutboxStores.open] describes, since the store's codec would fail on the other type.
   */
  fun checked(name: String, serializer: KSerializer<*>): S {
    check(serializer.descriptor == descriptor) {
      "Outbox $name holds payloads of type $descriptor, so it cannot open for " +
        "${serializer.descriptor}"
    }
    return store
  }
}

/**
 * A set of [OutboxStore]s keyed by outbox name. The app builds one set and hands it to
 * [DataScope.Factory], and that choice decides where every outbox's rows live: in memory, in the
 * database or in files. Each [OutboxSender] then opens its store from the set by its key's name. A
 * durable set also takes the payload format, so choosing the set chooses the format too.
 */
interface OutboxStores {
  /**
   * The store for the outbox called [name]. Calls with the same name return the same store, so a
   * sender in a later data scope finds the rows an earlier one left. A durable store encodes each
   * payload with [serializer] in the set's format.
   *
   * A name holds one payload type. A later call whose [serializer] has a descriptor equal to the
   * first call's returns the store, even when the serializer is a new object. A call whose
   * descriptor differs throws [IllegalStateException], which names the outbox and both types.
   */
  fun <E> open(name: String, serializer: KSerializer<E>): OutboxStore<E>

  /**
   * Encodes the server's answers for [OutboxEntry.reply], for a row sent while no handle could
   * commit it. A durable set encodes answers in its payload format. The default uses JSON. A codec
   * must never encode an answer as the text `} unknown reply`, since the outbox reads that back as
   * an unknown answer.
   */
  fun <R> replyCodec(serializer: KSerializer<R>): PayloadCodec<R> =
    serializer.asCodec(DefaultPayloadFormat)

  /**
   * Deletes every row of every outbox in this set, including rows of outboxes that this process
   * never opened. This is the call for logout. Call it after you cancel the scopes of the outboxes
   * that should stop sending, and before you clear the query stores those outboxes change.
   *
   * An outbox that's still running sees its rows disappear, so it sends nothing more. A handle that
   * was following one of those rows settles as Cancelled because the row is gone. A send that's
   * already in flight runs to the end, and its status write then finds no row to update.
   */
  suspend fun clearAll()
}

/**
 * Returns this row with a marker for a reply the adapter can't store, preserving the send. The
 * marker is persisted, so an adapter uses it only in [OutboxStore.update].
 */
fun <E> OutboxEntry<E>.withUnknownReply(): OutboxEntry<E> = copy(reply = UNKNOWN_REPLY)

/** True when delivery succeeded but its answer couldn't be recorded. */
val OutboxEntry<*>.hasUnknownReply: Boolean
  get() = reply == UNKNOWN_REPLY

/**
 * Registers one store per outbox name and checks payload descriptors on later opens. Use one
 * registry per storage namespace so all writers share change notifications. [S] is the set's own
 * store class, so [stores] gives what [OutboxStore] doesn't declare, like a clear.
 */
@OptIn(ExperimentalAtomicApi::class)
class OutboxStoreRegistry<S : OutboxStore<*>> {
  private val opened = AtomicReference(persistentHashMapOf<String, OpenedStore<Lazy<S>>>())

  /** A snapshot of stores registered so far, for operations such as [OutboxStores.clearAll]. */
  val stores: List<S>
    get() = opened.load().values.map { it.store.value }

  /**
   * Creates the store once, even for racing callers. A conflicting payload type fails before
   * [create]. [create] must build the store for [serializer]'s payload type, since the result is
   * returned as a store of that type.
   */
  @Suppress("UNCHECKED_CAST")
  fun <E> open(name: String, serializer: KSerializer<E>, create: () -> S): OutboxStore<E> =
    register(name, serializer, create).value as OutboxStore<E>

  /** The store registered for [name], which is the one [create] builds when none is yet. */
  private fun register(name: String, serializer: KSerializer<*>, create: () -> S): Lazy<S> {
    while (true) {
      val current = opened.load()
      current[name]?.let {
        return it.checked(name, serializer)
      }
      val store = lazy(create)
      val entry = OpenedStore(serializer.descriptor, store)
      if (opened.compareAndSet(current, current.putting(name, entry))) {
        return store
      }
    }
  }
}
