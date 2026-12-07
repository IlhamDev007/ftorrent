package com.ftorrent.android

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal data class Destination(val uri: String? = null, val label: String = "Downloads") {
    fun json() = JSONObject().put("uri", uri ?: JSONObject.NULL)
        .put("label", label).put("custom", uri != null)

    companion object {
        fun from(json: JSONObject) = Destination(
            if (json.isNull("uri")) null else json.optString("uri").ifBlank { null },
            json.optString("label", "Downloads"),
        )
    }
}

internal class DeviceStorage(private val context: Context) {
    private val resolver = context.contentResolver
    private val preferences = context.getSharedPreferences("download_location", Context.MODE_PRIVATE)
    private val storageManager = context.getSystemService(StorageManager::class.java)
    private val downloadsName = Environment.DIRECTORY_DOWNLOADS
    @Volatile var destination: Destination = Destination(
        preferences.getString("folder_uri", null), preferences.getString("folder_label", "Downloads") ?: "Downloads",
    )
        private set

    fun reset(): Destination = setDestination(Destination())

    fun pick(uri: Uri, flags: Int): Destination {
        val root = volumeName(uri)
        check(volumePath(root) != null) { "Choose an available folder on internal storage or an SD card." }
        val write = flags and android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        check(write != 0) { "The selected folder does not allow writing." }
        val granted = flags and (android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
            android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        resolver.takePersistableUriPermission(uri, granted)
        val label = DocumentsContract.getTreeDocumentId(uri).substringAfter(':').substringAfterLast('/')
            .ifBlank { if (root.equals("primary", true)) "Internal storage" else "SD card" }
        return setDestination(Destination(uri.toString(), label))
    }

    private fun setDestination(value: Destination): Destination {
        destination = value
        preferences.edit().putString("folder_uri", value.uri).putString("folder_label", value.label).apply()
        return value
    }

    private fun volumeName(uri: Uri): String {
        check(uri.authority == "com.android.externalstorage.documents" && DocumentsContract.isTreeUri(uri)) {
            "Choose a local folder on internal storage or an SD card."
        }
        return DocumentsContract.getTreeDocumentId(uri).substringBefore(':')
    }

    private fun volumePath(volume: String): File? {
        val primary = context.getExternalFilesDir(null)
        if (volume.equals("primary", true)) return primary
        return context.getExternalFilesDirs(null).filterNotNull().firstOrNull { path ->
            storageManager.getStorageVolume(path)?.uuid.equals(volume, ignoreCase = true)
        }
    }

    fun checkSpace(target: Destination, staged: Long, exported: Long, otherStaging: Long, otherPrimaryExports: Long, otherTargetExports: Long) {
        val tree = target.uri?.let(Uri::parse)
        val volume = tree?.let(::volumeName) ?: "primary"
        if (tree != null) {
            check(resolver.persistedUriPermissions.any { it.uri == tree && it.isWritePermission }) {
                "Folder access was lost. Choose a writable folder in the app."
            }
        } else if (Build.VERSION.SDK_INT < 29) {
            check(context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) {
                "Allow storage access or choose a folder before starting this download."
            }
        }
        val outputPath = volumePath(volume) ?: throw IOException("The destination storage is unavailable.")
        val primary = volume.equals("primary", true)
        val internalNeed = staged + otherStaging + otherPrimaryExports + if (primary) exported else 0L
        val outputNeed = if (primary) internalNeed else exported + otherTargetExports
        check(StatFs(context.filesDir.path).availableBytes >= internalNeed &&
            StatFs(outputPath.path).availableBytes >= outputNeed) {
            "There is not enough free storage for the selected files and the temporary download."
        }
    }

    fun volumeOf(target: Destination): String = target.uri?.let { volumeName(Uri.parse(it)) } ?: "primary"

    fun publish(target: Destination, source: File, name: String, size: Long, checkActive: () -> Unit): String? {
        checkActive()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"
        return when {
            target.uri != null -> publishToTree(Uri.parse(target.uri), source, name, size, checkActive)
            Build.VERSION.SDK_INT >= 29 -> publishToMediaStore(source, name, mime, size, checkActive)
            else -> publishLegacy(source, name, mime, size, checkActive)
        }
    }

    private fun publishToTree(tree: Uri, source: File, name: String, size: Long, checkActive: () -> Unit): String {
        val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val uri = DocumentsContract.createDocument(resolver, root, "application/octet-stream", ".ftorrent-${UUID.randomUUID()}.part")
            ?: throw IOException("Android could not create $name in the chosen folder.")
        val finished: Uri
        try {
            copyToUri(source, uri, size, checkActive)
            checkActive()
            finished = DocumentsContract.renameDocument(resolver, uri, name)
                ?: throw IOException("Android could not publish $name in the chosen folder.")
        } catch (failure: Exception) {
            runCatching { DocumentsContract.deleteDocument(resolver, uri) }
            throw failure
        }
        return finished.toString()
    }

    private fun publishToMediaStore(source: File, name: String, mime: String, size: Long, checkActive: () -> Unit): String {
        if (Build.VERSION.SDK_INT < 29) throw IOException("MediaStore Downloads requires Android 10.")
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, downloadsName)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Android could not create $name in Downloads.")
        try {
            copyToUri(source, uri, size, checkActive)
            val published = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            check(resolver.update(uri, published, null, null) == 1) { "Android could not publish $name." }
        } catch (failure: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw failure
        }
        return uri.toString()
    }

    private fun copyToUri(source: File, uri: Uri, size: Long, checkActive: () -> Unit) {
        val copied = resolver.openOutputStream(uri, "w")?.use { copy(source, it, size, checkActive) }
        check(copied == size) { "Could not write the complete file to the selected storage." }
    }

    private fun copy(source: File, output: OutputStream, size: Long, checkActive: () -> Unit): Long {
        checkActive()
        if (size == 0L) return 0L
        return source.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            var copied = 0L
            while (true) {
                checkActive()
                val count = input.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
                copied += count
            }
            copied
        }
    }

    @Suppress("DEPRECATION")
    private fun publishLegacy(source: File, name: String, mime: String, size: Long, checkActive: () -> Unit): String? {
        val folder = Environment.getExternalStoragePublicDirectory(downloadsName)
        check(folder.isDirectory || folder.mkdirs()) { "The public Downloads folder is unavailable." }
        var output = File(folder, name)
        var suffix = 1
        while (!output.createNewFile()) {
            val extension = name.substringAfterLast('.', "")
            val stem = name.substringBeforeLast('.', name)
            output = File(folder, "$stem (${suffix++})${if (extension.isNotEmpty()) ".$extension" else ""}")
        }
        try {
            val copied = output.outputStream().use { copy(source, it, size, checkActive) }
            check(copied == size) { "Could not write the complete file to Downloads." }
        } catch (failure: Exception) {
            output.delete()
            throw failure
        }
        val scanned = CountDownLatch(1)
        var uri: Uri? = null
        MediaScannerConnection.scanFile(context, arrayOf(output.path), arrayOf(mime)) { _, value ->
            uri = value
            scanned.countDown()
        }
        scanned.await(4, TimeUnit.SECONDS)
        return uri?.toString()
    }
}
