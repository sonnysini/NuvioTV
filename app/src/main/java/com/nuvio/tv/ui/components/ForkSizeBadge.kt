package com.nuvio.tv.ui.components

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.tv.material3.Text
import com.nuvio.tv.R

// Fork: the file size badge drawn like the imported minimalist badges
// (thin grey outline, bold number, regular unit — like the "p" in 1080p).
// Figtree is the closest match to the badge artwork, which ships as traced
// SVGs with no font name.

private val ForkSizeBadgeGrey = Color(0xFF888D93)
private val ForkSizeBadgeShape = RoundedCornerShape(6.dp)
private val Figtree = FontFamily(
    Font(R.font.figtree_regular, FontWeight.Normal),
    Font(R.font.figtree_extrabold, FontWeight.ExtraBold)
)

/** [label] is the upstream "23.2 GB" / "850 MB" string: number, space, unit. */
@Composable
internal fun ForkSizeBadge(label: String) {
    val number = label.substringBeforeLast(' ', label)
    val unit = label.substringAfterLast(' ', "")
    // Badge art: 16 dp tall image, digits ~58% of it; Figtree cap height = 0.70 em.
    val fontSize = with(LocalDensity.current) { 13.3.dp.toSp() }
    Box(
        modifier = Modifier
            .height(20.dp)
            .border(1.dp, ForkSizeBadgeGrey, ForkSizeBadgeShape)
            .padding(horizontal = 5.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = buildAnnotatedString {
                withStyle(SpanStyle(fontWeight = FontWeight.ExtraBold)) { append(number) }
                if (unit.isNotEmpty()) {
                    withStyle(SpanStyle(fontWeight = FontWeight.Normal)) { append(" $unit") }
                }
            },
            style = TextStyle(
                fontFamily = Figtree,
                fontSize = fontSize,
                letterSpacing = (-0.04).em,
                color = ForkSizeBadgeGrey
            ),
            maxLines = 1
        )
    }
}

/** Fork: plain text in the size badge's style (all bold), e.g. the prepared link's source name. */
@Composable
internal fun ForkTextBadge(text: String) {
    val fontSize = with(LocalDensity.current) { 13.3.dp.toSp() }
    val shown = if (text.length > 22) text.take(21).trimEnd() + "…" else text
    Box(
        modifier = Modifier
            .height(20.dp)
            .border(1.dp, ForkSizeBadgeGrey, ForkSizeBadgeShape)
            .padding(horizontal = 5.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = shown,
            style = TextStyle(
                fontFamily = Figtree,
                fontWeight = FontWeight.ExtraBold,
                fontSize = fontSize,
                letterSpacing = (-0.04).em,
                color = ForkSizeBadgeGrey
            ),
            maxLines = 1
        )
    }
}
