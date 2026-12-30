// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import kotlin.time.Instant
import kotlinx.coroutines.flow.first

/**
 * What all the outboxes running from one factory still have to send, as [DataScope.Factory.backlog]
 * reports it. An outbox runs while a data scope created with its [OutboxSender] lives. Failed
 * entries don't count, since only [Outbox.retry] or [Outbox.discard] moves them. Sent entries that
 * wait for a handle's commit don't count either, since the server has them.
 */
sealed interface OutboxBacklog {
  /** No running outbox has an entry waiting: every entry is sent, failed or discarded. */
  data object Empty : OutboxBacklog

  /** At least one entry waits. [Ready] and [BackingOff] say whether it can send now. */
  sealed interface Waiting : OutboxBacklog

  /**
   * At least one entry can be sent now or is being sent. Whether it actually goes out depends on
   * the network.
   */
  data object Ready : Waiting

  /**
   * Every waiting entry is backing off after a failed send. The first of them may send again at
   * [until].
   */
  data class BackingOff(val until: Instant) : Waiting
}

/**
 * A platform hook that learns when a factory's outboxes have entries to send, so the platform can
 * schedule a drain that runs even if the process dies, like a WorkManager request with a network
 * constraint.
 *
 * The factory calls [rowsWaiting] on each change in the combined [OutboxBacklog] of its running
 * outboxes. After a restart the same state can arrive again. The call comes on a background
 * dispatcher, or on the thread that creates a data scope or ends one, so return quickly. If a call
 * throws, the factory's failure handler hears it, and the next report from an outbox calls again,
 * even with the same state.
 *
 * The factory never tells the scheduler that the backlog is empty. It knows only the running
 * outboxes, and entries can still wait under a name that no created data scope has a sender for
 * yet. Cancelling the drain would strand them. A drain that finds nothing is cheap, so let it run.
 *
 * An outbox also reports [OutboxBacklog.Ready] after each call that writes an entry, before it
 * reads what's left to send. So a Ready call can come when nothing is left, like after
 * [Outbox.discard] of the last waiting entry.
 */
fun interface OutboxScheduler {
  /**
   * Called when at least one entry waits, and after a call that wrote an entry, as
   * [OutboxScheduler] explains. [OutboxBacklog.Ready] means some entry can send now or is sending,
   * or that a call just wrote one. [OutboxBacklog.BackingOff] means every waiting entry is backing
   * off, and a drain before the deadline finds nothing to send.
   */
  fun rowsWaiting(backlog: OutboxBacklog.Waiting)

  /**
   * A scheduler that ignores every call. It's the default, and with it entries are sent only while
   * the app process is running.
   */
  object None : OutboxScheduler {
    override fun rowsWaiting(backlog: OutboxBacklog.Waiting) {}
  }
}

/**
 * Suspends until no running outbox from this factory has an entry that can send now. It returns
 * [OutboxBacklog.Empty] once no entry is left to send, or an [OutboxBacklog.BackingOff] whose
 * deadline is when the rest may retry, so a worker can schedule itself for that time.
 *
 * Only running outboxes count, so a worker first creates the data scope with the app's senders, if
 * the app hasn't yet. The worker needs no repository, since senders drain without handles.
 *
 * An entry whose backoff deadline has passed counts as ready, so a worker that the deadline started
 * waits for its send. While the network is down, queued entries still count as ready and this keeps
 * waiting, so give the worker a network constraint and a timeout. To wait for one change, await its
 * handle.
 */
suspend fun DataScope.Factory.awaitDrained(): OutboxBacklog = backlog.first {
  it !is OutboxBacklog.Ready
}
