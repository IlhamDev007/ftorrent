package com.ftorrent.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.app.DownloadManager
import android.text.format.Formatter
import org.json.JSONObject

internal object TransferNotifications {
    private const val ACTIVE = "torrent_downloads"
    private const val COMPLETE = "torrent_completed"
    private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

    fun channels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannels(listOf(
            NotificationChannel(ACTIVE, "Torrent downloads", NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(COMPLETE, "Completed downloads", NotificationManager.IMPORTANCE_DEFAULT),
        ))
    }

    fun summary(context: Context, count: Int): Notification = builder(context, ACTIVE)
        .setContentTitle("Ftorrent").setContentText(if (count == 0) "Preparing downloads" else "$count active downloads")
        .setContentIntent(openApp(context)).setOngoing(true).setGroup("transfers").setGroupSummary(true).build()

    fun show(context: Context, job: JSONObject, fileUri: String?, folderUri: String?) {
        val id = job.getString("id")
        val phase = job.getString("status")
        val manager = context.getSystemService(NotificationManager::class.java)
        if (phase in setOf("cancelled", "selecting")) {
            manager.cancel(id, 2)
            return
        }
        val completed = phase == "completed"
        val files = job.getJSONArray("files")
        val name = if (files.length() == 1) files.getJSONObject(0).getString("path").substringAfterLast('/')
            else job.getString("name")
        val received = Formatter.formatFileSize(context, job.getLong("received"))
        val total = Formatter.formatFileSize(context, job.getLong("total"))
        val speed = Formatter.formatFileSize(context, job.getLong("downloadRate"))
        val eta = job.optLong("eta", -1L)
        val progress = job.getDouble("progress").toInt().coerceIn(0, 100)
        val status = when (phase) {
            "metadata" -> "Finding metadata"
            "waiting" -> "Waiting for peers"
            "saving" -> "Saving to storage"
            "error" -> "Needs attention"
            else -> phase.replaceFirstChar { it.uppercase() }
        }
        val detail = buildString {
            append(status)
            if (job.getLong("total") > 0) append(" · $progress% · $received / $total")
            if (job.getLong("downloadRate") > 0) append(" · $speed/s")
            if (eta > 0) append(" · ${if (eta < 60) "${eta}s" else "${(eta + 59) / 60}m"} remaining")
        }
        val notification = builder(context, if (completed) COMPLETE else ACTIVE)
            .setContentTitle(name).setContentText(detail).setStyle(Notification.BigTextStyle().bigText("$name\n$detail"))
            .setContentIntent(openApp(context)).setAutoCancel(completed || phase == "error")
        if (completed) {
            fileUri?.let { openFile(context, id, Uri.parse(it)) }?.let {
                notification.addAction(action("Open file", it))
            }
            notification.addAction(action("Open folder", openFolder(context, id, folderUri)))
        } else {
            notification.setGroup("transfers")
            if (phase !in setOf("paused", "error")) {
                notification.setProgress(100, progress, phase in setOf("metadata", "checking", "saving"))
                if (phase != "saving") notification.addAction(action("Pause", command(context, id, "pause")))
            } else notification.addAction(action("Resume", openApp(context, id)))
            if (phase != "saving") notification.addAction(action("Cancel", command(context, id, "cancel")))
            notification.addAction(action("Open Ftorrent", openApp(context)))
        }
        runCatching { manager.notify(id, 2, notification.build()) }
    }

    fun remove(context: Context, id: String) = context.getSystemService(NotificationManager::class.java).cancel(id, 2)

    fun builder(context: Context, channel: String) = Notification.Builder(context, channel)
        .setSmallIcon(R.drawable.ic_ftorrent).setColor(0xff007bff.toInt()).setOnlyAlertOnce(true)
        .setVisibility(Notification.VISIBILITY_PRIVATE)

    fun openApp(context: Context, resume: String? = null): PendingIntent = PendingIntent.getActivity(
        context, 0, Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP).apply {
                if (resume != null) {
                    action = Intent.ACTION_VIEW
                    data = Uri.Builder().scheme("ftorrent-internal").authority("resume").appendPath(resume).build()
                }
            }, FLAGS,
    )

    private fun openFile(context: Context, id: String, uri: Uri): PendingIntent? = runCatching {
        PendingIntent.getActivity(context, id.hashCode(), Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, context.contentResolver.getType(uri) ?: "application/octet-stream")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), FLAGS)
    }.getOrNull()

    private fun openFolder(context: Context, id: String, folderUri: String?): PendingIntent {
        val intent = if (folderUri == null) Intent(DownloadManager.ACTION_VIEW_DOWNLOADS) else {
            val tree = Uri.parse(folderUri)
            val folder = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                .putExtra(DocumentsContract.EXTRA_INITIAL_URI, folder)
        }
        return PendingIntent.getActivity(context, id.hashCode() xor 1, intent, FLAGS)
    }

    private fun command(context: Context, id: String, operation: String) = PendingIntent.getBroadcast(
        context, 0, Intent(context, TransferAction::class.java).setAction(operation)
            .setData(Uri.Builder().scheme("ftorrent-internal").authority("transfer").appendPath(id).build()), FLAGS,
    )

    private fun action(label: String, intent: PendingIntent) = Notification.Action.Builder(null, label, intent).build()
}

class TransferAction : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val operation = intent.action ?: return
        if (operation !in setOf("pause", "cancel")) return
        val id = intent.data?.lastPathSegment ?: return
        val pending = goAsync()
        (context.applicationContext as FtorrentApplication).torrents.request(
            "action", JSONObject().put("id", id).put("action", operation),
        ) { _, error ->
            if (error != null) TransferNotifications.remove(context, id)
            pending.finish()
        }
    }
}
