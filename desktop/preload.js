const { contextBridge, ipcRenderer } = require('electron');

// The single bridge between the Wyre web app running in the desktop shell and
// the Electron main process. Nothing else from Node is exposed to the page.
// It is exposed only to the Wyre server origin and the local shell pages
// (splash/settings): OAuth and third-party pages never see window.wyreDesktop.
const bridgeAllowed = (() => {
  try {
    return Boolean(ipcRenderer.sendSync('bridge:allowed'));
  } catch {
    return false;
  }
})();

if (bridgeAllowed) {
  const versionArg = process.argv.find((arg) => arg.startsWith('--wyre-app-version='));
  const appVersion = versionArg ? versionArg.slice('--wyre-app-version='.length) : '0.0.0';

  contextBridge.exposeInMainWorld('wyreDesktop', {
    platform: process.platform,
    appVersion,
    focus: () => ipcRenderer.send('app:focus'),
    getConfig: () => ipcRenderer.invoke('config:get'),
    setConfig: (patch) => ipcRenderer.invoke('config:set', patch ?? {}),
    openSettings: () => ipcRenderer.send('app:open-settings'),
    openLogs: () => ipcRenderer.send('app:open-logs'),
    quit: () => ipcRenderer.send('app:quit'),
    log: (level, line) => ipcRenderer.send('log', level, String(line ?? '').slice(0, 4000)),
    osControl: {
      available: () => ipcRenderer.invoke('os-control:available'),
      inject: (event) => ipcRenderer.invoke('os-control:event', event ?? {}),
    },
  });
}
