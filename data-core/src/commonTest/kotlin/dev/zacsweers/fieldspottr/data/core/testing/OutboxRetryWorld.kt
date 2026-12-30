// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.testing

import dev.zacsweers.fieldspottr.data.core.CommandRejectedException
import dev.zacsweers.fieldspottr.data.core.EntryId
import dev.zacsweers.fieldspottr.data.core.Operation
import dev.zacsweers.fieldspottr.data.core.OperationState
import dev.zacsweers.fieldspottr.data.core.Outbox
import dev.zacsweers.fieldspottr.data.core.OutboxBacklog
import dev.zacsweers.fieldspottr.data.core.OutboxEntry
import dev.zacsweers.fieldspottr.data.core.OutboxKey
import dev.zacsweers.fieldspottr.data.core.OutboxOperation
import dev.zacsweers.fieldspottr.data.core.OutboxOrdering
import dev.zacsweers.fieldspottr.data.core.OutboxStatus
import dev.zacsweers.fieldspottr.data.core.PermanentFailure
import dev.zacsweers.fieldspottr.data.core.RetryPolicy
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent

/** How much an [OutboxRetryWorld] may do in one schedule, and the retry policy it runs under. */
internal class RetryConfig(
  /** The entries, enqueued in this order. Every entry of a line supersedes, or none does. */
  val entries: List<EntrySpec>,
  /** The policy's limit on the sends of one entry, the first included. */
  val maxAttempts: Int = 3,
  /** The wait the policy asks for after a failed send. */
  val delay: Duration = 10.seconds,
  /** The policy's cap on a wait. */
  val maxDelay: Duration = Duration.INFINITE,
  /** How far one `tick` moves time at most. A shorter tick stops in the middle of a wait. */
  val tick: Duration = delay,
  /** How many sends may fail for now while the network is up. */
  val fails: Int = 0,
  /** How many sends the server may reject for good while the network is up. */
  val rejects: Int = 0,
  /** How many times the network may drop. */
  val drops: Int = 0,
  /** How many sends may fail for now while the network is down. */
  val offlineFails: Int = 0,
  /** How many waits the caller may end with `retry`. */
  val retriesOfWaits: Int = 0,
  /** How many failed entries the caller may requeue with `retry`. */
  val retriesOfFailed: Int = 0,
  /** How many entries the caller may discard while they wait or after they failed. */
  val discards: Int = 0,
  /** How many times the caller may call `discard` on an entry whose send is in flight. */
  val discardsInFlight: Int = 0,
  /** Whether the network is up at the start. */
  val online: Boolean = true,
  /**
   * Whether a superseding entry may be enqueued while the waiting entry before it is one that
   * `retry` requeued after it failed. Rule 17 fails on the engine there, as the KDoc of
   * [OutboxRetryWorld] tells, so no test turns this on.
   */
  val supersedesRetried: Boolean = false,
  /**
   * Whether rule 25 also covers a `Ready` that the scheduler hears during an `enqueue`, a `retry`
   * or a `discard` with no entry able to send before or after. It fails on the engine there, as the
   * KDoc of [OutboxRetryWorld] tells, so no test turns this on.
   */
  val checksEveryCall: Boolean = false,
) {
  init {
    for (line in entries.map { it.line }.distinct()) {
      val onLine = entries.filter { it.line == line }
      require(onLine.all { it.supersedes } || onLine.none { it.supersedes }) {
        "Line $line mixes entries that supersede with entries that don't"
      }
    }
  }

  /** The bounds in the words `OutboxRetriesGraph.lean` prints a world's header in. */
  override fun toString(): String {
    val cap =
      if (maxDelay.isInfinite()) {
        "-"
      } else {
        "${maxDelay.inWholeSeconds}"
      }
    return "entries=${entries.joinToString(",")} maxAttempts=$maxAttempts " +
      "delay=${delay.inWholeSeconds} maxDelay=$cap tick=${tick.inWholeSeconds} fails=$fails " +
      "rejects=$rejects drops=$drops offlineFails=$offlineFails retriesOfWaits=$retriesOfWaits " +
      "retriesOfFailed=$retriesOfFailed discards=$discards discardsInFlight=$discardsInFlight " +
      "online=$online"
  }
}

/** What the world's server throws for a send that fails for now. */
internal class NetworkFailure(entry: Int, request: Int) :
  Exception("request $request of entry $entry failed")

/**
 * One plain outbox whose sends wait for the schedule to accept, fail or reject them, with the rules
 * a caller can rely on checked after every step.
 *
 * The rules come from `data-core/README.md` and the KDoc of the public outbox API. None comes from
 * the engine's code. Each check names its rule by number:
 * 1. A send that fails for now while online leaves the entry Queued with `attempts` one higher and
 *    a `retryAt` from the policy. Its handle stays unsettled. (`Outbox`, `OutboxEntry.attempts`)
 * 2. The entry sends again when its wait ends and no sooner, unless `retry` ends the wait. (README
 *    "Ordering, retries and cancellation", `Outbox.retry`)
 * 3. While an entry waits, later entries on its line don't send. Other lines keep sending.
 *    (`OutboxStore.heads`, `OutboxListener`)
 * 4. No wait is longer than the policy's `maxDelay`. (`RetryPolicy.maxDelay`)
 * 5. An entry fails for good once `maxAttempts` of its sends failed online. (`RetryPolicy.invoke`)
 * 6. `PermanentFailure` fails the entry at once, also while the network is down, and that send
 *    counts in `attempts`. (`RetryPolicy`, `PermanentFailure`, `OutboxEntry.attempts`)
 * 7. When an entry fails for good its revert runs, the sender's failure handler hears that send's
 *    exception once, and its handle fails with the exception in its cause chain. The handler hears
 *    nothing that no send threw. (`DataScope.outbox`, `Outbox`)
 * 8. A failed entry doesn't block its line. (`Outbox`)
 * 9. No send starts while offline. (`DataScope.Factory`, `RetryPolicy.exponential`)
 * 10. A wait from a failure made online keeps its deadline across a drop and a reconnect. Once the
 *     deadline has passed offline, the entry sends on reconnect. (`RetryPolicy.exponential`)
 * 11. A send that fails for now while offline costs no attempt and no wait. (The owner's answer,
 *     README "lets failed offline attempts try again")
 * 12. `retry` on a failed entry requeues it with `attempts` at 0 and returns a new handle. The old
 *     handle stays failed. (`Outbox.retry`, `OperationState`)
 * 13. That retry applies the change again, and a second failure reverts it again. (The owner's
 *     answer)
 * 14. `retry` on a waiting entry ends the wait and keeps its attempts. (`Outbox.retry`)
 * 15. `discard` on a waiting or failed entry removes it, cancels its unsettled handles and reverts
 *     it unless that already happened. On an entry in flight it fails, and the handle's failure
 *     handler hears that error. (`Outbox.discard`, `DataScope.outbox`)
 * 16. A waiting, sending or failed entry holds its reject key. (`Outbox.enqueue`)
 * 17. A superseding entry discards the waiting superseding entry before it, also one in a wait. It
 *     leaves one in flight and one that failed alone, and it doesn't inherit a wait. The last two
 *     are implied, not stated. The discarded entry's revert runs once at most for each time its
 *     change was applied. (`OutboxOrdering.Supersede`, `OutboxBacklog`, `DataScope.outbox`)
 * 18. Once no step is left, every stored entry is sent, failed or discarded, every handle has
 *     settled, and the server took each sent entry once and no other. (`Outbox`, README "Delivery")
 * 19. The backlog is `Ready` while a line's first entry can send or is sending, also offline and
 *     once its deadline has passed. It is `BackingOff` with the earliest deadline while each line's
 *     first entry waits, and `Empty` otherwise. Failed entries don't count. (`OutboxBacklog`,
 *     `DataScope.Factory.backlog`)
 * 20. Each send reports one `sendStart` and one `sendEnd` with the same attempt number, counted
 *     from 1 since the enqueue or since `retry` requeued the failed entry, and the outcome that
 *     matches. A send that failed for now while offline ends as `RetryScheduled`, and by rule 11
 *     the next send has the same number. (`OutboxListener`)
 * 21. A retried entry sends before later entries on its line. (`Outbox.retry`)
 * 22. `Outbox.entries` holds the entries that are neither sent nor discarded, oldest first.
 *     (`Outbox.entries`)
 * 23. An entry whose last send failed for now carries that failure's text until its next send
 *     starts. (`OutboxEntry.lastError`)
 * 24. `entryQueued` reports each stored entry once, and `entryDiscarded` each discarded one once.
 *     (`OutboxListener`)
 * 25. The scheduler hears each backlog with an entry waiting, and every call tells of a backlog
 *     that held when it was made. (`OutboxScheduler`)
 * 26. `enqueue` applies the change once. A call that its reject key turned away runs no apply,
 *     stores nothing, fails both handles with `CommandRejectedException` and reaches no failure
 *     handler. A sender and a handle with a handler of their own leave the factory's handler
 *     unused. (`Outbox.enqueue`, `DataScope.outbox`)
 * 27. Every request for an entry carries the id that `enqueue` returned. (`OutboxKey.Plain.sender`)
 * 56. The outbox asks the retry policy about each send that failed for now while online, with that
 *     send's exception and the number of the attempt it ended, counted as `attempts` counts. Every
 *     question is about an exception that a send threw. (`RetryPolicy`, `RetryPolicy.delayAfter`)
 *
 * The world keeps its own account of what those rules say: each entry's stage, its failed sends,
 * the deadline of its wait and how often its change was applied. Every step updates that account
 * from the rule, before the engine runs. [checkStep] then compares it with what a caller can see:
 * `Outbox.entries`, the handles, the requests the server got, the apply and revert calls, the
 * failure handlers, the listener and the backlog. No check reads the engine's own state, and the
 * world never takes a deadline or an attempt count from the engine.
 *
 * A step that breaks several rules reports every one of them. Each report names the rule that asks
 * for what the world found missing, like rule 15 for a revert a discard owes and rule 13 for one a
 * retried entry owes. Where two rules ask for the same thing, the report names both.
 *
 * Where the docs are silent the world checks only what they still say:
 * - The docs don't say whether a superseded entry's revert runs, so its count may stay or go up by
 *   one.
 * - A handle from before a `retry` that ended a wait has no named outcome. It has still settled
 *   once no step is left, by rule 18.
 * - A send in flight can't fail for now while a newer superseding entry waits behind it, since the
 *   docs don't say which of the two goes next.
 * - The sender's failure handler may or may not hear a failure that will retry, and the second
 *   failure for good of a retried entry. The public KDoc sends the reader to `OutboxSender` for
 *   this, and the sentence there sits on a member that isn't public.
 * - The policy may or may not be asked about a `PermanentFailure` and about a send that failed
 *   offline.
 *
 * The exception in `Outbox.retry` names a later entry that the drain has already picked while it's
 * still stored as Queued. That is a race between the call and a send about to start. A step here
 * ends once every send that can start has started, so no step falls in that window, and rule 21
 * lets no later entry pass a retried one.
 *
 * Two checks ask for more than a public sentence says. Each waits for the owner's word:
 * - A send that failed for now while offline ends as `RetryScheduled` (rule 20). That outcome's
 *   KDoc said "the entry sends again after a wait" before the fix for rule 11, and no other outcome
 *   fits a send that will go again.
 * - The next send of that entry reports the same number (rule 20). Rule 11 says the failed send
 *   cost no attempt, and `OutboxListener.sendStart` says the number "counts from 1". No sentence
 *   ties the two together.
 *
 * Rule 6's offline part rests on sentences older than the fix for rule 11: "[PermanentFailure]
 * always ends delivery" in `RetryPolicy`, and `OutboxEntry.attempts` counting the last send "when
 * the entry has failed". The owner hasn't confirmed it in so many words.
 *
 * Two rules failed on the engine in two cases each. The world leaves each case out until the owner
 * decides which side changes, and checks the rule everywhere else:
 * - Rule 25 after `replay("enqueue0", "fail0", "drop", "tick")`. The deadline passes while the
 *   network is down and the backlog turns `Ready`. The scheduler should hear `Ready`.
 * - Rule 25 after `replay("enqueue0", "reject0", "discard0")`, `replay("enqueue0", "fail0",
 *   "enqueue1")` and `replay("enqueue0", "reject0", "enqueue1", "retry0", "reject1", "fail0",
 *   "retry1")`. No entry can send before or after the last call, and the scheduler hears `Ready`.
 *   `OutboxScheduler.rowsWaiting` says `Ready` "means some entry can send now or is sending", and
 *   after the first of the three no entry waits at all. [RetryConfig.checksEveryCall] turns the
 *   check on for those calls.
 * - Rule 17 after `replay("enqueue0", "enqueue1", "discard1", "fail0", "enqueue2")`. Entry 0 waits
 *   out a backoff when entry 2 arrives, so entry 2 should discard it and send. The world doesn't
 *   take that last step: a superseding entry isn't enqueued while the waiting entry before it had
 *   another entry stored behind it during a send.
 * - Rule 17 after `replay("enqueue0", "reject0", "drop", "retry0", "enqueue1")`, and after
 *   `replay("enqueue0", "reject0", "retry0", "fail0", "enqueue1")`. Entry 0 failed, was retried and
 *   waits when entry 1 arrives, so entry 1 should discard it. The README says "A new entry drops
 *   the waiting one before it when both chose `Supersede`", and `OutboxOrdering.Supersede` says
 *   "Once this entry is stored, discard the previous waiting superseding entry". The world doesn't
 *   take that last step unless [RetryConfig.supersedesRetried] is set: a superseding entry isn't
 *   enqueued while the waiting entry before it is one that `retry` requeued after it failed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class OutboxRetryWorld(
  private val test: TestScope,
  scope: CoroutineScope,
  val config: RetryConfig,
) {
  private val listeners = RecordingEventListeners()
  private val scheduler = RecordingOutboxScheduler()
  private val factory =
    test.testDataScopeFactory(
      clock = test.testClock(START),
      online = config.online,
      scheduler = scheduler,
      retry = AskedPolicy(),
      listeners = listeners,
    )

  private val count = config.entries.size
  private val lines = config.entries.map { it.line }.distinct().sorted()

  /** One question the outbox put to the retry policy. */
  private class Asked(val attempt: Int, val failure: Throwable)

  /** The caller's retry policy: the config's limits, with every question it gets written down. */
  private inner class AskedPolicy : RetryPolicy {
    private val limits =
      RetryPolicy(maxAttempts = config.maxAttempts, maxDelay = config.maxDelay) { config.delay }

    override val maxDelay: Duration
      get() = limits.maxDelay

    override fun delayAfter(attempt: Int, failure: Throwable): Duration? {
      asked += Asked(attempt, failure)
      return limits.delayAfter(attempt, failure)
    }
  }

  private val asked = ArrayList<Asked>()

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

  /**
   * Every rule the current step broke, each with what the world saw. A send adds to it too, for
   * what no later state shows, like starting during a wait.
   */
  private val broken = ArrayList<String>()

  private var rows: List<OutboxEntry<String>> = emptyList()
  private var backlog: OutboxBacklog? = null

  // What the rules say

  private enum class Stage {
    /** The caller hasn't enqueued it yet. */
    NotCalled,
    /** Its reject key turned the call away. */
    TurnedAway,
    /** Stored and not done: it waits, sends or sits out a backoff. */
    Pending,
    Failed,
    Sent,
    Discarded,
  }

  private sealed interface Expect {
    data object Unsettled : Expect

    data object Succeeded : Expect

    data object Cancelled : Expect

    /** Failed with [cause] somewhere in its cause chain. */
    class FailedWith(val cause: Throwable) : Expect

    /** Failed with a [CommandRejectedException]. */
    data object TurnedAway : Expect

    /** Failed, with a cause the docs don't name. */
    data object Refused : Expect

    /** The docs don't say. */
    data object Unknown : Expect
  }

  private class Followed(
    val name: String,
    val entry: Int,
    val handle: Operation,
    var expect: Expect,
  ) {
    /** The rule by which the handle keeps its failure: 7, or 12 once its entry was retried. */
    var failedRule = 7
  }

  private val stage = Array(count) { Stage.NotCalled }

  /** Each entry's failed sends since its enqueue or its requeue, as `attempts` counts them. */
  private val failures = IntArray(count)

  /** When each entry's wait ends, or null while it has none. */
  private val waitUntil = arrayOfNulls<Instant>(count)
  private val appliesDue = IntArray(count)
  private val revertsDue = IntArray(count)

  /** The entries a newer one superseded. The docs don't say whether their revert runs. */
  private val superseded = BooleanArray(count)

  /** The entries that had a newer superseding entry stored behind them during a send. */
  private val passedOver = BooleanArray(count)

  /** The entries with a send that failed while the network was down. */
  private val failedOffline = BooleanArray(count)

  /** The entries whose wait saw the network drop. Rule 10 says such a wait goes on. */
  private val droppedInWait = BooleanArray(count)

  /** Each entry's last failed send since its last send started, for rule 23. */
  private val lastFailure = arrayOfNulls<Throwable>(count)

  /** The send events each entry must have reported. */
  private val sendsDue = Array(count) { ArrayList<String>() }

  /** The `entryQueued` and `entryDiscarded` events each entry must have reported. */
  private val lifeDue = Array(count) { ArrayList<String>() }

  /** The entries that failed for good before, so a later failure is the second of a retried one. */
  private val failedBefore = BooleanArray(count)

  /** The rule that last set each entry's failed sends and its wait: 1, 11, 12 or 14. */
  private val countRule = IntArray(count) { 1 }

  /** The rule that set each entry's deadline: 4 when the policy's cap cut the wait, else 1. */
  private val waitRule = IntArray(count) { 1 }

  /** The rule by which each failed entry failed: 5 for the attempt limit, 6 for a rejection. */
  private val failRule = IntArray(count) { 6 }

  /** The rule behind each entry's last revert: 7, 13 for a retried entry, 15 for a discard. */
  private val revertRule = IntArray(count) { 7 }

  /**
   * The rule by which each entry is still stored: 22, or the rule that left it alone. That's 15
   * after a refused discard and 17 once a superseding entry arrived behind it.
   */
  private val keptRule = IntArray(count) { 22 }

  /** The rule by which each discarded entry went: 15 for a discard, 17 for a superseding entry. */
  private val goneRule = IntArray(count) { 15 }

  /** The rule by which the last step lets a line's first entry send. */
  private var moved = 3

  private val followed = ArrayList<Followed>()
  private val operations = ArrayList<OutboxOperation>()

  /**
   * One failure the world's server threw: how often the sender's failure handler may hear it, and
   * what the retry policy must be asked about it.
   */
  private class Thrown(
    val failure: Throwable,
    /** The least and the most calls the sender's failure handler may get with it. */
    val heardAtLeast: Int,
    val heardAtMost: Int,
    /** The number of the attempt it ended, or null when the docs don't give the policy one. */
    val attempt: Int?,
    /** Whether the policy decides what happens next, so the outbox must ask it. */
    val asksPolicy: Boolean,
  )

  private val thrown = ArrayList<Thrown>()

  /** The entries that `retry` requeued after they failed. */
  private val requeued = BooleanArray(count)

  /** The backlog that rule 19 asked for after the step before, for rule 25. */
  private var backlogBefore: OutboxBacklog = OutboxBacklog.Empty
  private var callsChecked = 0

  /** Whether the current step is a call of the caller's: `enqueue`, `retry` or `discard`. */
  private var callerStep = false

  private var fails = 0
  private var rejects = 0
  private var drops = 0
  private var offlineFails = 0
  private var retriesOfWaits = 0
  private var retriesOfFailed = 0
  private var discards = 0
  private var discardsInFlight = 0

  /** Things a schedule did or reached, for a test's covers. */
  val seen = HashSet<String>()

  private val outbox: Outbox<String> =
    factory
      .create(scope, setOf(Retries.sender(onFailure = { senderHeard += it }, send = ::send)))
      .outbox(
        Retries,
        apply = { payload, _ -> applied[indexOf(payload)]++ },
        revert = { payload, _ -> reverted[indexOf(payload)]++ },
        onFailure = { handleHeard += it },
      )

  init {
    val _ = scope.launch { outbox.entries.collect { rows = it } }
    val _ = scope.launch { factory.backlog.collect { backlog = it } }
  }

  val online: Boolean
    get() = factory.online.value

  private fun now(): Instant = factory.clock.now()

  private fun payloadOf(entry: Int): String = "e$entry"

  private fun indexOf(payload: String): Int = payload.removePrefix("e").toInt()

  private fun lineOf(entry: Int): Int = config.entries[entry].line

  private fun onLine(line: Int): List<Int> = (0 until count).filter { lineOf(it) == line }

  private fun inFlight(entry: Int): Boolean = gates[entry]?.waiting == true

  /** Whether [entry] sits out a wait that hasn't ended. */
  private fun waits(entry: Int): Boolean = waitUntil[entry]?.let { it > now() } == true

  /**
   * The world's server. It counts the request, parks until a step answers it, and then takes the
   * entry or throws what the step chose.
   */
  private suspend fun send(payload: String, id: EntryId) {
    val entry = indexOf(payload)
    requests[entry]++
    ids[entry] += id
    started += entry
    if (!online) {
      broken += "rule 9: entry $entry sent while the network was down"
    }
    val until = waitUntil[entry]
    if (until != null && now() < until) {
      // Rule 10 asks for the same when the network dropped during this wait
      val label =
        if (droppedInWait[entry]) {
          "rules 2, 10"
        } else {
          "rule 2"
        }
      broken += "$label: entry $entry sent ${until - now()} before its wait ended"
    }
    waitUntil[entry] = null
    droppedInWait[entry] = false
    lastFailure[entry] = null
    sendsDue[entry].add("send #${failures[entry] + 1}")
    if (failedOffline[entry]) {
      seen += "an entry sent again after a failure made offline"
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

  private fun settle(entry: Int, outcome: Expect) {
    for (handle in followed) {
      if (handle.entry == entry && handle.expect == Expect.Unsettled) {
        handle.expect = outcome
      }
    }
  }

  fun canEnqueue(entry: Int): Boolean = operations.size == entry && !leftOut(entry)

  /** The waiting superseding entry that [entry] discards by rule 17, or null when it has none. */
  private fun dropsOnEnqueue(entry: Int): Int? {
    val spec = config.entries[entry]
    if (!spec.supersedes) {
      return null
    }
    return onLine(spec.line)
      .lastOrNull { it < entry && stage[it] == Stage.Pending }
      ?.takeUnless(::inFlight)
  }

  /**
   * Whether enqueuing [entry] now is one of the cases of rule 17 that the class KDoc leaves out.
   */
  private fun leftOut(entry: Int): Boolean {
    val before = dropsOnEnqueue(entry) ?: return false
    return passedOver[before] || (requeued[before] && !config.supersedesRetried)
  }

  fun enqueue(entry: Int) {
    val spec = config.entries[entry]
    callerStep = true
    // Rule 16: a waiting, sending or failed entry holds its reject key on every line
    val turnedAway =
      spec.rejectKey != null &&
        (0 until count).any {
          config.entries[it].rejectKey == spec.rejectKey &&
            (stage[it] == Stage.Pending || stage[it] == Stage.Failed)
        }
    if (turnedAway) {
      stage[entry] = Stage.TurnedAway
      seen += "a reject key turned a call away"
      if ((0 until count).any { stage[it] == Stage.Failed && sameRejectKey(it, entry) }) {
        seen += "a failed entry held its reject key"
      }
      if ((0 until count).any { waitUntil[it] != null && sameRejectKey(it, entry) }) {
        seen += "an entry in a wait held its reject key"
      }
    } else {
      if ((0 until count).any { it != entry && sameRejectKey(it, entry) }) {
        seen += "a reject key was free again"
      }
      stage[entry] = Stage.Pending
      appliesDue[entry]++
      lifeDue[entry] += "queued"
      // Rule 8 lets it send when only failed entries are ahead of it on its line
      val ahead = onLine(spec.line).filter { it < entry }
      moved =
        if (ahead.any { stage[it] == Stage.Failed } && ahead.none { stage[it] == Stage.Pending }) {
          8
        } else {
          3
        }
      if (spec.supersedes) {
        // Rule 17: the waiting superseding entry before this one is discarded. One in flight
        // finishes first, and a failed one isn't waiting.
        val flying = onLine(spec.line).lastOrNull { it < entry && inFlight(it) }
        if (flying != null) {
          passedOver[flying] = true
          keptRule[flying] = 17
          seen += "a superseding entry arrived behind one in flight"
        }
        val before = dropsOnEnqueue(entry)
        if (before != null) {
          if (waitUntil[before] != null) {
            seen += "an entry in a wait was superseded"
          }
          stage[before] = Stage.Discarded
          superseded[before] = true
          goneRule[before] = 17
          waitUntil[before] = null
          lifeDue[before] += "discarded"
          settle(before, Expect.Cancelled)
          moved = 17
          seen += "an entry was superseded"
        }
        val failedAhead = onLine(spec.line).filter { it < entry && stage[it] == Stage.Failed }
        if (failedAhead.isNotEmpty()) {
          for (failed in failedAhead) {
            keptRule[failed] = 17
          }
          seen += "a superseding entry arrived behind a failed one"
        }
      }
    }
    val ordering =
      when {
        spec.supersedes -> OutboxOrdering.Supersede("k${spec.line}")
        spec.line == 0 -> OutboxOrdering.Serial
        else -> OutboxOrdering.Keyed("k${spec.line}")
      }
    val operation = outbox.enqueue(payloadOf(entry), ordering, spec.rejectKey)
    operations += operation
    if (turnedAway) {
      followed += Followed("enqueue$entry", entry, operation, Expect.TurnedAway)
      followed += Followed("stored$entry", entry, operation.stored, Expect.TurnedAway)
    } else {
      followed += Followed("enqueue$entry", entry, operation, Expect.Unsettled)
      followed += Followed("stored$entry", entry, operation.stored, Expect.Succeeded)
    }
  }

  private fun sameRejectKey(first: Int, second: Int): Boolean =
    config.entries[first].rejectKey != null &&
      config.entries[first].rejectKey == config.entries[second].rejectKey

  fun sendWaits(entry: Int): Boolean = inFlight(entry)

  /** The server takes [entry]. */
  fun accept(entry: Int) {
    stage[entry] = Stage.Sent
    keptRule[entry] = 22
    sendsDue[entry].add("sent #${failures[entry] + 1} Accepted")
    settle(entry, Expect.Succeeded)
    moved = 3
    if (failedBefore[entry]) {
      seen += "a retried entry was sent"
    }
    if (!online) {
      seen += "the server took an entry while the network was down"
    }
    gates[entry]?.open()
  }

  /**
   * Whether the docs say what happens when [entry]'s send in flight fails for now. They don't while
   * a newer superseding entry waits behind it: either of the two may go next.
   */
  private fun failureIsSettled(entry: Int): Boolean =
    !config.entries[entry].supersedes ||
      onLine(lineOf(entry)).none { it > entry && stage[it] == Stage.Pending }

  fun canFail(entry: Int): Boolean =
    inFlight(entry) &&
      failureIsSettled(entry) &&
      if (online) {
        fails < config.fails
      } else {
        offlineFails < config.offlineFails
      }

  /** The request for [entry] fails in a way that a later one may not. */
  fun fail(entry: Int) {
    val failure = NetworkFailure(entry, requests[entry])
    answers[entry] = failure
    lastFailure[entry] = failure
    keptRule[entry] = 22
    if (online) {
      fails++
      val attempt = failures[entry] + 1
      failures[entry] = attempt
      if (attempt >= config.maxAttempts) {
        // Rule 5: the policy allows no further send
        failRule[entry] = 5
        failed(entry, failure, asksPolicy = true)
        seen += "an entry ran out of attempts"
      } else {
        // Rules 1 and 4: it waits as long as the policy says, up to the policy's cap
        waitUntil[entry] = now() + minOf(config.delay, config.maxDelay)
        waitRule[entry] =
          if (config.maxDelay < config.delay) {
            4
          } else {
            1
          }
        droppedInWait[entry] = false
        countRule[entry] = 1
        sendsDue[entry].add("sent #$attempt RetryScheduled")
        // The docs don't say whether the sender's failure handler hears a failure that will retry
        thrown += Thrown(failure, heardAtLeast = 0, heardAtMost = 1, attempt, asksPolicy = true)
        seen += "a send failed and its entry waited"
        if (passedOver[entry]) {
          seen += "a superseded entry in flight failed for now and waited"
        }
        if (onLine(lineOf(entry)).any { it > entry && stage[it] == Stage.Pending }) {
          seen += "an entry waited behind a backoff"
        }
      }
    } else {
      // Rule 11: a failure made offline costs no attempt and starts no wait. Rule 20: of the four
      // outcomes only RetryScheduled fits, since the server didn't take the entry, the entry didn't
      // fail for good and the owner didn't stop. The docs don't say whether the policy is asked.
      offlineFails++
      failedOffline[entry] = true
      sendsDue[entry].add("sent #${failures[entry] + 1} RetryScheduled")
      countRule[entry] = 11
      thrown += Thrown(failure, heardAtLeast = 0, heardAtMost = 1, null, asksPolicy = false)
      moved = 11
      seen += "a send failed while the network was down"
    }
    gates[entry]?.open()
  }

  fun canReject(entry: Int): Boolean = inFlight(entry) && rejects < config.rejects

  /**
   * The send of [entry] throws a `PermanentFailure`. Rule 6 says that always ends delivery, so it
   * does with the network down too, and the failed send counts as the last one of a failed entry.
   */
  fun reject(entry: Int) {
    rejects++
    val failure = PermanentFailure("the server rejected entry $entry")
    answers[entry] = failure
    failures[entry]++
    keptRule[entry] = 22
    failRule[entry] = 6
    // The docs don't say whether the policy is asked about a failure that always ends delivery
    failed(entry, failure, asksPolicy = false)
    seen += "the server rejected an entry"
    if (!online) {
      seen += "an entry was rejected while the network was down"
    }
    gates[entry]?.open()
  }

  /** Rules 6 and 7: [entry] fails for good with [failure]. */
  private fun failed(entry: Int, failure: Throwable, asksPolicy: Boolean) {
    sendsDue[entry].add("sent #${failures[entry]} Failed")
    if (failedBefore[entry]) {
      // The docs don't say whether the handler hears the second failure of a retried entry
      revertRule[entry] = 13
      thrown += Thrown(failure, heardAtLeast = 0, heardAtMost = 1, failures[entry], asksPolicy)
      seen += "a retried entry failed again"
    } else {
      revertRule[entry] = 7
      thrown += Thrown(failure, heardAtLeast = 1, heardAtMost = 1, failures[entry], asksPolicy)
      failedBefore[entry] = true
    }
    stage[entry] = Stage.Failed
    revertsDue[entry]++
    settle(entry, Expect.FailedWith(failure))
    moved = 8
    if (onLine(lineOf(entry)).any { it > entry && stage[it] == Stage.Pending }) {
      seen += "an entry waited behind one that failed"
    }
  }

  /** The earliest wait that hasn't ended, or null when no entry waits. */
  private fun nextDeadline(): Instant? =
    (0 until count).filter(::waits).mapNotNull { waitUntil[it] }.minOrNull()

  fun canTick(): Boolean = nextDeadline() != null

  /** Time passes: up to the next deadline, and no further than the config's tick. */
  fun tick() {
    val deadline = checkNotNull(nextDeadline())
    val step = minOf(config.tick, deadline - now())
    if (!online && step == deadline - now()) {
      seen += "a deadline passed while the network was down"
    }
    if (step < deadline - now()) {
      seen += "time passed and a wait went on"
    }
    moved = 2
    test.advanceTimeBy(step)
  }

  fun canDrop(): Boolean = online && drops < config.drops

  fun drop() {
    drops++
    if ((0 until count).any(::waits)) {
      seen += "the network dropped during a wait"
    }
    for (entry in 0 until count) {
      if (waits(entry)) {
        droppedInWait[entry] = true
      }
    }
    if ((0 until count).any(::inFlight)) {
      seen += "the network dropped during a send"
    }
    factory.online.value = false
  }

  fun reconnect() {
    if ((0 until count).any(::waits)) {
      seen += "the network came back during a wait"
    }
    if (moved != 11) {
      moved = 10
    }
    factory.online.value = true
  }

  fun canRetry(entry: Int): Boolean =
    when (stage[entry]) {
      Stage.Failed -> retriesOfFailed < config.retriesOfFailed
      Stage.Pending -> waits(entry) && retriesOfWaits < config.retriesOfWaits
      else -> false
    }

  /** The caller retries [entry]: a failed entry is requeued, and a waiting one stops waiting. */
  fun retry(entry: Int) {
    val line = onLine(lineOf(entry))
    callerStep = true
    if (stage[entry] == Stage.Failed) {
      // Rules 12 and 13: back in line with no failed sends, and its change applied again
      retriesOfFailed++
      stage[entry] = Stage.Pending
      failures[entry] = 0
      lastFailure[entry] = null
      keptRule[entry] = 22
      appliesDue[entry]++
      countRule[entry] = 12
      moved = 21
      // Rule 12: the handles that failed with the entry stay failed
      for (handle in followed) {
        if (handle.entry == entry && handle.expect is Expect.FailedWith) {
          handle.failedRule = 12
        }
      }
      requeued[entry] = true
      if (line.count { it > entry && stage[it] == Stage.Pending } > 1) {
        seen += "a failed entry was retried with two newer ones behind it"
      }
      if (config.entries[entry].supersedes) {
        seen += "a failed superseding entry was retried"
      }
      if (!online) {
        seen += "a failed entry was retried while the network was down"
      }
      if (line.any { it > entry && inFlight(it) }) {
        seen += "a failed entry was retried behind a newer one in flight"
      }
      if (line.any { it > entry && stage[it] == Stage.Pending && waits(it) }) {
        seen += "a failed entry was retried ahead of a waiting one"
      }
      seen += "a failed entry was retried"
    } else {
      // Rule 14: the wait ends and the attempts stay. The docs don't say whether the handles from
      // before still follow the entry.
      retriesOfWaits++
      waitUntil[entry] = null
      countRule[entry] = 14
      moved = 14
      settle(entry, Expect.Unknown)
      seen += "a retry ended a wait"
      if (!online) {
        seen += "a retry ended a wait while the network was down"
      }
    }
    val handle = outbox.retry(operations[entry].id)
    followed += Followed("retry$entry", entry, handle, Expect.Unsettled)
  }

  fun canDiscard(entry: Int): Boolean =
    when {
      stage[entry] != Stage.Pending && stage[entry] != Stage.Failed -> false
      inFlight(entry) -> discardsInFlight < config.discardsInFlight
      else -> discards < config.discards
    }

  /** The caller discards [entry]. Rule 15. */
  fun discard(entry: Int) {
    val refused = inFlight(entry)
    callerStep = true
    if (refused) {
      discardsInFlight++
      keptRule[entry] = 15
      seen += "a discard of an entry in flight was refused"
    } else {
      discards++
      revertRule[entry] = 15
      goneRule[entry] = 15
      if (stage[entry] == Stage.Pending) {
        revertsDue[entry]++
        seen +=
          if (waitUntil[entry] != null) {
            "an entry in a wait was discarded"
          } else {
            "a waiting entry was discarded"
          }
      } else {
        seen += "a failed entry was discarded"
      }
      stage[entry] = Stage.Discarded
      waitUntil[entry] = null
      lifeDue[entry] += "discarded"
      settle(entry, Expect.Cancelled)
      moved = 15
    }
    val handle = outbox.discard(operations[entry].id)
    followed +=
      Followed(
        "discard$entry",
        entry,
        handle,
        if (refused) {
          Expect.Refused
        } else {
          Expect.Succeeded
        },
      )
  }

  fun enabled(): List<String> = actions.filter { it.enabled(this) }.map { it.name }

  private val actions = retryActions(config)

  private fun letter(state: OperationState): Char =
    when (state) {
      OperationState.Succeeded -> 's'
      is OperationState.Failed -> 'f'
      OperationState.Cancelled -> 'c'
      else -> 'p'
    }

  /**
   * What a caller can see, in the words the Lean model's `observe` uses: the seconds since the
   * start, the network and the backlog, then for each entry its row in `Outbox.entries` (`-` when
   * it isn't listed, `q` queued, `s` sending, `f` failed) with its failed sends and the second a
   * backoff that still runs ends, the requests the server got and took, the apply and revert calls,
   * and the state of each of its handles.
   *
   * Two marks stand for something the docs leave open. A superseded entry shows the reverts it had
   * before with a `+`, since the docs don't say whether one more runs. A handle from before a
   * `retry` that ended a wait shows `?`, and `!` once no step is left and it has settled. The row's
   * `retryAt` is left out during a send and once its time has passed, for the same reason.
   */
  fun observe(): String = "t=${(now() - START).inWholeSeconds} ${state()}"

  /** [observe] without the time. */
  private fun state(): String = buildString {
    append(
      if (online) {
        "up"
      } else {
        "down"
      }
    )
    append(' ')
    append(
      when (val state = backlog) {
        null -> "?"
        OutboxBacklog.Empty -> "empty"
        OutboxBacklog.Ready -> "ready"
        is OutboxBacklog.BackingOff -> "wait@${(state.until - START).inWholeSeconds}"
      }
    )
    for (entry in 0 until count) {
      append(" e").append(entry).append('=')
      val row = rowOf(entry)
      if (row == null) {
        append('-')
      } else {
        append(
          when (row.status) {
            OutboxStatus.Queued -> 'q'
            OutboxStatus.Sending -> 's'
            is OutboxStatus.Failed -> 'f'
            else -> 'x'
          }
        )
        append(row.attempts)
        val until = row.retryAt
        if (row.status == OutboxStatus.Queued && until != null && until > now()) {
          append('@').append((until - START).inWholeSeconds)
        }
      }
      append(" r").append(requests[entry]).append('/').append(delivered[entry])
      append(" a").append(applied[entry]).append('/')
      val revertsBefore = revertsDue[entry]
      if (superseded[entry] && reverted[entry] in revertsBefore..revertsBefore + 1) {
        // The docs allow both counts, so both read the same
        append(revertsBefore).append('+')
      } else {
        append(reverted[entry])
      }
      append(" h")
      val atRest = enabled().isEmpty()
      for (handle in followed) {
        if (handle.entry == entry) {
          val state = handle.handle.state.value
          append(
            if (handle.expect != Expect.Unknown) {
              letter(state)
            } else if (!atRest) {
              '?'
            } else if (state is OperationState.Terminal) {
              '!'
            } else {
              letter(state)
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

  /** The rules that say [entry], which isn't pending, gets no further send. */
  private fun sendsNoMoreRules(entry: Int): List<Int> =
    when (stage[entry]) {
      // Rule 16 holds the key, and rule 26 says the call stores nothing
      Stage.TurnedAway -> listOf(16, 26)
      Stage.Discarded -> listOf(goneRule[entry])
      Stage.Failed -> listOf(failRule[entry])
      else -> listOf(18)
    }

  /** The rules that say [entry], which is neither pending nor failed, isn't listed. */
  private fun unlistedRules(entry: Int): List<Int> =
    when (stage[entry]) {
      Stage.TurnedAway -> listOf(16, 26)
      Stage.Discarded -> listOf(goneRule[entry], 22)
      else -> listOf(22)
    }

  /** The rule by which a handle of [entry] hasn't settled: the one that left it alone, or 1. */
  private fun unsettledRule(entry: Int): Int =
    if (keptRule[entry] != 22) {
      keptRule[entry]
    } else {
      1
    }

  /** Rules 1, 4, 11, 12, 14 and 23 for [row], the row of [entry], which is stored and not done. */
  private fun checkPendingRow(entry: Int, row: OutboxEntry<String>) {
    val sending = inFlight(entry)
    val status =
      if (sending) {
        OutboxStatus.Sending
      } else {
        OutboxStatus.Queued
      }
    rule(countRule[entry], row.status == status) {
      "entry $entry is ${row.status}, and should be $status"
    }
    rule(countRule[entry], row.attempts == failures[entry]) {
      "entry $entry counts ${row.attempts} failed sends, and should ${failures[entry]}"
    }
    // The docs don't say what `retryAt` holds during a send, or once its time has passed
    val until = waitUntil[entry]
    if (!sending && until == null) {
      rule(countRule[entry], row.retryAt == null) {
        "entry $entry waits until ${row.retryAt}, and should have no wait"
      }
    }
    if (!sending && until != null && until > now()) {
      rule(waitRule[entry], row.retryAt == until) {
        "entry $entry waits until ${row.retryAt}, and should until $until"
      }
    }
    // The docs don't say what the text holds during a send
    val failure = lastFailure[entry]
    if (!sending && failure != null) {
      val text = row.lastError
      rule(23, text != null && failure.message.orEmpty() in text) {
        "entry $entry carries the failure text $text after $failure"
      }
    }
  }

  private fun causes(failure: Throwable): Sequence<Throwable> =
    generateSequence(failure) { it.cause }

  /** The backlog that rule 19 asks for. */
  private fun backlogDue(): OutboxBacklog {
    val heads = lines.mapNotNull { line -> onLine(line).firstOrNull { stage[it] == Stage.Pending } }
    if (heads.isEmpty()) {
      return OutboxBacklog.Empty
    }
    if (heads.any { !waits(it) }) {
      return OutboxBacklog.Ready
    }
    return OutboxBacklog.BackingOff(heads.mapNotNull { waitUntil[it] }.min())
  }

  /** The checks that hold after every step. */
  fun checkStep() {
    val strays = factory.actionFailures.all + factory.fetchFailures.all
    rule(26, strays.isEmpty()) { "the factory's failure handler heard $strays" }

    // Sends: one at a time per line, in line order, and whenever a line's first entry can go
    for (entry in 0 until count) {
      rule(18, delivered[entry] <= 1) { "the server took entry $entry ${delivered[entry]} times" }
      rules(sendsNoMoreRules(entry), !inFlight(entry) || stage[entry] == Stage.Pending) {
        "entry $entry sends though it's ${stage[entry]}"
      }
      val id = operations.getOrNull(entry)?.id
      rule(27, ids[entry].all { it == id }) { "entry $entry was sent with the ids ${ids[entry]}" }
    }
    for (entry in started.subList(startsChecked, started.size)) {
      val older = onLine(lineOf(entry)).filter { it < entry && stage[it] == Stage.Pending }
      // Rule 21 for a retried entry it passed, rule 3 for one that hasn't failed for good
      val passed =
        older
          .map {
            if (failedBefore[it]) {
              21
            } else {
              3
            }
          }
          .distinct()
          .sorted()
      rules(passed, older.isEmpty()) { "entry $entry sent ahead of $older on its line" }
    }
    startsChecked = started.size
    for (line in lines) {
      val pending = onLine(line).filter { stage[it] == Stage.Pending }
      val flying = pending.filter(::inFlight)
      rule(3, flying.size <= 1) { "line $line has the sends $flying in flight together" }
      if (online && flying.isEmpty() && pending.isNotEmpty()) {
        val head = pending.first()
        rule(moved, waits(head)) { "entry $head can send and line $line sends nothing" }
      }
    }

    // Rows: Outbox.entries against each entry's stage, failed sends and deadline
    val listed = rows.map { indexOf(it.payload) }
    rule(22, listed == listed.sorted()) { "the entries are listed in the order $listed" }
    for (entry in 0 until count) {
      val row = rowOf(entry)
      when (stage[entry]) {
        Stage.Pending -> {
          rule(keptRule[entry], row != null) {
            "entry $entry isn't listed though it hasn't been sent"
          }
          if (row != null) {
            checkPendingRow(entry, row)
          }
        }
        Stage.Failed -> {
          rule(keptRule[entry], row != null) { "the failed entry $entry isn't listed" }
          if (row != null) {
            rule(failRule[entry], row.status is OutboxStatus.Failed) {
              "entry $entry is ${row.status}"
            }
            rule(failRule[entry], row.attempts == failures[entry]) {
              "the failed entry $entry counts ${row.attempts} failed sends after ${failures[entry]}"
            }
          }
        }
        else ->
          rules(unlistedRules(entry), row == null) {
            "entry $entry is listed though it's ${stage[entry]}"
          }
      }
      val applyRule =
        if (failedBefore[entry]) {
          13
        } else {
          26
        }
      rule(applyRule, applied[entry] == appliesDue[entry]) {
        "entry $entry was applied ${applied[entry]} times, and should ${appliesDue[entry]} times"
      }
      if (!superseded[entry]) {
        rule(revertRule[entry], reverted[entry] == revertsDue[entry]) {
          "entry $entry was reverted ${reverted[entry]} times, and should ${revertsDue[entry]} times"
        }
      } else {
        // The docs don't say whether a superseded entry's revert runs. It runs once at most for
        // each time the change was applied, and its earlier reverts stay.
        rule(17, reverted[entry] in revertsDue[entry]..appliesDue[entry]) {
          "the superseded entry $entry was reverted ${reverted[entry]} times, and should " +
            "${revertsDue[entry]} to ${appliesDue[entry]} times"
        }
      }
    }

    // Handles
    for (handle in followed) {
      val state = handle.handle.state.value
      val name = handle.name
      when (val expect = handle.expect) {
        Expect.Unsettled ->
          rule(unsettledRule(handle.entry), state !is OperationState.Terminal) {
            "$name settled $state"
          }
        Expect.Succeeded -> rule(18, state == OperationState.Succeeded) { "$name is $state" }
        Expect.Cancelled ->
          rule(goneRule[handle.entry], state == OperationState.Cancelled) { "$name is $state" }
        is Expect.FailedWith ->
          rule(
            handle.failedRule,
            state is OperationState.Failed && causes(state.cause).any { it === expect.cause },
          ) {
            "$name is $state, and should have failed with ${expect.cause}"
          }
        Expect.TurnedAway ->
          rule(26, state is OperationState.Failed && state.cause is CommandRejectedException) {
            "$name is $state, and should have been turned away"
          }
        Expect.Refused -> rule(15, state is OperationState.Failed) { "$name is $state" }
        Expect.Unknown -> {}
      }
    }

    // Failure handlers
    val turnedAway = senderHeard.filterIsInstance<CommandRejectedException>()
    rule(26, turnedAway.isEmpty()) { "the sender's failure handler heard $turnedAway" }
    for (sent in thrown) {
      val times = senderHeard.count { heard -> causes(heard).any { it === sent.failure } }
      rule(7, times in sent.heardAtLeast..sent.heardAtMost) {
        "the sender's failure handler heard '${sent.failure.message}' $times times, and should " +
          "${sent.heardAtLeast} to ${sent.heardAtMost} times"
      }
    }
    val unsent = senderHeard.filter { heard ->
      heard !is CommandRejectedException &&
        thrown.none { sent -> causes(heard).any { it === sent.failure } }
    }
    rule(7, unsent.isEmpty()) { "the sender's failure handler heard $unsent, which no send threw" }
    // Rule 15: the handle's failure handler hears the error of each discard that failed, and
    // rule 26 says it hears nothing else here
    val refusals = followed.filter { it.expect == Expect.Refused }
    rule(15, handleHeard.size >= refusals.size) {
      "the handle's failure handler heard $handleHeard after ${refusals.size} discards failed"
    }
    rule(26, handleHeard.size <= refusals.size) {
      "the handle's failure handler heard $handleHeard after ${refusals.size} discards failed"
    }
    for ((heard, refusal) in handleHeard.zip(refusals)) {
      val cause = (refusal.handle.state.value as? OperationState.Failed)?.cause
      rule(15, cause != null && causes(heard).any { told -> causes(cause).any { it === told } }) {
        "the handle's failure handler heard $heard, and ${refusal.name} failed with $cause"
      }
    }

    // The retry policy
    for (sent in thrown) {
      val questions = asked.filter { call -> causes(call.failure).any { it === sent.failure } }
      if (sent.asksPolicy) {
        rule(56, questions.isNotEmpty()) {
          "the policy wasn't asked about '${sent.failure.message}'"
        }
      }
      val number = sent.attempt
      if (number != null) {
        rule(56, questions.all { it.attempt == number }) {
          "the policy was asked about '${sent.failure.message}' as attempt " +
            "${questions.map { it.attempt }}, and it ended attempt $number"
        }
      }
    }
    val unasked = asked.filter { call ->
      thrown.none { sent -> causes(call.failure).any { it === sent.failure } }
    }
    rule(56, unasked.isEmpty()) {
      "the policy was asked about ${unasked.map { it.failure }}, which no send threw"
    }

    // Backlog and scheduler
    val due = backlogDue()
    rule(19, backlog == due) { "the backlog is $backlog, and should be $due" }
    val told = scheduler.calls.lastOrNull()
    // The case of rule 25 that the class KDoc leaves out: the deadline the scheduler heard last
    // passed while the network was down
    val toldPassedDeadline =
      !online &&
        due == OutboxBacklog.Ready &&
        told is OutboxBacklog.BackingOff &&
        told.until <= now()
    if (due is OutboxBacklog.Waiting && !toldPassedDeadline) {
      rule(25, told == due) { "the scheduler last heard $told, and should have heard $due" }
    }
    // Each call tells of a backlog that held during the step: the one before it or the one after
    val calls = scheduler.calls
    for (call in calls.subList(callsChecked, calls.size)) {
      // The case of rule 25 that the class KDoc leaves out
      val leftOut = call == OutboxBacklog.Ready && callerStep && !config.checksEveryCall
      if (!leftOut) {
        rule(25, call == backlogBefore || call == due) {
          "the scheduler heard $call in a step that took the backlog from $backlogBefore to $due"
        }
      }
    }
    callsChecked = calls.size
    callerStep = false
    backlogBefore = due

    // Listener
    val heard = listeners.of("outbox ${Retries.name}")
    for (entry in 0 until operations.size) {
      val id = operations[entry].id.value
      val own = heard.filter { id in it }.map { it.replace("$id ", "").replace(" $id", "") }
      val life = own.filter { it == "queued" || it == "discarded" }
      rule(24, life == lifeDue[entry]) {
        "the listener heard $life of entry $entry, and should ${lifeDue[entry]}"
      }
      val sends = own.filter { it.startsWith("send ") || it.startsWith("sent ") }
      rule(20, sends == sendsDue[entry]) {
        "the listener heard $sends of entry $entry, and should ${sendsDue[entry]}"
      }
    }

    if (operations.size < count && leftOut(operations.size)) {
      seen += "a superseding entry was held back for the case left out of rule 17"
      if (dropsOnEnqueue(operations.size)?.let { requeued[it] } == true) {
        seen += "a superseding entry was held back behind a retried one"
      }
    }
    val waiting = (0 until count).filter { stage[it] == Stage.Pending && waits(it) }
    if (waiting.isNotEmpty() && !online) {
      seen += "an entry waited while the network was down"
    }
    val waitingLines = waiting.map(::lineOf).distinct()
    if (waitingLines.size > 1 && waiting.map { waitUntil[it] }.distinct().size > 1) {
      seen += "two lines waited with different deadlines"
    }
    if (
      waiting.isNotEmpty() && (0 until count).any { inFlight(it) && lineOf(it) !in waitingLines }
    ) {
      seen += "one line sent while another waited"
    }
    report()
  }

  /** The checks once no step is left. Rule 18. */
  fun checkEnd() {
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
    val Retries = OutboxKey<String>("retries")
  }
}

/**
 * The steps of an [OutboxRetryWorld]. `enqueue` calls the outbox. `accept`, `fail` and `reject`
 * answer a send in flight: the server takes the entry, the request fails for now, or the server
 * rejects the entry for good. `tick` lets time pass up to the next deadline. `drop` and `reconnect`
 * move the network, and `retry` and `discard` are the caller's calls.
 */
internal fun retryActions(config: RetryConfig): List<ScheduleAction<OutboxRetryWorld>> = buildList {
  for (entry in config.entries.indices) {
    add(ScheduleAction("enqueue$entry", { it.canEnqueue(entry) }, { it.enqueue(entry) }))
    add(ScheduleAction("accept$entry", { it.sendWaits(entry) }, { it.accept(entry) }))
    add(ScheduleAction("fail$entry", { it.canFail(entry) }, { it.fail(entry) }))
    add(ScheduleAction("reject$entry", { it.canReject(entry) }, { it.reject(entry) }))
    add(ScheduleAction("retry$entry", { it.canRetry(entry) }, { it.retry(entry) }))
    add(ScheduleAction("discard$entry", { it.canDiscard(entry) }, { it.discard(entry) }))
  }
  add(ScheduleAction("tick", { it.canTick() }, { it.tick() }))
  add(ScheduleAction("drop", { it.canDrop() }, { it.drop() }))
  add(ScheduleAction("reconnect", { !it.online }, { it.reconnect() }))
}
