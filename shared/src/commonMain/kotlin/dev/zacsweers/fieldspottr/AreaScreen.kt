// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr

import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement.spacedBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.Place
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.slack.circuit.codegen.annotations.CircuitInject
import com.slack.circuit.retained.collectAsRetainedState
import com.slack.circuit.runtime.CircuitUiState
import com.slack.circuit.runtime.Navigator
import com.slack.circuit.serialization.CircuitSerializable
import com.slack.circuit.sharedelements.SharedElementTransitionScope
import com.slack.circuit.sharedelements.SharedElementTransitionScope.AnimatedScope.Navigation
import com.slack.circuitx.adaptive.LocalPaneRole
import com.slack.circuitx.adaptive.PaneRole
import com.slack.circuitx.adaptive.PaneScreen
import com.slack.circuitx.adaptive.PaneStyle
import dev.zacsweers.fieldspottr.PermitState.FieldState.Reserved
import dev.zacsweers.fieldspottr.data.Areas
import dev.zacsweers.fieldspottr.data.FSPreferencesStore
import dev.zacsweers.fieldspottr.data.LiveGroupAvailability
import dev.zacsweers.fieldspottr.data.PermitRepository
import dev.zacsweers.fieldspottr.data.WeatherForecast
import dev.zacsweers.fieldspottr.data.WeatherRepository
import dev.zacsweers.fieldspottr.ui.DataNote
import dev.zacsweers.fieldspottr.ui.LocalBottomBarPadding
import dev.zacsweers.fieldspottr.ui.PENDING_DATA_NOTE
import dev.zacsweers.fieldspottr.util.CurrentPlatform
import dev.zacsweers.fieldspottr.util.Platform.Native
import dev.zacsweers.fieldspottr.util.ReflowText
import dev.zacsweers.metro.AppScope
import kotlin.time.Clock.System
import kotlin.time.Instant
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZoneContext
import kotlinx.datetime.toLocalDateTime

@CircuitSerializable(AppScope::class)
data class AreaScreen(
  val initialGroup: String? = null,
  /** If set, locks to this group and shows the title/subtitle instead of the dropdown. */
  val fixedTitle: String? = null,
  val fixedSubtitle: String? = null,
  val selectedDate: Long? = null,
) : PaneScreen {
  // Wide windows open a field's grid beside the Find a Field list
  override val paneStyle: PaneStyle
    get() = PaneStyle.ListDetail

  data class State(
    val date: LocalDate,
    val areas: Areas,
    val selectedGroup: String,
    val fixedTitle: String?,
    val fixedSubtitle: String?,
    val isDefaultGroup: Boolean,
    val defaultGroupMessage: String?,
    val permits: PermitState?,
    val liveAvailability: LiveGroupAvailability?,
    /** The date is today or later and the group has no pending permit data for it. */
    val isMissingPendingData: Boolean,
    val lastUpdated: DataFreshness?,
    val permitDateRange: Pair<LocalDate, LocalDate>?,
    val weather: WeatherForecast?,
    val isDebug: Boolean,
    val eventSink: (Event) -> Unit = {},
  ) : CircuitUiState

  sealed interface Event {
    data object Refresh : Event

    data object UseBuiltInAreas : Event

    data class ShowEventDetail(
      val fieldName: String,
      val index: Int,
      val event: Reserved,
      val orgVisible: Boolean,
    ) : Event

    data class FilterDate(val date: LocalDate) : Event

    data class ChangeGroup(val group: String) : Event

    data object ShowLocation : Event

    data object ToggleDefaultGroup : Event

    data object NavigateBack : Event
  }
}

@CircuitInject(AreaScreen::class, AppScope::class)
@Composable
fun AreaPresenter(
  screen: AreaScreen,
  repository: PermitRepository,
  weatherRepository: WeatherRepository,
  preferencesStore: FSPreferencesStore,
  navigator: Navigator,
): AreaScreen.State {
  var selectedDate by retain {
    mutableStateOf(
      (screen.selectedDate?.let { Instant.fromEpochSeconds(it) } ?: System.now())
        .toLocalDateTime(TimeZoneContext.System.currentTimeZone())
        .date
    )
  }
  val areas by repository.areas.collectAsRetainedState(Areas.default)
  val scope = rememberCoroutineScope()
  val defaultGroup by preferencesStore.defaultGroup.collectAsRetainedState(null)
  var selectedGroup by retain {
    mutableStateOf(screen.initialGroup ?: areas.entries[0].fieldGroups[0].name)
  }
  var userHasChangedGroup by retain { mutableStateOf(screen.initialGroup != null) }

  LaunchedEffect(areas) {
    if (selectedGroup !in areas.groups) {
      selectedGroup = areas.entries[0].fieldGroups[0].name
      userHasChangedGroup = false
    }
  }
  LaunchedEffect(defaultGroup) {
    val saved = defaultGroup
    if (!userHasChangedGroup && saved != null && saved in areas.groups) {
      selectedGroup = saved
    }
  }
  var defaultGroupMessage by remember { mutableStateOf<String?>(null) }

  val permitsFlow =
    retain(selectedDate, selectedGroup) {
      repository.permitsFlow(selectedDate, selectedGroup).map {
        PermitData(
          permits = PermitState.fromPermits(it, areas, selectedGroup),
          liveAvailability = it.availabilityOverlays(areas, selectedGroup),
          isMissingPendingData =
            areas.groups[selectedGroup]?.let { group -> it.isMissingPendingData(group) } == true,
        )
      }
    }
  val permitData by permitsFlow.collectAsRetainedState(null)

  val currentAreaName = remember(selectedGroup, areas) { areas.groups[selectedGroup]?.area }
  val lastUpdateFlow =
    retain(currentAreaName) {
      if (currentAreaName != null) repository.lastUpdateFlow(currentAreaName) else flowOf(null)
    }
  val lastUpdateInstant by lastUpdateFlow.collectAsRetainedState(null)
  val lastUpdatedText =
    remember(lastUpdateInstant) {
      lastUpdateInstant?.let { instant ->
        val elapsed = System.now() - instant
        DataFreshness(updatedText(elapsed), isStale = elapsed >= STALE_DATA_AGE)
      }
    }

  val dateRangeFlow = retain { repository.permitDateRangeFlow() }
  val permitDateRange by dateRangeFlow.collectAsRetainedState(null)

  // Weather
  val weather by weatherRepository.forecast.collectAsRetainedState(null)

  val uriHandler = LocalUriHandler.current
  return AreaScreen.State(
    areas = areas,
    date = selectedDate,
    selectedGroup = selectedGroup,
    fixedTitle = screen.fixedTitle,
    fixedSubtitle = screen.fixedSubtitle,
    isDefaultGroup = defaultGroup == selectedGroup,
    defaultGroupMessage = defaultGroupMessage,
    permits = permitData?.permits,
    liveAvailability = permitData?.liveAvailability,
    isMissingPendingData =
      permitData?.isMissingPendingData == true &&
        selectedDate >= System.now().toLocalDateTime(TimeZoneContext.System.currentTimeZone()).date,
    lastUpdated = lastUpdatedText,
    permitDateRange = permitDateRange,
    weather = weather,
    isDebug = !BuildConfig.IS_RELEASE,
  ) { event ->
    when (event) {
      is AreaScreen.Event.Refresh -> {
        repository.refresh()
        weatherRepository.refresh()
      }
      AreaScreen.Event.UseBuiltInAreas -> {
        repository.useBuiltInAreas()
      }
      is AreaScreen.Event.FilterDate -> {
        if (selectedDate != event.date) {
          selectedDate = event.date
        }
      }
      is AreaScreen.Event.ChangeGroup -> {
        if (selectedGroup != event.group) {
          selectedGroup = event.group
        }
        userHasChangedGroup = true
      }
      is AreaScreen.Event.ShowEventDetail -> {
        val reservation = event.event
        navigator.goTo(
          PermitDetailsScreen(
            fieldName = event.fieldName,
            index = event.index,
            name = reservation.title,
            group = selectedGroup,
            timeRange = reservation.timeRange,
            org = reservation.org,
            status = reservation.status,
            orgVisible = event.orgVisible,
          )
        )
      }
      AreaScreen.Event.ToggleDefaultGroup -> {
        val isClearing = defaultGroup == selectedGroup
        val newDefault = if (isClearing) null else selectedGroup
        defaultGroupMessage =
          if (isClearing) "Cleared default group" else "Set $selectedGroup as default"
        scope.launch { preferencesStore.setDefaultGroup(newDefault) }
      }
      AreaScreen.Event.ShowLocation -> {
        val location = areas.groups[selectedGroup]?.location ?: return@State
        val url =
          when (CurrentPlatform) {
            Native -> location.amaps
            else -> location.gmaps
          }
        uriHandler.openUri(url)
      }
      AreaScreen.Event.NavigateBack -> navigator.pop()
    }
  }
}

@CircuitInject(AreaScreen::class, AppScope::class)
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun AreaUi(state: AreaScreen.State, modifier: Modifier = Modifier) = SharedElementTransitionScope {
  val animatedScope = requireAnimatedScope(Navigation)
  val snackbarHostState = remember { SnackbarHostState() }
  val bottomBarPadding = LocalBottomBarPadding.current

  LaunchedEffect(state.defaultGroupMessage) {
    state.defaultGroupMessage?.let {
      snackbarHostState.showSnackbar(it, duration = SnackbarDuration.Short)
    }
  }
  // Background fades quickly - fully gone by 35% of the transition progress
  val earlyEasing = Easing { (it / 0.35f).coerceAtMost(1f) }
  val bgModifier =
    with(animatedScope) {
      Modifier.animateEnterExit(enter = fadeIn(), exit = fadeOut(tween(easing = earlyEasing)))
    }

  val isDetail = state.fixedTitle != null
  // Beside the list in the split layout. The list stays visible, so there's nothing to go back to
  // and the list row doesn't grow into this screen.
  val isBesideList = LocalPaneRole.current == PaneRole.DetailRoot
  // Only the phone layout grows the list row into this screen
  val sharesElements = isDetail && LocalPaneRole.current == PaneRole.Single
  val reflowKey = if (sharesElements) "area-${state.selectedGroup}" else null
  Box(modifier.fillMaxSize()) {
    if (isBesideList) {
      Box(Modifier.matchParentSize().background(MaterialTheme.colorScheme.surface))
    } else if (isDetail) {
      // Background - sharedElement, always opaque
      val containerKey = AreaContainerSharedElementKey(state.selectedGroup)
      Spacer(
        Modifier.matchParentSize()
          .sharedElement(
            sharedContentState = rememberSharedContentState(containerKey),
            animatedVisibilityScope = animatedScope,
          )
          .background(MaterialTheme.colorScheme.surface)
      )
    } else {
      // Screen background - fades with navigation (no shared element)
      Box(Modifier.matchParentSize().then(bgModifier).background(MaterialTheme.colorScheme.surface))
    }
    // Content - sharedBounds when detail (cross-fades inside animated bounds)
    val contentModifier =
      if (sharesElements) {
        val contentKey = AreaContentSharedElementKey(state.selectedGroup)
        // Exit: fully gone by 30%. Enter: appears in the last 15%.
        val earlyEasing = Easing { (it / 0.3f).coerceAtMost(1f) }
        val lateEasing = Easing { ((it - 0.5f) / 0.5f).coerceIn(0f, 1f) }
        Modifier.sharedBounds(
          sharedContentState = rememberSharedContentState(contentKey),
          animatedVisibilityScope = animatedScope,
          enter = fadeIn(tween(easing = lateEasing)),
          exit = fadeOut(tween(easing = earlyEasing)),
          // Above background in overlay
          zIndexInOverlay = 1f,
        )
      } else {
        Modifier
      }
    Scaffold(
      modifier = contentModifier,
      containerColor = Color.Transparent,
      // The top bar handles the top inset. The sides keep the grid clear of side cutouts, such as
      // the vertical status bar on the iPhone Duo or a phone's notch in landscape.
      contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal),
      topBar = {
        TopAppBar(
          navigationIcon = {
            if (!isBesideList) {
              IconButton(onClick = { state.eventSink(AreaScreen.Event.NavigateBack) }) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back")
              }
            }
          },
          title = {
            if (state.fixedTitle != null) {
              Column(horizontalAlignment = Alignment.Start) {
                ReflowText(
                  text = state.fixedTitle,
                  sharedElementKey = reflowKey,
                  sharedElementKeySuffix = "title",
                  style = MaterialTheme.typography.titleLarge,
                  fontWeight = FontWeight.Bold,
                )
                if (state.fixedSubtitle != null) {
                  ReflowText(
                    text = state.fixedSubtitle,
                    sharedElementKey = reflowKey,
                    sharedElementKeySuffix = "subtitle",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                  )
                }
              }
            }
          },
          actions = {
            // Only show star/location/refresh when browsing areas, not from FAF detail
            if (state.fixedTitle == null) {
              IconButton(onClick = { state.eventSink(AreaScreen.Event.ToggleDefaultGroup) }) {
                Icon(
                  Icons.Filled.Star,
                  contentDescription =
                    if (state.isDefaultGroup) "Clear default group"
                    else "Set ${state.selectedGroup} as default",
                  tint =
                    if (state.isDefaultGroup) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f),
                )
              }
            }
            IconButton(onClick = { state.eventSink(AreaScreen.Event.ShowLocation) }) {
              Icon(Icons.Outlined.Place, contentDescription = "Location")
            }
          },
        )
      },
      // This Scaffold applies no bottom inset, so the FAB and snackbars pad for the tab bar and the
      // inset together
      snackbarHost = {
        SnackbarHost(
          hostState = snackbarHostState,
          modifier = Modifier.padding(bottom = bottomBarPadding),
        ) { snackbarData ->
          Snackbar(snackbarData = snackbarData)
        }
      },
      floatingActionButton = {
        Column(
          modifier = Modifier.padding(bottom = bottomBarPadding),
          horizontalAlignment = Alignment.End,
          verticalArrangement = spacedBy(16.dp),
        ) {
          if (state.permits?.fields.orEmpty().isEmpty()) {
            ExtendedFloatingActionButton(onClick = {}) { Text("No permits today!") }
          }
        }
      },
    ) { innerPadding ->
      Column(modifier = Modifier.padding(innerPadding), verticalArrangement = spacedBy(8.dp)) {
        if (state.fixedTitle == null) {
          GroupSelector(state.selectedGroup, state.areas) { newGroup ->
            state.eventSink(AreaScreen.Event.ChangeGroup(newGroup))
          }
          state.lastUpdated?.let { lastUpdated ->
            Text(
              lastUpdated.text,
              style = MaterialTheme.typography.labelSmall,
              color =
                if (lastUpdated.isStale) {
                  MaterialTheme.colorScheme.error
                } else {
                  MaterialTheme.colorScheme.onSurfaceVariant
                },
              modifier = Modifier.padding(horizontal = 16.dp),
            )
          }
        }
        if (state.isMissingPendingData) {
          DataNote(PENDING_DATA_NOTE, modifier = Modifier.padding(horizontal = 16.dp))
        }

        val cornerSlot =
          remember(state.date, state.weather, isBesideList) {
            movableContentOf {
              // Beside the list, the list's date chip drives this grid, so a second one would only
              // repeat it
              if (isBesideList) {
                return@movableContentOf
              }
              DateSelector(
                state.date,
                id = "area",
                permitDateRange = state.permitDateRange,
                weather = state.weather,
              ) { newDate ->
                state.eventSink(AreaScreen.Event.FilterDate(newDate))
              }
            }
          }

        // Retain scroll separately per group/date. The first load can jump to the first permit, but
        // returning from details should restore the user's vertical and horizontal grid position.
        val gridVerticalScrollState = retain(state.selectedGroup, state.date) { ScrollState(0) }
        val gridHorizontalScrollState = retain(state.selectedGroup, state.date) { ScrollState(0) }
        var autoScrollToFirstPermit by
          retain(state.selectedGroup, state.date) { mutableStateOf(true) }

        PermitGrid(
          state.selectedGroup,
          state.permits,
          state.areas,
          state.date,
          liveAvailability = state.liveAvailability,
          weather = state.weather,
          cornerSlot = cornerSlot,
          modifier = Modifier.fillMaxWidth().weight(1f),
          contentBottomPadding = bottomBarPadding,
          verticalScrollState = gridVerticalScrollState,
          horizontalScrollState = gridHorizontalScrollState,
          autoScrollToFirstPermit = autoScrollToFirstPermit,
          onAutoScrolledToFirstPermit = { autoScrollToFirstPermit = false },
        ) { fieldName, index, event, orgVisible ->
          state.eventSink(AreaScreen.Event.ShowEventDetail(fieldName, index, event, orgVisible))
        }
      }
    }
  }
}
