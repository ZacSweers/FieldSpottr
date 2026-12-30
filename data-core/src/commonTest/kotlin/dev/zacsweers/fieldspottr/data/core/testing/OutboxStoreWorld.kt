// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.testing

import dev.zacsweers.fieldspottr.data.core.DataScope
import dev.zacsweers.fieldspottr.data.core.EntryId
import dev.zacsweers.fieldspottr.data.core.Operation
import dev.zacsweers.fieldspottr.data.core.OperationState
import dev.zacsweers.fieldspottr.data.core.Outbox
import dev.zacsweers.fieldspottr.data.core.OutboxBacklog
import dev.zacsweers.fieldspottr.data.core.OutboxEntry
import dev.zacsweers.fieldspottr.data.core.OutboxKey
import dev.zacsweers.fieldspottr.data.core.OutboxOperation
import dev.zacsweers.fieldspottr.data.core.OutboxStatus
import dev.zacsweers.fieldspottr.data.core.PermanentFailure
import dev.zacsweers.fieldspottr.data.core.RetryPolicy
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent

/** How much an [OutboxStoreWorld] may do in one schedule, and the retry policy it runs under. */
internal class StoreConfig(
  /** How many entries the caller enqueues, all on the default line. */
  val entries: Int,
  val maxAttempts: Int = 3,
  val delay: Duration = 10.seconds,
  /** How far one `tick` moves time at most. A shorter tick stops in the middle of a wait. */
  val tick: Duration = delay,
  /** Sends that may fail for now. */
  val fails: Int = 0,
  /** Sends the server may reject for good. */
  val rejects: Int = 0,
  /** Enqueues whose insert may throw. */
  val lostInserts: Int = 0,
  /** Enqueues whose apply may throw. */
  val lostApplies: Int = 0,
  /** Failed sends whose retry delay the store may fail to write. */
  val lostWaits: Int = 0,
  /** Attaches at which the store may fail to mark an owed entry committed. */
  val lostCommits: Int = 0,
  /** How often the owner may stop. A new owner can always start. */
  val stops: Int = 0,
  val retries: Int = 0,
  val discards: Int = 0,
  /** Whether the caller retries and discards only on an owner after the first. */
  val callsOnLaterOwnerOnly: Boolean = false,
  /** Calls to `Outbox.operation` on an owner after the first. */
  val reattaches: Int = 0,
) {
  init {
    require(entries > 0) { "A world needs an entry" }
  }

  /** The bounds in the words `OutboxStoreGraph.lean` prints a world's header in. */
  override fun toString(): String =
    "entries=$entries maxAttempts=$maxAttempts delay=${delay.inWholeSeconds} " +
      "tick=${tick.inWholeSeconds} fails=$fails " +
      "rejects=$rejects lostInserts=$lostInserts lostApplies=$lostApplies lostWaits=$lostWaits " +
      "lostCommits=$lostCommits stops=$stops retries=$retries discards=$discards " +
      "reattaches=$reattaches"
}

/** What the world's apply callback throws when a step says so. */
internal class ApplyFailure(entry: Int) : Exception("the apply of entry $entry failed")

/**
 * The steps of an [OutboxStoreWorld] with [config]'s bounds, in the order a schedule tries them.
 */
internal fun storeActions(config: StoreConfig): List<ScheduleAction<OutboxStoreWorld>> = buildList {
  for (entry in 0 until config.entries) {
    add(ScheduleAction("enqueue$entry", { it.canEnqueue(entry) }, { it.enqueue(entry) }))
    add(
      ScheduleAction("enqueueLost$entry", { it.canEnqueueLost(entry) }, { it.enqueueLost(entry) })
    )
    add(
      ScheduleAction(
        "enqueueUnapplied$entry",
        { it.canEnqueueUnapplied(entry) },
        { it.enqueueUnapplied(entry) },
      )
    )
    add(ScheduleAction("accept$entry", { it.sendWaits(entry) }, { it.accept(entry) }))
    add(ScheduleAction("fail$entry", { it.canFail(entry) }, { it.fail(entry) }))
    add(ScheduleAction("failLost$entry", { it.canFailLost(entry) }, { it.failLost(entry) }))
    add(ScheduleAction("reject$entry", { it.canReject(entry) }, { it.reject(entry) }))
    add(ScheduleAction("retry$entry", { it.canRetry(entry) }, { it.retry(entry) }))
    add(ScheduleAction("discard$entry", { it.canDiscard(entry) }, { it.discard(entry) }))
    add(ScheduleAction("reattach$entry", { it.canReattach(entry) }, { it.reattach(entry) }))
  }
  add(ScheduleAction("tick", { it.canTick() }, { it.tick() }))
  add(ScheduleAction("stop", { it.canStop() }, { it.stop() }))
  add(ScheduleAction("start", { !it.running }, { it.start() }))
  add(ScheduleAction("attach", { it.canAttach() }, { it.attach() }))
  add(
    ScheduleAction("attachUncommitted", { it.canAttachUncommitted() }, { it.attachUncommitted() })
  )
}

/**
 * One plain outbox over a store that can fail a write, under an owner that can stop and start
 * again, with the rules a caller can rely on checked after every step.
 *
 * The rules come from `data-core/README.md` and the KDoc of the public outbox API. None comes from
 * the engine's code. Numbers up to 27 are the rules of [OutboxRetryWorld], checked here again where
 * they apply. The rules of this world:
 * 28. An `insert` that throws stores nothing. The revert runs once, both handles fail, the handle's
 *     failure handler hears the store's error, no `entryQueued` is reported and nothing is sent.
 *     (`Outbox.enqueue`, `OutboxStore.insert`, `OutboxOperation`, `DataScope.outbox`)
 * 29. An `apply` that throws stores nothing and runs no revert. Both handles fail, and the handle's
 *     failure handler hears the error. (`DataScope.outbox`, `OutboxOperation`)
 * 30. Every request for an entry carries the same id, also after a restart.
 *     (`OutboxKey.Plain.sender`)
 * 31. The server takes an entry once at most. The docs name a failed status write and a crash as
 *     the causes of a second delivery, and this world has neither. (`Outbox`, README "Delivery")
 * 32. If the write of a retry delay fails, the entry still waits: no send starts before the
 *     deadline while the owner lives. The outbox writes the delay again before the entry sends, so
 *     the caller's store has taken a write of it by then. (`Outbox`)
 * 33. When the owner stops, every unsettled handle settles Cancelled, a settled handle keeps its
 *     outcome, stored entries stay, and no revert runs. (`Outbox`, `OutboxOperation`)
 * 34. A send the stop cut off reports `sendEnd` with `Cancelled`. (`OutboxListener.SendOutcome`)
 * 35. A new owner's sender sends the stored entries with no handle attached, oldest first. An entry
 *     that was in flight sends again. Failed and sent entries don't. (`Outbox`,
 *     `OutboxListener.SendOutcome`)
 * 36. A stored backoff outlives the stop. The new owner sends the entry at its deadline and no
 *     sooner, or at once when the deadline has passed. (`OutboxEntry.retryAt`)
 * 37. The new owner reports no `entryQueued` for a stored entry. For an entry that wasn't in flight
 *     at the stop, its send numbers go on from the failed sends before. (`OutboxListener`)
 * 38. Attaching a handle runs no `apply` for stored entries. (`DataScope.outbox`)
 * 39. An entry that fails for good with no handle attached reaches the sender's failure handler
 *     once, and its revert runs once when a handle attaches. An entry sent with no handle attached
 *     stays stored and uncommitted, and is committed when a handle attaches, with no `apply` and no
 *     second request. The handle settles the entries that waited for it oldest first. (`Outbox`,
 *     `OutboxEntry.isOwed`, `OutboxEntry.committed`)
 * 40. `operation(id)` on a later owner follows a stored entry to its outcome. It settles Cancelled
 *     for an id that was never stored, and fails for an entry that failed. For an entry that failed
 *     under the same owner its failure carries the send's exception. For one that failed under an
 *     earlier owner it carries the stored text and not the exception. (`Outbox.operation`,
 *     `Outbox`)
 * 41. On a later owner, `retry` of a failed entry applies the change again, resets its attempts and
 *     sends it. `discard` removes a failed entry with no second revert. (`Outbox.retry`,
 *     `Outbox.discard`)
 * 44. A commit that fails sends no second request. The commit runs again after a backoff, and a
 *     later entry's commit waits behind it. (`Outbox`, README "Delivery milestones")
 * 45. While no owner runs the backlog is `Empty`. A new owner's backlog counts the stored entries.
 *     (`DataScope.Factory.backlog`, `OutboxBacklog`)
 * 46. With a handle attached, a sent entry is committed: `entryCommitted` reports it once and the
 *     store no longer lists it. (`OutboxListener.entryCommitted`, `OutboxEntry.isDone`)
 * 55. A store's error reaches a failure handler, and never the factory's while the sender and the
 *     handle have their own. The sender's handler hears a retry delay that couldn't be written,
 *     since the drain makes that write. (`DataScope.Factory`, `OutboxKey.Plain.sender`)
 *
 * Numbers 42 and 43 are a reject key and a superseding entry after a restart. The docs word each
 * two ways, so they wait for the owner's answer and have no check.
 *
 * The world keeps its own account of what those rules say, as [OutboxRetryWorld] does, and compares
 * it with what a caller can see: the rows of the caller's own store, `Outbox.entries`, the handles,
 * the requests the server got, the apply and revert calls, the failure handlers, the listener, the
 * backlog and the scheduler. No check reads the engine's own state.
 *
 * Where the docs are silent the world checks nothing:
 * - After a retry delay's write failed, the entry's row and the backlog have no expected value
 *   until its next send starts. The docs give that send a time it can't start before and none it
 *   must start by, so [tick] keeps moving time until it starts. The owner doesn't stop meanwhile.
 * - After a stop cut a send off, the docs don't say whether the row stays Sending, whether the send
 *   counts as failed, or which number the next send reports. The row's status has no expected value
 *   until the entry sends again, and the caller doesn't discard it before then, since a discard
 *   fails for an entry the drainer has taken. Its failed sends have no expected value from then on,
 *   and it can't fail for now again, since the docs don't say whether that would be its last
 *   attempt.
 * - A commit that failed runs again after a backoff whose length the docs don't give. At the
 *   instant it failed the entry is still uncommitted. Once time has moved, the entry may or may not
 *   be committed, until the schedule ends or a handle attaches again. The only commit a plain
 *   outbox can fail is the store's write that marks an owed entry committed when a handle attaches,
 *   so that's the one this world fails. An optimistic store's own commit isn't in this world.
 * - The docs don't say whether the sender's or the handle's failure handler hears the store's error
 *   when a commit can't be written as a handle attaches. Rule 55 takes either.
 * - `operation(id)` for a sent or discarded entry has no expected outcome, since the docs let the
 *   store prune such an entry at any time. Its handle still settles, which rule 18 checks once no
 *   step is left.
 * - The docs don't say whether the sender's failure handler hears a failure that will retry, or the
 *   second failure of a retried entry. It may hear each of those once or not at all. It hears the
 *   failure that ends an entry for the first time once, and nothing that no send threw.
 * - `Outbox.retry` lets an entry "the drain has already picked to send next" go ahead of a retried
 *   older one. A caller can't see what the drain picked. The world allows it for the next send of
 *   the first entry in line when an owner runs, nothing is in flight and that entry sits out no
 *   wait, and for no other send.
 *
 * Four checks ask for more than a public sentence says. Each waits for the owner's word:
 * - With a handle attached and nothing failing, the commit is done within the step in which the
 *   server takes the entry: `entryCommitted` reported it and the store no longer lists it (rule
 *   46). The README says only that a sent entry "can still wait for its local commit".
 * - A commit that failed doesn't run again in the same instant (rule 44). The `Outbox` KDoc says it
 *   "retries locally with backoff" and gives the backoff no least length.
 * - A commit that failed has run again an hour later, when a schedule ends (rule 44). The docs give
 *   the backoff no greatest length either, so an hour is this world's own bound.
 * - The sender's failure handler hears a retry delay that couldn't be written (rule 55).
 *   `OutboxKey.Plain.sender` says its handler "hears the drain's failures", and this world takes
 *   that write to be the drain's.
 *
 * The world never fails the write that marks an entry sent or failed. What follows either is an
 * open question for the owner.
 *
 * One rule failed on the engine in one case. The world leaves that case out until the owner decides
 * which side changes, and checks the rule everywhere else:
 * - Rule 39 after `replay("enqueue0", "enqueue1", "stop", "start", "accept0", "attach")`. Entry 0
 *   was sent with no handle attached, and entry 1 is in flight when the handle attaches. The handle
 *   should commit entry 0 as it attaches. The same holds for the revert of an entry that failed
 *   with no handle, after `replay("enqueue0", "enqueue1", "stop", "start", "reject0", "attach")`.
 *   The world doesn't take that last step: no handle attaches while a send is in flight and an
 *   entry waits for its commit or its revert.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class OutboxStoreWorld(
  private val test: TestScope,
  private val scope: CoroutineScope,
  val config: StoreConfig,
) {
  private val stores = FailingOutboxStores()
  private val listeners = RecordingEventListeners()
  private val scheduler = RecordingOutboxScheduler()
  private val factoryHeard = TestFailures()
  private val clock = test.testClock(START)
  private val factory =
    DataScope.Factory(
      onFailure = factoryHeard,
      stores = stores,
      scheduler = scheduler,
      clock = clock,
      retry = RetryPolicy(maxAttempts = config.maxAttempts) { config.delay },
      listeners = listeners,
    )

  private val count = config.entries

  // What the caller's own code saw

  /** How often each entry's change was applied and reverted. */
  private val applied = IntArray(count)
  private val reverted = IntArray(count)

  /** The requests the server got for each entry, and how many of them it took. */
  private val requests = IntArray(count)
  private val delivered = IntArray(count)

  /** The ids the server got with each entry's requests. */
  private val ids = Array(count) { HashSet<EntryId>() }

  /** The entries whose sends started, in that order. */
  private val started = ArrayList<Int>()
  private var startsChecked = 0

  private val gates = arrayOfNulls<Gate>(count)
  private val answers = arrayOfNulls<Throwable>(count)
  private val senderHeard = ArrayList<Throwable>()
  private val handleHeard = ArrayList<Throwable>()

  /** What the next apply throws. */
  private var applyThrows: ApplyFailure? = null
  private val applyFailures = ArrayList<ApplyFailure>()

  /** Every rule the current step broke, each with what the world saw. */
  private val broken = ArrayList<String>()

  /** The rows of the caller's store that aren't done, as `OutboxStore.entries` gives them. */
  private var rows: List<OutboxEntry<String>> = emptyList()

  /** `Outbox.entries` of the handle attached now, or null before its first list. */
  private var listed: List<OutboxEntry<String>>? = null
  private var backlog: OutboxBacklog? = null

  // The owner

  private var ownerJob: Job? = null
  private var data: DataScope? = null
  private var outbox: Outbox<String>? = null

  /** How many owners have started, the running one included. */
  private var owners = 0

  /** Whether an owner runs, so its sender sends. */
  val running: Boolean
    get() = ownerJob != null

  /** Whether the running owner has a handle for the outbox. */
  val attached: Boolean
    get() = outbox != null

  // What the rules say

  private enum class Stage {
    /** The caller hasn't enqueued it yet. */
    NotCalled,

    /** Its insert or its apply threw, so nothing is stored. */
    Dropped,

    /** Stored and not done: it waits, sends or sits out a backoff. */
    Pending,
    Failed,
    Sent,
    Discarded,
  }

  /** Where a sent entry's commit stands. */
  private enum class Commit {
    /** The entry isn't sent. */
    None,

    /** No handle is attached, so the entry stays stored and uncommitted. */
    Owed,

    /** A handle is attached and nothing failed, so the entry is committed. */
    Done,

    /**
     * The commit failed at this instant, or waits behind one that did. A failed commit runs again
     * after a backoff, so the entry is uncommitted until time moves.
     */
    Held,

    /**
     * The commit failed, or waits behind one that did, and time has moved since. The docs don't say
     * how long the backoff is, so it may have run again.
     */
    Unknown,
  }

  private sealed interface Expect {
    data object Unsettled : Expect

    data object Succeeded : Expect

    data object Cancelled : Expect

    /** Failed with [cause] somewhere in its cause chain. */
    class FailedWith(val cause: Throwable) : Expect

    /** Failed, with a cause the docs don't name. */
    data object Failed : Expect

    /**
     * Failed under an earlier owner, so the failure carries the stored [text] and not [original],
     * the exception the send threw.
     */
    class FailedWithText(val text: String?, val original: Throwable?) : Expect

    /** The docs don't say. */
    data object Unknown : Expect
  }

  private class Followed(
    val name: String,
    val entry: Int,
    val handle: Operation,
    var expect: Expect,
    /** The rule that asks for [expect]. */
    var rule: Int,
    /** Whether every outcome of this handle is rule 40's, as for one from `operation(id)`. */
    val reattached: Boolean = false,
  )

  private val stage = Array(count) { Stage.NotCalled }

  /** Each entry's failed sends since its enqueue or its requeue, as `attempts` counts them. */
  private val failures = IntArray(count)

  /** When each entry's wait ends, or null while it has none. */
  private val waitUntil = arrayOfNulls<Instant>(count)
  private val appliesDue = IntArray(count)
  private val revertsDue = IntArray(count)

  /** The entries that failed for good with no handle attached. A handle reverts them. */
  private val revertOwed = BooleanArray(count)
  private val commit = Array(count) { Commit.None }

  /** The entries whose retry delay the store failed to write, until their next send starts. */
  private val waitLost = BooleanArray(count)

  /** The entries a stop cut off in flight, until their next send starts. */
  private val cutOff = BooleanArray(count)

  /** The entries whose failed sends the docs no longer give, since a stop cut one of them off. */
  private val attemptsUnknown = BooleanArray(count)

  /** The send events each entry must have reported first, in order. */
  private val sendsDue = Array(count) { ArrayList<String>() }

  /** Whether [sendsDue] is every send event, or only the ones before the docs stop saying. */
  private val sendsKnown = BooleanArray(count) { true }

  /** The `entryQueued` and `entryDiscarded` events each entry must have reported. */
  private val lifeDue = Array(count) { ArrayList<String>() }

  /** The entries that failed for good before, so a later failure is the second of a retried one. */
  private val failedBefore = BooleanArray(count)

  /** The entries the server took, in that order. */
  private val accepted = ArrayList<Int>()

  /** The rule that set each entry's deadline: 1, 32 after a lost write, 36 across a restart. */
  private val waitRule = IntArray(count) { 1 }

  /** The rule behind each entry's apply count: 26, 13 or 41 after a retry, 38 after an attach. */
  private val applyRule = IntArray(count) { 26 }

  /** The rule behind each entry's revert count: 7, 28, 39, 13 or 15. */
  private val revertRule = IntArray(count) { 7 }

  /** The rule by which each failed entry failed: 5 for the attempt limit, 6 for a rejection. */
  private val failRule = IntArray(count) { 6 }

  /** The rule behind where each entry's commit stands: 46, 39 or 44. */
  private val commitRule = IntArray(count) { 46 }

  /** The rule by which nothing of each dropped entry is stored: 28 or 29. */
  private val droppedRule = IntArray(count) { 28 }

  /** The rule by which each discarded entry went. */
  private val goneRule = IntArray(count) { 15 }

  /** The rule by which the last step lets the first entry in line send. */
  private var moved = 3

  /** The entries whose last requeue was a `retry` on a later owner, which rule 41 covers. */
  private val retriedLater = BooleanArray(count)

  /** For each entry, the older retried entries that it may send ahead of. */
  private val mayPass = Array(count) { HashSet<Int>() }
  private val followed = ArrayList<Followed>()
  private val operations = ArrayList<OutboxOperation>()

  /**
   * One failed send, and how often the sender's failure handler may hear of it: once for the
   * failure that ends an entry for the first time, and once or not at all where the docs are
   * silent.
   */
  private class SendFailure(
    val entry: Int,
    val cause: Throwable,
    val least: Int,
    val rules: List<Int>,
  )

  /** Every send that failed, oldest first. */
  private val sendFailures = ArrayList<SendFailure>()

  /** The exception that failed each entry for good last, and the owner it failed under. */
  private val failedWith = arrayOfNulls<Throwable>(count)
  private val failedUnder = IntArray(count)

  /**
   * Where [FailingOutboxStores.updates] stood when each entry's retry delay couldn't be written.
   */
  private val waitLostAt = IntArray(count)

  /** One revert call: its entry, and how many events the listener had heard before it. */
  private class Reverted(val entry: Int, val heardBefore: Int)

  /** Every revert call, oldest first. */
  private val revertLog = ArrayList<Reverted>()

  /**
   * The entries that waited for the handle that attached in this step, oldest first, with where
   * [revertLog] and the listener's events stood before it. Null in every other step.
   */
  private var settledAtAttach: List<Int>? = null
  private var revertsBeforeAttach = 0
  private var heardBeforeAttach = 0

  private var fails = 0
  private var rejects = 0
  private var lostInserts = 0
  private var lostApplies = 0
  private var lostWaits = 0
  private var lostCommits = 0
  private var stops = 0
  private var retries = 0
  private var discards = 0
  private var reattaches = 0

  /** Things a schedule did or reached, for a test's covers. */
  val seen = HashSet<String>()

  init {
    startOwner()
    attachHandle()
    val stored = stores.delegate.open(Faults.name, Faults.serializer)
    val _ = scope.launch { stored.entries().collect { rows = it } }
    val _ = scope.launch { factory.backlog.collect { backlog = it } }
  }

  private fun startOwner() {
    val job = Job(scope.coroutineContext.job)
    ownerJob = job
    data =
      factory.create(
        CoroutineScope(scope.coroutineContext + job),
        setOf(Faults.sender(onFailure = { senderHeard += it }, send = ::send)),
      )
    owners++
  }

  private fun attachHandle() {
    val handle =
      checkNotNull(data)
        .outbox(
          Faults,
          apply = { payload, _ ->
            applied[indexOf(payload)]++
            val failure = applyThrows
            if (failure != null) {
              applyThrows = null
              throw failure
            }
          },
          revert = { payload, _ ->
            val entry = indexOf(payload)
            reverted[entry]++
            revertLog += Reverted(entry, listeners.of("outbox ${Faults.name}").size)
          },
          onFailure = { handleHeard += it },
        )
    outbox = handle
    listed = null
    val owner = CoroutineScope(scope.coroutineContext + checkNotNull(ownerJob))
    val _ = owner.launch { handle.entries.collect { listed = it } }
  }

  private fun handle(): Outbox<String> = checkNotNull(outbox) { "No handle is attached" }

  private fun now(): Instant = clock.now()

  private fun payloadOf(entry: Int): String = "e$entry"

  private fun indexOf(payload: String): Int = payload.removePrefix("e").toInt()

  private fun inFlight(entry: Int): Boolean = gates[entry]?.waiting == true

  /** Whether [entry] sits out a wait that hasn't ended. */
  private fun waits(entry: Int): Boolean = waitUntil[entry]?.let { it > now() } == true

  /**
   * Whether [entry]'s wait is one the store failed to write and its deadline has passed. The docs
   * don't say when it sends.
   */
  private fun late(entry: Int): Boolean =
    stage[entry] == Stage.Pending && waitLost[entry] && !waits(entry) && !inFlight(entry)

  /**
   * The world's server. It counts the request, parks until a step answers it, and then takes the
   * entry or throws what the step chose. A stop cancels a request that is parked here.
   */
  private suspend fun send(payload: String, id: EntryId) {
    val entry = indexOf(payload)
    requests[entry]++
    ids[entry] += id
    started += entry
    if (!running) {
      broken += "rule 33: entry $entry sent while no owner ran"
    }
    val until = waitUntil[entry]
    if (until != null && now() < until) {
      broken += "rule ${waitRule[entry]}: entry $entry sent ${until - now()} before its wait ended"
    }
    if (waitLost[entry]) {
      seen += "an entry sent again after a retry delay that couldn't be written"
      val rewritten =
        stores.updates.drop(waitLostAt[entry]).any { it.id == id && it.retryAt != null }
      if (!rewritten) {
        broken +=
          "rule 32: entry $entry sent again and the store never took the retry delay that " +
            "couldn't be written"
      }
    }
    if (cutOff[entry]) {
      seen += "an entry that a stop cut off sent again"
    }
    if (!attached) {
      seen += "an entry sent with no handle attached"
    }
    waitUntil[entry] = null
    waitLost[entry] = false
    cutOff[entry] = false
    if (sendsKnown[entry]) {
      sendsDue[entry] += "send #${failures[entry] + 1}"
    }
    val gate = Gate()
    gates[entry] = gate
    gate.pass()
    val answer = answers[entry]
    answers[entry] = null
    if (answer != null) {
      throw answer
    }
    delivered[entry]++
  }

  private fun settle(entry: Int, outcome: Expect, rule: Int) {
    for (handle in followed) {
      if (handle.entry == entry && handle.expect == Expect.Unsettled) {
        handle.expect = outcome
        if (!handle.reattached) {
          handle.rule = rule
        }
      }
    }
  }

  /** Notes that the listener must have heard the send of [entry] end with [number], [outcome]. */
  private fun sendEnded(entry: Int, number: Int, outcome: String) {
    if (sendsKnown[entry]) {
      sendsDue[entry] += "sent #$number $outcome"
    }
  }

  // Steps

  fun canEnqueue(entry: Int): Boolean = attached && operations.size == entry

  /** The caller enqueues [entry]. Rule 26: its change is applied once and its row stored. */
  fun enqueue(entry: Int) {
    stage[entry] = Stage.Pending
    appliesDue[entry]++
    lifeDue[entry] += "queued"
    moved = 3
    if (owners > 1) {
      seen += "a later owner took a new entry"
    }
    val operation = handle().enqueue(payloadOf(entry))
    operations += operation
    followed += Followed("enqueue$entry", entry, operation, Expect.Unsettled, 1)
    followed += Followed("stored$entry", entry, operation.stored, Expect.Succeeded, 26)
  }

  fun canEnqueueLost(entry: Int): Boolean = canEnqueue(entry) && lostInserts < config.lostInserts

  /** The caller enqueues [entry] and the store's insert throws. Rule 28. */
  fun enqueueLost(entry: Int) {
    lostInserts++
    stores.failNext(StoreWrite.Insert)
    stage[entry] = Stage.Dropped
    droppedRule[entry] = 28
    appliesDue[entry]++
    revertsDue[entry]++
    revertRule[entry] = 28
    val operation = handle().enqueue(payloadOf(entry))
    operations += operation
    followed += Followed("enqueue$entry", entry, operation, Expect.Failed, 28)
    followed += Followed("stored$entry", entry, operation.stored, Expect.Failed, 28)
  }

  fun canEnqueueUnapplied(entry: Int): Boolean =
    canEnqueue(entry) && lostApplies < config.lostApplies

  /** The caller enqueues [entry] and its apply throws. Rule 29. */
  fun enqueueUnapplied(entry: Int) {
    lostApplies++
    val failure = ApplyFailure(entry)
    applyThrows = failure
    applyFailures += failure
    stage[entry] = Stage.Dropped
    droppedRule[entry] = 29
    // The call that threw. Nothing is reverted.
    appliesDue[entry]++
    applyRule[entry] = 29
    revertRule[entry] = 29
    val operation = handle().enqueue(payloadOf(entry))
    operations += operation
    followed += Followed("enqueue$entry", entry, operation, Expect.Failed, 29)
    followed += Followed("stored$entry", entry, operation.stored, Expect.Failed, 29)
    seen += "an apply threw"
  }

  fun sendWaits(entry: Int): Boolean = inFlight(entry)

  /** The commit of an entry the server takes now: behind a failed one it has no known time. */
  private fun commitOnAccept(entry: Int) {
    if (!attached) {
      commit[entry] = Commit.Owed
      commitRule[entry] = 39
    } else if (accepted.any { commit[it] == Commit.Held }) {
      commit[entry] = Commit.Held
      commitRule[entry] = 44
      seen += "an entry was sent in the instant a commit before it failed"
    } else if (accepted.any { commit[it] == Commit.Unknown }) {
      commit[entry] = Commit.Unknown
      commitRule[entry] = 44
      seen += "an entry was sent while a commit before it had failed"
    } else {
      commit[entry] = Commit.Done
      commitRule[entry] = 46
    }
    accepted += entry
  }

  /** The server takes [entry]. */
  fun accept(entry: Int) {
    stage[entry] = Stage.Sent
    sendEnded(entry, failures[entry] + 1, "Accepted")
    settle(entry, Expect.Succeeded, 18)
    commitOnAccept(entry)
    moved = 3
    if (failedBefore[entry]) {
      seen += "a retried entry was sent"
    }
    gates[entry]?.open()
  }

  /** The docs don't say whether a send that a stop cut off counts, so what a failure does. */
  fun canFail(entry: Int): Boolean =
    inFlight(entry) && fails < config.fails && !attemptsUnknown[entry]

  /** The request for [entry] fails for now. Rules 1 and 5. */
  fun fail(entry: Int) {
    fails++
    val failure = NetworkFailure(entry, requests[entry])
    answers[entry] = failure
    val attempt = failures[entry] + 1
    failures[entry] = attempt
    if (attempt >= config.maxAttempts) {
      failRule[entry] = 5
      failed(entry, failure)
      seen += "an entry ran out of attempts"
    } else {
      waitUntil[entry] = now() + config.delay
      waitRule[entry] = 1
      sendEnded(entry, attempt, "RetryScheduled")
      sendFailures += SendFailure(entry, failure, least = 0, rules = listOf(7))
      seen += "a send failed and its entry waited"
    }
    gates[entry]?.open()
  }

  fun canFailLost(entry: Int): Boolean =
    canFail(entry) && lostWaits < config.lostWaits && failures[entry] + 1 < config.maxAttempts

  /** The request for [entry] fails for now, and the store fails to write its delay. Rule 32. */
  fun failLost(entry: Int) {
    fails++
    lostWaits++
    stores.failNext(StoreWrite.Wait)
    val failure = NetworkFailure(entry, requests[entry])
    answers[entry] = failure
    val attempt = failures[entry] + 1
    failures[entry] = attempt
    waitUntil[entry] = now() + config.delay
    waitRule[entry] = 32
    waitLost[entry] = true
    waitLostAt[entry] = stores.updates.size
    sendEnded(entry, attempt, "RetryScheduled")
    sendFailures += SendFailure(entry, failure, least = 0, rules = listOf(7))
    gates[entry]?.open()
  }

  fun canReject(entry: Int): Boolean = inFlight(entry) && rejects < config.rejects

  /** The server rejects [entry] for good. Rule 6. */
  fun reject(entry: Int) {
    rejects++
    val failure = PermanentFailure("the server rejected entry $entry")
    answers[entry] = failure
    failures[entry]++
    failRule[entry] = 6
    failed(entry, failure)
    seen += "the server rejected an entry"
    gates[entry]?.open()
  }

  /** Rules 7 and 39: [entry] fails for good, and a handle reverts it now or when one attaches. */
  private fun failed(entry: Int, failure: Throwable) {
    sendEnded(entry, failures[entry], "Failed")
    val least =
      if (failedBefore[entry]) {
        seen += "a retried entry failed again"
        0
      } else {
        1
      }
    val heardRules =
      if (attached) {
        listOf(7)
      } else {
        listOf(7, 39)
      }
    sendFailures += SendFailure(entry, failure, least, heardRules)
    failedWith[entry] = failure
    failedUnder[entry] = owners
    stage[entry] = Stage.Failed
    if (attached) {
      revertsDue[entry]++
      revertRule[entry] =
        if (failedBefore[entry]) {
          13
        } else {
          7
        }
      settle(entry, Expect.FailedWith(failure), 7)
    } else {
      revertOwed[entry] = true
      seen += "an entry failed with no handle attached"
    }
    failedBefore[entry] = true
    moved = 8
  }

  private fun nextDeadline(): Instant? =
    (0 until count)
      .filter { stage[it] == Stage.Pending && waits(it) }
      .mapNotNull { waitUntil[it] }
      .minOrNull()

  fun canTick(): Boolean =
    nextDeadline() != null ||
      (running && (0 until count).any(::late)) ||
      (0 until count).any { commit[it] == Commit.Held }

  /**
   * Time passes up to the next deadline, and no further than the world's tick. With no deadline
   * left, time moves by one tick after a commit failed, so its backoff may have ended. Once a
   * deadline the store failed to write has passed, time moves by the policy's delay, until the
   * entry sends.
   */
  fun tick() {
    val held = (0 until count).filter { commit[it] == Commit.Held }
    for (entry in held) {
      commit[entry] = Commit.Unknown
    }
    val deadline = nextDeadline()
    if (deadline == null) {
      if (held.isEmpty()) {
        seen += "a wait that couldn't be written ran past its deadline"
        test.advanceTimeBy(config.delay)
      } else {
        seen += "time passed after a commit failed"
        test.advanceTimeBy(config.tick)
      }
      return
    }
    if (deadline - now() > config.tick) {
      seen += "a tick stopped in the middle of a wait"
      test.advanceTimeBy(config.tick)
      return
    }
    val first = (0 until count).first { waitUntil[it] == deadline }
    moved =
      if (waitRule[first] == 1) {
        2
      } else {
        waitRule[first]
      }
    if (!running) {
      seen += "a stored wait ended while no owner ran"
    }
    test.advanceTimeBy(deadline - now())
  }

  /** The docs don't say what a new owner does with a retry delay that was never written. */
  fun canStop(): Boolean = running && stops < config.stops && (0 until count).none { waitLost[it] }

  /** The owner stops. Rules 33 and 34. */
  fun stop() {
    stops++
    for (handle in followed) {
      if (handle.expect == Expect.Unsettled) {
        handle.expect = Expect.Cancelled
        seen += "a stop cancelled a handle"
      }
      // A stop cancels the unsettled handles only, so a settled one keeps its outcome
      if (!handle.reattached) {
        handle.rule = 33
      }
    }
    for (entry in 0 until count) {
      if (inFlight(entry)) {
        sendEnded(entry, failures[entry] + 1, "Cancelled")
        sendsKnown[entry] = false
        cutOff[entry] = true
        attemptsUnknown[entry] = true
        seen += "the owner stopped during a send"
      }
      if (stage[entry] == Stage.Pending && waits(entry)) {
        seen += "the owner stopped during a wait"
      }
      if (commit[entry] == Commit.Unknown) {
        seen += "the owner stopped after a failed commit may have run again"
      }
      // The drain that may have picked this entry is gone
      mayPass[entry].clear()
      if (commit[entry] == Commit.Held) {
        // No time has passed since the commit failed, so it can't have run again
        commit[entry] = Commit.Owed
        seen += "the owner stopped in the instant a commit failed"
      }
      if (stage[entry] == Stage.Pending) {
        revertRule[entry] = 33
      }
    }
    checkNotNull(ownerJob).cancel()
    ownerJob = null
    data = null
    outbox = null
    listed = null
  }

  /** A new owner starts with the sender and no handle. Rules 35 to 37 and 45. */
  fun start() {
    for (entry in 0 until count) {
      if (stage[entry] == Stage.Pending && waitUntil[entry] != null) {
        waitRule[entry] = 36
        seen +=
          if (waits(entry)) {
            "an owner started during a stored wait"
          } else {
            "an owner started after a stored wait ended"
          }
        if (waits(entry) && checkNotNull(waitUntil[entry]) - now() < config.delay) {
          seen += "an owner started partway through a stored wait"
        }
      }
    }
    val head = (0 until count).firstOrNull { stage[it] == Stage.Pending }
    moved =
      if (head != null && waitUntil[head] != null && !waits(head)) {
        // Its stored deadline passed while no owner ran, so it sends at once
        36
      } else {
        35
      }
    startOwner()
  }

  /** Whether a handle's attach is the case of rule 39 that the class KDoc leaves out. */
  private fun attachLeftOut(): Boolean =
    (0 until count).any(::inFlight) &&
      (0 until count).any {
        revertOwed[it] || commit[it] == Commit.Owed || commit[it] == Commit.Unknown
      }

  fun canAttach(): Boolean = running && !attached && !attachLeftOut()

  fun canAttachUncommitted(): Boolean =
    canAttach() &&
      lostCommits < config.lostCommits &&
      (0 until count).any { commit[it] == Commit.Owed } &&
      (0 until count).none { revertOwed[it] }

  /**
   * The owner's repository attaches its handle, and the store fails the first write that marks an
   * owed entry committed. Rule 44. Every owed commit waits behind that one, so none runs in this
   * instant. No revert is owed here, since the docs don't say whether a revert waits too.
   */
  fun attachUncommitted() {
    lostCommits++
    stores.failNext(StoreWrite.Commit)
    for (entry in 0 until count) {
      applyRule[entry] = 38
      if (commit[entry] == Commit.Owed) {
        commit[entry] = Commit.Held
        commitRule[entry] = 44
      }
    }
    attachHandle()
  }

  /** The owner's repository attaches its handle. Rules 38 and 39. */
  fun attach() {
    val waited = (0 until count).filter { revertOwed[it] || commit[it] == Commit.Owed }
    settledAtAttach = waited
    revertsBeforeAttach = revertLog.size
    heardBeforeAttach = listeners.of("outbox ${Faults.name}").size
    if (waited.count { revertOwed[it] } > 1) {
      seen += "a handle attached with two reverts owed"
    }
    if (waited.any { revertOwed[it] } && waited.any { commit[it] == Commit.Owed }) {
      seen += "a handle attached with a revert and a commit owed"
    }
    for (entry in 0 until count) {
      applyRule[entry] = 38
      if (revertOwed[entry]) {
        revertOwed[entry] = false
        revertsDue[entry]++
        revertRule[entry] = 39
        seen += "a handle attached with a revert owed"
      }
      if (commit[entry] == Commit.Owed || commit[entry] == Commit.Unknown) {
        seen +=
          if (commit[entry] == Commit.Owed) {
            "a handle attached with a commit owed"
          } else {
            "a handle attached after a commit had failed"
          }
        commit[entry] = Commit.Done
        commitRule[entry] = 39
      }
    }
    attachHandle()
  }

  private fun mayCall(): Boolean = attached && (owners > 1 || !config.callsOnLaterOwnerOnly)

  fun canRetry(entry: Int): Boolean =
    mayCall() && stage[entry] == Stage.Failed && retries < config.retries

  /** The caller retries the failed [entry]. Rules 12, 13, 21 and 41. */
  fun retry(entry: Int) {
    retries++
    stage[entry] = Stage.Pending
    failures[entry] = 0
    attemptsUnknown[entry] = false
    // A handle was attached when it failed, or attached since, so its revert has run
    appliesDue[entry]++
    retriedLater[entry] = owners > 1
    applyRule[entry] =
      if (owners > 1) {
        seen += "a failed entry was retried on a later owner"
        41
      } else {
        13
      }
    moved = 21
    // Rule 21: the drain may already have picked the first entry in line, if it could send. It
    // can't have picked one while a request is with the server or no owner runs.
    val first = (0 until count).firstOrNull { it != entry && stage[it] == Stage.Pending }
    if (
      first != null && first > entry && running && (0 until count).none(::inFlight) && !waits(first)
    ) {
      mayPass[first] += entry
      seen += "a retry found a later entry that the drain may have picked"
    }
    val operation = handle().retry(operations[entry].id)
    followed += Followed("retry$entry", entry, operation, Expect.Unsettled, 12)
  }

  /**
   * The docs don't say whether an entry that a stop cut off counts as taken by the drainer until it
   * sends again, so whether a discard of it works.
   */
  fun canDiscard(entry: Int): Boolean =
    mayCall() &&
      discards < config.discards &&
      !waitLost[entry] &&
      !cutOff[entry] &&
      (stage[entry] == Stage.Failed || (stage[entry] == Stage.Pending && !inFlight(entry)))

  /** The caller discards [entry], which failed or hasn't been taken for sending. Rules 15, 41. */
  fun discard(entry: Int) {
    discards++
    if (stage[entry] == Stage.Pending) {
      revertsDue[entry]++
      revertRule[entry] = 15
      seen += "a waiting entry was discarded"
    } else {
      // A handle was attached when it failed, or attached since, so its revert has run
      seen += "a failed entry was discarded"
      if (owners > 1) {
        revertRule[entry] = 41
        seen += "a failed entry was discarded on a later owner"
      }
    }
    goneRule[entry] =
      if (owners > 1) {
        41
      } else {
        15
      }
    stage[entry] = Stage.Discarded
    waitUntil[entry] = null
    lifeDue[entry] += "discarded"
    settle(entry, Expect.Cancelled, 15)
    moved = 15
    val operation = handle().discard(operations[entry].id)
    followed += Followed("discard$entry", entry, operation, Expect.Succeeded, goneRule[entry])
  }

  fun canReattach(entry: Int): Boolean =
    attached && owners > 1 && reattaches < config.reattaches && entry < operations.size

  /** The caller asks a later owner's handle for [entry]'s operation by id. Rule 40. */
  fun reattach(entry: Int) {
    reattaches++
    val expect =
      when (stage[entry]) {
        Stage.Pending -> {
          seen += "a handle reattached to an entry that wasn't sent yet"
          Expect.Unsettled
        }
        Stage.Failed -> {
          seen += "a handle reattached to a failed entry"
          val original = failedWith[entry]
          if (failedUnder[entry] == owners && original != null) {
            seen += "a handle reattached to an entry that failed under the same owner"
            Expect.FailedWith(original)
          } else {
            val status = rowOf(entry)?.status as? OutboxStatus.Failed
            Expect.FailedWithText(status?.cause, original)
          }
        }
        Stage.Dropped -> {
          seen += "a handle reattached to an id that was never stored"
          Expect.Cancelled
        }
        else -> Expect.Unknown
      }
    val operation = handle().operation(operations[entry].id)
    followed += Followed("reattach$entry", entry, operation, expect, 40, reattached = true)
  }

  fun enabled(): List<String> = actions.filter { it.enabled(this) }.map { it.name }

  private val actions = storeActions(config)

  // What a caller can see

  private fun letter(state: OperationState): Char =
    when (state) {
      OperationState.Succeeded -> 's'
      is OperationState.Failed -> 'f'
      OperationState.Cancelled -> 'c'
      else -> 'p'
    }

  /**
   * What a caller can see, in the words the Lean model's `observe` uses: the seconds since the
   * start, the owner (`off`, `on` with the sender only, `att` with a handle) and the backlog, then
   * for each entry its row in the caller's store (`-` when it isn't listed, `q` queued, `s`
   * sending, `f` failed, `d` sent and not committed) with its failed sends and the second a backoff
   * that still runs ends, the requests the server got and took, the apply and revert calls, how
   * often `entryCommitted` reported it, and the state of each of its handles.
   *
   * A `?` stands for something the docs don't say, as the class KDoc lists.
   */
  fun observe(): String = "t=${(now() - START).inWholeSeconds} ${state()}"

  /** [observe] without the time. */
  private fun state(): String = buildString {
    append(
      when {
        attached -> "att"
        running -> "on"
        else -> "off"
      }
    )
    append(' ')
    append(
      if (backlogDue() == null) {
        "?"
      } else {
        when (val state = backlog) {
          null -> "none"
          OutboxBacklog.Empty -> "empty"
          OutboxBacklog.Ready -> "ready"
          is OutboxBacklog.BackingOff -> "wait@${(state.until - START).inWholeSeconds}"
        }
      }
    )
    val heard = listeners.of("outbox ${Faults.name}")
    for (entry in 0 until count) {
      append(" e").append(entry).append('=')
      val row = rowOf(entry)
      val rowKnown = !waitLost[entry] && !cutOff[entry] && commit[entry] != Commit.Unknown
      if (!rowKnown) {
        append('?')
      } else if (row == null) {
        append('-')
      } else {
        append(
          when (row.status) {
            OutboxStatus.Queued -> 'q'
            OutboxStatus.Sending -> 's'
            is OutboxStatus.Failed -> 'f'
            OutboxStatus.Sent -> 'd'
            else -> 'x'
          }
        )
        if (row.status != OutboxStatus.Sent) {
          if (attemptsUnknown[entry]) {
            append('?')
          } else {
            append(row.attempts)
          }
        }
        val until = row.retryAt
        if (row.status == OutboxStatus.Queued && until != null && until > now()) {
          append('@').append((until - START).inWholeSeconds)
        }
      }
      append(" r").append(requests[entry]).append('/').append(delivered[entry])
      append(" a").append(applied[entry]).append('/').append(reverted[entry])
      append(" c")
      if (commit[entry] == Commit.Unknown) {
        append('?')
      } else {
        val id = operations.getOrNull(entry)?.id?.value
        append(heard.count { it == "committed $id" })
      }
      append(" h")
      for (handle in followed) {
        if (handle.entry == entry) {
          append(
            if (handle.expect == Expect.Unknown) {
              '?'
            } else {
              letter(handle.handle.state.value)
            }
          )
        }
      }
    }
  }

  private fun rowOf(entry: Int): OutboxEntry<String>? = rows.firstOrNull {
    it.payload == payloadOf(entry)
  }

  /** Notes that rule [number] doesn't hold. [report] then fails the step with every such note. */
  private fun rule(number: Int, holds: Boolean, message: () -> String) {
    rules(listOf(number), holds, message)
  }

  /** Notes that the rules [numbers], which ask for the same thing here, don't hold. */
  private fun rules(numbers: List<Int>, holds: Boolean, message: () -> String) {
    if (!holds) {
      val label =
        if (numbers.size == 1) {
          "rule"
        } else {
          "rules"
        }
      broken += "$label ${numbers.joinToString(", ")}: ${message()}"
    }
  }

  /** Fails with every rule the step broke, in the order the checks ran. */
  private fun report() {
    if (broken.isNotEmpty()) {
      val text = broken.joinToString("\n")
      broken.clear()
      error("$text\n${observe()}")
    }
  }

  private fun causes(failure: Throwable): Sequence<Throwable> =
    generateSequence(failure) { it.cause }

  /** Whether [failure] is, or wraps, an error the store threw. */
  private fun fromStore(failure: Throwable): Boolean = causes(failure).any { it is StoreFailure }

  /**
   * The backlog that rules 19 and 45 ask for, or null while a retry delay the store failed to write
   * leaves it open.
   */
  private fun backlogDue(): OutboxBacklog? {
    if (!running) {
      return OutboxBacklog.Empty
    }
    val head =
      (0 until count).firstOrNull { stage[it] == Stage.Pending } ?: return OutboxBacklog.Empty
    if (waitLost[head]) {
      return null
    }
    val until = waitUntil[head]
    if (until == null || until <= now()) {
      return OutboxBacklog.Ready
    }
    return OutboxBacklog.BackingOff(until)
  }

  /** The rules that say [entry], which isn't pending, gets no further send. */
  private fun sendsNoMoreRules(entry: Int): List<Int> =
    when (stage[entry]) {
      Stage.Dropped -> listOf(droppedRule[entry])
      Stage.Discarded -> listOf(goneRule[entry])
      Stage.Failed -> listOf(failRule[entry], 35)
      Stage.Sent ->
        if (commit[entry] == Commit.Done && commitRule[entry] == 46) {
          listOf(31)
        } else {
          listOf(31, commitRule[entry])
        }
      else -> listOf(18)
    }

  /** The rules by which a stored entry is still stored: 22, and 33 once an owner has stopped. */
  private fun keptRules(): List<Int> =
    if (stops > 0) {
      listOf(22, 33)
    } else {
      listOf(22)
    }

  /**
   * The rules behind [entry]'s stored failed sends: 1, and 33 once an owner has stopped. Rule 41
   * for an entry that a later owner's `retry` requeued and that hasn't failed since.
   */
  private fun countRules(entry: Int): List<Int> =
    if (retriedLater[entry] && failures[entry] == 0) {
      listOf(41)
    } else if (stops > 0) {
      listOf(1, 33)
    } else {
      listOf(1)
    }

  /** The row of [entry], which is stored and not done, by rules 1, 33 and 36. */
  private fun checkPendingRow(entry: Int, row: OutboxEntry<String>) {
    val sending = inFlight(entry)
    if (!cutOff[entry]) {
      val status =
        if (sending) {
          OutboxStatus.Sending
        } else {
          OutboxStatus.Queued
        }
      rule(1, row.status == status) { "entry $entry is ${row.status}, and should be $status" }
    }
    if (!attemptsUnknown[entry]) {
      rules(countRules(entry), row.attempts == failures[entry]) {
        "entry $entry counts ${row.attempts} failed sends, and should ${failures[entry]}"
      }
    }
    val until = waitUntil[entry]
    if (!sending && until != null && until > now()) {
      rule(waitRule[entry], row.retryAt == until) {
        "entry $entry waits until ${row.retryAt}, and should until $until"
      }
    }
  }

  /** The checks that hold after every step. */
  fun checkStep() {
    check()
    report()
  }

  private fun check() {
    for (failure in stores.thrown) {
      seen +=
        when (failure.write) {
          StoreWrite.Insert -> "an insert failed"
          StoreWrite.Wait -> "a retry delay couldn't be written"
          StoreWrite.Commit -> "a commit couldn't be written"
          else -> "a status write failed"
        }
    }

    // A step that asks the store to fail a write must see that write within the step. A failure
    // left armed would hit a later write, and the rule that breaks then would name the wrong step.
    if (stores.armed.isNotEmpty()) {
      broken += "the store never got the ${stores.armed} write that this world asked it to fail"
    }

    if (running && !attached && attachLeftOut()) {
      seen += "an attach was held back for the case left out of rule 39"
    }

    // Failure handlers
    val strays = factoryHeard.all.filterNot(::fromStore)
    rule(26, strays.isEmpty()) { "the factory's failure handler heard $strays" }
    val fromSends = senderHeard.filterNot(::fromStore)
    for (failure in sendFailures) {
      val times = fromSends.count { heard -> causes(heard).any { it === failure.cause } }
      rules(failure.rules, times in failure.least..1) {
        "the sender's failure handler heard $times times of ${failure.cause}, which failed " +
          "entry ${failure.entry}, and should ${failure.least} to 1 times"
      }
    }
    val unsent = fromSends.filter { heard ->
      sendFailures.none { failure -> causes(heard).any { it === failure.cause } }
    }
    rule(7, unsent.isEmpty()) { "the sender's failure handler heard $unsent, which no send threw" }

    // Store errors
    val misrouted = factoryHeard.all.filter(::fromStore)
    rule(55, misrouted.isEmpty()) {
      "the factory's failure handler heard $misrouted, and the sender and the handle have " +
        "handlers of their own"
    }
    for (thrown in stores.thrown) {
      val bySender = senderHeard.count { thrown in causes(it) }
      val byHandle = handleHeard.count { thrown in causes(it) }
      when (thrown.write) {
        StoreWrite.Wait ->
          rule(55, bySender > 0) {
            "the sender's failure handler never heard of the retry delay that couldn't be written"
          }
        StoreWrite.Commit ->
          rule(55, bySender + byHandle > 0) {
            "no failure handler heard of the commit that couldn't be written"
          }
        else -> {}
      }
    }
    val applyErrors = handleHeard.filter { heard -> causes(heard).any { it is ApplyFailure } }
    val insertErrors = handleHeard.filter { heard ->
      causes(heard).any { it is StoreFailure && it.write == StoreWrite.Insert }
    }
    rule(28, insertErrors.size >= lostInserts) {
      "the handle's failure handler heard $insertErrors after $lostInserts failed inserts"
    }
    rule(29, applyFailures.all { thrown -> applyErrors.any { thrown in causes(it) } }) {
      "the handle's failure handler heard $applyErrors after the applies threw $applyFailures"
    }
    val others = handleHeard.filterNot(::fromStore) - applyErrors.toSet()
    rule(26, others.isEmpty()) { "the handle's failure handler heard $others" }

    // Sends: one at a time, in order, and whenever the first entry in line can go
    for (entry in 0 until count) {
      rule(31, delivered[entry] <= 1) { "the server took entry $entry ${delivered[entry]} times" }
      rules(sendsNoMoreRules(entry), !inFlight(entry) || stage[entry] == Stage.Pending) {
        "entry $entry sends though it's ${stage[entry]}"
      }
      val id = operations.getOrNull(entry)?.id
      rule(30, ids[entry].all { it == id }) { "entry $entry was sent with the ids ${ids[entry]}" }
    }
    val orderRules =
      if (owners > 1) {
        listOf(3, 35)
      } else {
        listOf(3)
      }
    for (entry in started.subList(startsChecked, started.size)) {
      val older = (0 until entry).filter { stage[it] == Stage.Pending && it !in mayPass[entry] }
      val passed =
        if (older.any { failedBefore[it] }) {
          listOf(21)
        } else {
          orderRules
        }
      rules(passed, older.isEmpty()) { "entry $entry sent ahead of $older" }
      // Rule 21 lets the one send the drain had picked go first, and no later send
      mayPass[entry].clear()
    }
    startsChecked = started.size
    val pending = (0 until count).filter { stage[it] == Stage.Pending }
    val flying = pending.filter(::inFlight)
    rule(3, flying.size <= 1) { "the sends $flying are in flight together" }
    rule(33, running || (0 until count).none(::inFlight)) { "a send runs while no owner does" }
    if (running && flying.isEmpty() && pending.isNotEmpty()) {
      val head = pending.first()
      // The docs give a wait the store failed to write no time by which its entry must send
      if (!late(head)) {
        rule(moved, waits(head)) { "entry $head can send and nothing sends" }
      }
    }

    // Rows of the caller's store
    for (entry in 0 until count) {
      val row = rowOf(entry)
      when (stage[entry]) {
        Stage.Pending -> {
          rules(keptRules(), row != null) { "entry $entry isn't stored though it hasn't been sent" }
          if (row != null && !waitLost[entry]) {
            checkPendingRow(entry, row)
          }
        }
        Stage.Failed -> {
          rules(keptRules(), row != null) { "the failed entry $entry isn't stored" }
          if (row != null) {
            rule(failRule[entry], row.status is OutboxStatus.Failed) {
              "entry $entry is ${row.status}"
            }
            if (!attemptsUnknown[entry]) {
              rule(failRule[entry], row.attempts == failures[entry]) {
                "the failed entry $entry counts ${row.attempts} failed sends after " +
                  "${failures[entry]}"
              }
            }
            rule(39, row.reverted == !revertOwed[entry]) {
              "the failed entry $entry is stored with reverted=${row.reverted}"
            }
          }
        }
        Stage.Sent ->
          when (commit[entry]) {
            Commit.Done ->
              rule(commitRule[entry], row == null) {
                "the sent entry $entry is still stored as ${row?.status}, committed=" +
                  "${row?.committed}"
              }
            Commit.Owed ->
              rule(39, row != null && row.status == OutboxStatus.Sent && !row.committed) {
                "the entry $entry was sent with no handle attached, and its row is " +
                  "${row?.status}, committed=${row?.committed}"
              }
            Commit.Held ->
              rule(44, row != null && row.status == OutboxStatus.Sent && !row.committed) {
                "the commit of entry $entry failed and no time has passed, and its row is " +
                  "${row?.status}, committed=${row?.committed}"
              }
            else -> {}
          }
        Stage.Dropped ->
          rule(droppedRule[entry], row == null) { "entry $entry is stored though it was dropped" }
        Stage.Discarded ->
          rule(goneRule[entry], row == null) { "entry $entry is stored though it was discarded" }
        Stage.NotCalled -> {}
      }
    }

    // Outbox.entries of the attached handle
    if (attached) {
      val due = (0 until count).filter { stage[it] == Stage.Pending || stage[it] == Stage.Failed }
      val shown = listed?.map { indexOf(it.payload) }
      rule(22, shown == due) { "the handle lists the entries $shown, and should $due" }
    }

    // Apply and revert calls
    for (entry in 0 until count) {
      rule(applyRule[entry], applied[entry] == appliesDue[entry]) {
        "entry $entry was applied ${applied[entry]} times, and should ${appliesDue[entry]} times"
      }
      rule(revertRule[entry], reverted[entry] == revertsDue[entry]) {
        "entry $entry was reverted ${reverted[entry]} times, and should ${revertsDue[entry]} times"
      }
    }

    // Handles
    for (handle in followed) {
      val state = handle.handle.state.value
      val name = handle.name
      when (val expect = handle.expect) {
        Expect.Unsettled ->
          rule(handle.rule, state !is OperationState.Terminal) { "$name settled $state" }
        Expect.Succeeded ->
          rule(handle.rule, state == OperationState.Succeeded) { "$name is $state" }
        Expect.Cancelled ->
          rule(handle.rule, state == OperationState.Cancelled) { "$name is $state" }
        is Expect.FailedWith ->
          rule(
            handle.rule,
            state is OperationState.Failed && causes(state.cause).any { it === expect.cause },
          ) {
            "$name is $state, and should have failed with ${expect.cause}"
          }
        Expect.Failed ->
          rule(handle.rule, state is OperationState.Failed) {
            "$name is $state, and should have failed"
          }
        is Expect.FailedWithText -> {
          val text = expect.text
          val chain =
            if (state is OperationState.Failed) {
              causes(state.cause).toList()
            } else {
              emptyList()
            }
          rule(
            handle.rule,
            state is OperationState.Failed &&
              text != null &&
              chain.any { it.message?.contains(text) == true },
          ) {
            "$name is $state, and should have failed with the stored text '$text'"
          }
          rule(handle.rule, chain.none { it === expect.original }) {
            "$name carries ${expect.original}, which an earlier owner's send threw"
          }
        }
        Expect.Unknown -> {}
      }
    }

    // Backlog and scheduler
    val due = backlogDue()
    if (due != null) {
      val backlogRule =
        if (owners > 1 || !running) {
          45
        } else {
          19
        }
      rule(backlogRule, backlog == due) { "the backlog is $backlog, and should be $due" }
      if (due is OutboxBacklog.Waiting) {
        val told = scheduler.calls.lastOrNull()
        rule(25, told == due) { "the scheduler last heard $told, and should have heard $due" }
      }
    }

    // Listener
    val heard = listeners.of("outbox ${Faults.name}")
    val committed = ArrayList<Int>()
    for (event in heard) {
      if (event.startsWith("committed ")) {
        committed += operations.indexOfFirst { it.id.value == event.removePrefix("committed ") }
      }
    }
    for (entry in 0 until operations.size) {
      val id = operations[entry].id.value
      val own = heard.filter { id in it }.map { it.replace("$id ", "").replace(" $id", "") }
      val life = own.filter { it == "queued" || it == "discarded" }
      val lifeRule =
        when {
          stage[entry] == Stage.Dropped -> droppedRule[entry]
          owners > 1 -> 37
          else -> 24
        }
      rule(lifeRule, life == lifeDue[entry]) {
        "the listener heard $life of entry $entry, and should ${lifeDue[entry]}"
      }
      val sends = own.filter { it.startsWith("send ") || it.startsWith("sent ") }
      val owed = sendsDue[entry]
      val sendRule =
        when {
          owed.lastOrNull()?.endsWith("Cancelled") == true -> 34
          retriedLater[entry] -> 41
          owners > 1 -> 37
          else -> 20
        }
      if (sendsKnown[entry]) {
        rule(sendRule, sends == owed) {
          "the listener heard $sends of entry $entry, and should $owed"
        }
      } else {
        rule(sendRule, sends.take(owed.size) == owed) {
          "the listener heard $sends of entry $entry, and should have started with $owed"
        }
        rule(20, paired(sends.drop(owed.size), inFlight(entry))) {
          "the listener heard $sends of entry $entry, and each send should report one start " +
            "and one end with the same number"
        }
      }
      val commits = committed.count { it == entry }
      when (commit[entry]) {
        Commit.Done ->
          rule(commitRule[entry], commits == 1) {
            "the listener heard $commits commits of the sent entry $entry"
          }
        Commit.Unknown ->
          rule(44, commits <= 1) { "the listener heard $commits commits of entry $entry" }
        Commit.Held ->
          rule(44, commits == 0) {
            "the listener heard a commit of entry $entry in the instant its commit failed"
          }
        Commit.Owed ->
          rule(39, commits == 0) {
            "the listener heard a commit of entry $entry with no handle attached"
          }
        Commit.None ->
          rule(46, commits == 0) { "the listener heard a commit of the unsent entry $entry" }
      }
    }
    // Rule 39: a handle settles what waited for it oldest first, a revert or a commit alike. A
    // revert has no event of its own, so its place is the number of events heard before it.
    val waited = settledAtAttach
    settledAtAttach = null
    if (waited != null) {
      val places = ArrayList<Pair<Int, List<Int>>>()
      for (entry in waited) {
        val id = operations[entry].id.value
        val revert =
          revertLog.withIndex().drop(revertsBeforeAttach).firstOrNull { it.value.entry == entry }
        val commit =
          heard.withIndex().drop(heardBeforeAttach).firstOrNull { it.value == "committed $id" }
        if (revert != null) {
          places += entry to listOf(revert.value.heardBefore, 0, revert.index)
        } else if (commit != null) {
          places += entry to listOf(commit.index, 1, 0)
        }
      }
      // An entry with no place wasn't settled, which the counts above report
      if (places.size == waited.size) {
        val inOrder =
          places.zipWithNext().all { (earlier, later) ->
            val differ = earlier.second.zip(later.second).firstOrNull { it.first != it.second }
            differ != null && differ.first < differ.second
          }
        rule(39, inOrder) {
          "the handle settled the entries $waited that waited for it in another order: " +
            "reverts ${revertLog.drop(revertsBeforeAttach).map { it.entry }}, commits $committed"
        }
      }
    }
    // Rules 39 and 44: commits run in the order of the sends. The docs give two orders for an entry
    // that was sent after a newer one, so only pairs both orders agree on count.
    for ((position, later) in accepted.withIndex()) {
      for (earlier in accepted.subList(0, position)) {
        if (earlier < later && later in committed) {
          rules(
            listOf(39, 44),
            earlier in committed && committed.indexOf(earlier) < committed.indexOf(later),
          ) {
            "entry $later was committed ahead of entry $earlier, which was sent first: $committed"
          }
        }
      }
    }
  }

  /**
   * Whether [sends] is one `send #n` and then one `sent #n` with the same number for each send. The
   * last start stands alone only while a send is [inFlight].
   */
  private fun paired(sends: List<String>, inFlight: Boolean): Boolean {
    if ((sends.size % 2 == 1) != inFlight) {
      return false
    }
    for (index in sends.indices step 2) {
      val start = sends[index]
      if (!start.startsWith("send #")) {
        return false
      }
      val end = sends.getOrNull(index + 1)
      if (end != null && !end.startsWith("sent ${start.removePrefix("send ")} ")) {
        return false
      }
    }
    return true
  }

  /**
   * The checks once no step is left. Rule 18: every entry is done and every handle has settled.
   * Rule 44: a commit that failed has run again by then.
   */
  fun checkEnd() {
    // A failed commit runs again after a backoff the docs don't give. The hour is this world's own
    // bound, as the class KDoc tells.
    test.advanceTimeBy(1.hours)
    test.runCurrent()
    for (entry in 0 until count) {
      if ((commit[entry] == Commit.Unknown || commit[entry] == Commit.Held) && attached) {
        commit[entry] = Commit.Done
        commitRule[entry] = 44
      }
    }
    check()
    for (entry in 0 until count) {
      rule(18, stage[entry] != Stage.Pending && stage[entry] != Stage.NotCalled) {
        "entry $entry is still ${stage[entry]}"
      }
      val taken =
        if (stage[entry] == Stage.Sent) {
          1
        } else {
          0
        }
      rule(18, delivered[entry] == taken) {
        "the server took the ${stage[entry]} entry $entry ${delivered[entry]} times"
      }
    }
    // Also a handle whose outcome the docs leave open: it has one by now
    for (handle in followed) {
      rule(18, handle.handle.state.value is OperationState.Terminal) {
        "${handle.name} never settled"
      }
    }
    val before = state()
    test.advanceTimeBy(1.hours)
    test.runCurrent()
    rule(18, state() == before && enabled().isEmpty()) {
      "an hour changed a finished schedule from $before to ${state()} ${enabled()}"
    }
    report()
  }

  companion object {
    val START = Instant.fromEpochSeconds(1_700_000_000)
    val Faults = OutboxKey<String>("faults")
  }
}
