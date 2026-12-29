// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

/** Controls concurrency and replacement for in-memory [ActionRunner] commands. */
sealed interface Ordering {
  /** One at a time, in call order. The default for writes. */
  data object Serial : Ordering

  /**
   * One at a time per [key], while other keys run alongside. Use an entity's id, so its writes keep
   * their order and never wait on another entity's. [onPrevious] says what this command does to
   * commands on the key that chose the same mode and haven't finished.
   */
  data class Keyed(val key: Any, val onPrevious: OnPrevious = OnPrevious.Wait) : Ordering

  /**
   * No ordering: the command runs at once, beside every other command, and nothing waits for it.
   * Opt in only for a command that touches nothing another command touches.
   */
  @DelicateDataLayerApi data object Concurrent : Ordering
}

/** What a new command does to predecessors on its key that declared the same mode. */
enum class OnPrevious {
  /**
   * Queues behind them, so commands on one key run one at a time while other keys run alongside.
   */
  Wait,
  /**
   * Replaces the ones that haven't started yet and waits for one that has, so only the newest
   * queued command runs.
   */
  Supersede,
  /**
   * Cancels them whether they're queued or running. Suits a refresh or a search, where only the
   * newest request matters.
   */
  Cancel,
}

/**
 * Delivery order within an outbox, or within one key of an optimistic store set. The outbox can
 * deliver independent lines in either order, so use them only for changes that give the same result
 * both ways. A request already sent to a server can't be cancelled reliably.
 */
sealed interface OutboxOrdering {
  /** Queue in call order on the default line. Required for replacement replies. */
  data object Serial : OutboxOrdering

  /** Queue behind earlier entries on [key]. The key is persisted with the row. */
  data class Keyed(val key: String) : OutboxOrdering

  /**
   * Once this entry is stored, discard the previous waiting superseding entry on [key]. A send in
   * progress finishes first. The outbox tracks supersession in memory, so entries from a previous
   * process may send.
   *
   * Use it for absolute values, like setting a flag, since a superseded increment is lost.
   */
  data class Supersede(val key: String) : OutboxOrdering

  /** Give each entry an independent line. */
  @DelicateDataLayerApi data object Concurrent : OutboxOrdering
}
