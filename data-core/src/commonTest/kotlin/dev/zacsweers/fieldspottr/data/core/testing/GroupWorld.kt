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
import dev.zacsweers.fieldspottr.data.core.Operation
import dev.zacsweers.fieldspottr.data.core.OperationState
import dev.zacsweers.fieldspottr.data.core.QueryGroup
import dev.zacsweers.fieldspottr.data.core.QueryStore
import dev.zacsweers.fieldspottr.data.core.refresh
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent

/** How much a [GroupWorld] may do in one schedule. */
internal class GroupConfig(
  val queries: Int = 1,
  /** How many times each query may refresh. */
  val refreshes: Int = 1,
  val writes: Int = 1,
  /** How many saves the queries may make between them. */
  val saves: Int = 0,
  /** How many writes may fail after their server call. */
  val failures: Int = 0,
  /** Whether a write or save waits for the requests in flight, up to [GroupWorld.WAIT]. */
  val waits: Boolean = false,
  /**
   * Whether the request of query 1 reads the server only once query 0 has no call left, like a page
   * whose request waits for another page's data.
   */
  val needs: Boolean = false,
  /**
   * Whether a query may refresh again while its request is in flight. The second refresh then
   * shares that request or replaces it. Such a world has one query, no saves and no failing writes,
   * so the query has one fetch at a time and a request in flight serves the newest refresh.
   */
  val shares: Boolean = false,
) {
  init {
    require(!shares || (queries == 1 && saves == 0 && failures == 0)) {
      "A sharing world has one query, which only refreshes, and writes that don't fail"
    }
  }

  override fun toString(): String =
    "queries=$queries refreshes=$refreshes writes=$writes saves=$saves failures=$failures " +
      "waits=$waits needs=$needs shares=$shares"
}

/**
 * One [QueryGroup] with count queries over a [CountServer], and the refreshes, writes and saves a
 * schedule has started.
 *
 * Every point where the engine waits for the outside is a gate that one step opens. A request reads
 * the server at one gate and answers at the next, and every store write of an answer waits at a
 * third. A write parks before its server call and again before its row edit. A save parks at the
 * same two points, and its own answer then goes through its query's store gate. So a step's guard
 * reads where the engine's coroutines are parked, and a step is offered only when the engine can
 * take it.
 *
 * A write completes one task on the server and adds it to every query's stored count. A save does
 * the same for the other queries and returns the server's count for its own. A query has one
 * refresh in flight at a time, so no request shares or replaces another, unless the world sets
 * [GroupConfig.shares].
 *
 * These rules were first written from the engine's behavior. Each one below names the public
 * sentence that states it, where one does. Of the 16 rules, 13 have a public sentence that says the
 * same, 1 asks for more than its sentence says and 2 have none. The checks don't carry these
 * numbers.
 * 1. A stored count is never above the server's. (`QueryGroup`)
 * 2. Once all work is done and no write failed, each stored count equals the server's and isn't
 *    marked stale. (`QueryGroup`)
 * 3. A fetch sends its request only after the writes called before its refresh have settled.
 *    (`QueryGroup`)
 * 4. A refresh settles after the writes called before it. (`QueryGroup`)
 * 5. A save reaches the server after the writes called before it. (`QueryGroup`, `DataQuery.save`)
 * 6. While work is pending, some step can move it. (no public sentence; a check that waiting work
 *    can always move)
 * 7. A fetch that a write overlapped drops its answer and asks again. (`QueryGroup`)
 * 8. A write waits for a store call in progress, and an answer waits for a running write.
 *    (`QueryGroup`, `DataScope.write`)
 * 9. Writes run one at a time, in call order. (`QueryGroup`)
 * 10. With `waitForFetches`, a write waits for the requests in flight up to that limit and then
 *     goes. (`QueryGroup`)
 * 11. A second refresh shares the request in flight only when no write is pending. Otherwise it
 *     replaces that request. (`DataQuery.requestFetch`, `QueryGroup`; they say a forced call shares
 *     an "eligible" fetch, and the rule adds what makes one eligible)
 * 12. A fetch goes on while a save waits behind it. (`QueryGroup`)
 * 13. After a failed write, an unforced check of each query brings the server's count.
 *     (`QueryGroup`)
 * 14. A write that throws settles `Failed` with its cause and is reported. Every other call
 *     succeeds. (`OperationState.Failed`, `DataScope.newQueryGroup`)
 * 15. At the end one more write runs, and no query still fetches. (no public sentence; a check that
 *     waiting work can always move)
 * 16. A fetch that runs again keeps its handle and sends one more request each time writes overlap
 *     it. (`QueryGroup`)
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class GroupWorld(
  private val test: TestScope,
  scope: CoroutineScope,
  val config: GroupConfig,
) {
  val server = CountServer().apply { holdEvery = Read.OnRelease }
  val data: TestDataScope =
    test.testDataScopeFactory(clock = test.testClock(START)).create(scope, emptySet())
  private val group = data.newQueryGroup(if (config.waits) WAIT else Duration.ZERO)
  val rows = List(config.queries) { QueryStore.inMemory(Fetched(Counted(0, 0), START)) }
  val stores = rows.map { HeldWriteStore(it).apply { holdEvery = true } }
  val fetches = List(config.queries) { query -> TestFetch { server.respond(query) } }
  private val queries: List<DataQuery<Counted>> =
    List(config.queries) { query ->
      data.query(
        stores[query],
        Freshness.staleAfter(1.hours),
        group = group,
        fetch = fetches[query],
      )
    }
  val refreshes = List(config.queries) { ArrayList<Refresh>() }
  val saves = List(config.queries) { ArrayList<Save>() }
  val writes = ArrayList<Write>()
  private val actions = groupActions(config)

  /** Each query's refreshes and saves in call order, which is the order they take their turns. */
  private val calls = List(config.queries) { ArrayList<Any>() }

  /** Whether some request read the server after a write's server call and before its row edit. */
  var readBetweenCommitAndEdit = false
    private set

  /** How many times a wait for requests ran out. */
  var timeouts = 0
    private set

  /** Whether a write or a save was seen waiting while a request was in flight. */
  var waitedForARequest = false
    private set

  /** Whether a refresh got the handle of a refresh whose request was in flight. */
  var sharedARequest = false
    private set

  /** Whether a refresh started a request of its own in place of one in flight. */
  var replacedARequest = false
    private set

  /** A refresh call: its handle, and the writes called before it. */
  class Refresh(val handle: Operation, val earlier: List<Write>) {
    /** Whether the handle had settled after the last step. */
    var wasSettled = false
  }

  /** A write call. Its block parks at [commit] before the server call and at [edit] after it. */
  class Write {
    val commit = Gate()
    val edit = Gate()

    var fails = false

    /** Whether the block has returned or thrown. */
    var finished = false
    lateinit var handle: Operation
  }

  /** A save call, with the writes called before it. It parks where a [Write] does. */
  class Save(val earlier: List<Write>) {
    val commit = Gate()
    val edit = Gate()
    var version = -1

    /** Whether every write called before the save had finished at the save's server call. */
    var inOrder = true
    lateinit var handle: Operation
  }

  /** The steps that some coroutine of the engine waits for. The others start new work. */
  private val gateSteps = actions.filter { !STARTS.matches(it.name) }

  /**
   * A query takes one request at a time, so a refresh never shares or replaces another, unless the
   * world sets [GroupConfig.shares].
   */
  fun canRefresh(query: Int): Boolean =
    refreshes[query].size < config.refreshes &&
      (config.shares || refreshes[query].all { it.handle.isSettled })

  fun canSave(): Boolean = saves.sumOf { it.size } < config.saves

  fun refresh(query: Int) {
    val earlier = writes.toList()
    val inFlight = refreshes[query].lastOrNull()?.takeUnless { it.handle.isSettled }
    val refresh = Refresh(queries[query].refresh(), earlier)
    if (inFlight != null) {
      if (refresh.handle === inFlight.handle) {
        sharedARequest = true
      } else {
        replacedARequest = true
      }
    }
    refreshes[query] += refresh
    calls[query] += refresh
  }

  /**
   * Whether a request of [query] waits to read the server and may. With [GroupConfig.needs], the
   * request of query 1 may only once every call of query 0 settled.
   */
  fun canRead(query: Int): Boolean {
    val waitsForOther =
      config.needs &&
        query == 1 &&
        calls[0].any { call ->
          when (call) {
            is Save -> !call.handle.isSettled
            else -> !(call as Refresh).handle.isSettled
          }
        }
    return server.waitingToRead(query) != null && !waitsForOther
  }

  fun read(query: Int) {
    if (writes.any { it.edit.waiting } || saves.flatten().any { it.edit.waiting }) {
      readBetweenCommitAndEdit = true
    }
    server.waitingToRead(query)?.read()
  }

  fun write() {
    val write = Write()
    write.handle =
      data.write(group) {
        try {
          write.commit.pass()
          server.complete()
          write.edit.pass()
          if (write.fails) {
            throw WriteFailure()
          }
          rows.forEach { it.addCompletion() }
        } finally {
          write.finished = true
        }
      }
    writes += write
  }

  fun save(query: Int) {
    val save = Save(writes.toList())
    save.handle =
      queries[query].save {
        save.commit.pass()
        save.inOrder = save.earlier.all { it.finished }
        server.complete()
        save.version = server.version
        val answer = server.answer()
        save.edit.pass()
        rows.forEachIndexed { other, stored ->
          if (other != query) {
            stored.addCompletion()
          }
        }
        answer
      }
    saves[query] += save
    calls[query] += save
  }

  /** Whether nothing holds the group's lock. Every holder parks at one of these gates. */
  private fun lockIsFree(): Boolean =
    writes.none { it.commit.waiting || it.edit.waiting } &&
      saves.flatten().none { it.commit.waiting || it.edit.waiting } &&
      stores.none { it.waiting }

  /**
   * Whether a write or a save waits for requests in flight. A write or save at its turn that found
   * the lock free and still hasn't reached its first gate can only be waiting for them.
   */
  fun waitsForRequests(): Boolean {
    if (!config.waits || !lockIsFree()) {
      return false
    }
    if (writes.any { !it.handle.isSettled }) {
      return true
    }
    return calls.any { line ->
      val head = line.firstOrNull { call ->
        when (call) {
          is Save -> !call.handle.isSettled
          else -> !(call as Refresh).handle.isSettled
        }
      }
      head is Save && head.earlier.all { it.handle.isSettled }
    }
  }

  fun timeOut() {
    timeouts++
    test.advanceTimeBy(WAIT)
  }

  fun someFetchRanAgain(): Boolean =
    fetches.indices.any { fetches[it].callCount > refreshes[it].size }

  /** The names of the steps this world offers now, in the order of [actions]. */
  fun enabled(): List<String> = actions.filter { it.enabled(this) }.map { it.name }

  /**
   * What a test and the Lean model can both see: the server's count and version, then for each
   * query its stored count and version (with `!` when marked stale), how many requests it sent, and
   * one letter per refresh and per save, then one letter per write. A letter is `p` for pending,
   * `s` for succeeded, `f` for failed and `c` for cancelled. A refresh that got the same handle as
   * the refresh of its query before it has `=` after its letter.
   */
  fun observe(): String = buildString {
    append(server.count).append('.').append(server.version)
    for (query in rows.indices) {
      val stored = rows[query].data.value
      append(" q").append(query).append('=')
      if (stored == null) {
        append('-')
      } else {
        append(stored.value.count).append('.').append(stored.value.version)
        if (stored.invalidated) {
          append('!')
        }
      }
      append('/').append(fetches[query].callCount)
      append('/')
      refreshes[query].forEachIndexed { index, refresh ->
        append(refresh.handle.outcomeLetter)
        if (refresh.handle === refreshes[query].getOrNull(index - 1)?.handle) {
          append('=')
        }
      }
      append('/')
      saves[query].forEach { append(it.handle.outcomeLetter) }
    }
    append(" w=")
    writes.forEach { append(it.handle.outcomeLetter) }
  }

  /** What must hold after every step. */
  fun checkStep() {
    val inFlight =
      rows.indices.any { server.waitingToRead(it) != null || server.waitingToAnswer(it) != null }
    if (inFlight && waitsForRequests()) {
      waitedForARequest = true
    }
    data.fetchFailures.assertNone()
    val failures = data.actionFailures.all
    assertThat(failures.all { it is WriteFailure }, "only failing writes fail: $failures").isTrue()
    rows.forEachIndexed { query, stored ->
      // A count above the server's holds a completion twice
      assertThat(stored.count() ?: 0, "the stored count of query $query")
        .isLessThanOrEqualTo(server.count)
      // A fetch sends a request only once the writes called before it have settled. A query has
      // one fetch at a time, and a newer refresh shares it or replaces it, so a request that waits
      // to read serves the last one.
      if (server.waitingToRead(query) != null) {
        val unsettled = refreshes[query].last().earlier.count { !it.handle.isSettled }
        assertThat(
            unsettled,
            "writes called before a refresh of query $query that its request passed",
          )
          .isEqualTo(0)
      }
    }
    // A refresh brings what the writes called before it left, so it settles after them
    refreshes.flatten().forEach { refresh ->
      if (refresh.handle.isSettled && !refresh.wasSettled) {
        refresh.wasSettled = true
        assertThat(
            refresh.earlier.all { it.handle.isSettled },
            "a refresh settled after the writes called before it",
          )
          .isTrue()
      }
    }
    saves.flatten().forEach { save ->
      assertThat(save.inOrder, "a save reached the server after the writes called before it")
        .isTrue()
    }
    val pending =
      writes.any { !it.handle.isSettled } ||
        calls.flatten().any { call ->
          when (call) {
            is Save -> !call.handle.isSettled
            else -> !(call as Refresh).handle.isSettled
          }
        }
    if (pending) {
      // Work that waits for nothing the test can do has hung
      assertThat(gateSteps.any { it.enabled(this) }, "some step lets the pending work go on")
        .isTrue()
    }
  }

  /** What must hold once no step is left: everything settled, every count right, the group free. */
  fun checkEnd() {
    checkStep()
    writes.forEachIndexed { index, write ->
      val state = write.handle.state.value
      if (write.fails) {
        assertThat((state as? OperationState.Failed)?.cause is WriteFailure, "write $index failed")
          .isTrue()
      } else {
        assertThat(state, "write $index").isEqualTo(OperationState.Succeeded)
      }
    }
    for (query in rows.indices) {
      (refreshes[query].map { it.handle } + saves[query].map { it.handle }).forEach { handle ->
        assertThat(handle.state.value, "a refresh or save of query $query")
          .isEqualTo(OperationState.Succeeded)
      }
      if (writes.none { it.fails }) {
        assertThat(rows[query].count(), "the stored count of query $query").isEqualTo(server.count)
        assertThat(rows[query].data.value?.invalidated, "query $query is marked stale")
          .isEqualTo(false)
      }
    }
    // A failed write leaves every query stale, so a last check of each brings the count. It also
    // shows that nothing holds the group.
    server.holdEvery = null
    stores.forEach { it.holdEvery = false }
    val write = data.write(group) {}
    val checks = queries.map { it.requestFetch(force = false) }
    test.runCurrent()
    assertThat(write.state.value, "a last write").isEqualTo(OperationState.Succeeded)
    checks.forEachIndexed { query, check ->
      assertThat(check.state.value, "a last check of query $query")
        .isEqualTo(OperationState.Succeeded)
      assertThat(rows[query].count(), "the stored count of query $query after a last check")
        .isEqualTo(server.count)
      assertThat(queries[query].status.value is FetchStatus.Fetching, "query $query still fetches")
        .isFalse()
    }
  }

  companion object {
    val START: Instant = Instant.parse("2026-06-10T12:00:00Z")

    /** How long a write or a save waits for requests in flight when [GroupConfig.waits]. */
    val WAIT: Duration = 10.seconds

    /** The steps that start new work. Every other step lets waiting work go on. */
    private val STARTS = Regex("refresh\\d+|save\\d+|write")
  }
}

/** The steps of a [GroupWorld]. The Lean model of the query group uses the same names. */
internal fun groupActions(config: GroupConfig): List<ScheduleAction<GroupWorld>> = buildList {
  repeat(config.queries) { query ->
    add(ScheduleAction("refresh$query", { it.canRefresh(query) }, { it.refresh(query) }))
    add(
      ScheduleAction(
        "read$query",
        { it.canRead(query) },
        { it.read(query) },
      )
    )
    add(
      ScheduleAction(
        "answer$query",
        { it.server.waitingToAnswer(query) != null },
        { world -> world.server.waitingToAnswer(query)?.answer() },
      )
    )
    add(ScheduleAction("store$query", { it.stores[query].waiting }, { it.stores[query].release() }))
    add(ScheduleAction("save$query", { it.canSave() }, { it.save(query) }))
    add(
      ScheduleAction(
        "saveCommit$query",
        { world -> world.saves[query].any { it.commit.waiting } },
        { world -> world.saves[query].first { it.commit.waiting }.commit.open() },
      )
    )
    add(
      ScheduleAction(
        "saveEdit$query",
        { world -> world.saves[query].any { it.edit.waiting } },
        { world -> world.saves[query].first { it.edit.waiting }.edit.open() },
      )
    )
  }
  add(ScheduleAction("write", { it.writes.size < config.writes }, { it.write() }))
  add(
    ScheduleAction(
      "commit",
      { world -> world.writes.any { it.commit.waiting } },
      { world -> world.writes.first { it.commit.waiting }.commit.open() },
    )
  )
  add(
    ScheduleAction(
      "edit",
      { world -> world.writes.any { it.edit.waiting } },
      { world -> world.writes.first { it.edit.waiting }.edit.open() },
    )
  )
  add(
    ScheduleAction(
      "fail",
      { world ->
        world.writes.any { it.edit.waiting } && world.writes.count { it.fails } < config.failures
      },
      { world ->
        val write = world.writes.first { it.edit.waiting }
        write.fails = true
        write.edit.open()
      },
    )
  )
  add(ScheduleAction("timeout", { it.waitsForRequests() }, { it.timeOut() }))
}

internal val Operation.isSettled: Boolean
  get() = state.value is OperationState.Terminal

/** How the handle settled, as [GroupWorld.observe] and [QueryWorld.observe] show it. */
internal val Operation.outcomeLetter: Char
  get() =
    when (state.value) {
      OperationState.Succeeded -> 's'
      is OperationState.Failed -> 'f'
      OperationState.Cancelled -> 'c'
      else -> 'p'
    }
