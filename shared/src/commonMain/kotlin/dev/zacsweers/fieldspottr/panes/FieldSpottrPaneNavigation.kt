// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.panes

import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.coerceIn
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.window.core.layout.WindowSizeClass
import androidx.window.core.layout.WindowSizeClass.Companion.HEIGHT_DP_MEDIUM_LOWER_BOUND
import androidx.window.core.layout.WindowSizeClass.Companion.WIDTH_DP_EXPANDED_LOWER_BOUND
import androidx.window.core.layout.computeWindowSizeClass
import com.slack.circuit.runtime.Navigator
import com.slack.circuitx.adaptive.ListDetailPaneStrategy
import com.slack.circuitx.adaptive.PaneHost
import com.slack.circuitx.adaptive.PaneNavigation
import com.slack.circuitx.adaptive.PaneWindow
import com.slack.circuitx.adaptive.rememberPaneNavigation
import com.slack.circuitx.adaptive.rememberPaneWindow

internal val LocalPaneWindowSize = staticCompositionLocalOf { DpSize.Unspecified }

private val paneStrategy =
  ListDetailPaneStrategy(
    listPaneWidth = { (it.size.width * 0.4f).coerceIn(280.dp, 400.dp) },
    supportingPaneWidth = { (it.size.width * 0.33f).coerceIn(320.dp, 400.dp) },
    minHingePaneWidth = 280.dp,
  )

@Composable
internal fun rememberFieldSpottrPaneNavigation(
  navigator: Navigator,
  host: PaneHost,
): PaneNavigation =
  rememberPaneNavigation(
    navigator = navigator,
    host = host,
    strategy = paneStrategy,
    window = { size ->
      val windowSize = LocalPaneWindowSize.current.takeIf { it.isSpecified } ?: size
      val window = rememberPaneWindow(size, windowSize)
      // Portrait tablets fit our field grid starting at 700dp.
      PaneWindow(
        size = size,
        sizeClass = window.sizeClass,
        separatingHinges = window.separatingHinges,
        maxPanes = if (windowSize.width >= 700.dp) 2 else 1,
        preferredPaneWidth = window.preferredPaneWidth,
      )
    },
    divider = { VerticalDivider() },
  )

/**
 * Whether a window of [windowSize] gets a navigation rail: Material's expanded width (840dp and up)
 * with at least medium height (480dp and up), using the window size class breakpoints from
 * androidx.window. On most tablets that means landscape. Narrower windows use a navigation bar.
 */
fun isExpandedWindow(windowSize: DpSize): Boolean {
  val sizeClass =
    WindowSizeClass.BREAKPOINTS_V1.computeWindowSizeClass(
      widthDp = windowSize.width.value,
      heightDp = windowSize.height.value,
    )
  return sizeClass.isAtLeastBreakpoint(WIDTH_DP_EXPANDED_LOWER_BOUND, HEIGHT_DP_MEDIUM_LOWER_BOUND)
}
