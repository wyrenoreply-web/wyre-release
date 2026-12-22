// Publishes the release APK to the local update feed:
// copies mobile-android/app/build/outputs/apk/release/app-release.apk to
// <UPDATES_DIR>/android/Wyre-<versionName>.apk, computes sha256/size and writes latest.json.
// versionCode/versionName are read from mobile-android/app/build.gradle (bumped by hand).
import { createHash } from 'node:crypto';
import { copyFileSync, existsSync, mkdirSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const wyreRoot = path.resolve(here, '..');
const androidRoot = path.join(wyreRoot, 'mobile-android');
const updatesRoot = path.resolve(wyreRoot, process.env.UPDATES_DIR || 'updates');
const feedDir = path.join(updatesRoot, 'android');

const gradle = readFileSync(path.join(androidRoot, 'app', 'build.gradle'), 'utf8');
const versionCode = Number((gradle.match(/versionCode\s+(\d+)/) || [])[1]);
const versionName = (gradle.match(/versionName\s+['"]([^'"]+)['"]/) || [])[1];
if (!versionCode || !versionName) {
  console.error('Не удалось прочитать versionCode/versionName из mobile-android/app/build.gradle');
  process.exit(1);
}

const source = process.env.WYRE_APK_SOURCE
  ? path.resolve(process.env.WYRE_APK_SOURCE)
  : path.join(androidRoot, 'app', 'build', 'outputs', 'apk', 'release', 'app-release.apk');
if (!existsSync(source)) {
  console.error(`APK не найден: ${source}. Сначала соберите его: scripts\\release-android.cmd`);
  process.exit(1);
}

mkdirSync(feedDir, { recursive: true });
const fileName = `Wyre-${versionName}.apk`;
const target = path.join(feedDir, fileName);
copyFileSync(source, target);
const bytes = readFileSync(target);
const sha256 = createHash('sha256').update(bytes).digest('hex');
const size = statSync(target).size;

// Manual flags (mandatory/notes) survive re-publishing the same versionCode.
let previous = {};
const manifestPath = path.join(feedDir, 'latest.json');
if (existsSync(manifestPath)) {
  try {
    previous = JSON.parse(readFileSync(manifestPath, 'utf8'));
  } catch {
    previous = {};
  }
}
const sameVersion = previous.versionCode === versionCode;
const manifest = {
  versionName,
  versionCode,
  url: fileName,
  sha256,
  size,
  mandatory: sameVersion ? Boolean(previous.mandatory) : false,
  notes: sameVersion && typeof previous.notes === 'string' ? previous.notes : '',
};
writeFileSync(manifestPath, `${JSON.stringify(manifest, null, 2)}\n`);
console.log(`Готово: версия ${versionName} (versionCode ${versionCode}) опубликована в ${feedDir}`);
console.log(`APK: ${target}`);
console.log(`latest.json: versionCode=${manifest.versionCode} size=${manifest.size} sha256=${manifest.sha256}`);
