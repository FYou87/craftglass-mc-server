package com.craftglass.mcserver.runtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.craftglass.mcserver.R
import com.craftglass.mcserver.model.ServerStatus
import java.util.concurrent.atomic.AtomicLong

/**
 * Lightweight process-local bridge decoupling [MinecraftServerEngine] from [ServerForegroundService]
 * so notification updates and the "停止服务端" notification action stay in sync without memory leaks.
 */
object ServerServiceBridge {
    private val seqCounter = AtomicLong(0L)

    @Volatile
    var onStopRequested: (() -> Unit)? = null

    @Volatile
    internal var onNotificationUpdate: ((NotificationSnapshot) -> Unit)? = null

    @Volatile
    internal var startPending: Boolean = false

    @Volatile
    var lastSnapshot: NotificationSnapshot = NotificationSnapshot(status = ServerStatus.STOPPED)

    @Volatile
    var activeTunnelAddress: String? = null

    data class NotificationSnapshot(
        val serverName: String = "Minecraft 服务端",
        val status: ServerStatus = ServerStatus.STARTING,
        val onlinePlayers: Int = 0,
        val maxPlayers: Int = 20,
        val lanAddress: String? = null,
        val port: Int = 25565,
    )

    fun currentSeq(): Long = seqCounter.get()

    fun publishSnapshot(snapshot: NotificationSnapshot): Long {
        val seq = seqCounter.incrementAndGet()
        lastSnapshot = snapshot
        onNotificationUpdate?.invoke(snapshot)
        return seq
    }

    fun publishTunnelAddress(publicAddress: String?) {
        val normalized = publicAddress?.trim()?.takeIf { it.isNotEmpty() }
        if (activeTunnelAddress == normalized) return
        activeTunnelAddress = normalized
        val cur = lastSnapshot
        if (cur.status.isActive) {
            onNotificationUpdate?.invoke(cur)
        }
    }

    fun requestStop() {
        onStopRequested?.invoke()
    }
}

/**
 * Foreground service keeping the local Minecraft Java Server child process alive in the background,
 * holding a safe partial WakeLock + WifiLock, displaying live status & LAN address in the status bar,
 * and exposing a one-tap "停止服务端" notification action.
 */
class ServerForegroundService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var notificationManager: NotificationManager? = null
    private var isInForeground: Boolean = false

    @Volatile
    private var isDestroyed: Boolean = false

    private val snapshotListener: (ServerServiceBridge.NotificationSnapshot) -> Unit = { snapshot ->
        val task = Runnable {
            if (isDestroyed) return@Runnable
            if (!snapshot.status.isActive) {
                // Only stop immediately if startForeground() has already been satisfied; otherwise
                // let onStartCommand() promote first and then stop cleanly to avoid Android 8-15
                // ForegroundServiceDidNotStartInTimeException.
                if (isInForeground) {
                    stopSelfCleanly()
                }
            } else if (isInForeground) {
                updateNotification(snapshot)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run()
        } else {
            mainHandler.post(task)
        }
    }

    override fun onCreate() {
        super.onCreate()
        isDestroyed = false
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureNotificationChannel()
        ServerServiceBridge.onNotificationUpdate = snapshotListener
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_SERVER -> {
                val stoppingSnapshot = ServerServiceBridge.lastSnapshot.copy(
                    status = ServerStatus.STOPPING,
                )
                if (!isInForeground) {
                    promoteToForeground(buildNotification(stoppingSnapshot))
                } else {
                    updateNotification(stoppingSnapshot)
                }
                ServerServiceBridge.requestStop()
                if (!ServerServiceBridge.lastSnapshot.status.isActive) {
                    stopSelfCleanly()
                }
                return START_NOT_STICKY
            }

            ACTION_SHUTDOWN_SERVICE -> {
                if (!isInForeground) {
                    promoteToForeground(buildNotification(ServerServiceBridge.lastSnapshot))
                }
                stopSelfCleanly()
                return START_NOT_STICKY
            }
        }

        val effectiveSnapshot = resolveEffectiveSnapshot(intent)

        // Always satisfy startForeground() first for every startForegroundService() delivery,
        // even if the server already failed/stopped before onStartCommand() executed.
        if (!isInForeground) {
            promoteToForeground(buildNotification(effectiveSnapshot))
        }
        ServerServiceBridge.startPending = false

        if (!effectiveSnapshot.status.isActive) {
            stopSelfCleanly()
            return START_NOT_STICKY
        }

        updateNotification(effectiveSnapshot)
        acquireLocksSafely()

        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isDestroyed = true
        ServerServiceBridge.onNotificationUpdate = null
        ServerServiceBridge.startPending = false
        mainHandler.removeCallbacksAndMessages(null)
        isInForeground = false
        releaseLocksSafely()
        super.onDestroy()
    }

    private fun resolveEffectiveSnapshot(intent: Intent?): ServerServiceBridge.NotificationSnapshot {
        val latest = ServerServiceBridge.lastSnapshot
        val latestSeq = ServerServiceBridge.currentSeq()
        val intentSeq = intent?.getLongExtra(EXTRA_SNAPSHOT_SEQ, -1L) ?: -1L

        // If a newer snapshot (e.g. STOPPED/ERROR/RUNNING) was published while this Intent was
        // queued by ActivityManager, prefer the fresher in-memory snapshot instead of stale extras.
        if (intentSeq > 0L && intentSeq < latestSeq) {
            return latest
        }
        if (latestSeq > 0L && !latest.status.isActive) {
            return latest
        }

        if (intent == null || !intent.hasExtra(EXTRA_SERVER_STATUS)) {
            return latest
        }

        val fromIntent = ServerServiceBridge.NotificationSnapshot(
            serverName = intent.getStringExtra(EXTRA_SERVER_NAME) ?: latest.serverName,
            status = ServerStatus.entries.firstOrNull {
                it.name == intent.getStringExtra(EXTRA_SERVER_STATUS)
            } ?: latest.status,
            onlinePlayers = intent.getIntExtra(EXTRA_ONLINE_PLAYERS, latest.onlinePlayers),
            maxPlayers = intent.getIntExtra(EXTRA_MAX_PLAYERS, latest.maxPlayers),
            lanAddress = intent.getStringExtra(EXTRA_LAN_ADDRESS) ?: latest.lanAddress,
            port = intent.getIntExtra(EXTRA_PORT, latest.port),
        )
        ServerServiceBridge.lastSnapshot = fromIntent
        return fromIntent
    }

    private fun promoteToForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= 34 && applicationInfo.targetSdkVersion >= 34) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        isInForeground = true
    }

    private fun stopSelfCleanly() {
        releaseLocksSafely()
        isInForeground = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun ensureNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_server_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_server_desc)
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        notificationManager?.createNotificationChannel(channel)
    }

    private fun updateNotification(snapshot: ServerServiceBridge.NotificationSnapshot) {
        val manager = notificationManager ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(snapshot))
    }

    private fun buildNotification(snapshot: ServerServiceBridge.NotificationSnapshot): Notification {
        val title = when (snapshot.status) {
            ServerStatus.STARTING -> getString(R.string.notification_server_starting, snapshot.serverName)
            ServerStatus.RUNNING -> getString(
                R.string.notification_server_running,
                snapshot.serverName,
                snapshot.onlinePlayers,
            )
            ServerStatus.STOPPING -> getString(R.string.notification_server_stopping, snapshot.serverName)
            else -> snapshot.serverName
        }

        val endpoint = NetworkUtils.formatLanEndpoint(snapshot.lanAddress, snapshot.port)
        val tunnelAddr = ServerServiceBridge.activeTunnelAddress
        val contentText = when (snapshot.status) {
            ServerStatus.RUNNING -> if (!tunnelAddr.isNullOrBlank()) {
                "公网 $tunnelAddr · 局域网 $endpoint · 在线 ${snapshot.onlinePlayers}/${snapshot.maxPlayers}"
            } else {
                "局域网地址 $endpoint · 在线 ${snapshot.onlinePlayers}/${snapshot.maxPlayers}"
            }
            ServerStatus.STARTING -> "正在加载世界与模组 · 端口 ${snapshot.port}"
            ServerStatus.STOPPING -> "正在保存区块数据并安全退出..."
            else -> "端口 ${snapshot.port}"
        }

        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = launchIntent?.let {
            PendingIntent.getActivity(
                this,
                REQUEST_CODE_OPEN_APP,
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        val stopIntent = Intent(this, ServerForegroundService::class.java).apply {
            action = ACTION_STOP_SERVER
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            REQUEST_CODE_STOP_SERVER,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_server)
            .setContentTitle(title)
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

        if (contentPendingIntent != null) {
            builder.setContentIntent(contentPendingIntent)
        }

        if (snapshot.status != ServerStatus.STOPPING) {
            builder.addAction(
                0,
                getString(R.string.notification_action_stop),
                stopPendingIntent,
            )
        }

        return builder.build()
    }

    private fun acquireLocksSafely() {
        runCatching {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "CraftGlassMcServer::ServerWakeLock",
                ).apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) {
                // Acquire with 12-hour safety timeout so a crash can never leak a permanent wakelock
                wakeLock?.acquire(WAKELOCK_TIMEOUT_MS)
            }
        }

        runCatching {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "CraftGlassMcServer::ServerWifiLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        }
    }

    private fun releaseLocksSafely() {
        runCatching {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        }
        wakeLock = null

        runCatching {
            if (wifiLock?.isHeld == true) {
                wifiLock?.release()
            }
        }
        wifiLock = null
    }

    companion object {
        const val CHANNEL_ID = "craftglass_mc_server_channel"
        const val NOTIFICATION_ID = 25565

        const val ACTION_START_OR_UPDATE = "com.craftglass.mcserver.action.START_OR_UPDATE"
        const val ACTION_STOP_SERVER = "com.craftglass.mcserver.action.STOP_SERVER"
        const val ACTION_SHUTDOWN_SERVICE = "com.craftglass.mcserver.action.SHUTDOWN_SERVICE"

        const val EXTRA_SERVER_NAME = "extra_server_name"
        const val EXTRA_SERVER_STATUS = "extra_server_status"
        const val EXTRA_ONLINE_PLAYERS = "extra_online_players"
        const val EXTRA_MAX_PLAYERS = "extra_max_players"
        const val EXTRA_LAN_ADDRESS = "extra_lan_address"
        const val EXTRA_PORT = "extra_port"
        const val EXTRA_SNAPSHOT_SEQ = "extra_snapshot_seq"

        private const val REQUEST_CODE_OPEN_APP = 1001
        private const val REQUEST_CODE_STOP_SERVER = 1002
        private const val WAKELOCK_TIMEOUT_MS = 12L * 60L * 60L * 1000L

        fun startOrUpdate(
            context: Context,
            snapshot: ServerServiceBridge.NotificationSnapshot,
        ) {
            // If the foreground service is already running, publish directly in-process so
            // background player join/leave updates never re-invoke startForegroundService().
            if (ServerServiceBridge.onNotificationUpdate != null) {
                ServerServiceBridge.publishSnapshot(snapshot)
                return
            }
            val seq = ServerServiceBridge.publishSnapshot(snapshot)
            ServerServiceBridge.startPending = true
            val intent = Intent(context.applicationContext, ServerForegroundService::class.java).apply {
                action = ACTION_START_OR_UPDATE
                putExtra(EXTRA_SERVER_NAME, snapshot.serverName)
                putExtra(EXTRA_SERVER_STATUS, snapshot.status.name)
                putExtra(EXTRA_ONLINE_PLAYERS, snapshot.onlinePlayers)
                putExtra(EXTRA_MAX_PLAYERS, snapshot.maxPlayers)
                putExtra(EXTRA_LAN_ADDRESS, snapshot.lanAddress)
                putExtra(EXTRA_PORT, snapshot.port)
                putExtra(EXTRA_SNAPSHOT_SEQ, seq)
            }
            val launched = runCatching {
                ContextCompat.startForegroundService(context.applicationContext, intent)
            }.isSuccess
            if (!launched) {
                ServerServiceBridge.startPending = false
            }
        }

        fun stop(context: Context) {
            // Publish inactive snapshot so:
            // - if the service is already in foreground, snapshotListener stops it on Main thread;
            // - if startForegroundService() is still in flight (startPending == true), we MUST NOT
            //   call stopService() before onStartCommand() runs startForeground(), or Android 8-15
            //   can throw ForegroundServiceDidNotStartInTimeException. Instead onStartCommand()
            //   will see the inactive snapshot, call startForeground(), and stopSelfCleanly().
            val stopped = ServerServiceBridge.lastSnapshot.copy(
                status = ServerStatus.STOPPED,
                onlinePlayers = 0,
            )
            ServerServiceBridge.publishSnapshot(stopped)
            if (ServerServiceBridge.onNotificationUpdate == null && !ServerServiceBridge.startPending) {
                val intent = Intent(context.applicationContext, ServerForegroundService::class.java)
                runCatching {
                    context.applicationContext.stopService(intent)
                }
            }
        }
    }
}
