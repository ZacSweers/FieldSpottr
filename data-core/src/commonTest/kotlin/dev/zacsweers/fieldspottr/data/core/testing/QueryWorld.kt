// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.testing

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isLessThanOrEqualTo
import assertk.assertions.isTrue
import dev.zacsweers.fieldspottr.data.core.DataQuery
import dev.zacsweers.fieldspottr.data.core.FetchStatus
import dev.zacsweers.fieldspottr.data.core.Fetched
import dev.zacsweers.fieldspottr.data.core.Freshness
import dev.zacsweers.fieldspottr.data.core.InMemoryQueryStore
import dev.zacsweers.fieldspottr.data.core.KeepsStored
import dev.zacsweers.fieldspottr.data.core.Operation
import dev.zacsweers.fieldspottr.data.core.OperationState
import dev.zacsweers.fieldspottr.data.core.QueryListener
import dev.zacsweers.fieldspottr.data.core.QueryStore
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent

/** What a [QueryWorld]'s store holds when a schedule starts. */
internal enum class StartRow(val letter: Char) {
  /** Nothing, so the first check fetches. */
  Empty('e'),
  /** A value that no check fetches for, until something marks it stale. */
  Fresh('f'),
  /** A value that's marked stale, so the first check fetches. */
  Stale('s'),
}

/**
 * How much a [QueryWorld] may do in one schedule: how many calls of each kind, and how many times a
 * request or a save's write may fail. Its text form is the header of a world in the Lean model's
 * file.
 */
internal class QueryConfig(
  val start: StartRow = StartRow.Empty,
  /** Unforced requests. */
  val requests: Int = 0,
  /** Forced requests. */
  val forces: Int = 0,
  val invalidates: Int = 0,
  /** Saves without a follow-up. */
  val saves: Int = 0,
  /** Saves with a follow-up. */
  val followed: Int = 0,
  /** How many requests may fail. */
  val fails: Int = 0,
  /** How many saves may fail in their write. */
  val writeFails: Int = 0,
  /** How many times another writer may change the server. */
  val changes: Int = 0,
  /** How many times the query's owner may stop: 0 or 1. */
  val stops: Int = 0,
  /** Whether every store read of a check parks until the `readStore` step. */
  val holdsReads: Boolean = false,
  /** Whether work runs inside the call that started or resumed it. */
  val eager: Boolean = false,
  /**
   * Whether something collects the query's `stateAutoFetch` for the whole schedule, so a check of
   * the collector's own runs first. The Lean model has no collector, so the header leaves this out.
   */
  val collects: Boolean = false,
) {
  fun eagerly(): QueryConfig =
    QueryConfig(
      start,
      requests,
      forces,
      invalidates,
      saves,
      followed,
      fails,
      writeFails,
      changes,
      stops,
      holdsReads,
      eager = true,
      collects,
    )

  override fun toString(): String =
    "start=${start.letter} requests=$requests forces=$forces invalidates=$invalidates " +
      "saves=$saves followed=$followed fails=$fails writeFails=$writeFails changes=$changes " +
      "stops=$stops holds=$holdsReads"
}

/** What a [QueryWorld] stores: the server's [count] as the server call numbered [call] read it. */
internal data class Answered(val count: Int, val call: Int)

/**
 * A store whose reads of [data] park until [release] while [holding], like a database read on a
 * slow disk. Writes go to [rows] at once. A read gets the value that [rows] holds when it's let go.
 */
internal class GatedReadStore<T>(
  private val rows: InMemoryQueryStore<T>,
  /** Whether a new read parks. A test turns it off to read the store itself. */
  var holding: Boolean,
) : QueryStore<T> by rows {
  private var gate: Gate? = null

  /**
   * What the last fetch or save wrote, as the query passed it. The row can differ by the time a
   * test reads it, since an invalidation that ran next has marked it.
   */
  var lastWritten: Fetched<T>? = null
    private set

  /** Whether a read waits for [release] now. */
  val waiting: Boolean
    get() = gate?.waiting == true

  fun release() {
    gate?.open()
  }

  override val data: Flow<Fetched<T>?> = flow {
    if (holding) {
      val mine = Gate()
      gate = mine
      mine.pass()
    }
    emitAll(rows.data)
  }

  override suspend fun writeFetched(fetched: Fetched<T>, keepsStored: KeepsStored) {
    lastWritten = fetched
    rows.writeFetched(fetched, keepsStored)
  }
}

/**
 * One [DataQuery] over a [CountServer], and the requests, invalidations and saves a schedule has
 * made.
 *
 * Every point where the query waits for the outside is a gate that one step opens. A request reads
 * the server at `read` and answers at `answer`, or throws at `fail`. A save's write changes the
 * server and returns at `write`, or throws at `failWrite`. A save's follow-up ends at
 * `endFollowUp`. With [QueryConfig.holdsReads] a check's store read waits for `readStore`. The
 * query runs one command at a time, so at most one request or write waits at once and the steps
 * need no number.
 *
 * The clock stands still. A stored value is stale when it's missing or marked, and every answer
 * carries the same fetch time, so a write always replaces what's stored.
 *
 * The world counts the `invalidate()` calls made so far and notes that count when each server call
 * starts and when it reads. So a check can say "this value was read after the newest invalidate()
 * call" without knowing how the query keeps track.
 *
 * These rules were first written from the engine's behavior. Each one below names the public
 * sentence that states it, where one does. Of the 21 rules, 14 have a public sentence that says the
 * same, 5 ask for more than their sentence says, 1 has none and 1 differs from its sentence. The
 * checks don't carry these numbers.
 * 1. A request that succeeds leaves a value that was read no earlier than the newest `invalidate()`
 *    call before the request. (`DataQuery.invalidate`; it says which fetch a request can't join,
 *    and the rule adds what's stored once the request settles)
 * 2. A request doesn't succeed before the write of a save called ahead of it has ended.
 *    (`DataQuery.requestFetch`, README "When requests overlap")
 * 3. A value whose server call began before an `invalidate()` call is stored already marked stale.
 *    (`DataQuery.invalidate`)
 * 4. A stale mark always has a cause, and an `invalidate()` call never marks a value newer than
 *    itself. (`Fetched.invalidated`, `DataQuery.invalidate`)
 * 5. While a fetch from after an `invalidate()` call runs, an older value shows as stale.
 *    (`DataQuery.invalidate`; it lets observers see the unmarked value until the mark runs, and the
 *    rule adds that this ends once the later fetch runs)
 * 6. A forced request never cancels a fetch that a queued save waits for.
 *    (`KeyedDataQueries.invalidateAndRefresh`) That KDoc says a later call for the key stops this
 *    call's fetch, and it makes no exception for a save queued between the two calls.
 * 7. No handle is `Cancelled` while the owner runs. No fetch or save here cancels itself.
 *    (`DataQuery`)
 * 8. When a newer forced fetch replaces a forced fetch, the older handle follows the newer one.
 *    (`DataQuery`, `DataQuery.requestFetch`)
 * 9. An unforced request shares the newest command when that's a check or a forced fetch, also a
 *    collector's check. (`DataQuery`; it says requests can share a fetch, and the rule adds exactly
 *    when)
 * 10. A forced request takes over a check that has started, even while the check still reads the
 *     store. (`DataQuery`, `DataQuery.requestFetch`; they say it can replace an unforced request,
 *     and the rule adds that both callers get the same command)
 * 11. At most one request or write is in flight at a time. (README "When requests overlap")
 * 12. The status is `Fetching` exactly while a request is in flight. (`FetchStatus`)
 * 13. The listener hears one `fetchEnd` for each `fetchStart`. (`QueryListener.fetchEnd`)
 * 14. Each failed request and each failed save is reported once. (`DataQuery.save`,
 *     `DataScope.query`)
 * 15. Each save that wrote gets one follow-up, and no other save does. Follow-ups run one at a
 *     time, in the order of their saves' store writes. (`DataQuery.save`)
 * 16. No follow-up starts after the owner stopped. (`DataQuery.save`; it gives the handle's
 *     outcome, and the rule adds that a waiting follow-up never starts)
 * 17. No fetch or save waits for a follow-up. (`DataQuery.save`)
 * 18. A check that finds fresh data doesn't fetch. (README "When a record is stale")
 * 19. A failed save marks the stored value stale. (`DataQuery.save`)
 * 20. `isSaving` is true until the save's store write and false at the end. (`QueryState`,
 *     `DataQuery.save`)
 * 21. While work is pending, some step can move it. At the end every handle has settled, the query
 *     is idle and one more forced request succeeds. (no public sentence; a check that waiting work
 *     can always move)
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class QueryWorld(
  private val test: TestScope,
  private val scope: CoroutineScope,
  val config: QueryConfig,
) {
  val server = CountServer()

  /** The query's owner. The `stop` step cancels it and leaves the world's own scope running. */
  private val owner = CoroutineScope(scope.coroutineContext + Job(scope.coroutineContext.job))
  val data: TestDataScope =
    test
      .testDataScopeFactory(eager = config.eager, clock = test.testClock(START))
      .create(owner, emptySet())
  val rows: InMemoryQueryStore<Answered> =
    QueryStore.inMemory(
      when (config.start) {
        StartRow.Empty -> null
        StartRow.Fresh -> Fetched(Answered(0, INITIAL), START)
        StartRow.Stale -> Fetched(Answered(0, INITIAL), START, invalidated = true)
      }
    )
  private val gated = GatedReadStore(rows, holding = config.holdsReads)

  /** The handle of each command the query queued. A call that joined a command adds none. */
  private val queued = ArrayList<Operation>()

  /** The command that started last. The query runs one at a time, so a fetch belongs to it. */
  private var running: Operation? = null
  private var fetchStarts = 0
  private var fetchEnds = 0
  private val listener =
    object : QueryListener {
      override fun commandQueued(operation: Operation) {
        queued += operation
      }

      override fun commandStart(operation: Operation) {
        running = operation
      }

      override fun fetchStart(forced: Boolean) {
        fetchStarts++
      }

      override fun fetchEnd(outcome: QueryListener.FetchOutcome) {
        fetchEnds++
      }
    }
  private val query: DataQuery<Answered> =
    data.query(gated, Freshness.staleAfter(1.hours), listener = listener, fetch = ::fetch)
  private val steps = queryActions(config)

  /**
   * Whether a collector last saw the query saving. A world that holds store reads has no such
   * collector, since its read would park too.
   */
  private var saving = false

  init {
    if (config.collects || !config.holdsReads) {
      val states =
        if (config.collects) {
          query.stateAutoFetch
        } else {
          query.state
        }
      val _ = scope.launch { states.collect { saving = it.isSaving } }
    }
  }

  /** The steps that let waiting work on the query's key go on. */
  private val keySteps = steps.filter { it.name in KEY_GATES }

  /** Every call the schedule made, in call order. */
  val calls = ArrayList<Call>()

  /** Every time the query called the server, for a fetch or for a save's write, in start order. */
  val serverCalls = ArrayList<ServerCall>()

  /** How many `invalidate()` calls the schedule has made. */
  var epoch = 0
    private set

  var stopped = false
    private set

  private var failsTaken = 0
  private var writeFailsTaken = 0
  private var changesTaken = 0

  /** Whether passing a gate no longer waits, for the last checks of a schedule. */
  private var gatesOpen = false

  /** The server call whose value the store held after the last step, or [NOTHING]. */
  private var storedCall =
    if (config.start == StartRow.Empty) {
      NOTHING
    } else {
      INITIAL
    }

  /** Whether the stored value was marked for a reason other than an `invalidate()` call. */
  private var markExcused = config.start == StartRow.Stale

  /** How many failed saves the marks above already account for. */
  private var excusedSaves = 0

  /** The requests in flight at the last `force` call that a queued save waited for. */
  private val shielded = ArrayList<ServerCall>()

  /** The saves with a follow-up, in the order of their store writes. */
  private val written = ArrayList<Call>()

  /** The saves whose follow-up started, in that order. */
  private val followed = ArrayList<Call>()
  private var followUpsRunning = 0

  /** Whether two follow-ups ran at once. */
  private var followUpsOverlapped = false

  /** Whether a follow-up started after the owner had stopped. */
  private var followedAfterStop = false

  // What the schedules reached, for the tests' covers

  var tookOver = false
    private set

  /** A forced call's own fetch was cancelled for a later forced call. */
  var replacedAForcedFetch = false
    private set

  var wroteMarked = false
    private set

  var markSkipped = false
    private set

  /** An unforced request got the handle of a check, an earlier request's or the collector's. */
  var requestJoined = false
    private set

  var forceJoined = false
    private set

  var followUpWaited = false
    private set

  var checkDidNotFetch = false
    private set

  var takenOverWhileReading = false
    private set

  /** A request got the handle of the collector's own check. */
  var collectorsCheckJoined = false
    private set

  /** A forced request got the handle of the collector's own check. */
  var collectorsCheckTakenOver = false
    private set

  /** The kinds of call a schedule makes. [letter] names the kind in [observe]. */
  enum class Kind(val letter: Char) {
    Request('r'),
    Force('f'),
    Invalidate('i'),
    Save('s'),
    Followed('a'),
  }

  /** One call: its handle, and what the world knew when the schedule made it. */
  class Call(
    val index: Int,
    val kind: Kind,
    val epoch: Int,
    val fetchesBefore: Int,
  ) {
    lateinit var handle: Operation

    /** The earliest call that got the same handle, which is this one for a command of its own. */
    var shares = index

    /** Whether the query queued a command for this call. Otherwise it shares an earlier one. */
    var ownsCommand = true

    /** A save's gate, which `write` or `failWrite` opens. */
    val write = Gate()

    /** A follow-up's gate, which `endFollowUp` opens. */
    val follow = Gate()
    var fails = false

    /** Whether a save's write block has started, and whether it has returned or thrown. */
    var writeStarted = false
    var writeEnded = false

    /** Whether a save's write block returned its answer. */
    var wrote = false

    /** Whether the handle had settled after the last step. */
    var wasSettled = false
  }

  /** One call of the server: a fetch's request, or the server's part of a save's write. */
  class ServerCall(
    val index: Int,
    val isSave: Boolean,
    val startEpoch: Int,
    /** The handle of the command that made this call. */
    val command: Operation?,
  ) {
    val read = Gate()
    val answer = Gate()
    var fails = false

    /** The `invalidate()` calls made when this call read the server, or -1 before that. */
    var readEpoch = -1
    var count = -1
    var cancelled = false

    val parked: Boolean
      get() = read.waiting || answer.waiting
  }

  private suspend fun fetch(): Answered {
    val call = ServerCall(serverCalls.size, isSave = false, startEpoch = epoch, command = running)
    serverCalls += call
    try {
      if (!gatesOpen) {
        call.read.pass()
      }
      call.count = server.count
      call.readEpoch = epoch
      if (!gatesOpen) {
        call.answer.pass()
      }
    } catch (cancelled: CancellationException) {
      call.cancelled = true
      throw cancelled
    }
    if (call.fails) {
      throw ServerFailure(call.count)
    }
    return Answered(call.count, call.index)
  }

  private fun budget(kind: Kind): Int =
    when (kind) {
      Kind.Request -> config.requests
      Kind.Force -> config.forces
      Kind.Invalidate -> config.invalidates
      Kind.Save -> config.saves
      Kind.Followed -> config.followed
    }

  fun canCall(kind: Kind): Boolean = !stopped && calls.count { it.kind == kind } < budget(kind)

  /** Makes a call of [kind] and notes which earlier call, if any, got the same handle. */
  fun call(kind: Kind) {
    if (kind == Kind.Invalidate) {
      // Counted first, since a queued fetch can start inside the call on an eager dispatcher
      epoch++
    }
    val call = Call(calls.size, kind, epoch, fetchesBefore = serverCalls.count { !it.isSave })
    val earlier = queued.toList()
    val checkWasReading = gated.waiting
    if (kind == Kind.Force) {
      shielded.clear()
      if (calls.any { it.isSave && !it.writeStarted && !it.handle.isSettled }) {
        shielded += serverCalls.filter { !it.isSave && it.parked }
      }
    }
    call.handle =
      when (kind) {
        Kind.Request -> query.requestFetch(force = false)
        Kind.Force -> query.requestFetch(force = true)
        Kind.Invalidate -> query.invalidate()
        Kind.Save -> query.save { write(call) }
        Kind.Followed -> query.save(afterSave = { followUp(call) }) { write(call) }
      }
    call.shares = calls.firstOrNull { it.handle === call.handle }?.index ?: call.index
    call.ownsCommand = earlier.none { it === call.handle }
    if (!call.ownsCommand) {
      val maker = makerOf(call.handle)
      // The collector makes no call, and all it queues is checks
      val collectorsCheck = maker == null
      val sharedCheck = collectorsCheck || maker.kind == Kind.Request
      if (collectorsCheck && kind == Kind.Request) {
        collectorsCheckJoined = true
      }
      if (collectorsCheck && kind == Kind.Force) {
        collectorsCheckTakenOver = true
      }
      when {
        kind == Kind.Request -> requestJoined = requestJoined || sharedCheck
        sharedCheck -> {
          tookOver = true
          if (checkWasReading) {
            takenOverWhileReading = true
          }
        }
        else -> forceJoined = true
      }
    }
    calls += call
  }

  /** The call whose own command has [handle], or null for a check that the collector queued. */
  private fun makerOf(handle: Operation?): Call? = calls.firstOrNull {
    it.ownsCommand && it.handle === handle
  }

  private val Call.isSave: Boolean
    get() = kind == Kind.Save || kind == Kind.Followed

  /** A save's write: it changes the server and returns the server's new count. */
  private suspend fun write(call: Call): Answered {
    call.writeStarted = true
    val request = ServerCall(serverCalls.size, isSave = true, startEpoch = epoch, command = running)
    serverCalls += request
    try {
      if (!gatesOpen) {
        call.write.pass()
      }
      if (call.fails) {
        throw WriteFailure()
      }
      server.complete()
      request.count = server.count
      request.readEpoch = epoch
      call.wrote = true
      return Answered(request.count, request.index)
    } finally {
      call.writeEnded = true
    }
  }

  private suspend fun followUp(call: Call) {
    followedAfterStop = followedAfterStop || stopped
    followUpsOverlapped = followUpsOverlapped || followUpsRunning > 0
    followed += call
    followUpsRunning++
    try {
      if (!gatesOpen) {
        call.follow.pass()
      }
    } finally {
      followUpsRunning--
    }
  }

  private fun waitingRequest(): ServerCall? = serverCalls.firstOrNull { !it.isSave && it.parked }

  fun canRead(): Boolean = waitingRequest()?.read?.waiting == true

  fun read() {
    waitingRequest()?.read?.open()
  }

  fun canAnswer(): Boolean = waitingRequest()?.answer?.waiting == true

  fun answer() {
    waitingRequest()?.answer?.open()
  }

  fun canFail(): Boolean = failsTaken < config.fails && waitingRequest() != null

  /** Fails the request in flight. One that hasn't read the server yet reads it first. */
  fun fail() {
    val request = waitingRequest() ?: return
    failsTaken++
    request.fails = true
    request.read.open()
    request.answer.open()
  }

  private fun writingSave(): Call? = calls.firstOrNull { it.write.waiting }

  fun canWrite(): Boolean = writingSave() != null

  fun write() {
    writingSave()?.write?.open()
  }

  fun canFailWrite(): Boolean = writeFailsTaken < config.writeFails && writingSave() != null

  fun failWrite() {
    val save = writingSave() ?: return
    writeFailsTaken++
    save.fails = true
    save.write.open()
  }

  fun canEndFollowUp(): Boolean = calls.any { it.follow.waiting }

  fun endFollowUp() {
    calls.firstOrNull { it.follow.waiting }?.follow?.open()
  }

  fun canReadStore(): Boolean = gated.waiting

  fun readStore() {
    gated.release()
  }

  fun canChangeServer(): Boolean = changesTaken < config.changes

  fun changeServer() {
    changesTaken++
    server.complete()
  }

  fun canStop(): Boolean = !stopped && config.stops > 0

  /** Stops the owner. The flag goes first, since an eager dispatcher resumes work in the call. */
  fun stop() {
    stopped = true
    owner.cancel()
  }

  /** The names of the steps this world offers now, in the order of [queryActions]. */
  fun enabled(): List<String> = steps.filter { it.enabled(this) }.map { it.name }

  /**
   * What a test and the Lean model can both see, in parts separated by `|`: the server's count, the
   * stored count (`-` for nothing, with `!` when marked stale), the status (`i` idle, `u` an
   * unforced fetch, `F` a forced one, `x` failed) with `+` while [saving], one entry per call, and
   * how many times the query called its fetch. A call's entry is its kind, then `p` for pending,
   * `s` for succeeded, `f` for failed or `c` for cancelled, then `=n` when it got the handle of
   * call `n`. A world with follow-ups ends with how many of them have started.
   */
  fun observe(): String = buildString {
    append(server.count).append('|')
    val stored = rows.data.value
    if (stored == null) {
      append('-')
    } else {
      append(stored.value.count)
      if (stored.invalidated) {
        append('!')
      }
    }
    append('|')
    append(
      when (val status = query.status.value) {
        FetchStatus.Idle -> 'i'
        is FetchStatus.Fetching ->
          if (status.forced) {
            'F'
          } else {
            'u'
          }
        is FetchStatus.Failed -> 'x'
      }
    )
    if (saving) {
      append('+')
    }
    append('|')
    calls.forEachIndexed { index, call ->
      if (index > 0) {
        append('.')
      }
      append(call.kind.letter).append(call.handle.outcomeLetter)
      if (call.shares != call.index) {
        append('=').append(call.shares)
      }
    }
    append('|').append(serverCalls.count { !it.isSave })
    if (config.followed > 0) {
      append('|').append(followed.size)
    }
  }

  private fun startEpochOf(call: Int): Int = serverCalls.getOrNull(call)?.startEpoch ?: 0

  private fun readEpochOf(call: Int): Int = serverCalls.getOrNull(call)?.readEpoch ?: 0

  /** What must hold after every step. */
  fun checkStep() {
    val stored = rows.data.value
    val nowStored = stored?.value?.call ?: NOTHING
    val request = waitingRequest()

    val failures = data.actionFailures.all
    assertThat(failures.all { it is WriteFailure }, "only failing saves fail: $failures").isTrue()
    assertThat(failures.size, "each failed save is reported once").isEqualTo(writeFailsTaken)
    val fetchFailures = data.fetchFailures.all
    assertThat(fetchFailures.all { it is ServerFailure }, "only failing requests: $fetchFailures")
      .isTrue()
    assertThat(fetchFailures.size, "each failed request is reported once").isEqualTo(failsTaken)

    val parked = serverCalls.count { it.parked } + calls.count { it.write.waiting }
    assertThat(parked, "requests and writes in flight at once").isLessThanOrEqualTo(1)
    assertThat(query.status.value is FetchStatus.Fetching, "the status shows a fetch")
      .isEqualTo(request != null)
    assertThat(fetchStarts - fetchEnds, "fetches the listener heard start and not end")
      .isEqualTo(
        if (request != null) {
          1
        } else {
          0
        }
      )

    // A newly written value, when its call started before the newest invalidate() call, arrives
    // already marked stale
    if (nowStored != storedCall) {
      markExcused = false
      if (stored != null && startEpochOf(nowStored) < epoch) {
        assertThat(
            gated.lastWritten?.invalidated,
            "a value from before an invalidate() call was stored marked",
          )
          .isEqualTo(true)
        wroteMarked = true
      }
      storedCall = nowStored
    }
    val failedSaves = calls.count { it.isSave && it.fails && it.handle.isSettled }
    if (failedSaves > excusedSaves) {
      // A failed save marks what's stored, since the server may have applied it
      excusedSaves = failedSaves
      markExcused = true
    }
    // A mark needs an invalidate() call made after the value's server call started
    if (stored != null && stored.invalidated && !markExcused) {
      assertThat(startEpochOf(nowStored) < epoch, "a mark on a value newer than every invalidate()")
        .isTrue()
    }
    // While a fetch runs that started after an invalidate() call, the value from before that call
    // shows as stale
    if (request != null && stored != null && !stored.invalidated) {
      assertThat(
          readEpochOf(nowStored) >= request.startEpoch,
          "a fetch from after an invalidate() call runs over an unmarked older value",
        )
        .isTrue()
    }
    assertThat(shielded.none { it.cancelled }, "a forced request cancelled across a queued save")
      .isTrue()
    shielded.clear()
    // While the owner runs, only a newer forced request cancels a forced call's own fetch
    if (!stopped && serverCalls.any { it.cancelled && makerOf(it.command)?.kind == Kind.Force }) {
      replacedAForcedFetch = true
    }

    for (call in calls) {
      val state = call.handle.state.value
      if (!stopped) {
        assertThat(state == OperationState.Cancelled, "call ${call.index} was cancelled").isFalse()
      }
      if (state is OperationState.Terminal && !call.wasSettled) {
        call.wasSettled = true
        if (state == OperationState.Succeeded) {
          settledNow(call, stored)
        }
      }
    }

    assertThat(followUpsOverlapped, "two follow-ups ran at once").isFalse()
    assertThat(followedAfterStop, "a follow-up started after its owner stopped").isFalse()
    calls
      .filter { it.kind == Kind.Followed && it.wrote && it !in written }
      .forEach {
        if (followUpsRunning > 0 && it !in followed) {
          followUpWaited = true
        }
        written += it
      }
    assertThat(followed, "follow-ups started in the order of their saves' writes")
      .isEqualTo(written.take(followed.size))

    // Work on the query's key never waits for a follow-up, or for nothing
    val waitsOnKey = calls.any { call ->
      !call.handle.isSettled && !(call.kind == Kind.Followed && call.wrote)
    }
    if (waitsOnKey) {
      assertThat(keySteps.any { it.enabled(this) }, "some step lets the query's work go on")
        .isTrue()
    }
    if (calls.any { !it.handle.isSettled }) {
      assertThat(canEndFollowUp() || keySteps.any { it.enabled(this) }, "some step is left")
        .isTrue()
    }
  }

  /** Checks a request, a forced request or an invalidation that succeeded in the last step. */
  private fun settledNow(call: Call, stored: Fetched<Answered>?) {
    when (call.kind) {
      Kind.Request,
      Kind.Force -> {
        // What a request leaves stored was read no earlier than the newest invalidate() call made
        // before the request
        assertThat(stored != null, "a request that succeeded left a value").isTrue()
        assertThat(
            readEpochOf(stored?.value?.call ?: NOTHING) >= call.epoch,
            "request ${call.index} settled on a value from before an invalidate() call",
          )
          .isTrue()
        val earlierSaves = calls.take(call.index).filter { it.isSave }
        assertThat(
            earlierSaves.all { it.writeEnded || it.handle.isSettled },
            "request ${call.index} settled before a save called before it",
          )
          .isTrue()
        if (
          call.kind == Kind.Request &&
            call.ownsCommand &&
            serverCalls.count { !it.isSave } == call.fetchesBefore
        ) {
          checkDidNotFetch = true
        }
      }
      Kind.Invalidate -> {
        if (stored != null && !stored.invalidated) {
          markSkipped = true
        }
      }
      Kind.Save,
      Kind.Followed -> {}
    }
  }

  /** What must hold once no step is left: every handle settled, and the query at rest. */
  fun checkEnd() {
    checkStep()
    calls.forEach { call ->
      assertThat(call.handle.isSettled, "call ${call.index} settled").isTrue()
    }
    assertThat(query.status.value is FetchStatus.Fetching, "the query still fetches").isFalse()
    gated.holding = false
    gatesOpen = true
    var savingAtEnd: Boolean? = null
    val _ = scope.launch { savingAtEnd = query.state.first().isSaving }
    test.runCurrent()
    assertThat(savingAtEnd, "the query still shows a save").isEqualTo(false)
    if (stopped) {
      return
    }
    assertThat(followed.map { it.index }, "the saves whose follow-up started")
      .isEqualTo(written.map { it.index })
    // Every invalidate() call had its turn, so an unmarked value was read after the newest one
    val stored = rows.data.value
    if (stored != null && !stored.invalidated) {
      assertThat(readEpochOf(stored.value.call), "the stored value's read").isEqualTo(epoch)
    }
    // A last forced request shows that nothing holds the query's key
    val last = query.requestFetch(force = true)
    test.runCurrent()
    assertThat(last.state.value, "a last forced request").isEqualTo(OperationState.Succeeded)
    assertThat(rows.data.value?.value?.count, "the stored count after a last request")
      .isEqualTo(server.count)
    assertThat(rows.data.value?.invalidated, "the stored value's mark after a last request")
      .isEqualTo(false)
  }

  /** Lets everything a cancelled schedule left parked go on, so its coroutines can end. */
  fun close() {
    gatesOpen = true
    gated.holding = false
    gated.release()
    serverCalls.forEach {
      it.read.open()
      it.answer.open()
    }
    calls.forEach {
      it.write.open()
      it.follow.open()
    }
  }

  companion object {
    val START: Instant = Instant.parse("2026-06-10T12:00:00Z")

    /** The [Answered.call] of a value that was stored before the schedule began. */
    const val INITIAL = -1

    /** What [storedCall] holds while nothing is stored. */
    private const val NOTHING = -2

    /** The steps that work on the query's key waits for. A follow-up's end isn't one of them. */
    private val KEY_GATES = setOf("read", "answer", "write", "readStore")
  }
}

/** The steps of a [QueryWorld]. The Lean model of the query's fetches uses the same names. */
internal fun queryActions(config: QueryConfig): List<ScheduleAction<QueryWorld>> = buildList {
  fun call(name: String, kind: QueryWorld.Kind) {
    add(ScheduleAction(name, { it.canCall(kind) }, { it.call(kind) }))
  }
  call("request", QueryWorld.Kind.Request)
  call("force", QueryWorld.Kind.Force)
  call("invalidate", QueryWorld.Kind.Invalidate)
  call("save", QueryWorld.Kind.Save)
  call("saveFollowed", QueryWorld.Kind.Followed)
  add(ScheduleAction("read", QueryWorld::canRead, QueryWorld::read))
  add(ScheduleAction("answer", QueryWorld::canAnswer, QueryWorld::answer))
  add(ScheduleAction("fail", QueryWorld::canFail, QueryWorld::fail))
  add(ScheduleAction("write", QueryWorld::canWrite, QueryWorld::write))
  add(ScheduleAction("failWrite", QueryWorld::canFailWrite, QueryWorld::failWrite))
  add(ScheduleAction("endFollowUp", QueryWorld::canEndFollowUp, QueryWorld::endFollowUp))
  if (config.holdsReads) {
    add(ScheduleAction("readStore", QueryWorld::canReadStore, QueryWorld::readStore))
  }
  add(ScheduleAction("serverChange", QueryWorld::canChangeServer, QueryWorld::changeServer))
  add(ScheduleAction("stop", QueryWorld::canStop, QueryWorld::stop))
}
