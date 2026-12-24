# TG WS Proxy для Android

Локальный MTProto-прокси для Telegram на телефоне. Ядро — код из
[Flowseal/tg-ws-proxy](https://github.com/Flowseal/tg-ws-proxy) (MIT, v1.12.0, см. LICENSE-tg-ws-proxy).

## Как получить APK
1. Создайте репозиторий на GitHub и загрузите в него содержимое этой папки,
   включая скрытую папку `.github`.
2. Вкладка **Actions** → **Build APK** (запускается сама после загрузки).
3. Скачайте артефакт **TgWsProxy-apk**, распакуйте и установите APK (Android 8+).

Сборка отладочная: у каждого запуска свой ключ подписи, поэтому перед установкой
новой сборки старую нужно удалить.

## Использование
Включите прокси, нажмите «Подключить Telegram», подтвердите в Telegram.
В настройках разрешите работу без ограничений батареи.

## Обновления
Приложение проверяет релизы Flowseal/tg-ws-proxy при открытии и в фоне, скачивает
только папку `proxy/` и запускает новую версию при следующем старте прокси.
Если она не запускается, происходит откат. Новые зависимости и изменения интерфейса
требуют пересборки APK.

Обновления — это чужой код, который выполняется без проверки подписи. Отключаются
в настройках. Такое приложение не подойдёт для Google Play.

## Вкладка Zapret (2.0)
Локальный VpnService + [ByeDPI](https://github.com/hufrea/byedpi) + [hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel),
списки доменов из [Flowseal/zapret-discord-youtube](https://github.com/Flowseal/zapret-discord-youtube).
Нативная часть собирается скриптом `native.sh`.

- Обновление приложения: выпускайте релизы с тегами `v2.1`, `v2.2`…
- Чтобы обновления ставились поверх: создайте ключ
  `keytool -genkeypair -keystore app.jks -alias app -keyalg RSA -validity 9999`
  и добавьте в Secrets репозитория `KEYSTORE_B64` (`base64 -w0 app.jks`) и `KEYSTORE_PASSWORD`.
  Сам файл ключа в репозиторий не загружайте.

## 3.0
Разработчик: Иванов Кирилл. Движок (`app/src/main/cpp/byedpi`, доработанный ByeDPI) и стратегии взяты из
[LimeFlow](https://github.com/Ramixy/LimeFlow), GPL-3.0; поэтому проект распространяется на условиях GPL-3.0 (`LICENSE`).
