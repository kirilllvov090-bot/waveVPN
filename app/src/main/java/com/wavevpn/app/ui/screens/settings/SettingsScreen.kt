package com.wavevpn.app.ui.screens.settings

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CallSplit
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SignalCellularAlt
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarOutline
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.ToggleOn
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Widgets
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wavevpn.app.domain.model.CustomAutoSelectGroup
import com.wavevpn.app.domain.model.ServerNode
import com.wavevpn.app.domain.model.SplitTunnelMode
import com.wavevpn.app.domain.model.ThemeMode
import com.wavevpn.app.ui.components.ExpressiveRefreshPillButton
import com.wavevpn.app.ui.theme.OceanDarkBackground
import com.wavevpn.app.ui.theme.OceanDarkPrimary
import com.wavevpn.app.ui.theme.OceanLightBackground
import com.wavevpn.app.ui.theme.OceanLightPrimary
import com.wavevpn.app.ui.theme.WarmBeigeBackground
import com.wavevpn.app.ui.theme.WarmBeigePrimary
import com.wavevpn.app.ui.theme.WarmDarkBackground
import com.wavevpn.app.ui.theme.WarmDarkPrimary
import com.wavevpn.app.ui.theme.WaveMonoFontFamily
import com.wavevpn.app.ui.theme.WaveOrganicShapes

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    onOpenMyIp: () -> Unit,
    onOpenSplitTunnel: () -> Unit,
    onOpenServers: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val settings = uiState.settings
    val context = LocalContext.current

    var showExclusionsSheet by remember { mutableStateOf(false) }
    var showCustomAutoEditor by remember { mutableStateOf(false) }
    var editingCustomGroup by remember { mutableStateOf<CustomAutoSelectGroup?>(null) }
    var showCreateCustomDnsSheet by remember { mutableStateOf(false) }
    var pendingDnsLaunchServer by remember { mutableStateOf<ServerNode?>(null) }

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val pending = pendingDnsLaunchServer
        pendingDnsLaunchServer = null
        if (result.resultCode == Activity.RESULT_OK && pending != null) {
            viewModel.launchCustomDnsServer(pending)
        }
    }

    fun requestLaunchCustomDns(server: ServerNode) {
        val intent = viewModel.prepareVpnIntent()
        if (intent != null) {
            pendingDnsLaunchServer = server
            vpnPermissionLauncher.launch(intent)
        } else {
            viewModel.launchCustomDnsServer(server)
        }
    }

    // Track expand/collapse state for each collapsible category (all start collapsed for a clean overview)
    val expandedSections = remember { mutableStateMapOf<String, Boolean>() }
    fun isExpanded(key: String): Boolean = expandedSections[key] == true
    fun toggleSection(key: String) {
        expandedSections[key] = !(expandedSections[key] ?: false)
    }

    if (showCreateCustomDnsSheet) {
        CreateCustomDnsSheet(
            onCreate = viewModel::createCustomDnsServer,
            onDismiss = { showCreateCustomDnsSheet = false }
        )
    }

    if (showExclusionsSheet) {
        NonMoscowExclusionsSheet(
            servers = uiState.servers,
            excludedNames = settings.nonMoscowExcludedServerNames,
            onToggleExcluded = viewModel::toggleNonMoscowExcludedServer,
            onClearAll = viewModel::clearNonMoscowExcludedServers,
            onDismiss = { showExclusionsSheet = false }
        )
    }

    if (showCustomAutoEditor) {
        CustomAutoSelectEditorSheet(
            existingGroup = editingCustomGroup,
            servers = uiState.servers,
            onSave = viewModel::saveCustomAutoGroup,
            onDismiss = {
                showCustomAutoEditor = false
                editingCustomGroup = null
            }
        )
    }

    val splitSummary = when (settings.splitTunnelMode) {
        SplitTunnelMode.ALL_APPS -> "Все приложения через VPN"
        SplitTunnelMode.ALLOW_SELECTED -> "Только выбранные (${settings.splitTunnelPackages.size})"
        SplitTunnelMode.DISALLOW_SELECTED -> "Все КРОМЕ выбранных (${settings.splitTunnelPackages.size})"
    }
    val shortSplitSummary = when (settings.splitTunnelMode) {
        SplitTunnelMode.ALL_APPS -> "Все приложения"
        SplitTunnelMode.ALLOW_SELECTED -> "Выбрано: ${settings.splitTunnelPackages.size}"
        SplitTunnelMode.DISALLOW_SELECTED -> "Исключено: ${settings.splitTunnelPackages.size}"
    }
    val currentThemeLabel = ThemeOptions.firstOrNull { it.mode == settings.themeMode }?.label ?: "Material You"
    val excludedCount = settings.nonMoscowExcludedServerNames.size
    val customGroups = settings.customAutoSelectGroups
    val availableNormalized = uiState.availableNormalizedServerNames

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .statusBarsPadding(),
        contentPadding = PaddingValues(
            start = 20.dp,
            end = 20.dp,
            top = 12.dp,
            bottom = 112.dp
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "settings_header", contentType = "settings_header") {
            Column(modifier = Modifier.padding(bottom = 4.dp)) {
                Text(
                    text = "Настройки",
                    style = MaterialTheme.typography.headlineLarge.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "Нажмите на нужный раздел, чтобы раскрыть параметры",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // 1. 🌐 Подключение и сеть (IP, Раздельное туннелирование, Автопереключение, 4G/5G IPv6 & TLS)
        item(key = "section_network", contentType = "settings_section") {
            CollapsibleSettingsSection(
                icon = Icons.Rounded.SignalCellularAlt,
                iconContainerColor = MaterialTheme.colorScheme.primaryContainer,
                iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                title = "Подключение и сеть",
                subtitle = "IP • Туннель: $shortSplitSummary • 4G/5G",
                expanded = isExpanded("network"),
                onToggle = { toggleSection("network") },
                testTag = "settings_section_network"
            ) {
                SettingsNestedActionRow(
                    icon = Icons.Rounded.Public,
                    iconTint = MaterialTheme.colorScheme.primary,
                    title = "Мой IP-адрес",
                    subtitle = "Проверить IP, страну, город, провайдера и тип сети",
                    testTag = "settings_my_ip_card",
                    onClick = onOpenMyIp
                )
                Spacer(modifier = Modifier.height(10.dp))
                SettingsNestedActionRow(
                    icon = Icons.AutoMirrored.Rounded.CallSplit,
                    iconTint = MaterialTheme.colorScheme.secondary,
                    title = "Раздельное туннелирование",
                    subtitle = splitSummary,
                    testTag = "settings_split_tunnel_card",
                    onClick = onOpenSplitTunnel
                )
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 12.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                )
                SettingsToggleRow(
                    title = "Автопереключение при обрыве",
                    subtitle = "Фоновый переход на следующий быстрый сервер без участия пользователя",
                    checked = settings.autoFailover,
                    testTag = "settings_failover_switch",
                    onCheckedChange = viewModel::setAutoFailover
                )
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 10.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                )
                Text(
                    text = "Мобильный интернет 4G/5G • IPv4 • MTU 1280 • Wi-Fi ↔ 4G активны",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(8.dp))
                SettingsToggleRow(
                    title = "Туннель IPv6 (выкл. = только IPv4)",
                    subtitle = "По умолчанию работает только IPv4. Включайте, только если сервер поддерживает IPv6",
                    checked = settings.ipv6Enabled,
                    testTag = "settings_ipv6_switch",
                    onCheckedChange = viewModel::setIpv6Enabled
                )
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 10.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                )
                SettingsToggleRow(
                    title = "Фрагментация TLS (обход DPI)",
                    subtitle = "Включите, если мобильный оператор режет обычные VLESS/TLS-серверы",
                    checked = settings.tlsFragmentEnabled,
                    testTag = "settings_tls_fragment_switch",
                    onCheckedChange = viewModel::setTlsFragmentEnabled
                )
            }
        }

        // 1b. 🌐 Свои DNS-серверы (DNS через VPN-туннель)
        item(key = "section_custom_dns", contentType = "settings_section") {
            val dnsList = uiState.customDnsServers
            CollapsibleSettingsSection(
                icon = Icons.Rounded.Dns,
                iconContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                title = "Свои DNS-серверы",
                subtitle = if (dnsList.isEmpty()) {
                    "Создать свой DNS (домен или IP) через VPN-туннель"
                } else {
                    "Создано: ${dnsList.size} • Работа через VPN-туннель"
                },
                expanded = isExpanded("custom_dns"),
                onToggle = { toggleSection("custom_dns") },
                testTag = "settings_section_custom_dns"
            ) {
                Text(
                    text = "Созданные DNS-серверы запускаются через VPN-туннель (только DNS) и появляются в списке серверов — их можно добавлять в избранное и удалять.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(10.dp))

                if (dnsList.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        dnsList.forEach { dnsServer ->
                            val isActive = uiState.activeDnsServerId == dnsServer.id
                            val isConnecting = uiState.connectingDnsServerId == dnsServer.id
                            val endpointLabel = when (dnsServer.network.lowercase()) {
                                "auto" -> dnsServer.address
                                "udp" -> if (dnsServer.port == 53) dnsServer.address else "${dnsServer.address}:${dnsServer.port}"
                                "dot" -> if (dnsServer.port == 853) dnsServer.address else "${dnsServer.address}:${dnsServer.port}"
                                "doh" -> dnsServer.rawUri.removePrefix("https://")
                                else -> dnsServer.address
                            }
                            Surface(
                                shape = WaveOrganicShapes.ExpressiveCard,
                                color = if (isActive) {
                                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f)
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainer
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("settings_custom_dns_item_${dnsServer.id}")
                            ) {
                                Row(
                                    modifier = Modifier.padding(start = 14.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = dnsServer.name,
                                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = buildString {
                                                append(dnsServer.protocolBadge)
                                                append(" • ")
                                                append(endpointLabel)
                                                if (isActive) append(" • Активен")
                                                else if (isConnecting) append(" • Подключение…")
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = if (isActive) {
                                                MaterialTheme.colorScheme.primary
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            },
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    IconButton(
                                        onClick = {
                                            if (isActive || isConnecting) {
                                                viewModel.disconnectCustomDnsServer()
                                            } else {
                                                requestLaunchCustomDns(dnsServer)
                                            }
                                        },
                                        modifier = Modifier.testTag("settings_toggle_dns_${dnsServer.id}")
                                    ) {
                                        if (isConnecting) {
                                            CircularProgressIndicator(
                                                strokeWidth = 2.dp,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        } else {
                                            Icon(
                                                imageVector = if (isActive) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                                                contentDescription = if (isActive) {
                                                    "Остановить DNS ${dnsServer.name}"
                                                } else {
                                                    "Запустить DNS ${dnsServer.name}"
                                                },
                                                tint = if (isActive) {
                                                    MaterialTheme.colorScheme.error
                                                } else {
                                                    MaterialTheme.colorScheme.primary
                                                },
                                                modifier = Modifier.size(22.dp)
                                            )
                                        }
                                    }
                                    IconButton(
                                        onClick = { viewModel.toggleCustomDnsFavorite(dnsServer) },
                                        modifier = Modifier.testTag("settings_fav_dns_${dnsServer.id}")
                                    ) {
                                        Icon(
                                            imageVector = if (dnsServer.isFavorite) Icons.Rounded.Star else Icons.Rounded.StarOutline,
                                            contentDescription = if (dnsServer.isFavorite) {
                                                "Убрать ${dnsServer.name} из избранного"
                                            } else {
                                                "Добавить ${dnsServer.name} в избранное"
                                            },
                                            tint = if (dnsServer.isFavorite) {
                                                MaterialTheme.colorScheme.tertiary
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            },
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                    IconButton(
                                        onClick = { viewModel.deleteCustomDnsServer(dnsServer) },
                                        modifier = Modifier.testTag("settings_delete_dns_${dnsServer.id}")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.DeleteOutline,
                                            contentDescription = "Удалить ${dnsServer.name}",
                                            tint = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                }

                FilledTonalButton(
                    onClick = { showCreateCustomDnsSheet = true },
                    shape = WaveOrganicShapes.OrganicPill,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("settings_create_custom_dns_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Создать сервер DNS", style = MaterialTheme.typography.labelLarge)
                }
            }
        }

        // 2. 🔗 Подписки и серверы
        item(key = "section_subscriptions", contentType = "settings_section") {
            CollapsibleSettingsSection(
                icon = Icons.Rounded.Link,
                iconContainerColor = MaterialTheme.colorScheme.tertiaryContainer,
                iconTint = MaterialTheme.colorScheme.onTertiaryContainer,
                title = "Подписки и серверы",
                subtitle = "Подписок: ${uiState.subscriptionCount} • Серверов: ${uiState.serverCount}",
                expanded = isExpanded("subscriptions"),
                onToggle = { toggleSection("subscriptions") },
                testTag = "settings_section_subscriptions"
            ) {
                SettingsNestedActionRow(
                    icon = Icons.Rounded.Link,
                    iconTint = MaterialTheme.colorScheme.tertiary,
                    title = "Управление подписками",
                    subtitle = "Открыть список серверов и подписок",
                    testTag = "settings_subscriptions_card",
                    onClick = onOpenServers
                )
                Spacer(modifier = Modifier.height(14.dp))
                Text(
                    text = "Автообновление подписок (WorkManager)",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    RefreshIntervals.forEach { (hours, label) ->
                        item(key = hours) {
                            FilterChip(
                                selected = settings.autoRefreshHours == hours,
                                onClick = { viewModel.setAutoRefreshHours(hours) },
                                label = { Text(label) },
                                modifier = Modifier.testTag("settings_refresh_interval_${hours}h")
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
                SettingsToggleRow(
                    title = "Обновлять при входе в приложение",
                    subtitle = "Автоматически загружать свежие серверы при открытии WaveVPN",
                    checked = settings.autoRefreshOnLaunch,
                    testTag = "settings_refresh_on_launch_switch",
                    onCheckedChange = viewModel::setAutoRefreshOnLaunch
                )
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 10.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                )
                SettingsToggleRow(
                    title = "Передача HWID (Device ID)",
                    subtitle = "Необходимо для подписок с привязкой к устройству (Remnawave, Happ, INCY)",
                    checked = settings.sendHwid,
                    testTag = "settings_send_hwid_switch",
                    onCheckedChange = viewModel::setSendHwid
                )
                if (settings.sendHwid && settings.deviceHwid.isNotBlank()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Surface(
                        shape = WaveOrganicShapes.OrganicPill,
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "HWID: ${settings.deviceHwid}",
                                style = MaterialTheme.typography.labelMedium.copy(fontFamily = WaveMonoFontFamily),
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(
                                onClick = {
                                    runCatching {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        cm?.setPrimaryClip(ClipData.newPlainText("HWID", settings.deviceHwid))
                                    }
                                },
                                modifier = Modifier.testTag("settings_copy_hwid_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ContentCopy,
                                    contentDescription = "Скопировать HWID",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            IconButton(
                                onClick = viewModel::regenerateDeviceHwid,
                                modifier = Modifier.testTag("settings_regen_hwid_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = "Сгенерировать новый HWID",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(14.dp))
                ExpressiveRefreshPillButton(
                    isRefreshing = uiState.isRefreshingSubscriptions,
                    label = "Обновить серверы в подписках",
                    refreshingLabel = "Обновляем серверы…",
                    onClick = viewModel::refreshAllSubscriptionsNow,
                    modifier = Modifier.fillMaxWidth(),
                    testTag = "settings_refresh_subs_now_button"
                )
                uiState.refreshFeedback?.let { feedback ->
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = feedback,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }

        // 3. 🎯 Настройка автовыбора (исключения + свои автовыборы)
        item(key = "section_auto_select", contentType = "settings_section") {
            CollapsibleSettingsSection(
                icon = Icons.Rounded.Tune,
                iconContainerColor = MaterialTheme.colorScheme.primaryContainer,
                iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                title = "Настройка автовыбора",
                subtitle = "Исключений: $excludedCount • Своих групп: ${customGroups.size}",
                expanded = isExpanded("auto_select"),
                onToggle = { toggleSection("auto_select") },
                testTag = "settings_auto_select_card"
            ) {
                SettingsNestedActionRow(
                    icon = Icons.Rounded.Block,
                    iconTint = MaterialTheme.colorScheme.error,
                    title = "Исключения для автовыбора",
                    subtitle = if (excludedCount == 0) {
                        "Нет исключений — выберите серверы, которые автовыбор будет игнорировать"
                    } else {
                        "Исключено серверов: $excludedCount (для всех режимов автовыбора)"
                    },
                    testTag = "settings_non_moscow_exclusions_row",
                    onClick = { showExclusionsSheet = true }
                )

                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 12.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                )

                Text(
                    text = if (customGroups.isEmpty()) {
                        "Свои автовыборы"
                    } else {
                        "Свои автовыборы (${customGroups.size})"
                    },
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.height(8.dp))

                if (customGroups.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        customGroups.forEach { group ->
                            val matchedCount = group.serverNames.count {
                                ServerNode.normalizeName(it) in availableNormalized
                            }
                            Surface(
                                shape = WaveOrganicShapes.ExpressiveCard,
                                color = MaterialTheme.colorScheme.surfaceContainer,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("settings_custom_auto_item_${group.id}")
                            ) {
                                Row(
                                    modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = group.name,
                                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = "Серверов: $matchedCount из ${group.serverNames.size}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    IconButton(
                                        onClick = {
                                            editingCustomGroup = group
                                            showCustomAutoEditor = true
                                        },
                                        modifier = Modifier.testTag("settings_edit_custom_auto_${group.id}")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Edit,
                                            contentDescription = "Изменить ${group.name}",
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                    IconButton(
                                        onClick = { viewModel.deleteCustomAutoGroup(group.id) },
                                        modifier = Modifier.testTag("settings_delete_custom_auto_${group.id}")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.DeleteOutline,
                                            contentDescription = "Удалить ${group.name}",
                                            tint = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                }

                FilledTonalButton(
                    onClick = {
                        editingCustomGroup = null
                        showCustomAutoEditor = true
                    },
                    shape = WaveOrganicShapes.OrganicPill,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("settings_create_custom_auto_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Создать автовыбор", style = MaterialTheme.typography.labelLarge)
                }
            }
        }

        // 4. 🎛 Шторка, кнопка Honor и оптимизация батареи
        item(key = "section_quick_controls", contentType = "settings_section") {
            CollapsibleSettingsSection(
                icon = Icons.Rounded.ToggleOn,
                iconContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                title = "Шторка и кнопка Honor",
                subtitle = "Переключение VPN без запуска приложения и работа в фоне",
                expanded = isExpanded("quick_controls"),
                onToggle = { toggleSection("quick_controls") },
                testTag = "settings_section_quick_controls"
            ) {
                QuickControlsSettingsCard(embedded = true)
            }
        }

        // 5. 🌊 Виджеты на рабочий стол
        item(key = "section_widgets", contentType = "settings_section") {
            CollapsibleSettingsSection(
                icon = Icons.Rounded.Widgets,
                iconContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                title = "Виджеты на рабочий стол",
                subtitle = "6 стилей Material 3, включая мини-виджет 1×1",
                expanded = isExpanded("widgets"),
                onToggle = { toggleSection("widgets") },
                testTag = "settings_section_widgets",
                contentPadding = PaddingValues(top = 12.dp, bottom = 16.dp)
            ) {
                WidgetsGallerySettingsCard(embedded = true)
            }
        }

        // 6. 🎨 Оформление и анимации (тема + тумблер «Упрощённые анимации»)
        item(key = "section_appearance", contentType = "settings_section") {
            CollapsibleSettingsSection(
                icon = Icons.Rounded.Palette,
                iconContainerColor = MaterialTheme.colorScheme.primaryContainer,
                iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                title = "Оформление и анимации",
                subtitle = "$currentThemeLabel • ${if (settings.reducedAnimations) "Упрощённые анимации" else "Полные анимации"}",
                expanded = isExpanded("appearance"),
                onToggle = { toggleSection("appearance") },
                testTag = "settings_section_appearance"
            ) {
                Text(
                    text = "Цветовая тема",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    ThemeOptions.forEach { option ->
                        val swatchStart = option.swatchStart ?: MaterialTheme.colorScheme.primary
                        val swatchEnd = option.swatchEnd ?: MaterialTheme.colorScheme.tertiary
                        FilterChip(
                            selected = settings.themeMode == option.mode,
                            onClick = { viewModel.setThemeMode(option.mode) },
                            leadingIcon = {
                                Box(
                                    modifier = Modifier
                                        .size(14.dp)
                                        .clip(CircleShape)
                                        .background(
                                            Brush.linearGradient(listOf(swatchStart, swatchEnd))
                                        )
                                        .border(
                                            width = 1.dp,
                                            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.55f),
                                            shape = CircleShape
                                        )
                                )
                            },
                            label = { Text(option.label) },
                            modifier = Modifier.testTag("settings_theme_${option.mode.name.lowercase()}")
                        )
                    }
                }
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 12.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                )
                SettingsToggleRow(
                    title = "Упрощённые анимации",
                    subtitle = "Для слабых устройств: отключает лишние эффекты и оставляет только лёгкие оптимизированные волны вокруг кнопки подключения",
                    checked = settings.reducedAnimations,
                    testTag = "settings_reduced_animations_switch",
                    onCheckedChange = viewModel::setReducedAnimations
                )
            }
        }

        // 7. 🔔 Уведомления и автозапуск
        item(key = "section_notifications", contentType = "settings_section") {
            CollapsibleSettingsSection(
                icon = Icons.Rounded.NotificationsActive,
                iconContainerColor = MaterialTheme.colorScheme.tertiaryContainer,
                iconTint = MaterialTheme.colorScheme.onTertiaryContainer,
                title = "Уведомления и автозапуск",
                subtitle = "Скорость: ${if (settings.showSpeedInNotification) "вкл" else "выкл"} • Автозапуск: ${if (settings.bootAutoReconnect) "вкл" else "выкл"}",
                expanded = isExpanded("notifications"),
                onToggle = { toggleSection("notifications") },
                testTag = "settings_section_notifications"
            ) {
                SettingsToggleRow(
                    title = "Скорость ↓↑ в уведомлении",
                    subtitle = "Отображать текущую скорость в шторке",
                    checked = settings.showSpeedInNotification,
                    testTag = "settings_notif_speed_switch",
                    onCheckedChange = viewModel::setShowSpeedInNotification
                )
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 10.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                )
                SettingsToggleRow(
                    title = "Автовосстановление после перезагрузки",
                    subtitle = "Поднимать туннель при запуске устройства (BOOT_COMPLETED)",
                    checked = settings.bootAutoReconnect,
                    testTag = "settings_boot_switch",
                    onCheckedChange = viewModel::setBootAutoReconnect
                )
            }
        }

        // 8. ℹ️ О приложении + версия ядер
        item(key = "section_about", contentType = "settings_section") {
            CollapsibleSettingsSection(
                icon = Icons.Rounded.Info,
                iconContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                iconTint = MaterialTheme.colorScheme.primary,
                title = "О приложении",
                subtitle = "WaveVPN 1.0.0 • Ядра Xray и AmneziaWG",
                expanded = isExpanded("about"),
                onToggle = { toggleSection("about") },
                testTag = "settings_section_about"
            ) {
                Text(
                    text = "WaveVPN 1.0.0",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Ядра: ${uiState.coreVersion} • ${uiState.amneziaVersion}",
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = WaveMonoFontFamily),
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "VLESS • Reality • VMess • Trojan • Shadowsocks • Hysteria2 • AmneziaWG • WireGuard",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

private val RefreshIntervals = listOf(
    1 to "Каждый час",
    3 to "3 ч",
    6 to "6 ч",
    12 to "12 ч",
    24 to "24 ч",
    48 to "48 ч"
)

private data class ThemeOptionItem(
    val mode: ThemeMode,
    val label: String,
    val swatchStart: Color?,
    val swatchEnd: Color?
)

private val ThemeOptions = listOf(
    ThemeOptionItem(ThemeMode.DYNAMIC, "Material You", null, null),
    ThemeOptionItem(ThemeMode.WARM_BEIGE, "Тёплый беж", WarmBeigePrimary, WarmBeigeBackground),
    ThemeOptionItem(ThemeMode.WARM_DARK, "Тёплая тёмная", WarmDarkPrimary, WarmDarkBackground),
    ThemeOptionItem(ThemeMode.SYSTEM, "Системная", OceanLightPrimary, OceanDarkBackground),
    ThemeOptionItem(ThemeMode.LIGHT, "Светлая", OceanLightPrimary, OceanLightBackground),
    ThemeOptionItem(ThemeMode.DARK, "Тёмная", OceanDarkPrimary, OceanDarkBackground)
)
