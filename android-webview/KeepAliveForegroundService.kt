package com.signalstabilizer.pro

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

/**
 * Native OS Foreground Service + Persistent Run Intent + PARTIAL_WAKE_LOCK + Wi-Fi-only WifiLock + Silent AudioTrack + Native 204 Takeover Loop.
 * - Uses specialUse on Android 14+ without silent AudioTrack overhead on Android 12+.
 * - Acquires WifiLock ONLY when TRANSPORT_WIFI is connected, app is in foreground, and no other media is playing.
 * - Runs an ultra-lightweight native HTTP 204 keep-alive loop when app is backgrounded or WebView JS timers are paused/reclaimed.
 */
class KeepAliveForegroundService : Service() {
    companion object {
        const val ACTION_START = "com.signalstabilizer.pro.action.START_KEEP_ALIVE"
        const val ACTION_STOP = "com.signalstabilizer.pro.action.STOP_KEEP_ALIVE"
        const val CHANNEL_ID = "signal_stabilizer_keepalive_v4"
        private const val SERVICE_ID = 7001
        private const val PREFS_NAME = "signal_stabilizer_native_prefs"
        private const val KEY_SHOULD_RUN = "should_run"
        private const val KEY_NOTIF_PERM_REQUESTED = "notif_perm_requested"
        private const val KEY_NATIVE_BG_MS = "native_bg_ms"
        private const val KEY_MODE = "keepalive_mode"
        private const val KEY_BOOST_PROFILE = "boost_profile"
        private const val KEY_BOOST_ENABLED = "boost_enabled"
        private const val MAX_NATIVE_BG_MS = 6L * 60L * 60L * 1000L

        @Volatile
        var shouldRun: Boolean = true

        @Volatile
        var lastJsHeartbeatElapsedMs: Long = 0L

        @Volatile
        var nativeTakeoverActive: Boolean = false

        @Volatile
        var appInBackground: Boolean = false

        @Volatile
        var ownSilentTrackPlaying: Boolean = false

        @Volatile
        var lastFgsError: String = ""

        fun hasRequestedNotifPermission(context: Context): Boolean =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_NOTIF_PERM_REQUESTED, false)

        fun markNotifPermissionRequested(context: Context) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_NOTIF_PERM_REQUESTED, true)
                .apply()
        }

        fun isNotificationChannelEnabled(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
            return try {
                val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return true
                val ch = mgr.getNotificationChannel(CHANNEL_ID) ?: return true
                ch.importance != NotificationManager.IMPORTANCE_NONE
            } catch (_: Exception) {
                true
            }
        }

        fun isNotificationActuallyPosted(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return isServiceForegroundActive()
            return try {
                val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
                mgr.activeNotifications.any { it.id == SERVICE_ID }
            } catch (_: Exception) {
                false
            }
        }

        fun isServiceForegroundActive(): Boolean =
            activeInstance?.isForegroundPromoted == true

        fun forceRepostNotification(context: Context) {
            if (!isDesiredRunning(context)) return
            val inst = activeInstance ?: return
            try {
                inst.ensureChannel()
                if (!inst.isForegroundPromoted) {
                    inst.promoteToForeground(nativeTakeoverActive)
                }
                val mgr = inst.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
                try {
                    mgr.notify(SERVICE_ID, inst.buildServiceNotification(nativeTakeoverActive, false))
                } catch (_: Exception) {
                    mgr.notify(SERVICE_ID, inst.buildServiceNotification(nativeTakeoverActive, true))
                }
            } catch (e: Exception) {
                lastFgsError = (e.javaClass.simpleName + ": " + (e.message ?: "")).trim()
            }
        }

        fun setAppInBackground(bg: Boolean) {
            val changed = bg != appInBackground
            appInBackground = bg
            activeInstance?.let { inst ->
                if (bg) {
                    inst.releaseWifiLockOnly()
                } else {
                    inst.acquireWifiLockIfNeeded()
                }
                if (changed) {
                    inst.wakeNativeLoop()
                }
            }
        }

        fun isOtherMediaPlaying(context: Context): Boolean {
            return try {
                val am = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                    ?: return false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    var activeMediaCount = 0
                    for (cfg in am.activePlaybackConfigurations) {
                        val usage = cfg.audioAttributes?.usage ?: continue
                        if (usage == AudioAttributes.USAGE_MEDIA || usage == AudioAttributes.USAGE_GAME) {
                            activeMediaCount++
                        }
                    }
                    val ownCount = if (ownSilentTrackPlaying) 1 else 0
                    activeMediaCount > ownCount
                } else {
                    if (ownSilentTrackPlaying) false else am.isMusicActive
                }
            } catch (_: Exception) {
                false
            }
        }

        @Volatile
        var keepAliveMode: String = "balanced"

        @Volatile
        var boostProfile: String = "maximum"

        @Volatile
        var boostEnabled: Boolean = true

        @Volatile
        private var activeInstance: KeepAliveForegroundService? = null

        fun isDesiredRunning(context: Context): Boolean {
            return try {
                val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                prefs.getBoolean(KEY_SHOULD_RUN, true)
            } catch (_: Exception) {
                shouldRun
            }
        }

        fun setDesiredRunning(context: Context, running: Boolean) {
            shouldRun = running
            try {
                context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_SHOULD_RUN, running)
                    .apply()
            } catch (_: Exception) {
            }
        }

        fun reportJsHeartbeat(running: Boolean) {
            if (running) {
                lastJsHeartbeatElapsedMs = SystemClock.elapsedRealtime()
                val wasTakeover = nativeTakeoverActive
                nativeTakeoverActive = false
                if (wasTakeover) {
                    activeInstance?.refreshNotificationTakeoverState(false)
                }
            }
        }

        fun consumeNativeTakeoverActiveMs(context: Context): Long {
            return try {
                val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val accrued = prefs.getLong(KEY_NATIVE_BG_MS, 0L).coerceIn(0L, MAX_NATIVE_BG_MS)
                if (accrued > 0L) {
                    prefs.edit().putLong(KEY_NATIVE_BG_MS, 0L).apply()
                }
                accrued
            } catch (_: Exception) {
                0L
            }
        }

        private fun addNativeTakeoverActiveMs(context: Context, deltaMs: Long) {
            if (deltaMs <= 0L) return
            try {
                val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val next = (prefs.getLong(KEY_NATIVE_BG_MS, 0L) + deltaMs).coerceAtMost(MAX_NATIVE_BG_MS)
                prefs.edit().putLong(KEY_NATIVE_BG_MS, next).apply()
            } catch (_: Exception) {
            }
        }

        fun loadKeepAliveProfile(context: Context) {
            try {
                val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val m = prefs.getString(KEY_MODE, "balanced")
                val p = prefs.getString(KEY_BOOST_PROFILE, "maximum")
                keepAliveMode = if (m == "eco" || m == "balanced" || m == "turbo") m else "balanced"
                boostProfile = if (p == "maximum" || p == "standard") p else "maximum"
                boostEnabled = prefs.getBoolean(KEY_BOOST_ENABLED, true)
            } catch (_: Exception) {
            }
        }

        fun setKeepAliveProfile(context: Context, mode: String?, profile: String?, enabled: Boolean) {
            val normMode = if (mode == "eco" || mode == "balanced" || mode == "turbo") mode else "balanced"
            val normProfile = if (profile == "maximum" || profile == "standard") profile else "maximum"
            keepAliveMode = normMode
            boostProfile = normProfile
            boostEnabled = enabled
            try {
                context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_MODE, normMode)
                    .putString(KEY_BOOST_PROFILE, normProfile)
                    .putBoolean(KEY_BOOST_ENABLED, enabled)
                    .apply()
            } catch (_: Exception) {
            }
            activeInstance?.let { inst ->
                inst.wakeNativeLoop()
                inst.refreshNotificationTakeoverState(nativeTakeoverActive)
            }
        }
    }

    inner class LocalBinder : Binder() {
        fun getService(): KeepAliveForegroundService = this@KeepAliveForegroundService
    }

    private val binder = LocalBinder()
    private var cpuWakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var silentAudioTrack: AudioTrack? = null
    private var audioPlaybackCallback: Any? = null
    private var wifiNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private var internetNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private val wifiLockGuard = Any()
    private val audioLockGuard = Any()
    private val sleepLock = ReentrantLock()
    private val sleepCondition = sleepLock.newCondition()
    private val nativeLoopRunning = AtomicBoolean(false)
    private var nativeLoopThread: Thread? = null
    private val nativeEdgeUrls = arrayOf(
        "https://www.gstatic.com/generate_204",
        "https://cp.cloudflare.com/generate_204",
        "https://connectivitycheck.gstatic.com/generate_204",
        "https://clients3.google.com/generate_204"
    )
    private val nativeEdgeEwmaMs = longArrayOf(0L, 0L, 0L, 0L)
    @Volatile
    private var activeNativeEdgeIdx = 0
    @Volatile
    private var lastCapChangeMs: Long = 0L
    @Volatile
    private var lastPrimaryOk: Boolean = true
    @Volatile
    private var lastPrimaryMs: Long = 0L
    @Volatile
    private var consecutiveNativeOk: Int = 0
    @Volatile
    private var weakSignalHold: Boolean = false
    @Volatile
    private var isForegroundPromoted = false
    @Volatile
    private var lastPromotedTakeoverMode = false
    private var cachedLargeIcon: Bitmap? = null

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        shouldRun = isDesiredRunning(this)
        loadKeepAliveProfile(this)
        try {
            System.setProperty("http.keepAlive", "true")
            System.setProperty("http.maxConnections", "4")
            System.setProperty("http.keepAliveDuration", "60000")
        } catch (_: Exception) {
        }
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            setDesiredRunning(this, false)
            isForegroundPromoted = false
            releaseLocks()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_START) {
            setDesiredRunning(this, true)
        } else {
            shouldRun = isDesiredRunning(this)
            if (!shouldRun) {
                isForegroundPromoted = false
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        }

        if (intent?.action == ACTION_START || !isForegroundPromoted || lastPromotedTakeoverMode != nativeTakeoverActive) {
            ensureChannel()
            promoteToForeground(nativeTakeoverActive)
        }
        acquireLocks()
        startNativeKeepAliveLoop()
        return START_STICKY
    }

    override fun onTimeout(startId: Int) {
        if (isDesiredRunning(this)) {
            try {
                promoteToForeground(nativeTakeoverActive)
                acquireLocks()
                startNativeKeepAliveLoop()
            } catch (_: Exception) {
                stopSelf(startId)
            }
        } else {
            stopSelf(startId)
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (isDesiredRunning(this)) {
            val restart = Intent(applicationContext, KeepAliveForegroundService::class.java).apply {
                action = ACTION_START
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    applicationContext.startForegroundService(restart)
                } else {
                    applicationContext.startService(restart)
                }
            } catch (_: Exception) {
            }
        }
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
        }
        releaseLocks()
        cachedLargeIcon = null
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "신호 안정화 백그라운드 엔진",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "화면이 꺼지거나 다른 앱을 사용 중일 때도 네트워크 유지 엔진이 중단되지 않도록 보호합니다."
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(true)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
                mgr.createNotificationChannel(ch)
            }
        }
    }

    private fun resolveSmallIconResId(): Int {
        val statIconId = resources.getIdentifier("ic_stat_signal_stabilizer", "drawable", packageName)
        if (statIconId != 0) return statIconId
        val appIconId = applicationInfo?.icon ?: 0
        if (appIconId != 0) return appIconId
        return android.R.drawable.stat_notify_sync
    }

    private fun resolveLargeIconBitmap(): Bitmap? {
        cachedLargeIcon?.takeIf { !it.isRecycled }?.let { return it }
        val candidates = intArrayOf(
            resources.getIdentifier("ic_signal_stabilizer_large", "drawable", packageName),
            applicationInfo?.icon ?: 0
        )
        for (resId in candidates) {
            if (resId == 0) continue
            try {
                val raw = BitmapFactory.decodeResource(resources, resId) ?: continue
                val argb = if (raw.config != Bitmap.Config.ARGB_8888) {
                    raw.copy(Bitmap.Config.ARGB_8888, false)?.also {
                        if (it !== raw) raw.recycle()
                    } ?: raw
                } else {
                    raw
                }
                val scaled = if (argb.width > 192 || argb.height > 192) {
                    Bitmap.createScaledBitmap(argb, 192, 192, true).also {
                        if (it !== argb) argb.recycle()
                    }
                } else {
                    argb
                }
                cachedLargeIcon = scaled
                return scaled
            } catch (_: Exception) {
            }
        }
        return null
    }

    fun refreshNotificationTakeoverState(takeoverMode: Boolean) {
        if (!isForegroundPromoted) return
        lastPromotedTakeoverMode = takeoverMode
        try {
            ensureChannel()
            val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            try {
                mgr.notify(SERVICE_ID, buildServiceNotification(takeoverMode, false))
            } catch (_: Exception) {
                mgr.notify(SERVICE_ID, buildServiceNotification(takeoverMode, true))
            }
        } catch (e: Exception) {
            lastFgsError = (e.javaClass.simpleName + ": " + (e.message ?: "")).trim()
        }
    }

    private fun buildServiceNotification(takeoverMode: Boolean, useFallbackIcon: Boolean = false): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val pendingIntent = PendingIntent.getActivity(this, 0, launchIntent, piFlags)

        val statusText = when {
            weakSignalHold && takeoverMode -> "약한 신호 집중 유지 작동 중 (끊김 방어 · 백그라운드)"
            weakSignalHold -> "약한 신호 집중 유지 활성화됨 (자동 우회 보호)"
            takeoverMode -> "백그라운드 네이티브 Wi-Fi·5G/LTE 신호 유지 중"
            else -> "Wi-Fi·5G/LTE 초강력 무중단 유지 활성화됨"
        }

        val smallIconRes = if (useFallbackIcon) android.R.drawable.stat_notify_sync else resolveSmallIconResId()
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setChannelId(CHANNEL_ID)
            .setSmallIcon(smallIconRes)
            .setColor(0xFF000000.toInt())
            .setContentTitle("신호 안정화기 Pro")
            .setContentText(statusText)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setShowWhen(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(pendingIntent)

        if (!useFallbackIcon) {
            resolveLargeIconBitmap()?.let { builder.setLargeIcon(it) }
        }
        return builder.build()
    }

    private fun promoteToForeground(takeoverMode: Boolean) {
        val candidates: IntArray = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                intArrayOf(
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                intArrayOf(
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            else -> intArrayOf(0)
        }
        var promoted = false
        var lastErr = ""
        var activeNotification = buildServiceNotification(takeoverMode, false)
        for (attemptFallback in booleanArrayOf(false, true)) {
            if (attemptFallback) {
                activeNotification = buildServiceNotification(takeoverMode, true)
            }
            for (fgsType in candidates) {
                try {
                    ServiceCompat.startForeground(this, SERVICE_ID, activeNotification, fgsType)
                    promoted = true
                    lastFgsError = ""
                    break
                } catch (e: Exception) {
                    lastErr = (e.javaClass.simpleName + ": " + (e.message ?: "")).trim()
                }
            }
            if (!promoted) {
                try {
                    startForeground(SERVICE_ID, activeNotification)
                    promoted = true
                    lastFgsError = ""
                } catch (e: Exception) {
                    lastFgsError = (e.javaClass.simpleName + ": " + (e.message ?: lastErr)).trim()
                }
            }
            if (promoted) break
        }
        if (promoted) {
            isForegroundPromoted = true
            lastPromotedTakeoverMode = takeoverMode
            try {
                val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                if (mgr != null && (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || mgr.areNotificationsEnabled())) {
                    try {
                        mgr.notify(SERVICE_ID, activeNotification)
                    } catch (_: Exception) {
                        mgr.notify(SERVICE_ID, buildServiceNotification(takeoverMode, true))
                    }
                }
            } catch (e: Exception) {
                lastFgsError = (e.javaClass.simpleName + ": " + (e.message ?: "")).trim()
            }
        }
    }

    private fun probeEndpointMeasuredMs(urlStr: String, timeoutMs: Int = 1800): Long {
        var conn: HttpURLConnection? = null
        return try {
            val startNs = SystemClock.elapsedRealtimeNanos()
            val url = URL(urlStr)
            conn = (url.openConnection() as? HttpURLConnection) ?: return -1L
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.setRequestProperty("Connection", "keep-alive")
            conn.setRequestProperty("Accept-Encoding", "identity")
            conn.requestMethod = "GET"
            val code = conn.responseCode
            try {
                val stream = if (code >= 400) conn.errorStream else conn.inputStream
                if (stream != null) {
                    val buf = ByteArray(256)
                    while (stream.read(buf) != -1) {
                        // Drain small response body so HTTP keep-alive socket returns cleanly to pool
                    }
                    stream.close()
                }
            } catch (_: Exception) {
            }
            if (code in 200..299) {
                ((SystemClock.elapsedRealtimeNanos() - startNs) / 1_000_000L).coerceAtLeast(1L)
            } else {
                conn.disconnect()
                -1L
            }
        } catch (_: Exception) {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
            -1L
        }
    }

    private fun updateNativeEdgeEwma(idx: Int, measuredMs: Long) {
        if (idx !in nativeEdgeEwmaMs.indices || measuredMs <= 0L) return
        val prev = nativeEdgeEwmaMs[idx]
        nativeEdgeEwmaMs[idx] = if (prev <= 0L) measuredMs else ((prev * 65L + measuredMs * 35L) / 100L)
    }

    private fun selectFastestBackupEdgeIdx(excludeIdx: Int): Int {
        var bestIdx = (excludeIdx + 1) % nativeEdgeUrls.size
        var bestScore = Long.MAX_VALUE
        for (i in nativeEdgeUrls.indices) {
            if (i == excludeIdx) continue
            val ewma = nativeEdgeEwmaMs[i]
            val score = if (ewma > 0L) ewma else 180L
            if (score < bestScore) {
                bestScore = score
                bestIdx = i
            }
        }
        return bestIdx
    }

    private fun wakeNativeLoop() {
        sleepLock.lock()
        try {
            sleepCondition.signalAll()
        } finally {
            sleepLock.unlock()
        }
    }

    private fun startNativeKeepAliveLoop() {
        if (nativeLoopRunning.getAndSet(true)) return
        val thread = Thread {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            } catch (_: Exception) {
            }
            var cycleCount = 0
            while (nativeLoopRunning.get() && shouldRun) {
                val wifiActive = isWifiActiveTransport()
                val mediaActive = isOtherMediaPlaying(applicationContext)
                val inBg = appInBackground
                val weakNow = isWeakSignalNow()
                if (mediaActive) {
                    stopSilentAudioCarrier()
                    releaseWifiLockOnly()
                } else if (inBg && !weakNow) {
                    releaseWifiLockOnly()
                    startSilentAudioCarrier()
                } else {
                    acquireWifiLockIfNeeded()
                    startSilentAudioCarrier()
                }
                val isMax = boostEnabled && boostProfile == "maximum"
                val sleepMs = when {
                    mediaActive && !lastPrimaryOk -> if (wifiActive) 3500L else 4500L
                    mediaActive -> if (wifiActive) 12000L else 15000L
                    weakNow -> if (wifiActive) 1800L else 2400L
                    inBg && lastPrimaryOk -> if (wifiActive) 6000L else 8000L
                    isMax && keepAliveMode == "turbo" -> if (wifiActive) 1500L else 2000L
                    isMax && keepAliveMode == "balanced" -> if (wifiActive) 2000L else 2800L
                    keepAliveMode == "turbo" -> if (wifiActive) 2200L else 3000L
                    keepAliveMode == "eco" -> if (wifiActive) 4500L else 6000L
                    else -> if (wifiActive) 3000L else 4200L
                }
                val tickStart = SystemClock.elapsedRealtime()
                var shouldStop = false
                sleepLock.lock()
                try {
                    if (!nativeLoopRunning.get() || !shouldRun) {
                        shouldStop = true
                    } else {
                        sleepCondition.await(sleepMs, TimeUnit.MILLISECONDS)
                    }
                } catch (_: InterruptedException) {
                    shouldStop = true
                } finally {
                    sleepLock.unlock()
                }
                if (shouldStop || !nativeLoopRunning.get() || !shouldRun) break

                val mediaNow = isOtherMediaPlaying(applicationContext)
                val inBgNow = appInBackground
                val weakBeforeProbe = isWeakSignalNow()
                if (mediaNow) {
                    stopSilentAudioCarrier()
                    releaseWifiLockOnly()
                } else if (inBgNow && !weakBeforeProbe) {
                    releaseWifiLockOnly()
                }
                val nowElapsed = SystemClock.elapsedRealtime()
                val jsHb = lastJsHeartbeatElapsedMs
                val stallThresholdMs = if (isMax) 10000L else 15000L
                val jsSilent = inBgNow || jsHb == 0L || (nowElapsed - jsHb >= stallThresholdMs)
                if (jsSilent) {
                    try {
                        if (cpuWakeLock?.isHeld == false) cpuWakeLock?.acquire()
                    } catch (_: Exception) {
                    }
                    if (!mediaNow && (!inBgNow || weakBeforeProbe)) {
                        acquireWifiLockIfNeeded()
                    }
                    if (!hasActiveInternetTransport()) {
                        continue
                    }
                    cycleCount++
                    val wasTakeover = nativeTakeoverActive
                    nativeTakeoverActive = true
                    if (!wasTakeover) {
                        lastPromotedTakeoverMode = true
                        refreshNotificationTakeoverState(true)
                    }
                    val probeTimeoutMs = if (weakBeforeProbe) 2800 else 1800
                    val primaryIdx = activeNativeEdgeIdx.coerceIn(0, nativeEdgeUrls.lastIndex)
                    var bestMs = probeEndpointMeasuredMs(nativeEdgeUrls[primaryIdx], probeTimeoutMs)
                    val primaryMs = bestMs
                    if (bestMs > 0L) {
                        updateNativeEdgeEwma(primaryIdx, bestMs)
                    }
                    val hedgeThresholdMs = when {
                        mediaNow -> 900L
                        weakBeforeProbe -> 220L
                        isMax -> 240L
                        else -> 420L
                    }
                    if (primaryMs <= 0L || primaryMs > hedgeThresholdMs) {
                        val orderedBackups = nativeEdgeUrls.indices
                            .filter { it != primaryIdx }
                            .sortedBy { idx ->
                                val e = nativeEdgeEwmaMs[idx]
                                if (e > 0L) e else 180L
                            }
                        val maxBackups = if (primaryMs <= 0L) orderedBackups.size else 1
                        var rescued = false
                        for (k in 0 until maxBackups.coerceAtMost(orderedBackups.size)) {
                            val bIdx = orderedBackups[k]
                            val bMs = probeEndpointMeasuredMs(nativeEdgeUrls[bIdx], probeTimeoutMs)
                            if (bMs > 0L) {
                                updateNativeEdgeEwma(bIdx, bMs)
                                if (primaryMs <= 0L || bMs + 12L < primaryMs) {
                                    activeNativeEdgeIdx = bIdx
                                    bestMs = bMs
                                }
                                rescued = true
                                break
                            }
                        }
                        if (primaryMs <= 0L && !rescued && nativeLoopRunning.get() && shouldRun) {
                            try {
                                Thread.sleep(220L)
                            } catch (_: InterruptedException) {
                                break
                            }
                            val retryIdx = orderedBackups.firstOrNull() ?: primaryIdx
                            val retryMs = probeEndpointMeasuredMs(nativeEdgeUrls[retryIdx], 3000)
                            if (retryMs > 0L) {
                                updateNativeEdgeEwma(retryIdx, retryMs)
                                activeNativeEdgeIdx = retryIdx
                                bestMs = retryMs
                            }
                        }
                    } else if (!mediaNow && (!inBgNow || weakBeforeProbe) && isMax && cycleCount % 3 == 0) {
                        val backupIdx = selectFastestBackupEdgeIdx(primaryIdx)
                        val backupMs = probeEndpointMeasuredMs(nativeEdgeUrls[backupIdx], probeTimeoutMs)
                        if (backupMs > 0L) {
                            updateNativeEdgeEwma(backupIdx, backupMs)
                        }
                    }
                    val prevWeakHold = weakSignalHold
                    if (bestMs > 0L) {
                        lastPrimaryOk = true
                        lastPrimaryMs = bestMs
                        if (bestMs >= 300L) {
                            consecutiveNativeOk = 0
                            weakSignalHold = true
                        } else {
                            consecutiveNativeOk++
                            if (bestMs < 240L && consecutiveNativeOk >= 2 && !isRssiWeak()) {
                                weakSignalHold = false
                            }
                        }
                    } else {
                        lastPrimaryOk = false
                        consecutiveNativeOk = 0
                        weakSignalHold = true
                    }
                    if (!mediaNow && (weakSignalHold || !inBgNow)) {
                        acquireWifiLockIfNeeded()
                    } else if (!mediaNow && inBgNow && !weakSignalHold) {
                        releaseWifiLockOnly()
                    }
                    if (prevWeakHold != weakSignalHold) {
                        refreshNotificationTakeoverState(nativeTakeoverActive)
                    }
                    val actualDelta = (SystemClock.elapsedRealtime() - tickStart).coerceIn(1000L, 25000L)
                    addNativeTakeoverActiveMs(applicationContext, actualDelta)
                }
            }
            nativeLoopRunning.set(false)
        }
        thread.name = "SignalKeepAliveNativeLoop"
        thread.isDaemon = true
        nativeLoopThread = thread
        thread.start()
    }

    private fun stopNativeKeepAliveLoop() {
        nativeLoopRunning.set(false)
        wakeNativeLoop()
        try {
            nativeLoopThread?.interrupt()
        } catch (_: Exception) {
        }
        nativeLoopThread = null
    }

    private fun startSilentAudioCarrier() {
        // Android 12+ keeps foreground services alive cleanly without silent audio mixing overhead.
        // Never run silent USAGE_MEDIA AudioTrack while streaming video/music apps are playing.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S || isOtherMediaPlaying(applicationContext)) {
            stopSilentAudioCarrier()
            return
        }
        synchronized(audioLockGuard) {
            if (isOtherMediaPlaying(applicationContext)) {
                stopSilentAudioCarrier()
                return
            }
            try {
                val existing = silentAudioTrack
                if (existing != null && existing.playState == AudioTrack.PLAYSTATE_PLAYING) return
                stopSilentAudioCarrier()
                val sampleCount = 4000
                val zeros = ShortArray(sampleCount)
                val bufferBytes = sampleCount * 2
                val track = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build()
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(8000)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build()
                        )
                        .setBufferSizeInBytes(bufferBytes)
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .build()
                } else {
                    @Suppress("DEPRECATION")
                    AudioTrack(
                        AudioManager.STREAM_MUSIC,
                        8000,
                        AudioFormat.CHANNEL_OUT_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufferBytes,
                        AudioTrack.MODE_STATIC
                    )
                }
                if (track.state == AudioTrack.STATE_INITIALIZED) {
                    track.write(zeros, 0, zeros.size)
                    track.setLoopPoints(0, sampleCount, -1)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        track.setVolume(0f)
                    }
                    track.play()
                    silentAudioTrack = track
                    ownSilentTrackPlaying = true
                } else {
                    track.release()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun stopSilentAudioCarrier() {
        synchronized(audioLockGuard) {
            ownSilentTrackPlaying = false
            try {
                silentAudioTrack?.let {
                    try { it.pause() } catch (_: Exception) {}
                    try { it.flush() } catch (_: Exception) {}
                    try { it.release() } catch (_: Exception) {}
                }
            } catch (_: Exception) {
            }
            silentAudioTrack = null
        }
    }

    private fun hasActiveInternetTransport(): Boolean {
        return try {
            val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val active = cm.activeNetwork ?: return false
                val caps = cm.getNetworkCapabilities(active) ?: return false
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
            } else {
                @Suppress("DEPRECATION")
                val info = cm.activeNetworkInfo
                @Suppress("DEPRECATION")
                info != null && info.isConnected
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun isWifiActiveTransport(): Boolean {
        return try {
            val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val active = cm.activeNetwork ?: return false
                val caps = cm.getNetworkCapabilities(active) ?: return false
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            } else {
                @Suppress("DEPRECATION")
                val info = cm.activeNetworkInfo
                @Suppress("DEPRECATION")
                info != null && info.isConnected && info.type == ConnectivityManager.TYPE_WIFI
            }
        } catch (_: Exception) {
            false
        }
    }

    fun getSignalStrengthDbm(): Int {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                val active = cm?.activeNetwork
                val caps = if (active != null) cm.getNetworkCapabilities(active) else null
                if (caps != null) {
                    val s = caps.signalStrength
                    if (s > Int.MIN_VALUE && s < 0) return s
                }
            }
            if (isWifiActiveTransport()) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                @Suppress("DEPRECATION")
                val rssi = wm?.connectionInfo?.rssi ?: Int.MIN_VALUE
                if (rssi in -126..-1) return rssi
            }
            Int.MIN_VALUE
        } catch (_: Exception) {
            Int.MIN_VALUE
        }
    }

    private fun isRssiWeak(): Boolean {
        val dbm = getSignalStrengthDbm()
        return dbm in -126..-73
    }

    private fun isWeakSignalNow(): Boolean {
        return weakSignalHold || !lastPrimaryOk || lastPrimaryMs >= 300L || isRssiWeak()
    }

    fun isWeakSignalHoldActive(): Boolean = isWeakSignalNow()

    private fun acquireWifiLockIfNeeded() {
        synchronized(wifiLockGuard) {
            val allowBgWeakHold = appInBackground && isWeakSignalNow()
            if (!shouldRun || !isWifiActiveTransport() || isOtherMediaPlaying(applicationContext) || (appInBackground && !allowBgWeakHold)) {
                releaseWifiLockOnly()
                return
            }
            try {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                if (wm != null && wifiLock == null) {
                    @Suppress("DEPRECATION")
                    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    wifiLock = wm.createWifiLock(mode, "SignalStabilizerPro::WifiKeepAliveLock").apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                } else if (wifiLock?.isHeld == false) {
                    wifiLock?.acquire()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun releaseWifiLockOnly() {
        synchronized(wifiLockGuard) {
            try {
                if (wifiLock?.isHeld == true) wifiLock?.release()
            } catch (_: Exception) {
            }
            wifiLock = null
        }
    }

    private fun registerWifiStateCallback() {
        if (wifiNetworkCallback != null) return
        val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                acquireWifiLockIfNeeded()
                wakeNativeLoop()
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastCapChangeMs < 5000L) return
                lastCapChangeMs = now
                acquireWifiLockIfNeeded()
            }

            override fun onLost(network: Network) {
                acquireWifiLockIfNeeded()
                wakeNativeLoop()
            }
        }
        wifiNetworkCallback = cb
        try {
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            cm.registerNetworkCallback(req, cb)
        } catch (_: Exception) {
            wifiNetworkCallback = null
        }
    }

    private fun unregisterWifiStateCallback() {
        val cb = wifiNetworkCallback ?: return
        wifiNetworkCallback = null
        try {
            val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }

    private fun registerInternetStateCallback() {
        if (internetNetworkCallback != null) return
        val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                acquireWifiLockIfNeeded()
                wakeNativeLoop()
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastCapChangeMs < 5000L) return
                lastCapChangeMs = now
                acquireWifiLockIfNeeded()
            }

            override fun onLost(network: Network) {
                acquireWifiLockIfNeeded()
                wakeNativeLoop()
            }
        }
        internetNetworkCallback = cb
        try {
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(req, cb)
        } catch (_: Exception) {
            internetNetworkCallback = null
        }
    }

    private fun unregisterInternetStateCallback() {
        val cb = internetNetworkCallback ?: return
        internetNetworkCallback = null
        try {
            val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }

    private fun registerAudioPlaybackCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || audioPlaybackCallback != null) return
        try {
            val am = applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val cb = object : AudioManager.AudioPlaybackCallback() {
                override fun onPlaybackConfigChanged(configs: List<android.media.AudioPlaybackConfiguration>) {
                    var activeMediaCount = 0
                    for (cfg in configs) {
                        val usage = cfg.audioAttributes?.usage ?: continue
                        if (usage == AudioAttributes.USAGE_MEDIA || usage == AudioAttributes.USAGE_GAME) {
                            activeMediaCount++
                        }
                    }
                    val ownCount = if (ownSilentTrackPlaying) 1 else 0
                    if (activeMediaCount > ownCount) {
                        stopSilentAudioCarrier()
                        releaseWifiLockOnly()
                    }
                }
            }
            am.registerAudioPlaybackCallback(cb, null)
            audioPlaybackCallback = cb
        } catch (_: Exception) {
            audioPlaybackCallback = null
        }
    }

    private fun unregisterAudioPlaybackCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val cb = audioPlaybackCallback ?: return
        audioPlaybackCallback = null
        try {
            val am = applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.unregisterAudioPlaybackCallback(cb as AudioManager.AudioPlaybackCallback)
        } catch (_: Exception) {
        }
    }

    private fun acquireLocks() {
        try {
            val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null && cpuWakeLock == null) {
                cpuWakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "SignalStabilizerPro::CpuKeepAliveLock"
                ).apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } else if (cpuWakeLock?.isHeld == false) {
                cpuWakeLock?.acquire()
            }
        } catch (_: Exception) {
        }

        registerAudioPlaybackCallback()
        registerWifiStateCallback()
        registerInternetStateCallback()
        acquireWifiLockIfNeeded()
        startSilentAudioCarrier()
    }

    private fun releaseLocks() {
        stopNativeKeepAliveLoop()
        stopSilentAudioCarrier()
        unregisterAudioPlaybackCallback()
        unregisterInternetStateCallback()
        unregisterWifiStateCallback()
        try {
            if (cpuWakeLock?.isHeld == true) cpuWakeLock?.release()
        } catch (_: Exception) {
        }
        cpuWakeLock = null
        releaseWifiLockOnly()
    }
}
