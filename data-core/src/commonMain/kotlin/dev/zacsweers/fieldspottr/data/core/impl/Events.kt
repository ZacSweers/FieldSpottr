// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.impl

import kotlinx.coroutines.CoroutineScope

/**
 * The listener of a part in [scope]. A callback that throws goes to [handOff], and the part goes
 * on. Without that, a throw between a command's link and its start would leave its key waiting.
 */
internal class Events<out L : Any>(val listener: L, val scope: CoroutineScope) {
  inline operator fun invoke(event: L.() -> Unit) {
    try {
      listener.event()
    } catch (thrown: Throwable) {
      handOff(scope, thrown)
    }
  }
}

/** [listener] as [Events], or null when it is [none], so its part does no listener work. */
internal fun <L : Any> eventsOf(scope: CoroutineScope, listener: L, none: L): Events<L>? =
  if (listener === none) {
    null
  } else {
    Events(listener, scope)
  }
