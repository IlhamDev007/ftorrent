package com.ftorrent.android

import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock

class TransferService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val runner get() = (application as FtorrentApplication).torrents
    private val manager get() = getSystemService(NotificationManager::class.java)
    private val connectivity get() = getSystemService(ConnectivityManager::class.java)
    private lateinit var wakeLock: PowerManager.WakeLock
    private var lastBusy = 0L
    private var foreground = false
    private var lastCount = -1
    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { runner.networkAvailable() }
    }
    private val tick = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            if (runner.busy) {
                lastBusy = now
                if (!wakeLock.isHeld) wakeLock.acquire(10 * 60 * 1000L)
            } else if (wakeLock.isHeld) wakeLock.release()
            if (runner.activeCount != lastCount) {
                lastCount = runner.activeCount
                manager.notify(ID, TransferNotifications.summary(this@TransferService, lastCount))
            }
            if (now - lastBusy > 4_000L) finishService()
            else handler.postDelayed(this, 1_000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        TransferNotifications.channels(this)
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:transfers").apply { setReferenceCounted(false) }
        runCatching { connectivity.registerDefaultNetworkCallback(network) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastBusy = SystemClock.elapsedRealtime()
        try {
            startForeground(ID, TransferNotifications.summary(this, runner.activeCount))
            foreground = true
            if (intent?.action == RECOVER) runner.recoverInterrupted()
            handler.removeCallbacks(tick)
            handler.post(tick)
        } catch (failure: RuntimeException) {
            android.util.Log.w("Ftorrent", "Android denied foreground download time", failure)
            runner.foregroundStopped()
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTimeout(startId: Int, fgsType: Int) {
        runner.foregroundStopped()
        finishService()
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        runCatching { connectivity.unregisterNetworkCallback(network) }
        if (wakeLock.isHeld) wakeLock.release()
        if (foreground) runner.foregroundStopped()
        super.onDestroy()
    }

    private fun finishService() {
        handler.removeCallbacks(tick)
        foreground = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    companion object {
        internal const val RECOVER = "com.ftorrent.android.RECOVER"
        private const val ID = 1
    }
}
