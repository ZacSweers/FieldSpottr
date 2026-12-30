// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.testing

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isLessThanOrEqualTo
import assertk.assertions.isTrue
import dev.zacsweers.fieldspottr.data.core.Admission
import dev.zacsweers.fieldspottr.data.core.CancellableOperation
import dev.zacsweers.fieldspottr.data.core.CommandRejectedException
import dev.zacsweers.fieldspottr.data.core.DelicateDataLayerApi
import dev.zacsweers.fieldspottr.data.core.NonJoiningAdmission
import dev.zacsweers.fieldspottr.data.core.OnPrevious
import dev.zacsweers.fieldspottr.data.core.Operation
import dev.zacsweers.fieldspottr.data.core.OperationState
import dev.zacsweers.fieldspottr.data.core.Ordering
import dev.zacsweers.fieldspottr.data.core.impl.FollowsReplacement
import dev.zacsweers.fieldspottr.data.core.impl.RealActionRunner
import dev.zacsweers.fieldspottr.data.core.impl.currentCommand
import dev.zacsweers.fieldspottr.data.core.impl.invokeOnSettled
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withContext

/** How a [RunnerWorld] runs the runner's coroutines. */
internal enum class Dispatch {
  /** On the test dispatcher: a resumed coroutine runs when the explorer drains the scheduler. */
  Queued,

  /** On a dispatcher that resumes inline, as `testDataScopeFactory(eager = true)` builds. */
  Inline,

  /**
   * On a dispatcher that the world steps itself. Nothing runs until the `pump` step, which runs one
   * queued task. So a schedule can submit a command while another one's resume waits to run.
   */
  Stepped,
}

/**
 * One call a [RunnerWorld] makes on its runner. [toString] gives the short form that a model file's
 * header carries, and [parse] reads it back: the key (`n` for [Ordering.Concurrent]), the mode's
 * first letter, then one flag per property that isn't the default.
 */
internal class RunnerSpec(
  /** The ordering key, or null for [Ordering.Concurrent]. */
  val key: Int? = 0,
  val mode: OnPrevious = OnPrevious.Wait,
  /** The key of an [Admission.Join], or null. Flag `j`. */
  val joinKey: Int? = null,
  /** The key of an [Admission.Reject], or null. Flag `r`. */
  val rejectKey: Int? = null,
  /**
   * The tag of a call through `runOrJoin`, the entry that a query uses, or null for a call through
   * `run` or `runCancellable`. Flag `t`.
   */
  val tag: Int? = null,
  /** The tags a `runOrJoin` call joins. Flag `+`. */
  val joins: Set<Int> = emptySet(),
  /** The tags a `runOrJoin` call looks past for a command to join or to cancel. Flag `^`. */
  val passes: Set<Int> = emptySet(),
  /** Whether the handle follows the command that replaces or cancels this one. Flag `f`. */
  val follows: Boolean = false,
  /** Whether the call goes through `runCancellable`. Flag `x`. */
  val cancellable: Boolean = false,
  /** Whether the block gives up its key at its first gate and goes on. Flag `e`. */
  val releasable: Boolean = false,
  /**
   * Whether the block has cleanup to do when it's cancelled, which the `clean` step ends. Flag `u`.
   */
  val cleanup: Boolean = false,
  /**
   * The command whose handle this call's caller watched. The caller makes the call the moment that
   * handle settles, inside the state change. Flag `a`.
   */
  val after: Int? = null,
  /** The command this call's caller cancels right before the call. Flag `k`. */
  val cancels: Int? = null,
  /**
   * The command whose handle the block awaits before it returns. Only the schedule tests use it.
   * Flag `@`.
   */
  val awaits: Int? = null,
) {
  init {
    // The short form has nothing between two numbers, so 12 would read back as 1 and 2
    val numbers =
      listOfNotNull(key, joinKey, rejectKey, tag, after, cancels, awaits) + joins + passes
    require(numbers.all { it in 0..9 }) { "A call's numbers have one digit" }
    require(tag != null || (joins.isEmpty() && passes.isEmpty() && !follows)) {
      "Only a runOrJoin call joins by tag, passes commands or follows its replacement"
    }
    require(tag == null || (joinKey == null && rejectKey == null && !cancellable && !releasable)) {
      "A runOrJoin call has no admission, no cancel and keeps its key"
    }
    require(!cancellable || joinKey == null) { "runCancellable joins nothing" }
    require(!cancellable || !releasable) { "A runCancellable call keeps its key" }
    require(joinKey == null || rejectKey == null) { "A call has one admission" }
    require(joinKey == null || (key != null && !releasable)) {
      "A call with a join key has an ordering key and keeps it"
    }
    // A Cancel command reaches a running one that gave up its key only while the command behind
    // that one hasn't started. No engine command is built that way, so the worlds leave it out.
    require(!releasable || mode == OnPrevious.Wait) { "A command that gives up its key waits" }
  }

  val ordering: Ordering
    @OptIn(DelicateDataLayerApi::class)
    get() =
      if (key == null) {
        Ordering.Concurrent
      } else {
        Ordering.Keyed("key$key", mode)
      }

  /**
   * Whether a Cancel command from this call looks past a waiting command of another mode. Every
   * public call does. A `runOrJoin` call looks past the tags in [passes] only.
   */
  fun cancelsPast(other: RunnerSpec): Boolean = tag == null || other.tag in passes

  override fun toString(): String = buildString {
    append(key ?: "n")
    append(mode.name.first().lowercaseChar())
    joinKey?.let { append('j').append(it) }
    rejectKey?.let { append('r').append(it) }
    tag?.let { append('t').append(it) }
    if (joins.isNotEmpty()) {
      append('+').append(joins.joinToString(""))
    }
    if (passes.isNotEmpty()) {
      append('^').append(passes.joinToString(""))
    }
    if (follows) {
      append('f')
    }
    if (cancellable) {
      append('x')
    }
    if (releasable) {
      append('e')
    }
    if (cleanup) {
      append('u')
    }
    after?.let { append('a').append(it) }
    cancels?.let { append('k').append(it) }
    awaits?.let { append('@').append(it) }
  }

  companion object {
    /** Reads the form [toString] writes, like `0cx` for a cancellable Cancel command on key 0. */
    fun parse(text: String): RunnerSpec {
      val key = text[0].digitToIntOrNull()
      require(key != null || text[0] == 'n') { "No key in $text" }
      val mode = OnPrevious.entries.first { it.name.first().lowercaseChar() == text[1] }
      var at = 2
      fun digit(): Int = text[at++].digitToInt()
      fun digits(): Set<Int> {
        val found = LinkedHashSet<Int>()
        while (at < text.length && text[at].isDigit()) {
          found += digit()
        }
        return found
      }
      var joinKey: Int? = null
      var rejectKey: Int? = null
      var tag: Int? = null
      var joins = emptySet<Int>()
      var passes = emptySet<Int>()
      var follows = false
      var cancellable = false
      var releasable = false
      var cleanup = false
      var after: Int? = null
      var cancels: Int? = null
      var awaits: Int? = null
      while (at < text.length) {
        when (val flag = text[at++]) {
          'j' -> joinKey = digit()
          'r' -> rejectKey = digit()
          't' -> tag = digit()
          '+' -> joins = digits()
          '^' -> passes = digits()
          'f' -> follows = true
          'x' -> cancellable = true
          'e' -> releasable = true
          'u' -> cleanup = true
          'a' -> after = digit()
          'k' -> cancels = digit()
          '@' -> awaits = digit()
          else -> error("Unknown flag $flag in $text")
        }
      }
      return RunnerSpec(
        key,
        mode,
        joinKey,
        rejectKey,
        tag,
        joins,
        passes,
        follows,
        cancellable,
        releasable,
        cleanup,
        after,
        cancels,
        awaits,
      )
    }
  }
}

/** The calls of a [RunnerWorld] in the order it makes them, and how much else a schedule may do. */
internal class RunnerConfig(
  val commands: List<RunnerSpec>,
  /** How many blocks may throw. */
  val fails: Int = 0,
  /** How many times a caller may cancel a command through its handle. */
  val cancels: Int = 0,
  /** How many times the runner's owner may stop: 0 or 1. */
  val stops: Int = 0,
  val dispatch: Dispatch = Dispatch.Queued,
) {
  /** [commands] in the short form of [RunnerSpec.toString], separated by commas. */
  constructor(
    commands: String,
    fails: Int = 0,
    cancels: Int = 0,
    stops: Int = 0,
    dispatch: Dispatch = Dispatch.Queued,
  ) : this(commands.split(",").map { RunnerSpec.parse(it) }, fails, cancels, stops, dispatch)

  init {
    require(stops in 0..1) { "The owner stops at most once" }
    // A Cancel command's walk also reaches a replaced command that hasn't run its cancel yet, and
    // becomes the one its handle follows. When one in between doesn't follow, the handle ends as
    // that one did or as the newest did, depending on whether a pump ran between two submits.
    require(
      dispatch != Dispatch.Stepped ||
        commands
          .filter { it.mode == OnPrevious.Cancel }
          .groupBy { it.key }
          .values
          .all { line -> line.all { it.follows } || line.none { it.follows } }
    ) {
      "In a stepped world the Cancel commands on a key all follow their replacement or none do"
    }
    commands.forEachIndexed { index, spec ->
      require(spec.after == null || spec.after == index - 1) {
        "Command $index can only follow the settlement of command ${index - 1}"
      }
      require(spec.after == null || dispatch != Dispatch.Stepped) {
        "A stepped world has no caller that watches a handle"
      }
      require(
        spec.cancels == null || (spec.cancels < index && commands[spec.cancels].cancellable)
      ) {
        "Command $index can only cancel an earlier command that has a cancel"
      }
      // An inline dispatcher ends the cancelled command inside the cancel, and a queued one only
      // after the call. So whether its reject key is free, and whether a command behind it has had
      // its turn, depends on the dispatcher.
      spec.cancels?.let { cancels ->
        val cancelled = commands[cancels]
        require(spec.rejectKey == null || spec.rejectKey != cancelled.rejectKey) {
          "Command $index has the reject key of the command its caller cancels"
        }
        require(
          cancelled.key == null ||
            commands.subList(cancels + 1, index).none { it.key == cancelled.key }
        ) {
          "Command $index cancels one that another command may wait behind"
        }
      }
      // What such a call could join depends on the dispatcher: an inline one has taken the
      // settled or cancelled command off its key by the time of the call, and a queued one hasn't.
      require(
        (spec.after == null && spec.cancels == null) ||
          (spec.joinKey == null && spec.joins.isEmpty())
      ) {
        "Command $index joins, so it can't be called in a settlement or after its caller's cancel"
      }
      require(
        spec.after == null || commands[spec.after].let { it.tag == null && it.joinKey == null }
      ) {
        "Command $index follows the settlement of a handle that may show another command"
      }
    }
  }

  fun on(dispatch: Dispatch): RunnerConfig = RunnerConfig(commands, fails, cancels, stops, dispatch)

  /** The words a model file's header carries. The dispatcher isn't one of them. */
  override fun toString(): String =
    "commands=${commands.joinToString(",")} fails=$fails cancels=$cancels stops=$stops"
}

/** A dispatcher that keeps every task until [runOne], which runs the oldest. */
internal class SteppedDispatcher : CoroutineDispatcher() {
  private val tasks = ArrayDeque<Runnable>()

  val isIdle: Boolean
    get() = tasks.isEmpty()

  override fun dispatch(context: CoroutineContext, block: Runnable) {
    tasks.addLast(block)
  }

  fun runOne() {
    tasks.removeFirst().run()
  }
}

/** What a failing block throws. */
internal class BlockFailure(command: Int) : Exception("The block of command $command failed")

/**
 * One [RealActionRunner] and the commands a schedule has submitted to it.
 *
 * Every block parks at a gate that one step opens, so a step's guard reads where the engine's
 * coroutines are. A block records that it started before it parks, since a block that started and
 * was cancelled right after ends like one that never ran. A block parks at `work` until `finish` or
 * `fail`. One that gives up its key parks at `hold` first, until `release`. A cancelled block with
 * cleanup parks in it until `clean`.
 *
 * The calls are made in the order of [RunnerConfig.commands]. A schedule decides what happens
 * between them.
 *
 * [checkStep] holds the runner to what its KDoc says, worked out from the calls alone: one block
 * per key at a time, in call order, and none for a command that a newer one replaced. A call is
 * rejected exactly while its reject key is held, and never joins across a command it can't pass.
 * The model test also compares [observe] with a Lean model after every step.
 *
 * These rules were first written from the engine's behavior. Each one below names the public
 * sentence that states it, where one does. Of the 20 rules, 14 have a public sentence that says the
 * same, 2 ask for more than their sentence says, 3 have none and 1 differs from its sentence. The
 * checks don't carry these numbers.
 * 1. At most one block holds a key at a time. (`Ordering.Keyed`)
 * 2. A key's blocks start in call order. (`ActionRunner`, `Ordering.Serial`)
 * 3. A command that was replaced, or cancelled while it waited, never starts. (`ActionRunner`,
 *    `CancellableOperation.cancel`)
 * 4. No block starts after the owner stopped. (`ActionRunner.run`; it says a stop ends a command,
 *    and the rule adds calls made after the stop)
 * 5. A `Supersede` command replaces the waiting `Supersede` commands ahead of it only up to the
 *    first waiting command of another mode. An older one behind that command still runs.
 *    (`OnPrevious.Supersede`, `ActionRunner`) The KDoc says it replaces every waiting command of
 *    the same mode, "so only the newest queued command runs", and names no such stop.
 * 6. A `Cancel` command replaces the waiting `Cancel` commands and cancels a running one, also past
 *    waiting commands of other modes. (`ActionRunner`, `OnPrevious.Cancel`)
 * 7. The next command waits until a cancelled block's cleanup ends. (`CancellableOperation.cancel`,
 *    `ConflatedActionRunner`)
 * 8. A call is rejected exactly while an unsettled command holds its reject key. The key is free as
 *    soon as that command's handle settles. (`ActionRunner.run`)
 * 9. A join returns only the newest unsettled command on its key and never crosses another one.
 *    (`ActionRunner.run`)
 * 10. Commands on different keys don't wait for each other, and a command without a key waits for
 *     nothing. (`ActionRunner`, `Ordering.Concurrent`)
 * 11. The oldest command on a key has its turn once nothing ahead of it holds the key.
 *     (`ActionRunner`)
 * 12. A waiting command settles at once when it's replaced or cancelled. A running one that's
 *     cancelled stops or is in its cleanup. (`CancellableOperation.cancel`)
 * 13. A handle shows how its block ended and never settles early. A late cancel changes nothing.
 *     (`OperationState`, `CancellableOperation.cancel`)
 * 14. Each block that fails is reported once, and nothing else is reported. (`ActionRunner`,
 *     `CancellableOperation.cancel`)
 * 15. A command that awaits its own handle, or one queued behind it on its key, fails at once.
 *     Other waits don't fail. (`Operation.await`)
 * 16. A handle that follows its replacement settles as that command does, also through several
 *     replacements. (`DataQuery`, which states it for a query's fetches)
 * 17. A tagged `runOrJoin` call joins or cancels a command only past the ones it may pass. (no
 *     public sentence; the engine's own comment in `RealActionRunner.kt` states it)
 * 18. Once a command gave up its key, the next one starts beside it and later ones leave it alone.
 *     (`QueryListener`, `DataQuery.save`; they say later work doesn't wait, and the rule adds that
 *     a newer command never cancels it)
 * 19. The runner holds exactly the keys in use, and none at the end. (no public sentence; a check
 *     that finished work leaves nothing behind)
 * 20. While a command is pending, some step can move it, and every handle has settled at the end.
 *     (no public sentence; a check that waiting work can always move)
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class RunnerWorld(
  test: TestScope,
  private val scope: CoroutineScope,
  val config: RunnerConfig,
) {
  private val stepped = SteppedDispatcher()
  private val dispatcher: CoroutineContext =
    when (config.dispatch) {
      Dispatch.Queued -> EmptyCoroutineContext
      Dispatch.Inline -> UnconfinedTestDispatcher(test.testScheduler)
      Dispatch.Stepped -> stepped
    }

  /** The runner's owner. The `stop` step cancels it and leaves the world's own scope running. */
  private val owner =
    CoroutineScope(scope.coroutineContext + Job(scope.coroutineContext.job) + dispatcher)
  private val failures = ArrayList<Throwable>()
  private val releasedFailures = ArrayList<Throwable>()
  private val actions =
    RealActionRunner(
      owner,
      onReleasedFailure = { releasedFailures += it },
      onFailure = { failures += it },
    )
  val commands = config.commands.mapIndexed { index, spec -> Command(index, spec) }
  private val steps = runnerActions(config)

  /** The steps that let waiting work go on. The others make calls. */
  private val gateSteps = steps.filter { GATES.matches(it.name) }

  /** The commands whose blocks started, in that order. */
  val starts = ArrayList<Int>()

  var stopped = false
    private set

  /** Whether some command still waited for its turn when the owner stopped. */
  var waitedAtStop = false
    private set

  private var calls = 0
  private var failsTaken = 0
  private var cancelsTaken = 0
  private var expectedFailures = 0
  private var expectedReleasedFailures = 0

  /** One call: its gates, its handle, and what the world saw of its command. */
  class Command(val index: Int, val spec: RunnerSpec) {
    val hold = Gate()
    val work = Gate()
    val cleanup = Gate()
    var holdOpened = false
    var workOpened = false
    var cleanupOpened = false

    /** Set once the call is made. */
    var handle: Operation? = null

    /** The earlier command whose handle the call got, when it joined one. */
    var joined: Int? = null

    /** Whether the call's reject key turned it away. */
    var rejected = false

    /**
     * Whether an earlier command held the call's reject key at the call, so it must be rejected.
     */
    var rejectKeyHeld = false

    /** Whether the call got the handle of a command that its spec or one in between rules out. */
    var joinedWrongly = false

    /** Whether the call made a command of its own. */
    var accepted = false

    /** Whether the block started. */
    var started = false

    /** Whether the block runs and still holds its key. */
    var holding = false

    /** Whether the block gave up its key before it ended. */
    var released = false

    /** Whether the command settled, read from the runner. A following handle shows another's. */
    var settled = false

    /** Whether the block was told to throw. */
    var fails = false

    /** Whether the block returned after `finish`. */
    var finished = false

    /** Whether something cancelled the command's job: its handle, a newer command or a stop. */
    var cancelSent = false

    /** Whether a caller cancelled the command through its handle. */
    var handleCancelled = false

    /** Whether the call was made after the owner stopped. */
    var calledAfterStop = false

    /** Whether the command can never start: replaced, or cancelled or stopped while it waited. */
    var dropped = false

    /** Whether a newer command replaced this one while it waited. */
    var replaced = false

    /** The newest Cancel command that replaced or cancelled this one, for a following handle. */
    var replacedBy: Int? = null

    var startedAfterDropped = false
    var startedAfterStop = false

    /** For a block that awaits a handle: whether the runner must refuse, and whether it did. */
    var refusalExpected: Boolean? = null
    var refused: Boolean? = null

    /** Whether the command still waits or runs with nothing on its way to end it. */
    val alive: Boolean
      get() = accepted && !settled && !dropped && !cancelSent

    /** Whether the command still stands in its key's line. */
    val inLine: Boolean
      get() = accepted && !settled && !dropped && !released

    /** Whether the command still waits for its turn. */
    val waits: Boolean
      get() = inLine && !started
  }

  fun canSubmit(index: Int): Boolean = index == calls && commands[index].spec.after == null

  /** Makes the call of command [index] and records what the runner must now do, by its KDoc. */
  fun submit(index: Int) {
    val command = commands[index]
    val spec = command.spec
    spec.cancels?.let(::cancelByHandle)
    // Read before the call. On an inline dispatcher a command that the call replaces has settled
    // by the time the call returns.
    val line =
      commands.take(index).filter { it.spec.key == spec.key && it.inLine }.map { it to it.started }
    // A reject key is free once its holder's handle has settled
    command.rejectKeyHeld =
      spec.rejectKey != null &&
        commands.any { it.accepted && it.spec.rejectKey == spec.rejectKey && !it.settled }
    val handle =
      when {
        spec.tag != null ->
          actions.runOrJoin(
            spec.ordering,
            WorldTag.of(spec.tag, spec.follows),
            joins = { entry -> (entry.tag as? WorldTag)?.id in spec.joins },
            passes = { entry -> (entry.tag as? WorldTag)?.id in spec.passes },
          ) {
            body(command)
          }
        spec.cancellable ->
          actions.runCancellable(spec.ordering, spec.admission as NonJoiningAdmission) {
            body(command)
          }
        else -> actions.run(spec.ordering, spec.admission, spec.releasable) { body(command) }
      }
    calls++
    command.handle = handle
    command.calledAfterStop = stopped
    command.joined = commands.firstOrNull { it.accepted && it.handle === handle }?.index
    command.rejected =
      (handle.state.value as? OperationState.Failed)?.cause is CommandRejectedException
    command.accepted = command.joined == null && !command.rejected
    command.joinedWrongly =
      command.joined?.let { joined ->
        (spec.joinKey == null && spec.joins.isEmpty()) ||
          commands.subList(joined + 1, index).any {
            it.accepted && !it.settled && it.spec.key == spec.key && it.spec.tag !in spec.passes
          }
      } ?: false
    if (command.accepted) {
      handle.invokeOnSettled { command.settled = true }
      if (stopped) {
        command.dropped = true
      } else {
        claimAhead(command, line)
      }
    }
    commands.getOrNull(index + 1)?.let { next ->
      if (next.spec.after == index) {
        // Unconfined, so the call is made inside the state change, before the command's job
        // completes and gives up its keys
        val _ =
          scope.launch(Dispatchers.Unconfined) {
            handle.state.first { it is OperationState.Terminal }
            // The handler above may not have run yet, and the call must find this command settled
            command.settled = true
            submit(next.index)
          }
      }
    }
  }

  /**
   * What [OnPrevious] says [command] does to the commands ahead of it on its key. [line] holds them
   * in call order, each with whether its block had started. A Supersede command replaces the
   * waiting Supersede commands right ahead of it, up to the first waiting command of another mode.
   * A Cancel command replaces the waiting Cancel commands and cancels a running one, past the
   * waiting commands of other modes that it may look past. Both stop at a command that started.
   */
  private fun claimAhead(command: Command, line: List<Pair<Command, Boolean>>) {
    val spec = command.spec
    if (spec.mode == OnPrevious.Wait || spec.key == null) {
      return
    }
    for ((ahead, started) in line.asReversed()) {
      val sameMode = ahead.spec.mode == spec.mode
      if (started) {
        if (sameMode && spec.mode == OnPrevious.Cancel) {
          ahead.cancelSent = true
          ahead.replacedBy = command.index
        }
        return
      }
      if (sameMode) {
        ahead.replaced = true
        ahead.dropped = true
        if (spec.mode == OnPrevious.Cancel) {
          ahead.replacedBy = command.index
        }
      } else if (spec.mode == OnPrevious.Supersede || !spec.cancelsPast(ahead.spec)) {
        return
      }
    }
  }

  private suspend fun body(command: Command) {
    command.started = true
    starts += command.index
    command.startedAfterDropped = command.dropped
    command.startedAfterStop = stopped
    command.holding = true
    try {
      if (command.spec.releasable) {
        command.hold.pass()
        if (command.fails) {
          throw BlockFailure(command.index)
        }
        command.holding = false
        command.released = true
        val _ = currentCommand().released.complete()
      }
      command.work.pass()
      command.spec.awaits?.let { awaitHandle(command, commands[it]) }
      if (command.fails) {
        throw BlockFailure(command.index)
      }
      command.finished = true
    } catch (cancelled: CancellationException) {
      if (command.spec.cleanup) {
        withContext(NonCancellable) { command.cleanup.pass() }
      }
      throw cancelled
    } finally {
      command.holding = false
    }
  }

  /**
   * Awaits [target]'s handle from inside [command]'s block. A wait that can never end must fail at
   * once: on the command's own handle, and on a command behind it on its key. No block here gives
   * up its key, so every unsettled command on the key is behind the one that runs.
   */
  private suspend fun awaitHandle(command: Command, target: Command) {
    val handle = target.handle ?: return
    val awaited = commands[target.joined ?: target.index]
    command.refusalExpected =
      !target.rejected &&
        !awaited.settled &&
        (awaited === command || (awaited.spec.key != null && awaited.spec.key == command.spec.key))
    try {
      val _ = handle.await()
      command.refused = false
    } catch (refusal: IllegalStateException) {
      // A CancellationException is an IllegalStateException on the JVM
      if (refusal is CancellationException) {
        throw refusal
      }
      command.refused = true
    }
  }

  fun canRelease(index: Int): Boolean = commands[index].let { it.hold.waiting && !it.holdOpened }

  fun release(index: Int) {
    commands[index].holdOpened = true
    commands[index].hold.open()
  }

  fun canFinish(index: Int): Boolean = commands[index].let { it.work.waiting && !it.workOpened }

  fun finish(index: Int) {
    commands[index].workOpened = true
    commands[index].work.open()
  }

  fun canFail(index: Int): Boolean =
    failsTaken < config.fails && (canRelease(index) || canFinish(index))

  /** Makes the block throw at the gate it's parked at. */
  fun fail(index: Int) {
    val command = commands[index]
    failsTaken++
    command.fails = true
    if (command.released) {
      expectedReleasedFailures++
    } else {
      expectedFailures++
    }
    if (canRelease(index)) {
      release(index)
    } else {
      finish(index)
    }
  }

  fun canCancel(index: Int): Boolean =
    cancelsTaken < config.cancels && commands[index].spec.cancellable && commands[index].alive

  fun cancel(index: Int) {
    cancelsTaken++
    cancelByHandle(index)
  }

  private fun cancelByHandle(index: Int) {
    val command = commands[index]
    if (command.alive) {
      command.cancelSent = true
      command.handleCancelled = true
      if (!command.started) {
        command.dropped = true
      }
    }
    // A command that has ended gets the cancel too, which must change nothing
    (command.handle as CancellableOperation).cancel()
  }

  fun canClean(index: Int): Boolean =
    commands[index].let { it.cleanup.waiting && !it.cleanupOpened }

  fun clean(index: Int) {
    commands[index].cleanupOpened = true
    commands[index].cleanup.open()
  }

  fun canStop(): Boolean = config.stops > 0 && !stopped

  /** Stops the owner. The flag goes first, since an inline dispatcher resumes work in the call. */
  fun stop() {
    stopped = true
    commands.forEach { command ->
      if (command.accepted && !command.settled) {
        command.cancelSent = true
        if (!command.started) {
          waitedAtStop = waitedAtStop || !command.dropped
          command.dropped = true
        }
      }
    }
    owner.cancel()
  }

  fun canPump(): Boolean = !stepped.isIdle

  fun pump() {
    stepped.runOne()
  }

  /** Lets every coroutine that a cancel can't reach finish, once the world's scope is cancelled. */
  fun close() {
    commands.forEach { it.cleanup.open() }
    while (!stepped.isIdle) {
      stepped.runOne()
    }
  }

  /** The names of the steps this world offers now, in the order of [runnerActions]. */
  fun enabled(): List<String> = steps.filter { it.enabled(this) }.map { it.name }

  /**
   * What a test and the Lean model can both see: one letter per call for its handle (`-` before the
   * call, `q` queued, `r` running, `s` succeeded, `f` failed, `c` cancelled, `x` rejected), each
   * call that joined a command with that command, the order the blocks started in, how many keys
   * the runner holds, and how many failures it reported for commands that held their key and for
   * ones that gave it up.
   */
  fun observe(): String = buildString {
    commands.forEach { append(it.handle?.letter ?: '-') }
    append('|')
    append(commands.filter { it.joined != null }.joinToString(".") { "${it.index}:${it.joined}" })
    append('|')
    append(starts.joinToString("."))
    append("|k").append(actions.keysHeld)
    append("|f").append(failures.size).append('+').append(releasedFailures.size)
  }

  /** Whether the runner has nothing left to run by itself, so its state can be read. */
  private val atRest: Boolean
    get() = stepped.isIdle

  /** What must hold after every step. */
  fun checkStep() {
    val accepted = commands.filter { it.accepted }
    accepted
      .filter { it.spec.key != null }
      .groupBy { it.spec.key }
      .forEach { (key, line) ->
        assertThat(line.count { it.holding }, "blocks that hold key $key at once")
          .isLessThanOrEqualTo(1)
        val order = starts.filter { commands[it].spec.key == key }
        assertThat(order, "the order blocks started in on key $key").isEqualTo(order.sorted())
      }
    commands.forEach { command ->
      val name = "command ${command.index}"
      assertThat(command.startedAfterDropped, "$name started after it was replaced or cancelled")
        .isFalse()
      assertThat(command.startedAfterStop, "$name started after its owner stopped").isFalse()
      assertThat(command.rejected, "$name was turned away by its reject key")
        .isEqualTo(command.rejectKeyHeld)
      assertThat(command.joinedWrongly, "$name joined a command it can't share").isFalse()
      command.refused?.let { refused ->
        assertThat(refused, "$name was refused a wait that can't end")
          .isEqualTo(command.refusalExpected)
      }
    }
    assertThat(failures.size, "reported failures").isLessThanOrEqualTo(expectedFailures)
    assertThat(releasedFailures.size, "reported failures of commands that gave up their key")
      .isLessThanOrEqualTo(expectedReleasedFailures)
    assertThat((failures + releasedFailures).all { it is BlockFailure }, "only blocks fail")
      .isTrue()
    if (!atRest) {
      return
    }
    if (config.dispatch != Dispatch.Stepped) {
      // In a stepped world a cancel can reach a block between its `fail` step and its throw
      assertThat(failures.size, "reported failures").isEqualTo(expectedFailures)
      assertThat(releasedFailures.size, "reported failures of commands that gave up their key")
        .isEqualTo(expectedReleasedFailures)
    }
    accepted.forEach { command ->
      val name = "command ${command.index}"
      if (command.dropped) {
        assertThat(command.settled, "$name settled once it was replaced or cancelled").isTrue()
      }
      if (command.cancelSent && command.started) {
        assertThat(
            command.settled || command.cleanup.waiting,
            "$name stopped running once it was cancelled",
          )
          .isTrue()
      }
    }
    val keys = accepted.filter { it.inLine }.mapNotNull { it.spec.key }.distinct().size
    val rejectKeys =
      accepted.filter { !it.settled }.mapNotNull { it.spec.rejectKey }.distinct().size
    assertThat(actions.keysHeld, "keys the runner holds").isEqualTo(keys + rejectKeys)
    accepted
      .filter { it.spec.key != null && it.inLine }
      .groupBy { it.spec.key }
      .forEach { (key, line) ->
        // A command that waits while nothing ahead of it holds its key waits for nothing
        assertThat(line.first().started, "the oldest command on key $key has its turn").isTrue()
      }
    if (accepted.any { !it.settled }) {
      // Work that waits for nothing the test can do has hung
      assertThat(gateSteps.any { it.enabled(this) }, "some step lets the pending work go on")
        .isTrue()
    }
    checkOutcomes()
  }

  /** Checks every settled handle against what its command did. */
  private fun checkOutcomes() {
    commands.forEach { command ->
      val handle = command.handle ?: return@forEach
      val name = "the handle of command ${command.index}"
      val own = commands[command.joined ?: command.index]
      if (command.rejected) {
        assertThat(handle.letter, name).isEqualTo('x')
      } else if (own.settled) {
        assertThat(handle.letter, name).isEqualTo(outcomeOf(own))
      } else {
        assertThat(handle.state.value is OperationState.Terminal, "$name settled early").isFalse()
      }
    }
  }

  /** The letter a settled command's handle must show. */
  private fun outcomeOf(command: Command): Char {
    val replacement = command.replacedBy?.let(commands::get)
    return when {
      command.finished && !command.cancelSent -> 's'
      command.fails && !command.cancelSent -> 'f'
      command.spec.follows && replacement != null ->
        if (replacement.settled) {
          outcomeOf(replacement)
        } else if (replacement.started) {
          'r'
        } else {
          'q'
        }
      else -> 'c'
    }
  }

  /** What must hold once no step is left: every call made, every handle settled, no key held. */
  fun checkEnd() {
    checkStep()
    assertThat(calls, "calls made").isEqualTo(commands.size)
    commands.forEach { command ->
      assertThat(
          command.handle?.state?.value is OperationState.Terminal,
          "the handle of command ${command.index} settled",
        )
        .isTrue()
      assertThat(command.cleanup.waiting, "command ${command.index} is in its cleanup").isFalse()
    }
    assertThat(actions.keysHeld, "keys the runner holds at the end").isEqualTo(0)
  }

  /** A tag for a `runOrJoin` call, which the world's join and pass rules read. */
  private open class WorldTag(val id: Int) {
    private class Following(id: Int) : WorldTag(id), FollowsReplacement

    companion object {
      fun of(id: Int, follows: Boolean): WorldTag =
        if (follows) {
          Following(id)
        } else {
          WorldTag(id)
        }
    }
  }

  private companion object {
    /** The steps that open a gate or run a queued task. Every other step makes a call. */
    val GATES = Regex("(release|finish|fail|clean)\\d+|pump")
  }
}

private val RunnerSpec.admission: Admission
  get() =
    when {
      joinKey != null -> Admission.Join("join$joinKey")
      rejectKey != null -> Admission.Reject("reject$rejectKey")
      else -> Admission.Queue
    }

private val Operation.letter: Char
  get() =
    when (val state = state.value) {
      OperationState.Queued -> 'q'
      OperationState.Running -> 'r'
      OperationState.Succeeded -> 's'
      is OperationState.Failed ->
        if (state.cause is CommandRejectedException) {
          'x'
        } else {
          'f'
        }
      OperationState.Cancelled -> 'c'
    }

/**
 * The steps of a [RunnerWorld], which the Lean model of the runner names the same way. A command
 * only gets the steps its spec can use, so the list a world offers stays short.
 */
internal fun runnerActions(config: RunnerConfig): List<ScheduleAction<RunnerWorld>> = buildList {
  config.commands.forEachIndexed { index, spec ->
    add(ScheduleAction("submit$index", { it.canSubmit(index) }, { it.submit(index) }))
    if (spec.releasable) {
      add(ScheduleAction("release$index", { it.canRelease(index) }, { it.release(index) }))
    }
    add(ScheduleAction("finish$index", { it.canFinish(index) }, { it.finish(index) }))
    if (config.fails > 0) {
      add(ScheduleAction("fail$index", { it.canFail(index) }, { it.fail(index) }))
    }
    if (spec.cancellable && config.cancels > 0) {
      add(ScheduleAction("cancel$index", { it.canCancel(index) }, { it.cancel(index) }))
    }
    if (spec.cleanup) {
      add(ScheduleAction("clean$index", { it.canClean(index) }, { it.clean(index) }))
    }
  }
  if (config.stops > 0) {
    add(ScheduleAction("stop", { it.canStop() }, { it.stop() }))
  }
  if (config.dispatch == Dispatch.Stepped) {
    add(ScheduleAction("pump", { it.canPump() }, { it.pump() }))
  }
}
