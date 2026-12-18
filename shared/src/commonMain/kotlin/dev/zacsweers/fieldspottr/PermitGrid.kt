// Copyright (C) 2024 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr

import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement.spacedBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment.Companion.BottomCenter
import androidx.compose.ui.Alignment.Companion.CenterVertically
import androidx.compose.ui.Alignment.Companion.TopEnd
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.times
import com.slack.circuit.sharedelements.SharedElementTransitionScope
import com.slack.circuit.sharedelements.SharedElementTransitionScope.AnimatedScope.Navigation
import com.slack.circuitx.adaptive.LocalPaneRole
import com.slack.circuitx.adaptive.PaneRole
import dev.zacsweers.fieldspottr.PermitState.FieldState
import dev.zacsweers.fieldspottr.PermitState.FieldState.Reserved
import dev.zacsweers.fieldspottr.data.Areas
import dev.zacsweers.fieldspottr.data.FieldGroup
import dev.zacsweers.fieldspottr.data.LiveFieldAvailability
import dev.zacsweers.fieldspottr.data.LiveGroupAvailability
import dev.zacsweers.fieldspottr.data.LivePermitAdvisory
import dev.zacsweers.fieldspottr.data.LivePermitBlock
import dev.zacsweers.fieldspottr.data.WeatherForecast
import dev.zacsweers.fieldspottr.data.withOverlapsFrom
import dev.zacsweers.fieldspottr.ui.WeatherGlyph
import dev.zacsweers.fieldspottr.ui.formatTime12
import dev.zacsweers.fieldspottr.util.AutoMeasureText
import dev.zacsweers.fieldspottr.util.ReflowText
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZoneContext
import kotlinx.datetime.toLocalDateTime

private val GridHorizontalPadding = 16.dp
private val TimeColumnWidth = 64.dp
// Three-field groups fit without scrolling on phones 384dp wide and wider
private val FieldColumnMinWidth = 96.dp
private const val OverflowCueFadeDurationMillis = 280

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun PermitGrid(
  selectedGroup: String,
  permits: PermitState?,
  areas: Areas,
  selectedDate: LocalDate,
  modifier: Modifier = Modifier,
  /** Space after the last hour, so it can scroll clear of anything covering the grid's bottom. */
  contentBottomPadding: Dp = 0.dp,
  verticalScrollState: ScrollState = rememberScrollState(),
  horizontalScrollState: ScrollState = rememberScrollState(),
  autoScrollToFirstPermit: Boolean = true,
  onAutoScrolledToFirstPermit: () -> Unit = {},
  liveAvailability: LiveGroupAvailability? = null,
  weather: WeatherForecast? = null,
  cornerSlot: (@Composable () -> Unit)? = null,
  onEventClick: (fieldName: String, index: Int, Reserved, orgVisible: Boolean) -> Unit =
    { _, _, _, _ ->
    },
) {
  val group = areas.groups[selectedGroup] ?: return
  val resolvedLiveAvailability =
    remember(group, liveAvailability) { liveAvailabilityForGrid(group, liveAvailability) }
  val numColumns = group.fields.size
  if (numColumns == 0) return

  val itemHeight = 50.dp

  // Start at the earliest available permit or 8am
  val density = LocalDensity.current
  val initialEarliestPermit =
    remember(permits) {
      permits
        ?.fields
        ?.values
        ?.flatMap { it.filterIsInstance<Reserved>().map(Reserved::start) }
        ?.minOrNull() ?: 8
    }

  val initialScrollPx =
    remember(initialEarliestPermit) {
      density.run { (initialEarliestPermit * itemHeight).roundToPx() }
    }

  // From the forecast, so dates past it show no sunset line
  val sunset = weather?.daily(selectedDate)?.sunset
  Column(modifier) {
    BoxWithConstraints(Modifier.weight(1f)) {
      val availableFieldWidth =
        (maxWidth - GridHorizontalPadding * 2 - TimeColumnWidth).coerceAtLeast(0.dp)
      // Wide screens should stretch columns to fill the viewport; narrow screens keep a useful
      // minimum column width and let the field area scroll horizontally.
      val fieldAreaWidth = maxOf(FieldColumnMinWidth * numColumns, availableFieldWidth)
      val fieldColumnWidth = fieldAreaWidth / numColumns.toFloat()
      val contentHeight = itemHeight * 24
      // The grid used to end 16dp above the bottom. That gap now scrolls with the hours, so the
      // viewport reaches the bottom and content behind a bottom inset or bar stays reachable.
      val scrollEndPadding = 16.dp + contentBottomPadding

      // The grid owns retained scroll states, so only auto-jump to the first permit once for a
      // fresh group/date. Returning to a screen should preserve the user's scroll position.
      LaunchedEffect(
        permits,
        autoScrollToFirstPermit,
        initialScrollPx,
        verticalScrollState.maxValue,
      ) {
        if (permits == null) return@LaunchedEffect
        if (!autoScrollToFirstPermit) return@LaunchedEffect
        val earliestPermit =
          permits.fields.values
            .flatMap { it.filterIsInstance<Reserved>().map(Reserved::start) }
            .minOrNull() ?: 8
        val target = density.run { (earliestPermit * itemHeight).roundToPx() }
        verticalScrollState.scrollTo(target.coerceAtMost(verticalScrollState.maxValue))
        onAutoScrolledToFirstPermit()
      }
      // Keyed on the scroll states, which change with the group and date. Unkeyed, these kept
      // reading the first group's state, like a four-field group's overflow on a three-field grid.
      val isScrolled by
        remember(verticalScrollState) { derivedStateOf { verticalScrollState.value > 0 } }
      val showPreviousFields by
        remember(horizontalScrollState) { derivedStateOf { horizontalScrollState.value > 0 } }
      val showMoreFields by
        remember(horizontalScrollState) {
          derivedStateOf { horizontalScrollState.value < horizontalScrollState.maxValue }
        }

      Column(Modifier.fillMaxSize()) {
        // Names of the fields as a header
        Surface {
          Box {
            Row(
              modifier =
                Modifier.fillMaxWidth()
                  .padding(horizontal = GridHorizontalPadding)
                  .padding(bottom = 8.dp),
              verticalAlignment = CenterVertically,
            ) {
              if (cornerSlot == null) {
                Spacer(Modifier.width(TimeColumnWidth))
              } else {
                Box(Modifier.width(TimeColumnWidth)) { cornerSlot() }
              }
              Box(
                Modifier.weight(1f)
                  .clipToBounds()
                  .horizontalOverflowCue(showPreviousFields, showMoreFields)
                  // Share horizontal scroll with the body so field titles stay aligned.
                  .horizontalScroll(horizontalScrollState)
              ) {
                Row(Modifier.width(fieldAreaWidth), verticalAlignment = CenterVertically) {
                  for (columnNumber in 0..<numColumns) {
                    val defaultTextStyle = MaterialTheme.typography.titleMedium
                    val textAlign = TextAlign.Center
                    AutoMeasureText(
                      modifier = Modifier.width(fieldColumnWidth),
                      minSize = 12.sp,
                      maxSize = defaultTextStyle.fontSize,
                      textAlign = textAlign,
                    ) { fontSize ->
                      // Names too long for one line at the smallest size wrap to a second line
                      Text(
                        group.fields[columnNumber].displayName,
                        textAlign = textAlign,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        style = defaultTextStyle,
                        fontSize = fontSize,
                        // The style's line height suits its full size, so scale it for wrapped
                        // lines at a smaller size
                        lineHeight = fontSize * 1.25f,
                      )
                    }
                  }
                }
              }
            }
            androidx.compose.animation.AnimatedVisibility(
              visible = isScrolled,
              modifier = Modifier.align(BottomCenter),
            ) {
              HorizontalDivider()
            }
          }
        }

        Row(
          modifier =
            Modifier.weight(1f)
              .fillMaxWidth()
              .padding(start = GridHorizontalPadding, end = GridHorizontalPadding)
        ) {
          // Time column
          val hourlyWeather =
            remember(weather, selectedDate) {
              weather?.hourly(selectedDate)?.associateBy { it.hour }
            }
          Box(
            Modifier.width(TimeColumnWidth)
              .fillMaxHeight()
              .clipToBounds()
              // Share vertical scroll with the field body so time labels stay aligned.
              .verticalScroll(verticalScrollState)
          ) {
            Column(Modifier.padding(bottom = scrollEndPadding).height(contentHeight)) {
              for (rowNumber in 0..<24) {
                Box(Modifier.height(itemHeight)) {
                  // Time marker
                  val adjustedTime = ((rowNumber) % 12).let { if (it == 0) 12 else it }
                  val amPm = if (rowNumber < 12) "AM" else "PM"
                  val hourForecast = hourlyWeather?.get(rowNumber)
                  val isRainyHour = hourForecast?.isRainy == true
                  Row(
                    modifier = Modifier.align(TopEnd).padding(4.dp),
                    verticalAlignment = CenterVertically,
                    horizontalArrangement = spacedBy(2.dp),
                  ) {
                    if (hourForecast != null && hourForecast.condition.isPrecipitation) {
                      WeatherGlyph(
                        hourForecast.condition,
                        size = 11.dp,
                        tint =
                          if (isRainyHour) MaterialTheme.colorScheme.tertiary
                          else MaterialTheme.colorScheme.onSurfaceVariant,
                      )
                    }
                    Text(
                      "$adjustedTime $amPm",
                      textAlign = TextAlign.Center,
                      fontWeight = FontWeight.Bold,
                      color =
                        if (isRainyHour) MaterialTheme.colorScheme.tertiary else Color.Unspecified,
                      style = MaterialTheme.typography.labelSmall,
                      maxLines = 1,
                    )
                  }
                }
              }
            }
          }

          val fields = permits?.fields ?: PermitState.EMPTY.fields
          Box(
            Modifier.weight(1f)
              .fillMaxHeight()
              .clipToBounds()
              // Vertical and horizontal scrolling live on the body viewport, not the whole screen.
              .verticalScroll(verticalScrollState)
              .horizontalScroll(horizontalScrollState)
          ) {
            Row(
              // Padding outermost, so the lines below draw over the hours only
              Modifier.padding(bottom = scrollEndPadding)
                .width(fieldAreaWidth)
                .height(contentHeight)
                // Outer draws last, so the now line stays on top of the sunset line
                .nowIndicator(selectedDate, itemHeight, horizontalScrollState)
                .sunsetLine(sunset, itemHeight, horizontalScrollState)
            ) {
              for (field in group.fields) {
                val fieldStates = fields[field] ?: FieldState.EMPTY
                PermitGridColumn(
                  fieldName = field.displayName,
                  fieldStates = fieldStates,
                  liveField = resolvedLiveAvailability?.fields?.get(field),
                  itemHeight = itemHeight,
                  modifier = Modifier.width(fieldColumnWidth),
                  permits = permits,
                  onEventClick = onEventClick,
                )
              }
            }
          }
        }
      }
    }
  }
}

@Composable
private fun Modifier.horizontalOverflowCue(
  showPrevious: Boolean,
  showMore: Boolean,
): Modifier {
  // Fade the cue itself in/out as scrollability changes. The gradient still fades spatially below;
  // this alpha handles temporal entry/exit.
  val previousAlpha by
    animateFloatAsState(
      targetValue = if (showPrevious) 1f else 0f,
      animationSpec =
        tween(durationMillis = OverflowCueFadeDurationMillis, easing = FastOutSlowInEasing),
      visibilityThreshold = 0.01f,
      label = "previousFieldsCue",
    )
  val moreAlpha by
    animateFloatAsState(
      targetValue = if (showMore) 1f else 0f,
      animationSpec =
        tween(durationMillis = OverflowCueFadeDurationMillis, easing = FastOutSlowInEasing),
      visibilityThreshold = 0.01f,
      label = "moreFieldsCue",
    )
  val surface = MaterialTheme.colorScheme.surface
  return drawWithContent {
    drawContent()
    val cueWidth = 112.dp.toPx().coerceAtMost(size.width)
    val transparentTint = surface.copy(alpha = 0f)
    // Brush coordinates are in the draw scope, not relative to topLeft. Pin start/end to each cue
    // rect so the most-inside edge is truly transparent instead of starting mid-gradient.
    if (previousAlpha > 0f) {
      drawRect(
        brush =
          Brush.horizontalGradient(
            colorStops =
              arrayOf(
                0f to surface.copy(alpha = 0.75f * previousAlpha),
                0.2f to surface.copy(alpha = 0.38f * previousAlpha),
                0.4f to surface.copy(alpha = 0.16f * previousAlpha),
                0.6f to surface.copy(alpha = 0.05f * previousAlpha),
                0.8f to surface.copy(alpha = 0.01f * previousAlpha),
                1f to transparentTint,
              ),
            startX = 0f,
            endX = cueWidth,
          ),
        size = Size(cueWidth, size.height),
      )
    }
    if (moreAlpha > 0f) {
      val cueStart = size.width - cueWidth
      drawRect(
        brush =
          Brush.horizontalGradient(
            colorStops =
              arrayOf(
                0f to transparentTint,
                0.2f to surface.copy(alpha = 0.01f * moreAlpha),
                0.4f to surface.copy(alpha = 0.05f * moreAlpha),
                0.6f to surface.copy(alpha = 0.16f * moreAlpha),
                0.8f to surface.copy(alpha = 0.38f * moreAlpha),
                1f to surface.copy(alpha = 0.75f * moreAlpha),
              ),
            startX = cueStart,
            endX = size.width,
          ),
        topLeft = Offset(cueStart, 0f),
        size = Size(cueWidth, size.height),
      )
    }
  }
}

internal fun liveAvailabilityForGrid(
  group: FieldGroup,
  liveAvailability: LiveGroupAvailability?,
): LiveGroupAvailability? {
  return liveAvailability?.withOverlapsFrom(group)
}

@Composable
private fun PermitGridColumn(
  fieldName: String,
  fieldStates: List<FieldState>,
  liveField: LiveFieldAvailability?,
  itemHeight: Dp,
  modifier: Modifier = Modifier,
  permits: PermitState?,
  onEventClick: (fieldName: String, index: Int, Reserved, orgVisible: Boolean) -> Unit,
) {
  val items = remember(fieldStates, liveField) { permitGridColumnItems(fieldStates, liveField) }
  Column(modifier.fillMaxWidth()) {
    var currentSlot = 0
    for (item in items) {
      if (item.startSlot < currentSlot) continue
      FreeGridSegments(currentSlot, item.startSlot, itemHeight)
      when (item) {
        is PermitGridColumnItem.Permit ->
          PermitGridEvent(
            fieldName = fieldName,
            event = item.reserved,
            index = item.index,
            itemHeight = itemHeight,
            permits = permits,
            onEventClick = onEventClick,
          )
        is PermitGridColumnItem.Advisory -> {
          key(fieldName, item.animationKey) {
            LivePermitAdvisoryOverlayEvent(item.advisory, itemHeight, item.durationSlots)
          }
        }
        is PermitGridColumnItem.Block -> {
          key(fieldName, item.animationKey) {
            LivePermitBlockOverlayEvent(item.block, itemHeight, item.durationSlots)
          }
        }
      }
      currentSlot = item.endSlot
    }
    FreeGridSegments(currentSlot, 48, itemHeight)
  }
}

internal fun permitGridColumnItems(
  fieldStates: List<FieldState>,
  liveField: LiveFieldAvailability?,
): List<PermitGridColumnItem> {
  val reservedEvents =
    fieldStates.filterIsInstance<Reserved>().mapIndexed { index, reserved ->
      PermitGridColumnItem.Permit(index, reserved)
    }
  val reservedSlots = reservedEvents.map { it.startSlot until it.endSlot }
  val liveItems =
    liveField
      ?.let { availability ->
        (availability.blocks.map(PermitGridColumnItem::Block) +
            availability.advisories.map(PermitGridColumnItem::Advisory))
          .flatMap { item -> item.subtract(reservedSlots) }
      }
      .orEmpty()
  return (reservedEvents + liveItems).sortedBy { it.startSlot }
}

@Composable
private fun FreeGridSegments(startSlot: Int, endSlot: Int, itemHeight: Dp) {
  var currentSlot = startSlot
  while (currentSlot < endSlot) {
    // Split free space at hour boundaries so hour separators remain visible even between events.
    val nextHourSlot = if (currentSlot % 2 == 0) currentSlot + 2 else currentSlot + 1
    val nextSlot = minOf(endSlot, nextHourSlot)
    val modifier =
      Modifier.height(itemHeight * ((nextSlot - currentSlot) / 2f))
        .fillMaxWidth()
        .then(if (nextSlot % 2 == 0) Modifier.gridBottomDivider() else Modifier)
    Box(modifier)
    currentSlot = nextSlot
  }
}

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
private fun PermitGridEvent(
  fieldName: String,
  event: Reserved,
  index: Int,
  itemHeight: Dp,
  permits: PermitState?,
  onEventClick: (fieldName: String, index: Int, Reserved, orgVisible: Boolean) -> Unit,
) {
  Box(Modifier.height(itemHeight * event.duration).fillMaxWidth().gridBottomDivider()) {
    key(permits) {
      SharedElementTransitionScope {
        val skipEntryAnimation = isTransitionActive
        val staggerDelay = index * 30L
        val animProgress = remember { Animatable(if (skipEntryAnimation) 1f else 0f) }
        LaunchedEffect(Unit) {
          if (skipEntryAnimation) return@LaunchedEffect
          delay(staggerDelay.milliseconds)
          animProgress.animateTo(1f, tween(300))
        }
        PermitEvent(
          fieldName = fieldName,
          index = index,
          event = event,
          modifier =
            Modifier.graphicsLayer {
              alpha = animProgress.value
              translationY = (1f - animProgress.value) * 12f
            },
          onEventClick = { event, orgVisible -> onEventClick(fieldName, index, event, orgVisible) },
        )
      }
    }
  }
}

@Composable
private fun LivePermitBlockOverlayEvent(
  block: LivePermitBlock,
  itemHeight: Dp,
  durationSlots: Int,
) {
  LivePermitOverlayContainer(itemHeight, durationSlots) {
    LivePermitBlock(block)
  }
}

@Composable
private fun LivePermitOverlayContainer(
  itemHeight: Dp,
  durationSlots: Int,
  content: @Composable () -> Unit,
) {
  val animProgress = remember { Animatable(0f) }
  val translationYPx = withDensity { 10.dp.toPx() }
  LaunchedEffect(Unit) {
    animProgress.animateTo(1f, tween(durationMillis = 250))
  }

  Box(Modifier.height(itemHeight * (durationSlots / 2f)).fillMaxWidth().gridBottomDivider()) {
    Box(
      Modifier.fillMaxSize().graphicsLayer {
        alpha = animProgress.value
        translationY = (1f - animProgress.value) * translationYPx
      }
    ) {
      content()
    }
  }
}

@Composable
private fun Modifier.gridBottomDivider(): Modifier {
  val color = MaterialTheme.colorScheme.outlineVariant
  return drawWithContent {
    drawContent()
    // Draw a physical-pixel separator instead of a dp-sized composable divider. Adjacent grid
    // segments can otherwise land on fractional pixels and make some hour lines look doubled.
    drawLine(
      color = color,
      start = Offset(0f, size.height - 0.5f),
      end = Offset(size.width, size.height - 0.5f),
      strokeWidth = 1f,
    )
  }
}

@Composable
private fun LivePermitBlock(block: LivePermitBlock) {
  val kind = block.gridKind
  if (kind == GridBlockKind.SHARED) {
    val shape = MaterialTheme.shapes.medium
    Surface(
      modifier =
        Modifier.fillMaxSize().padding(4.dp).background(MaterialTheme.colorScheme.surface, shape),
      color = kind.containerColor(),
      shape = shape,
    ) {}
    return
  }

  val shape = MaterialTheme.shapes.medium
  val containerColor = kind.containerColor()
  val textColor = kind.contentColor()
  Surface(
    modifier =
      Modifier.fillMaxSize().padding(4.dp).background(MaterialTheme.colorScheme.surface, shape),
    color = containerColor,
    shape = shape,
  ) {
    Column(modifier = Modifier.fillMaxSize().padding(4.dp)) {
      ReflowText(
        text = block.title,
        sharedElementKey = null,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.Bold,
        overflow = TextOverflow.Ellipsis,
        color = textColor,
      )
      ReflowText(
        text = block.org.ifEmpty { block.status },
        sharedElementKey = null,
        style = MaterialTheme.typography.bodySmall,
        fontWeight = FontWeight.Medium,
        overflow = TextOverflow.Ellipsis,
        color = textColor.copy(alpha = 0.65f),
      )
    }
  }
}

@Composable
private fun LivePermitAdvisoryOverlayEvent(
  advisory: LivePermitAdvisory,
  itemHeight: Dp,
  durationSlots: Int,
) {
  LivePermitOverlayContainer(itemHeight, durationSlots) {
    LivePermitAdvisory(advisory)
  }
}

@Composable
private fun LivePermitAdvisory(advisory: LivePermitAdvisory) {
  val shape = MaterialTheme.shapes.medium
  Surface(
    modifier =
      Modifier.fillMaxSize().padding(4.dp).background(MaterialTheme.colorScheme.surface, shape),
    color = GridBlockKind.PENDING_REQUEST.containerColor(),
    shape = shape,
  ) {
    val textColor = GridBlockKind.PENDING_REQUEST.contentColor()
    Column(modifier = Modifier.fillMaxSize().padding(4.dp)) {
      ReflowText(
        text = GridBlockKind.PENDING_REQUEST.label,
        sharedElementKey = null,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.Bold,
        overflow = TextOverflow.Ellipsis,
        color = textColor,
      )
      ReflowText(
        text = advisory.message,
        sharedElementKey = null,
        style = MaterialTheme.typography.bodySmall,
        fontWeight = FontWeight.Medium,
        overflow = TextOverflow.Ellipsis,
        color = textColor.copy(alpha = 0.65f),
      )
    }
  }
}

internal sealed interface PermitGridColumnItem {
  val startSlot: Int
  val endSlot: Int
  val durationSlots: Int

  data class Permit(val index: Int, val reserved: Reserved) : PermitGridColumnItem {
    override val startSlot: Int = reserved.start * 2
    override val endSlot: Int = reserved.end * 2
    override val durationSlots: Int = endSlot - startSlot
  }

  data class Block(val block: LivePermitBlock) : PermitGridColumnItem {
    override val startSlot: Int = block.startSlot
    override val endSlot: Int = block.endSlot
    override val durationSlots: Int = block.durationSlots
    val animationKey: Any =
      listOf(block.startSlot, block.endSlot, block.title, block.org, block.status, block.isOverlap)
  }

  data class Advisory(val advisory: LivePermitAdvisory) : PermitGridColumnItem {
    override val startSlot: Int = advisory.startSlot
    override val endSlot: Int = advisory.endSlot
    override val durationSlots: Int = advisory.durationSlots
    val animationKey: Any = listOf(advisory.startSlot, advisory.endSlot, advisory.message)
  }
}

private fun PermitGridColumnItem.subtract(
  reservedSlots: List<IntRange>
): List<PermitGridColumnItem> {
  var remaining = listOf(startSlot to endSlot)
  for (slots in reservedSlots) {
    val reservedStart = slots.first
    val reservedEnd = slots.last + 1
    remaining = remaining.flatMap { (start, end) ->
      if (start >= reservedEnd || end <= reservedStart) {
        listOf(start to end)
      } else {
        buildList {
          if (start < reservedStart) {
            add(start to minOf(end, reservedStart))
          }
          if (end > reservedEnd) {
            add(maxOf(start, reservedEnd) to end)
          }
        }
      }
    }
  }
  return remaining.mapNotNull { (start, end) -> copyWithSlots(start, end) }
}

private fun PermitGridColumnItem.copyWithSlots(
  startSlot: Int,
  endSlot: Int,
): PermitGridColumnItem? {
  if (startSlot >= endSlot) return null
  return when (this) {
    is PermitGridColumnItem.Permit -> this
    is PermitGridColumnItem.Block ->
      copy(block = block.copy(startSlot = startSlot, endSlot = endSlot))
    is PermitGridColumnItem.Advisory ->
      copy(advisory = advisory.copy(startSlot = startSlot, endSlot = endSlot))
  }
}

@Composable
private inline fun <T> withDensity(block: Density.() -> T): T {
  val density = LocalDensity.current
  return with(density) { block() }
}

/**
 * Draws a muted dotted line across the grid at [sunset], labeled with the time at its start, or
 * nothing when [sunset] is null. It draws over the columns so it shows across booked blocks too.
 * The label explains the line, and the dots and muted color keep it apart from the solid "now"
 * line.
 *
 * The label stays at the visible start of the field area while [horizontalScrollState] scrolls it.
 */
@Composable
private fun Modifier.sunsetLine(
  sunset: LocalTime?,
  itemHeight: Dp,
  horizontalScrollState: ScrollState,
): Modifier {
  if (sunset == null) return this
  val sunsetOffsetPx = withDensity { ((sunset.hour + sunset.minute / 60f) * itemHeight).toPx() }
  val lineColor = MaterialTheme.colorScheme.outline
  val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
  val labelBackground = MaterialTheme.colorScheme.surface
  val strokePx = withDensity { 1.5.dp.toPx() }
  val gapPx = withDensity { 5.dp.toPx() }
  val marginPx = withDensity { 4.dp.toPx() }
  val paddingPx = withDensity { 4.dp.toPx() }
  val cornerPx = withDensity { 4.dp.toPx() }
  val textMeasurer = rememberTextMeasurer()
  val labelStyle = MaterialTheme.typography.labelSmall
  val label =
    remember(sunset, labelStyle, textMeasurer) {
      textMeasurer.measure("Sunset ${formatTime12(sunset)}", labelStyle)
    }
  return drawWithContent {
    drawContent()
    drawLine(
      color = lineColor,
      start = Offset(0f, sunsetOffsetPx),
      end = Offset(size.width, sunsetOffsetPx),
      strokeWidth = strokePx,
      // A near-zero dash with round caps draws round dots
      cap = StrokeCap.Round,
      pathEffect = PathEffect.dashPathEffect(floatArrayOf(0.01f, gapPx)),
    )
    // The label sits just above the line on a background, so it reads over booked blocks. Reading
    // the scroll offset here only redraws on scroll.
    val labelStart = horizontalScrollState.value + marginPx
    val labelHeight = label.size.height + paddingPx
    val labelTop = sunsetOffsetPx - labelHeight - strokePx
    drawRoundRect(
      color = labelBackground,
      topLeft = Offset(labelStart, labelTop),
      size = Size(label.size.width + paddingPx * 2, labelHeight),
      cornerRadius = CornerRadius(cornerPx),
    )
    drawText(
      label,
      color = labelColor,
      topLeft = Offset(labelStart + paddingPx, labelTop + paddingPx / 2),
    )
  }
}

/**
 * Draws a solid "now" line at the current time with a dot at its start, like a calendar, animated
 * in left to right.
 *
 * The dot stays at the visible start of the field area while [horizontalScrollState] scrolls it.
 */
@Composable
private fun Modifier.nowIndicator(
  selectedDate: LocalDate,
  itemHeight: Dp,
  horizontalScrollState: ScrollState,
): Modifier {
  val now = remember {
    Clock.System.now().toLocalDateTime(TimeZoneContext.System.currentTimeZone())
  }
  val isToday = selectedDate == now.date
  if (!isToday) return this

  val nowOffsetPx = withDensity { ((now.hour + now.minute / 60f) * itemHeight).toPx() }
  val lineColor = MaterialTheme.colorScheme.primary
  val strokePx = withDensity { 2.dp.toPx() }
  val dotRadiusPx = withDensity { 5.dp.toPx() }

  var previousDate by remember { mutableStateOf(selectedDate) }
  val progress = remember { Animatable(if (isToday) 1f else 0f) }
  LaunchedEffect(selectedDate) {
    val dateChanged = selectedDate != previousDate
    previousDate = selectedDate
    if (dateChanged) {
      progress.snapTo(0f)
      delay(150L.milliseconds)
      progress.animateTo(1f, tween(400))
    } else {
      progress.snapTo(1f)
    }
  }

  return drawWithContent {
    drawContent()
    val endX = size.width * progress.value
    drawLine(
      color = lineColor,
      start = Offset(0f, nowOffsetPx),
      end = Offset(endX, nowOffsetPx),
      strokeWidth = strokePx,
    )
    if (progress.value > 0f) {
      val dotX = horizontalScrollState.value + dotRadiusPx
      drawCircle(color = lineColor, radius = dotRadiusPx, center = Offset(dotX, nowOffsetPx))
    }
  }
}

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun PermitEvent(
  fieldName: String,
  index: Int,
  event: Reserved,
  modifier: Modifier = Modifier,
  onEventClick: ((Reserved, orgVisible: Boolean) -> Unit)? = null,
) = SharedElementTransitionScope {
  val isOverlap = event.isOverlap
  val kind = event.gridKind
  val containerColor = kind.containerColor()
  val isClickable = onEventClick != null && !isOverlap && !event.isBlocked && !event.isUnavailable
  var orgVisible by remember { mutableStateOf(false) }
  // Only the phone layout grows the block into its details. With panes side by side the block stays
  // visible, and swapping details in a pane has no real hero to follow.
  val sharesElements = isClickable && LocalPaneRole.current == PaneRole.Single
  val sharedBoundsModifier =
    if (sharesElements) {
      val sharedBoundsKey =
        PermitSharedElementKey(
          fieldName,
          index,
          event.title,
          event.timeRange,
          event.org,
          isOverlap = isOverlap,
        )
      Modifier.sharedBounds(
        sharedContentState = rememberSharedContentState(sharedBoundsKey),
        animatedVisibilityScope = requireAnimatedScope(Navigation),
        clipInOverlayDuringTransition = OverlayClip(MaterialTheme.shapes.medium),
        // Near-instant enter so grid appears immediately on back nav (target).
        // Default-speed exit so grid stays present as word animation source on forward nav.
        enter = fadeIn(tween(1)),
        exit = fadeOut(),
      )
    } else {
      Modifier
    }
  Surface(
    enabled = isClickable,
    onClick = { onEventClick!!(event, orgVisible) },
    modifier = modifier.fillMaxSize().padding(4.dp).then(sharedBoundsModifier),
    color = containerColor,
    shape = MaterialTheme.shapes.medium,
  ) {
    if (isOverlap) return@Surface
    Column(modifier = Modifier.fillMaxSize().padding(4.dp)) {
      val textColor = kind.contentColor()

      ReflowText(
        text = event.title,
        sharedElementKey = if (sharesElements) "permit-${fieldName}-${index}" else null,
        sharedElementKeySuffix = "title",
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.Bold,
        overflow = TextOverflow.Ellipsis,
        color = textColor,
      )

      ReflowText(
        text = event.org,
        sharedElementKey =
          if (sharesElements && orgVisible) "permit-${fieldName}-${index}" else null,
        modifier = Modifier.onPlaced { orgVisible = it.size.height > 0 && it.size.width > 0 },
        sharedElementKeySuffix = "org",
        style = MaterialTheme.typography.bodySmall,
        fontWeight = FontWeight.Medium,
        overflow = TextOverflow.Ellipsis,
        color = textColor.copy(alpha = 0.5f),
      )
    }
  }
}
