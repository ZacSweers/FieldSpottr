// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.testing

import dev.zacsweers.fieldspottr.data.core.EntryId
import dev.zacsweers.fieldspottr.data.core.InMemoryOutboxStores
import dev.zacsweers.fieldspottr.data.core.OperationState
import dev.zacsweers.fieldspottr.data.core.Outbox
import dev.zacsweers.fieldspottr.data.core.OutboxKey
import dev.zacsweers.fieldspottr.data.core.OutboxOperation
import dev.zacsweers.fieldspottr.data.core.OutboxOrdering
import dev.zacsweers.fieldspottr.data.core.OutboxStatus
import dev.zacsweers.fieldspottr.data.core.impl.keysSuperseding
import dev.zacsweers.fieldspottr.data.core.impl.rowsFollowed
import dev.zacsweers.fieldspottr.data.core.impl.timersHeld
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.builtins.serializer

/**
 * One entry a schedule may enqueue: its line, whether it supersedes a waiting entry before it on
 * that line, and its reject key.
 */
internal class EntrySpec(
  val line: Int = 0,
  val supersedes: Boolean = false,
  val rejectKey: String? = null,
) {
  /** The line's number, `s` when it supersedes or `k` when it doesn't, then the reject key. */
  override fun toString(): String =
    "$line" +
      if (supersedes) {
        "s"
      } else {
        "k"
      } +
      (rejectKey ?: "")

  companion object {
    /** The entry that [toString] wrote as [text]. */
    fun parse(text: String): EntrySpec {
      val line = text.takeWhile { it.isDigit() }
      val rest = text.drop(line.length)
      return EntrySpec(
        line = line.toInt(),
        supersedes = rest.first() == 's',
        rejectKey = rest.drop(1).ifEmpty { null },
      )
    }
  }
}

/** How much an [OutboxWorld] may do in one schedule. */
internal class OutboxConfig(
  /** The entries, enqueued in this order. */
  val entries: List<EntrySpec>,
  /** How many waiting entries the caller may discard. */
  val discards: Int = 0,
  /** How many times the network may drop. */
  val drops: Int = 0,
  /** How many times the owner may stop and a new one start over the same rows. */
  val restarts: Int = 0,
  /** Whether the network is up at the start. */
  val online: Boolean = true,
) {
  override fun toString(): String =
    "entries=${entries.joinToString(",")} discards=$discards drops=$drops restarts=$restarts " +
      "online=$online"
}

/**
 * One outbox whose inserts, sends and head reads wait for the schedule, with the checks every
 * schedule must pass.
 *
 * Every insert parks before it stores its row and every send parks before it's delivered. The first
 * head read on a line after one of its sends parks with what it read, so a schedule can change the
 * rows while the drain holds an old read. Other head reads don't park. The steps are in
 * [outboxActions].
 *
 * Sends never fail, so no entry retries or backs off, and a schedule needs no time to pass.
 * [checkEnd] checks that.
 *
 * The store never throws and has one writer, and an insert parks only before it stores its row. So
 * a row's own enqueue always starts the drain of its line, and no schedule here depends on the
 * watcher starting one for a changed head.
 *
 * These rules were first written from the engine's behavior. Each one below names the public
 * sentence that states it, where one does. Of the 20 rules, 9 have a public sentence that says the
 * same, 8 ask for more than their sentence says, 2 have none and 1 differs from its sentence. The
 * checks don't carry these numbers.
 * 1. A line has at most one send in flight. (`OutboxListener`)
 * 2. A line first sends its entries in the order they were enqueued. (README "Ordering, retries and
 *    cancellation", `OutboxEntry.key`)
 * 3. The server gets an entry at most once, also after a restart. (`Outbox`, README "Delivery";
 *    both allow a repeat after a crash or a failed status write, and the rule allows none)
 * 4. An entry's revert runs at most once. (`OutboxEntry.reverted`, `DataScope.outbox`; they say
 *    once for each time the change was applied, and the rule says once per entry)
 * 5. An entry's apply runs at most once. (`DataScope.outbox`, `Outbox.enqueue`; they say when apply
 *    runs, and the rule adds that it never runs twice. No world here retries a failed entry, which
 *    is when it runs again)
 * 6. No entry is both delivered and reverted. (`Outbox.discard`; it covers a discard, and the rule
 *    covers every revert)
 * 7. No send starts while offline. (`Outbox`, `RetryPolicy.exponential`)
 * 8. Only the caller or the next entry on the line discards an entry, and the next entry does so
 *    only when both supersede. (README "Ordering, retries and cancellation",
 *    `OutboxStatus.Discarded`)
 * 9. Once a superseding entry is stored, a superseding entry right before it on the line no longer
 *    waits, when the same owner enqueued both. (`OutboxOrdering.Supersede`)
 * 10. A `Keyed` entry between two superseding ones shields the older one, so both superseding
 *     entries send. (`OutboxOrdering.Supersede`, README "Ordering, retries and cancellation") The
 *     KDoc says to discard "the previous waiting superseding entry" on the key, which can mean the
 *     older one here, while the README says to drop only "the waiting one before it", as the rule
 *     does.
 * 11. At most one unsettled entry holds a reject key, across all lines. (`Outbox.enqueue`)
 * 12. A rejected call never applies its change and stores no row. (`Outbox.enqueue`,
 *     `CommandRejectedException`)
 * 13. A call is rejected at once while the insert of the reject key's holder is still in flight.
 *     (`Outbox.enqueue`; it speaks of stored rows, and the rule adds a holder with no row yet)
 * 14. While an entry waits, some step can move it. A call behind a rejected one gets its turn. (no
 *     public sentence; a check that waiting work can always move)
 * 15. At the end every accepted entry was delivered or reverted. (`OutboxOperation.stored`; it says
 *     a stored change will send, and the rule adds the revert and that no entry is left over)
 * 16. At the end the outbox holds no superseding entry, timer or followed row, and an hour passing
 *     changes nothing. (no public sentence; a check that finished work leaves nothing behind)
 * 17. An entry that's discarded while a drain holds an old read of it is reverted and never sent.
 *     (`Outbox.discard`; it fails once the drainer has "taken" the entry, and the rule adds that a
 *     read alone doesn't take it)
 * 18. No failure handler hears of a rejection, a supersession or a discard. (`Outbox.enqueue`; it
 *     says so for a rejection only)
 * 19. A new owner sends what the last one left, also an entry whose send was cut off.
 *     (`OutboxOperation`, `OutboxStatus.Sending`)
 * 20. Two lines can send at the same time. (`OutboxStore`)
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class OutboxWorld(
  private val test: TestScope,
  private val scope: CoroutineScope,
  val config: OutboxConfig,
) {
  private val factory =
    test.testDataScopeFactory(clock = test.testClock(START), online = config.online)
  val rows =
    HeldOutboxStore(InMemoryOutboxStores().open(Rows.name, String.serializer())).apply {
      holdInserts = true
    }

  private val count = config.entries.size
  private val sends = arrayOfNulls<Gate>(count)
  val applied = IntArray(count)
  val attempts = IntArray(count)
  val delivered = IntArray(count)
  val reverted = IntArray(count)

  /** Each entry's first attempt, in the order they started. */
  private val firstAttempts = ArrayList<Int>()

  /** Whether a send started while the network was down. */
  private var sentOffline = false

  private val handleFailures = ArrayList<Throwable>()
  private val operations = ArrayList<OutboxOperation>()

  /** The owner each entry was enqueued under, counted from 0. */
  private val enqueuedUnder = ArrayList<Int>()

  private var owners = 0
  private var owner = newOwner()
  private var outbox = newOutbox()
  private var discards = 0
  private var drops = 0

  val online: Boolean
    get() = factory.online.value

  private fun newOwner(): CoroutineScope =
    CoroutineScope(scope.coroutineContext + Job(scope.coroutineContext.job))

  private fun newOutbox(): Outbox<String> =
    factory
      .create(owner, setOf(Rows.sender(store = rows, send = ::send)))
      .outbox(
        Rows,
        apply = { payload, _ -> applied[indexOf(payload)]++ },
        revert = { payload, _ -> reverted[indexOf(payload)]++ },
        onFailure = { handleFailures += it },
      )

  private fun payloadOf(entry: Int): String = "e$entry"

  private fun indexOf(payload: String): Int = payload.removePrefix("e").toInt()

  private suspend fun send(payload: String, @Suppress("UNUSED_PARAMETER") id: EntryId) {
    val entry = indexOf(payload)
    if (attempts[entry]++ == 0) {
      firstAttempts += entry
    }
    if (!online) {
      sentOffline = true
    }
    val gate = Gate()
    sends[entry] = gate
    gate.pass()
    rows.keyOf(payload)?.let(rows::holdNextHead)
    delivered[entry]++
  }

  /** The row key of [line], once an entry on it reached its insert. */
  private fun keyOf(line: Int): String? =
    config.entries.indices
      .filter { config.entries[it].line == line }
      .firstNotNullOfOrNull { rows.keyOf(payloadOf(it)) }

  fun canEnqueue(entry: Int): Boolean = operations.size == entry

  fun enqueue(entry: Int) {
    val spec = config.entries[entry]
    val ordering =
      if (spec.supersedes) {
        OutboxOrdering.Supersede("k${spec.line}")
      } else {
        OutboxOrdering.Keyed("k${spec.line}")
      }
    operations += outbox.enqueue(payloadOf(entry), ordering, spec.rejectKey)
    enqueuedUnder += owners
    // A call in flight with the same reject key turns this one away before `enqueue` returns. A
    // stored row rejects it later, once its command runs.
    if (rejected(entry)) {
      rejectedAtCall += entry
    }
  }

  /** The entries that a call in flight rejected. A stored row rejected the other rejected ones. */
  val rejectedAtCall = HashSet<Int>()

  fun insertWaits(entry: Int): Boolean = rows.insertWaiting(payloadOf(entry))

  fun insert(entry: Int) {
    rows.releaseInsert(payloadOf(entry))
  }

  fun sendWaits(entry: Int): Boolean = sends[entry]?.waiting == true

  fun deliver(entry: Int) {
    sends[entry]?.open()
  }

  fun headWaits(line: Int): Boolean = keyOf(line)?.let(rows::headWaiting) == true

  fun head(line: Int) {
    keyOf(line)?.let(rows::releaseHead)
  }

  fun statusOf(entry: Int): OutboxStatus? = rows.statusOf(payloadOf(entry))

  /** Whether [entry]'s call was rejected for its reject key. */
  fun rejected(entry: Int): Boolean =
    operations.getOrNull(entry)?.stored?.state?.value is OperationState.Failed

  /** How many lines hold an entry that a newer one may supersede. */
  val keysSuperseding: Int
    get() = outbox.keysSuperseding

  /** Whether a drain holds a head read that found no row while a row waits on [line]. */
  fun holdsEmptyReadBesideARow(line: Int): Boolean =
    keyOf(line)?.let(rows::headWaitingIsEmpty) == true &&
      config.entries.indices.any {
        config.entries[it].line == line && statusOf(it) == OutboxStatus.Queued
      }

  fun canDiscard(entry: Int): Boolean =
    discards < config.discards &&
      entry < operations.size &&
      enqueuedUnder[entry] == owners &&
      statusOf(entry) == OutboxStatus.Queued

  /** The entries the caller discarded. */
  val callerDiscarded = HashSet<Int>()

  /** Whether the owner stopped and a new one started. */
  val restarted: Boolean
    get() = owners > 0

  fun discard(entry: Int) {
    discards++
    callerDiscarded += entry
    val _ = outbox.discard(operations[entry].id)
  }

  fun canDrop(): Boolean = online && drops < config.drops

  fun drop() {
    drops++
    factory.online.value = false
  }

  fun reconnect() {
    factory.online.value = true
  }

  /** A restart waits for the inserts in flight, so every stored row was stored by a live owner. */
  fun canRestart(): Boolean =
    owners < config.restarts && config.entries.indices.none { insertWaits(it) }

  fun restart() {
    owner.cancel()
    test.runCurrent()
    owners++
    owner = newOwner()
    outbox = newOutbox()
  }

  /** Cleans up once the world's scope is cancelled: a cancel can't reach an insert in flight. */
  fun close() {
    rows.releaseInserts()
  }

  fun enabled(): List<String> = actions.filter { it.enabled(this) }.map { it.name }

  private val actions = outboxActions(config)

  private fun letter(state: OperationState): Char =
    when (state) {
      OperationState.Succeeded -> 's'
      is OperationState.Failed -> 'f'
      OperationState.Cancelled -> 'c'
      else -> 'p'
    }

  /**
   * What a test and the Lean model can both see: the network, how many lines hold a superseding
   * entry, then for each entry its row's status (`-` while it has none, `q` queued, `s` sending,
   * `t` sent, `d` discarded, `f` failed), how often it was applied, attempted, delivered and
   * reverted, and the states of its stored handle and its own handle.
   */
  fun observe(): String = buildString {
    append(
      if (online) {
        "up"
      } else {
        "down"
      }
    )
    append(" map=").append(outbox.keysSuperseding)
    for (entry in 0 until count) {
      append(" e").append(entry).append('=')
      append(
        when (statusOf(entry)) {
          null -> '-'
          OutboxStatus.Queued -> 'q'
          OutboxStatus.Sending -> 's'
          OutboxStatus.Sent -> 't'
          OutboxStatus.Discarded -> 'd'
          else -> 'f'
        }
      )
      append(applied[entry]).append(attempts[entry]).append(delivered[entry])
      append(reverted[entry])
      val operation = operations.getOrNull(entry)
      if (operation == null) {
        append("--")
      } else {
        append(letter(operation.stored.state.value)).append(letter(operation.state.value))
      }
    }
  }

  /** The checks that hold after every step. */
  fun checkStep() {
    factory.assertNoFailures()
    check(handleFailures.isEmpty()) { "a handle failed: $handleFailures" }
    check(!sentOffline) { "a send started while the network was down" }
    for (entry in 0 until count) {
      check(delivered[entry] <= 1) { "entry $entry was delivered ${delivered[entry]} times" }
      check(reverted[entry] <= 1) { "entry $entry was reverted ${reverted[entry]} times" }
      check(delivered[entry] + reverted[entry] <= 1) { "entry $entry was delivered and reverted" }
      check(applied[entry] <= 1) { "entry $entry was applied ${applied[entry]} times" }
    }
    val lines = config.entries.map { it.line }.distinct()
    for (line in lines) {
      val onLine = config.entries.indices.filter { config.entries[it].line == line }
      check(onLine.count { sendWaits(it) } <= 1) { "line $line has two sends in flight" }
      val order = firstAttempts.filter { it in onLine }
      check(order == order.sorted()) { "line $line first sent its entries in the order $order" }
      // Only the caller or the next entry on the line discards an entry, and the next one only when
      // both supersede
      for (entry in onLine) {
        if (statusOf(entry) == OutboxStatus.Discarded && entry !in callerDiscarded) {
          val next = onLine.firstOrNull { it > entry }
          val superseded =
            next != null &&
              config.entries[entry].supersedes &&
              config.entries[next].supersedes &&
              statusOf(next) != null
          check(superseded) { "entry $entry was discarded and nothing superseded it" }
        }
      }
      // An entry that supersedes discards the waiting one before it that did the same, when the
      // same owner stored both
      for ((earlier, later) in onLine.zipWithNext()) {
        val both = config.entries[earlier].supersedes && config.entries[later].supersedes
        val sameOwner = later < operations.size && enqueuedUnder[earlier] == enqueuedUnder[later]
        if (both && sameOwner && statusOf(later) != null) {
          check(statusOf(earlier) != OutboxStatus.Queued) {
            "entry $earlier still waits though entry $later superseded it"
          }
        }
      }
    }
    for (key in config.entries.mapNotNull { it.rejectKey }.distinct()) {
      val holders =
        config.entries.indices.filter {
          config.entries[it].rejectKey == key && statusOf(it)?.isSettled == false
        }
      check(holders.size <= 1) { "entries $holders hold the reject key $key together" }
    }
    val pending = (0 until count).any { statusOf(it)?.isSettled == false }
    if (pending) {
      // The caller's own steps don't count. A line that never sends would pass while a discard is
      // on offer.
      val callers = setOf("drop", "restart")
      val moving =
        enabled().filter {
          !it.startsWith("enqueue") && !it.startsWith("discard") && it !in callers
        }
      check(moving.isNotEmpty()) {
        "an entry waits and no step would move it: ${observe()} ${enabled()}"
      }
    }
  }

  /** The checks once no step is left: every entry is done and the outbox holds nothing. */
  fun checkEnd() {
    for (entry in 0 until count) {
      val stored = operations[entry].stored.state.value
      if (stored is OperationState.Failed) {
        check(applied[entry] == 0 && statusOf(entry) == null) { "rejected entry $entry left a row" }
      } else {
        check(delivered[entry] + reverted[entry] == 1) {
          "entry $entry was neither delivered nor reverted: ${observe()}"
        }
      }
    }
    check(outbox.keysSuperseding == 0) { "a line still holds a superseding entry: ${observe()}" }
    check(outbox.timersHeld == 0) { "a timer is left" }
    check(outbox.rowsFollowed == 0) { "a followed row is left" }
    val before = observe()
    test.advanceTimeBy(1.hours)
    test.runCurrent()
    check(observe() == before && enabled().isEmpty()) {
      "time passing changed a finished schedule from $before to ${observe()} ${enabled()}"
    }
  }

  companion object {
    val START = Instant.fromEpochSeconds(1_700_000_000)
    val Rows = OutboxKey<String>("rows")
  }
}

/**
 * The steps of an [OutboxWorld], in a fixed order that `OutboxLines.lean` lists the same way.
 * `enqueue` calls the outbox, `insert` lets the row be stored, `send` lets a send in flight finish,
 * and `head` lets a drain go on with the head it read after a send. `discard` is the caller's
 * discard, `drop` and `reconnect` move the network, and `restart` stops the owner and starts a new
 * one over the same rows.
 */
internal fun outboxActions(config: OutboxConfig): List<ScheduleAction<OutboxWorld>> = buildList {
  for (entry in config.entries.indices) {
    add(ScheduleAction("enqueue$entry", { it.canEnqueue(entry) }, { it.enqueue(entry) }))
    add(ScheduleAction("insert$entry", { it.insertWaits(entry) }, { it.insert(entry) }))
    add(ScheduleAction("send$entry", { it.sendWaits(entry) }, { it.deliver(entry) }))
    add(ScheduleAction("discard$entry", { it.canDiscard(entry) }, { it.discard(entry) }))
  }
  for (line in config.entries.map { it.line }.distinct().sorted()) {
    add(ScheduleAction("head$line", { it.headWaits(line) }, { it.head(line) }))
  }
  add(ScheduleAction("drop", { it.canDrop() }, { it.drop() }))
  add(ScheduleAction("reconnect", { !it.online }, { it.reconnect() }))
  add(ScheduleAction("restart", { it.canRestart() }, { it.restart() }))
}
