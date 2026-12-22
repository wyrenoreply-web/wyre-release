// Copies the release APK to dist/Wyre-<versionName>.apk using the version from app/build.gradle.
const fs = require('fs');
const path = require('path');

const root = path.resolve(__dirname, '..');
const gradle = fs.readFileSync(path.join(root, 'app', 'build.gradle'), 'utf8');
const versionName = (gradle.match(/versionName\s+['"]([^'"]+)['"]/) || [])[1];
if (!versionName) {
  console.error('versionName не найден в app/build.gradle');
  process.exit(1);
}
const src = path.join(root, 'app', 'build', 'outputs', 'apk', 'release', 'app-release.apk');
if (!fs.existsSync(src)) {
  console.error('APK не найден: ' + src);
  process.exit(1);
}
const dist = path.join(root, 'dist');
fs.mkdirSync(dist, { recursive: true });
const dest = path.join(dist, `Wyre-${versionName}.apk`);
fs.copyFileSync(src, dest);
console.log(`Готово: ${dest}`);
