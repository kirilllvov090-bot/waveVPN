@file:OptIn(ExperimentalMaterial3Api::class)

package com.wavevpn.app.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wavevpn.app.domain.model.CustomAutoSelectGroup
import com.wavevpn.app.domain.model.ServerNode
import com.wavevpn.app.ui.theme.WaveOrganicShapes

/**
 * Bottom sheet for managing permanent server exclusions across ALL auto-select modes
 * (global, except-Moscow, per-country such as France/Netherlands/Germany, and custom auto-select groups).
 * Excluded servers are stored by canonical normalized name so exclusions survive subscription refreshes.
 */
@Composable
fun NonMoscowExclusionsSheet(
    servers: List<ServerNode>,
    excludedNames: Set<String>,
    onToggleExcluded: (normalizedName: String) -> Unit,
    onClearAll: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var searchQuery by remember { mutableStateOf("") }

    // All available servers (including bundled/preset & any country), distinct by normalizedName
    val eligibleServers = remember(servers) {
        servers.distinctBy { it.normalizedName }
    }
    val eligibleNormalized = remember(eligibleServers) {
        eligibleServers.map { it.normalizedName }.toSet()
    }
    val staleExcludedNames = remember(excludedNames, eligibleNormalized) {
        excludedNames.filter { it !in eligibleNormalized }.sorted()
    }
    val filteredServers = remember(eligibleServers, searchQuery) {
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) eligibleServers
        else eligibleServers.filter {
            it.name.lowercase().contains(q) ||
                it.countryCode.lowercase().contains(q) ||
                it.protocolBadge.lowercase().contains(q)
        }
    }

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
                .imePadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Block,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(24.dp)
                    )
                    Column {
                        Text(
                            text = "Исключения для автовыбора",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Отмеченные серверы не выбираются ни в общем, ни в автовыборе по странам",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                if (excludedNames.isNotEmpty()) {
                    TextButton(
                        onClick = onClearAll,
                        modifier = Modifier.testTag("exclusions_clear_all_button")
                    ) {
                        Text("Сбросить")
                    }
                }
            }

            if (eligibleServers.isNotEmpty()) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("Поиск по названию или стране…") },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Rounded.Search,
                            contentDescription = "Поиск"
                        )
                    },
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "Очистить"
                                )
                            }
                        }
                    },
                    singleLine = true,
                    shape = WaveOrganicShapes.OrganicPill,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("exclusions_search_input")
                )
            }

            if (eligibleServers.isEmpty() && staleExcludedNames.isEmpty()) {
                Surface(
                    shape = WaveOrganicShapes.ExpressiveCard,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Нет доступных серверов. Добавьте подписку на вкладке «Серверы».",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 380.dp)
                        .testTag("exclusions_server_list"),
                    contentPadding = PaddingValues(vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(
                        items = filteredServers,
                        key = { "excl_${it.normalizedName}" }
                    ) { server ->
                        val isExcluded = server.normalizedName in excludedNames
                        val pingLabel = server.latencyMs?.takeIf { it > 0L }?.let { " • $it мс" }.orEmpty()
                        val countryLabel = server.countryCode.takeIf { it.isNotBlank() && it != "UN" }
                            ?.let { " • $it" }.orEmpty()
                        SelectableServerRow(
                            flagEmoji = server.flagEmoji,
                            title = server.name,
                            subtitle = "${server.protocolBadge}$countryLabel$pingLabel",
                            checked = isExcluded,
                            isDangerHighlight = true,
                            testTag = "exclude_server_${server.id}",
                            onClick = { onToggleExcluded(server.normalizedName) }
                        )
                    }

                    if (searchQuery.isBlank() && staleExcludedNames.isNotEmpty()) {
                        items(
                            items = staleExcludedNames,
                            key = { "stale_$it" }
                        ) { staleName ->
                            SelectableServerRow(
                                flagEmoji = "🚫",
                                title = staleName,
                                subtitle = "Сейчас нет в списке (сохранено по имени)",
                                checked = true,
                                isDangerHighlight = true,
                                testTag = "exclude_stale_$staleName",
                                onClick = { onToggleExcluded(staleName) }
                            )
                        }
                    }
                }
            }

            Button(
                onClick = onDismiss,
                shape = WaveOrganicShapes.OrganicPill,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("exclusions_done_button")
            ) {
                Text(
                    text = if (excludedNames.isEmpty()) "Готово" else "Готово (исключено: ${excludedNames.size})",
                    style = MaterialTheme.typography.labelLarge
                )
            }
        }
    }
}

/**
 * Bottom sheet for creating or editing a custom user-defined Auto-Select preset:
 * lets the user type a custom name and multi-select servers that belong to this auto-select pool.
 */
@Composable
fun CustomAutoSelectEditorSheet(
    existingGroup: CustomAutoSelectGroup?,
    servers: List<ServerNode>,
    onSave: (id: String?, name: String, selectedNormalizedNames: Set<String>) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var nameInput by remember(existingGroup?.id) {
        mutableStateOf(existingGroup?.name.orEmpty())
    }
    var selectedNames by remember(existingGroup?.id) {
        mutableStateOf(
            existingGroup?.serverNames
                ?.map { ServerNode.normalizeName(it) }
                ?.filter { it.isNotBlank() }
                ?.toSet()
                ?: emptySet()
        )
    }
    var searchQuery by remember { mutableStateOf("") }

    val uniqueServers = remember(servers) {
        servers.distinctBy { it.normalizedName }
    }
    val filteredServers = remember(uniqueServers, searchQuery) {
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) uniqueServers
        else uniqueServers.filter {
            it.name.lowercase().contains(q) || it.countryCode.lowercase().contains(q)
        }
    }

    val canSave = nameInput.trim().isNotEmpty() && selectedNames.isNotEmpty()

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
                .imePadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Tune,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(24.dp)
                )
                Column {
                    Text(
                        text = if (existingGroup == null) "Создать автовыбор" else "Изменить автовыбор",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Укажите название и выберите серверы для автовыбора",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            OutlinedTextField(
                value = nameInput,
                onValueChange = { nameInput = it },
                label = { Text("Название автовыбора") },
                placeholder = { Text("Например: Игры или Быстрая Европа") },
                singleLine = true,
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("custom_auto_name_input")
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Серверы (выбрано: ${selectedNames.size})",
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface
                )
                if (selectedNames.isNotEmpty()) {
                    TextButton(
                        onClick = { selectedNames = emptySet() },
                        modifier = Modifier.testTag("custom_auto_clear_selection")
                    ) {
                        Text("Снять выбор")
                    }
                }
            }

            if (uniqueServers.isNotEmpty()) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("Поиск сервера…") },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Rounded.Search,
                            contentDescription = "Поиск"
                        )
                    },
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "Очистить"
                                )
                            }
                        }
                    },
                    singleLine = true,
                    shape = WaveOrganicShapes.OrganicPill,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("custom_auto_search_input")
                )
            }

            if (uniqueServers.isEmpty()) {
                Surface(
                    shape = WaveOrganicShapes.ExpressiveCard,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Нет доступных серверов. Добавьте подписку на вкладке «Серверы».",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp)
                        .testTag("custom_auto_server_list"),
                    contentPadding = PaddingValues(vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(
                        items = filteredServers,
                        key = { "custom_pick_${it.normalizedName}" }
                    ) { server ->
                        val isSelected = server.normalizedName in selectedNames
                        SelectableServerRow(
                            flagEmoji = server.flagEmoji,
                            title = server.name,
                            subtitle = server.protocolBadge,
                            checked = isSelected,
                            isDangerHighlight = false,
                            testTag = "custom_auto_server_${server.id}",
                            onClick = {
                                selectedNames = if (isSelected) {
                                    selectedNames - server.normalizedName
                                } else {
                                    selectedNames + server.normalizedName
                                }
                            }
                        )
                    }
                }
            }

            Button(
                onClick = {
                    if (canSave) {
                        onSave(existingGroup?.id, nameInput.trim(), selectedNames)
                        onDismiss()
                    }
                },
                enabled = canSave,
                shape = WaveOrganicShapes.OrganicPill,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("custom_auto_save_button")
            ) {
                Text(
                    text = if (existingGroup == null) "Создать автовыбор" else "Сохранить изменения",
                    style = MaterialTheme.typography.labelLarge
                )
            }
        }
    }
}

@Composable
private fun SelectableServerRow(
    flagEmoji: String,
    title: String,
    subtitle: String,
    checked: Boolean,
    isDangerHighlight: Boolean,
    testTag: String,
    onClick: () -> Unit
) {
    val bgColor = when {
        checked && isDangerHighlight -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f)
        checked -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.62f)
        else -> MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.85f)
    }
    val borderColor = when {
        checked && isDangerHighlight -> MaterialTheme.colorScheme.error.copy(alpha = 0.7f)
        checked -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
    }

    Surface(
        shape = WaveOrganicShapes.ExpressiveCard,
        color = bgColor,
        modifier = Modifier
            .fillMaxWidth()
            .border(
                width = if (checked) 1.5.dp else 1.dp,
                color = borderColor,
                shape = WaveOrganicShapes.ExpressiveCard
            )
            .clip(WaveOrganicShapes.ExpressiveCard)
            .testTag(testTag)
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(WaveOrganicShapes.Squircle)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                contentAlignment = Alignment.Center
            ) {
                Text(text = flagEmoji, style = MaterialTheme.typography.titleMedium)
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                com.wavevpn.app.ui.components.AutoFitServerNameText(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxFontSize = 14.sp,
                    minFontSize = 12.sp,
                    maxExpandedLines = 3
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Checkbox(
                checked = checked,
                onCheckedChange = { onClick() }
            )
        }
    }
}
