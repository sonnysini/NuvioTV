package com.nuvio.tv.ui.screens.player

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade

/**
 * Fork: the title in the player controls is the title's logo (max 40x260 dp, left-aligned),
 * like on the detail page. No logo, or the logo fails to load = the upstream text title.
 */
@Composable
internal fun ForkPlayerTitle(
    name: String,
    logoUrl: String?,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var failed by remember(logoUrl) { mutableStateOf(false) }
    if (logoUrl.isNullOrBlank() || failed) {
        Text(
            text = name,
            modifier = modifier,
            style = MaterialTheme.typography.headlineMedium,
            color = Color.White,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        return
    }
    val request = remember(logoUrl) {
        ImageRequest.Builder(context).data(logoUrl).crossfade(true).build()
    }
    AsyncImage(
        model = request,
        contentDescription = name,
        modifier = modifier
            .padding(bottom = 6.dp)
            .heightIn(max = 40.dp)
            .widthIn(max = 260.dp),
        contentScale = ContentScale.Fit,
        alignment = Alignment.CenterStart,
        onError = { failed = true }
    )
}
