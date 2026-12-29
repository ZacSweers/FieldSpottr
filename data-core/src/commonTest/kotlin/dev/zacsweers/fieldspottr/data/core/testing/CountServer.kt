// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.testing

import dev.zacsweers.fieldspottr.data.core.Fetched
import dev.zacsweers.fieldspottr.data.core.InMemoryQueryStore
import dev.zacsweers.fieldspottr.data.core.KeepsStored
import dev.zacsweers.fieldspottr.data.core.QueryStore
import kotlinx.coroutines.CompletableDeferred

/** What a count query stores: [count] completions, as of the server's [version]. */
internal data class Counted(val count: Int, val version: Int)

/** The stored count, or null when nothing is stored. */
internal fun InMemoryQueryStore<Counted>.count(): Int? = data.value?.value?.count

/**
 * Adds one completion to the stored count, as a write's row edit does. It keeps the fetch time and
 * the version.
 */
internal fun InMemoryQueryStore<Counted>.addCompletion() {
  update { it?.copy(value = it.value.copy(count = it.value.count + 1)) }
}

/** A failed request, with the server [version] it read. */
internal class ServerFailure(val version: Int) : Exception("The request failed at version $version")

/** What a test's failing write or save throws from its block. */
internal class WriteFailure : Exception("The write failed")

/**
 * A point where a coroutine parks until the test opens it. [waiting] tells whether one is parked
 * there now, so a schedule test offers the step that opens the gate only when the engine has
 * reached it.
 */
internal class Gate {
  private val opened = CompletableDeferred<Unit>()

  var waiting = false
    private set

  /** Opens the gate for good. A coroutine parked at it resumes when its dispatcher next runs. */
  fun open() {
    opened.complete(Unit)
  }

  /** Returns once the gate is open. It doesn't suspend when the gate is open already. */
  suspend fun pass() {
    waiting = true
    try {
      opened.await()
    } finally {
      waiting = false
    }
  }
}

/** When a held request reads the server. */
internal enum class Read {
  /** As it's sent, so it misses what changes while it waits. */
  OnSend,
  /**
   * As the test calls [HeldRequest.read] or [HeldRequest.release], so it holds what changed while
   * it waited.
   */
  OnRelease,
}

/**
 * A fake server that counts completions. Each completion raises [count] and [version]. A row edit
 * never changes a version, so a stored version tells which server state an answer came from. A
 * request answers at once, unless the test held it with [hold] or set [holdEvery].
 */
internal class CountServer {
  var count = 0
    private set

  var version = 0
    private set

  /**
   * When set, the server also holds every request that no [hold] call claims, reading as it says.
   */
  var holdEvery: Read? = null

  private val holds = ArrayDeque<HeldRequest>()
  private val arrived = ArrayList<HeldRequest>()

  fun complete() {
    count++
    version++
  }

  fun answer(): Counted = Counted(count, version)

  /** Holds the next request, or the next one for [key], until the test releases or fails it. */
  @IgnorableReturnValue
  fun hold(read: Read, key: Any? = null): HeldRequest =
    HeldRequest(read, key).also { holds.addLast(it) }

  /** The request for [key] that has arrived and waits to read the server, if any. */
  fun waitingToRead(key: Any?): HeldRequest? = arrived.firstOrNull {
    it.key == key && it.awaitsRead
  }

  /** The request for [key] that has read the server and waits to answer, if any. */
  fun waitingToAnswer(key: Any?): HeldRequest? = arrived.firstOrNull {
    it.key == key && it.awaitsAnswer
  }

  suspend fun respond(key: Any? = null): Counted {
    val claimed = holds.firstOrNull { it.key == null || it.key == key }
    val held =
      if (claimed != null) {
        holds.remove(claimed)
        claimed
      } else {
        val read = holdEvery ?: return answer()
        HeldRequest(read, key)
      }
    arrived += held
    return held.respond(this)
  }
}

/**
 * A request that waits until the test lets it go on. It passes two gates: it reads the server at
 * the first and answers at the second. [release] and [fail] open both, and a schedule test opens
 * them one at a time with [read] and [answer].
 */
internal class HeldRequest(read: Read, val key: Any?) {
  private val readGate = Gate()
  private val answerGate = Gate()
  private var fails = false

  init {
    if (read == Read.OnSend) {
      readGate.open()
    }
  }

  /** Whether the request has arrived and waits to read the server. */
  val awaitsRead: Boolean
    get() = readGate.waiting

  /** Whether the request has read the server and waits to answer. */
  val awaitsAnswer: Boolean
    get() = answerGate.waiting

  /** Lets the request read the server now. It then waits to answer. */
  fun read() {
    readGate.open()
  }

  /** Lets a request that has read the server answer with what it read. */
  fun answer() {
    answerGate.open()
  }

  fun release() {
    readGate.open()
    answerGate.open()
  }

  /** Fails the request with a [ServerFailure] that holds the version it read. */
  fun fail() {
    fails = true
    release()
  }

  suspend fun respond(server: CountServer): Counted {
    readGate.pass()
    val answer = server.answer()
    answerGate.pass()
    if (fails) {
      throw ServerFailure(answer.version)
    }
    return answer
  }
}

/**
 * A store whose next write waits until [release], like a slow database transaction. With
 * [holdEvery], each write waits for its own [release].
 */
internal class HeldWriteStore(private val rows: InMemoryQueryStore<Counted>) :
  QueryStore<Counted> by rows {
  private var gate: Gate? = null

  /** When true, every write waits for a [release] call. */
  var holdEvery = false

  /** Whether a write waits for [release] now. */
  val waiting: Boolean
    get() = gate?.waiting == true

  fun holdNextWrite() {
    gate = Gate()
  }

  fun release() {
    gate?.open()
  }

  override suspend fun writeFetched(fetched: Fetched<Counted>, keepsStored: KeepsStored) {
    if (holdEvery && gate == null) {
      gate = Gate()
    }
    gate?.pass()
    gate = null
    rows.writeFetched(fetched, keepsStored)
  }
}
