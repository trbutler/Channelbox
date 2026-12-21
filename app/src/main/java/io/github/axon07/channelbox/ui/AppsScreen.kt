package io.github.axon07.channelbox.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import io.github.axon07.channelbox.system.TvAppEntry

/**
 * The box's installed TV apps. Cablebox: with the stock launcher disabled there may be no
 * other way to open an app, so the guide's shortcut rail links here. OK opens the app.
 */
@Composable
fun AppsScreen(
    entries: List<TvAppEntry>?,
    selected: Int,
    listState: LazyListState,
    onOpen: (TvAppEntry) -> Unit,
) {
    LaunchedEffect(selected) {
        if (!entries.isNullOrEmpty()) listState.scrollToItem((selected - 3).coerceAtLeast(0))
    }
    val touch = androidx.compose.ui.platform.LocalInputModeManager.current.inputMode ==
        androidx.compose.ui.input.InputMode.Touch
    Column(
        Modifier
            .fillMaxSize()
            .background(Palette.Background)
            .padding(horizontal = 40.dp, vertical = 24.dp)
    ) {
        Text("Apps", fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = Palette.Text)
        Text(
            if (touch) "Tap to open" else "OK to open · Back for the guide",
            fontSize = 12.sp, color = Palette.TextDim, modifier = Modifier.padding(top = 2.dp),
        )
        Spacer(Modifier.height(14.dp))
        when {
            entries == null -> Text("Loading…", fontSize = 14.sp, color = Palette.TextDim)
            entries.isEmpty() -> Text("No apps to show.", fontSize = 14.sp, color = Palette.TextDim)
            else -> LazyColumn(
                state = listState,
                modifier = Modifier.widthIn(max = 900.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                itemsIndexed(entries, key = { _, e -> e.packageName }) { i, entry ->
                    val isSelected = i == selected
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(58.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (isSelected) androidx.compose.ui.graphics.Color(0x21FFFFFF) else androidx.compose.ui.graphics.Color(0x0AFFFFFF))
                            .border(if (isSelected) 1.5.dp else 0.dp, if (isSelected) Palette.Accent else androidx.compose.ui.graphics.Color.Transparent, RoundedCornerShape(8.dp))
                            .tap { onOpen(entry) }
                            .padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AppEntryIcon(entry)
                        Spacer(Modifier.width(14.dp))
                        Text(
                            entry.label, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = Palette.Text,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

/** The app's own icon, or its first letter when it has none. */
@Composable
private fun AppEntryIcon(entry: TvAppEntry) {
    val context = LocalContext.current
    val bitmap by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, entry.packageName) {
        value = withContext(Dispatchers.IO) {
            runCatching { context.packageManager.getApplicationIcon(entry.packageName).toBitmap(width = 96, height = 96).asImageBitmap() }.getOrNull()
        }
    }
    val image = bitmap
    Box(Modifier.size(34.dp), contentAlignment = Alignment.Center) {
        if (image != null) {
            Image(image, contentDescription = null, modifier = Modifier.size(34.dp))
        } else {
            Box(
                Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Palette.Surface),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    entry.label.take(1).uppercase(), fontSize = 16.sp, fontWeight = FontWeight.Bold,
                    color = Palette.TextDim, textAlign = TextAlign.Center, maxLines = 1,
                )
            }
        }
    }
}
