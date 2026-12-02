package com.zkkzr.locallichess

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
import android.os.IBinder
import android.os.PowerManager
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.NetworkInterface

class HostService : Service() {
    private var server: GameServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        showNotification()
        if (server == null) startServer()
        return START_NOT_STICKY
    }

    private fun showNotification() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Hosting", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        val notification = builder
            .setContentTitle("local-lichess")
            .setContentText("Hosting a game on port $PORT")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startServer() {
        val source = object : AssetSource {
            override fun open(path: String): InputStream? = try {
                assets.open(path)
            } catch (e: IOException) {
                null
            }
        }
        val engineFile = File(applicationInfo.nativeLibraryDir, "libstockfish.so")
        val hub = Hub({
            if (!engineFile.exists()) throw EngineUnavailable("Stockfish is not included in this build")
            UciEngine(listOf(engineFile.absolutePath))
        })
        val candidate = GameServer(PORT, source, hub) {
            addresses().joinToString(", ") { "$it:$PORT" }
        }
        try {
            candidate.begin()
        } catch (e: IOException) {
            lastError = e.message ?: "Could not start the server"
            hub.shutdown()
            stopSelf()
            return
        }
        server = candidate
        lastError = null
        running = true
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "local-lichess:host").apply { acquire() }
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "local-lichess:host").apply { acquire() }
    }

    override fun onDestroy() {
        running = false
        server?.end()
        server = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wifiLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    companion object {
        const val PORT = 3000
        private const val CHANNEL = "host"
        private const val NOTIFICATION_ID = 1

        @Volatile
        var running = false

        @Volatile
        var lastError: String? = null

        fun addresses(): List<String> {
            val found = ArrayList<String>()
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return found
                for (network in interfaces) {
                    if (!network.isUp || network.isLoopback) continue
                    for (address in network.inetAddresses) {
                        if (address is Inet4Address && address.isSiteLocalAddress) {
                            address.hostAddress?.let { found.add(it) }
                        }
                    }
                }
            } catch (e: Exception) {
            }
            return found
        }
    }
}
