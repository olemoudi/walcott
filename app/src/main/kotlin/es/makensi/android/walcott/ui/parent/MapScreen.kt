package es.makensi.android.walcott.ui.parent

import android.graphics.Paint
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import es.makensi.android.walcott.R
import es.makensi.android.walcott.sync.LocationPoint
import es.makensi.android.walcott.ui.WalcottViewModel
import es.makensi.android.walcott.ui.components.WalcottTopBar
import es.makensi.android.walcott.ui.format.humanize
import es.makensi.android.walcott.ui.theme.MapTrailHead
import es.makensi.android.walcott.ui.theme.MapTrailTail
import es.makensi.android.walcott.ui.theme.Tokens
import kotlinx.coroutines.delay
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polygon
import org.osmdroid.views.overlay.Polyline
import org.osmdroid.views.overlay.advancedpolyline.ColorMapping
import org.osmdroid.views.overlay.advancedpolyline.PolychromaticPaintList
import java.io.File
import java.text.NumberFormat
import es.makensi.android.walcott.ui.format.clockPattern
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Child location on an OpenStreetMap map. With location history on, the 48h trail is
 * scrubbable: the slider picks an instant, the trail draws the last few fixes up to it and the
 * marker sits on the fix at that moment, so a parent can replay the day rather than read
 * coordinates. Play walks it forward at a speed the parent picks.
 */
@Composable
fun MapScreen(
    viewModel: WalcottViewModel,
    childId: String,
    /** The device the member's page was showing; null (or gone) is the one heard from last. */
    deviceId: String? = null,
    onBack: () -> Unit,
) {
    val spacing = Tokens.spacing
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val snapshots by viewModel.children.collectAsStateWithLifecycle()
    val snapshot = es.makensi.android.walcott.sync.SyncEngine.devicesOf(snapshots, childId)
        .let { devices -> devices.firstOrNull { it.deviceId == deviceId } ?: devices.firstOrNull() }
    // Sorted defensively: the trail is published oldest-first, but the scrubber's whole
    // model assumes monotonic time and a stale child could predate that guarantee.
    val points = remember(snapshot?.locations) { snapshot?.locations.orEmpty().sortedBy { it.epochMs } }
    val historyOn = remember(settings, childId) {
        settings.resolveForChild(childId).locationHistoryEnabled
    }
    // One ticking countdown for the whole screen. Read straight off the clock during composition
    // it only ever changed when something else happened to recompose, so a session that had
    // expired minutes ago went on pulling the camera back to the child every time a fix landed.
    val liveLeftMs = rememberTimeLeft(snapshot?.liveTrackingUntilMs ?: 0L)

    Column(Modifier.fillMaxSize()) {
        WalcottTopBar(stringResource(R.string.map_title), onBack)

        if (snapshot != null && !snapshot.networkLocationOn) {
            MapWarning(stringResource(R.string.location_network_off_warning))
        }
        if (points.any { it.mock }) {
            MapWarning(stringResource(R.string.location_mock_warning))
        }
        // "I asked and it could not answer" must not look like "I have not asked": until the
        // child started reporting this, a locate that failed indoors cleared the parent's
        // spinner and left them reading an older position as the current one.
        if (snapshot != null && snapshot.lastLocateFailedMs > 0 &&
            points.lastOrNull()?.let { snapshot.lastLocateFailedMs > it.epochMs } == true
        ) {
            MapWarning(stringResource(R.string.location_locate_failed))
        }
        if (liveLeftMs > 0) {
            LiveTrackingBanner(liveLeftMs)
        }
        // "This is where it was when it died" — the one question a parent brings to this map
        // about a phone that has gone quiet (see LastGasp).
        snapshot?.lastGasp?.let { gasp ->
            es.makensi.android.walcott.sync.LastGaspText.describe(LocalContext.current, gasp)?.let { word ->
                val line = if (gasp.fix != null) R.string.map_last_gasp_with_fix else R.string.map_last_gasp
                MapWarning(stringResource(line, word))
            }
        }

        if (points.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth().padding(spacing.screen), contentAlignment = Alignment.Center) {
                Text(
                    stringResource(R.string.map_no_locations),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        } else {
            TrailMap(
                points,
                historyOn,
                snapshot?.locationsTotal ?: 0,
                // Follow the child while the session the parent paid for is running.
                followNewest = liveLeftMs > 0,
                childId = childId,
                modifier = Modifier.weight(1f),
            )
        }

        if (snapshot != null) {
            Row(
                Modifier.fillMaxWidth().navigationBarsPadding().padding(spacing.screen),
                horizontalArrangement = Arrangement.spacedBy(spacing.sm),
            ) {
                Button(
                    onClick = { viewModel.requestLocation(snapshot.deviceId) },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.locate_now))
                }
            }
        }
    }
}

@Composable
private fun MapWarning(text: String) {
    val spacing = Tokens.spacing
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.screen, vertical = spacing.sm),
    )
}

/** The map plus, when there is a trail worth replaying, the timeline scrubber over it. */
@Composable
private fun TrailMap(
    points: List<LocationPoint>,
    historyOn: Boolean,
    totalPoints: Int,
    followNewest: Boolean,
    childId: String,
    modifier: Modifier = Modifier,
) {
    val spacing = Tokens.spacing
    val context = LocalContext.current
    // Read from the theme here, not inside the update block, which must stay free of composition
    // reads. The accuracy circle takes the trail's own head colour rather than the scheme's
    // primary, so the two things drawn around the current position agree in both themes.
    val headColor = MapTrailHead
    val tailColor = MapTrailTail
    val accuracyFill = headColor.copy(alpha = 0.12f).toArgb()
    val accuracyStroke = headColor.copy(alpha = 0.45f).toArgb()
    val scrubbable = points.size > 1
    // Weekday and time in the app's language and the phone's 12/24-hour clock. Keyed on both:
    // the activity handles a language change itself, so a formatter remembered once kept the old
    // language until the screen was left.
    val locale = LocalConfiguration.current.locales[0]
    val is24Hour = android.text.format.DateFormat.is24HourFormat(context)
    val stampFormatter = remember(locale, is24Hour) {
        DateTimeFormatter.ofPattern("EEE ${clockPattern(is24Hour)}", locale)
    }

    // The scrubber's position, held as an INSTANT rather than an index: the child republishes its
    // whole trail on every check-in and thins it by age on the way, so an index means a different
    // fix a minute later. [PINNED_TO_NEWEST] is "wherever the child is now", which is where the
    // screen opens and where it goes back to when a replay reaches the end.
    var selectedMs by remember(childId) { mutableLongStateOf(PINNED_TO_NEWEST) }
    var playing by remember(childId) { mutableStateOf(false) }
    var speedIndex by remember(childId) { mutableIntStateOf(MapTrail.DEFAULT_SPEED) }
    val pinned = selectedMs == PINNED_TO_NEWEST
    val selected = remember(points, selectedMs) { MapTrail.indexAt(points, selectedMs) }

    val mapView = remember {
        // osmdroid needs a user agent, and its default cache path targets external
        // storage (fails under scoped storage); keep everything in app-private cache.
        Configuration.getInstance().apply {
            userAgentValue = context.packageName
            osmdroidBasePath = File(context.cacheDir, "osmdroid")
            osmdroidTileCache = File(osmdroidBasePath, "tiles")
            // osmdroid's own ceiling is 600 MB. A family's map covers a few neighbourhoods, which
            // is a few megabytes of tiles; the rest was Settings showing hundreds of megabytes
            // "used by Walcott" on the parent's phone.
            tileFileSystemCacheMaxBytes = MAP_CACHE_MAX_BYTES
            tileFileSystemCacheTrimBytes = MAP_CACHE_TRIM_BYTES
        }
        MapView(context).apply {
            setTileSource(TileSourceFactory.MAPNIK)
            setMultiTouchControls(true)
            controller.setZoom(16.0)
            // osmdroid's own zoom buttons, off. They default to SHOW_AND_FADEOUT and are two
            // bare white squares drawn straight onto the canvas at the bottom of the map: they
            // know nothing about the theme (glaring white over a dark map), nothing about the
            // spacing scale, and they sit exactly where the timeline sheet meets the tiles. The
            // pair below replaces them with the same buttons the rest of the screen uses.
            zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
        }
    }

    // Colour of each fix in the tail, in trail order; the paint list below reads it as the map
    // draws, so the whole gradient is one array swap per frame rather than a rebuilt overlay.
    val tailColors = remember { ArrayList<Int>(MapTrail.TAIL_POINTS) }
    // Built once and mutated in place. Rebuilding the overlays on every step meant a Polyline, a
    // Polygon and a Marker — each with its own Paint — allocated four times a second at 1x, and
    // sixteen at 4x.
    val trailLine = remember(mapView) {
        Polyline(mapView).also { line ->
            val paint = Paint().apply {
                style = Paint.Style.STROKE
                strokeWidth = TRAIL_WIDTH_PX
                isAntiAlias = true
            }
            // osmdroid's own per-segment paint, with a linear gradient between each pair of
            // fixes: colour AND alpha run continuously down the tail instead of stepping at
            // every fix, which is the difference between a fade and nine stacked ribbons.
            line.outlinePaintLists.add(
                PolychromaticPaintList(paint, ColorMapping { index -> tailColors.getOrElse(index) { 0 } }, true),
            )
        }
    }
    val accuracyCircle = remember(mapView) { Polygon(mapView) }
    val marker = remember(mapView, headColor) {
        Marker(mapView).apply {
            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
            // osmdroid's stock icon is a green balloon with a pointing-hand CURSOR inside it. On
            // a phone that reads as a mouse pointer stuck to the map, and it is green beside a
            // trail and an accuracy circle that are violet. Our own pin, tinted to the head of
            // the trail, so the three things drawn at the current position agree.
            icon = ContextCompat.getDrawable(context, R.drawable.ic_map_pin)?.apply {
                setTint(headColor.toArgb())
            }
        }
    }
    DisposableEffect(mapView) {
        mapView.overlays.add(trailLine)
        mapView.overlays.add(accuracyCircle)
        mapView.overlays.add(marker)
        mapView.invalidate()
        onDispose { mapView.overlays.clear() }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, mapView) {
        // osmdroid keeps its tile threads and its own ticker running until it is told the screen
        // has gone. Tied to the composable's lifetime alone it was only ever told when the parent
        // left the map, so a map left open behind a locked screen went on working. Playback stops
        // with it: redrawing a replay nobody is looking at, sixteen times a second, is worse.
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> {
                    playing = false
                    mapView.onPause()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            mapView.onPause()
            mapView.onDetach()
        }
    }

    // Centre on the first fix we get, then leave the camera alone so scrubbing never
    // yanks a map the parent has panned. "Re-centre" is the explicit way back — driven by
    // effects rather than the AndroidView update block, which must stay side-effect free.
    //
    // WHILE CLOSE TRACKING RUNS, follow instead. That mode means "I am watching this phone move
    // right now", and it is the one case where a camera that stays put is wrong: fixes kept
    // arriving, the marker walked off the edge of the screen, and the parent — quite reasonably —
    // read a still picture as nothing happening. Only while the scrubber is still pinned to the
    // newest fix, because a parent replaying the past has said where they want to be looking.
    var recenterRequest by remember { mutableIntStateOf(0) }
    var centred by remember { mutableStateOf(false) }
    val newest = points.lastOrNull()
    LaunchedEffect(newest, followNewest, pinned) {
        val point = newest ?: return@LaunchedEffect
        val geo = GeoPoint(point.lat, point.lng)
        when {
            !centred -> {
                centred = true
                mapView.controller.setCenter(geo)
            }
            followNewest && pinned -> mapView.controller.animateTo(geo)
        }
    }
    LaunchedEffect(recenterRequest) {
        if (recenterRequest == 0) return@LaunchedEffect
        val point = points[selected.coerceIn(0, points.lastIndex)]
        mapView.controller.animateTo(GeoPoint(point.lat, point.lng))
    }
    // Playback: the pin steps from fix to fix, and the camera glides ahead of it.
    //
    // A replay follows, for the same reason close tracking does: pressing play is asking to be
    // shown the movement, and a child who walks off the edge in the first four seconds is a
    // replay of an empty street. Dragging the scrubber deliberately does NOT follow — that is a
    // parent reading a particular moment, and moving the map under them would be taking it away.
    //
    // One loop drives the pin AND the camera, off the frame clock rather than a delay, because
    // they are one movement: the camera has to sit a known fraction of a step ahead of the pin at
    // every instant (see [MapCamera]), and a stepping effect beside an animating one could only
    // agree about that by accident. Each frame asks where the camera should be by now; the pin
    // moves on when the step's time is up, by which point the fix it lands on has been on screen
    // for the best part of half a second.
    //
    // Keyed on the controls alone. Keyed on the trail's length as well, a session sampling every
    // minute cancelled the replay the parent was watching every time a fix landed; the trail
    // itself comes in through [rememberUpdatedState] so playback simply walks into whatever has
    // arrived since it started.
    val trail by rememberUpdatedState(points)
    LaunchedEffect(playing, speedIndex) {
        if (!playing) return@LaunchedEffect
        val stepMs = MapTrail.stepMs(speedIndex).toDouble()
        // Play pressed at the end of the trail replays it from the beginning.
        val oldest = trail.firstOrNull()
        if (oldest != null && MapTrail.indexAt(trail, selectedMs) >= trail.lastIndex) {
            selectedMs = oldest.epochMs
        }
        // Where the parent had left the map. The first step eases out of it rather than cutting,
        // so a replay does not open with a lurch — but only from somewhere the eye can follow it
        // from. Replaying a finished trail starts it again at the far end, which can be a city
        // away: panning that in one step is a blur, and a cut is at least honest about being one.
        val leftAt = MapCamera.Center(mapView.mapCenter.latitude, mapView.mapCenter.longitude)
        var zoomFrom = mapView.zoomLevelDouble
        var easingIn = MapCamera.withinOneScreen(
            leftAt,
            MapCamera.centerAt(trail, MapTrail.indexAt(trail, selectedMs), 0.0),
            zoomFrom,
            min(mapView.width, mapView.height),
        )
        var zoomTo = zoomFrom
        var plannedFor = -1
        var appliedZoom = zoomFrom
        var stepStart = withFrameNanos { it }
        while (true) {
            val frameNanos = withFrameNanos { it }
            val index = MapTrail.indexAt(trail, selectedMs)
            if (index != plannedFor) {
                plannedFor = index
                zoomFrom = zoomTo
                // The viewport is re-read every step: the map is only measured after its first
                // layout, and a phone turned half way through a replay changes what fits on it.
                zoomTo = MapCamera.zoomFor(trail, index, zoomFrom, min(mapView.width, mapView.height))
            }
            val progress = ((frameNanos - stepStart) / NANOS_PER_MS / stepMs).coerceIn(0.0, 1.0)
            val heading = MapCamera.centerAt(trail, index, progress)
            val center = if (easingIn) MapCamera.ease(leftAt, heading, progress) else heading
            // Set, not animated: this loop IS the animation, one position and one zoom per frame,
            // and osmdroid's own animator would be a second thing moving the same camera. The
            // zoom is only touched when it has actually moved — most steps hold one level, and
            // osmdroid rebuilds its projection and tells its listeners on every call.
            val zoom = zoomFrom + (zoomTo - zoomFrom) * progress
            if (abs(zoom - appliedZoom) > ZOOM_EPSILON) {
                mapView.controller.setZoom(zoom)
                appliedZoom = zoom
            }
            mapView.controller.setCenter(GeoPoint(center.lat, center.lng))
            if (progress < 1.0) continue
            val next = index + 1
            if (next > trail.lastIndex) break
            selectedMs = trail[next].epochMs
            easingIn = false
            stepStart = frameNanos
        }
        selectedMs = PINNED_TO_NEWEST // done replaying: follow the child again
        playing = false
    }

    Column(modifier) {
        // clipToBounds, and it is not optional. Compose hands an embedded View to a container
        // that runs with clipChildren off, so nothing stops osmdroid painting outside the slot
        // it was measured into: the map drew straight over the warnings and the close-tracking
        // band above it, and every pan repainted that overlap a frame before the band repainted
        // itself — which is the flickering edge along the top of the map.
        Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { mapView },
                update = { map ->
                    val current = points[selected.coerceIn(0, points.lastIndex)]
                    val currentGeo = GeoPoint(current.lat, current.lng)

                    // The comet tail: the last few fixes before the selected instant, each one
                    // further along the fade than the next. Drawing the whole travelled path at
                    // full strength said "here is the day" when the question the scrubber asks is
                    // "where were they heading at this moment".
                    val tail = MapTrail.tailRange(selected, points.size)
                    val tailSize = tail.count()
                    tailColors.clear()
                    tail.forEachIndexed { position, _ ->
                        tailColors += lerp(tailColor, headColor, MapTrail.hue(position, tailSize))
                            .copy(alpha = MapTrail.fade(position, tailSize))
                            .toArgb()
                    }
                    trailLine.setPoints(tail.map { GeoPoint(points[it].lat, points[it].lng) })
                    trailLine.isVisible = tailSize > 1

                    // The circle the fix actually justifies. A bare pin says "here" with the same
                    // confidence whether the fix is eight metres wide or two kilometres, and the
                    // parent has no way to tell which they are looking at.
                    accuracyCircle.isVisible = current.accuracyM > 0f
                    if (current.accuracyM > 0f) {
                        accuracyCircle.points = Polygon.pointsAsCircle(currentGeo, current.accuracyM.toDouble())
                        accuracyCircle.fillPaint.color = accuracyFill
                        accuracyCircle.outlinePaint.color = accuracyStroke
                        accuracyCircle.outlinePaint.strokeWidth = 2f
                    }

                    marker.position = currentGeo
                    marker.title = formatStamp(current.epochMs, stampFormatter)
                    map.invalidate()
                },
            )
            // Re-centre and zoom, one stack, out of the way of the trail: a thumb reaching the
            // corner is not covering the child.
            Column(
                Modifier.align(Alignment.TopEnd).padding(spacing.md),
                verticalArrangement = Arrangement.spacedBy(spacing.sm),
            ) {
                FilledTonalIconButton(onClick = { recenterRequest += 1 }) {
                    Icon(Icons.Filled.MyLocation, contentDescription = stringResource(R.string.map_recenter))
                }
                FilledTonalIconButton(onClick = { mapView.controller.zoomIn() }) {
                    Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.map_zoom_in))
                }
                FilledTonalIconButton(onClick = { mapView.controller.zoomOut() }) {
                    Icon(Icons.Filled.Remove, contentDescription = stringResource(R.string.map_zoom_out))
                }
            }
        }

        if (!historyOn) {
            Text(
                stringResource(R.string.map_history_off_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.screen, vertical = spacing.sm),
            )
        }

        AnimatedVisibility(visible = scrubbable) {
            Timeline(
                points = points,
                selected = selected,
                totalPoints = totalPoints,
                formatter = stampFormatter,
                playing = playing,
                speedIndex = speedIndex,
                onScrub = { value ->
                    playing = false
                    val index = value.roundToInt().coerceIn(0, points.lastIndex)
                    // Scrubbed all the way to the end is not "this instant", it is "keep up with
                    // them" — otherwise the parent lands on the newest fix and is left behind by
                    // the next one.
                    selectedMs = if (index == points.lastIndex) PINNED_TO_NEWEST else points[index].epochMs
                },
                onStep = { delta ->
                    playing = false
                    val index = (selected + delta).coerceIn(0, points.lastIndex)
                    // Same rule the slider follows: stepping onto the last fix means "keep up with
                    // them", not "this instant" — otherwise one tap forward parks the parent on
                    // the newest fix and the next one to arrive leaves them behind.
                    selectedMs = if (index == points.lastIndex) PINNED_TO_NEWEST else points[index].epochMs
                },
                onTogglePlay = { playing = !playing },
                onCycleSpeed = { speedIndex = MapTrail.nextSpeed(speedIndex) },
            )
        }
    }
}

/** Slider + play/speed controls over the trail, with the selected fix's time and accuracy. */
@Composable
private fun Timeline(
    points: List<LocationPoint>,
    selected: Int,
    totalPoints: Int,
    formatter: DateTimeFormatter,
    playing: Boolean,
    speedIndex: Int,
    onScrub: (Float) -> Unit,
    /** Move the scrubber by whole fixes: -1 back, +1 on. */
    onStep: (Int) -> Unit,
    onTogglePlay: () -> Unit,
    onCycleSpeed: () -> Unit,
) {
    val spacing = Tokens.spacing
    // A one-fix trail has nothing to scrub and a degenerate slider range; the caller hides this,
    // but an exit animation keeps it composed for a frame or two after the trail shrinks.
    if (points.size < 2) return
    val current = points[selected.coerceIn(0, points.lastIndex)]
    val newest = points.last()
    val atLatest = selected == points.lastIndex
    val speedText = stringResource(R.string.map_speed_fmt, rememberSpeedNumber(MapTrail.SPEEDS[speedIndex]))
    // Resolved out here: the semantics block is not a composable scope, and the button's own
    // label is a bare multiplier that reads as nothing at all aloud.
    val speedDesc = stringResource(R.string.map_speed_desc, speedText)

    Surface(
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(horizontal = spacing.lg, vertical = spacing.md)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(spacing.sm),
            ) {
                // "Now" is a claim, and it was made about the newest fix whatever its age —
                // so a twenty-minute-old cached position was labelled as where the child is.
                // Past a few minutes it says how old it really is instead.
                val ageMs = System.currentTimeMillis() - current.epochMs
                Text(
                    when {
                        !atLatest -> formatStamp(current.epochMs, formatter)
                        ageMs <= FRESH_ENOUGH_MS -> stringResource(R.string.map_timeline_latest)
                        else -> stringResource(
                            R.string.map_fix_age,
                            java.time.Duration.ofMillis(ageMs).humanize(),
                        )
                    },
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                // Speed sits next to play because it is only ever about play. One button that
                // cycles rather than a row of chips: the timeline is already carrying a time, two
                // counts and a slider, and a speed is a thing you nudge, not a thing you browse.
                FilledTonalButton(
                    onClick = onCycleSpeed,
                    contentPadding = PaddingValues(horizontal = spacing.md, vertical = spacing.xs),
                    modifier = Modifier.semantics { contentDescription = speedDesc },
                ) {
                    Text(speedText, style = MaterialTheme.typography.labelLarge)
                }
                FilledTonalIconButton(onClick = onTogglePlay) {
                    Icon(
                        if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = stringResource(if (playing) R.string.map_pause else R.string.map_play),
                    )
                }
            }
            // The trail's two facts get the whole width, on their own line. Stacked inside the
            // header's column they were sharing it with the speed and play buttons, and the
            // count — a full sentence in either language — took every pixel: the accuracy behind
            // it was measured into what was left, which was about one character, and "±100 m"
            // came out as one glyph per line down the side of the sheet.
            Row(
                Modifier.fillMaxWidth().padding(top = spacing.xs),
                horizontalArrangement = Arrangement.spacedBy(spacing.sm),
            ) {
                Text(
                    // What is on the map, out of what the child actually recorded. The
                    // trail is the first thing a squeezed check-in thins, and saying
                    // "120" when the phone holds 600 reads as a phone that barely moved.
                    if (totalPoints > points.size) {
                        stringResource(R.string.map_point_count_of, points.size, totalPoints)
                    } else {
                        stringResource(R.string.map_point_count, points.size)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    // Weighted, so it is the one that gives way on a narrow phone; fill = false
                    // so it does not push the accuracy to the far edge on a wide one.
                    modifier = Modifier.weight(1f, fill = false),
                )
                Text(
                    // An accuracy of zero is not a perfect fix, it is a fix that would not
                    // say — and drawing nothing at all made the two indistinguishable.
                    if (current.accuracyM > 0f) {
                        stringResource(R.string.map_accuracy_fmt, current.accuracyM.roundToInt())
                    } else {
                        stringResource(R.string.map_accuracy_unknown)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    // Unweighted, and therefore measured first: this one is short and must never
                    // be the thing that gets squeezed.
                    maxLines = 1,
                )
            }
            // A step either side of the track. A full trail is a hundred and twenty fixes across
            // about three hundred points of slider, so one fix is under three points of travel —
            // findable with a mouse and not with a thumb, and impossible to land on deliberately
            // when the one you want is the fix between two others. Dragging still works and is
            // still the way to cross an afternoon; these are for arriving.
            Row(verticalAlignment = Alignment.CenterVertically) {
                FilledTonalIconButton(
                    onClick = { onStep(-1) },
                    enabled = selected > 0,
                    modifier = Modifier.size(StepButtonSize),
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                        contentDescription = stringResource(R.string.map_step_back),
                    )
                }
                Slider(
                    value = selected.toFloat(),
                    onValueChange = onScrub,
                    valueRange = 0f..points.lastIndex.toFloat(),
                    // Continuous, and rounded to a real fix by the caller. Asking the slider for
                    // one step per fix snapped the knob just the same but drew a tick for every
                    // one of them: at a full trail, a hundred and eighteen dots along the track.
                    modifier = Modifier.weight(1f).padding(horizontal = spacing.xs),
                )
                FilledTonalIconButton(
                    onClick = { onStep(1) },
                    enabled = selected < points.lastIndex,
                    modifier = Modifier.size(StepButtonSize),
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = stringResource(R.string.map_step_forward),
                    )
                }
            }
            Row(Modifier.fillMaxWidth()) {
                Text(
                    formatStamp(points.first().epochMs, formatter),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    // The far end of the track is the newest fix, which is only "now" if it is
                    // recent; over a phone that last reported at lunchtime it was a flat lie.
                    if (System.currentTimeMillis() - newest.epochMs <= FRESH_ENOUGH_MS) {
                        stringResource(R.string.map_timeline_latest)
                    } else {
                        formatStamp(newest.epochMs, formatter)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * Day + time in the device locale; the trail spans two days, so the day matters. The
 * formatter is passed in (remembered by the caller) rather than held in a top-level val,
 * which would freeze the locale at class-load and survive a language change.
 */
private fun formatStamp(epochMs: Long, formatter: DateTimeFormatter): String =
    formatter.format(Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()))

/** A playback multiplier in the reader's locale: "1", "0.5", "0,5". */
@Composable
private fun rememberSpeedNumber(speed: Float): String {
    val format = remember {
        NumberFormat.getNumberInstance(Locale.getDefault()).apply { maximumFractionDigits = 1 }
    }
    return remember(speed, format) { format.format(speed) }
}

/** Says a close-tracking session is running, and for how much longer. */
@Composable
private fun LiveTrackingBanner(leftMs: Long) {
    val spacing = Tokens.spacing
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            stringResource(R.string.map_live_active, java.time.Duration.ofMillis(leftMs).humanize()),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier.padding(horizontal = spacing.screen, vertical = spacing.sm),
        )
    }
}

/**
 * Milliseconds left until [untilMs], on a slow tick.
 *
 * Once a minute-ish, so the countdown stays honest without costing a frame budget — and so that
 * everything keyed on "is the session still running" stops together when it ends.
 */
@Composable
private fun rememberTimeLeft(untilMs: Long): Long {
    var left by remember(untilMs) { mutableLongStateOf(untilMs - System.currentTimeMillis()) }
    LaunchedEffect(untilMs) {
        while (left > 0) {
            delay(LIVE_TICK_MS)
            left = untilMs - System.currentTimeMillis()
        }
    }
    return left.coerceAtLeast(0L)
}

/**
 * The scrubber's own step buttons, a shade smaller than the play control beside the speed.
 *
 * They flank a slider rather than sitting in the header, so they read as part of the track they
 * move; at the default 40dp they crowded it and pushed the thumb's travel down noticeably.
 */
private val StepButtonSize = 36.dp

/** The scrubber parked on "wherever the child is now" rather than on a particular instant. */
private const val PINNED_TO_NEWEST = Long.MAX_VALUE

/** How often the close-tracking countdown is recomputed. */
private const val LIVE_TICK_MS = 30_000L

/** Zoom change too small to be worth redrawing the map for: a thousandth of a level. */
private const val ZOOM_EPSILON = 0.001

/** Frame timestamps arrive in nanoseconds; playback thinks in milliseconds. */
private const val NANOS_PER_MS = 1_000_000.0

/** Trail stroke, in pixels: wide enough to read over map tiles at the faded end. */
private const val TRAIL_WIDTH_PX = 8f

/**
 * How recent the newest fix has to be for the timeline to call it "now" rather than give its age.
 * A couple of sampling cycles: long enough not to nag on an ordinary interval, short enough that
 * a stale position can never be read as a current one.
 */
private const val FRESH_ENOUGH_MS = 5 * 60 * 1000L

/** Ceiling of the map's tile cache, and what it is trimmed back to (see MapScreen). */
private const val MAP_CACHE_MAX_BYTES = 50L * 1024 * 1024
private const val MAP_CACHE_TRIM_BYTES = 40L * 1024 * 1024
