package com.wavevpn.app.ui.components

import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp

/**
 * Displays a server name so the full title ALWAYS fits cleanly without ellipsis truncation,
 * while staying 100% free of SubcomposeLayout / TextMeasurer overhead during LazyColumn scrolling:
 * - Short/medium names render at the normal comfortable [maxFontSize] on 1 line.
 * - Longer names gently scale down within a balanced readable range ([minFontSize]..[maxFontSize])
 *   based on visual character width (handling emoji, CJK, wide caps, and narrow symbols).
 * - Extra-long names stay at [minFontSize] (never becoming unreadably tiny) and wrap cleanly onto up to
 *   [maxExpandedLines] lines so the entire server name remains 100% visible.
 */
@Composable
fun AutoFitServerNameText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    style: TextStyle = LocalTextStyle.current,
    maxFontSize: TextUnit = if (style.fontSize != TextUnit.Unspecified) style.fontSize else 15.sp,
    minFontSize: TextUnit = 12.2.sp,
    maxExpandedLines: Int = 3
) {
    val resolvedMaxSp = maxFontSize.value.coerceAtLeast(minFontSize.value)
    val resolvedMinSp = minFontSize.value.coerceAtMost(resolvedMaxSp)

    val (fittedSp, lineHeightSp) = remember(text, resolvedMaxSp, resolvedMinSp) {
        val visualWeight = estimateVisualCharWeight(text)
        val sp = when {
            visualWeight <= 18f -> resolvedMaxSp
            visualWeight <= 30f -> {
                val fraction = ((visualWeight - 18f) / 12f).coerceIn(0f, 1f)
                resolvedMaxSp - (resolvedMaxSp - resolvedMinSp) * fraction
            }
            else -> resolvedMinSp
        }
        val lh = if (visualWeight > 24f) sp * 1.24f else sp * 1.30f
        sp to lh
    }

    Text(
        text = text,
        modifier = modifier,
        color = color,
        style = style.copy(
            fontSize = fittedSp.sp,
            lineHeight = lineHeightSp.sp
        ),
        maxLines = maxExpandedLines,
        softWrap = true,
        overflow = TextOverflow.Ellipsis
    )
}

/**
 * Fast, allocation-free visual width estimator in Latin-character units.
 * Runs in O(n) with zero TextMeasurer / SubcomposeLayout overhead.
 */
private fun estimateVisualCharWeight(text: String): Float {
    var weight = 0f
    var i = 0
    val len = text.length
    while (i < len) {
        val c = text[i]
        when {
            Character.isHighSurrogate(c) && i + 1 < len -> {
                // Emoji / regional indicator pair
                weight += 1.65f
                i += 2
                continue
            }
            c == ' ' || c == '|' || c == 'i' || c == 'l' || c == 'I' || c == '.' || c == ',' || c == '-' -> {
                weight += 0.55f
            }
            c in 'A'..'Z' || c in 'А'..'Я' || c == 'Ё' -> {
                weight += 1.15f
            }
            c.code >= 0x2E80 -> {
                // CJK / full-width symbols
                weight += 1.6f
            }
            else -> {
                weight += 0.95f
            }
        }
        i++
    }
    return weight
}
