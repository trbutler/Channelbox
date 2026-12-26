package io.github.axon07.channelbox.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.axon07.channelbox.data.ChannelEntity
import io.github.axon07.channelbox.data.ProgramEntity
import io.github.axon07.channelbox.data.TvRepository.Companion.HOUR
import kotlin.math.roundToInt

// Layout of the guide on a 960x540 dp TV screen. The live preview sits in the top-right corner.
/** Guide sizes: compact on phones (landscape height under 480 dp), roomier on TVs. */
data class GuideMetrics(
    val previewWidth: Dp,
    val previewHeight: Dp,
    val previewPadding: Dp,
    val channelColumn: Dp,
    val rowHeight: Dp,
    val compact: Boolean,
    /** Room for channel numbers (0 when they're off): sized to the longest number in the list. */
    val numberWidth: Dp = 0.dp,
) {
    val topHeight: Dp get() = previewHeight + previewPadding * 2
}

@Composable
fun guideMetrics(): GuideMetrics {
    LocalGuideMetrics.current?.let { return it }
    return if (androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp < 480) {
        // Preview windows are exactly 16:9, so TV pictures fill them without black bars.
        GuideMetrics(176.dp, 99.dp, 8.dp, 168.dp, 36.dp, compact = true)
    } else {
        GuideMetrics(240.dp, 135.dp, 14.dp, 220.dp, 40.dp, compact = false)
    }
}

/** The guide's sizes for this channel list (set by the guide, so every row uses the same ones). */
val LocalGuideMetrics = androidx.compose.runtime.staticCompositionLocalOf<GuideMetrics?> { null }

/**
 * Channel numbers get their own room, as wide as the longest number (1–5 digits): the column grows
 * instead of squeezing the names.
 */
@Composable
private fun guideMetricsFor(channels: List<ChannelEntity>): GuideMetrics {
    val base = guideMetrics()
    if (!LocalShowChannelNumbers.current) return base
    val digits = androidx.compose.runtime.remember(channels) { channels.maxOfOrNull { it.number.toString().length } ?: 3 }
    val numberWidth = ((if (base.compact) 8 else 9) * digits.coerceAtLeast(2) + 10).dp
    return base.copy(channelColumn = base.channelColumn + numberWidth, numberWidth = numberWidth)
}

/**
 * Selection state for the grid. The guide doesn't use Compose focus traversal: a
 * remote press moves a (row, time) cursor, which is predictable on slow boxes and
 * keeps the time axis shared between rows, like a cable EPG.
 */
class GuideState {
    var row by mutableIntStateOf(0)

    /** When ▲ / ▼ was last pressed, to tell a new press from a held key (some remotes misreport). */
    private var lastVerticalAt = 0L
    var focusTime by mutableLongStateOf(System.currentTimeMillis())
    val listState = LazyListState()

    fun open(channels: List<ChannelEntity>, playingId: String?, vm: TvViewModel) {
        val now = System.currentTimeMillis()
        focusTime = now
        vm.setGuideStart(now)
        row = channels.indexOfFirst { it.id == playingId }.coerceAtLeast(0)
    }

    fun programAt(channel: ChannelEntity?, programs: Map<String, List<ProgramEntity>>, time: Long = focusTime) =
        channel?.epgId?.let { programs[it] }?.firstOrNull { it.start <= time && time < it.stop }

    /**
     * Moves up / down. At the top, ▲ jumps to the last channel; at the bottom, ▼ jumps to the first
     * ([wrap] is off while a key is held, so holding ▼ stops at the end instead of flying round).
     */
    fun moveVertical(delta: Int, channelCount: Int, wrap: Boolean = false) {
        if (channelCount == 0) return
        val now = android.os.SystemClock.uptimeMillis()
        // A held key repeats every ~50 ms (the first repeat after ~0.5 s); a longer gap means the
        // key was let go and pressed again, even on remotes that misreport the repeat count.
        @Suppress("NAME_SHADOWING")
        val wrap = wrap || now - lastVerticalAt > 700
        lastVerticalAt = now
        val last = channelCount - 1
        row = when {
            wrap && delta < 0 && row == 0 -> last
            wrap && delta > 0 && row == last -> 0
            else -> (row + delta).coerceIn(0, last)
        }
    }

    fun moveHorizontal(delta: Int, channel: ChannelEntity?, programs: Map<String, List<ProgramEntity>>, vm: TvViewModel) {
        val p = programAt(channel, programs)
        val target = if (delta > 0) {
            p?.stop ?: (TvViewModel.roundDown(focusTime) + GUIDE_STEP)
        } else {
            (p?.start ?: TvViewModel.roundDown(focusTime)) - 1
        }
        val earliest = System.currentTimeMillis() - 6 * HOUR
        if (target < earliest) return
        focusTime = target
        val start = vm.guideStart.value
        if (target >= start + GUIDE_SPAN) vm.setGuideStart(target - GUIDE_SPAN + GUIDE_STEP)
        else if (target < start) vm.setGuideStart(target)
    }
}

@Composable
fun GuideScreen(
    state: GuideState,
    channels: List<ChannelEntity>,
    programs: Map<String, List<ProgramEntity>>,
    filterLabel: String,
    guideStart: Long,
    now: Long,
    playingId: String?,
    favorites: Set<String>,
    recordingKeys: Set<String>,
    canCatchUp: (ChannelEntity, ProgramEntity) -> Boolean,
    timeFormat: (Long) -> String,
    onTune: (ChannelEntity) -> Unit,
    onProgram: (ChannelEntity, ProgramEntity) -> Unit,
    onMenu: (ChannelEntity, ProgramEntity?) -> Unit,
    onGroups: () -> Unit,
    onShift: (Long) -> Unit,
    onNow: () -> Unit,
    onClose: () -> Unit,
    /**
     * What's on now in place of the live picture. Cablebox: the preview is a transparent hole
     * for the player, but nothing plays while another app tunes the channel – the caller draws
     * a placeholder (logo + now playing) instead.
     */
    previewContent: (@Composable () -> Unit)? = null,
) {
    // Cablebox: the process lives for days, so a guide window positioned hours ago
    // (an earlier session's browsing) must not greet the viewer when the guide is
    // reopened. If the whole window is in the past, take the same jump to now the
    // ruler clock tap performs. A window still holding the present, or one the
    // viewer deliberately shifted into the future, is left exactly as it was.
    LaunchedEffect(Unit) {
        if (now >= guideStart + GUIDE_SPAN) onNow()
    }

    // Every row of this list uses the same column sizes (channel numbers as wide as the longest).
    androidx.compose.runtime.CompositionLocalProvider(LocalGuideMetrics provides guideMetricsFor(channels)) {
        GuideScreenContent(state = state, channels = channels, programs = programs, filterLabel = filterLabel, guideStart = guideStart, now = now, playingId = playingId, favorites = favorites, recordingKeys = recordingKeys, canCatchUp = canCatchUp, timeFormat = timeFormat, onTune = onTune, onProgram = onProgram, onMenu = onMenu, onGroups = onGroups, onShift = onShift, onNow = onNow, onClose = onClose, previewContent = previewContent)
    }
}

@Composable
private fun GuideScreenContent(
    state: GuideState,
    channels: List<ChannelEntity>,
    programs: Map<String, List<ProgramEntity>>,
    filterLabel: String,
    guideStart: Long,
    now: Long,
    playingId: String?,
    favorites: Set<String>,
    recordingKeys: Set<String>,
    canCatchUp: (ChannelEntity, ProgramEntity) -> Boolean,
    timeFormat: (Long) -> String,
    onTune: (ChannelEntity) -> Unit,
    onProgram: (ChannelEntity, ProgramEntity) -> Unit,
    onMenu: (ChannelEntity, ProgramEntity?) -> Unit,
    onGroups: () -> Unit,
    onShift: (Long) -> Unit,
    onNow: () -> Unit,
    onClose: () -> Unit,
    previewContent: (@Composable () -> Unit)?,
) {
    val m = guideMetrics()
    LaunchedEffect(state.row, channels.size) {
        if (channels.isEmpty()) return@LaunchedEffect
        // Scroll only when the focused row leaves a comfortable window. The old
        // unconditional scrollToItem(row - 2) restarted layout on EVERY up/down
        // press, even when the row was already on screen.
        val visible = state.listState.layoutInfo.visibleItemsInfo
        if (visible.isEmpty()) {
            state.listState.scrollToItem((state.row - 2).coerceAtLeast(0))
            return@LaunchedEffect
        }
        val first = visible.first().index
        val last = visible.last().index
        when {
            first > 0 && state.row < first + 2 ->
                state.listState.scrollToItem((state.row - 2).coerceAtLeast(0))
            state.row > last ->
                state.listState.scrollToItem((state.row - 2).coerceAtLeast(0))
            last < channels.lastIndex && state.row > last - 2 ->
                state.listState.scrollToItem((first + (state.row - (last - 2))).coerceAtMost(channels.lastIndex))
        }
    }

    val selectedChannel = channels.getOrNull(state.row)
    val selectedProgram = state.programAt(selectedChannel, programs)

    Column(Modifier.fillMaxSize()) {
        // Top: programme details, with a transparent hole on the right for the live preview.
        Row(Modifier.fillMaxWidth().height(m.topHeight)) {
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .background(Palette.Background)
                    .padding(start = 28.dp, top = 20.dp, end = 16.dp)
            ) {
                when {
                    selectedProgram != null -> {
                        val recorded = selectedChannel != null &&
                            TvViewModel.recordingKey(selectedChannel.id, selectedProgram.start) in recordingKeys
                        Text(
                            (if (recorded) "● " else "") + selectedProgram.title,
                            fontSize = if (m.compact) 16.sp else 20.sp, fontWeight = FontWeight.Bold,
                            color = Palette.Text, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "${timeFormat(selectedProgram.start)} – ${timeFormat(selectedProgram.stop)}  ·  ${selectedChannel?.name.orEmpty()}",
                            fontSize = 14.sp, color = Palette.Accent,
                        )
                        if (selectedChannel != null && selectedProgram.stop <= now && canCatchUp(selectedChannel, selectedProgram)) {
                            Text("↺ Catch-up available – press OK to watch", fontSize = 13.sp, color = Palette.Text)
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            selectedProgram.description.orEmpty(), fontSize = 14.sp, color = Palette.TextDim,
                            maxLines = 5, overflow = TextOverflow.Ellipsis,
                        )
                    }
                    selectedChannel != null -> {
                        Text(selectedChannel.name, fontSize = if (m.compact) 16.sp else 20.sp, fontWeight = FontWeight.Bold, color = Palette.Text)
                        Spacer(Modifier.height(4.dp))
                        Text("No programme information", fontSize = 14.sp, color = Palette.TextDim)
                    }
                    else -> Text("No channels in this group", fontSize = 18.sp, color = Palette.TextDim)
                }
            }
            // Transparent: the live video shows through here. Tapping it goes back to full screen.
            // Cablebox: with an external channel on, nothing plays behind the hole, so the caller
            // draws a placeholder (logo + now playing) on the guide's own colour instead.
            Box(
                Modifier
                    .width(m.previewWidth + m.previewPadding * 2)
                    .fillMaxHeight()
                    .background(if (previewContent != null) Palette.Background else Color.Transparent)
                    .tap(onClick = onClose),
                contentAlignment = Alignment.Center,
            ) {
                previewContent?.invoke()
            }
        }

        // Time ruler with the clock on the left (tap it to jump back to now).
        Row(Modifier.fillMaxWidth().height(26.dp).background(Palette.Background)) {
            Row(
                Modifier.width(m.channelColumn).fillMaxHeight().tap(onClick = onNow).padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(timeFormat(now), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Palette.Text, maxLines = 1)
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxHeight()) {
                val total = maxWidth
                // "Now" marker: a small pill on the time ruler.
                if (now in guideStart until guideStart + GUIDE_SPAN) {
                    Box(
                        Modifier
                            .align(Alignment.BottomStart)
                            .offset(x = total * ((now - guideStart).toFloat() / GUIDE_SPAN) - 1.dp)
                            .width(3.dp)
                            .height(10.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(Palette.Accent)
                    )
                }
                for (i in 0 until (GUIDE_SPAN / GUIDE_STEP).toInt()) {
                    Text(
                        timeFormat(guideStart + i * GUIDE_STEP),
                        fontSize = 12.sp, color = Palette.TextDim,
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .offset(x = total * (i.toFloat() * GUIDE_STEP / GUIDE_SPAN) + 6.dp),
                    )
                }
            }
        }

        // Touch: swipe sideways to move through the times.
        val swipe = with(androidx.compose.ui.platform.LocalDensity.current) { 60.dp.toPx() }
        LazyColumn(
            state = state.listState,
            modifier = Modifier
                .fillMaxSize()
                .background(Palette.Background)
                .pointerInput(Unit) {
                    var dx = 0f
                    detectHorizontalDragGestures(
                        onDragStart = { dx = 0f },
                        onDragEnd = {
                            if (dx > swipe) onShift(-GUIDE_STEP) else if (dx < -swipe) onShift(GUIDE_STEP)
                        },
                    ) { change, amount ->
                        dx += amount
                        change.consume()
                    }
                },
            // Room under the last channel: many TVs crop the screen edges (overscan), which hid
            // the last row – ▼ seemed to do nothing there and the jump back to the top was missed.
            contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = m.rowHeight + 24.dp),
        ) {
            itemsIndexed(channels, key = { _, ch -> ch.id }) { index, ch ->
                val isSelectedRow = index == state.row
                GuideRow(
                    channel = ch,
                    programs = ch.epgId?.let { programs[it] }.orEmpty(),
                    rowSelected = isSelectedRow,
                    // focusTime is only read to highlight the focused cell on the selected row;
                    // keeping unselected rows on a constant sentinel avoids recomposing them on ◀/▶.
                    focusTime = if (isSelectedRow) state.focusTime else Long.MIN_VALUE,
                    guideStart = guideStart,
                    now = now,
                    playing = ch.id == playingId,
                    favorite = ch.id in favorites,
                    recordingKeys = recordingKeys,
                    canCatchUp = { p -> canCatchUp(ch, p) },
                    onTune = { onTune(ch) },
                    onProgram = { p -> onProgram(ch, p) },
                    onMenu = { p -> onMenu(ch, p) },
                )
            }
        }
    }
}

/**
 * Cablebox: what the guide's preview corner shows while another app tunes the channel –
 * the channel logo, which provider has it on, and what's on now when the guide knows.
 */
@Composable
fun ExternalPreview(
    channel: ChannelEntity,
    program: ProgramEntity?,
    providerLabel: String,
    timeFormat: (Long) -> String,
) {
    Column(
        Modifier
            .fillMaxSize()
            .padding(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        ChannelLogo(
            channel.logoUrl, channel.name,
            Modifier.size(width = 96.dp, height = 54.dp),
            decodeWidth = 240,
            decodeHeight = 135,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            channel.name, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Palette.Text,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        Text(providerLabel, fontSize = 11.sp, color = Palette.TextDim, maxLines = 1)
        if (program != null) {
            Spacer(Modifier.height(4.dp))
            Text(
                program.title, fontSize = 12.sp, color = Palette.Accent,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(
                "${timeFormat(program.start)} – ${timeFormat(program.stop)}",
                fontSize = 11.sp, color = Palette.TextDim, maxLines = 1,
            )
        } else {
            Text("No programme information", fontSize = 11.sp, color = Palette.TextDim, maxLines = 1)
        }
    }
}

@Composable
private fun GuideRow(
    channel: ChannelEntity,
    programs: List<ProgramEntity>,
    rowSelected: Boolean,
    focusTime: Long,
    guideStart: Long,
    now: Long,
    playing: Boolean,
    favorite: Boolean,
    recordingKeys: Set<String>,
    canCatchUp: (ProgramEntity) -> Boolean,
    onTune: () -> Unit,
    onProgram: (ProgramEntity) -> Unit,
    onMenu: (ProgramEntity?) -> Unit,
) {
    val m = guideMetrics()
    val end = guideStart + GUIDE_SPAN
    Row(Modifier.fillMaxWidth().height(m.rowHeight).padding(vertical = 2.dp)) {
        // Channel column: no box, just logo and name on the background – the selected row gets a
        // slim accent bar and bold text, the channel playing is shown in the accent colour.
        Row(
            Modifier
                .width(m.channelColumn)
                .fillMaxHeight()
                .tap(onLongClick = { onMenu(null) }, onClick = onTune),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .padding(start = 4.dp, end = 8.dp)
                    .width(3.dp)
                    .fillMaxHeight(0.6f)
                    .clip(RoundedCornerShape(2.dp))
                    .background(if (rowSelected) Palette.Accent else Color.Transparent)
            )
            if (m.numberWidth > 0.dp) {
                Text(
                    channel.number.toString(), fontSize = if (m.compact) 12.sp else 14.sp, maxLines = 1, softWrap = false,
                    color = if (rowSelected) Palette.Text else Palette.TextDim,
                    modifier = Modifier.width(m.numberWidth),
                )
            }
            ChannelLogo(
                channel.logoUrl, channel.name,
                if (m.compact) Modifier.size(width = 40.dp, height = 24.dp) else Modifier.size(width = 48.dp, height = 28.dp),
            )
            Spacer(Modifier.width(if (m.compact) 8.dp else 12.dp))
            Text(
                channel.name,
                // Long names wrap onto a second line instead of being cut off.
                fontSize = if (m.compact) 13.sp else 15.sp, lineHeight = if (m.compact) 15.sp else 17.sp,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
                fontWeight = if (rowSelected) FontWeight.SemiBold else FontWeight.Normal,
                color = when {
                    playing -> Palette.Accent
                    rowSelected -> Palette.Text
                    else -> Palette.Text.copy(alpha = 0.85f)
                },
                modifier = Modifier.weight(1f, fill = false),
            )
            if (favorite) {
                Spacer(Modifier.width(5.dp))
                Text("★", fontSize = 11.sp, color = Palette.Favorite)
            }
            if (io.github.axon07.channelbox.data.Catchup.isAvailable(channel.catchupType, channel.catchupSource, channel.catchupDays)) {
                Spacer(Modifier.width(5.dp))
                AppIcon(AppIcons.History, tint = Palette.TextDim, size = 13.dp)
            }
            if (channel.id in LocalRecordingChannels.current) {
                Spacer(Modifier.width(5.dp))
                Box(Modifier.size(7.dp).clip(androidx.compose.foundation.shape.CircleShape).background(Palette.Recording))
            }
            if (channel.id in LocalLockedChannels.current) {
                Spacer(Modifier.width(4.dp))
                AppIcon(AppIcons.Lock, tint = Palette.TextDim, size = 12.dp)
            }
            Spacer(Modifier.width(10.dp))
        }
        val visible = remember(programs, guideStart) {
            programs.filter { it.stop > guideStart && it.start < end }
        }
        if (visible.isEmpty()) {
            ProgramCell(
                if (channel.id in LocalRecordingChannels.current) "Recording" else "No information",
                Modifier.weight(1f).fillMaxHeight().tap(onLongClick = { onMenu(null) }, onClick = onTune),
                selected = rowSelected,
                // Shade the elapsed part like a live programme so the "now" line runs through every row.
                progress = if (now in guideStart until end) {
                    ((now - guideStart).toFloat() / (end - guideStart).coerceAtLeast(1)).coerceIn(0f, 1f)
                } else 0f,
                live = now in guideStart until end,
                recording = channel.id in LocalRecordingChannels.current,
                catchup = false,
            )
        } else {
            ProgramTimeline(
                programs = visible,
                guideStart = guideStart,
                end = end,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            ) {
                for (p in visible) {
                    val s = maxOf(p.start, guideStart)
                    val e = minOf(p.stop, end)
                    ProgramCell(
                        title = (if (p.start < guideStart) "‹ " else "") + p.title,
                        progress = if (p.start <= now && now < p.stop) {
                            ((now - s).toFloat() / (e - s).coerceAtLeast(1)).coerceIn(0f, 1f)
                        } else 0f,
                        modifier = Modifier.tap(onLongClick = { onMenu(p) }, onClick = { onProgram(p) }),
                        selected = rowSelected && p.start <= focusTime && focusTime < p.stop,
                        live = p.start <= now && now < p.stop,
                        recording = TvViewModel.recordingKey(channel.id, p.start) in recordingKeys,
                        catchup = p.stop <= now && canCatchUp(p),
                    )
                }
            }
        }
    }
}

/**
 * Places a row's visible programme cells along the 2-hour guide window in a single
 * layout pass — replacing BoxWithConstraints (SubcomposeLayout) inside LazyColumn rows.
 */
@Composable
private fun ProgramTimeline(
    programs: List<ProgramEntity>,
    guideStart: Long,
    end: Long,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Layout(content = content, modifier = modifier) { measurables, constraints ->
        val totalWidth = if (constraints.hasBoundedWidth) constraints.maxWidth else 0
        val height = if (constraints.hasBoundedHeight) constraints.maxHeight else 0
        val span = GUIDE_SPAN.toFloat()
        val count = minOf(measurables.size, programs.size)
        val xs = IntArray(count)
        val placeables = ArrayList<Placeable>(count)
        for (i in 0 until count) {
            val p = programs[i]
            val s = maxOf(p.start, guideStart)
            val e = minOf(p.stop, end)
            val startX = (((s - guideStart).toFloat() / span) * totalWidth).roundToInt().coerceIn(0, totalWidth)
            val endX = (((e - guideStart).toFloat() / span) * totalWidth).roundToInt().coerceIn(startX, totalWidth)
            xs[i] = startX
            placeables += measurables[i].measure(Constraints.fixed(endX - startX, height))
        }
        layout(totalWidth, height) {
            for (i in 0 until placeables.size) {
                placeables[i].placeRelative(xs[i], 0)
            }
        }
    }
}

@Composable
private fun ProgramCell(
    title: String,
    modifier: Modifier,
    selected: Boolean,
    live: Boolean,
    recording: Boolean,
    catchup: Boolean,
    progress: Float = 0f,
) {
    Box(
        modifier
            .padding(end = 3.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(
                when {
                    selected -> Palette.Selected
                    live -> Palette.SurfaceLive
                    else -> Palette.Surface
                }
            ),
        contentAlignment = Alignment.CenterStart,
    ) {
        // Elapsed part of the show that's on now, drawn behind the title so the text stays readable.
        if (progress > 0f) {
            Box(
                Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(progress)
                    .background(if (selected) Color(0x140E141B) else Color(0x0FFFFFFF))
            )
        }
        Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (recording) Text("● ", fontSize = 13.sp, color = Palette.Recording)
            if (catchup) Text("↺ ", fontSize = 13.sp, color = if (selected) Palette.OnSelectedDim else Palette.TextDim)
            Text(
                title, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = if (selected) Palette.OnSelected else Palette.Text,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            )
        }
    }
}

@Composable
private fun HeaderButton(label: String, onClick: () -> Unit) {
    Text(
        label, fontSize = 13.sp, color = Palette.Text, maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Palette.SurfaceLive)
            .tap(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 4.dp),
    )
}

@Composable
private fun RulerButton(label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier
            .fillMaxHeight()
            .padding(horizontal = 2.dp, vertical = 3.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(Palette.Surface)
            .tap(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, fontSize = 11.sp, color = Palette.Text, maxLines = 1)
    }
}
