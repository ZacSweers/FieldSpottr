// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.testing

import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.concurrent.atomics.update
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Runs a race: a few actors that start at once, then a property that holds in every order. The
 * [scenario] block builds one race. It creates the state, names each actor with [RaceScope.actor]
 * and gives the property to [RaceScope.after].
 *
 * Every target's own test task runs the race for [RACE_ROUNDS] rounds on real threads. The
 * `lincheckTest` Gradle task also runs it on the JVM, where it searches the actors' thread
 * schedules with Lincheck's model checker and prints the schedule that fails. A race with
 * [modelChecked] false runs as rounds there too. That task finds its classes by name, so put a race
 * in a class whose name ends in `RaceTest`.
 *
 * [scenario] runs once per schedule or round, so it builds all its own state, from fixtures that
 * are safe to use from several threads. A race never sleeps or times out, and it reads time only
 * from [RaceScope.clock].
 *
 * A `withTimeout` on [RaceScope.scope] never fires. A `delay` there never ends in the rounds. Under
 * the model checker, a `delay` that an actor's step or the property reaches returns at once,
 * because Lincheck rewrites the call. So a property has to hold whether or not a timer of the
 * engine has fired. Code that waits for a time on the clock reads it until it gets there, a
 * millisecond per read, so keep such a time a few milliseconds ahead. A far one looks like a hang
 * to the checker.
 *
 * Under the model checker, give every hash key that [scenario] stores a `hashCode` of its own, like
 * a string or a data class of strings. Lincheck gives an object without one, like a listener, a
 * plain token or an enum entry, the hash 0 in the actors and the property and its real hash in
 * [scenario]. A hash map or set that [scenario] put such a key in can't find it later. If the
 * engine keys a map that way, make that call in an actor. A query does: it orders its commands by a
 * plain key. So an actor's command never finds one that [scenario] left queued or running on the
 * same query, and the two run side by side. Start both in actors. A command that [scenario] starts
 * still settles when an actor lets it, but its cleanup can't find the key either, so the runner
 * keeps the key. Start one there only when nothing later runs on that query.
 *
 * Work that [scenario] starts runs at once under the model checker and on other threads in the
 * rounds. If a later setup step builds on it, like a second command that must queue behind a
 * running one, call [RaceScope.idle] between the two.
 *
 * Under the model checker every coroutine of [RaceScope.scope] runs on the thread that starts or
 * resumes it, up to its next suspension. So the checker orders the actors' steps, and the engine
 * work those steps start or resume. It tries those orders fewest thread switches first, up to a set
 * number, so a pass covers the orders it got to. A coroutine never runs beside the code that
 * launched it there, which the rounds on real threads do try.
 *
 * A race fails when its property throws, when an actor throws or never starts, and when a coroutine
 * of [RaceScope.scope] throws something that nothing catches. An actor that's cancelled before the
 * race ends counts as one that threw. A race also fails when work of the scope is still there after
 * the race cancelled it.
 */
internal expect fun raceTest(modelChecked: Boolean = true, scenario: RaceScope.() -> Unit)

/** How many rounds a race runs for on real threads. */
internal const val RACE_ROUNDS = 1_000

/** What a scenario builds its race from. */
internal class RaceScope(
  /**
   * Runs on the race's dispatcher, with a supervisor job. The race cancels it after the property
   * ran. Keep all of a race's work on this dispatcher. The race doesn't wait for work that moved to
   * another one, and it fails when that work is still running after the race cancelled its scope.
   */
  val scope: CoroutineScope,
  /** Moves one millisecond ahead on each read, so no two reads tie and a schedule replays. */
  val clock: Clock,
  private val idler: () -> Unit,
) {
  internal val actors = mutableListOf<RaceActor<*>>()
  internal var property: (() -> Unit)? = null
    private set

  /** Set once the scenario block returned. Nothing starts an actor added after that. */
  @Volatile internal var isBuilt = false

  /**
   * Adds an actor. All actors start at once, each as a coroutine of [scope], after this block
   * returned and the work it started went quiet. Read what the actor returned in [after]. An actor
   * that throws fails the race, so one that expects a failure catches it and returns it. The
   * property can't add one.
   */
  fun <T> actor(block: suspend () -> T): RaceActor<T> {
    check(!isBuilt) { "Add every actor in the scenario block, before the race starts" }
    val actor = RaceActor(block)
    actors += actor
    return actor
  }

  /**
   * Sets the property. It runs alone, once every actor has ended or waits for something and no
   * other work is queued or running. It can take more steps, like releasing a held command, and
   * call [idle] before it asserts on what they led to.
   */
  fun after(block: () -> Unit) {
    check(property == null) { "A race has one property" }
    property = block
  }

  /**
   * Blocks until the race has no task queued or running. Work that waits for a value, a lock or a
   * timer isn't a task, so the engine's long-lived coroutines don't hold this up.
   */
  fun idle() = idler()
}

/** One actor of a race, and what it ended with. */
@OptIn(ExperimentalAtomicApi::class)
internal class RaceActor<T>(private val block: suspend () -> T) {
  private val job = AtomicReference<Job?>(null)
  private val ended = AtomicReference<Result<T>?>(null)

  /** Whether the actor returned or threw. An actor that still waits for something hasn't. */
  val hasEnded: Boolean
    get() = ended.load() != null

  /** What the actor returned. Throws what it threw, which also fails the race. */
  val result: T
    get() = checkNotNull(ended.load()) { "This actor hasn't ended" }.getOrThrow()

  /** Whether the actor's block began. */
  internal val hasEntered: Boolean
    get() = job.load() != null

  /**
   * Whether the actor's coroutine is cancelled. Its block can't always tell. It may return a value
   * after the cancel, or throw only once the race ends.
   */
  internal val isCancelled: Boolean
    get() = job.load()?.isCancelled == true

  /** What the actor threw, or null. */
  internal val failure: Throwable?
    get() = ended.load()?.exceptionOrNull()

  /** Runs the block. [raceEnds] says whether the race has begun to cancel its scope. */
  internal suspend fun run(raceEnds: () -> Boolean) {
    job.store(currentCoroutineContext().job)
    val outcome =
      try {
        Result.success(block())
      } catch (thrown: Throwable) {
        if (thrown is CancellationException && raceEnds()) {
          // The race's own cancel ends an actor that still waited, which is no failure. The race
          // says so itself, since its cancel can reach what the actor waits for before it reaches
          // the actor's own job. A cancellation before the race ends counts, and so does any other
          // exception, also one from the actor's cleanup while the race ends.
          throw thrown
        }
        Result.failure(thrown)
      }
    ended.store(outcome)
  }
}

/** A list that a race's actors add to from several threads, for the property to read. */
@OptIn(ExperimentalAtomicApi::class)
internal class RaceLog<T> {
  private val items = AtomicReference<List<T>>(emptyList())

  /** Everything added so far, oldest first. */
  val all: List<T>
    get() = items.load()

  /** Adds [item] after everything added so far. */
  fun add(item: T) {
    items.update { it + item }
  }
}

/**
 * One run of a scenario. It builds the scenario on creation. The caller starts each actor with
 * [start], waits until the race is quiet in its own way, and then calls [finish].
 */
@OptIn(ExperimentalAtomicApi::class)
internal class Race(
  dispatcher: CoroutineDispatcher,
  private val idler: () -> Unit,
  /** Holds every actor at its start until it completes, or null to start each one at once. */
  private val gate: CompletableDeferred<Unit>?,
  scenario: RaceScope.() -> Unit,
) {
  // Only finish() attaches one failure to another. A handler that did it too could tie two
  // failures into a loop, and two handlers at once aren't safe on every target.
  private val uncaught = RaceLog<Throwable>()
  private val handler = CoroutineExceptionHandler { _, failure -> uncaught.add(failure) }
  private val scope = CoroutineScope(SupervisorJob() + dispatcher + handler)
  // Set before the race cancels its scope, so an actor can tell that cancel from any other
  private val ending = AtomicBoolean(false)
  private val race =
    try {
      RaceScope(scope, RaceClock(), idler).apply(scenario).also {
        check(it.actors.isNotEmpty()) { "A race needs an actor. Call actor()" }
        checkNotNull(it.property) { "A race needs a property. Call after()" }
        it.isBuilt = true
      }
    } catch (thrown: Throwable) {
      // Leaves nothing running of a scenario that failed part way
      scope.cancel()
      throw thrown
    }

  /** How many actors the scenario added. */
  val actorCount: Int
    get() = race.actors.size

  /** Starts the actor at [index] as a coroutine of the race's scope. */
  fun start(index: Int) {
    val actor = race.actors[index]
    val _ = scope.launch {
      gate?.await()
      actor.run(ending::load)
    }
  }

  /**
   * Runs the property and waits for what it woke, then cancels the race's scope and waits for what
   * that woke. It throws the first of these and attaches the others to it: an actor that never
   * started, what the property threw, an actor that was cancelled before the race ended, a cleanup
   * that didn't go quiet or left work behind, what an actor threw, and each failure that no
   * coroutine of the scope caught.
   */
  fun finish() {
    val failures = mutableListOf<Throwable>()
    try {
      race.actors.forEachIndexed { index, actor ->
        check(actor.hasEntered) { "Actor $index never started. Is the race's scope still active?" }
      }
      checkNotNull(race.property)()
    } catch (thrown: Throwable) {
      failures += thrown
    }
    try {
      // What the property woke runs before the race's own cancel, as it does on the JVM's inline
      // dispatcher. So an actor that the property got to throw isn't taken for one the race ended.
      idler()
      // Read before the race's own cancel, which cancels every actor that still waits
      race.actors.forEachIndexed { index, actor ->
        check(!actor.isCancelled) { "Actor $index was cancelled before the race ended" }
      }
    } catch (thrown: Throwable) {
      failures += thrown
    }
    try {
      cancel()
      idler()
      // A coroutine that outlives the cancel can also hold back a failure, since a failed
      // coroutine reports only once its children ended
      check(scope.coroutineContext.job.isCompleted) {
        "Work of the race's scope is still there after the race cancelled it"
      }
    } catch (thrown: Throwable) {
      failures += thrown
    }
    // Read after the cancel, so a throw from an actor's or the engine's cleanup counts too
    for (actor in race.actors) {
      actor.failure?.let { failures += it }
    }
    failures += uncaught.all
    val first = failures.firstOrNull() ?: return
    // By identity: a property that read a failed actor's result threw that actor's own failure, and
    // two failures that are equal are still two
    val others = mutableListOf<Throwable>()
    for (failure in failures) {
      if (failure !== first && others.none { it === failure }) {
        others += failure
      }
    }
    others.forEach(first::addSuppressed)
    throw first
  }

  /**
   * Cancels the race's scope. The rounds and the run in listed order end a race that failed before
   * [finish] this way.
   */
  fun cancel() {
    ending.store(true)
    scope.cancel()
  }
}

/**
 * The `Delay` of every race coroutine, with timers that never fire. So the engine's `delay` and
 * `withTimeout` calls start no timer thread, which a model checker couldn't see, and a race never
 * depends on real time. Under the model checker only a `delay` that the scenario block reaches gets
 * here, since Lincheck makes each later one return at once.
 */
@OptIn(InternalCoroutinesApi::class)
internal abstract class RaceDispatcher : CoroutineDispatcher(), Delay {
  final override fun scheduleResumeAfterDelay(
    timeMillis: Long,
    continuation: CancellableContinuation<Unit>,
  ) {
    // Never resumed. The delay ends only when its coroutine is cancelled
  }

  final override fun invokeOnTimeout(
    timeMillis: Long,
    block: Runnable,
    context: CoroutineContext,
  ): DisposableHandle = DisposableHandle {}
}

/**
 * Hands each task to [execute] and counts the tasks that are queued or running, which is what
 * [onIdle] waits on. The rounds on real threads use it over the default dispatcher.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class CountingRaceDispatcher(private val execute: (Runnable) -> Unit) : RaceDispatcher() {
  private class State(val busy: Int, val waiters: List<() -> Unit>)

  // Updated by compare-and-set only, so the count and the waiters change together
  private val state = AtomicReference(State(busy = 0, waiters = emptyList()))

  override fun dispatch(context: CoroutineContext, block: Runnable) {
    // Counted before it's queued, so a task is never missed between the two
    state.update { State(it.busy + 1, it.waiters) }
    execute(
      Runnable {
        try {
          block.run()
        } finally {
          taskEnded()
        }
      }
    )
  }

  private fun taskEnded() {
    while (true) {
      val current = state.load()
      val busy = current.busy - 1
      val next =
        if (busy == 0) {
          State(busy = 0, waiters = emptyList())
        } else {
          State(busy, current.waiters)
        }
      if (state.compareAndSet(current, next)) {
        if (busy == 0) {
          current.waiters.forEach { it() }
        }
        return
      }
    }
  }

  /**
   * Calls [action] once no task is queued or running, which is at once when that's so already. It
   * runs on the thread of the last task to end, so it must be quick.
   */
  fun onIdle(action: () -> Unit) {
    while (true) {
      val current = state.load()
      if (current.busy == 0) {
        action()
        return
      }
      if (state.compareAndSet(current, State(current.busy, current.waiters + action))) {
        return
      }
    }
  }
}

/** A clock for one race, which starts at a fixed time and adds a millisecond on each read. */
@OptIn(ExperimentalAtomicApi::class)
internal class RaceClock : Clock {
  private val millis = AtomicLong(START_MILLIS)

  override fun now(): Instant = Instant.fromEpochMilliseconds(millis.incrementAndFetch())

  private companion object {
    // An ordinary recent time, so nothing in a race sits at the epoch
    const val START_MILLIS = 1_700_000_000_000L
  }
}

/**
 * Runs [scenario] for [rounds] rounds on the default dispatcher's threads. Each round lets the
 * scenario's own work go quiet, releases every actor at once, waits until the race is quiet again
 * and then runs the property. A round that fails or doesn't go quiet fails the test with its
 * number.
 */
internal fun raceRounds(rounds: Int = RACE_ROUNDS, scenario: RaceScope.() -> Unit) {
  repeat(rounds) { round ->
    try {
      raceRound(scenario)
    } catch (timeout: TimeoutCancellationException) {
      throw AssertionError("Round $round of $rounds didn't go quiet in $ROUND_TIMEOUT", timeout)
    } catch (failure: Throwable) {
      throw AssertionError("Round $round of $rounds failed: $failure", failure)
    }
  }
}

/** Runs one round, and cancels its scope however the round ends. */
private fun raceRound(scenario: RaceScope.() -> Unit) {
  val dispatcher = CountingRaceDispatcher {
    Dispatchers.Default.dispatch(EmptyCoroutineContext, it)
  }
  val idler = { blockUntilIdle(dispatcher) }
  val gate = CompletableDeferred<Unit>()
  val race = Race(dispatcher, idler, gate, scenario)
  try {
    idler()
    repeat(race.actorCount) { race.start(it) }
    val _ = gate.complete(Unit)
    idler()
    race.finish()
  } finally {
    // A round that timed out before the property never got to the cancel in finish
    race.cancel()
  }
}

/**
 * Blocks the calling thread until [dispatcher] is idle. The timeout runs outside the race's
 * dispatcher, whose timers never fire.
 */
private fun blockUntilIdle(dispatcher: CountingRaceDispatcher) {
  val quiet = CompletableDeferred<Unit>()
  dispatcher.onIdle {
    val _ = quiet.complete(Unit)
  }
  runBlocking { withTimeout(ROUND_TIMEOUT) { quiet.await() } }
}

private val ROUND_TIMEOUT = 30.seconds
