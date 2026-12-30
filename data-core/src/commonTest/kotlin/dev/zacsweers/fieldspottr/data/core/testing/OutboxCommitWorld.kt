// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.testing

import dev.zacsweers.fieldspottr.data.core.DataScope
import dev.zacsweers.fieldspottr.data.core.EntryId
import dev.zacsweers.fieldspottr.data.core.Fetched
import dev.zacsweers.fieldspottr.data.core.InMemoryQueryStore
import dev.zacsweers.fieldspottr.data.core.KeepsStored
import dev.zacsweers.fieldspottr.data.core.Operation
import dev.zacsweers.fieldspottr.data.core.OperationState
import dev.zacsweers.fieldspottr.data.core.OptimisticQueryStore
import dev.zacsweers.fieldspottr.data.core.OutboxKey
import dev.zacsweers.fieldspottr.data.core.OutboxOperation
import dev.zacsweers.fieldspottr.data.core.OutboxStatus
import dev.zacsweers.fieldspottr.data.core.PendingMutation
import dev.zacsweers.fieldspottr.data.core.PermanentFailure
import dev.zacsweers.fieldspottr.data.core.QueryStore
import dev.zacsweers.fieldspottr.data.core.RetryPolicy
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent

/** How much an [OutboxCommitWorld] may do in one schedule. */
internal class CommitConfig(
  /** How many changes the caller makes, all on the default line. */
  val entries: Int,
  /** How far one `tick` moves time. */
  val tick: Duration = 10.seconds,
  /** Sends the server may reject for good. */
  val rejects: Int = 0,
  /** Commits that may fail to write the base, right after a send or when a new store attaches. */
  val lostCommits: Int = 0,
  /** How often the owner may stop. A new owner can always start. */
  val stops: Int = 0,
  /** Calls to `retry` on a sent change whose commit just failed. */
  val retries: Int = 0,
) {
  init {
    require(entries > 0) { "A world needs a change" }
  }

  /** The bounds in the words `OutboxCommitGraph.lean` prints a world's header in. */
  override fun toString(): String =
    "entries=$entries tick=${tick.inWholeSeconds} rejects=$rejects lostCommits=$lostCommits " +
      "stops=$stops retries=$retries"
}

/** What the world's base store throws when a step says so. */
internal class BaseFailure : Exception("the base store failed to write")

/**
 * A base store whose next write throws and writes nothing, once for each [failNext]. Reads, clears
 * and stale marks work.
 */
internal class FailingBase<T>(val delegate: InMemoryQueryStore<T>) : QueryStore<T> {
  /** The failures that [failNext] asked for and no write has met yet. */
  var armed = 0
    private set

  /** Every failure thrown so far, oldest first. */
  val thrown = ArrayList<BaseFailure>()

  /** Makes the next write throw. */
  fun failNext() {
    armed++
  }

  override val data: Flow<Fetched<T>?> = delegate.data

  override suspend fun writeFetched(fetched: Fetched<T>, keepsStored: KeepsStored) {
    if (armed > 0) {
      armed--
      val failure = BaseFailure()
      thrown += failure
      throw failure
    }
    delegate.writeFetched(fetched, keepsStored)
  }

  override suspend fun clearFetched(keepsStored: KeepsStored) {
    delegate.clearFetched(keepsStored)
  }

  override suspend fun invalidate() {
    delegate.invalidate()
  }
}

/**
 * The steps of an [OutboxCommitWorld] with [config]'s bounds, in the order a schedule tries them.
 */
internal fun commitActions(config: CommitConfig): List<ScheduleAction<OutboxCommitWorld>> =
  buildList {
    for (entry in 0 until config.entries) {
      add(ScheduleAction("mutate$entry", { it.canMutate(entry) }, { it.mutate(entry) }))
      add(ScheduleAction("accept$entry", { it.sendWaits(entry) }, { it.accept(entry) }))
      add(
        ScheduleAction(
          "acceptUncommitted$entry",
          { it.canAcceptUncommitted(entry) },
          { it.acceptUncommitted(entry) },
        )
      )
      add(ScheduleAction("reject$entry", { it.canReject(entry) }, { it.reject(entry) }))
      add(ScheduleAction("retry$entry", { it.canRetry(entry) }, { it.retry(entry) }))
    }
    add(ScheduleAction("tick", { it.canTick() }, { it.tick() }))
    add(ScheduleAction("stop", { it.canStop() }, { it.stop() }))
    add(ScheduleAction("start", { !it.running }, { it.start() }))
    add(ScheduleAction("attach", { it.canAttach() }, { it.attach() }))
    add(
      ScheduleAction(
        "attachUncommitted",
        { it.canAttachUncommitted() },
        { it.attachUncommitted() },
      )
    )
  }

/**
 * One optimistic store over a base store that can fail a write, under an owner that can stop and
 * start again, with the rules a caller can rely on checked after every step.
 *
 * The value is a list of numbers. Change `n` adds `n` when the list doesn't hold it, so applying a
 * change twice gives the same list, as `DataScope.optimisticStore` asks, and the list's order shows
 * the order the commits ran in.
 *
 * The rules come from `data-core/README.md` and the KDoc of the public API. None comes from the
 * engine's code. Numbers up to 46 are the rules of [OutboxRetryWorld] and [OutboxStoreWorld],
 * checked here again where they apply. The rules of this world:
 * 47. The visible value is the base with the changes the base doesn't hold yet applied in order. A
 *     change shows from `mutate` on, also once the server took it and its commit hasn't run, and
 *     stops showing when it fails for good. (`OptimisticQueryStore`)
 * 48. When the server takes a change its operation succeeds, whether or not the commit works.
 *     (README "Delivery milestones", `DataScope.optimisticStore`)
 * 49. A commit writes the change into the base, and nothing else does. The base holds the committed
 *     changes in the order they were sent. (`DataScope.optimisticStore`, `OutboxEntry.isOwed`)
 * 50. `pending` lists the stored changes that are queued, sending or failed, oldest first, and no
 *     sent change. (`Mutations.pending`, README "Delivery milestones")
 * 51. `retry` of a sent change whose commit is the only thing outstanding succeeds and sends
 *     nothing. (`Mutations.retry`)
 * 52. The store's failure handler hears the error of a commit that failed.
 *     (`DataScope.optimisticStore`)
 * 53. A new owner's store shows the stored changes again and commits the ones the server took.
 *     (`OptimisticQueryStore`, README "Delivery milestones")
 * 54. A commit of a change that another owner made marks the base stale, and no later commit clears
 *     the mark. (`OptimisticQueryStore`, `Fetched.invalidated`)
 *
 * Rule 44 is the one this world is for: a commit that fails sends no second request and runs again
 * after a backoff, and a later change's commit waits behind it.
 *
 * Where the docs are silent the world checks nothing:
 * - A commit that failed runs again after a backoff whose length the docs don't give. At the
 *   instant it failed the base doesn't hold the change. Once time has moved it may or may not,
 *   until the schedule ends or a new owner's store attaches.
 * - The docs don't say whether `retry` of a change whose commit failed runs the commit at once, so
 *   after the call the base may or may not hold it.
 * - After a stop cut a send off, the docs don't say whether the next owner's `pending` shows the
 *   change as queued or sending, so the world checks only that it's listed.
 * - No rule says the base is fresh when no commit of another owner's change ran, so rule 54 is
 *   checked one way.
 *
 * The world leaves out the same step as [OutboxStoreWorld]: no store attaches while a send is in
 * flight and a change waits for its commit. Rule 39 failed on the engine there, and the owner
 * hasn't decided which side changes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class OutboxCommitWorld(
  private val test: TestScope,
  private val scope: CoroutineScope,
  val config: CommitConfig,
) {
  private val listeners = RecordingEventListeners()
  private val factoryHeard = TestFailures()
  private val clock = test.testClock(START)
  private val factory =
    DataScope.Factory(
      onFailure = factoryHeard,
      clock = clock,
      retry = RetryPolicy(maxAttempts = 3) { 10.seconds },
      listeners = listeners,
    )

  /** The caller's own base store. */
  private val base = FailingBase(QueryStore.inMemory<List<Int>>())

  private val count = config.entries

  // What the caller's own code saw

  /** The requests the server got for each change, and how many of them it took. */
  private val requests = IntArray(count)
  private val delivered = IntArray(count)

  /** The changes whose sends started, in that order. */
  private val started = ArrayList<Int>()
  private var startsChecked = 0

  private val gates = arrayOfNulls<Gate>(count)
  private val answers = arrayOfNulls<Throwable>(count)
  private val senderHeard = ArrayList<Throwable>()
  private val storeHeard = ArrayList<Throwable>()

  /** Every rule the current step broke, each with what the world saw. */
  private val broken = ArrayList<String>()

  /** The latest visible value of the store attached now, and whether it has given one. */
  private var visible: List<Int>? = null
  private var visibleRead = false

  /** `pending` of the store attached now, or null before its first list. */
  private var pending: List<PendingMutation<Int>>? = null

  // The owner

  private var ownerJob: Job? = null
  private var data: DataScope? = null
  private var store: OptimisticQueryStore<List<Int>, Int>? = null

  /** How many owners have started, the running one included. */
  private var owners = 0

  val running: Boolean
    get() = ownerJob != null

  val attached: Boolean
    get() = store != null

  // The world's account of what the rules say

  private enum class Stage {
    NotCalled,
    Pending,
    Failed,
    Sent,
  }

  /** Where a sent change's commit stands. */
  private enum class Commit {
    /** The change isn't sent. */
    None,

    /** No store is attached, so the base waits for one. */
    Owed,

    /** A store is attached and nothing failed, so the base holds the change. */
    Done,

    /**
     * The commit failed at this instant, or waits behind one that did. A failed commit runs again
     * after a backoff, so the base doesn't hold the change until time moves.
     */
    Held,

    /** The commit failed, or waits behind one that did, and it may have run again since. */
    Unknown,
  }

  private sealed interface Expect {
    data object Unsettled : Expect

    data object Succeeded : Expect

    data object Cancelled : Expect

    /** Failed with [cause] somewhere in its cause chain. */
    class FailedWith(val cause: Throwable) : Expect
  }

  private class Followed(
    val name: String,
    val entry: Int,
    val handle: Operation,
    var expect: Expect,
    /** The rule that asks for [expect]. */
    var rule: Int,
  )

  private val stage = Array(count) { Stage.NotCalled }
  private val commit = Array(count) { Commit.None }

  /** The rule behind where each change's commit stands: 46, 39, 44 or 53. */
  private val commitRule = IntArray(count) { 46 }

  /** The changes a stop cut off in flight, until their next send starts. */
  private val cutOff = BooleanArray(count)

  /** The changes the server took, in that order. */
  private val accepted = ArrayList<Int>()

  /** Whether a store committed a change that an earlier owner made. */
  private var staleDue = false

  /** The sent changes whose commit didn't run under the owner that made them. */
  private val leftBehind = BooleanArray(count)

  /** The sent changes that `retry` was called on, which rule 51 says aren't sent again. */
  private val retried = BooleanArray(count)

  private val followed = ArrayList<Followed>()
  private val operations = ArrayList<OutboxOperation>()

  /** How many rejections the sender's failure handler must have heard. */
  private var rejected = 0

  private var rejects = 0
  private var lostCommits = 0
  private var stops = 0
  private var retries = 0

  /** Things a schedule did or reached, for a test's covers. */
  val seen = HashSet<String>()

  init {
    startOwner()
    attachStore()
  }

  private fun startOwner() {
    val job = Job(scope.coroutineContext.job)
    ownerJob = job
    data =
      factory.create(
        CoroutineScope(scope.coroutineContext + job),
        setOf(Changes.sender(onFailure = { senderHeard += it }, send = ::send)),
      )
    owners++
  }

  private fun attachStore() {
    val attaching =
      checkNotNull(data)
        .optimisticStore(
          Changes,
          base = base,
          apply = { current, change ->
            val list = current.orEmpty()
            if (change in list) {
              list
            } else {
              list + change
            }
          },
          onFailure = { storeHeard += it },
        )
    store = attaching
    visible = null
    visibleRead = false
    pending = null
    val owner = CoroutineScope(scope.coroutineContext + checkNotNull(ownerJob))
    val _ = owner.launch {
      attaching.data.collect {
        visible = it?.value
        visibleRead = true
      }
    }
    val _ = owner.launch { attaching.pending.collect { pending = it } }
  }

  private fun store(): OptimisticQueryStore<List<Int>, Int> =
    checkNotNull(store) { "No store is attached" }

  private fun inFlight(entry: Int): Boolean = gates[entry]?.waiting == true

  /**
   * The world's server. It counts the request, parks until a step answers it, and then takes the
   * change or throws what the step chose. A stop cancels a request that is parked here.
   */
  private suspend fun send(change: Int, id: EntryId) {
    requests[change]++
    started += change
    if (!running) {
      broken += "rule 33: change $change sent while no owner ran"
    }
    if (operations[change].id != id) {
      broken += "rule 30: change $change was sent with the id $id"
    }
    if (cutOff[change]) {
      seen += "a change that a stop cut off sent again"
    }
    if (!attached) {
      seen += "a change sent with no store attached"
    }
    cutOff[change] = false
    val gate = Gate()
    gates[change] = gate
    gate.pass()
    val answer = answers[change]
    answers[change] = null
    if (answer != null) {
      throw answer
    }
    delivered[change]++
  }

  private fun settle(entry: Int, outcome: Expect, rule: Int) {
    for (handle in followed) {
      if (handle.entry == entry && handle.expect == Expect.Unsettled) {
        handle.expect = outcome
        handle.rule = rule
      }
    }
  }

  // Steps

  fun canMutate(entry: Int): Boolean = attached && operations.size == entry

  /** The caller makes change [entry]. Rule 47: it shows at once. */
  fun mutate(entry: Int) {
    stage[entry] = Stage.Pending
    if (owners > 1) {
      seen += "a later owner took a new change"
    }
    val operation = store().mutate(entry)
    operations += operation
    followed += Followed("mutate$entry", entry, operation, Expect.Unsettled, 1)
    followed += Followed("stored$entry", entry, operation.stored, Expect.Succeeded, 26)
  }

  fun sendWaits(entry: Int): Boolean = inFlight(entry)

  /** Whether a commit before now failed and may not have run again. */
  private fun commitWaits(): Boolean = accepted.any {
    commit[it] == Commit.Held || commit[it] == Commit.Unknown
  }

  /** The server takes change [entry]. Rules 48 and 49. */
  fun accept(entry: Int) {
    stage[entry] = Stage.Sent
    settle(entry, Expect.Succeeded, 48)
    if (!attached) {
      commit[entry] = Commit.Owed
      commitRule[entry] = 39
      seen += "the server took a change with no store attached"
    } else if (accepted.any { commit[it] == Commit.Held }) {
      commit[entry] = Commit.Held
      commitRule[entry] = 44
      seen += "the server took a change in the instant a commit before it failed"
    } else if (accepted.any { commit[it] == Commit.Unknown }) {
      commit[entry] = Commit.Unknown
      commitRule[entry] = 44
      seen += "the server took a change while a commit before it had failed"
    } else {
      commit[entry] = Commit.Done
      commitRule[entry] = 46
    }
    accepted += entry
    gates[entry]?.open()
  }

  /** The failing write must be this change's commit, so no other commit may be waiting. */
  fun canAcceptUncommitted(entry: Int): Boolean =
    inFlight(entry) && attached && lostCommits < config.lostCommits && !commitWaits()

  /** The server takes change [entry], and the base's write for its commit throws. Rule 44. */
  fun acceptUncommitted(entry: Int) {
    lostCommits++
    base.failNext()
    stage[entry] = Stage.Sent
    settle(entry, Expect.Succeeded, 48)
    commit[entry] = Commit.Held
    commitRule[entry] = 44
    accepted += entry
    seen += "a commit failed to write the base"
    gates[entry]?.open()
  }

  fun canReject(entry: Int): Boolean = inFlight(entry) && rejects < config.rejects

  /** The server rejects change [entry] for good. Rules 6, 7 and 47: it no longer shows. */
  fun reject(entry: Int) {
    rejects++
    rejected++
    val failure = PermanentFailure("the server rejected change $entry")
    answers[entry] = failure
    stage[entry] = Stage.Failed
    settle(entry, Expect.FailedWith(failure), 7)
    seen += "the server rejected a change"
    gates[entry]?.open()
  }

  fun canTick(): Boolean = (0 until count).any { commit[it] == Commit.Held }

  /** Time passes after a commit failed, so its backoff may have ended. */
  fun tick() {
    for (entry in 0 until count) {
      if (commit[entry] == Commit.Held) {
        commit[entry] = Commit.Unknown
      }
    }
    seen += "time passed after a commit failed"
    test.advanceTimeBy(config.tick)
  }

  fun canStop(): Boolean = running && stops < config.stops

  /** The owner stops. Rule 33. */
  fun stop() {
    stops++
    for (handle in followed) {
      if (handle.expect == Expect.Unsettled) {
        handle.expect = Expect.Cancelled
        handle.rule = 33
      }
    }
    for (entry in 0 until count) {
      if (inFlight(entry)) {
        cutOff[entry] = true
        seen += "the owner stopped during a send"
      }
      if (commit[entry] == Commit.Unknown) {
        seen += "the owner stopped with a failed commit still owed"
      }
      if (commit[entry] == Commit.Held) {
        // No time has passed since the commit failed, so it can't have run again
        commit[entry] = Commit.Owed
        seen += "the owner stopped in the instant a commit failed"
      }
    }
    checkNotNull(ownerJob).cancel()
    ownerJob = null
    data = null
    store = null
    visible = null
    visibleRead = false
    pending = null
  }

  /** A new owner starts with the sender and no store. Rule 35. */
  fun start() {
    startOwner()
  }

  /** Whether a store's attach is the case of rule 39 that the class KDoc leaves out. */
  private fun attachLeftOut(): Boolean =
    (0 until count).any(::inFlight) &&
      (0 until count).any { commit[it] == Commit.Owed || commit[it] == Commit.Unknown }

  fun canAttach(): Boolean = running && !attached && !attachLeftOut()

  /** The owner builds its optimistic store. Rules 53 and 54. */
  fun attach() {
    for (entry in 0 until count) {
      if (commit[entry] == Commit.Owed) {
        leftBehind[entry] = true
        seen += "a store attached with a commit owed"
      }
      if (commit[entry] == Commit.Owed || commit[entry] == Commit.Unknown) {
        commit[entry] = Commit.Done
        commitRule[entry] = 53
        if (leftBehind[entry]) {
          // An owner after the one that made the change committed it
          staleDue = true
        }
      }
    }
    if ((0 until count).any { stage[it] == Stage.Pending }) {
      seen += "a store attached with a change still to send"
    }
    attachStore()
  }

  /** The failing write must be an owed commit's, so one has to be owed for certain. */
  fun canAttachUncommitted(): Boolean =
    canAttach() &&
      lostCommits < config.lostCommits &&
      (0 until count).any { commit[it] == Commit.Owed }

  /**
   * The owner builds its optimistic store, and the base's first write for an owed commit throws.
   * Rules 44 and 53: the changes still show, and every owed commit waits behind the failed one, so
   * none runs in this instant.
   */
  fun attachUncommitted() {
    lostCommits++
    base.failNext()
    for (entry in 0 until count) {
      if (commit[entry] == Commit.Owed) {
        leftBehind[entry] = true
        commit[entry] = Commit.Held
        commitRule[entry] = 44
      }
    }
    seen += "a new owner's commit failed to write the base"
    attachStore()
  }

  fun canRetry(entry: Int): Boolean =
    attached &&
      stage[entry] == Stage.Sent &&
      commit[entry] == Commit.Held &&
      retries < config.retries

  /**
   * The caller retries change [entry], whose commit just failed. Rule 51. The docs don't say
   * whether the call runs the commit, so no waiting commit has a known state after it.
   */
  fun retry(entry: Int) {
    retries++
    for (other in 0 until count) {
      if (commit[other] == Commit.Held) {
        commit[other] = Commit.Unknown
      }
    }
    seen += "a change whose commit failed was retried"
    retried[entry] = true
    val operation = store().retry(operations[entry].id)
    followed += Followed("retry$entry", entry, operation, Expect.Succeeded, 51)
  }

  fun enabled(): List<String> = actions.filter { it.enabled(this) }.map { it.name }

  private val actions = commitActions(config)

  // Checks

  private fun rule(number: Int, holds: Boolean, message: () -> String) {
    if (!holds) {
      broken += "rule $number: ${message()}"
    }
  }

  private fun report() {
    if (broken.isNotEmpty()) {
      val text = broken.joinToString("\n")
      broken.clear()
      throw AssertionError(text)
    }
  }

  private fun causes(failure: Throwable): Sequence<Throwable> =
    generateSequence(failure) { it.cause }

  private fun letter(state: OperationState): Char =
    when (state) {
      OperationState.Succeeded -> 's'
      is OperationState.Failed -> 'f'
      OperationState.Cancelled -> 'c'
      else -> 'p'
    }

  /** A list of changes as its numbers in a row, or `-` for none. */
  private fun digits(changes: List<Int>): String =
    if (changes.isEmpty()) {
      "-"
    } else {
      changes.joinToString("")
    }

  /**
   * What a caller can see, in the words the Lean model's `observe` uses: the seconds since the
   * start and the owner (`off`, `on` with the sender only, `att` with the store), the changes the
   * base holds, whether the base is stale, the changes the store shows, and `pending` with each
   * change's status (`q` queued, `s` sending, `f` failed). Then for each change the requests the
   * server got and took, how often `entryCommitted` reported it, and the state of its handles.
   *
   * `x` stands for a store that isn't attached. A `?` stands for something the docs don't say: the
   * base and a change's commit reports once a failed commit may have run again. The stale mark
   * prints `-` until rule 54 asks for it, since no rule says the base is fresh.
   */
  fun observe(): String = buildString {
    append("t=").append((clock.now() - START).inWholeSeconds).append(' ')
    append(
      when {
        attached -> "att"
        running -> "on"
        else -> "off"
      }
    )
    val stored = base.delegate.data.value
    append(" base=")
    if ((0 until count).any { commit[it] == Commit.Unknown }) {
      append('?')
    } else {
      append(digits(stored?.value.orEmpty()))
    }
    append(" stale=")
    if (!staleDue) {
      append('-')
    } else if (stored?.invalidated == true) {
      append('y')
    } else {
      append('n')
    }
    append(" shows=")
    if (attached) {
      append(digits(visible.orEmpty()))
    } else {
      append('x')
    }
    append(" pending=")
    val listed = pending
    if (!attached) {
      append('x')
    } else if (listed == null) {
      append("none")
    } else if (listed.isEmpty()) {
      append('-')
    } else {
      append(
        listed.joinToString(",") { change ->
          val status =
            when (change.status) {
              OutboxStatus.Queued -> 'q'
              OutboxStatus.Sending -> 's'
              is OutboxStatus.Failed -> 'f'
            }
          "${change.mutation}$status"
        }
      )
    }
    val heard = listeners.of("outbox ${Changes.name}")
    for (entry in 0 until count) {
      append(" e").append(entry).append("=r").append(requests[entry]).append('/')
      append(delivered[entry]).append(" c")
      if (commit[entry] == Commit.Unknown) {
        append('?')
      } else {
        val id = operations.getOrNull(entry)?.id?.value
        append(heard.count { it == "committed $id" })
      }
      append(" h")
      for (handle in followed) {
        if (handle.entry == entry) {
          append(letter(handle.handle.state.value))
        }
      }
    }
  }

  /** The checks after every step. */
  fun checkStep() {
    check()
    report()
  }

  private fun check() {
    // A step that asks the base to fail a write must see that write within the step
    if (base.armed > 0) {
      broken += "the base never got the write that this world asked it to fail"
    }

    // The server
    for (entry in 0 until count) {
      val onceRule =
        if (retried[entry]) {
          51
        } else if (commitRule[entry] == 44) {
          44
        } else {
          31
        }
      rule(onceRule, delivered[entry] <= 1) {
        "the server took change $entry ${delivered[entry]} times"
      }
      rule(onceRule, !inFlight(entry) || stage[entry] == Stage.Pending) {
        "the ${stage[entry]} change $entry was sent again"
      }
    }
    for (entry in started.subList(startsChecked, started.size)) {
      val older = (0 until entry).filter { stage[it] == Stage.Pending }
      rule(35, older.isEmpty()) { "change $entry sent ahead of $older" }
    }
    startsChecked = started.size
    val waiting = (0 until count).filter { stage[it] == Stage.Pending }
    val flying = waiting.filter(::inFlight)
    rule(3, flying.size <= 1) { "the sends $flying are in flight together" }
    rule(33, running || flying.isEmpty()) { "a send runs while no owner does" }
    rule(35, !running || waiting.isEmpty() || flying.isNotEmpty()) {
      "change ${waiting.firstOrNull()} can send and nothing sends"
    }

    // The commits the listener heard, oldest first
    val heard = listeners.of("outbox ${Changes.name}")
    val committed = ArrayList<Int>()
    for (event in heard) {
      if (event.startsWith("committed ")) {
        committed += operations.indexOfFirst { it.id.value == event.removePrefix("committed ") }
      }
    }

    // The base, which is the caller's own store
    val stored = base.delegate.data.value
    val held = stored?.value.orEmpty()
    rule(49, held == accepted.filter { it in held }) {
      "the base holds $held, and the server took the changes in the order $accepted"
    }
    rule(44, held == accepted.take(held.size)) {
      "the base holds $held, which skips a change of $accepted that was sent before"
    }
    for (entry in 0 until count) {
      when (commit[entry]) {
        Commit.Done -> {
          // A commit the listener heard ran, so rule 49 says the base holds its change
          val baseRule =
            if (entry in committed) {
              49
            } else {
              commitRule[entry]
            }
          rule(baseRule, entry in held) { "the base $held lacks the sent change $entry" }
        }
        Commit.Held ->
          rule(44, entry !in held) {
            "the base $held holds change $entry in the instant its commit failed"
          }
        Commit.Owed ->
          rule(39, entry !in held) {
            "the base $held holds change $entry, which no attached store has committed"
          }
        Commit.None ->
          rule(49, entry !in held) { "the base $held holds change $entry, which isn't sent" }
        Commit.Unknown -> {}
      }
    }
    if (staleDue) {
      rule(54, stored?.invalidated == true) {
        "the base isn't stale after a store committed an earlier owner's change"
      }
    }

    // The store
    if (attached) {
      val shown = (0 until count).filter { stage[it] == Stage.Pending || stage[it] == Stage.Sent }
      val showRule =
        if (owners > 1) {
          53
        } else {
          47
        }
      rule(showRule, visibleRead && visible.orEmpty() == shown) {
        "the store shows $visible, and should show $shown"
      }
      val listed = pending
      val due = (0 until count).filter { stage[it] == Stage.Pending || stage[it] == Stage.Failed }
      rule(50, listed != null && listed.map { it.mutation } == due) {
        "pending lists ${listed?.map { it.mutation }}, and should list $due"
      }
      for (change in listed.orEmpty()) {
        val entry = change.mutation
        if (entry in due && !cutOff[entry]) {
          val right =
            when (stage[entry]) {
              Stage.Failed -> change.status is OutboxStatus.Failed
              else ->
                if (inFlight(entry)) {
                  change.status == OutboxStatus.Sending
                } else {
                  change.status == OutboxStatus.Queued
                }
            }
          rule(50, right) { "pending lists change $entry as ${change.status}" }
        }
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
      }
    }

    // Failure handlers
    rule(52, base.thrown.all { thrown -> storeHeard.any { thrown in causes(it) } }) {
      "the store's failure handler heard $storeHeard, and the base threw ${base.thrown.size} times"
    }
    val strays = storeHeard.filterNot { heard -> causes(heard).any { it is BaseFailure } }
    rule(26, strays.isEmpty()) { "the store's failure handler heard $strays" }
    rule(7, senderHeard.size == rejected) {
      "the sender's failure handler heard $senderHeard, and $rejected changes were rejected"
    }
    rule(26, factoryHeard.all.isEmpty()) {
      "the factory's failure handler heard ${factoryHeard.all}"
    }

    // Listener
    for (entry in 0 until operations.size) {
      val commits = committed.count { it == entry }
      when (commit[entry]) {
        Commit.Done ->
          rule(commitRule[entry], commits == 1) {
            "the listener heard $commits commits of the sent change $entry"
          }
        Commit.Unknown ->
          rule(44, commits <= 1) { "the listener heard $commits commits of change $entry" }
        Commit.Held ->
          rule(44, commits == 0) {
            "the listener heard a commit of change $entry in the instant its commit failed"
          }
        Commit.Owed ->
          rule(39, commits == 0) {
            "the listener heard a commit of change $entry with no store attached"
          }
        Commit.None ->
          rule(46, commits == 0) { "the listener heard a commit of the unsent change $entry" }
      }
    }
    rule(44, committed == accepted.take(committed.size)) {
      "the listener heard the commits of $committed, and the changes were sent in the order " +
        "$accepted"
    }
  }

  /**
   * The checks once no step is left. Rule 18: every change is sent or failed and every handle has
   * settled. Rule 44: a commit that failed has run again by then, so the base holds every change
   * the server took.
   */
  fun checkEnd() {
    // A failed commit runs again after a backoff the docs don't give. An hour is far past any.
    test.advanceTimeBy(1.hours)
    test.runCurrent()
    for (entry in 0 until count) {
      if ((commit[entry] == Commit.Unknown || commit[entry] == Commit.Held) && attached) {
        commit[entry] = Commit.Done
        commitRule[entry] = 44
        if (leftBehind[entry]) {
          // Rule 54: an owner after the one that made the change committed it
          staleDue = true
        }
      }
    }
    check()
    for (entry in 0 until count) {
      rule(18, stage[entry] == Stage.Sent || stage[entry] == Stage.Failed) {
        "change $entry is still ${stage[entry]}"
      }
    }
    for (handle in followed) {
      rule(18, handle.handle.state.value is OperationState.Terminal) {
        "${handle.name} never settled"
      }
    }
    report()
  }

  companion object {
    val START = Instant.fromEpochSeconds(1_700_000_000)
    val Changes = OutboxKey<Int>("changes")
  }
}
