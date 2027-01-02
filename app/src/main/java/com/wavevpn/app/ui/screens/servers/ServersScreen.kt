@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)

package com.wavevpn.app.ui.screens.servers

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddLink
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarOutline
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wavevpn.app.domain.model.SelectionMode
import com.wavevpn.app.domain.model.ServerNode
import com.wavevpn.app.domain.model.Subscription
import com.wavevpn.app.ui.components.ExpressiveRefreshIconButton
import com.wavevpn.app.ui.components.ExpressiveRefreshPillButton
import com.wavevpn.app.ui.components.RainbowGradientStarIcon
import com.wavevpn.app.ui.theme.WaveMonoFontFamily
import com.wavevpn.app.ui.theme.WaveOrganicShapes
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun ServersScreen(
    viewModel: ServersViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val focusManager = LocalFocusManager.current

    var showAddPanel by rememberSaveable { mutableStateOf(false) }
    var addMode by rememberSaveable { mutableStateOf(AddSubscriptionMode.URL) }
    var urlInput by rememberSaveable { mutableStateOf("") }
    var nameInput by rememberSaveable { mutableStateOf("") }
    var selectedConfigUri by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedConfigFileName by rememberSaveable { mutableStateOf<String?>(null) }
    // Synchronous text state keeps IME session rock-solid while filtering runs asynchronously in ViewModel
    var searchInput by rememberSaveable { mutableStateOf("") }
    var actionSheetServer by remember { mutableStateOf<ServerNode?>(null) }

    val configFilePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            selectedConfigUri = uri.toString()
            val displayName = resolveDocumentDisplayName(context, uri)
            selectedConfigFileName = displayName
            if (nameInput.isBlank() && displayName.isNotBlank()) {
                val dot = displayName.lastIndexOf('.')
                nameInput = if (dot > 0) displayName.substring(0, dot).trim() else displayName.trim()
            }
        }
    }

    val isSearching = searchInput.isNotBlank()

    // Long-press Material 3 Expressive bottom sheet for "Добавить в избранное" / "Избранное 2" / "Подключиться"
    actionSheetServer?.let { targetServer ->
        // Always reflect latest favorite state from uiState
        val liveServer = uiState.servers.firstOrNull { it.id == targetServer.id } ?: targetServer
        val liveIsFavorite2 = liveServer.id in uiState.favorite2ServerIds
        ServerLongPressSheet(
            server = liveServer,
            isFavorite2 = liveIsFavorite2,
            onDismiss = { actionSheetServer = null },
            onToggleFavorite = {
                viewModel.toggleFavorite(liveServer)
                actionSheetServer = null
            },
            onToggleFavorite2 = {
                viewModel.toggleFavorite2(liveServer)
                actionSheetServer = null
            },
            onSelectServer = {
                viewModel.selectManualServer(liveServer)
                actionSheetServer = null
            },
            onDeleteCustomDns = if (liveServer.isDnsOnly) {
                {
                    viewModel.deleteCustomDnsServer(liveServer)
                    actionSheetServer = null
                }
            } else {
                null
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .statusBarsPadding()
    ) {
        // Pinned Header & Quick Actions (stays anchored above search bar and list)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Серверы",
                    style = MaterialTheme.typography.headlineLarge.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "Узлов: ${uiState.servers.size} • Избранных: ${uiState.favoriteServers.size}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(
                    onClick = viewModel::pingAllServers,
                    enabled = uiState.servers.isNotEmpty() && !uiState.isPingingAll,
                    shape = WaveOrganicShapes.OrganicPill,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    modifier = Modifier.testTag("ping_all_button")
                ) {
                    if (uiState.isPingingAll) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Speed,
                            contentDescription = "Замерить пинг",
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Пинг", style = MaterialTheme.typography.labelLarge)
                }
                Button(
                    onClick = { showAddPanel = !showAddPanel },
                    shape = WaveOrganicShapes.OrganicPill,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    modifier = Modifier.testTag("toggle_add_subscription_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AddLink,
                        contentDescription = "Добавить подписку",
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Подписка", style = MaterialTheme.typography.labelLarge)
                }
            }
        }

        // Pinned Search Bar OUTSIDE LazyColumn so it never gets recycled or loses IME focus!
        if (uiState.servers.isNotEmpty()) {
            OutlinedTextField(
                value = searchInput,
                onValueChange = { next ->
                    searchInput = next
                    viewModel.updateSearchQuery(next)
                },
                placeholder = {
                    Text(
                        text = "Поиск сервера по названию…",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Rounded.Search,
                        contentDescription = "Поиск серверов",
                        tint = MaterialTheme.colorScheme.primary
                    )
                },
                trailingIcon = {
                    if (searchInput.isNotEmpty()) {
                        IconButton(
                            onClick = {
                                searchInput = ""
                                viewModel.clearSearch()
                            },
                            modifier = Modifier.testTag("servers_search_clear_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Очистить поиск",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
                shape = WaveOrganicShapes.OrganicPill,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 4.dp)
                    .testTag("servers_search_input")
            )
        }

        PullToRefreshBox(
            isRefreshing = uiState.isRefreshing,
            onRefresh = viewModel::refreshAllSubscriptions,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .imePadding()
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = 20.dp,
                    end = 20.dp,
                    top = 8.dp,
                    bottom = 112.dp
                ),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {

            // Explicit Loading state banner while downloading/parsing subscription
            if (uiState.isAddingSubscription || uiState.isRefreshing) {
                item(key = "loading_banner") {
                    Surface(
                        shape = WaveOrganicShapes.ExpressiveCard,
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("subscription_loading_banner")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.5.dp,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Text(
                                text = if (uiState.isAddingSubscription) {
                                    "Скачиваем и разбираем подписку…"
                                } else {
                                    "Обновляем серверы подписки…"
                                },
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                    }
                }
            }

            // Detailed Error Banner with Retry & Redirect/HTML Preview, or Success Feedback Banner
            if (uiState.errorInfo != null || uiState.feedbackMessage != null) {
                item(key = "feedback") {
                    val errorInfo = uiState.errorInfo
                    if (errorInfo != null) {
                        Surface(
                            shape = WaveOrganicShapes.ExpressiveCard,
                            color = MaterialTheme.colorScheme.errorContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("subscription_error_card")
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Row(verticalAlignment = Alignment.Top) {
                                    Icon(
                                        imageVector = Icons.Rounded.WarningAmber,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onErrorContainer,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Spacer(modifier = Modifier.width(10.dp))
                                    Text(
                                        text = errorInfo.message,
                                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                        modifier = Modifier.weight(1f)
                                    )
                                    IconButton(
                                        onClick = viewModel::clearMessages
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Close,
                                            contentDescription = "Закрыть",
                                            tint = MaterialTheme.colorScheme.onErrorContainer,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }

                                errorInfo.finalUrl?.takeIf { it.isNotBlank() }?.let { finalUrl ->
                                    Text(
                                        text = "Итоговый URL: $finalUrl",
                                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = WaveMonoFontFamily),
                                        color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.85f)
                                    )
                                }

                                errorInfo.responsePreview?.takeIf { it.isNotBlank() }?.let { preview ->
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.45f),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(
                                            text = preview,
                                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = WaveMonoFontFamily),
                                            color = MaterialTheme.colorScheme.onErrorContainer,
                                            maxLines = 5,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.padding(10.dp)
                                        )
                                    }
                                }

                                if (errorInfo.canRetry) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End
                                    ) {
                                        Button(
                                            onClick = viewModel::retryLastAction,
                                            shape = WaveOrganicShapes.OrganicPill,
                                            modifier = Modifier.testTag("retry_subscription_button")
                                        ) {
                                            Text("Повторить")
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        Surface(
                            shape = WaveOrganicShapes.ExpressiveCard,
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = uiState.feedbackMessage.orEmpty(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(
                                    onClick = viewModel::clearMessages
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = "Закрыть",
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Add Subscription / Config File / Raw Import Expressive Card
            item(key = "add_subscription_panel") {
                androidx.compose.animation.AnimatedVisibility(visible = showAddPanel || uiState.servers.isEmpty()) {
                    AddSubscriptionCard(
                        urlInput = urlInput,
                        nameInput = nameInput,
                        addMode = addMode,
                        selectedConfigFileName = selectedConfigFileName,
                        isLoading = uiState.isAddingSubscription,
                        onUrlChange = { urlInput = it },
                        onNameChange = { nameInput = it },
                        onSelectMode = { addMode = it },
                        onPickConfigFile = { configFilePickerLauncher.launch(arrayOf("*/*")) },
                        onSubmit = {
                            val clearOnSuccess = {
                                urlInput = ""
                                nameInput = ""
                                selectedConfigUri = null
                                selectedConfigFileName = null
                                showAddPanel = false
                            }
                            when (addMode) {
                                AddSubscriptionMode.URL -> {
                                    viewModel.addSubscription(urlInput, nameInput, onSuccess = clearOnSuccess)
                                }
                                AddSubscriptionMode.CONFIG_FILE -> {
                                    val uriStr = selectedConfigUri
                                    if (uriStr != null) {
                                        viewModel.importConfigFile(Uri.parse(uriStr), nameInput, onSuccess = clearOnSuccess)
                                    } else {
                                        configFilePickerLauncher.launch(arrayOf("*/*"))
                                    }
                                }
                                AddSubscriptionMode.RAW_TEXT -> {
                                    viewModel.importRawConfig(urlInput, nameInput, onSuccess = clearOnSuccess)
                                }
                            }
                        }
                    )
                }
            }

            // Show Subscriptions when not actively typing a search query
            // so matching servers appear immediately right beneath the pinned search bar!
            if (!isSearching) {
                // Subscriptions section with expressive animated refresh buttons
                if (uiState.subscriptions.isNotEmpty()) {
                    item(key = "subscriptions_section") {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Подписки (${uiState.subscriptions.size})",
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                ExpressiveRefreshPillButton(
                                    isRefreshing = uiState.isRefreshing,
                                    label = "Обновить все",
                                    refreshingLabel = "Обновляем…",
                                    onClick = viewModel::refreshAllSubscriptions,
                                    testTag = "refresh_subscriptions_button"
                                )
                            }
                            uiState.subscriptions.forEach { sub ->
                                SubscriptionSummaryCard(
                                    subscription = sub,
                                    isRefreshing = sub.id in uiState.refreshingSubscriptionIds,
                                    onRefresh = { viewModel.refreshSubscription(sub.id) },
                                    onDelete = { viewModel.deleteSubscription(sub.id) }
                                )
                            }
                        }
                    }
                }
            }

            // Filter Chips (including ⭐ Избранные)
            if (uiState.servers.isNotEmpty()) {
                item(key = "filter_chips") {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        item(key = "chip_all") {
                            FilterChip(
                                selected = uiState.filter == ServerFilter.ALL,
                                onClick = { viewModel.setFilter(ServerFilter.ALL) },
                                label = { Text("Все (${uiState.servers.size})") }
                            )
                        }
                        if (uiState.favoriteServers.isNotEmpty()) {
                            item(key = "chip_favorites") {
                                FilterChip(
                                    selected = uiState.filter == ServerFilter.FAVORITES,
                                    onClick = { viewModel.setFilter(ServerFilter.FAVORITES) },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = Icons.Rounded.Star,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.tertiary,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    },
                                    label = { Text("Избранные (${uiState.favoriteServers.size})") },
                                    modifier = Modifier.testTag("filter_favorites_chip")
                                )
                            }
                        }
                        if (uiState.favorite2Servers.isNotEmpty() || uiState.filter == ServerFilter.FAVORITES_2) {
                            item(key = "chip_favorites_2") {
                                FilterChip(
                                    selected = uiState.filter == ServerFilter.FAVORITES_2,
                                    onClick = { viewModel.setFilter(ServerFilter.FAVORITES_2) },
                                    leadingIcon = {
                                        RainbowGradientStarIcon(
                                            size = 16.dp,
                                            filled = true
                                        )
                                    },
                                    label = { Text("Избранное 2 (${uiState.favorite2Servers.size})") },
                                    modifier = Modifier.testTag("filter_favorites2_chip")
                                )
                            }
                        }
                        if (uiState.customDnsServers.isNotEmpty() || uiState.filter == ServerFilter.DNS) {
                            item(key = "chip_dns") {
                                FilterChip(
                                    selected = uiState.filter == ServerFilter.DNS,
                                    onClick = { viewModel.setFilter(ServerFilter.DNS) },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = Icons.Rounded.Dns,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    },
                                    label = { Text("DNS (${uiState.customDnsServers.size})") },
                                    modifier = Modifier.testTag("filter_dns_chip")
                                )
                            }
                        }
                        item(key = "chip_france") {
                            FilterChip(
                                selected = uiState.filter == ServerFilter.FRANCE,
                                onClick = { viewModel.setFilter(ServerFilter.FRANCE) },
                                label = { Text("🇫🇷 Франция (${uiState.franceServers.size})") }
                            )
                        }
                        item(key = "chip_reality") {
                            FilterChip(
                                selected = uiState.filter == ServerFilter.REALITY,
                                onClick = { viewModel.setFilter(ServerFilter.REALITY) },
                                label = { Text("VLESS Reality") }
                            )
                        }
                        item(key = "chip_hysteria2") {
                            FilterChip(
                                selected = uiState.filter == ServerFilter.HYSTERIA2,
                                onClick = { viewModel.setFilter(ServerFilter.HYSTERIA2) },
                                label = { Text("Hysteria2") }
                            )
                        }
                        item(key = "chip_amnezia_wg") {
                            FilterChip(
                                selected = uiState.filter == ServerFilter.AMNEZIA_WG,
                                onClick = { viewModel.setFilter(ServerFilter.AMNEZIA_WG) },
                                label = { Text("AmneziaWG / WG") },
                                modifier = Modifier.testTag("filter_amnezia_wg_chip")
                            )
                        }
                    }
                }
            }

            // Empty search result state
            if (uiState.servers.isNotEmpty() && uiState.searchQuery.isNotBlank() && uiState.filteredServers.isEmpty()) {
                item(key = "empty_search_result") {
                    Surface(
                        shape = WaveOrganicShapes.ExpressiveCard,
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        tonalElevation = 2.dp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("servers_empty_search_card")
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Search,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(32.dp)
                            )
                            Text(
                                text = "Серверы по запросу «${uiState.searchQuery.trim()}» не найдены",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            FilledTonalButton(
                                onClick = {
                                    searchInput = ""
                                    viewModel.clearSearch()
                                    viewModel.setFilter(ServerFilter.ALL)
                                },
                                shape = WaveOrganicShapes.OrganicPill,
                                modifier = Modifier.testTag("servers_reset_search_button")
                            ) {
                                Text("Сбросить поиск")
                            }
                        }
                    }
                }
            } else if (uiState.filter == ServerFilter.ALL && uiState.displayedFavoriteServers.isNotEmpty()) {
                // Favorites Section pinned at the very top of server list when viewing ALL
                item(key = "favorites_section_header") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Star,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.size(20.dp)
                        )
                        Text(
                            text = "Избранные (${uiState.displayedFavoriteServers.size})",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }

                items(
                    items = uiState.displayedFavoriteServers,
                    key = { "fav_${it.id}" },
                    contentType = { "server_row" }
                ) { server ->
                    val isHighlighted = uiState.highlightedServerId == server.id
                    val isFav2 = server.id in uiState.favorite2ServerIds
                    ServerNodeRowCard(
                        server = server,
                        isHighlighted = isHighlighted,
                        isFavorite2 = isFav2,
                        onClick = { viewModel.selectManualServer(server) },
                        onLongClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            actionSheetServer = server
                        },
                        onStarClick = { viewModel.toggleFavorite(server) },
                        onFavorite2Click = { viewModel.toggleFavorite2(server) },
                        onDeleteCustomDns = if (server.isDnsOnly) {
                            { viewModel.deleteCustomDnsServer(server) }
                        } else {
                            null
                        }
                    )
                }

                if (uiState.displayedNonFavoriteServers.isNotEmpty()) {
                    item(key = "other_servers_header") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "Все серверы (${uiState.displayedNonFavoriteServers.size})",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Удерживайте для ★",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                items(
                    items = uiState.displayedNonFavoriteServers,
                    key = { it.id },
                    contentType = { "server_row" }
                ) { server ->
                    val isHighlighted = uiState.highlightedServerId == server.id
                    val isFav2 = server.id in uiState.favorite2ServerIds
                    ServerNodeRowCard(
                        server = server,
                        isHighlighted = isHighlighted,
                        isFavorite2 = isFav2,
                        onClick = { viewModel.selectManualServer(server) },
                        onLongClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            actionSheetServer = server
                        },
                        onStarClick = { viewModel.toggleFavorite(server) },
                        onFavorite2Click = { viewModel.toggleFavorite2(server) },
                        onDeleteCustomDns = if (server.isDnsOnly) {
                            { viewModel.deleteCustomDnsServer(server) }
                        } else {
                            null
                        }
                    )
                }
            } else {
                // Filtered view or no favorites yet
                if (uiState.filteredServers.isNotEmpty()) {
                    item(key = "hint_long_press") {
                        Text(
                            text = if (uiState.searchQuery.isNotBlank()) {
                                "Найдено серверов: ${uiState.filteredServers.size}"
                            } else {
                                "Совет: зажмите любой сервер, чтобы добавить его в избранное ★"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                items(
                    items = uiState.filteredServers,
                    key = { it.id },
                    contentType = { "server_row" }
                ) { server ->
                    val isHighlighted = uiState.highlightedServerId == server.id
                    val isFav2 = server.id in uiState.favorite2ServerIds
                    ServerNodeRowCard(
                        server = server,
                        isHighlighted = isHighlighted,
                        isFavorite2 = isFav2,
                        onClick = { viewModel.selectManualServer(server) },
                        onLongClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            actionSheetServer = server
                        },
                        onStarClick = { viewModel.toggleFavorite(server) },
                        onFavorite2Click = { viewModel.toggleFavorite2(server) },
                        onDeleteCustomDns = if (server.isDnsOnly) {
                            { viewModel.deleteCustomDnsServer(server) }
                        } else {
                            null
                        }
                    )
                }
            }
        }
        }
    }
}

@Composable
private fun ServerLongPressSheet(
    server: ServerNode,
    isFavorite2: Boolean,
    onDismiss: () -> Unit,
    onToggleFavorite: () -> Unit,
    onToggleFavorite2: () -> Unit,
    onSelectServer: () -> Unit,
    onDeleteCustomDns: (() -> Unit)? = null
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 22.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(50.dp)
                        .clip(WaveOrganicShapes.Squircle)
                        .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f)),
                    contentAlignment = Alignment.Center
                ) {
                    Text(server.flagEmoji, style = MaterialTheme.typography.headlineSmall)
                }
                Spacer(modifier = Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f)) {
                    com.wavevpn.app.ui.components.AutoFitServerNameText(
                        text = server.name,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxFontSize = 16.sp,
                        minFontSize = 12.5.sp,
                        maxExpandedLines = 3
                    )
                    Text(
                        text = formatServerSubtitle(server),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                LatencyBadge(latencyMs = server.latencyMs)
            }

            Spacer(modifier = Modifier.height(4.dp))

            // Primary Material 3 Star Favorite Action
            Surface(
                shape = WaveOrganicShapes.ExpressiveCard,
                color = if (server.isFavorite) {
                    MaterialTheme.colorScheme.tertiaryContainer
                } else {
                    MaterialTheme.colorScheme.primaryContainer
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(WaveOrganicShapes.ExpressiveCard)
                    .testTag("sheet_toggle_favorite_action")
                    .clickable(onClick = onToggleFavorite)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = if (server.isFavorite) Icons.Rounded.Star else Icons.Rounded.StarOutline,
                        contentDescription = null,
                        tint = if (server.isFavorite) {
                            MaterialTheme.colorScheme.onTertiaryContainer
                        } else {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        },
                        modifier = Modifier.size(26.dp)
                    )
                    Spacer(modifier = Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (server.isFavorite) "Убрать из избранного" else "Добавить в избранное",
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                            color = if (server.isFavorite) {
                                MaterialTheme.colorScheme.onTertiaryContainer
                            } else {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            }
                        )
                        Text(
                            text = if (server.isFavorite) {
                                "Сервер вернётся в общий список"
                            } else {
                                "Закрепить в самом верху списка серверов"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (server.isFavorite) {
                                MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.8f)
                            } else {
                                MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                            }
                        )
                    }
                }
            }

            // Independent Second Favorites Folder Action ("Избранное 2")
            Surface(
                shape = WaveOrganicShapes.ExpressiveCard,
                color = if (isFavorite2) {
                    MaterialTheme.colorScheme.secondaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.72f)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(WaveOrganicShapes.ExpressiveCard)
                    .testTag("sheet_toggle_favorite2_action")
                    .clickable(onClick = onToggleFavorite2)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RainbowGradientStarIcon(
                        size = 26.dp,
                        filled = isFavorite2,
                        useRainbowOutline = true
                    )
                    Spacer(modifier = Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (isFavorite2) {
                                "Убрать из второго избранного"
                            } else {
                                "Добавить во второе избранное"
                            },
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                            color = if (isFavorite2) {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            }
                        )
                        Text(
                            text = if (isFavorite2) {
                                "Сервер будет убран из папки «Избранное 2»"
                            } else {
                                "Отдельная папка с радужной звездой на главном экране"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isFavorite2) {
                                MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f)
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                }
            }

            // Secondary Connect Action
            Surface(
                shape = WaveOrganicShapes.ExpressiveCard,
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(WaveOrganicShapes.ExpressiveCard)
                    .testTag("sheet_select_server_action")
                    .clickable(onClick = onSelectServer)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 15.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PowerSettingsNew,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(24.dp)
                    )
                    Spacer(modifier = Modifier.width(14.dp))
                    Text(
                        text = "Выбрать сервер",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            if (onDeleteCustomDns != null) {
                Surface(
                    shape = WaveOrganicShapes.ExpressiveCard,
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(WaveOrganicShapes.ExpressiveCard)
                        .testTag("sheet_delete_custom_dns_action")
                        .clickable(onClick = onDeleteCustomDns)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 15.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(24.dp)
                        )
                        Spacer(modifier = Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Удалить DNS-сервер",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                            Text(
                                text = "Убрать этот DNS из списка серверов",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.8f)
                            )
                        }
                    }
                }
            }
        }
    }
}

private enum class AddSubscriptionMode {
    URL,
    CONFIG_FILE,
    RAW_TEXT
}

private fun resolveDocumentDisplayName(context: android.content.Context, uri: Uri): String {
    var name = ""
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) {
                    name = cursor.getString(idx).orEmpty()
                }
            }
        }
    }
    if (name.isBlank()) {
        name = uri.lastPathSegment?.substringAfterLast('/').orEmpty()
    }
    return name.ifBlank { "config" }
}

@Composable
private fun AddSubscriptionCard(
    urlInput: String,
    nameInput: String,
    addMode: AddSubscriptionMode,
    selectedConfigFileName: String?,
    isLoading: Boolean,
    onUrlChange: (String) -> Unit,
    onNameChange: (String) -> Unit,
    onSelectMode: (AddSubscriptionMode) -> Unit,
    onPickConfigFile: () -> Unit,
    onSubmit: () -> Unit
) {
    Surface(
        shape = WaveOrganicShapes.ExpressiveCard,
        color = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 4.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "Добавить подписку",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface
            )
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                item(key = "mode_url") {
                    FilterChip(
                        selected = addMode == AddSubscriptionMode.URL,
                        onClick = { onSelectMode(AddSubscriptionMode.URL) },
                        label = { Text("URL подписки") },
                        leadingIcon = {
                            Icon(Icons.Rounded.AddLink, contentDescription = null, modifier = Modifier.size(16.dp))
                        },
                        modifier = Modifier.testTag("mode_chip_url")
                    )
                }
                item(key = "mode_file") {
                    FilterChip(
                        selected = addMode == AddSubscriptionMode.CONFIG_FILE,
                        onClick = { onSelectMode(AddSubscriptionMode.CONFIG_FILE) },
                        label = { Text("Конфиг-файл") },
                        leadingIcon = {
                            Icon(Icons.Rounded.UploadFile, contentDescription = null, modifier = Modifier.size(16.dp))
                        },
                        modifier = Modifier.testTag("mode_chip_config_file")
                    )
                }
                item(key = "mode_raw") {
                    FilterChip(
                        selected = addMode == AddSubscriptionMode.RAW_TEXT,
                        onClick = { onSelectMode(AddSubscriptionMode.RAW_TEXT) },
                        label = { Text("Base64 / JSON / YAML") },
                        leadingIcon = {
                            Icon(Icons.Rounded.ContentPaste, contentDescription = null, modifier = Modifier.size(16.dp))
                        },
                        modifier = Modifier.testTag("mode_chip_raw")
                    )
                }
            }

            if (addMode == AddSubscriptionMode.CONFIG_FILE) {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = if (selectedConfigFileName != null) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(
                            width = 1.dp,
                            color = if (selectedConfigFileName != null) {
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
                            } else {
                                MaterialTheme.colorScheme.outlineVariant
                            },
                            shape = RoundedCornerShape(20.dp)
                        )
                        .clip(RoundedCornerShape(20.dp))
                        .testTag("pick_config_file_button")
                        .clickable(enabled = !isLoading, onClick = onPickConfigFile)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(42.dp)
                                .clip(WaveOrganicShapes.Squircle)
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (selectedConfigFileName != null) {
                                    Icons.Rounded.Description
                                } else {
                                    Icons.Rounded.UploadFile
                                },
                                contentDescription = "Выбрать конфиг-файл VPN",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = selectedConfigFileName ?: "Выбрать конфиг-файл",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = if (selectedConfigFileName != null) {
                                    "Нажмите, чтобы выбрать другой файл"
                                } else {
                                    ".conf, .json, .yaml, .txt, .vpn (WireGuard, AmneziaWG, Xray, VLESS)"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            } else {
                val isRaw = addMode == AddSubscriptionMode.RAW_TEXT
                OutlinedTextField(
                    value = urlInput,
                    onValueChange = onUrlChange,
                    label = {
                        Text(if (isRaw) "Вставьте URI, Base64, Xray JSON или Clash YAML" else "URL подписки")
                    },
                    placeholder = {
                        Text(if (isRaw) "vless://... или proxies:" else "https://example.com/sub/...")
                    },
                    singleLine = !isRaw,
                    maxLines = if (isRaw) 5 else 1,
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("subscription_url_input")
                )
            }

            OutlinedTextField(
                value = nameInput,
                onValueChange = onNameChange,
                label = { Text("Название (необязательно)") },
                singleLine = true,
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("subscription_name_input")
            )
            val submitEnabled = when (addMode) {
                AddSubscriptionMode.CONFIG_FILE -> !isLoading
                AddSubscriptionMode.URL, AddSubscriptionMode.RAW_TEXT -> urlInput.isNotBlank() && !isLoading
            }
            Button(
                onClick = onSubmit,
                enabled = submitEnabled,
                shape = WaveOrganicShapes.OrganicPill,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp)
                    .testTag("submit_subscription_button")
            ) {
                if (isLoading) {
                    CircularProgressIndicator(
                        color = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Загрузка и парсинг…")
                } else {
                    Text(
                        when (addMode) {
                            AddSubscriptionMode.URL -> "Добавить и загрузить"
                            AddSubscriptionMode.CONFIG_FILE -> {
                                if (selectedConfigFileName != null) {
                                    "Импортировать конфиг-файл"
                                } else {
                                    "Выбрать конфиг-файл"
                                }
                            }
                            AddSubscriptionMode.RAW_TEXT -> "Импортировать серверы"
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun SubscriptionSummaryCard(
    subscription: Subscription,
    isRefreshing: Boolean,
    onRefresh: () -> Unit,
    onDelete: () -> Unit
) {
    val dateFmt = remember { SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()) }
    val updatedText = if (subscription.lastUpdated > 0) dateFmt.format(Date(subscription.lastUpdated)) else "—"

    Surface(
        shape = WaveOrganicShapes.ExpressiveCard,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 3.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = subscription.name,
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "Узлов: ${subscription.serverCount} • Обновлено: $updatedText",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(6.dp))
                // Per-subscription animated Material 3 Expressive refresh button
                ExpressiveRefreshIconButton(
                    isRefreshing = isRefreshing,
                    onClick = onRefresh,
                    contentDescription = "Обновить серверы подписки ${subscription.name}",
                    testTag = "refresh_sub_${subscription.id}"
                )
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.testTag("delete_sub_${subscription.id}")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteOutline,
                        contentDescription = "Удалить подписку",
                        tint = MaterialTheme.colorScheme.error
                    )
                }
            }
            if (subscription.hasTrafficInfo && subscription.totalBytes > 0L) {
                val progress = (subscription.usedBytes.toFloat() / subscription.totalBytes.toFloat()).coerceIn(0f, 1f)
                Spacer(modifier = Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(CircleShape)
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Трафик: ${formatGb(subscription.usedBytes)} / ${formatGb(subscription.totalBytes)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            subscription.lastError?.let { err ->
                Spacer(modifier = Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Rounded.WarningAmber,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2
                    )
                }
            }
        }
    }
}

@Composable
private fun ServerNodeRowCard(
    server: ServerNode,
    isHighlighted: Boolean,
    isFavorite2: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onStarClick: () -> Unit,
    onFavorite2Click: () -> Unit,
    onDeleteCustomDns: (() -> Unit)? = null
) {
    val starTint = if (server.isFavorite) {
        MaterialTheme.colorScheme.tertiary
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }

    val containerColor = when {
        isHighlighted -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.58f)
        server.isFavorite -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.28f)
        else -> MaterialTheme.colorScheme.surfaceContainerLow
    }

    Surface(
        shape = WaveOrganicShapes.ExpressiveCard,
        color = containerColor,
        tonalElevation = if (isHighlighted || server.isFavorite) 4.dp else 1.dp,
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (server.isFavorite) {
                    Modifier.border(
                        width = 1.dp,
                        color = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.45f),
                        shape = WaveOrganicShapes.ExpressiveCard
                    )
                } else {
                    Modifier
                }
            )
            .clip(WaveOrganicShapes.ExpressiveCard)
            .testTag("server_item_${server.id}")
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick
            )
    ) {
        Row(
            modifier = Modifier.padding(start = 14.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(WaveOrganicShapes.Squircle)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                contentAlignment = Alignment.Center
            ) {
                Text(server.flagEmoji, style = MaterialTheme.typography.titleLarge)
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                com.wavevpn.app.ui.components.AutoFitServerNameText(
                    text = server.name,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxFontSize = 14.5.sp,
                    minFontSize = 12.2.sp,
                    maxExpandedLines = 3
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = formatServerSubtitle(server),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(modifier = Modifier.width(6.dp))
            LatencyBadge(latencyMs = server.latencyMs)
            IconButton(
                onClick = onStarClick,
                modifier = Modifier.testTag("favorite_star_${server.id}")
            ) {
                Icon(
                    imageVector = if (server.isFavorite) Icons.Rounded.Star else Icons.Rounded.StarOutline,
                    contentDescription = if (server.isFavorite) "Убрать из избранного" else "Добавить в избранное",
                    tint = starTint,
                    modifier = Modifier.size(if (server.isFavorite) 24.dp else 21.dp)
                )
            }
            IconButton(
                onClick = onFavorite2Click,
                modifier = Modifier.testTag("favorite2_star_${server.id}")
            ) {
                RainbowGradientStarIcon(
                    size = if (isFavorite2) 23.dp else 20.dp,
                    filled = isFavorite2,
                    useRainbowOutline = true,
                    modifier = Modifier.semantics {
                        contentDescription = if (isFavorite2) {
                            "Убрать из второго избранного"
                        } else {
                            "Добавить во второе избранное"
                        }
                    }
                )
            }
            if (onDeleteCustomDns != null) {
                IconButton(
                    onClick = onDeleteCustomDns,
                    modifier = Modifier.testTag("delete_custom_dns_${server.id}")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteOutline,
                        contentDescription = "Удалить DNS-сервер ${server.name}",
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

private fun formatServerSubtitle(server: ServerNode): String {
    if (!server.isDnsOnly) {
        return "${server.protocolBadge} • ${server.address}:${server.port}"
    }
    val endpoint = when (server.network.lowercase()) {
        "auto" -> server.address
        "udp" -> if (server.port == 53) server.address else "${server.address}:${server.port}"
        "dot" -> if (server.port == 853) server.address else "${server.address}:${server.port}"
        "doh" -> server.rawUri.removePrefix("https://")
        else -> server.address
    }
    return "${server.protocolBadge} • $endpoint"
}

@Composable
private fun LatencyBadge(latencyMs: Long?) {
    val (label, bgColor, textColor) = when {
        latencyMs == null -> Triple(
            "—",
            MaterialTheme.colorScheme.surfaceVariant,
            MaterialTheme.colorScheme.onSurfaceVariant
        )
        latencyMs <= 0L -> Triple(
            "Таймаут",
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer
        )
        latencyMs < 110L -> Triple(
            "${latencyMs} мс",
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer
        )
        latencyMs < 240L -> Triple(
            "${latencyMs} мс",
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer
        )
        else -> Triple(
            "${latencyMs} мс",
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer
        )
    }

    Surface(
        shape = WaveOrganicShapes.OrganicPill,
        color = bgColor
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(
                fontFamily = WaveMonoFontFamily,
                fontWeight = FontWeight.SemiBold
            ),
            color = textColor,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
        )
    }
}

private fun formatGb(bytes: Long): String = "%.2f ГБ".format(bytes / 1_073_741_824.0)
