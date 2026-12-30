import fs from 'node:fs';
import path from 'node:path';

const root = process.cwd();
const androidMainDir = path.join(root, 'android', 'app', 'src', 'main');
const javaPkgDir = path.join(androidMainDir, 'java', 'com', 'signalstabilizer', 'pro');
const resDir = path.join(androidMainDir, 'res');
const manifestPath = path.join(androidMainDir, 'AndroidManifest.xml');

if (!fs.existsSync(androidMainDir) || !fs.existsSync(manifestPath)) {
  console.log('[keepalive-patch] android/ directory not found yet. Run npx cap add android first.');
  process.exit(0);
}

fs.mkdirSync(javaPkgDir, { recursive: true });
fs.copyFileSync(
  path.join(root, 'capacitor-android', 'KeepAliveForegroundService.java'),
  path.join(javaPkgDir, 'KeepAliveForegroundService.java')
);
fs.copyFileSync(
  path.join(root, 'capacitor-android', 'MainActivity.java'),
  path.join(javaPkgDir, 'MainActivity.java')
);
const pluginSrc = path.join(root, 'capacitor-android', 'KeepAlivePlugin.java');
if (fs.existsSync(pluginSrc)) {
  fs.copyFileSync(pluginSrc, path.join(javaPkgDir, 'KeepAlivePlugin.java'));
}

const copyIfExists = (src, dest) => {
  if (!fs.existsSync(src)) return;
  fs.mkdirSync(path.dirname(dest), { recursive: true });
  fs.copyFileSync(src, dest);
};

// Notification small monochrome icon + full-color adaptive/large launcher icons matching this app's icon
copyIfExists(
  path.join(root, 'capacitor-android', 'res', 'drawable', 'ic_stat_signal_stabilizer.xml'),
  path.join(resDir, 'drawable', 'ic_stat_signal_stabilizer.xml')
);
copyIfExists(
  path.join(root, 'capacitor-android', 'res', 'drawable', 'ic_signal_stabilizer_fg.xml'),
  path.join(resDir, 'drawable', 'ic_signal_stabilizer_fg.xml')
);
copyIfExists(
  path.join(root, 'capacitor-android', 'res', 'drawable', 'ic_signal_stabilizer_bg.xml'),
  path.join(resDir, 'drawable', 'ic_signal_stabilizer_bg.xml')
);
copyIfExists(
  path.join(root, 'capacitor-android', 'res', 'values', 'ic_signal_stabilizer_colors.xml'),
  path.join(resDir, 'values', 'ic_signal_stabilizer_colors.xml')
);
copyIfExists(
  path.join(root, 'capacitor-android', 'res', 'mipmap-anydpi-v26', 'ic_launcher.xml'),
  path.join(resDir, 'mipmap-anydpi-v26', 'ic_launcher.xml')
);
copyIfExists(
  path.join(root, 'capacitor-android', 'res', 'mipmap-anydpi-v26', 'ic_launcher_round.xml'),
  path.join(resDir, 'mipmap-anydpi-v26', 'ic_launcher_round.xml')
);

const icon192 = path.join(root, 'www', 'pwa-192x192.png');
const icon512 = path.join(root, 'www', 'pwa-512x512.png');
const icon180 = path.join(root, 'www', 'apple-touch-icon.png');
copyIfExists(icon512, path.join(resDir, 'drawable', 'ic_signal_stabilizer_large.png'));

const mipmapDensityMap = [
  { dir: 'mipmap-mdpi', src: fs.existsSync(icon180) ? icon180 : icon192 },
  { dir: 'mipmap-hdpi', src: fs.existsSync(icon192) ? icon192 : icon512 },
  { dir: 'mipmap-xhdpi', src: fs.existsSync(icon192) ? icon192 : icon512 },
  { dir: 'mipmap-xxhdpi', src: fs.existsSync(icon512) ? icon512 : icon192 },
  { dir: 'mipmap-xxxhdpi', src: fs.existsSync(icon512) ? icon512 : icon192 },
];
for (const entry of mipmapDensityMap) {
  copyIfExists(entry.src, path.join(resDir, entry.dir, 'ic_launcher.png'));
  copyIfExists(entry.src, path.join(resDir, entry.dir, 'ic_launcher_round.png'));
}

let manifest = fs.readFileSync(manifestPath, 'utf8');
const requiredPermissions = [
  'android.permission.INTERNET',
  'android.permission.ACCESS_NETWORK_STATE',
  'android.permission.ACCESS_WIFI_STATE',
  'android.permission.CHANGE_NETWORK_STATE',
  'android.permission.CHANGE_WIFI_STATE',
  'android.permission.WAKE_LOCK',
  'android.permission.FOREGROUND_SERVICE',
  'android.permission.FOREGROUND_SERVICE_SPECIAL_USE',
  'android.permission.FOREGROUND_SERVICE_DATA_SYNC',
  'android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK',
  'android.permission.POST_NOTIFICATIONS',
  'android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS',
];

const missingPerms = requiredPermissions
  .filter((perm) => !manifest.includes(perm))
  .map((perm) => '    <uses-permission android:name="' + perm + '" />');

if (missingPerms.length > 0) {
  manifest = manifest.replace('<application', missingPerms.join('\n') + '\n\n    <application');
}

if (!manifest.includes('KeepAliveForegroundService')) {
  const serviceBlock =
    '        <service\n' +
    '            android:name=".KeepAliveForegroundService"\n' +
    '            android:enabled="true"\n' +
    '            android:exported="false"\n' +
    '            android:stopWithTask="false"\n' +
    '            android:foregroundServiceType="specialUse|dataSync|mediaPlayback">\n' +
    '            <property\n' +
    '                android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"\n' +
    '                android:value="persistent_network_signal_stabilizer" />\n' +
    '        </service>\n    </application>';
  manifest = manifest.replace('</application>', serviceBlock);
} else {
  manifest = manifest.replace(
    /android:foregroundServiceType="specialUse\|mediaPlayback"/g,
    'android:foregroundServiceType="specialUse|dataSync|mediaPlayback"'
  );
}

manifest = manifest.replace(/<activity\b([\s\S]*?)>/g, (match, attrs) => {
  if (!attrs.includes('MainActivity')) return match;
  let updated = attrs;
  if (!updated.includes('android:alwaysRetainTaskState=')) {
    updated += '\n            android:alwaysRetainTaskState="true"';
  }
  if (!updated.includes('android:launchMode=')) {
    updated += '\n            android:launchMode="singleTask"';
  } else {
    updated = updated.replace(/android:launchMode="[^"]*"/, 'android:launchMode="singleTask"');
  }
  return '<activity' + updated + '>';
});

fs.writeFileSync(manifestPath, manifest, 'utf8');

const buildGradlePath = path.join(root, 'android', 'app', 'build.gradle');
if (fs.existsSync(buildGradlePath)) {
  const runNum = Number.parseInt(process.env.GITHUB_RUN_NUMBER || '0', 10);
  const nextVersionCode = Number.isFinite(runNum) && runNum > 0 ? 10 + runNum : 3;
  const nextVersionName = Number.isFinite(runNum) && runNum > 0 ? '3.0.' + runNum : '3.0.0';
  let gradle = fs.readFileSync(buildGradlePath, 'utf8');
  gradle = gradle.replace(/\bversionCode\s+\d+/, 'versionCode ' + nextVersionCode);
  gradle = gradle.replace(/\bversionName\s+"[^"]*"/, 'versionName "' + nextVersionName + '"');
  fs.writeFileSync(buildGradlePath, gradle, 'utf8');
}

const requiredChecks = [
  path.join(javaPkgDir, 'MainActivity.java'),
  path.join(javaPkgDir, 'KeepAliveForegroundService.java'),
  path.join(javaPkgDir, 'KeepAlivePlugin.java'),
  path.join(resDir, 'drawable', 'ic_stat_signal_stabilizer.xml'),
];
for (const reqFile of requiredChecks) {
  if (!fs.existsSync(reqFile)) {
    throw new Error('[keepalive-patch] Missing required patched file: ' + reqFile);
  }
}
if (!manifest.includes('KeepAliveForegroundService') || !manifest.includes('POST_NOTIFICATIONS') || !manifest.includes('dataSync')) {
  throw new Error('[keepalive-patch] AndroidManifest.xml missing KeepAliveForegroundService/POST_NOTIFICATIONS/dataSync after patch');
}
console.log('[keepalive-patch] Patched Capacitor AndroidManifest.xml, build.gradle versionCode, native services, and app/notification icons successfully.');
