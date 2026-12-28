# WaveVPN — Android VPN Client (Material 3 Expressive)

WaveVPN — современное Android-приложение VPN-клиента на **Kotlin + Jetpack Compose + Material 3 Expressive** (`androidx.compose.material3:1.4.0`, `MotionScheme.expressive()`) с поддержкой подписок Xray/Clash/Base64, умным автовыбором Франции, раздельным туннелированием и проверкой внешнего IP.

## Основные возможности

- **Material 3 Expressive «Wave» дизайн**:
  - Живые волновые анимации кнопки подключения на `Canvas` (`Path` + `cubicTo`, `rememberInfiniteTransition`, пружинные `spring` переходы, custom ripple-free indication).
  - 4 состояния волн: спокойные idle-волны, ускоряющиеся расходящиеся круги при подключении (`primary → tertiary`), мягкое дыхание при активном туннеле, плавное схлопывание при отключении.
  - Плавающая нижняя навигация (`OrganicBottomBar`) с органическими формами (`RoundedPolygon` Squircle), анимированной волнистой иконкой «Серверы» и вращающейся шестерёнкой «Настройки».
- **Подписки и протоколы**:
  - Поддержка **VLESS (XTLS-Reality)**, **VMess**, **Trojan**, **Shadowsocks (SIP002 & Legacy)** и **Hysteria2 (`hysteria2://` / `hy2://`)**.
  - Парсинг форматов: **Base64-список URI**, **Xray JSON (`outbounds`)**, **Clash YAML (`proxies:`)**.
  - Парсинг HTTP-заголовков `Subscription-Userinfo` (трафик, дата истечения) и `Profile-Title`.
  - Фоновое автообновление через **WorkManager** (по умолчанию каждые 12ч, настраивается) + обновление свайпом вниз.
- **Автовыбор серверов (2 режима)**:
  - **🇫🇷 Авто-Франция** (всегда первый в списке): фильтрация FR-узлов по флагу, городам и доменам, параллельный замер задержки и автоматический выбор самого быстрого французского сервера.
  - **⚡ Авто-выбор (все серверы)**: замер задержки всех узлов + фоновое автопереключение при обрыве (failover).
- **Раздельное туннелирование (Split Tunneling)**:
  - 3 режима: все приложения, только выбранные (`addAllowedApplication`), все кроме выбранных (`addDisallowedApplication`).
  - Список приложений с реальными иконками из `PackageManager`, поиск, фильтр системных приложений, сохранение в **DataStore** и мгновенное применение при переподключении.
- **Определитель IP («Мой IP-адрес»)**:
  - Реальный запрос к `https://ipinfo.io/json` (с резервом `https://ifconfig.co/json`): IP, страна с флагом, город, провайдер/хостинг (ISP/ASN), часовой пояс, тип подключения и копирование IP.

## Архитектура

```
com.wavevpn.app/
 ├─ data/         # Room DB (WaveDatabase), DataStore (SettingsDataStore), Repositories, WorkManager
 ├─ domain/       # Модели, SubscriptionParser, CountryDetector, AutoSelectServerUseCase
 ├─ vpn/          # WaveVpnService, XrayCoreWrapper, XrayConfigGenerator, TunnelManager, WaveBootReceiver
 ├─ ui/
 │   ├─ theme/    # WaveVpnTheme (MaterialExpressiveTheme + MotionScheme.expressive + RoundedPolygon)
 │   ├─ components/ # WaveConnectButton, WaveBackground, OrganicBottomBar
 │   ├─ screens/  # Home, Servers, Settings, SplitTunnel, MyIp
 │   └─ navigation/ # Type-safe Navigation Compose (@Serializable)
 └─ di/           # Hilt WaveVpnModule
```

## Сборка проекта

### Требования
- Android Studio Ladybug / Narwhal+ (JDK 11+)
- Android SDK 36 (`minSdk 24`)

### Команды сборки и тестов
```bash
# Сборка Debug APK
./gradlew :app:assembleDebug

# Запуск Unit-тестов (парсер подписок + автовыбор Франции и failover)
./gradlew :app:testDebugUnitTest
```

### Нативное VPN-ядро (`libXray` + `hev-socks5-tunnel`)
В проект уже встроены нативные зависимости через Maven Central (`gradle/libs.versions.toml`):
- `io.github.toolshubofficial:libxray:26.6.27` — нативное ядро Xray-core (VLESS Reality, VMess, Trojan, Shadowsocks, Hysteria2) с `DialerController.protectFd(...)`.
- `com.zaneschepke:hevtunnel:1.0.1` — `hev-socks5-tunnel` (`TProxyService`) для проброса TUN-дескриптора Android в локальный SOCKS5-прокси `127.0.0.1:10808`.

Если вы хотите собрать собственный `app/libs/libXray.aar` из исходников [XTLS/libXray](https://github.com/XTLS/libXray):
1. Установите Go 1.22+, Android NDK и `gomobile`:
   ```bash
   go install golang.org/x/mobile/cmd/gomobile@latest
   gomobile init
   ```
2. Клонируйте `XTLS/libXray` и соберите Android AAR:
   ```bash
   git clone https://github.com/XTLS/libXray.git && cd libXray
   gomobile bind -target=android -androidapi=24 -ldflags="-s -w" -o libXray.aar .
   ```
3. Поместите `libXray.aar` в `app/libs/libXray.aar` (убрав при необходимости `implementation(libs.libxray)` из `app/build.gradle.kts`, чтобы избежать дублирования классов) и выполните `./gradlew :app:assembleDebug`.

### Диагностика подписок (`SUBPARSE`)
При обновлении или добавлении ссылки подписки (`User-Agent: v2rayNG/1.9.16`) приложение пишет подробные логи с тегом `SUBPARSE` в Logcat (`finalUrl`, HTTP-код, `Content-Type`, длина тела, предпросмотр декодированного текста и количество распознанных серверов). Если сервер возвращает HTML-лендинг или редирект вместо подписки, ошибка с итоговым URL и фрагментом ответа выводится прямо на экране «Серверы» с кнопкой **«Повторить»**.
