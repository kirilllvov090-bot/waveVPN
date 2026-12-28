package com.wavevpn.app.ui.screens.settings

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Widgets
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wavevpn.app.ui.theme.WaveOrganicShapes
import com.wavevpn.app.widget.WaveWidgetStyle
import com.wavevpn.app.widget.WaveWidgetUpdater
import kotlin.math.sin

/**
 * Settings card letting users preview all 5 Material 3 WaveVPN home-screen widgets
 * and pin any of them directly to the launcher with one tap.
 */
@Composable
fun WidgetsGallerySettingsCard(
    embedded: Boolean = false
) {
    val context = LocalContext.current
    var feedbackMessage by remember { mutableStateOf<String?>(null) }

    val galleryContent: @Composable () -> Unit = {
        Column(modifier = if (embedded) Modifier.fillMaxWidth() else Modifier.padding(vertical = 18.dp)) {
            if (!embedded) {
                Row(
                    modifier = Modifier.padding(horizontal = 18.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(46.dp)
                            .clip(WaveOrganicShapes.Squircle)
                            .background(MaterialTheme.colorScheme.secondaryContainer),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Widgets,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Виджеты на рабочий стол",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Кнопка с волнами включает VPN тихо, нажатие на виджет открывает приложение",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))
            } else {
                Text(
                    text = "Кнопка с волнами включает VPN тихо, нажатие на виджет открывает приложение",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
                Spacer(modifier = Modifier.height(12.dp))
            }

            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(
                    items = WaveWidgetStyle.entries,
                    key = { it.id }
                ) { style ->
                    WidgetStylePreviewItem(
                        style = style,
                        onAddClick = {
                            val pinned = WaveWidgetUpdater.requestPinWidget(context, style)
                            feedbackMessage = if (pinned) {
                                "Отправлен запрос на добавление «${style.title}» на рабочий стол."
                            } else {
                                "Удерживайте пустое место на рабочем столе → «Виджеты» → «WaveVPN» → выберите «${style.title}»."
                            }
                        }
                    )
                }
            }

            feedbackMessage?.let { msg ->
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
            }
        }
    }

    if (embedded) {
        Box(modifier = Modifier.testTag("settings_widgets_gallery_card")) {
            galleryContent()
        }
    } else {
        Surface(
            shape = WaveOrganicShapes.ExpressiveCard,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 3.dp,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("settings_widgets_gallery_card")
        ) {
            galleryContent()
        }
    }
}

@Composable
private fun WidgetStylePreviewItem(
    style: WaveWidgetStyle,
    onAddClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 2.dp,
        modifier = Modifier
            .width(214.dp)
            .border(
                width = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                shape = RoundedCornerShape(24.dp)
            )
            .testTag("settings_widget_preview_${style.id}")
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            WidgetMiniWaveIllustration(style = style)
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = style.title,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Surface(
                    shape = WaveOrganicShapes.OrganicPill,
                    color = MaterialTheme.colorScheme.primaryContainer
                ) {
                    Text(
                        text = style.sizeLabel,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = style.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                minLines = 2
            )
            Spacer(modifier = Modifier.height(10.dp))
            FilledTonalButton(
                onClick = onAddClick,
                shape = WaveOrganicShapes.OrganicPill,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("settings_pin_widget_${style.id}")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Add,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text("Добавить", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun WidgetMiniWaveIllustration(style: WaveWidgetStyle) {
    val primary = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.secondary
    val surface = MaterialTheme.colorScheme.surfaceContainerHighest
    val onPrimary = MaterialTheme.colorScheme.onPrimary
    val onSurface = MaterialTheme.colorScheme.onSurface

    val previewShape = if (style == WaveWidgetStyle.PILL) RoundedCornerShape(30.dp) else RoundedCornerShape(18.dp)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(92.dp)
            .clip(previewShape)
            .background(
                Brush.linearGradient(
                    colors = listOf(
                        surface,
                        primary.copy(alpha = 0.22f),
                        secondary.copy(alpha = 0.18f)
                    )
                )
            )
            .border(1.dp, primary.copy(alpha = 0.35f), previewShape),
        contentAlignment = Alignment.Center
    ) {
        // Sculpted mini Material 3 waves backdrop
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val wave = Path().apply {
                moveTo(0f, h * 0.72f)
                val seg = 5
                val step = w / seg
                for (i in 1..seg) {
                    val x = i * step
                    val y = h * 0.72f + sin(i * 1.4f + style.ordinal) * (h * 0.12f)
                    cubicTo(x - step * 0.55f, h * 0.68f, x - step * 0.45f, y, x, y)
                }
                lineTo(w, h)
                lineTo(0f, h)
                close()
            }
            drawPath(wave, color = primary.copy(alpha = 0.24f))
            drawCircle(
                color = secondary.copy(alpha = 0.18f),
                radius = h * 0.44f,
                center = Offset(
                    x = if (style == WaveWidgetStyle.MINI || style == WaveWidgetStyle.ORB) w * 0.5f else w * 0.80f,
                    y = h * 0.46f
                ),
                style = Stroke(width = 1.6.dp.toPx())
            )
        }

        when (style) {
            WaveWidgetStyle.MINI -> {
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(surface.copy(alpha = 0.92f))
                        .border(1.2.dp, primary.copy(alpha = 0.35f), RoundedCornerShape(20.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(Brush.linearGradient(listOf(primary, secondary))),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PowerSettingsNew,
                            contentDescription = null,
                            tint = onPrimary,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }
            }

            WaveWidgetStyle.ORB -> {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .clip(CircleShape)
                            .background(Brush.linearGradient(listOf(primary, secondary))),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PowerSettingsNew,
                            contentDescription = null,
                            tint = onPrimary,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "🇫🇷 Авто-FR",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = onSurface
                    )
                }
            }

            WaveWidgetStyle.PILL -> {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(text = "🇫🇷", fontSize = 18.sp)
                    Spacer(modifier = Modifier.width(8.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Paris 01", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = onSurface)
                        Text("● Подключено", fontSize = 9.sp, color = primary)
                    }
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(Brush.linearGradient(listOf(primary, secondary))),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Rounded.PowerSettingsNew, null, tint = onPrimary, modifier = Modifier.size(18.dp))
                    }
                }
            }

            WaveWidgetStyle.CARD -> {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("● Подключено", fontSize = 9.sp, fontWeight = FontWeight.Bold, color = primary)
                        Spacer(modifier = Modifier.height(3.dp))
                        Text("🇳🇱 Amsterdam", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = onSurface)
                        Text("VLESS • 36 мс", fontSize = 9.sp, color = onSurface.copy(alpha = 0.72f))
                    }
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(Brush.linearGradient(listOf(primary, secondary))),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Rounded.PowerSettingsNew, null, tint = onPrimary, modifier = Modifier.size(22.dp))
                    }
                }
            }

            WaveWidgetStyle.QUICK_MODES -> {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "⚡ Самый быстрый",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = onSurface,
                            modifier = Modifier.weight(1f)
                        )
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(CircleShape)
                                .background(primary),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Rounded.PowerSettingsNew, null, tint = onPrimary, modifier = Modifier.size(16.dp))
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        listOf("⚡", "🇫🇷", "🇳🇱", "🇩🇪").forEachIndexed { idx, label ->
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (idx == 0) primary else surface.copy(alpha = 0.9f),
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(
                                    text = label,
                                    fontSize = 10.sp,
                                    color = if (idx == 0) onPrimary else onSurface,
                                    modifier = Modifier.padding(vertical = 4.dp),
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
            }

            WaveWidgetStyle.MONITOR -> {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("🇫🇷 Paris • 34 мс", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = onSurface)
                            Text("● Подключено", fontSize = 9.sp, color = primary)
                        }
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(Brush.linearGradient(listOf(primary, secondary))),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Rounded.PowerSettingsNew, null, tint = onPrimary, modifier = Modifier.size(18.dp))
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = surface.copy(alpha = 0.9f),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("↓ 12.4 МБ/с", fontSize = 9.sp, color = onSurface, modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp))
                        }
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = surface.copy(alpha = 0.9f),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("↑ 3.2 МБ/с", fontSize = 9.sp, color = onSurface, modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp))
                        }
                    }
                }
            }
        }
    }
}
