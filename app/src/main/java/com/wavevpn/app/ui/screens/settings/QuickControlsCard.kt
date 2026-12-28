package com.wavevpn.app.ui.screens.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatteryAlert
import androidx.compose.material.icons.rounded.DashboardCustomize
import androidx.compose.material.icons.rounded.FlashOn
import androidx.compose.material.icons.rounded.ToggleOn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.wavevpn.app.ui.theme.WaveOrganicShapes
import com.wavevpn.app.vpn.QuickControlsHelper
import com.wavevpn.app.vpn.TileAddResult

/**
 * Settings-only card for:
 * 1. Adding WaveVPN Quick Settings tile to the status bar / notification shade
 * 2. Configuring Honor hardware button & silent toggle shortcut (no app launch)
 * 3. Conditional Battery Optimization recommendation banner (auto-hidden once exempted)
 */
@Composable
fun QuickControlsSettingsCard(
    embedded: Boolean = false
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var isIgnoringBatteryOpt by remember {
        mutableStateOf(QuickControlsHelper.isIgnoringBatteryOptimizations(context))
    }
    var honorAliasEnabled by remember {
        mutableStateOf(QuickControlsHelper.isHonorButtonAliasEnabled(context))
    }
    var tileFeedback by remember { mutableStateOf<String?>(null) }
    var shortcutFeedback by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        QuickControlsHelper.ensureDynamicToggleShortcut(context)
    }

    // Re-check battery optimization state automatically when returning from Android settings
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                isIgnoringBatteryOpt = QuickControlsHelper.isIgnoringBatteryOptimizations(context)
                honorAliasEnabled = QuickControlsHelper.isHonorButtonAliasEnabled(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val bodyContent: @Composable () -> Unit = {
        Column(modifier = if (embedded) Modifier.fillMaxWidth() else Modifier.padding(18.dp)) {
            if (!embedded) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(46.dp)
                            .clip(WaveOrganicShapes.Squircle)
                            .background(MaterialTheme.colorScheme.primaryContainer),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ToggleOn,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(26.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Шторка и кнопка Honor",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Переключение VPN без запуска приложения",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // Conditional Battery Optimization recommendation banner (appears only when needed)
            AnimatedVisibility(
                visible = !isIgnoringBatteryOpt,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                Column {
                    if (!embedded) {
                        Spacer(modifier = Modifier.height(14.dp))
                    }
                    Surface(
                        shape = WaveOrganicShapes.ExpressiveCard,
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("settings_battery_optimization_banner")
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.BatteryAlert,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                    modifier = Modifier
                                        .padding(top = 2.dp)
                                        .size(22.dp)
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Рекомендуется игнорировать оптимизацию батареи",
                                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                        color = MaterialTheme.colorScheme.onTertiaryContainer
                                    )
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = "Чтобы плитка в шторке и кнопка Honor всегда мгновенно включали VPN в фоне без выгрузки системой.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.88f)
                                    )
                                }
                            }
                            Button(
                                onClick = {
                                    QuickControlsHelper.openBatteryOptimizationSettings(context)
                                },
                                shape = WaveOrganicShapes.OrganicPill,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.tertiary,
                                    contentColor = MaterialTheme.colorScheme.onTertiary
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("settings_disable_battery_opt_button")
                            ) {
                                Text(
                                    text = "Отключить оптимизацию батареи",
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // 1. Add Quick Settings Tile to Status Bar
            Text(
                text = "Кнопка в строке состояния (шторке)",
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Горит как системная кнопка при активном VPN. Нажатие включает или выключает туннель без открытия WaveVPN.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(10.dp))
            Button(
                onClick = {
                    QuickControlsHelper.requestAddQuickSettingsTile(context) { result ->
                        tileFeedback = when (result) {
                            TileAddResult.ADDED -> "Плитка «WaveVPN» добавлена в шторку!"
                            TileAddResult.ALREADY_ADDED -> "Плитка «WaveVPN» уже добавлена в шторку."
                            TileAddResult.DISMISSED -> "Добавление отменено. Вы всегда можете добавить плитку здесь."
                            TileAddResult.MANUAL_REQUIRED ->
                                "Опустите шторку → нажмите «Изменить» (карандаш) → перетащите плитку «WaveVPN» наверх."
                            TileAddResult.ERROR ->
                                "Не удалось открыть системное окно. Добавьте плитку «WaveVPN» вручную в редакторе шторки."
                        }
                    }
                },
                shape = WaveOrganicShapes.OrganicPill,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("settings_add_qs_tile_button")
            ) {
                Icon(
                    imageVector = Icons.Rounded.DashboardCustomize,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Добавить в строку состояния",
                    style = MaterialTheme.typography.labelLarge
                )
            }
            tileFeedback?.let { msg ->
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            HorizontalDivider(
                modifier = Modifier.padding(vertical = 14.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
            )

            // 2. Honor Physical Button / Silent Toggle Shortcut
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Кнопка Honor («WaveVPN Вкл/Выкл»)",
                        style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Показывает невидимый переключатель в списке приложений для привязки к физической кнопке Honor без запуска интерфейса",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Switch(
                    checked = honorAliasEnabled,
                    onCheckedChange = { enabled ->
                        if (QuickControlsHelper.setHonorButtonAliasEnabled(context, enabled)) {
                            honorAliasEnabled = enabled
                            shortcutFeedback = if (enabled) {
                                "Переключатель «WaveVPN Вкл/Выкл» включён — выберите его в настройках кнопки Honor."
                            } else {
                                "Отдельный ярлык скрыт. Быстрое действие по-прежнему доступно в ярлыках приложения."
                            }
                        }
                    },
                    modifier = Modifier.testTag("settings_honor_button_alias_switch")
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            FilledTonalButton(
                onClick = {
                    val pinned = QuickControlsHelper.requestPinToggleShortcut(context)
                    shortcutFeedback = if (pinned) {
                        "Запрос на добавление ярлыка «WaveVPN Вкл/Выкл» отправлен."
                    } else {
                        "Ярлык «Переключить WaveVPN» доступен по долгому нажатию на иконку и в быстрых командах Honor."
                    }
                },
                shape = WaveOrganicShapes.OrganicPill,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("settings_pin_toggle_shortcut_button")
            ) {
                Icon(
                    imageVector = Icons.Rounded.FlashOn,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Добавить ярлык переключения",
                    style = MaterialTheme.typography.labelLarge
                )
            }

            shortcutFeedback?.let { msg ->
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            Spacer(modifier = Modifier.height(10.dp))
            Surface(
                shape = WaveOrganicShapes.ExpressiveCard,
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "Honor (MagicOS): Настройки → Специальные возможности (или Система) → Быстрая / AI-кнопка → выберите «WaveVPN Вкл/Выкл» (или быстрое действие WaveVPN). При нажатии VPN переключится в фоне, не открывая приложение.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(12.dp)
                )
            }
        }
    }

    if (embedded) {
        Box(modifier = Modifier.testTag("settings_quick_controls_card")) {
            bodyContent()
        }
    } else {
        Surface(
            shape = WaveOrganicShapes.ExpressiveCard,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 3.dp,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("settings_quick_controls_card")
        ) {
            bodyContent()
        }
    }
}
