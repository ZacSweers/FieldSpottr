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
 * time after [isDone] becomes true for it.
 */
sealed interface OutboxStatus {
  /** Waiting for its turn, the network or a backoff. */
  data object Queued : OutboxStatus

  /** In flight. An entry found in this state at startup is sent again. */
  data object Sending : OutboxStatus

  /**
   * Rejected or out of attempts. Needs [Outbox.retry] or [Outbox.discard]. [cause] is the text of
   * the failure, which the outbox cuts to 16,384 chars so a long message cannot outgrow a stored
   * row.
   */
  data class Failed(val cause: String) : OutboxStatus

  /** Delivered. */
  data object Sent : OutboxStatus

  /** Dropped by [Outbox.discard] without being sent. */
  data object Discarded : OutboxStatus
}

/**
 * Whether the entry has reached a final status, [OutboxStatus.Sent] or [OutboxStatus.Discarded].
 */
val OutboxStatus.isSettled: Boolean
  get() = this == OutboxStatus.Sent || this == OutboxStatus.Discarded

/**
 * One entry of an outbox: the payload to send, its place in the order and where its send stands.
 */
data class OutboxEntry<E>(
  val id: EntryId,
  /** Entries with equal keys send in order. An empty key is the outbox-wide default. */
  val key: String,
  val payload: E,
  val status: OutboxStatus,
  /** Transient failures so far. */
  val attempts: Int = 0,
  /** The text of the last transient failure, cut like [OutboxStatus.Failed.cause]. */
  val lastError: String? = null,
  /**
   * Whether the outbox has run, or at least attempted, the revert of this entry's optimistic
   * change. A revert runs at most once per entry. The outbox sets this flag and attempts the revert
   * as one step that a cancelled scope cannot split, so only process death between the two can
   * leave the flag set without the revert having run.
   */
  val reverted: Boolean = false,
  /** When the current backoff ends. It lives on the entry, so a restart waits it out. */
  val retryAt: Instant? = null,
  /**
   * Whether the outbox's handle has taken this Sent entry into its local state, like an optimistic
   * store that writes the change into its truth. An entry sent while its data scope had no handle
   * for the outbox stays uncommitted until a handle attaches, so the store keeps it until then.
   */
  val committed: Boolean = false,
  /**
   * When the send finished. Set on Sent entries only. A commit reads it to tell older fetches. An
   * entry whose commit is owed gets a time later than every owed Sent entry on its key, so owed
   * entries commit in the order they sent.
   */
  val sentAt: Instant? = null,
  /**
   * The server's answer to a Sent entry that is not committed yet, encoded by the outbox's reply
   * codec. Null when the server answered with nothing, as [Delivery.Acknowledged] does. An answer
   * that failed to encode leaves a marker that the JSON and Base64 codecs never write, and the
   * commit then runs with the answer unknown. The write that marks the entry committed also clears
   * it, so a committed entry keeps no answer, and an entry whose commit write failed keeps it for
   * the next commit.
   */
  val reply: String? = null,
  /**
   * The reject key this entry was enqueued with, or null when it has none. Only the insert sets it,
   * through the [OutboxStore.insert] that takes one, and no update changes it. While its [status]
   * is not [isSettled], [Outbox.enqueue] rejects a call with an equal reject key.
   */
  val rejectKey: String? = null,
)

/**
 * Whether the entry has no work left: it is Sent and committed, or Discarded. Only such an entry
 * gets a settled time, and the store prunes it once that time is old enough.
 */
val OutboxEntry<*>.isDone: Boolean
  get() = (status == OutboxStatus.Sent && committed) || status == OutboxStatus.Discarded

/**
 * Whether the entry waits for its outbox's handle: it is Sent and not committed, or Failed and its
 * revert has not run. A handle settles such entries when it attaches, oldest first per key.
 */
val OutboxEntry<*>.isOwed: Boolean
  get() =
    (status == OutboxStatus.Sent && !committed) || (status is OutboxStatus.Failed && !reverted)

/**
 * Durable rows for an [Outbox], one row for each entry. The in-memory store is the default, and
 * [DataStoreOutboxStore] keeps rows across process death.
 *
 * The outbox drains each key on its own, so calls for different keys can run at the same time. A
 * store over a shared resource, like a database, must handle that.
 *
 * Calls run on the outbox scope's dispatcher, usually `Dispatchers.Default`, so they must not block
 * it. A store that blocks moves that work to an I/O dispatcher, as [QueryStore] describes.
 */
interface OutboxStore<E> {
  /**
   * Inserts a Queued row with the id [id]. The outbox makes the id, a Uuid, before the insert, so
   * no other install or device reuses it and the handle knows it before the row exists. An id
   * already stored throws and stores nothing.
   *
   * Throws only when it stored nothing, since the outbox then reverts the optimistic change. So an
   * insert that starts runs to the end, also when its caller is cancelled meanwhile.
   */
  suspend fun insert(id: EntryId, key: String, payload: E)

  /**
   * Inserts a Queued row as the other [insert] does, for an entry enqueued with [rejectKey]. The
   * store keeps the key, and every read of the row returns it in [OutboxEntry.rejectKey]. The other
   * insert's rules hold here too.
   *
   * The default throws [UnsupportedOperationException] and stores nothing, since such a store keeps
   * no reject keys. So a custom store keeps compiling and fails only these inserts.
   */
  suspend fun insert(id: EntryId, key: String, payload: E, rejectKey: String) {
    throw UnsupportedOperationException("This outbox store keeps no reject keys")
  }

  /**
   * Compare-and-set. Writes status, attempts, lastError, reverted, retryAt, committed, sentAt and
   * reply only if the row's status is still [expected]. Returns whether it wrote. A row that is
   * gone, or that expired as [entry] describes, is never written, so the update returns false.
   */
  suspend fun update(entry: OutboxEntry<E>, expected: OutboxStatus): Boolean

  /**
   * Rows that are not [isDone], oldest first, re-emitted on every change. That includes Sent rows
   * that are not committed. A store decodes each row on its own and leaves out a row it cannot
   * decode, as [onUndecodable] describes.
   */
  fun entries(): Flow<List<OutboxEntry<E>>>

  /**
   * The rows that are [isOwed], oldest first, read once. A handle reads these when it attaches. The
   * default reads [entries].
   */
  suspend fun owed(): List<OutboxEntry<E>> = entries().first().filter { it.isOwed }

  /**
   * [key]'s rows that are [isOwed], oldest first, read once. A handle settles one key at a time
   * with this. The default filters [owed]. A store over many rows overrides it to read only [key].
   */
  suspend fun owed(key: String): List<OutboxEntry<E>> = owed().filter { it.key == key }

  /**
   * One row, still observable once it is [isDone] until the store prunes it. Null when there is no
   * such row, or when its payload cannot be decoded.
   */
  fun entry(id: EntryId): Flow<OutboxEntry<E>?>

  /**
   * Each key's head: its oldest row that is Queued or Sending, one per key, re-emitted when a head
   * changes. The order of the list is unspecified. Only a head can send or back off, so the outbox
   * watches this in place of [entries]. A row that cannot be decoded is skipped, so the next row on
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
   * Which rows writes ended, so an outbox can settle the handles that follow them.
   *
   * The flow starts with [OutboxChange.Unknown] once it is subscribed, so a read made after that
   * sees every change the flow does not name later. Then, once each write is committed, it names
   * every row the write moved to Sent, Failed or Discarded, and every row it deleted before the row
   * settled, whoever called the store: an outbox, an optimistic store's clear, or another data
   * scope over the same store. It may name other changed rows too, and several writes at once. It
   * emits [OutboxChange.Unknown] when it cannot name the rows, like after a clear of every row. A
   * settled row that the store prunes needs no name, since no handle follows a settled row.
   *
   * The default compares each [entries] emission with the last, so every change reads every row. A
   * store over many rows overrides it with an [OutboxChangeLog], which names the rows of the writes
   * made through the store and reads none.
   */
  fun changes(): Flow<OutboxChange> = flow {
    var last: Map<EntryId, OutboxEntry<E>>? = null
    entries().collect { rows ->
      val current = rows.associateBy { it.id }
      val previous = last
      last = current
      if (previous == null) {
        emit(OutboxChange.Unknown)
      } else {
        val ids = (previous.keys + current.keys).filterTo(HashSet()) { previous[it] != current[it] }
        if (ids.isNotEmpty()) {
          emit(OutboxChange.Rows(ids))
        }
      }
    }
  }

  /**
   * Hands [report] each row that is not [isDone] that this store left out of a read because its
   * payload does not decode, with the decode error. Such a row never makes a read throw and never
   * blocks its key or another key. It stays stored until [OutboxStores.clearAll].
   *
   * The store hands on each such row once for as long as it lives, on the thread of the read that
   * met it, so [report] must not block. A row met before any listener was set waits for the first
   * one. One listener hears at a time, and a new one replaces the last. Closing the result removes
   * [report]. The default never calls it, which suits a store that keeps payloads as objects.
   *
   * A throw from [report] is dropped. The listener is usually the failure handler itself, so no
   * other handler is left to tell. The read that met the row goes on, and the row counts as handed
   * on.
   */
  fun onUndecodable(report: (id: EntryId, cause: Throwable) -> Unit): AutoCloseable =
    AutoCloseable {}
}

/** Which rows writes ended, from [OutboxStore.changes]. */
sealed interface OutboxChange {
  /** Committed writes ended the rows [ids], and may have changed them otherwise. */
  data class Rows(val ids: Set<EntryId>) : OutboxChange

  /**
   * Any row may have changed: the flow just started, or the store cannot name the rows, like after
   * a clear of every row. A reader reads again every row it cares about.
   */
  data object Unknown : OutboxChange
}

/**
 * A store's record of the rows its writes ended, kept in memory, for [OutboxStore.changes]. The
 * store calls [record] once a write is committed, with no suspension between the two, so a
 * cancelled caller cannot skip it. Each collector of [changes] then hears of the write without
 * reading a row.
 *
 * It records only what the store tells it, so every writer must go through the same store object,
 * as the data scopes over one [OutboxStores] set do. A write that reaches the storage another way,
 * like through a second store object over the same table, is not named.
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

/** Queued or Sending: the row waits to send, or is in flight. Only such a row can be a head. */
val OutboxStatus.isSendable: Boolean
  get() = this == OutboxStatus.Queued || this == OutboxStatus.Sending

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
   * first call's returns the store, also when the serializer is a new object. A call whose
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
   * never opened. This is the call for logout. An outbox that is still running sees its rows
   * disappear, so it sends nothing more, and a handle that was following one of those rows settles
   * as Cancelled because the row is gone. A send that is already in flight runs to the end, and its
   * status write then finds no row to update. Call this after cancelling the scopes of the outboxes
   * that should stop sending, and before clearing the query stores those outboxes change.
   */
  suspend fun clearAll()
}

/** Returns this row with a marker for a reply the adapter cannot store, preserving the send. */
fun <E> OutboxEntry<E>.withUnknownReply(): OutboxEntry<E> = copy(reply = UNKNOWN_REPLY)

/** True when delivery succeeded but its answer could not be recorded. */
val OutboxEntry<*>.hasUnknownReply: Boolean
  get() = reply == UNKNOWN_REPLY

/**
 * Registers one store per outbox name and checks payload descriptors on subsequent opens. Use one
 * registry per storage namespace so all writers share change notifications.
 */
@OptIn(ExperimentalAtomicApi::class)
class OutboxStoreRegistry {
  private val opened =
    AtomicReference(persistentHashMapOf<String, OpenedStore<Lazy<OutboxStore<*>>>>())

  /** A snapshot of stores registered so far, for operations such as [OutboxStores.clearAll]. */
  val stores: List<OutboxStore<*>>
    get() = opened.load().values.map { it.store.value }

  /**
   * Creates the store once, even for racing callers. A conflicting payload type fails before
   * [create].
   */
  fun <E> open(
    name: String,
    serializer: KSerializer<E>,
    create: () -> OutboxStore<E>,
  ): OutboxStore<E> {
    while (true) {
      val current = opened.load()
      current[name]?.let {
        @Suppress("UNCHECKED_CAST")
        return it.checked(name, serializer).value as OutboxStore<E>
      }
      val store = lazy(create)
      val entry = OpenedStore<Lazy<OutboxStore<*>>>(serializer.descriptor, store)
      if (opened.compareAndSet(current, current.putting(name, entry))) return store.value
    }
  }
}
