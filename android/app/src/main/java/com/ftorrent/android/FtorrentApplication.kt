package com.ftorrent.android

import android.app.Application

class FtorrentApplication : Application() {
    internal lateinit var torrents: TorrentRunner
        private set
    internal lateinit var updates: AppUpdates
        private set
    private var recoveryPending = true

    internal fun takeRecovery(): Boolean {
        if (!recoveryPending) return false
        recoveryPending = false
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val history = getSystemService(android.app.ActivityManager::class.java)
                .getHistoricalProcessExitReasons(packageName, 0, 1)
            if (history.firstOrNull()?.reason in setOf(
                    android.app.ApplicationExitInfo.REASON_USER_REQUESTED,
                    android.app.ApplicationExitInfo.REASON_USER_STOPPED,
                )) return false
        }
        return true
    }

    override fun onCreate() {
        super.onCreate()
        torrents = TorrentRunner(this)
        updates = AppUpdates(this)
    }
}
