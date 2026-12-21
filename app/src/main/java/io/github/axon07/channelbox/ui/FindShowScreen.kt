package io.github.axon07.channelbox.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Surface
import io.github.axon07.channelbox.data.FindLookup
import io.github.axon07.channelbox.data.LookupRefusal
import io.github.axon07.channelbox.data.RankedOffer
import io.github.axon07.channelbox.data.TitleHit
import io.github.axon07.channelbox.data.WatchBucket
import kotlinx.coroutines.delay

/** Find a Show, kept outside the screen so Back from an app returns to the same answer. */
@Stable
class FindShowState {
    var query by mutableStateOf("")
    var titles by mutableStateOf<List<TitleHit>?>(null)
    var lookupError by mutableStateOf<String?>(null)
    var picked by mutableStateOf<TitleHit?>(null)
    var offers by mutableStateOf<List<RankedOffer>?>(null)
    var lineup by mutableStateOf<List<TvViewModel.GuideHit>>(emptyList())
    var offerError by mutableStateOf<String?>(null)
    var loading by mutableStateOf(false)
}

/**
 * Type a title, pick the show, then a big list of where it plays. Dad's active service is first.
 * OK on a row opens that app (or its search, or the store when it isn't installed).
 */
@Composable
fun FindShowScreen(
    state: FindShowState,
    vm: TvViewModel,
    timeFormat: (Long) -> String,
    onTune: (io.github.axon07.channelbox.data.ChannelEntity) -> Unit,
    onOpen: (RankedOffer) -> Unit,
) {
    LaunchedEffect(state.query, state.picked) {
        if (state.picked != null) return@LaunchedEffect
        val q = state.query.trim()
        if (q.length < 2) {
            state.titles = null
            state.lookupError = null
            state.loading = false
            return@LaunchedEffect
        }
        state.loading = true
        delay(400)
        when (val found = vm.findTitles(q)) {
            is FindLookup.Hits -> {
                state.titles = found.titles
                state.lookupError = null
            }
            is FindLookup.Failed -> {
                state.titles = emptyList()
                state.lookupError = found.message
            }
        }
        state.loading = false
    }
    LaunchedEffect(state.picked?.media, state.picked?.id) {
        val hit = state.picked ?: return@LaunchedEffect
        state.loading = true
        state.offerError = null
        state.offers = null
        state.lineup = vm.lineupAnswers(hit.name)
        try {
            state.offers = vm.whereToWatch(hit)
        } catch (e: LookupRefusal) {
            state.offers = emptyList()
            state.offerError = e.message
        }
        state.loading = false
    }

    val field = remember { FocusRequester() }
    val first = remember { FocusRequester() }
    Column(
        Modifier
            .fillMaxSize()
            .background(Palette.Background)
            .padding(start = 48.dp, end = 48.dp, top = 28.dp)
    ) {
        val picked = state.picked
        Text(
            if (picked == null) "Find a Show" else picked.name,
            fontSize = 32.sp, fontWeight = FontWeight.Bold, color = Palette.Text, maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(8.dp))
        if (picked == null) {
            TvTextField(
                "Show or film",
                state.query,
                { state.query = it },
                fieldModifier = Modifier.focusRequester(field),
            )
            LaunchedEffect(Unit) {
                delay(60)
                runCatching { field.requestFocus() }
            }
            Spacer(Modifier.height(16.dp))
            val titles = state.titles
            when {
                state.lookupError != null -> BigHint(state.lookupError!!)
                state.query.trim().length < 2 -> BigHint("Type a show. The TV keyboard's microphone works here.")
                state.loading && titles == null -> BigHint("Searching…")
                titles != null && titles.isEmpty() -> BigHint("Not found — try the guide")
                titles != null -> TitleList(titles, first) { state.picked = it }
            }
        } else {
            Text(
                listOfNotNull(if (picked.media == "movie") "Film" else "TV", picked.year.takeIf { it.isNotEmpty() })
                    .joinToString("  ·  "),
                fontSize = 18.sp, color = Palette.TextDim,
            )
            Spacer(Modifier.height(16.dp))
            AnswerList(state, timeFormat, first, onTune, onOpen)
        }
        Spacer(Modifier.height(12.dp))
        Text("Where to watch from JustWatch, via TMDB.", fontSize = 13.sp, color = Palette.TextDim)
    }
}

@Composable
private fun TitleList(titles: List<TitleHit>, first: FocusRequester, onPick: (TitleHit) -> Unit) {
    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(bottom = 48.dp)) {
        items(titles.size) { i ->
            val hit = titles[i]
            val kind = if (hit.media == "movie") "Film" else "TV"
            val detail = listOf(kind, hit.year).filter { it.isNotEmpty() }.joinToString("  ·  ")
            AnswerRow(
                title = hit.name,
                detail = detail,
                grey = false,
                modifier = if (i == 0) Modifier.focusRequester(first) else Modifier,
                onClick = { onPick(hit) },
            )
        }
    }
    LaunchedEffect(titles) {
        delay(60)
        runCatching { first.requestFocus() }
    }
}

@Composable
private fun AnswerList(
    state: FindShowState,
    timeFormat: (Long) -> String,
    first: FocusRequester,
    onTune: (io.github.axon07.channelbox.data.ChannelEntity) -> Unit,
    onOpen: (RankedOffer) -> Unit,
) {
    val offers = state.offers
    val lineup = state.lineup
    when {
        state.offerError != null && lineup.isEmpty() -> BigHint(state.offerError!!)
        state.loading && offers == null -> BigHint("Searching…")
        offers != null && offers.isEmpty() && lineup.isEmpty() -> BigHint("Not on a US service — try the guide")
        else -> {
            var row = 0
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(bottom = 48.dp)) {
                lineup.forEach { hit ->
                    val mine = row++
                    val p = hit.program
                    item(key = "ch-${hit.channel.id}-${p.start}") {
                        AnswerRow(
                            title = "On your TV  ·  ${hit.channel.number} ${hit.channel.name}",
                            detail = "${p.title}  ·  ${timeFormat(p.start)}",
                            grey = false,
                            modifier = if (mine == 0) Modifier.focusRequester(first) else Modifier,
                            onClick = { onTune(hit.channel) },
                        )
                    }
                }
                offers.orEmpty().forEach { rowOffer ->
                    val mine = row++
                    item(key = "p-${rowOffer.offer.providerId}") {
                        AnswerRow(
                            title = rowOffer.app?.label ?: rowOffer.offer.name,
                            detail = offerDetail(rowOffer),
                            grey = rowOffer.grey,
                            modifier = if (mine == 0) Modifier.focusRequester(first) else Modifier,
                            onClick = { onOpen(rowOffer) },
                        )
                    }
                }
            }
            LaunchedEffect(lineup.size, offers?.size) {
                delay(60)
                runCatching { first.requestFocus() }
            }
        }
    }
}

private fun offerDetail(row: RankedOffer): String {
    val how = when (row.offer.bucket) {
        WatchBucket.FLATRATE -> "Included"
        WatchBucket.FREE -> "Free"
        WatchBucket.ADS -> "Free with ads"
        WatchBucket.RENT -> "Rent"
        WatchBucket.BUY -> "Buy"
    }
    val app = row.app
    val open = when {
        app == null -> "No app on this box"
        !row.installed -> "Not installed — opens the store"
        app.key == "youtube" -> "Opens YouTube search"
        else -> "Opens ${app.label}"
    }
    return "$how  ·  $open"
}

@Composable
private fun AnswerRow(
    title: String,
    detail: String,
    grey: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val alpha = if (grey) 0.45f else 1f
    Surface(
        onClick = onClick,
        modifier = modifier.fillMaxWidth().tap(onClick = onClick),
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(12.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Color(0x0FFFFFFF),
            contentColor = Palette.Text.copy(alpha = alpha),
            focusedContainerColor = Color(0x29FFFFFF),
            focusedContentColor = Color.White,
        ),
        border = ClickableSurfaceDefaults.border(
            focusedBorder = Border(BorderStroke(3.dp, Palette.Accent), shape = RoundedCornerShape(12.dp)),
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1f),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, fontSize = 24.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(4.dp))
                Text(detail, fontSize = 16.sp, color = Palette.TextDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun BigHint(text: String) {
    Text(text, fontSize = 22.sp, color = Palette.TextDim)
}
