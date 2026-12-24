// Wyre desktop shell for Windows (Electron).
//
// Responsibilities: window + tray, autostart, system notifications support,
// silent offline behaviour (never an error page — a calm splash plus silent
// reconnect), file logging, permissions for calls, OS-level remote control
// input injection and auto-update. All messenger logic stays in the web app
// served by the Wyre server.
const { app, BrowserWindow, Tray, Menu, ipcMain, shell, session, desktopCapturer, screen, dialog } = require('electron');
const path = require('node:path');
const fs = require('node:fs');

const logger = require('./logger');
const osControl = require('./os-control');

let autoUpdater = null;
try {
  ({ autoUpdater } = require('electron-updater'));
} catch (error) {
  logger.warn(`Модуль автообновления недоступен: ${error.message}`);
}

const startedHidden = process.argv.includes('--hidden');
const UPDATE_CHECK_INTERVAL_MS = 4 * 60 * 60 * 1000;
// Yandex ID sign-in/linking is a top-level redirect chain: the window goes to
// oauth.yandex.ru and comes back to the server callback. Those pages never get
// the preload bridge.
const OAUTH_HOSTS = new Set(['oauth.yandex.ru', 'yandex.ru', 'passport.yandex.ru']);
const ALLOWED_PERMISSIONS = ['media', 'notifications', 'fullscreen', 'pointerLock', 'mediaKeySystem', 'clipboard-sanitized-write'];
const TRUSTED_EXTERNAL_PROTOCOLS = new Set(['http:', 'https:', 'mailto:', 'tel:']);
// The single Wyre server origin used for both the app and auto-updates.
const SERVER_URL = 'https://wyre.us.ci';

const DEFAULT_CONFIG = {
  serverUrl: SERVER_URL,
  autostart: false,
  closeToTray: true,
};

let config = { ...DEFAULT_CONFIG };
let mainWindow = null;
let settingsWindow = null;
let tray = null;
let reconnectTimer = null;
let updateTimer = null;
let appOnline = false;

function configPath() {
  return path.join(app.getPath('userData'), 'config.json');
}

function loadConfig() {
  try {
    const saved = JSON.parse(fs.readFileSync(configPath(), 'utf8'));
    config = { ...DEFAULT_CONFIG, ...saved, serverUrl: SERVER_URL };
  } catch {
    config = { ...DEFAULT_CONFIG, serverUrl: SERVER_URL };
  }
}

function saveConfig() {
  fs.mkdirSync(path.dirname(configPath()), { recursive: true });
  fs.writeFileSync(configPath(), JSON.stringify(config, null, 2));
}

function serverOrigin() {
  try {
    return config.serverUrl ? new URL(config.serverUrl).origin : null;
  } catch {
    return null;
  }
}

/** True only for the configured Wyre server origin (scheme + host + port). */
function isServerOrigin(rawUrl) {
  const origin = serverOrigin();
  if (!origin || !rawUrl) return false;
  try {
    return new URL(rawUrl).origin === origin;
  } catch {
    return false;
  }
}

/** Local shell pages (splash/settings) and the Wyre server origin may use the bridge. */
function isBridgeAllowed(rawUrl) {
  if (!rawUrl) return false;
  if (rawUrl.startsWith('file://')) return true;
  return isServerOrigin(rawUrl);
}

function isTrustedSender(event) {
  try {
    const frameUrl = event.senderFrame ? event.senderFrame.url : event.sender.getURL();
    return isBridgeAllowed(frameUrl);
  } catch {
    return false;
  }
}

function isAllowedWindowNavigation(rawUrl) {
  if (isServerOrigin(rawUrl)) return true;
  try {
    const url = new URL(rawUrl);
    return url.protocol === 'https:' && OAUTH_HOSTS.has(url.hostname);
  } catch {
    return false;
  }
}

function openExternalSafely(rawUrl) {
  try {
    const url = new URL(rawUrl);
    if (!TRUSTED_EXTERNAL_PROTOCOLS.has(url.protocol)) return;
    void shell.openExternal(url.toString());
  } catch {
    // Malformed URL: nothing to open.
  }
}

function iconPath() {
  // Packaged builds keep the icon in resources/ (outside app.asar); in dev it
  // sits next to the sources.
  if (app.isPackaged && process.resourcesPath) return path.join(process.resourcesPath, 'icon.png');
  return path.join(__dirname, 'build', 'icon.png');
}

function applyAutostart() {
  try {
    app.setLoginItemSettings({ openAtLogin: Boolean(config.autostart), args: ['--hidden'] });
  } catch (error) {
    logger.warn(`Не удалось изменить автозапуск: ${error.message}`);
  }
}

function showMainWindow() {
  if (!mainWindow) return;
  if (mainWindow.isMinimized()) mainWindow.restore();
  mainWindow.show();
  mainWindow.focus();
}

function stopReconnect() {
  if (reconnectTimer) {
    clearInterval(reconnectTimer);
    reconnectTimer = null;
  }
}

function scheduleReconnect() {
  if (reconnectTimer || !config.serverUrl) return;
  reconnectTimer = setInterval(() => {
    if (!mainWindow || mainWindow.isDestroyed()) return stopReconnect();
    logger.info(`Повторное подключение к ${config.serverUrl}`);
    mainWindow.loadURL(config.serverUrl).catch(() => undefined);
  }, 4000);
}

function loadApp() {
  if (!config.serverUrl) {
    openSettings();
    if (mainWindow && !mainWindow.isDestroyed()) mainWindow.loadFile(path.join(__dirname, 'splash.html')).catch(() => undefined);
    return;
  }
  mainWindow.loadURL(config.serverUrl).catch(() => undefined);
}

function createMainWindow() {
  mainWindow = new BrowserWindow({
    width: 1280,
    height: 820,
    minWidth: 480,
    minHeight: 600,
    backgroundColor: '#0b0c12',
    show: !startedHidden,
    autoHideMenuBar: true,
    title: 'Wyre',
    icon: iconPath(),
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
      webSecurity: true,
      spellcheck: true,
      additionalArguments: [`--wyre-app-version=${app.getVersion()}`],
    },
  });

  mainWindow.on('close', (event) => {
    if (config.closeToTray && !app.isQuitting) {
      event.preventDefault();
      mainWindow.hide();
    }
  });

  // The offline contract: never show the browser "site unavailable" page.
  // A calm splash is shown instead and the server is retried silently;
  // the web app itself restores its last state from the service worker
  // and the persisted query cache.
  mainWindow.webContents.on('did-fail-load', (_event, errorCode, errorDescription, validatedURL, isMainFrame) => {
    if (!isMainFrame || mainWindow.isDestroyed()) return;
    if (validatedURL.startsWith('file://')) return;
    if (appOnline) logger.warn(`Соединение с сервером потеряно (${errorDescription}, код ${errorCode}). Пытаемся молча восстановить.`);
    appOnline = false;
    mainWindow.loadFile(path.join(__dirname, 'splash.html')).catch(() => undefined);
    scheduleReconnect();
  });

  mainWindow.webContents.on('did-finish-load', () => {
    const url = mainWindow.webContents.getURL();
    if (config.serverUrl && url.startsWith(config.serverUrl)) {
      appOnline = true;
      stopReconnect();
    }
  });

  // The window stays on the Wyre server origin (plus the Yandex OAuth redirect
  // chain); anything else opens in the system browser and never sees the bridge.
  mainWindow.webContents.on('will-navigate', (event, url) => {
    if (isAllowedWindowNavigation(url)) return;
    event.preventDefault();
    openExternalSafely(url);
  });

  mainWindow.webContents.setWindowOpenHandler(({ url }) => {
    if (isServerOrigin(url) && mainWindow && !mainWindow.isDestroyed()) {
      void mainWindow.loadURL(url);
      return { action: 'deny' };
    }
    openExternalSafely(url);
    return { action: 'deny' };
  });

  mainWindow.webContents.once('did-finish-load', () => {
    setupAutoUpdater();
  });

  loadApp();
}

function createTray() {
  try {
    tray = new Tray(iconPath());
  } catch (error) {
    logger.warn(`Не удалось создать значок в трее: ${error.message}`);
    return;
  }
  tray.setToolTip('Wyre');
  const updateMenu = () => {
    tray.setContextMenu(Menu.buildFromTemplate([
      { label: 'Открыть Wyre', click: showMainWindow },
      { label: 'Настройки', click: () => openSettings() },
      { type: 'separator' },
      { label: 'Выйти', click: () => { app.isQuitting = true; app.quit(); } },
    ]));
  };
  updateMenu();
  tray.on('click', showMainWindow);
  return updateMenu;
}

function openSettings() {
  if (settingsWindow && !settingsWindow.isDestroyed()) {
    settingsWindow.show();
    settingsWindow.focus();
    return;
  }
  settingsWindow = new BrowserWindow({
    width: 480,
    height: 560,
    resizable: false,
    maximizable: false,
    backgroundColor: '#0b0c12',
    title: 'Настройки Wyre',
    icon: iconPath(),
    autoHideMenuBar: true,
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
      webSecurity: true,
      additionalArguments: [`--wyre-app-version=${app.getVersion()}`],
    },
  });
  settingsWindow.on('closed', () => { settingsWindow = null; });
  settingsWindow.loadFile(path.join(__dirname, 'settings.html')).catch(() => undefined);
}

function registerIpc() {
  // Synchronous check used by the preload script: expose the bridge only to
  // local shell pages and the Wyre server origin.
  ipcMain.on('bridge:allowed', (event) => {
    event.returnValue = isTrustedSender(event);
  });
  ipcMain.on('app:focus', (event) => {
    if (isTrustedSender(event)) showMainWindow();
  });
  ipcMain.handle('config:get', (event) => {
    if (!isTrustedSender(event)) throw new Error('Доступ запрещён');
    return { ...config };
  });
  ipcMain.handle('config:set', (event, patch) => {
    if (!isTrustedSender(event)) throw new Error('Доступ запрещён');
    if (patch.autostart !== undefined) config.autostart = Boolean(patch.autostart);
    if (patch.closeToTray !== undefined) config.closeToTray = Boolean(patch.closeToTray);
    config.serverUrl = SERVER_URL;
    saveConfig();
    applyAutostart();
    return { ...config };
  });
  ipcMain.on('app:open-settings', (event) => {
    if (isTrustedSender(event)) openSettings();
  });
  ipcMain.on('app:open-logs', (event) => {
    if (!isTrustedSender(event)) return;
    const dir = logger.dir();
    if (dir) fs.mkdirSync(dir, { recursive: true });
    if (dir) void shell.openPath(dir);
  });
  ipcMain.on('app:quit', (event) => {
    if (!isTrustedSender(event)) return;
    app.isQuitting = true;
    app.quit();
  });
  ipcMain.on('log', (event, level, line) => {
    if (!isTrustedSender(event)) return;
    const safeLevel = ['INFO', 'WARN', 'ERROR'].includes(level) ? level : 'INFO';
    logger[safeLevel.toLowerCase() === 'error' ? 'error' : safeLevel.toLowerCase() === 'warn' ? 'warn' : 'info'](`[renderer] ${line}`);
  });
  ipcMain.handle('os-control:available', (event) => {
    if (!isTrustedSender(event)) return false;
    return osControl.available();
  });
  // Remote-control events arrive as a fast stream. Pointer moves coalesce
  // (latest wins) so nut-js never builds a laggy backlog; clicks and keys keep
  // their order and flush the newest pending position first.
  const controlQueue = { pendingMove: null, chain: Promise.resolve() };
  ipcMain.handle('os-control:event', (event, input) => {
    if (!isTrustedSender(event)) return false;
    if (!input || typeof input !== 'object') return false;
    const bounds = screen.getPrimaryDisplay().bounds;
    const boundsArg = { width: bounds.width, height: bounds.height };
    if (input.type === 'pointer_move') {
      controlQueue.pendingMove = input;
      controlQueue.chain = controlQueue.chain.then(async () => {
        const move = controlQueue.pendingMove;
        if (!move) return;
        controlQueue.pendingMove = null;
        await osControl.inject(move, boundsArg).catch(() => undefined);
      });
      return Promise.resolve(true);
    }
    controlQueue.chain = controlQueue.chain.then(async () => {
      const move = controlQueue.pendingMove;
      if (move) {
        controlQueue.pendingMove = null;
        await osControl.inject(move, boundsArg).catch(() => undefined);
      }
      return osControl.inject(input, boundsArg);
    }).catch((error) => {
      logger.warn(`Ошибка управления ОС: ${error.message}`);
      return false;
    });
    return controlQueue.chain;
  });
}

function applyPermissions() {
  const ses = session.defaultSession;
  ses.setPermissionRequestHandler((webContents, permission, callback, details) => {
    const origin = (details && details.requestingUrl) || (webContents && !webContents.isDestroyed() ? webContents.getURL() : '');
    callback(isServerOrigin(origin) && ALLOWED_PERMISSIONS.includes(permission));
  });
  ses.setPermissionCheckHandler((_webContents, permission, requestingOrigin) => {
    return isServerOrigin(requestingOrigin) && ALLOWED_PERMISSIONS.includes(permission);
  });
  // Screen sharing inside calls: only the Wyre page may capture, and it gets the
  // primary screen without a picker.
  try {
    ses.setDisplayMediaRequestHandler((request, callback) => {
      const origin = (request && request.securityOrigin) || (request && request.frame && request.frame.url) || '';
      if (!isServerOrigin(origin)) {
        callback({});
        return;
      }
      desktopCapturer.getSources({ types: ['screen'] })
        .then((sources) => callback(sources.length ? { video: sources[0], audio: 'loopback' } : {}))
        .catch(() => callback({}));
    });
  } catch (error) {
    logger.warn(`Обработчик демонстрации экрана недоступен: ${error.message}`);
  }
}

function setupAutoUpdater() {
  if (!autoUpdater || !app.isPackaged || updateTimer) return;
  autoUpdater.logger = {
    info: (...args) => logger.info('[updater]', ...args),
    warn: (...args) => logger.warn('[updater]', ...args),
    error: (...args) => logger.error('[updater]', ...args),
    debug: () => undefined,
  };
  autoUpdater.autoDownload = true;
  autoUpdater.autoInstallOnAppQuit = true;
  autoUpdater.on('update-downloaded', (info) => {
    logger.info(`Обновление ${info?.version ?? ''} загружено`);
    const restart = dialog.showMessageBoxSync(mainWindow && !mainWindow.isDestroyed() ? mainWindow : undefined, {
      type: 'question',
      buttons: ['Перезапустить сейчас', 'Позже'],
      defaultId: 0,
      cancelId: 1,
      title: 'Обновление Wyre',
      message: `Версия ${info?.version ?? ''} готова к установке`,
      detail: 'Перезапустить Wyre сейчас, чтобы установить обновление?',
    });
    if (restart === 0) {
      app.isQuitting = true;
      setImmediate(() => autoUpdater.quitAndInstall());
    }
  });
  autoUpdater.on('error', (error) => {
    logger.warn(`Ошибка автообновления: ${error?.message ?? error}`);
  });
  const check = () => {
    if (!config.serverUrl) return;
    autoUpdater.checkForUpdates().catch((error) => logger.warn(`Проверка обновлений не удалась: ${error?.message ?? error}`));
  };
  // The first check runs after the window is ready; later ones every 4 hours.
  setTimeout(check, 3000);
  updateTimer = setInterval(check, UPDATE_CHECK_INTERVAL_MS);
}

const gotLock = app.requestSingleInstanceLock();
if (!gotLock) {
  app.quit();
} else {
  app.on('second-instance', showMainWindow);

  app.whenReady().then(() => {
    app.setAppUserModelId('wyre.messenger.desktop');
    // No application menu at all: the messenger is not a document editor, and
    // the default menu made Alt open a hidden File/Edit/View bar.
    Menu.setApplicationMenu(null);
    logger.init(app.getPath('userData'));
    logger.info(`Wyre Desktop запущен (Electron ${process.versions.electron}, скрытый старт: ${startedHidden ? 'да' : 'нет'}).`);
    loadConfig();
    applyAutostart();
    applyPermissions();
    registerIpc();
    createMainWindow();
    createTray();
    if (startedHidden && mainWindow) mainWindow.hide();
    app.on('activate', () => showMainWindow());
  });

  app.on('window-all-closed', () => {
    // Keep running in the tray; quitting is explicit via the tray or settings.
  });

  app.on('before-quit', () => {
    stopReconnect();
    if (updateTimer) {
      clearInterval(updateTimer);
      updateTimer = null;
    }
  });
}
