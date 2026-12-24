# Wyre для Android

Нативная оболочка (WebView) над веб-приложением Wyre — аналог Windows-приложения
из `desktop/`. Весь интерфейс, чаты, звонки и вложения работают на сайте Wyre;
приложение добавляет установку на телефон, разрешения камеры/микрофона, выбор
файлов, фоновые push (FCM), нативный замок и самообновление APK.

## Что внутри

- Приложение работает только с сервером `https://wyre.us.ci` (адрес сервера
  и обновлений зашит в оболочке). В настройках остаётся биометрический замок.
- Звонки: системные разрешения камеры и микрофона выдаются при запуске,
  WebView отдаёт их сайту по запросу (`onPermissionRequest`).
  Демонстрация экрана (`getDisplayMedia`) в WebView недоступна — интерфейс
  скрывает кнопку сам (feature-detect).
- Вложения: выбор файла через системный пикер (`onShowFileChooser`),
  скачивание — через системный DownloadManager.
- Офлайн: вместо системной ошибки — спокойный экран «Ждём соединение» с
  кнопками «Повторить» и «Настройки подключения».
- Назад: работает как в браузере внутри мессенджера; двойное нажатие — выход.
- Минимальная версия Android 7.0 (API 24), целевая — Android 14 (API 34).
- WebView открывает только origin сервера Wyre; внешние ссылки уходят в
  системный браузер, поэтому мост `window.WyreNative` недоступен сторонним
  страницам. Смешанный контент запрещён, файловый доступ WebView выключен,
  резервное копирование данных приложения отключено, отладка WebView — только
  в debug-сборке.

## Мост и уведомления

- `window.WyreNative` (см. `src/lib/nativeShell.ts` в дизайне):
  `biometricAvailable()`, `authenticate(reason, callbackId)` →
  `window.__wyreNativeResult(id, ok)`, `setPushActionToken(token)`,
  `requestFcmToken()` → `window.__wyreFcmToken(token)`.
- После входа веб-интерфейс запрашивает серверный push-action токен
  (`wyre.createPushActionToken`) и передаёт его оболочке, затем просит FCM-токен
  и регистрирует его (`wyre.registerFcmToken`). При выходе токен отвязывается
  (`wyre.unregisterFcmToken`).
- FCM (data-only, high priority): `type=message` — «Ответить» / «Прочитано»;
  `type=call` — входящий звонок (`CallStyle`, full-screen intent поверх
  блокировки, канал с рингтоном и вибрацией, кнопки «Отклонить» / «Принять»);
  `type=call_cancel` — снятие звона при ответе, отклонении, сбросе или
  таймауте (плюс уведомление о пропущенном). Кнопки работают через
  `/api/push-action/*` с push-action токеном. Повторные пуши одного `callId`
  не дублируются, мёртвые FCM-токены сервер удаляет сам.
- Входящий звонок показывает нативный экран `IncomingCallActivity` поверх
  блокировки; при ответе открывается приложение, которое подключается к
  звонку из `wyre.callState`.
- Активный звонок держит foreground-сервис `CallService`
  (`phoneCall|microphone|camera`), wake lock, Wi-Fi lock и датчик приближения
  для аудиозвонков; WebView не ставится на паузу в фоне.
- Замок приложения Wyre по умолчанию выключен и включается только
  пользователем в настройках (там же выключается); старые установки, где он
  включился сам, сбрасываются один раз при первом запуске новой версии.
- В настройках уведомлений есть экран «Проверка уведомлений»: статусы
  разрешений, кнопки в настройки батареи, автозапуска и полноэкранных
  уведомлений, тестовые сообщение и звонок.
- После перезагрузки телефона `BootReceiver` пересоздаёт каналы и
  перерегистрирует FCM-токен без открытия приложения.
- `?chat=<id>` из уведомления открывает нужный чат после загрузки списка чатов.
- Серверные ключи для FCM: `FIREBASE_PROJECT_ID`, `FIREBASE_CLIENT_EMAIL`,
  `FIREBASE_PRIVATE_KEY` в `.env` сервера; файл `app/google-services.json`
  (в git не хранится) включает плагин Google Services при сборке.

## Подпись

- Ключ: `wyre.keystore` (в git не хранится), алиас `wyre`. Один и тот же ключ
  используется для всех обновлений — APK с другой подписью система не установит
  поверх.
- Пароли и путь к хранилищу лежат в `keystore.properties` (в git не хранится,
  в `.gitignore`). Шаблон — `keystore.properties.template`. Без
  `keystore.properties` release-сборка не подпишется.

## Сборка

Требуется один раз (уже настроено в этом каталоге):

- JDK 17 — `build.cmd` ищет его в `JAVA_HOME`, `C:\Program Files\Microsoft\jdk-17.0.19.10-hotspot`,
  `C:\Program Files\Java\jdk-17*`, `C:\Program Files\Eclipse Adoptium\jdk-17*`,
  `C:\Program Files\Android\Android Studio\jbr`, `android-tools\jdk*`.
  Если JDK нет — установите Microsoft OpenJDK 17 или Eclipse Temurin 17 и
  задайте `JAVA_HOME`.
- Android SDK: `D:\wyre\android-sdk` (cmdline-tools, platform 34,
  build-tools 34.0.0, platform-tools; `local.properties` указывает путь)
- Gradle 8.9: `D:\wyre\android-tools\gradle-8.9`
- dl.google.com из этой сети недоступен, поэтому зависимости качаются с
  зеркала Aliyun (`settings.gradle`), а SDK ставился через
  `android-sdk/mirror-proxy.cjs` с зеркала Tencent.

Пересборка APK:

```bat
cd D:\wyre\mobile-android
build.cmd            # или: npm run android:dist из корня проекта
```

Готовый файл: `dist\Wyre-<versionName>.apk` (имя берётся из `app/build.gradle`).

Иконки пересоздаются командой `npm run icons` (здесь) — генератор растеризует
логотип Wyre без внешних зависимостей.

## Версия и самообновление APK

- Версия задаётся вручную в `app/build.gradle`: `versionCode` (целое, строго
  растёт с каждым выпуском) и `versionName` (например `1.0` → `1.1`).
- При старте и раз в 12 часов приложение запрашивает
  `<serverUrl>/updates/android/latest.json`:
  `{ versionName, versionCode, url, sha256, size, mandatory, notes }`.
  Если `versionCode` больше `BuildConfig.VERSION_CODE`, показывается диалог
  «Обновить» / «Позже» (при `mandatory: true` кнопки «Позже» нет). APK
  скачивается в приватный каталог `files/updates`, проверяется SHA-256 и размер,
  затем открывается системный установщик через FileProvider (нужно разрешение
  «Установка неизвестных приложений» для Wyre).
- Публикация обновления:

```bat
D:\wyre\scripts\release-android.cmd
```

  Скрипт собирает release-APK (`build.cmd`) и через `scripts\release-android.mjs`
  копирует его в `%UPDATES_DIR%\android\Wyre-<versionName>.apk` (по умолчанию
  `D:\wyre\updates\android`), пересчитывает `sha256`/`size` и обновляет
  `latest.json`. Флаги `mandatory` и `notes` для той же версии сохраняются,
  для новой — сбрасываются (правьте `latest.json` вручную при необходимости).
- HTTPS: загрузка манифеста и APK использует системное хранилище доверенных
  сертификатов; самоподписанные сертификаты не принимаются.
