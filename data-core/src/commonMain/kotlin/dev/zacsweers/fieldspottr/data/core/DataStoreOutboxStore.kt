// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.core.okio.OkioSerializer
import androidx.datastore.core.okio.OkioStorage
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.collections.immutable.persistentHashMapOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialFormat
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okio.BufferedSink
import okio.BufferedSource
import okio.FileSystem
import okio.IOException
import okio.Path
import okio.SYSTEM

/** The whole log of one outbox, in a small file that DataStore rewrites atomically. */
@Serializable
internal data class OutboxLog(val rows: List<Row> = emptyList()) {
  @Serializable
  data class Row(
    val id: String,
    val key: String,
    val payload: String,
    val status: String,
    val cause: String? = null,
    val attempts: Int = 0,
    val lastError: String? = null,
    val reverted: Boolean = false,
    /** Epoch millis when the current backoff ends. */
    val retryAt: Long? = null,
    /** Epoch millis once the row is done. Pruned after keepSettledFor. */
    val settledAt: Long? = null,
    /** Whether the outbox's handle has committed this sent row. */
    val committed: Boolean = false,
    /** Epoch millis when the send finished. */
    val sentAt: Long? = null,
    /** The server's encoded answer, kept until the row is committed. */
    val reply: String? = null,
    /** The reject key of the insert. Absent in a file written before rows kept one. */
    val rejectKey: String? = null,
  )
}

/**
 * Reads and writes the log as JSON. It ignores fields this version doesn't know, like ones a newer
 * version added. A log that doesn't parse at all throws [CorruptionException], which the
 * DataStore's corruption handler turns into an empty log.
 */
private object OutboxLogSerializer : OkioSerializer<OutboxLog> {
  private val json = Json { ignoreUnknownKeys = true }

  override val defaultValue = OutboxLog()

  override suspend fun readFrom(source: BufferedSource): OutboxLog {
    val text = source.readUtf8()
    if (text.isBlank()) {
      return OutboxLog()
    }
    return try {
      json.decodeFromString(OutboxLog.serializer(), text)
    } catch (e: SerializationException) {
      throw CorruptionException("Unreadable outbox log", e)
    } catch (e: IllegalArgumentException) {
      throw CorruptionException("Unreadable outbox log", e)
    }
  }

  override suspend fun writeTo(t: OutboxLog, sink: BufferedSink) {
    sink.writeUtf8(json.encodeToString(OutboxLog.serializer(), t))
  }
}

/**
 * The DataStore behind one outbox. DataStore allows one active instance per file, so build it once
 * per outbox per process. A graph-scoped repository already does this.
 *
 * DataStore does its file I/O in [scope], so give [scope] a dispatcher that suits blocking I/O,
 * like the app scope plus an I/O dispatcher. Cancelling [scope] releases the file.
 *
 * When a file doesn't parse as a log at all, like one cut short by a full disk, an empty log
 * replaces it. Its rows are lost then, so their changes never send and their reverts never run, but
 * the rest of the outbox keeps working. If only a single row's payload no longer decodes, the store
 * keeps that row, as [OutboxStore.onUndecodable] describes.
 */
internal fun outboxDataStore(
  scope: CoroutineScope,
  path: () -> Path,
  fileSystem: FileSystem = FileSystem.SYSTEM,
): DataStore<OutboxLog> =
  DataStoreFactory.create(
    storage = OkioStorage(fileSystem, OutboxLogSerializer, producePath = path),
    corruptionHandler = ReplaceFileCorruptionHandler { OutboxLog() },
    scope = scope,
  )

/**
 * One DataStore file per outbox under [directory]. Each change rewrites the whole file, so it suits
 * an outbox of a few dozen rows.
 *
 * DataStore does its file I/O in [scope], so give [scope] a dispatcher that suits blocking I/O,
 * like the app scope plus an I/O dispatcher. Cancelling [scope] releases the files.
 *
 * A name becomes one file name in [directory], with any character but letters, digits, `-`, `_` and
 * `.` written as `%XX`, so no name reaches outside it. Names that differ only in case would share
 * one file on a file system that ignores case, like on iOS and macOS, so [open] throws
 * [IllegalArgumentException] for the second such name.
 *
 * Build one set per directory, since DataStore allows one active instance per file. Each name gets
 * one store for as long as this set lives, and an outbox built again for that name gets the same
 * store.
 *
 * When a file doesn't parse as a log at all, like one cut short by a full disk, an empty log
 * replaces it. Its rows are lost then, so their changes never send and their reverts never run, but
 * the rest of the outbox keeps working.
 *
 * Rows outlive app updates, so change a payload class with care. A new field needs a default value.
 * A renamed field needs `@JsonNames` with the old name, or a default. The default format ignores
 * fields the class no longer has. If a single row still fails to decode, the store keeps it, as
 * [OutboxStore.onUndecodable] describes.
 */
@OptIn(ExperimentalAtomicApi::class)
class DataStoreOutboxStores(
  private val scope: CoroutineScope,
  private val directory: Path,
  /**
   * Encodes each payload inside the file, which is JSON either way. A binary format is stored as
   * Base64, as [asCodec] describes.
   */
  private val payloadFormat: SerialFormat = DefaultPayloadFormat,
  private val fileSystem: FileSystem = FileSystem.SYSTEM,
) : OutboxStores {
  // Answers live in the same rows as payloads, so they use the same format
  override fun <R> replyCodec(serializer: KSerializer<R>): PayloadCodec<R> =
    serializer.asCodec(payloadFormat)

  // Nothing observes it, so it needs no StateFlow
  private val opened =
    AtomicReference(persistentHashMapOf<String, OpenedStore<Lazy<DataStoreOutboxStore<*>>>>())

  override fun <E> open(name: String, serializer: KSerializer<E>): OutboxStore<E> {
    while (true) {
      val current = opened.load()
      current[name]?.let {
        @Suppress("UNCHECKED_CAST")
        return it.checked(name, serializer).value as OutboxStore<E>
      }
      val clash =
        current.keys.firstOrNull { fileName(it).equals(fileName(name), ignoreCase = true) }
      require(clash == null) {
        "Outbox $name differs from outbox $clash only in case, so both would use one file on a " +
          "file system that ignores case, like on iOS and macOS"
      }
      val store = lazy {
        DataStoreOutboxStore(
          outboxDataStore(scope, { directory / "${fileName(name)}.outbox" }, fileSystem),
          serializer.asCodec(payloadFormat),
        )
      }
      val entry = OpenedStore<Lazy<DataStoreOutboxStore<*>>>(serializer.descriptor, store)
      // Only the entry that wins the map builds its DataStore, so the file never has two
      if (opened.compareAndSet(current, current.putting(name, entry))) {
        return store.value
      }
    }
  }

  /**
   * Clears every outbox file under [directory]. Only the DataStore that opened a file may write it.
   * So when this set has opened a store in this process, the clear goes through that store's
   * DataStore, even when the store opens while the clear runs. It deletes a file directly when an
   * earlier process left it behind and no store here has opened it. The directory reads and the
   * deletes run on the dispatcher of [scope], since they block.
   *
   * A [directory] that doesn't exist holds no files, so this clears only the opened stores. The
   * directory counts as missing only when the nearest ancestor that can be listed doesn't list it.
   * Any other failure to list it throws the listing's [IOException] before anything is deleted or
   * cleared, so every row stays.
   */
  override suspend fun clearAll() {
    // Only the dispatcher, so the work stays part of the caller's job
    val io = scope.coroutineContext[ContinuationInterceptor] ?: EmptyCoroutineContext
    // Thrown after the block, so the caller gets the listing's own exception. One that leaves
    // withContext can arrive as a copy.
    var listingError: IOException? = null
    val files =
      withContext(io) {
        try {
          fileSystem.list(directory)
        } catch (e: IOException) {
          if (!isMissing(directory)) {
            listingError = e
          }
          emptyList()
        }
      }
    listingError?.let { throw it }
    // First, since a direct delete beside a live DataStore leaves its rows in memory
    clearOpened()
    withContext(io) {
      for (path in files) {
        // Read for each file, so a store opened meanwhile keeps its file
        if (path.name.endsWith(".outbox") && path.name !in ownedFiles()) {
          fileSystem.delete(path, mustExist = false)
        }
      }
    }
    // A store opened during the deletes kept its file, so it's cleared here
    clearOpened()
  }

  /** Clears every store this set has opened, built or not, through its DataStore. */
  private suspend fun clearOpened() {
    for (entry in opened.load().values) {
      entry.store.value.clear()
    }
  }

  /** The file names of every registered name, built or not. */
  private fun ownedFiles(): Set<String> =
    opened.load().keys.mapTo(HashSet()) { "${fileName(it)}.outbox" }

  /**
   * Whether the nearest ancestor that can be listed shows that [path] doesn't exist. Okio reports a
   * missing directory and one it can't read alike, and on JVM and Android its metadata is null for
   * both, so only a listing tells them apart.
   */
  private fun isMissing(path: Path): Boolean {
    var child = path
    while (true) {
      val parent = child.parent ?: return false
      val entries =
        try {
          fileSystem.list(parent)
        } catch (e: IOException) {
          null
        }
      if (entries != null) {
        return entries.none { it.name.equals(child.name, ignoreCase = true) }
      }
      child = parent
    }
  }
}

/**
 * [name] as one file name. Letters, digits, `-`, `_` and `.` stay as they are, and every other byte
 * of its UTF-8 form is written as `%XX`, so no name reaches outside the directory. A name of only
 * dots has its dots encoded too, since `.` and `..` name directories.
 */
private fun fileName(name: String): String {
  val onlyDots = name.isNotEmpty() && name.all { it == '.' }
  return buildString {
    for (byte in name.encodeToByteArray()) {
      val char = (byte.toInt() and 0xFF).toChar()
      val plain = (char.isLetterOrDigit() && char.code < 0x80) || char in "-_"
      if (plain || (char == '.' && !onlyDots)) {
        append(char)
      } else {
        append('%')
        append(HEX[(byte.toInt() shr 4) and 0xF])
        append(HEX[byte.toInt() and 0xF])
      }
    }
  }
}

private const val HEX = "0123456789ABCDEF"

/**
 * Outbox rows in a DataStore file, kept across process death. Each row's payload decodes on its
 * own, so a row that doesn't decode is handled as [OutboxStore.onUndecodable] describes.
 */
internal class DataStoreOutboxStore<E>(
  /** From [outboxDataStore], or one the app wires itself. */
  private val dataStore: DataStore<OutboxLog>,
  private val codec: PayloadCodec<E>,
  private val keepSettledFor: Duration = 1.minutes,
  private val clock: Clock = Clock.System,
) : OutboxStore<E> {
  // The rows this store failed to decode, so reads skip them without decoding again
  private val undecodable = UndecodableRows()
  private val ended = OutboxChangeLog()

  override fun changes(): Flow<OutboxChange> = ended.changes()

  override suspend fun insert(id: EntryId, key: String, payload: E, rejectKey: String?) {
    // List order is send order
    val row =
      OutboxLog.Row(
        id = id.value,
        key = key,
        payload = codec.encode(payload),
        status = OutboxStatus.Queued.storedName,
        rejectKey = rejectKey,
      )
    currentCoroutineContext().ensureActive()
    // updateData runs one transform at a time, so the whole log changes atomically. It runs to the
    // end once started, as OutboxStore.insert requires.
    withContext(NonCancellable) {
      dataStore.updateData { log ->
        val kept = log.rows.filterNot { it.isExpired() }
        require(kept.none { it.id == id.value }) { "Row ${id.value} is already stored" }
        OutboxLog(rows = kept + row)
      }
    }
  }

  override suspend fun update(entry: OutboxEntry<E>, expected: OutboxStatus): Boolean {
    val settledAt = clock.now().toEpochMilliseconds().takeIf { entry.isDone }
    var written = false
    currentCoroutineContext().ensureActive()
    // Runs to the end once started, and records the change right after the commit, as
    // OutboxChangeLog requires. A caller cancelled after the commit would otherwise skip the
    // record, and a handle in another data scope would never hear that the row ended.
    withContext(NonCancellable) {
      dataStore.updateData { log ->
        val index = log.rows.indexOfFirst { it.id == entry.id.value }
        val row = log.rows.getOrNull(index)
        // Compares the decoded OutboxStatus. So a Failed row whose cause changed since the
        // expectation was built no longer matches, and a status written by a newer app version
        // still matches the Failed it decodes to.
        if (row == null || row.isExpired() || OutboxStatus(row.status, row.cause) != expected) {
          written = false
          return@updateData log
        }
        written = true
        val rows = log.rows.toMutableList()
        rows[index] =
          row.copy(
            status = entry.status.storedName,
            cause = entry.status.storedCause,
            attempts = entry.attempts,
            lastError = entry.lastError,
            reverted = entry.reverted,
            retryAt = entry.retryAt?.toEpochMilliseconds(),
            settledAt = settledAt,
            committed = entry.committed,
            sentAt = entry.sentAt?.toEpochMilliseconds(),
            reply = entry.reply,
          )
        log.copy(rows = rows)
      }
      if (written) {
        ended.recordUpdate(entry, expected)
      }
    }
    return written
  }

  override fun entries(): Flow<List<OutboxEntry<E>>> =
    dataStore.data
      .map { log -> log.rows.filter { it.settledAt == null }.mapNotNull { it.toEntryOrNull() } }
      .distinctUntilChanged()

  // Decodes only the key's rows that aren't done
  override suspend fun owed(key: String): List<OutboxEntry<E>> =
    dataStore.data
      .first()
      .rows
      .filter { it.key == key && it.settledAt == null }
      .mapNotNull { it.toEntryOrNull() }
      .filter { it.isOwed }

  override fun entry(id: EntryId): Flow<OutboxEntry<E>?> =
    dataStore.data
      .map { log -> log.rows.firstOrNull { it.id == id.value } }
      .map { row -> row?.takeUnless { it.isExpired() }?.toEntryOrNull() }
      .distinctUntilChanged()

  /**
   * DataStore reads and parses the whole log on each change either way, so this walks it and
   * decodes only each key's head.
   */
  override fun heads(): Flow<List<OutboxEntry<E>>> =
    dataStore.data.map { log -> headsOf(log, key = null) }.distinctUntilChanged()

  override suspend fun head(key: String): OutboxEntry<E>? =
    headsOf(dataStore.data.first(), key).firstOrNull()

  override fun onUndecodable(report: (id: EntryId, cause: Throwable) -> Unit): AutoCloseable =
    undecodable.listen(report)

  /**
   * The head of each key in [log], or of [key] alone when it isn't null. A row that fails to decode
   * is skipped.
   */
  private fun headsOf(log: OutboxLog, key: String?): List<OutboxEntry<E>> {
    val heads = LinkedHashMap<String, OutboxEntry<E>>()
    for (row in log.rows) {
      val sendable = row.status == SENDING || row.status == QUEUED
      val otherKey = key != null && row.key != key
      if (!sendable || otherKey || row.key in heads) {
        continue
      }
      row.toEntryOrNull()?.let { heads[row.key] = it }
    }
    return heads.values.toList()
  }

  /** Drops every row, settled ones included, so each handle reads its row as absent. */
  suspend fun clear() {
    // A started clear runs to the end, even when its caller is cancelled meanwhile. It forgets the
    // rows found not to decode only once its write lands.
    currentCoroutineContext().ensureActive()
    withContext(NonCancellable) {
      dataStore.updateData { OutboxLog() }
      ended.recordAll()
      undecodable.clear()
    }
  }

  /** Settled more than keepSettledFor ago. It reads as absent until the next insert drops it. */
  private fun OutboxLog.Row.isExpired(): Boolean = settledAt != null && settledAt < cutoff()

  private fun cutoff(): Long = (clock.now() - keepSettledFor).toEpochMilliseconds()

  /**
   * This row as an entry, or null when its payload doesn't decode. It skips a row that's known not
   * to decode without decoding it. When a row that isn't done fails to decode, it records the row
   * in [undecodable].
   */
  private fun OutboxLog.Row.toEntryOrNull(): OutboxEntry<E>? {
    val entryId = EntryId(id)
    if (entryId in undecodable) {
      return null
    }
    val decoded = codec.decodeCatching(payload)
    val failure = decoded.exceptionOrNull()
    if (failure != null) {
      if (settledAt == null) {
        undecodable.found(entryId, failure)
      }
      return null
    }
    return OutboxEntry(
      id = entryId,
      key = key,
      payload = decoded.getOrThrow(),
      status = OutboxStatus(status, cause),
      attempts = attempts,
      lastError = lastError,
      reverted = reverted,
      retryAt = retryAt?.let { Instant.fromEpochMilliseconds(it) },
      committed = committed,
      sentAt = sentAt?.let { Instant.fromEpochMilliseconds(it) },
      reply = reply,
      rejectKey = rejectKey,
    )
  }
}

private val QUEUED = OutboxStatus.Queued.storedName
private val SENDING = OutboxStatus.Sending.storedName
