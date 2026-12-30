package com.signalstabilizer.pro;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.media.AudioTrack;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.NetworkRequest;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

public class KeepAliveForegroundService extends Service {
    public static final String ACTION_START = "com.signalstabilizer.pro.action.START_KEEP_ALIVE";
    public static final String ACTION_STOP = "com.signalstabilizer.pro.action.STOP_KEEP_ALIVE";
    public static final String CHANNEL_ID = "signal_stabilizer_keepalive_v4";
    private static final int SERVICE_ID = 7001;
    private static final String PREFS_NAME = "signal_stabilizer_native_prefs";
    private static final String KEY_SHOULD_RUN = "should_run";
    private static final String KEY_NOTIF_PERM_REQUESTED = "notif_perm_requested";
    private static final String KEY_NATIVE_BG_MS = "native_bg_ms";
    private static final String KEY_MODE = "keepalive_mode";
    private static final String KEY_BOOST_PROFILE = "boost_profile";
    private static final String KEY_BOOST_ENABLED = "boost_enabled";
    private static final long MAX_NATIVE_BG_MS = 6L * 60L * 60L * 1000L;

    public static volatile boolean shouldRun = true;
    public static volatile long lastJsHeartbeatElapsedMs = 0L;
    public static volatile boolean nativeTakeoverActive = false;
    public static volatile boolean appInBackground = false;
    public static volatile boolean ownSilentTrackPlaying = false;
    public static volatile String lastFgsError = "";

    public static boolean hasRequestedNotifPermission(Context ctx) {
        return ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_NOTIF_PERM_REQUESTED, false);
    }

    public static void markNotifPermissionRequested(Context ctx) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_NOTIF_PERM_REQUESTED, true).apply();
    }

    public static boolean isNotificationChannelEnabled(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true;
        try {
            NotificationManager mgr = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (mgr == null) return true;
            NotificationChannel ch = mgr.getNotificationChannel(CHANNEL_ID);
            return ch == null || ch.getImportance() != NotificationManager.IMPORTANCE_NONE;
        } catch (Exception e) {
            return true;
        }
    }

    public static boolean isNotificationActuallyPosted(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return isServiceForegroundActive();
        try {
            NotificationManager mgr = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (mgr == null) return false;
            android.service.notification.StatusBarNotification[] list = mgr.getActiveNotifications();
            if (list == null) return false;
            for (android.service.notification.StatusBarNotification sbn : list) {
                if (sbn != null && sbn.getId() == SERVICE_ID) return true;
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean isServiceForegroundActive() {
        KeepAliveForegroundService inst = activeInstance;
        return inst != null && inst.isForegroundPromoted;
    }

    public static void forceRepostNotification(Context ctx) {
        if (!isDesiredRunning(ctx)) return;
        KeepAliveForegroundService inst = activeInstance;
        if (inst == null) return;
        try {
            inst.ensureChannel();
            if (!inst.isForegroundPromoted) {
                inst.promoteToForeground(nativeTakeoverActive);
            }
            NotificationManager mgr = (NotificationManager) inst.getSystemService(Context.NOTIFICATION_SERVICE);
            if (mgr == null) return;
            try {
                mgr.notify(SERVICE_ID, inst.buildServiceNotification(nativeTakeoverActive, false));
            } catch (Exception inner) {
                mgr.notify(SERVICE_ID, inst.buildServiceNotification(nativeTakeoverActive, true));
            }
        } catch (Exception e) {
            lastFgsError = (e.getClass().getSimpleName() + ": " + (e.getMessage() != null ? e.getMessage() : "")).trim();
        }
    }

    public static void setAppInBackground(boolean bg) {
        boolean changed = bg != appInBackground;
        appInBackground = bg;
        KeepAliveForegroundService inst = activeInstance;
        if (inst != null) {
            if (bg) {
                inst.releaseWifiLockOnly();
            } else {
                inst.acquireWifiLockIfNeeded();
            }
            if (changed) {
                inst.wakeNativeLoop();
            }
        }
    }

    public static boolean isOtherMediaPlaying(Context ctx) {
        try {
            AudioManager am = (AudioManager) ctx.getApplicationContext().getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return false;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                int activeMediaCount = 0;
                for (AudioPlaybackConfiguration cfg : am.getActivePlaybackConfigurations()) {
                    AudioAttributes attrs = cfg.getAudioAttributes();
                    if (attrs == null) continue;
                    int usage = attrs.getUsage();
                    if (usage == AudioAttributes.USAGE_MEDIA || usage == AudioAttributes.USAGE_GAME) {
                        activeMediaCount++;
                    }
                }
                int ownCount = ownSilentTrackPlaying ? 1 : 0;
                return activeMediaCount > ownCount;
            } else {
                return !ownSilentTrackPlaying && am.isMusicActive();
            }
        } catch (Exception e) {
            return false;
        }
    }
    public static volatile String keepAliveMode = "balanced";
    public static volatile String boostProfile = "maximum";
    public static volatile boolean boostEnabled = true;
    private static volatile KeepAliveForegroundService activeInstance = null;

    public static boolean isDesiredRunning(Context ctx) {
        try {
            SharedPreferences p = ctx.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            return p.getBoolean(KEY_SHOULD_RUN, true);
        } catch (Exception e) {
            return shouldRun;
        }
    }

    public static void setDesiredRunning(Context ctx, boolean running) {
        shouldRun = running;
        try {
            ctx.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_SHOULD_RUN, running).apply();
        } catch (Exception ignored) {}
    }

    public static void reportJsHeartbeat(boolean running) {
        if (running) {
            lastJsHeartbeatElapsedMs = SystemClock.elapsedRealtime();
            boolean wasTakeover = nativeTakeoverActive;
            nativeTakeoverActive = false;
            if (wasTakeover) {
                KeepAliveForegroundService inst = activeInstance;
                if (inst != null) inst.refreshNotificationTakeoverState(false);
            }
        }
    }

    public static long consumeNativeTakeoverActiveMs(Context ctx) {
        try {
            SharedPreferences p = ctx.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            long accrued = Math.max(0L, Math.min(MAX_NATIVE_BG_MS, p.getLong(KEY_NATIVE_BG_MS, 0L)));
            if (accrued > 0L) p.edit().putLong(KEY_NATIVE_BG_MS, 0L).apply();
            return accrued;
        } catch (Exception e) {
            return 0L;
        }
    }

    private static void addNativeTakeoverActiveMs(Context ctx, long deltaMs) {
        if (deltaMs <= 0L) return;
        try {
            SharedPreferences p = ctx.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            long next = Math.min(MAX_NATIVE_BG_MS, p.getLong(KEY_NATIVE_BG_MS, 0L) + deltaMs);
            p.edit().putLong(KEY_NATIVE_BG_MS, next).apply();
        } catch (Exception ignored) {}
    }

    public static void loadKeepAliveProfile(Context ctx) {
        try {
            SharedPreferences p = ctx.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            String m = p.getString(KEY_MODE, "balanced");
            String bp = p.getString(KEY_BOOST_PROFILE, "maximum");
            keepAliveMode = ("eco".equals(m) || "balanced".equals(m) || "turbo".equals(m)) ? m : "balanced";
            boostProfile = ("maximum".equals(bp) || "standard".equals(bp)) ? bp : "maximum";
            boostEnabled = p.getBoolean(KEY_BOOST_ENABLED, true);
        } catch (Exception ignored) {}
    }

    public static void setKeepAliveProfile(Context ctx, String mode, String profile, boolean enabled) {
        String normMode = ("eco".equals(mode) || "balanced".equals(mode) || "turbo".equals(mode)) ? mode : "balanced";
        String normProfile = ("maximum".equals(profile) || "standard".equals(profile)) ? profile : "maximum";
        keepAliveMode = normMode;
        boostProfile = normProfile;
        boostEnabled = enabled;
        try {
            ctx.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_MODE, normMode)
                .putString(KEY_BOOST_PROFILE, normProfile)
                .putBoolean(KEY_BOOST_ENABLED, enabled)
                .apply();
        } catch (Exception ignored) {}
        KeepAliveForegroundService inst = activeInstance;
        if (inst != null) {
            inst.wakeNativeLoop();
            inst.refreshNotificationTakeoverState(nativeTakeoverActive);
        }
    }

    public class LocalBinder extends Binder {
        public KeepAliveForegroundService getService() { return KeepAliveForegroundService.this; }
    }

    private final IBinder binder = new LocalBinder();
    private PowerManager.WakeLock cpuWakeLock = null;
    private WifiManager.WifiLock wifiLock = null;
    private AudioTrack silentAudioTrack = null;
    private Object audioPlaybackCallback = null;
    private ConnectivityManager.NetworkCallback wifiNetworkCallback = null;
    private ConnectivityManager.NetworkCallback internetNetworkCallback = null;
    private final Object wifiLockGuard = new Object();
    private final Object audioLockGuard = new Object();
    private final ReentrantLock sleepLock = new ReentrantLock();
    private final Condition sleepCondition = sleepLock.newCondition();
    private final AtomicBoolean nativeLoopRunning = new AtomicBoolean(false);
    private Thread nativeLoopThread = null;
    private static final String[] NATIVE_EDGE_URLS = new String[] {
        "https://www.gstatic.com/generate_204",
        "https://cp.cloudflare.com/generate_204",
        "https://connectivitycheck.gstatic.com/generate_204",
        "https://clients3.google.com/generate_204"
    };
    private final long[] nativeEdgeEwmaMs = new long[] { 0L, 0L, 0L, 0L };
    private volatile int activeNativeEdgeIdx = 0;
    private volatile long lastCapChangeMs = 0L;
    private volatile boolean lastPrimaryOk = true;
    private volatile long lastPrimaryMs = 0L;
    private volatile int consecutiveNativeOk = 0;
    private volatile boolean weakSignalHold = false;
    private volatile boolean isForegroundPromoted = false;
    private volatile boolean lastPromotedTakeoverMode = false;
    private Bitmap cachedLargeIcon = null;

    @Override public IBinder onBind(Intent intent) { return binder; }

    @Override
    public void onCreate() {
        super.onCreate();
        activeInstance = this;
        shouldRun = isDesiredRunning(this);
        loadKeepAliveProfile(this);
        try {
            System.setProperty("http.keepAlive", "true");
            System.setProperty("http.maxConnections", "4");
            System.setProperty("http.keepAliveDuration", "60000");
        } catch (Exception ignored) {}
        ensureChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP.equals(action)) {
            setDesiredRunning(this, false);
            isForegroundPromoted = false;
            releaseLocks();
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(action)) {
            setDesiredRunning(this, true);
        } else {
            shouldRun = isDesiredRunning(this);
            if (!shouldRun) {
                isForegroundPromoted = false;
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
                stopSelf();
                return START_NOT_STICKY;
            }
        }
        if (ACTION_START.equals(action) || !isForegroundPromoted || lastPromotedTakeoverMode != nativeTakeoverActive) {
            ensureChannel();
            promoteToForeground(nativeTakeoverActive);
        }
        acquireLocks();
        startNativeKeepAliveLoop();
        return START_STICKY;
    }

    @Override
    public void onTimeout(int startId) {
        if (isDesiredRunning(this)) {
            try {
                promoteToForeground(nativeTakeoverActive);
                acquireLocks();
                startNativeKeepAliveLoop();
            } catch (Exception e) { stopSelf(startId); }
        } else {
            stopSelf(startId);
        }
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        if (isDesiredRunning(this)) {
            Intent restart = new Intent(getApplicationContext(), KeepAliveForegroundService.class);
            restart.setAction(ACTION_START);
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) getApplicationContext().startForegroundService(restart);
                else getApplicationContext().startService(restart);
            } catch (Exception ignored) {}
        }
    }

    @Override
    public void onDestroy() {
        if (activeInstance == this) activeInstance = null;
        releaseLocks();
        cachedLargeIcon = null;
        super.onDestroy();
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager mgr = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (mgr != null && mgr.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "신호 안정화 백그라운드 엔진", NotificationManager.IMPORTANCE_DEFAULT);
                ch.setDescription("화면이 꺼지거나 다른 앱을 사용 중일 때도 네트워크 유지 엔진이 중단되지 않도록 보호합니다.");
                ch.setSound(null, null);
                ch.enableVibration(false);
                ch.setShowBadge(true);
                ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
                mgr.createNotificationChannel(ch);
            }
        }
    }

    private int resolveSmallIconResId() {
        int statIconId = getResources().getIdentifier("ic_stat_signal_stabilizer", "drawable", getPackageName());
        if (statIconId != 0) return statIconId;
        int appIconId = getApplicationInfo() != null ? getApplicationInfo().icon : 0;
        if (appIconId != 0) return appIconId;
        return android.R.drawable.stat_notify_sync;
    }

    private Bitmap resolveLargeIconBitmap() {
        if (cachedLargeIcon != null && !cachedLargeIcon.isRecycled()) return cachedLargeIcon;
        int[] candidates = new int[] {
            getResources().getIdentifier("ic_signal_stabilizer_large", "drawable", getPackageName()),
            getApplicationInfo() != null ? getApplicationInfo().icon : 0
        };
        for (int resId : candidates) {
            if (resId == 0) continue;
            try {
                Bitmap raw = BitmapFactory.decodeResource(getResources(), resId);
                if (raw != null) {
                    Bitmap argb = raw;
                    if (raw.getConfig() != Bitmap.Config.ARGB_8888) {
                        Bitmap copy = raw.copy(Bitmap.Config.ARGB_8888, false);
                        if (copy != null) {
                            if (copy != raw) raw.recycle();
                            argb = copy;
                        }
                    }
                    Bitmap scaled = (argb.getWidth() > 192 || argb.getHeight() > 192)
                        ? Bitmap.createScaledBitmap(argb, 192, 192, true)
                        : argb;
                    if (scaled != argb) argb.recycle();
                    cachedLargeIcon = scaled;
                    return scaled;
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    public void refreshNotificationTakeoverState(boolean takeoverMode) {
        if (!isForegroundPromoted) return;
        lastPromotedTakeoverMode = takeoverMode;
        try {
            ensureChannel();
            NotificationManager mgr = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (mgr == null) return;
            try {
                mgr.notify(SERVICE_ID, buildServiceNotification(takeoverMode, false));
            } catch (Exception inner) {
                mgr.notify(SERVICE_ID, buildServiceNotification(takeoverMode, true));
            }
        } catch (Exception e) {
            lastFgsError = (e.getClass().getSimpleName() + ": " + (e.getMessage() != null ? e.getMessage() : "")).trim();
        }
    }

    private Notification buildServiceNotification(boolean takeoverMode, boolean useFallbackIcon) {
        Intent launchIntent = new Intent(this, MainActivity.class);
        launchIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent pi = PendingIntent.getActivity(this, 0, launchIntent, piFlags);
        String msg;
        if (weakSignalHold && takeoverMode) msg = "약한 신호 집중 유지 작동 중 (끊김 방어 · 백그라운드)";
        else if (weakSignalHold) msg = "약한 신호 집중 유지 활성화됨 (자동 우회 보호)";
        else if (takeoverMode) msg = "백그라운드 네이티브 Wi-Fi·5G/LTE 신호 유지 중";
        else msg = "Wi-Fi·5G/LTE 초강력 무중단 유지 활성화됨";
        int smallIconRes = useFallbackIcon ? android.R.drawable.stat_notify_sync : resolveSmallIconResId();
        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
            .setChannelId(CHANNEL_ID)
            .setSmallIcon(smallIconRes)
            .setColor(0xFF000000)
            .setContentTitle("신호 안정화기 Pro")
            .setContentText(msg)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setShowWhen(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(pi);
        if (!useFallbackIcon) {
            Bitmap largeIcon = resolveLargeIconBitmap();
            if (largeIcon != null) builder.setLargeIcon(largeIcon);
        }
        return builder.build();
    }

    private void promoteToForeground(boolean takeoverMode) {
        int[] candidates;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            candidates = new int[] {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            };
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            candidates = new int[] {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK | ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            };
        } else {
            candidates = new int[] { 0 };
        }
        boolean promoted = false;
        String lastErr = "";
        Notification activeNotification = buildServiceNotification(takeoverMode, false);
        for (int attempt = 0; attempt < 2; attempt++) {
            boolean fallback = attempt == 1;
            if (fallback) activeNotification = buildServiceNotification(takeoverMode, true);
            for (int fgsType : candidates) {
                try {
                    ServiceCompat.startForeground(this, SERVICE_ID, activeNotification, fgsType);
                    promoted = true;
                    lastFgsError = "";
                    break;
                } catch (Exception e) {
                    lastErr = (e.getClass().getSimpleName() + ": " + (e.getMessage() != null ? e.getMessage() : "")).trim();
                }
            }
            if (!promoted) {
                try {
                    startForeground(SERVICE_ID, activeNotification);
                    promoted = true;
                    lastFgsError = "";
                } catch (Exception e) {
                    lastFgsError = (e.getClass().getSimpleName() + ": " + (e.getMessage() != null ? e.getMessage() : lastErr)).trim();
                }
            }
            if (promoted) break;
        }
        if (promoted) {
            isForegroundPromoted = true;
            lastPromotedTakeoverMode = takeoverMode;
            try {
                NotificationManager mgr = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                if (mgr != null && (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || mgr.areNotificationsEnabled())) {
                    try {
                        mgr.notify(SERVICE_ID, activeNotification);
                    } catch (Exception inner) {
                        mgr.notify(SERVICE_ID, buildServiceNotification(takeoverMode, true));
                    }
                }
            } catch (Exception e) {
                lastFgsError = (e.getClass().getSimpleName() + ": " + (e.getMessage() != null ? e.getMessage() : "")).trim();
            }
        }
    }

    private long probeEndpointMeasuredMs(String urlStr, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            long startNs = SystemClock.elapsedRealtimeNanos();
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setRequestProperty("Connection", "keep-alive");
            conn.setRequestProperty("Accept-Encoding", "identity");
            conn.setRequestMethod("GET");
            int code = conn.getResponseCode();
            try {
                java.io.InputStream s = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
                if (s != null) {
                    byte[] buf = new byte[256];
                    while (s.read(buf) != -1) {
                        // Drain small response so persistent keep-alive socket pools cleanly
                    }
                    s.close();
                }
            } catch (Exception ignored) {}
            if (code >= 200 && code < 300) {
                return Math.max(1L, (SystemClock.elapsedRealtimeNanos() - startNs) / 1000000L);
            }
            conn.disconnect();
            return -1L;
        } catch (Exception e) {
            if (conn != null) { try { conn.disconnect(); } catch (Exception ignored) {} }
            return -1L;
        }
    }

    private void updateNativeEdgeEwma(int idx, long measuredMs) {
        if (idx < 0 || idx >= nativeEdgeEwmaMs.length || measuredMs <= 0L) return;
        long prev = nativeEdgeEwmaMs[idx];
        nativeEdgeEwmaMs[idx] = prev <= 0L ? measuredMs : ((prev * 65L + measuredMs * 35L) / 100L);
    }

    private int selectFastestBackupEdgeIdx(int excludeIdx) {
        int bestIdx = (excludeIdx + 1) % NATIVE_EDGE_URLS.length;
        long bestScore = Long.MAX_VALUE;
        for (int i = 0; i < NATIVE_EDGE_URLS.length; i++) {
            if (i == excludeIdx) continue;
            long ewma = nativeEdgeEwmaMs[i];
            long score = ewma > 0L ? ewma : 180L;
            if (score < bestScore) {
                bestScore = score;
                bestIdx = i;
            }
        }
        return bestIdx;
    }

    private void wakeNativeLoop() {
        sleepLock.lock();
        try {
            sleepCondition.signalAll();
        } finally {
            sleepLock.unlock();
        }
    }

    private void startNativeKeepAliveLoop() {
        if (nativeLoopRunning.getAndSet(true)) return;
        Thread t = new Thread(() -> {
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); } catch (Exception ignored) {}
            int cycleCount = 0;
            while (nativeLoopRunning.get() && shouldRun) {
                boolean wifiActive = isWifiActiveTransport();
                boolean mediaActive = isOtherMediaPlaying(getApplicationContext());
                boolean inBg = appInBackground;
                boolean weakNow = isWeakSignalNow();
                if (mediaActive) {
                    stopSilentAudioCarrier();
                    releaseWifiLockOnly();
                } else if (inBg && !weakNow) {
                    releaseWifiLockOnly();
                    startSilentAudioCarrier();
                } else {
                    acquireWifiLockIfNeeded();
                    startSilentAudioCarrier();
                }
                boolean isMax = boostEnabled && "maximum".equals(boostProfile);
                long sleepMs;
                if (mediaActive && !lastPrimaryOk) {
                    sleepMs = wifiActive ? 3500L : 4500L;
                } else if (mediaActive) {
                    sleepMs = wifiActive ? 12000L : 15000L;
                } else if (weakNow) {
                    sleepMs = wifiActive ? 1800L : 2400L;
                } else if (inBg && lastPrimaryOk) {
                    sleepMs = wifiActive ? 6000L : 8000L;
                } else if (isMax && "turbo".equals(keepAliveMode)) {
                    sleepMs = wifiActive ? 1500L : 2000L;
                } else if (isMax && "balanced".equals(keepAliveMode)) {
                    sleepMs = wifiActive ? 2000L : 2800L;
                } else if ("turbo".equals(keepAliveMode)) {
                    sleepMs = wifiActive ? 2200L : 3000L;
                } else if ("eco".equals(keepAliveMode)) {
                    sleepMs = wifiActive ? 4500L : 6000L;
                } else {
                    sleepMs = wifiActive ? 3000L : 4200L;
                }
                long tickStart = SystemClock.elapsedRealtime();
                boolean shouldStop = false;
                sleepLock.lock();
                try {
                    if (!nativeLoopRunning.get() || !shouldRun) {
                        shouldStop = true;
                    } else {
                        sleepCondition.await(sleepMs, TimeUnit.MILLISECONDS);
                    }
                } catch (InterruptedException ie) {
                    shouldStop = true;
                } finally {
                    sleepLock.unlock();
                }
                if (shouldStop || !nativeLoopRunning.get() || !shouldRun) break;
                boolean mediaNow = isOtherMediaPlaying(getApplicationContext());
                boolean inBgNow = appInBackground;
                boolean weakBeforeProbe = isWeakSignalNow();
                if (mediaNow) {
                    stopSilentAudioCarrier();
                    releaseWifiLockOnly();
                } else if (inBgNow && !weakBeforeProbe) {
                    releaseWifiLockOnly();
                }
                long nowElapsed = SystemClock.elapsedRealtime();
                long jsHb = lastJsHeartbeatElapsedMs;
                long stallThresholdMs = isMax ? 10000L : 15000L;
                if (inBgNow || jsHb == 0L || (nowElapsed - jsHb >= stallThresholdMs)) {
                    try {
                        if (cpuWakeLock != null && !cpuWakeLock.isHeld()) cpuWakeLock.acquire();
                    } catch (Exception ignored) {}
                    if (!mediaNow && (!inBgNow || weakBeforeProbe)) {
                        acquireWifiLockIfNeeded();
                    }
                    if (!hasActiveInternetTransport()) {
                        continue;
                    }
                    cycleCount++;
                    boolean was = nativeTakeoverActive;
                    nativeTakeoverActive = true;
                    if (!was) {
                        lastPromotedTakeoverMode = true;
                        refreshNotificationTakeoverState(true);
                    }
                    int probeTimeoutMs = weakBeforeProbe ? 2800 : 1800;
                    int primaryIdx = Math.max(0, Math.min(NATIVE_EDGE_URLS.length - 1, activeNativeEdgeIdx));
                    long bestMs = probeEndpointMeasuredMs(NATIVE_EDGE_URLS[primaryIdx], probeTimeoutMs);
                    long primaryMs = bestMs;
                    if (bestMs > 0L) {
                        updateNativeEdgeEwma(primaryIdx, bestMs);
                    }
                    long hedgeThresholdMs = mediaNow ? 900L : (weakBeforeProbe ? 220L : (isMax ? 240L : 420L));
                    if (primaryMs <= 0L || primaryMs > hedgeThresholdMs) {
                        int[] ordered = new int[NATIVE_EDGE_URLS.length - 1];
                        int oc = 0;
                        for (int i = 0; i < NATIVE_EDGE_URLS.length; i++) {
                            if (i != primaryIdx) ordered[oc++] = i;
                        }
                        for (int i = 0; i < oc - 1; i++) {
                            for (int j = i + 1; j < oc; j++) {
                                long si = nativeEdgeEwmaMs[ordered[i]] > 0L ? nativeEdgeEwmaMs[ordered[i]] : 180L;
                                long sj = nativeEdgeEwmaMs[ordered[j]] > 0L ? nativeEdgeEwmaMs[ordered[j]] : 180L;
                                if (sj < si) {
                                    int tmp = ordered[i];
                                    ordered[i] = ordered[j];
                                    ordered[j] = tmp;
                                }
                            }
                        }
                        int maxBackups = primaryMs <= 0L ? oc : 1;
                        boolean rescued = false;
                        for (int k = 0; k < Math.min(maxBackups, oc); k++) {
                            int bIdx = ordered[k];
                            long bMs = probeEndpointMeasuredMs(NATIVE_EDGE_URLS[bIdx], probeTimeoutMs);
                            if (bMs > 0L) {
                                updateNativeEdgeEwma(bIdx, bMs);
                                if (primaryMs <= 0L || bMs + 12L < primaryMs) {
                                    activeNativeEdgeIdx = bIdx;
                                    bestMs = bMs;
                                }
                                rescued = true;
                                break;
                            }
                        }
                        if (primaryMs <= 0L && !rescued && oc > 0 && nativeLoopRunning.get() && shouldRun) {
                            try {
                                Thread.sleep(220L);
                            } catch (InterruptedException ie) {
                                break;
                            }
                            int retryIdx = ordered[0];
                            long retryMs = probeEndpointMeasuredMs(NATIVE_EDGE_URLS[retryIdx], 3000);
                            if (retryMs > 0L) {
                                updateNativeEdgeEwma(retryIdx, retryMs);
                                activeNativeEdgeIdx = retryIdx;
                                bestMs = retryMs;
                            }
                        }
                    } else if (!mediaNow && (!inBgNow || weakBeforeProbe) && isMax && cycleCount % 3 == 0) {
                        int backupIdx = selectFastestBackupEdgeIdx(primaryIdx);
                        long backupMs = probeEndpointMeasuredMs(NATIVE_EDGE_URLS[backupIdx], probeTimeoutMs);
                        if (backupMs > 0L) {
                            updateNativeEdgeEwma(backupIdx, backupMs);
                        }
                    }
                    boolean prevWeakHold = weakSignalHold;
                    if (bestMs > 0L) {
                        lastPrimaryOk = true;
                        lastPrimaryMs = bestMs;
                        if (bestMs >= 300L) {
                            consecutiveNativeOk = 0;
                            weakSignalHold = true;
                        } else {
                            consecutiveNativeOk++;
                            if (bestMs < 240L && consecutiveNativeOk >= 2 && !isRssiWeak()) {
                                weakSignalHold = false;
                            }
                        }
                    } else {
                        lastPrimaryOk = false;
                        consecutiveNativeOk = 0;
                        weakSignalHold = true;
                    }
                    if (!mediaNow && (weakSignalHold || !inBgNow)) {
                        acquireWifiLockIfNeeded();
                    } else if (!mediaNow && inBgNow && !weakSignalHold) {
                        releaseWifiLockOnly();
                    }
                    if (prevWeakHold != weakSignalHold) {
                        refreshNotificationTakeoverState(nativeTakeoverActive);
                    }
                    long actualDelta = Math.max(1000L, Math.min(25000L, SystemClock.elapsedRealtime() - tickStart));
                    addNativeTakeoverActiveMs(getApplicationContext(), actualDelta);
                }
            }
            nativeLoopRunning.set(false);
        }, "SignalKeepAliveNativeLoop");
        t.setDaemon(true);
        nativeLoopThread = t;
        t.start();
    }

    private void stopNativeKeepAliveLoop() {
        nativeLoopRunning.set(false);
        wakeNativeLoop();
        if (nativeLoopThread != null) {
            try { nativeLoopThread.interrupt(); } catch (Exception ignored) {}
            nativeLoopThread = null;
        }
    }

    private void startSilentAudioCarrier() {
        // Android 12+ keeps foreground services alive cleanly without silent audio mixing overhead.
        // Never run silent USAGE_MEDIA AudioTrack while streaming video/music apps are playing.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S || isOtherMediaPlaying(getApplicationContext())) {
            stopSilentAudioCarrier();
            return;
        }
        synchronized (audioLockGuard) {
            if (isOtherMediaPlaying(getApplicationContext())) {
                stopSilentAudioCarrier();
                return;
            }
            try {
                if (silentAudioTrack != null && silentAudioTrack.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) return;
                stopSilentAudioCarrier();
                int sampleCount = 4000;
                short[] zeros = new short[sampleCount];
                int bufBytes = sampleCount * 2;
                AudioTrack track;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    track = new AudioTrack.Builder()
                        .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                        .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(8000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                        .setBufferSizeInBytes(bufBytes)
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .build();
                } else {
                    track = new AudioTrack(AudioManager.STREAM_MUSIC, 8000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes, AudioTrack.MODE_STATIC);
                }
                if (track.getState() == AudioTrack.STATE_INITIALIZED) {
                    track.write(zeros, 0, zeros.length);
                    track.setLoopPoints(0, sampleCount, -1);
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) track.setVolume(0f);
                    track.play();
                    silentAudioTrack = track;
                    ownSilentTrackPlaying = true;
                } else {
                    track.release();
                }
            } catch (Exception ignored) {}
        }
    }

    private void stopSilentAudioCarrier() {
        synchronized (audioLockGuard) {
            ownSilentTrackPlaying = false;
            try {
                if (silentAudioTrack != null) {
                    try { silentAudioTrack.pause(); } catch (Exception ignored) {}
                    try { silentAudioTrack.flush(); } catch (Exception ignored) {}
                    try { silentAudioTrack.release(); } catch (Exception ignored) {}
                }
            } catch (Exception ignored) {}
            silentAudioTrack = null;
        }
    }

    private boolean hasActiveInternetTransport() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Network active = cm.getActiveNetwork();
                if (active == null) return false;
                NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                return caps != null &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN));
            } else {
                @SuppressWarnings("deprecation") NetworkInfo info = cm.getActiveNetworkInfo();
                return info != null && info.isConnected();
            }
        } catch (Exception e) { return false; }
    }

    private boolean isWifiActiveTransport() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Network active = cm.getActiveNetwork();
                if (active == null) return false;
                NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
            } else {
                @SuppressWarnings("deprecation") NetworkInfo info = cm.getActiveNetworkInfo();
                return info != null && info.isConnected() && info.getType() == ConnectivityManager.TYPE_WIFI;
            }
        } catch (Exception e) { return false; }
    }

    public int getSignalStrengthDbm() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ConnectivityManager cm = (ConnectivityManager) getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    Network active = cm.getActiveNetwork();
                    NetworkCapabilities caps = active != null ? cm.getNetworkCapabilities(active) : null;
                    if (caps != null) {
                        int s = caps.getSignalStrength();
                        if (s > Integer.MIN_VALUE && s < 0) return s;
                    }
                }
            }
            if (isWifiActiveTransport()) {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    @SuppressWarnings("deprecation") int rssi = wm.getConnectionInfo() != null ? wm.getConnectionInfo().getRssi() : Integer.MIN_VALUE;
                    if (rssi >= -126 && rssi <= -1) return rssi;
                }
            }
        } catch (Exception ignored) {}
        return Integer.MIN_VALUE;
    }

    private boolean isRssiWeak() {
        int dbm = getSignalStrengthDbm();
        return dbm >= -126 && dbm <= -73;
    }

    private boolean isWeakSignalNow() {
        return weakSignalHold || !lastPrimaryOk || lastPrimaryMs >= 300L || isRssiWeak();
    }

    public boolean isWeakSignalHoldActive() {
        return isWeakSignalNow();
    }

    private void acquireWifiLockIfNeeded() {
        synchronized (wifiLockGuard) {
            boolean allowBgWeakHold = appInBackground && isWeakSignalNow();
            if (!shouldRun || !isWifiActiveTransport() || isOtherMediaPlaying(getApplicationContext()) || (appInBackground && !allowBgWeakHold)) { releaseWifiLockOnly(); return; }
            try {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null && wifiLock == null) {
                    @SuppressWarnings("deprecation") int mode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                    wifiLock = wm.createWifiLock(mode, "SignalStabilizerPro::WifiKeepAliveLock");
                    wifiLock.setReferenceCounted(false);
                    wifiLock.acquire();
                } else if (wifiLock != null && !wifiLock.isHeld()) {
                    wifiLock.acquire();
                }
            } catch (Exception ignored) {}
        }
    }

    private void releaseWifiLockOnly() {
        synchronized (wifiLockGuard) {
            try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Exception ignored) {}
            wifiLock = null;
        }
    }

    private void registerWifiStateCallback() {
        if (wifiNetworkCallback != null) return;
        ConnectivityManager cm = (ConnectivityManager) getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return;
        ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network n) { acquireWifiLockIfNeeded(); wakeNativeLoop(); }
            @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities c) {
                long now = SystemClock.elapsedRealtime();
                if (now - lastCapChangeMs < 5000L) return;
                lastCapChangeMs = now;
                acquireWifiLockIfNeeded();
            }
            @Override public void onLost(Network n) { acquireWifiLockIfNeeded(); wakeNativeLoop(); }
        };
        wifiNetworkCallback = cb;
        try {
            cm.registerNetworkCallback(new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), cb);
        } catch (Exception e) { wifiNetworkCallback = null; }
    }

    private void unregisterWifiStateCallback() {
        ConnectivityManager.NetworkCallback cb = wifiNetworkCallback;
        if (cb == null) return;
        wifiNetworkCallback = null;
        try {
            ConnectivityManager cm = (ConnectivityManager) getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) cm.unregisterNetworkCallback(cb);
        } catch (Exception ignored) {}
    }

    private void registerInternetStateCallback() {
        if (internetNetworkCallback != null) return;
        ConnectivityManager cm = (ConnectivityManager) getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return;
        ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network n) { acquireWifiLockIfNeeded(); wakeNativeLoop(); }
            @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities c) {
                long now = SystemClock.elapsedRealtime();
                if (now - lastCapChangeMs < 5000L) return;
                lastCapChangeMs = now;
                acquireWifiLockIfNeeded();
            }
            @Override public void onLost(Network n) { acquireWifiLockIfNeeded(); wakeNativeLoop(); }
        };
        internetNetworkCallback = cb;
        try {
            cm.registerNetworkCallback(new NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), cb);
        } catch (Exception e) { internetNetworkCallback = null; }
    }

    private void unregisterInternetStateCallback() {
        ConnectivityManager.NetworkCallback cb = internetNetworkCallback;
        if (cb == null) return;
        internetNetworkCallback = null;
        try {
            ConnectivityManager cm = (ConnectivityManager) getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) cm.unregisterNetworkCallback(cb);
        } catch (Exception ignored) {}
    }

    private void registerAudioPlaybackCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || audioPlaybackCallback != null) return;
        try {
            AudioManager am = (AudioManager) getApplicationContext().getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            AudioManager.AudioPlaybackCallback cb = new AudioManager.AudioPlaybackCallback() {
                @Override
                public void onPlaybackConfigChanged(java.util.List<AudioPlaybackConfiguration> configs) {
                    int activeMediaCount = 0;
                    for (AudioPlaybackConfiguration cfg : configs) {
                        AudioAttributes attrs = cfg.getAudioAttributes();
                        if (attrs == null) continue;
                        int usage = attrs.getUsage();
                        if (usage == AudioAttributes.USAGE_MEDIA || usage == AudioAttributes.USAGE_GAME) {
                            activeMediaCount++;
                        }
                    }
                    int ownCount = ownSilentTrackPlaying ? 1 : 0;
                    if (activeMediaCount > ownCount) {
                        stopSilentAudioCarrier();
                        releaseWifiLockOnly();
                    }
                }
            };
            am.registerAudioPlaybackCallback(cb, null);
            audioPlaybackCallback = cb;
        } catch (Exception ignored) {
            audioPlaybackCallback = null;
        }
    }

    private void unregisterAudioPlaybackCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        Object cb = audioPlaybackCallback;
        if (cb == null) return;
        audioPlaybackCallback = null;
        try {
            AudioManager am = (AudioManager) getApplicationContext().getSystemService(Context.AUDIO_SERVICE);
            if (am != null) am.unregisterAudioPlaybackCallback((AudioManager.AudioPlaybackCallback) cb);
        } catch (Exception ignored) {}
    }

    private void acquireLocks() {
        try {
            PowerManager pm = (PowerManager) getApplicationContext().getSystemService(Context.POWER_SERVICE);
            if (pm != null && cpuWakeLock == null) {
                cpuWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SignalStabilizerPro::CpuKeepAliveLock");
                cpuWakeLock.setReferenceCounted(false);
                cpuWakeLock.acquire();
            } else if (cpuWakeLock != null && !cpuWakeLock.isHeld()) {
                cpuWakeLock.acquire();
            }
        } catch (Exception ignored) {}
        registerAudioPlaybackCallback();
        registerWifiStateCallback();
        registerInternetStateCallback();
        acquireWifiLockIfNeeded();
        startSilentAudioCarrier();
    }

    private void releaseLocks() {
        stopNativeKeepAliveLoop();
        stopSilentAudioCarrier();
        unregisterAudioPlaybackCallback();
        unregisterInternetStateCallback();
        unregisterWifiStateCallback();
        try { if (cpuWakeLock != null && cpuWakeLock.isHeld()) cpuWakeLock.release(); } catch (Exception ignored) {}
        cpuWakeLock = null;
        releaseWifiLockOnly();
    }
}
