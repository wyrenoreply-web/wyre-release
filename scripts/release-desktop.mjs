// Publishes the Windows installer to the local update feed:
// copies desktop/dist-app/Wyre-Setup-<version>.exe, .blockmap and latest.yml
// to <UPDATES_DIR>/windows/ (default D:\wyre\updates\windows).
// The version is bumped by hand in desktop/package.json before building.
import { copyFileSync, existsSync, mkdirSync, readFileSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const wyreRoot = path.resolve(here, '..');
const desktopRoot = path.join(wyreRoot, 'desktop');
const distApp = path.join(desktopRoot, 'dist-app');
const version = JSON.parse(readFileSync(path.join(desktopRoot, 'package.json'), 'utf8')).version;
const feedDir = path.join(path.resolve(wyreRoot, process.env.UPDATES_DIR || 'updates'), 'windows');

const installer = path.join(distApp, `Wyre-Setup-${version}.exe`);
const manifest = path.join(distApp, 'latest.yml');
if (!existsSync(installer)) {
  console.error(`Не найден установщик: ${installer}`);
  process.exit(1);
}
if (!existsSync(manifest)) {
  console.error(`Не найден latest.yml в ${distApp} — проверьте publish в electron-builder.config.js`);
  process.exit(1);
}

mkdirSync(feedDir, { recursive: true });
for (const file of [installer, `${installer}.blockmap`, manifest, `${manifest}.blockmap`]) {
  if (existsSync(file)) copyFileSync(file, path.join(feedDir, path.basename(file)));
}
const latest = readFileSync(path.join(feedDir, 'latest.yml'), 'utf8');
console.log(`Готово: версия ${version} опубликована в ${feedDir}`);
console.log(`Установщик: ${path.join(feedDir, path.basename(installer))}`);
console.log(`Манифест:   ${path.join(feedDir, 'latest.yml')}`);
console.log(latest.trim().split(/\r?\n/).slice(0, 4).join(' | '));
