<p align="center">
  <img src=".github/assets/logo.png" width="104" alt="Northwake">
</p>

<h1 align="center">Northwake для Android и Android TV</h1>
<p align="center">
  <a href="README.md">English</a> ·
  <a href="https://github.com/eg5or/northwake-macos">Mac</a> ·
  <a href="https://github.com/eg5or/northwake-ios">iPhone и iPad</a> ·
  <a href="https://github.com/eg5or/northwake-android/actions/workflows/ci.yml">Сборки</a>
</p>

**Предварительная версия 0.1.0** для смартфонов, планшетов и телевизоров с Android 7.0 и новее. Независимый форк [Veil для Android](https://github.com/The-Veil-Foundation/veil-android/tree/ce04cee) 0.5.2. Для подключения нужна своя подписка или конфигурация сервера.

## Что изменено

- **Восстановление соединения.** Если сеть пропала и вернулась с прежним DNS, поменялись адреса или маршруты либо завершился вход в публичную сеть Wi-Fi, Northwake передаёт событие работающему ядру. Повторные уведомления и запоздалые события от старой сети отбрасываются. Приложение использует события Android без регулярных запросов на сторонние сайты и без перезапуска VPN-клиента.
- **Установка рядом с Veil.** Собственный пакет, адреса сопряжения, оформление плитки и значок телевизора. Данные установленного Veil остаются в его хранилище.
- **Обновление вручную.** Удалены обращения к сервису обновлений Veil и разрешение устанавливать APK. В разделе «О приложении» доступны исходники обоих проектов.

[Логика восстановления](composeApp/src/commonMain/kotlin/dev/local/veil/core/LinkRefresh.kt) покрыта [тестами](composeApp/src/commonTest/kotlin/dev/local/veil/core/LinkRefreshTest.kt). Переключение между Wi-Fi и мобильной сетью, пробуждение и управление с пульта ещё предстоит проверить на физических устройствах.

## Как подключиться

1. Нажмите «Добавить». Вставьте полную ссылку подписки, импортируйте конфигурацию или отсканируйте QR-код. Храните ссылку подписки как пароль.
2. Выберите сервер и разрешите создание VPN в системном окне Android. В настройках маршрутизации можно выбрать приложения, которые будут использовать туннель.
3. На Android TV выберите «Принять с телефона». Используйте телефон в той же доверенной локальной сети. Передача происходит по HTTP, поэтому для неё не подходит общедоступный Wi-Fi.

Исходный клиент поддерживает VLESS с WebSocket и XHTTP, VMess, Trojan, Shadowsocks, Hysteria2, TUIC, AnyTLS, WireGuard, SOCKS и HTTP. Работа конкретного профиля зависит от сервера и версии ядра.

## Сборка

Для тестов нужен JDK 21. Для APK дополнительно нужны Android SDK 36 и совместимые инструменты сборки. Целевые архитектуры — ARM64, ARMv7 и x86_64.

```sh
git clone https://github.com/eg5or/northwake-android.git
cd northwake-android
./gradlew --no-configuration-cache :composeApp:desktopTest
./gradlew --no-configuration-cache :composeApp:assembleDebug
```

Отладочный APK появится в `composeApp/build/outputs/apk/debug/`. Идентификатор приложения — `io.github.eg5or.northwake.android.debug`. Такие сборки подписываются отладочным ключом. Установка тестовой версии поверх сборки с другим ключом невозможна.

Во время сборки [скрипт](Scripts/fetch-veil-core.sh) скачивает [veil-core 0.2.8](https://github.com/The-Veil-Foundation/veil-core/releases/tag/v0.2.8) и проверяет SHA-256 архива. Подробности подписи и разделения APK по архитектурам есть в [английской инструкции](README.md#build-and-test).

## Лицензия

Изменения внесены участниками Northwake 27 декабря 2026 года. Авторские права исходного проекта принадлежат участникам Veil. Условия распространения — [GNU AGPL v3](LICENSE). См. [историю изменений](CHANGELOG.md). Для [ядра на Rust](https://github.com/The-Veil-Foundation/veil-core/tree/v0.2.8) и зависимостей действуют их собственные лицензии.
