// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import dev.zacsweers.fieldspottr.data.core.testing.TestThread
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/**
 * Random refreshes, checks, saves and writes of one group on six threads, against a model server
 * that counts completions. Some writes and saves fail or cancel themselves. Each round then checks
 * that every handle settled, that every count matches the server's, and that no refresh made after
 * a write settled on an answer or a failure from before it.
 */
class QueryGroupThreadsTest {
  @Test
  fun `random work of one group on six threads never counts a change twice`() {
    runRounds(waitForFetches = Duration.ZERO)
  }

  /** Requests take up to a few milliseconds, so some land within the wait and some do not. */
  @Test
  fun `random work of a group whose writes wait for fetches never counts a change twice`() {
    runRounds(waitForFetches = 1.milliseconds)
  }

  private fun runRounds(waitForFetches: Duration) {
    val seed = Random.nextLong()
    val random = Random(seed)
    repeat(ROUNDS) { round -> Round(waitForFetches, seed, round, random.nextLong()).run() }
  }

  /** One round of [OPS_PER_THREAD] calls on each of [THREADS] threads, over new queries. */
  private class Round(
    waitForFetches: Duration,
    private val seed: Long,
    private val round: Int,
    private val roundSeed: Long,
  ) {
    private val server = Server()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val failures = ConcurrentLinkedQueue<Throwable>()
    private val data = DataScope.Factory(onFailure = { failures += it }).create(scope)
    private val group = data.newQueryGroup(waitForFetches)
    // Orders the calls of every thread, so a refresh knows which write calls returned before it
    private val calls = AtomicLong()
    private val writes = ConcurrentLinkedQueue<WriteCall>()
    private val saves = ConcurrentLinkedQueue<SaveCall>()
    private val refreshes = ConcurrentLinkedQueue<RefreshCall>()
    private val handles = ConcurrentLinkedQueue<Operation>()

    private val rows = List(PLAIN_QUERIES) { QueryStore.inMemory<Counted>() }
    private val pageRows = QueryStore.inMemoryByKey<Int, Counted>()
    private val plain =
      List(PLAIN_QUERIES) { index ->
        data.query(jittered(rows[index]), Freshness.NeverStale, group = group) {
          server.fetch(Target.Plain(index))
        }
      }
    private val pages =
      data.keyed(
        { page: Int -> jittered(pageRows(page)) },
        Freshness.NeverStale,
        maxFetches = 2,
        group = group,
      ) { page ->
        server.fetch(Target.Page(page))
      }
    private val targets = List(PLAIN_QUERIES) { Target.Plain(it) } + List(PAGES) { Target.Page(it) }

    private fun message(text: String) = "seed $seed, round $round: $text"

    fun run() {
      try {
        // Page 0 keeps its query for the whole round. The other pages drop theirs when idle.
        scope.launch(start = CoroutineStart.UNDISPATCHED) { pages.status(0).collect {} }
        val barrier = CyclicBarrier(THREADS)
        val threads =
          List(THREADS) { index ->
            val random = Random(roundSeed + index)
            TestThread {
              barrier.await(10, SECONDS)
              repeat(OPS_PER_THREAD) { act(random) }
            }
          }
        threads.forEach { it.joinOrFail(10_000) }
        runBlocking { check() }
      } finally {
        scope.cancel()
      }
    }

    private fun act(random: Random) {
      val target = targets[random.nextInt(targets.size)]
      when (random.nextInt(10)) {
        in 0..2 -> refresh(target)
        in 3..4 -> handles += fetchIfStale(target)
        in 5..6 -> save(target, random)
        else -> write(random)
      }
      if (random.nextInt(4) == 0) {
        Thread.yield()
      }
    }

    private fun refresh(target: Target) {
      val calledAt = calls.incrementAndGet()
      val handle = target.requestFetch(force = true)
      val call = RefreshCall(target, calledAt, handle)
      refreshes += call
      handles += handle
      // Reads the stored version as the handle settles, on the thread that settles it
      scope.launch(Dispatchers.Unconfined) {
        handle.await()
        call.storedVersion.complete(target.rows().data.value?.value?.version ?: -1)
      }
    }

    private fun fetchIfStale(target: Target): Operation = target.requestFetch(force = false)

    /**
     * One in eight fails or cancels itself. Each of those marks every query stale, and then the
     * last checks fetch new counts. So with many more of them, few rounds would end on the counts
     * that the calls themselves left.
     */
    private fun outcome(random: Random): Outcome =
      if (random.nextInt(8) == 0) {
        Outcome.entries[random.nextInt(1, Outcome.entries.size)]
      } else {
        Outcome.Succeed
      }

    /**
     * A write that completes a task in one or two targets and adds it to their stored rows. It
     * fails or cancels itself before the server has the change, or after it, now and then.
     */
    private fun write(random: Random) {
      val changed = targets.shuffled(random).take(random.nextInt(1, 3))
      val outcome = outcome(random)
      val call = WriteCall()
      val handle =
        data.write(group) {
          jitter()
          outcome.before()
          call.version = server.complete(changed)
          jitter()
          outcome.after()
          for (target in changed) {
            target.rows().addCompletion()
          }
        }
      call.returnedAt = calls.incrementAndGet()
      writes += call
      handles += handle
    }

    /**
     * A save on [target] that also completes a task in another target and adds it to that one's
     * rows, then returns [target]'s full value. It cancels itself only before the server has the
     * change.
     */
    private fun save(target: Target, random: Random) {
      val other = targets.filter { it != target }.random(random)
      val outcome = outcome(random)
      val call = SaveCall(calledAt = calls.incrementAndGet())
      saves += call
      val write: suspend () -> Counted = {
        jitter()
        outcome.before()
        call.version = server.complete(listOf(target, other))
        jitter()
        if (outcome != Outcome.CancelAfter) {
          outcome.after()
        }
        other.rows().addCompletion()
        server.answer(target)
      }
      handles +=
        when (target) {
          is Target.Plain -> plain[target.index].save(write = write)
          is Target.Page -> pages.save(target.page, write = write)
        }
    }

    private suspend fun check() {
      for (handle in handles) {
        val state = withTimeout(TIMEOUT) { handle.await() }
        if (state is OperationState.Failed) {
          assertExpected(state.cause)
        }
      }

      // The last checks fetch every query that a failed write or save left stale
      server.failing = false
      val last = targets.map { fetchIfStale(it) }
      last.forEach { assertEquals(OperationState.Succeeded, withTimeout(TIMEOUT) { it.await() }) }
      for (target in targets) {
        assertEquals(
          server.count(target),
          target.rows().data.value?.value?.count,
          message("the stored count of $target"),
        )
        val status =
          when (target) {
            is Target.Plain -> plain[target.index].status.value
            is Target.Page -> pages.status(target.page).first()
          }
        assertTrue(status !is FetchStatus.Fetching, message("$target is still $status"))
      }

      // Nothing holds the group
      withTimeout(TIMEOUT) {
        assertEquals(OperationState.Succeeded, data.write(group) {}.await(), message("a write"))
        assertEquals(
          OperationState.Succeeded,
          plain[0].refresh().await(),
          message("a last refresh"),
        )
      }

      for (save in saves) {
        val newest = newestWriteBefore(save.calledAt)
        assertTrue(
          save.version == -1 || save.version > newest,
          message("a save reached the server at ${save.version}, before a write at $newest"),
        )
      }
      for (refresh in refreshes) {
        val newest = newestWriteBefore(refresh.calledAt)
        val seen =
          when (val state = refresh.handle.state.value) {
            OperationState.Succeeded -> withTimeout(TIMEOUT) { refresh.storedVersion.await() }
            is OperationState.Failed ->
              when (val cause = state.cause) {
                is ServerFailure -> cause.version
                // A refresh that writes kept overlapping gives up with no version to check
                is IllegalStateException -> continue
                else -> fail(message("a refresh failed with $cause"), cause)
              }
            else -> fail(message("a refresh of ${refresh.target} settled $state"))
          }
        assertTrue(
          seen >= newest,
          message("a refresh of ${refresh.target} saw version $seen after a write of $newest"),
        )
      }
      failures.forEach { assertExpected(it) }
    }

    /** The newest server version of the write calls that returned before the call [at], or -1. */
    private fun newestWriteBefore(at: Long): Int =
      writes.filter { it.returnedAt < at }.maxOfOrNull { it.version } ?: -1

    private fun assertExpected(cause: Throwable) {
      val expected =
        cause is ServerFailure ||
          cause is WriteFailure ||
          (cause is IllegalStateException && "times" in cause.message.orEmpty())
      if (!expected) {
        fail(message("unexpected failure $cause"), cause)
      }
    }

    /** [store] with a random pause before each store call. */
    private fun jittered(store: InMemoryQueryStore<Counted>): QueryStore<Counted> =
      QueryStore.of(
        data = store.data,
        write = { fetched, keepsStored ->
          jitter()
          store.writeFetched(fetched, keepsStored)
        },
        clear = { keepsStored ->
          jitter()
          store.clearFetched(keepsStored)
        },
        invalidate = {
          jitter()
          store.invalidate()
        },
      )

    private fun Target.requestFetch(force: Boolean): Operation =
      when (this) {
        is Target.Plain -> plain[index].requestFetch(force)
        is Target.Page -> pages.requestFetch(page, force)
      }

    private fun Target.rows(): InMemoryQueryStore<Counted> =
      when (this) {
        is Target.Plain -> rows[index]
        is Target.Page -> pageRows(page)
      }

    /** A model server with a count per target and one version that every change raises. */
    private inner class Server {
      private val counts = HashMap<Target, Int>()
      private var version = 0

      /** Whether requests fail now and then. Off for the checks at the end of a round. */
      @Volatile var failing = true

      @Synchronized
      fun complete(changed: List<Target>): Int {
        changed.forEach { counts[it] = (counts[it] ?: 0) + 1 }
        version++
        return version
      }

      @Synchronized fun answer(target: Target) = Counted(counts[target] ?: 0, version)

      @Synchronized fun count(target: Target) = counts[target] ?: 0

      /** Reads before or after a pause, and fails now and then with the version it read. */
      suspend fun fetch(target: Target): Counted {
        val random = ThreadLocalRandom.current()
        val early = random.nextBoolean()
        var answer = answer(target)
        jitter()
        if (!early) {
          answer = answer(target)
        }
        if (failing && random.nextInt(10) == 0) {
          throw ServerFailure(answer.version)
        }
        return answer
      }
    }
  }

  /** The handle of one refresh, the call it was made at, and its stored version once settled. */
  private class RefreshCall(val target: Target, val calledAt: Long, val handle: Operation) {
    val storedVersion = CompletableDeferred<Int>()
  }

  /** One save: the call it was made at, and the version of its server change, if it made one. */
  private class SaveCall(val calledAt: Long) {
    @Volatile var version = -1
  }

  /** One write: the version of its server change, if it made one, and when its call returned. */
  private class WriteCall {
    @Volatile var version = -1
    @Volatile var returnedAt = Long.MAX_VALUE
  }

  /** What a write or save does around its server change. */
  private enum class Outcome {
    Succeed,
    FailBefore,
    FailAfter,
    CancelBefore,
    CancelAfter;

    suspend fun before() {
      when (this) {
        FailBefore -> throw WriteFailure()
        CancelBefore -> cancelSelf()
        else -> Unit
      }
    }

    suspend fun after() {
      when (this) {
        FailAfter -> throw WriteFailure()
        CancelAfter -> cancelSelf()
        else -> Unit
      }
    }
  }

  private sealed interface Target {
    data class Plain(val index: Int) : Target

    data class Page(val page: Int) : Target
  }

  private data class Counted(val count: Int, val version: Int)

  private companion object {
    const val ROUNDS = 60
    const val THREADS = 6
    const val OPS_PER_THREAD = 30
    const val PLAIN_QUERIES = 2
    const val PAGES = 3
    const val TIMEOUT = 5_000L

    /** Adds one completion to the stored count, keeping the fetch time and the version. */
    fun InMemoryQueryStore<Counted>.addCompletion() {
      update { it?.copy(value = it.value.copy(count = it.value.count + 1)) }
    }
  }

  private class ServerFailure(val version: Int) :
    Exception("The request failed at version $version")

  private class WriteFailure : Exception("The write failed")
}

/** A short random pause, so the threads interleave differently on each run. */
private suspend fun jitter() {
  val random = ThreadLocalRandom.current()
  when (random.nextInt(4)) {
    0 -> yield()
    1 -> delay(random.nextLong(0, 2))
    else -> Unit
  }
}

/** Cancels the calling coroutine, as a write or a save that cancels itself does. */
private suspend fun cancelSelf() {
  currentCoroutineContext().cancel()
  yield()
}
