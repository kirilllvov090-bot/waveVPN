package com.wavevpn.app.widget

import com.wavevpn.app.domain.model.AppSettings
import com.wavevpn.app.domain.model.AutoSelectCountries
import com.wavevpn.app.domain.model.ConnectionState
import com.wavevpn.app.domain.model.SelectionMode
import com.wavevpn.app.domain.model.ServerNode
import com.wavevpn.app.domain.model.ThemeMode

enum class WaveWidgetStatusKind {
    CONNECTED,
    CONNECTING,
    DISCONNECTING,
    DISCONNECTED,
    ERROR
}

enum class WaveWidgetStyle(
    val id: String,
    val title: String,
    val sizeLabel: String,
    val description: String
) {
    MINI(
        id = "mini",
        title = "Волна • Мини",
        sizeLabel = "1×1",
        description = "Минималистичная кнопка 1×1 с волнами — просто включить и выключить VPN в одно нажатие"
    ),
    ORB(
        id = "orb",
        title = "Волна • Кнопка",
        sizeLabel = "2×2",
        description = "Компактная сфера с волнами и текущим сервером — одно нажатие включает или выключает VPN"
    ),
    PILL(
        id = "pill",
        title = "Волна • Панель",
        sizeLabel = "4×1",
        description = "Тонкая Material 3 пилюля с волнами: сервер, статус и мгновенный переключатель"
    ),
    CARD(
        id = "card",
        title = "Волна • Карточка",
        sizeLabel = "4×2",
        description = "Выразительная карточка со статусом, протоколом, пингом, сменой узла и кнопкой с волнами"
    ),
    QUICK_MODES(
        id = "quick_modes",
        title = "Волна • Быстрые режимы",
        sizeLabel = "4×2",
        description = "Переключение VPN и быстрый выбор автоподбора (Быстрый, FR, NL, DE) прямо с экрана"
    ),
    MONITOR(
        id = "monitor",
        title = "Волна • Монитор",
        sizeLabel = "4×3",
        description = "Просторный Material 3 виджет с живой скоростью, трафиком, сервером и волновым ореолом"
    )
}

data class WaveWidgetSnapshot(
    val statusKind: WaveWidgetStatusKind,
    val statusLabel: String,
    val serverName: String,
    val serverFlag: String,
    val subtitle: String,
    val protocolBadge: String,
    val pingText: String,
    val modeLabel: String,
    val downloadSpeedText: String,
    val uploadSpeedText: String,
    val totalRxText: String,
    val totalTxText: String,
    val selectionMode: SelectionMode,
    val autoCountryCode: String?,
    val themeMode: ThemeMode,
    val totalServers: Int,
    val favoriteCount: Int
) {
    val isActive: Boolean
        get() = statusKind == WaveWidgetStatusKind.CONNECTED || statusKind == WaveWidgetStatusKind.CONNECTING
}

object WaveWidgetStateResolver {

    fun resolve(
        connectionState: ConnectionState,
        settings: AppSettings,
        allServers: List<ServerNode>
    ): WaveWidgetSnapshot {
        val excluded = settings.nonMoscowExcludedServerNames
        val eligibleServers = allServers.filterNot { it.normalizedName in excluded }
        val favoriteCount = allServers.count { it.isFavorite }

        val statusKind = when (connectionState) {
            is ConnectionState.Connected -> WaveWidgetStatusKind.CONNECTED
            is ConnectionState.Connecting -> WaveWidgetStatusKind.CONNECTING
            is ConnectionState.Disconnecting -> WaveWidgetStatusKind.DISCONNECTING
            is ConnectionState.Disconnected -> WaveWidgetStatusKind.DISCONNECTED
            is ConnectionState.Error -> WaveWidgetStatusKind.ERROR
        }

        val statusLabel = when (connectionState) {
            is ConnectionState.Connected -> "Подключено"
            is ConnectionState.Connecting -> "Подключение…"
            is ConnectionState.Disconnecting -> "Отключение…"
            is ConnectionState.Disconnected -> "Отключено"
            is ConnectionState.Error -> "Ошибка"
        }

        val connected = connectionState as? ConnectionState.Connected
        val connecting = connectionState as? ConnectionState.Connecting

        val serverFlag: String
        val serverName: String
        val subtitle: String
        val protocolBadge: String
        val pingMs: Long?
        val modeLabel: String = resolveModeLabel(settings)

        when {
            connected != null -> {
                serverFlag = connected.server.flagEmoji.ifBlank { "\uD83C\uDF0A" }
                serverName = connected.server.name
                protocolBadge = connected.server.protocolBadge
                pingMs = connected.server.latencyMs?.takeIf { it > 0L }
                val pingSuffix = pingMs?.let { " • $it мс" }.orEmpty()
                subtitle = "$protocolBadge$pingSuffix"
            }

            connecting != null -> {
                val target = connecting.targetServer
                serverFlag = target?.flagEmoji?.ifBlank { "\uD83C\uDF0A" } ?: "\uD83C\uDF0A"
                serverName = target?.name ?: modeLabel
                protocolBadge = target?.protocolBadge ?: "Подбор…"
                pingMs = target?.latencyMs?.takeIf { it > 0L }
                subtitle = connecting.statusHint
            }

            else -> {
                val preview = resolveSelectedPreview(settings, allServers, eligibleServers)
                serverFlag = preview.flag
                serverName = preview.title
                protocolBadge = preview.protocolBadge
                pingMs = preview.pingMs
                subtitle = if (connectionState is ConnectionState.Error) {
                    connectionState.message.take(44)
                } else {
                    preview.subtitle
                }
            }
        }

        val pingText = pingMs?.let { "$it мс" }.orEmpty()
        val downSpeed = connected?.let { formatBytesPerSec(it.downloadSpeedBps) } ?: "0 Б/с"
        val upSpeed = connected?.let { formatBytesPerSec(it.uploadSpeedBps) } ?: "0 Б/с"
        val rxTotal = connected?.let { formatBytes(it.totalRxBytes) } ?: "0 Б"
        val txTotal = connected?.let { formatBytes(it.totalTxBytes) } ?: "0 Б"

        return WaveWidgetSnapshot(
            statusKind = statusKind,
            statusLabel = statusLabel,
            serverName = serverName,
            serverFlag = serverFlag,
            subtitle = subtitle,
            protocolBadge = protocolBadge,
            pingText = pingText,
            modeLabel = modeLabel,
            downloadSpeedText = downSpeed,
            uploadSpeedText = upSpeed,
            totalRxText = rxTotal,
            totalTxText = txTotal,
            selectionMode = settings.selectionMode,
            autoCountryCode = settings.autoCountryCode,
            themeMode = settings.themeMode,
            totalServers = allServers.size,
            favoriteCount = favoriteCount
        )
    }

    private data class SelectedPreview(
        val flag: String,
        val title: String,
        val subtitle: String,
        val protocolBadge: String,
        val pingMs: Long?
    )

    private fun resolveSelectedPreview(
        settings: AppSettings,
        allServers: List<ServerNode>,
        eligibleServers: List<ServerNode>
    ): SelectedPreview {
        return when (settings.selectionMode) {
            SelectionMode.MANUAL -> {
                val manual = allServers.firstOrNull { it.id == settings.selectedServerId }
                if (manual != null) {
                    val ping = manual.latencyMs?.takeIf { it > 0L }
                    val pingPart = ping?.let { " • $it мс" }.orEmpty()
                    SelectedPreview(
                        flag = manual.flagEmoji.ifBlank { "\uD83C\uDF10" },
                        title = manual.name,
                        subtitle = "Выбран • ${manual.protocolBadge}$pingPart",
                        protocolBadge = manual.protocolBadge,
                        pingMs = ping
                    )
                } else {
                    SelectedPreview(
                        flag = "\uD83C\uDF10",
                        title = "Выберите сервер",
                        subtitle = if (allServers.isEmpty()) "Добавьте подписку" else "Нажмите для подключения",
                        protocolBadge = "Вручную",
                        pingMs = null
                    )
                }
            }

            SelectionMode.AUTO_FRANCE -> {
                val best = eligibleServers
                    .filter { it.isFrance }
                    .sortedWith(compareBy<ServerNode> { !(it.latencyMs != null && it.latencyMs > 0L) }.thenBy { it.latencyMs ?: Long.MAX_VALUE })
                    .firstOrNull()
                SelectedPreview(
                    flag = "\uD83C\uDDEB\uD83C\uDDF7",
                    title = "Авто-Франция",
                    subtitle = best?.let { "Узел: ${it.name}" } ?: "Нажмите для автоподбора",
                    protocolBadge = best?.protocolBadge ?: "Авто",
                    pingMs = best?.latencyMs?.takeIf { it > 0L }
                )
            }

            SelectionMode.AUTO_COUNTRY -> {
                val spec = AutoSelectCountries.findByCode(settings.autoCountryCode)
                val code = spec?.countryCode ?: settings.autoCountryCode.orEmpty()
                val best = eligibleServers
                    .filter { it.countryCode.equals(code, ignoreCase = true) }
                    .sortedWith(compareBy<ServerNode> { !(it.latencyMs != null && it.latencyMs > 0L) }.thenBy { it.latencyMs ?: Long.MAX_VALUE })
                    .firstOrNull()
                SelectedPreview(
                    flag = spec?.flagEmoji ?: "\uD83C\uDF0D",
                    title = spec?.let { "Авто-${it.displayName}" } ?: "Авто-выбор",
                    subtitle = best?.let { "Узел: ${it.name}" } ?: "Нажмите для автоподбора",
                    protocolBadge = best?.protocolBadge ?: "Авто",
                    pingMs = best?.latencyMs?.takeIf { it > 0L }
                )
            }

            SelectionMode.AUTO_CUSTOM -> {
                val group = settings.customAutoSelectGroups.firstOrNull { it.id == settings.selectedCustomAutoId }
                val allowedNames = group?.serverNames?.map { ServerNode.normalizeName(it) }?.toSet().orEmpty()
                val best = eligibleServers
                    .filter { it.normalizedName in allowedNames }
                    .sortedWith(compareBy<ServerNode> { !(it.latencyMs != null && it.latencyMs > 0L) }.thenBy { it.latencyMs ?: Long.MAX_VALUE })
                    .firstOrNull()
                SelectedPreview(
                    flag = best?.flagEmoji?.ifBlank { "\uD83C\uDFAF" } ?: "\uD83C\uDFAF",
                    title = group?.name?.ifBlank { "Свой автовыбор" } ?: "Свой автовыбор",
                    subtitle = best?.let { "Топ: ${it.name}" } ?: "Свой список автоподбора",
                    protocolBadge = best?.protocolBadge ?: "Авто",
                    pingMs = best?.latencyMs?.takeIf { it > 0L }
                )
            }

            SelectionMode.AUTO_EXCEPT_MOSCOW,
            SelectionMode.AUTO_GLOBAL -> {
                val best = eligibleServers
                    .filterNot { it.isMoscow }
                    .sortedWith(compareBy<ServerNode> { !(it.latencyMs != null && it.latencyMs > 0L) }.thenBy { it.latencyMs ?: Long.MAX_VALUE })
                    .firstOrNull()
                SelectedPreview(
                    flag = best?.flagEmoji?.ifBlank { "⚡" } ?: "⚡",
                    title = "Самый быстрый",
                    subtitle = best?.let { "Топ: ${it.name}" } ?: "Автовыбор (кроме Москвы)",
                    protocolBadge = best?.protocolBadge ?: "Авто",
                    pingMs = best?.latencyMs?.takeIf { it > 0L }
                )
            }
        }
    }

    private fun resolveModeLabel(settings: AppSettings): String = when (settings.selectionMode) {
        SelectionMode.AUTO_FRANCE -> "Авто-Франция"
        SelectionMode.AUTO_COUNTRY -> {
            val spec = AutoSelectCountries.findByCode(settings.autoCountryCode)
            spec?.let { "Авто-${it.displayName}" } ?: "Авто-страна"
        }
        SelectionMode.AUTO_EXCEPT_MOSCOW,
        SelectionMode.AUTO_GLOBAL -> "Самый быстрый"
        SelectionMode.AUTO_CUSTOM -> {
            settings.customAutoSelectGroups
                .firstOrNull { it.id == settings.selectedCustomAutoId }
                ?.name?.takeIf { it.isNotBlank() } ?: "Свой автовыбор"
        }
        SelectionMode.MANUAL -> "Вручную"
    }

    private fun formatBytesPerSec(bps: Long): String = when {
        bps >= 1_048_576L -> "%.1f МБ/с".format(bps / 1_048_576.0)
        bps >= 1_024L -> "%.0f КБ/с".format(bps / 1_024.0)
        else -> "$bps Б/с"
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1_073_741_824L -> "%.2f ГБ".format(bytes / 1_073_741_824.0)
        bytes >= 1_048_576L -> "%.1f МБ".format(bytes / 1_048_576.0)
        bytes >= 1_024L -> "%.0f КБ".format(bytes / 1_024.0)
        else -> "$bytes Б"
    }
}
