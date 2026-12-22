# Wyre для Windows (Electron)

Оболочка грузит интерфейс с сервера Wyre (`serverUrl` из `%APPDATA%\Wyre\config.json`, настраивается в окне «Настройки»). Вся логика мессенджера — на сервере; здесь окно, трей, автозапуск, разрешения звонков, уведомления, Remote Control (nut.js) и автообновление.

## Сборка

Требуется Node 22 и уже выполненный `npm install` в этом каталоге.

```bat
cd D:\wyre\desktop
npm run dist
```

Результат в `dist-app\`: `Wyre-Setup-<version>.exe`, `latest.yml`, `.blockmap`, `win-unpacked\`.
Из корня `D:\wyre` то же самое: `npm run desktop:dist`.

## Версия и автообновление

- Версия задаётся вручную в `desktop\package.json` (`version`) — поднимите её перед выпуском (например `1.0.0` → `1.0.1`).
- `electron-builder.config.js` содержит `publish: [{ provider: "generic", url: "https://192.168.1.7:3000/updates/windows/" }]`. URL вшивается в `resources\app-update.yml` при сборке; переопределяется переменной окружения `WYRE_UPDATE_URL` (со слешем в конце).
- Установщик не подписан сертификатом: Windows SmartScreen покажет предупреждение «Неизвестный издатель» — это ожидаемо.
- Приложение проверяет обновления после готовности окна и раз в 4 часа (`electron-updater`). Скачав обновление, показывает диалог «Перезапустить сейчас? / Позже»; при согласии — `quitAndInstall()`. Ошибки проверки/скачивания пишутся в лог (`%APPDATA%\Wyre\logs`) и не мешают работе.
- Скачивание идёт через стандартный сетевой стек Electron, поэтому действует та же политика сертификатов: самоподписанный сертификат принимается только для хоста из `serverUrl` (галочка «Доверять самоподписанному сертификату»). Доверие другим хостам не расширяется.

## Публикация обновления

```bat
D:\wyre\scripts\release-desktop.cmd
```

Скрипт собирает установщик (`npm run dist`) и копирует `Wyre-Setup-<version>.exe`, `.blockmap` и `latest.yml` в `%UPDATES_DIR%\windows\` (по умолчанию `D:\wyre\updates\windows`). Сервер раздаёт этот каталог без авторизации по `/updates/...` (каталог задаётся `UPDATES_DIR` в `.env` сервера).

## Безопасность

- `contextIsolation: true`, `nodeIntegration: false`, `webSecurity: true`.
- В окне открывается только origin сервера Wyre (и цепочка редиректов Yandex OAuth); остальные ссылки уходят в системный браузер.
- Мост `window.wyreDesktop` выдаётся только страницам сервера Wyre и локальным `splash.html`/`settings.html`.
- Разрешения (камера, микрофон, уведомления, захват экрана) — только для origin сервера.
- Самоподписанный сертификат: доверие только ошибке `ERR_CERT_AUTHORITY_INVALID` для хоста из `serverUrl` (упростить после перехода на настоящий домен).
