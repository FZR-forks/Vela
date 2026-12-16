package app.vela.ui.place

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.vela.R
import app.vela.core.model.LatLng
import app.vela.core.model.TransitItinerary
import app.vela.core.model.TransitLine
import app.vela.core.model.TransitMode
import app.vela.core.model.TransitStep
import app.vela.core.model.TransitStopTime
import app.vela.core.nav.TransitProgress
import app.vela.ui.SheetPalette
import app.vela.ui.dpadHighlight
import app.vela.ui.dpadReadable
import app.vela.ui.icons.Sym

private val RAIL_WIDTH = 30.dp
private val RAIL_GAP = 12.dp
private val BAR_WIDTH = 14.dp
private val BOARD_NODE = 22.dp
private val BOARD_CENTER_Y = 16.dp
private val ALIGHT_CENTER_Y = 20.dp
private val WALK_ICON_TOP = 14.dp
private val WALK_ICON_SIZE = 20.dp
private val WALK_DOT_RADIUS = 2.75.dp
private val WALK_DOT_STEP = 9.dp
private val DEST_PIN_COLOR = Color(0xFFEA4335)

/** Google Maps transit status colors: soft legible tones on dark surfaces, deeper tones on light. */
internal fun transitStatusGreen(dark: Boolean): Color = if (dark) Color(0xFF81C995) else SheetPalette.TrafficGreen
internal fun transitStatusRed(dark: Boolean): Color = if (dark) Color(0xFFF28B82) else SheetPalette.TrafficRed
internal fun transitDividerColor(dark: Boolean): Color = if (dark) Color(0xFF2D2E30) else Color(0xFFE0E3E7)

/** Pure layout decisions for [TransitTimeline]: whether to show an explicit origin row before the
 *  first leg, and whether two adjacent ride legs need a dotted transfer link between them. */
internal object TransitTimelinePlan {
    /** Show an origin row when the trip begins with a walk, or when the named origin differs from
     *  the first boarding station so the user sees where they start without duplicating a stop name. */
    fun showOriginRow(originName: String?, steps: List<TransitStep>): Boolean {
        val name = originName?.trim().orEmpty()
        if (name.isEmpty()) return false
        val first = steps.firstOrNull() ?: return true
        if (first.line == null) return true
        val board = first.boardStop?.name?.trim().orEmpty()
        return board.isEmpty() || !board.equals(name, ignoreCase = true)
    }

    /** True when step [index] is a ride that directly follows another ride with no walk leg between
     *  them (same-station transfer), so a short dotted link bridges the two bars. */
    fun needsTopTransferDots(steps: List<TransitStep>, index: Int): Boolean {
        if (index <= 0) return false
        return steps[index].line != null && steps[index - 1].line != null
    }

    /** True when a ride leg at [index] is followed by another step, so dotted dots trail cleanly
     *  below its alighting dot. */
    fun needsBottomConnectorDots(steps: List<TransitStep>, index: Int): Boolean {
        if (steps[index].line == null) return false
        return index < steps.lastIndex
    }
}

/**
 * Full vertical transit itinerary timeline (Google Maps-style, fitted to Vela's Material 3 sheet):
 * an origin node, dotted walk legs (expandable to turn-by-turn steps), bold colored vertical bars
 * for each ride with its network/vehicle badge at boarding, expandable intermediate stops marked
 * along the bar, a hollow alighting dot, a destination pin, service alerts, and tickets/agency info.
 *
 * When [activeStepIndex] is non-null (active transit guidance), completed legs dim, intermediate
 * stops open by default on the active ride, passed stops dim along the bar, and a live location
 * dot moves along the active leg and between stations from [myLocation].
 */
@Composable
internal fun TransitTimeline(
    itinerary: TransitItinerary,
    originName: String,
    originIsMe: Boolean,
    destinationName: String,
    ink: Color,
    dim: Color,
    dark: Boolean,
    onWalkDirections: suspend (LatLng, LatLng) -> List<String> = { _, _ -> emptyList() },
    activeStepIndex: Int? = null,
    myLocation: LatLng? = null,
    arrived: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val sheetBg = if (dark) SheetPalette.Dark else SheetPalette.Light
    val dotColor = if (dark) Color(0xFFBDC1C6) else Color(0xFF9AA0A6)
    val dividerColor = transitDividerColor(dark)
    val liveDotColor = MaterialTheme.colorScheme.primary
    val steps = itinerary.steps
    val showOrigin = TransitTimelinePlan.showOriginRow(originName, steps)

    Column(modifier.fillMaxWidth()) {
        if (showOrigin) {
            val originDone = activeStepIndex != null && (arrived || activeStepIndex > 0)
            OriginTimelineRow(
                name = originName,
                isMe = originIsMe,
                timeText = itinerary.departureText,
                connectBelow = steps.isNotEmpty(),
                done = originDone,
                ink = ink,
                dim = dim,
                dotColor = dotColor,
                dividerColor = dividerColor,
            )
        }

        steps.forEachIndexed { i, step ->
            val stepDone = activeStepIndex != null && (arrived || i < activeStepIndex)
            val stepActive = activeStepIndex != null && !arrived && i == activeStepIndex
            if (step.line == null) {
                WalkTimelineRow(
                    step = step,
                    done = stepDone,
                    active = stepActive,
                    liveDotColor = liveDotColor,
                    ink = ink,
                    dim = dim,
                    sheetBg = sheetBg,
                    dotColor = dotColor,
                    dividerColor = dividerColor,
                    onWalkDirections = onWalkDirections,
                )
            } else {
                val liveProgress = if (stepActive) TransitProgress.ridePosition(step, myLocation) else null
                RideTimelineBlock(
                    step = step,
                    topTransferDots = TransitTimelinePlan.needsTopTransferDots(steps, i),
                    bottomTransferDots = TransitTimelinePlan.needsBottomConnectorDots(steps, i),
                    done = stepDone,
                    active = stepActive,
                    liveProgress = liveProgress,
                    liveDotColor = liveDotColor,
                    ink = ink,
                    dim = dim,
                    dark = dark,
                    sheetBg = sheetBg,
                    dotColor = dotColor,
                    dividerColor = dividerColor,
                )
            }
        }

        if (destinationName.isNotBlank()) {
            DestinationTimelineRow(
                name = destinationName,
                timeText = itinerary.arrivalText,
                connectAbove = steps.lastOrNull()?.line == null && steps.isNotEmpty(),
                arrived = arrived,
                liveDotColor = liveDotColor,
                ink = ink,
                dim = dim,
                dotColor = dotColor,
            )
        }

        // Service alerts (detours / advisories) for the ridden lines.
        if (itinerary.alerts.isNotEmpty()) {
            HorizontalDivider(color = dividerColor, modifier = Modifier.padding(vertical = 8.dp))
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                itinerary.alerts.take(4).forEach { alert ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                        Icon(
                            Sym.Info,
                            contentDescription = null,
                            tint = SheetPalette.TrafficAmber,
                            modifier = Modifier.padding(top = 2.dp).size(15.dp),
                        )
                        Text(alert, style = MaterialTheme.typography.bodySmall, color = dim)
                    }
                }
            }
        }

        // Tickets & info: fare (when provided) + agency name and dialable phone.
        if (activeStepIndex == null && (itinerary.fare != null || itinerary.agencyPhone != null || itinerary.agency != null)) {
            val context = LocalContext.current
            HorizontalDivider(color = dividerColor, modifier = Modifier.padding(vertical = 8.dp))
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(stringResource(R.string.place_transit_tickets), style = MaterialTheme.typography.labelLarge, color = ink)
                itinerary.fare?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = ink) }
                val info = listOfNotNull(itinerary.agency, itinerary.agencyPhone).joinToString("  ·  ")
                if (info.isNotEmpty()) {
                    val phone = itinerary.agencyPhone
                    Text(
                        info,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (phone != null) MaterialTheme.colorScheme.primary else dim,
                        modifier = if (phone != null) Modifier.dpadHighlight(RoundedCornerShape(6.dp)).clickable {
                            val dialable = "tel:" + phone.filter { it.isDigit() || it == '+' }
                            runCatching { context.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse(dialable))) }
                        } else Modifier,
                    )
                }
            }
        }
    }
}

@Composable
private fun OriginTimelineRow(
    name: String,
    isMe: Boolean,
    timeText: String?,
    connectBelow: Boolean,
    done: Boolean,
    ink: Color,
    dim: Color,
    dotColor: Color,
    dividerColor: Color,
) {
    val ringColor = if (isMe) MaterialTheme.colorScheme.primary else ink
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).alpha(if (done) 0.45f else 1f)) {
        Box(Modifier.width(RAIL_WIDTH).fillMaxHeight()) {
            Canvas(Modifier.matchParentSize()) {
                val cx = size.width / 2f
                val cy = 15.dp.toPx()
                if (connectBelow) {
                    drawVerticalDots(cx, cy + 14.dp.toPx(), size.height - 2.dp.toPx(), dotColor)
                }
                if (isMe) {
                    drawCircle(ringColor.copy(alpha = 0.24f), radius = 9.dp.toPx(), center = Offset(cx, cy))
                    drawCircle(ringColor, radius = 5.dp.toPx(), center = Offset(cx, cy))
                }
            }
            if (!isMe) {
                Icon(
                    Sym.Place,
                    contentDescription = null,
                    tint = ink,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 5.dp)
                        .size(20.dp),
                )
            }
        }
        Column(Modifier.weight(1f).padding(start = RAIL_GAP)) {
            Row(
                Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    name,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium,
                    color = if (isMe) MaterialTheme.colorScheme.primary else ink,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                timeText?.let {
                    Text(it, style = tabularTimeStyle(14.sp, ink))
                }
            }
            HorizontalDivider(color = dividerColor)
        }
    }
}

@Composable
private fun WalkTimelineRow(
    step: TransitStep,
    done: Boolean,
    active: Boolean,
    liveDotColor: Color,
    ink: Color,
    dim: Color,
    sheetBg: Color,
    dotColor: Color,
    dividerColor: Color,
    onWalkDirections: suspend (LatLng, LatLng) -> List<String>,
) {
    val from = step.walkFrom
    val to = step.walkTo
    val canExpand = from != null && to != null
    var open by remember { mutableStateOf(false) }
    var directions by remember(from, to) { mutableStateOf<List<String>?>(null) }
    if (open && canExpand) {
        LaunchedEffect(from, to) { directions = onWalkDirections(from, to) }
    }
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).alpha(if (done) 0.45f else 1f)) {
        Box(Modifier.width(RAIL_WIDTH).fillMaxHeight()) {
            Canvas(Modifier.matchParentSize()) {
                val cx = size.width / 2f
                val iconTop = WALK_ICON_TOP.toPx()
                val iconBottom = iconTop + WALK_ICON_SIZE.toPx()
                drawVerticalDots(cx, 3.dp.toPx(), iconTop - 3.dp.toPx(), if (active) liveDotColor.copy(alpha = 0.6f) else dotColor)
                drawVerticalDots(cx, iconBottom + 5.dp.toPx(), size.height - 3.dp.toPx(), dotColor)
                if (active) {
                    val liveY = (iconBottom + size.height) / 2f
                    if (size.height - iconBottom > 14.dp.toPx()) {
                        drawLiveLocationDot(cx, liveY, liveDotColor, sheetBg)
                    }
                }
            }
            Box(
                Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = WALK_ICON_TOP)
                    .size(WALK_ICON_SIZE)
                    .clip(CircleShape)
                    .background(if (active) liveDotColor.copy(alpha = 0.16f) else sheetBg),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    transitModeIcon(step.mode),
                    contentDescription = null,
                    tint = if (active) liveDotColor else ink,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        Column(Modifier.weight(1f).padding(start = RAIL_GAP)) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .then(
                        if (canExpand) Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .dpadHighlight(RoundedCornerShape(8.dp))
                            .clickable { open = !open }
                        else Modifier,
                    )
                    .padding(vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val summary = buildString {
                    append(stringResource(R.string.place_walk))
                    step.durationText?.let { append(" $it") }
                    step.distanceText?.let { append(" ($it)") }
                }
                Text(
                    summary,
                    fontSize = 14.sp,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (active) liveDotColor else ink,
                    modifier = Modifier.weight(1f),
                )
                if (canExpand) {
                    Icon(
                        if (open) Sym.ExpandLess else Sym.ChevronRight,
                        contentDescription = stringResource(if (open) R.string.place_hide_steps else R.string.place_show_steps),
                        tint = dim,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            if (open && canExpand) {
                Column(
                    Modifier.padding(bottom = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    when (val list = directions) {
                        null -> CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 2.dp)
                        else -> if (list.isEmpty()) {
                            Text(stringResource(R.string.place_walk), style = MaterialTheme.typography.bodySmall, color = dim)
                        } else list.forEach { instr ->
                            Text(
                                "•  $instr",
                                style = MaterialTheme.typography.bodySmall,
                                color = dim,
                                modifier = Modifier.fillMaxWidth().dpadReadable(),
                            )
                        }
                    }
                }
            }
            HorizontalDivider(color = dividerColor)
        }
    }
}

@Composable
private fun RideTimelineBlock(
    step: TransitStep,
    topTransferDots: Boolean,
    bottomTransferDots: Boolean,
    done: Boolean,
    active: Boolean,
    liveProgress: TransitProgress.LiveRideProgress?,
    liveDotColor: Color,
    ink: Color,
    dim: Color,
    dark: Boolean,
    sheetBg: Color,
    dotColor: Color,
    dividerColor: Color,
) {
    val line = step.line ?: return
    val fullBarColor = rideBarColor(line)
    val passedBarColor = fullBarColor.copy(alpha = if (dark) 0.28f else 0.34f)
    val barColor = if (done) passedBarColor else fullBarColor
    val needsBarOutline = !done && BadgeContrast.needsOutline(fullBarColor, dark)
    val barOutline = dim.copy(alpha = 0.4f)
    val stopDotColor = if (fullBarColor.luminance() > 0.55f) Color(0xFF202124).copy(alpha = 0.45f) else Color.White.copy(alpha = 0.88f)
    // Network SVG signs (S-Bahn, U-Bahn, London roundel, OBB) sit edge-to-edge on the bar with a
    // clean backing disc; generic monochrome vehicle icons sit on a subtle neutral circle.
    val hasBrandSign = line.networkIcon != null || line.lineIcon != null
    val nodeBg = when {
        hasBrandSign -> Color(0xFFF1F3F4)
        dark -> Color(0xFF282A2C)
        else -> Color(0xFFF1F3F4)
    }
    // During live guidance, auto-open intermediate stops on the active ride so the rider sees
    // every station and watches their live dot move down the colored bar.
    var stopsOpen by remember(step, active) { mutableStateOf(active && step.intermediateStops.isNotEmpty()) }

    val hasMiddle = step.intermediateStops.isNotEmpty() ||
        step.mode == TransitMode.BIKE_SHARE ||
        step.durationText != null ||
        step.numStops != null

    val lastStopIdx = step.intermediateStops.size + 1 // 0 = board, 1..n = intermediates, n+1 = alight
    val liveStopIdx = liveProgress?.stopIndex
    val liveFrac = liveProgress?.segmentFraction ?: 0f

    // 1. Boarding station + line pill + headsign + departure time
    val boardPassed = active && liveStopIdx != null && (liveStopIdx > 0 || liveFrac > 0f)
    val liveOnBoard = active && (liveStopIdx == null || (liveStopIdx == 0 && liveFrac == 0f))
    val liveLeavingBoard = active && liveStopIdx == 0 && liveFrac > 0f
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).alpha(if (done) 0.48f else 1f)) {
        Box(Modifier.width(RAIL_WIDTH).fillMaxHeight()) {
            Canvas(Modifier.matchParentSize()) {
                val cx = size.width / 2f
                val topY = BOARD_CENTER_Y.toPx()
                if (topTransferDots) {
                    drawVerticalDots(cx, 2.dp.toPx(), topY - 14.dp.toPx(), dotColor)
                }
                val segColor = if (boardPassed && !liveLeavingBoard) passedBarColor else barColor
                if (liveLeavingBoard && !stopsOpen) {
                    val splitY = topY + (size.height - topY) * liveFrac.coerceIn(0.25f, 0.85f)
                    drawBarSegment(cx, topY, splitY, passedBarColor, false, barOutline)
                    drawBarSegment(cx, splitY, size.height, fullBarColor, needsBarOutline, barOutline)
                    drawLiveLocationDot(cx, splitY, liveDotColor, sheetBg)
                } else {
                    drawBarSegment(cx, topY, size.height, segColor, needsBarOutline && !boardPassed, barOutline)
                    if (liveOnBoard && liveStopIdx != null) {
                        drawLiveLocationDot(cx, (topY + size.height).coerceAtMost(topY + 26.dp.toPx()), liveDotColor, sheetBg)
                    }
                }
            }
            Box(
                Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = BOARD_CENTER_Y - BOARD_NODE / 2)
                    .size(BOARD_NODE)
                    .clip(CircleShape)
                    .background(nodeBg),
                contentAlignment = Alignment.Center,
            ) {
                TransitMark(line, if (hasBrandSign) Color(0xFF202124) else ink, if (hasBrandSign) 20.dp else 15.dp)
            }
        }
        Column(
            Modifier.weight(1f).padding(start = RAIL_GAP, top = 5.dp, bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val boardName = step.boardStop?.name ?: line.name
            Text(
                boardName,
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium,
                color = if (boardPassed) dim else ink,
            )
            step.boardStop?.code?.let {
                Text(stringResource(R.string.place_transit_stop_id, it), fontSize = 13.sp, color = dim)
            }
            val depTime = step.boardStop?.timeText ?: step.departText
            val depColor = if (boardPassed) dim else ink
            Row(
                Modifier.fillMaxWidth().padding(top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        LinePill(line, mark = false)
                        step.headsign?.let {
                            Text(
                                it,
                                fontSize = 14.sp,
                                color = if (boardPassed) dim else ink,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                        }
                        if (step.rental?.electric == true) {
                            Text(stringResource(R.string.place_bike_share_ebike), style = MaterialTheme.typography.labelSmall, color = dim)
                        }
                    }
                    val hasLive = step.delayText != null || step.boardStop?.scheduledText != null
                    if (hasLive) {
                        val statusColor = when {
                            boardPassed -> dim.copy(alpha = 0.7f)
                            step.delayText != null -> transitStatusRed(dark)
                            else -> transitStatusGreen(dark)
                        }
                        Text(
                            buildAnnotatedString {
                                val label = step.delayText ?: stringResource(R.string.place_transit_live)
                                withStyle(SpanStyle(color = statusColor)) { append(label) }
                                step.boardStop?.scheduledText?.let { sched ->
                                    withStyle(SpanStyle(color = dim)) { append("  ·  ") }
                                    withStyle(
                                        SpanStyle(
                                            color = dim,
                                            textDecoration = if (step.delayText != null) TextDecoration.LineThrough else TextDecoration.None,
                                        ),
                                    ) { append(sched) }
                                }
                            },
                            fontSize = 13.sp,
                        )
                    }
                }
                depTime?.let {
                    Text(it, style = tabularTimeStyle(20.sp, depColor, FontWeight.Normal))
                }
            }
            if (step.mode == TransitMode.BIKE_SHARE) {
                BikeShareStopCount(step, pickup = true, dim = dim, startPadding = 0.dp)
            }
        }
    }

    // 2. Intermediate stops expander + expanded intermediate stops along the colored bar
    if (hasMiddle) {
        val rideLabel = buildString {
            step.numStops?.let { append(pluralStringResource(R.plurals.place_transit_stops, it, it)) }
            step.durationText?.let { dur ->
                if (isNotEmpty()) append(" ($dur)") else append(dur)
            }
        }
        val toggleBarColor = if (active && liveStopIdx != null && liveStopIdx >= 1) passedBarColor else barColor
        val liveOnCollapsedMiddle = active && !stopsOpen && liveStopIdx != null && liveStopIdx in 1 until lastStopIdx

        if (step.intermediateStops.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).alpha(if (done) 0.48f else 1f)) {
                Box(Modifier.width(RAIL_WIDTH).fillMaxHeight()) {
                    Canvas(Modifier.matchParentSize()) {
                        val cx = size.width / 2f
                        if (liveOnCollapsedMiddle) {
                            val ratio = ((liveStopIdx + liveFrac) / lastStopIdx.toFloat()).coerceIn(0.15f, 0.85f)
                            val y = size.height * ratio
                            drawBarSegment(cx, 0f, y, passedBarColor, false, barOutline)
                            drawBarSegment(cx, y, size.height, fullBarColor, needsBarOutline, barOutline)
                            drawLiveLocationDot(cx, y, liveDotColor, sheetBg)
                        } else if (liveLeavingBoard && stopsOpen) {
                            val y = size.height * liveFrac.coerceIn(0.2f, 0.8f)
                            drawBarSegment(cx, 0f, y, passedBarColor, false, barOutline)
                            drawBarSegment(cx, y, size.height, fullBarColor, needsBarOutline, barOutline)
                            drawLiveLocationDot(cx, y, liveDotColor, sheetBg)
                        } else {
                            drawBarSegment(cx, 0f, size.height, toggleBarColor, needsBarOutline && toggleBarColor == fullBarColor, barOutline)
                        }
                    }
                }
                Column(Modifier.weight(1f).padding(start = RAIL_GAP)) {
                    HorizontalDivider(color = dividerColor)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .dpadHighlight(RoundedCornerShape(6.dp))
                            .clickable { stopsOpen = !stopsOpen }
                            .padding(vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            if (stopsOpen) Sym.ExpandLess else Sym.ExpandMore,
                            contentDescription = stringResource(if (stopsOpen) R.string.place_hide_steps else R.string.place_show_steps),
                            tint = dim,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(rideLabel, fontSize = 14.sp, color = ink)
                    }
                }
            }
            if (stopsOpen) {
                step.intermediateStops.forEachIndexed { idx, stop ->
                    val chainIdx = idx + 1 // 1..n
                    val passed = active && liveStopIdx != null && (chainIdx < liveStopIdx || (chainIdx == liveStopIdx && liveFrac > 0f))
                    val liveAtStop = active && liveStopIdx == chainIdx && liveFrac == 0f
                    val liveAfterStop = active && liveStopIdx == chainIdx && liveFrac > 0f
                    IntermediateStopTimelineRow(
                        stop = stop,
                        fullBarColor = barColor,
                        passedBarColor = passedBarColor,
                        needsBarOutline = needsBarOutline,
                        barOutline = barOutline,
                        stopDotColor = stopDotColor,
                        passed = passed,
                        liveAtStop = liveAtStop,
                        liveAfterStopFraction = if (liveAfterStop) liveFrac else null,
                        liveDotColor = liveDotColor,
                        sheetBg = sheetBg,
                        ink = ink,
                        dim = dim,
                        emphasizeUpcoming = active && !passed,
                    )
                }
            }
        } else if (step.mode == TransitMode.BIKE_SHARE) {
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).alpha(if (done) 0.48f else 1f)) {
                Box(Modifier.width(RAIL_WIDTH).fillMaxHeight()) {
                    Canvas(Modifier.matchParentSize()) {
                        drawBarSegment(size.width / 2f, 0f, size.height, barColor, needsBarOutline, barOutline)
                    }
                }
                Column(Modifier.weight(1f).padding(start = RAIL_GAP, top = 4.dp, bottom = 4.dp)) {
                    HorizontalDivider(color = dividerColor, modifier = Modifier.padding(bottom = 5.dp))
                    BikeShareRideSteps(step, rideLabel, dim)
                }
            }
        } else if (rideLabel.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).alpha(if (done) 0.48f else 1f)) {
                Box(Modifier.width(RAIL_WIDTH).fillMaxHeight()) {
                    Canvas(Modifier.matchParentSize()) {
                        val cx = size.width / 2f
                        if (active && liveStopIdx != null && liveFrac > 0f) {
                            val y = size.height * liveFrac.coerceIn(0.15f, 0.85f)
                            drawBarSegment(cx, 0f, y, passedBarColor, false, barOutline)
                            drawBarSegment(cx, y, size.height, fullBarColor, needsBarOutline, barOutline)
                            drawLiveLocationDot(cx, y, liveDotColor, sheetBg)
                        } else {
                            drawBarSegment(cx, 0f, size.height, barColor, needsBarOutline, barOutline)
                        }
                    }
                }
                Column(Modifier.weight(1f).padding(start = RAIL_GAP)) {
                    HorizontalDivider(color = dividerColor)
                    Text(
                        rideLabel,
                        fontSize = 14.sp,
                        color = ink,
                        modifier = Modifier.padding(vertical = 11.dp),
                    )
                }
            }
        }
    }

    // 3. Alighting station + bold rounded bar end with crisp hollow dot
    val liveAtAlight = active && liveStopIdx != null && liveStopIdx >= lastStopIdx
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).alpha(if (done) 0.48f else 1f)) {
        Box(Modifier.width(RAIL_WIDTH).fillMaxHeight()) {
            Canvas(Modifier.matchParentSize()) {
                val cx = size.width / 2f
                val cy = ALIGHT_CENTER_Y.toPx()
                val bw = BAR_WIDTH.toPx()
                val r = bw / 2f
                val capColor = if (liveAtAlight) passedBarColor else barColor
                drawRect(color = capColor, topLeft = Offset(cx - r, -0.5f), size = Size(bw, cy + 0.5f))
                drawCircle(color = capColor, radius = r, center = Offset(cx, cy))
                if (needsBarOutline && !liveAtAlight) {
                    val sw = 1.dp.toPx()
                    drawLine(barOutline, Offset(cx - r, 0f), Offset(cx - r, cy), strokeWidth = sw)
                    drawLine(barOutline, Offset(cx + r, 0f), Offset(cx + r, cy), strokeWidth = sw)
                    drawArc(
                        color = barOutline,
                        startAngle = 0f,
                        sweepAngle = 180f,
                        useCenter = false,
                        topLeft = Offset(cx - r, cy - r),
                        size = Size(bw, bw),
                        style = Stroke(width = sw),
                    )
                }
                if (liveAtAlight) {
                    drawLiveLocationDot(cx, cy, liveDotColor, sheetBg)
                } else {
                    val alightDot = if (fullBarColor.luminance() > 0.65f) Color(0xFF202124) else Color.White
                    drawCircle(color = alightDot, radius = 4.dp.toPx(), center = Offset(cx, cy))
                }
                if (bottomTransferDots) {
                    drawVerticalDots(cx, cy + r + 5.dp.toPx(), size.height - 2.dp.toPx(), dotColor)
                }
            }
        }
        Column(Modifier.weight(1f).padding(start = RAIL_GAP)) {
            HorizontalDivider(color = dividerColor)
            val alight = step.alightStop
            Row(
                Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        alight?.name.orEmpty(),
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Medium,
                        color = ink,
                    )
                    alight?.code?.let {
                        Text(stringResource(R.string.place_transit_stop_id, it), fontSize = 13.sp, color = dim)
                    }
                    if (step.mode == TransitMode.BIKE_SHARE) {
                        BikeShareStopCount(step, pickup = false, dim = dim, startPadding = 0.dp)
                    }
                }
                val arrTime = alight?.timeText ?: step.arriveText
                arrTime?.let {
                    Text(it, style = tabularTimeStyle(14.sp, ink))
                }
            }
            HorizontalDivider(color = dividerColor)
        }
    }
}

@Composable
private fun IntermediateStopTimelineRow(
    stop: TransitStopTime,
    fullBarColor: Color,
    passedBarColor: Color,
    needsBarOutline: Boolean,
    barOutline: Color,
    stopDotColor: Color,
    passed: Boolean,
    liveAtStop: Boolean,
    liveAfterStopFraction: Float?,
    liveDotColor: Color,
    sheetBg: Color,
    ink: Color,
    dim: Color,
    emphasizeUpcoming: Boolean,
) {
    Row(
        Modifier.fillMaxWidth().height(IntrinsicSize.Min).dpadReadable(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(RAIL_WIDTH).fillMaxHeight()) {
            Canvas(Modifier.matchParentSize()) {
                val cx = size.width / 2f
                val midY = size.height / 2f
                when {
                    liveAtStop -> {
                        drawBarSegment(cx, 0f, midY, passedBarColor, false, barOutline)
                        drawBarSegment(cx, midY, size.height, fullBarColor, needsBarOutline, barOutline)
                        drawLiveLocationDot(cx, midY, liveDotColor, sheetBg)
                    }
                    liveAfterStopFraction != null -> {
                        // Rider is midway between this stop and the next stop: place the live dot
                        // below this stop's midpoint along the colored vertical bar.
                        val dotY = (midY + (size.height - midY) * liveAfterStopFraction.coerceIn(0.25f, 0.9f))
                        drawBarSegment(cx, 0f, dotY, passedBarColor, false, barOutline)
                        drawBarSegment(cx, dotY, size.height, fullBarColor, needsBarOutline, barOutline)
                        drawCircle(color = stopDotColor.copy(alpha = 0.5f), radius = 2.6.dp.toPx(), center = Offset(cx, midY))
                        drawLiveLocationDot(cx, dotY, liveDotColor, sheetBg)
                    }
                    passed -> {
                        drawBarSegment(cx, 0f, size.height, passedBarColor, false, barOutline)
                        drawCircle(color = stopDotColor.copy(alpha = 0.45f), radius = 2.6.dp.toPx(), center = Offset(cx, midY))
                    }
                    else -> {
                        drawBarSegment(cx, 0f, size.height, fullBarColor, needsBarOutline, barOutline)
                        drawCircle(color = stopDotColor, radius = 2.8.dp.toPx(), center = Offset(cx, midY))
                    }
                }
            }
        }
        Row(
            Modifier.weight(1f).padding(start = RAIL_GAP, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                stop.name,
                fontSize = 13.5.sp,
                fontWeight = if (liveAtStop) FontWeight.SemiBold else FontWeight.Normal,
                color = when {
                    liveAtStop -> liveDotColor
                    passed -> dim.copy(alpha = 0.45f)
                    emphasizeUpcoming -> ink.copy(alpha = 0.92f)
                    else -> dim
                },
                modifier = Modifier.weight(1f),
            )
            stop.timeText?.let {
                Text(
                    it,
                    style = tabularTimeStyle(12.sp, if (passed) dim.copy(alpha = 0.4f) else dim),
                )
            }
        }
    }
}

@Composable
private fun DestinationTimelineRow(
    name: String,
    timeText: String?,
    connectAbove: Boolean,
    arrived: Boolean,
    liveDotColor: Color,
    ink: Color,
    dim: Color,
    dotColor: Color,
) {
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
        Box(Modifier.width(RAIL_WIDTH).fillMaxHeight()) {
            if (connectAbove) {
                Canvas(Modifier.matchParentSize()) {
                    drawVerticalDots(size.width / 2f, 2.dp.toPx(), 8.dp.toPx(), dotColor)
                }
            }
            Icon(
                Sym.Place,
                contentDescription = null,
                tint = if (arrived) liveDotColor else DEST_PIN_COLOR,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 10.dp)
                    .size(23.dp),
            )
        }
        Row(
            Modifier.weight(1f).padding(start = RAIL_GAP, top = 11.dp, bottom = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                name,
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium,
                color = ink,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            timeText?.let {
                Text(it, style = tabularTimeStyle(14.sp, ink))
            }
        }
    }
}

@Composable
private fun rideBarColor(line: TransitLine): Color =
    parseHexColor(line.colorHex)?.let { if (it == Color.White) Color(0xFFE8EAED) else it }
        ?: if (line.mode == TransitMode.BIKE_SHARE) bikeShareTeal() else MaterialTheme.colorScheme.primary

private fun tabularTimeStyle(
    size: androidx.compose.ui.unit.TextUnit,
    color: Color,
    weight: FontWeight = FontWeight.Normal,
): TextStyle = TextStyle(
    fontSize = size,
    fontWeight = weight,
    color = color,
    fontFeatureSettings = "tnum",
)

private fun DrawScope.drawLiveLocationDot(cx: Float, cy: Float, color: Color, ringColor: Color) {
    drawCircle(color = color.copy(alpha = 0.28f), radius = 9.5.dp.toPx(), center = Offset(cx, cy))
    drawCircle(color = ringColor, radius = 6.dp.toPx(), center = Offset(cx, cy))
    drawCircle(color = color, radius = 4.2.dp.toPx(), center = Offset(cx, cy))
}

private fun DrawScope.drawBarSegment(
    cx: Float,
    top: Float,
    bottom: Float,
    color: Color,
    outline: Boolean,
    outlineColor: Color,
) {
    if (bottom <= top) return
    val bw = BAR_WIDTH.toPx()
    val half = bw / 2f
    // Slight vertical overlap (0.5px) prevents sub-pixel hairlines between stacked rows.
    drawRect(color = color, topLeft = Offset(cx - half, top - 0.5f), size = Size(bw, bottom - top + 1f))
    if (outline) {
        val sw = 1.dp.toPx()
        drawLine(outlineColor, Offset(cx - half, top), Offset(cx - half, bottom), strokeWidth = sw)
        drawLine(outlineColor, Offset(cx + half, top), Offset(cx + half, bottom), strokeWidth = sw)
    }
}

private fun DrawScope.drawVerticalDots(
    cx: Float,
    startY: Float,
    endY: Float,
    color: Color,
) {
    val r = WALK_DOT_RADIUS.toPx()
    val step = WALK_DOT_STEP.toPx()
    var y = startY
    while (y <= endY - r) {
        drawCircle(color = color, radius = r, center = Offset(cx, y))
        y += step
    }
}
