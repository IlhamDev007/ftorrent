package com.ftorrent.android

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.StatFs
import android.os.SystemClock
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.Executors

private const val REPOSITORY = "IlhamDev007/ftorrent"
private const val METADATA = "ftorrent-android-release.json"
private const val MAX_APK = 300L * 1024 * 1024
private const val UPDATE_CHECK_INTERVAL = 60 * 60_000L
private const val UPDATE_RETRY_INTERVAL = 5 * 60_000L
private const val RATE_LIMIT_RETRY_INTERVAL = 30 * 60_000L
private const val UPDATE_REMINDER_INTERVAL = 24 * 60 * 60_000L

private class ReleaseRateLimited(val retryAfter: Long) : IOException("GitHub rate limited the update check.")
private val VERSION = Regex("[0-9]+\\.[0-9]+\\.[0-9]+")
private val HASH = Regex("[a-fA-F0-9]{64}")

internal data class Release(
    val code: Long, val version: String, val size: Long, val hash: String, val url: URI,
) {
    fun json() = JSONObject().put("version", version).put("size", size)

    fun cachedJson() = json().put("code", code).put("hash", hash).toString()
}

internal class AppUpdates(
    private val context: Context,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val connect: (URI) -> HttpURLConnection = { it.toURL().openConnection() as HttpURLConnection },
) {
    private val prefs = context.getSharedPreferences("app_updates", Context.MODE_PRIVATE)
    private val worker = Executors.newSingleThreadExecutor()
    private val installed = context.packageManager.getPackageInfo(context.packageName, signatureFlags())
    private val directory = File(context.cacheDir, "updates")
    private val apk = File(directory, "update.apk")
    private var latest = cachedRelease()
    private var phase = if (latest == null) "idle" else "available"
    private var message: String? = null
    private var downloaded = 0L
    private var checking = false
    private var deferredCode = prefs.getLong("deferred_version", 0)
    private var deferredUntil = prefs.getLong("deferred_until", 0)
    private var pending: Release? = null
    private var generation = 0
    private var running = false
    @Volatile var snapshot = "{}"
        private set

    init {
        directory.mkdirs()
        directory.listFiles()?.forEach(File::delete)
        if (latest == null) prefs.edit().remove("available_release").apply()
        publish()
    }

    private fun cachedRelease(): Release? = runCatching {
        val record = JSONObject(prefs.getString("available_release", null) ?: return null)
        val code = record.getLong("code")
        val version = record.getString("version")
        val size = record.getLong("size")
        val hash = record.getString("hash")
        if (code <= versionCode(installed) || !VERSION.matches(version) || size !in 1..MAX_APK || !HASH.matches(hash)) {
            return null
        }
        Release(code, version, size, hash, releaseAssetUri("android-v$version", "Ftorrent-$version.apk"))
    }.getOrNull()

    private fun reminderDelay(now: Long, code: Long? = latest?.code): Long =
        (deferredUntil - now).takeIf { code == deferredCode && it in 1..UPDATE_REMINDER_INTERVAL } ?: 0

    // A snoozed version stays hidden until a fresh successful check confirms it.
    private fun isDeferred(code: Long?): Boolean = code == deferredCode && deferredUntil > 0

    @Synchronized private fun publish() {
        snapshot = JSONObject().put("version", installed.versionName).put("phase", phase)
            .put("message", message ?: JSONObject.NULL).put("received", downloaded)
            .put("deferred", isDeferred(latest?.code)).put("release", latest?.json() ?: JSONObject.NULL).toString()
    }

    @Synchronized fun later() {
        deferredCode = latest?.code ?: return
        deferredUntil = nowMillis() + UPDATE_REMINDER_INTERVAL
        prefs.edit().putLong("deferred_version", deferredCode).putLong("deferred_until", deferredUntil).apply()
        publish()
    }

    @Synchronized fun check(): Long {
        val now = nowMillis()
        val reminder = reminderDelay(now, deferredCode)
        val wakeAfter = if (reminder > 0) minOf(reminder, UPDATE_CHECK_INTERVAL) else UPDATE_CHECK_INTERVAL
        if (checking || phase == "downloading") return minOf(wakeAfter, UPDATE_RETRY_INTERVAL)
        if (phase == "ready" && !isDeferred(latest?.code)) return wakeAfter
        val untilNextCheck = prefs.getLong("next_release_check", 0) - now
        if (untilNextCheck in 1..UPDATE_REMINDER_INTERVAL) return minOf(wakeAfter, untilNextCheck)

        checking = true
        prefs.edit().putLong("next_release_check", now + UPDATE_RETRY_INTERVAL).apply()
        worker.execute {
            val result = runCatching(::fetchRelease)
            synchronized(this) {
                checking = false
                val completedAt = nowMillis()
                val changes = prefs.edit()
                val interval = result.fold(
                    onSuccess = { release ->
                        val remaining = reminderDelay(completedAt, deferredCode)
                        if (remaining == 0L && deferredUntil > 0) {
                            deferredCode = 0L
                            deferredUntil = 0L
                            changes.remove("deferred_version").remove("deferred_until")
                        }
                        when {
                            remaining > 0 -> minOf(remaining, UPDATE_CHECK_INTERVAL)
                            release == null -> UPDATE_CHECK_INTERVAL
                            else -> UPDATE_RETRY_INTERVAL
                        }
                    },
                    onFailure = { (it as? ReleaseRateLimited)?.retryAfter ?: UPDATE_RETRY_INTERVAL },
                )
                result.onSuccess { release ->
                    changes.putString("available_release", release?.cachedJson())
                    if (release != null && release == latest) return@onSuccess
                    latest = release
                    phase = if (release == null) "current" else "available"
                    message = null
                    downloaded = 0
                }
                changes.putLong("next_release_check", completedAt + interval).apply()
                publish()
            }
        }
        return minOf(wakeAfter, UPDATE_RETRY_INTERVAL)
    }

    @Synchronized fun download() {
        check(!running && !checking && phase != "downloading") { "The update is temporarily unavailable. Try again shortly." }
        val release = checkNotNull(latest) { "The update is no longer available." }
        phase = "downloading"
        message = null
        downloaded = 0
        pending = release
        publish()
        val scheduled = Build.VERSION.SDK_INT >= 34 && scheduleUpdate(context, release.size)
        if (!scheduled) startPending({}, {})
    }

    @Synchronized fun startPending(progress: (Int) -> Unit, done: () -> Unit): Boolean {
        val release = pending ?: return false
        val ticket = ++generation
        pending = null
        running = true
        worker.execute {
            val part = File(directory, "update.part.apk")
            val result = runCatching {
                check(StatFs(directory.path).availableBytes >= release.size) { "Free storage space before updating." }
                val digest = MessageDigest.getInstance("SHA-256")
                val now = SystemClock.elapsedRealtime()
                var lastUpdate = now
                var count = 0L
                read(release.url, release.size, now + 15 * 60_000L) { connection ->
                    part.outputStream().use { sink ->
                        connection.inputStream.use { source ->
                            val buffer = ByteArray(128 * 1024)
                            while (true) {
                                synchronized(this) { check(ticket == generation) { "Download stopped." } }
                                check(SystemClock.elapsedRealtime() - now < 15 * 60_000L) { "The APK download timed out." }
                                val read = source.read(buffer)
                                if (read < 0) break
                                count += read
                                check(count <= release.size) { "The APK is larger than its published size." }
                                sink.write(buffer, 0, read)
                                digest.update(buffer, 0, read)
                                val time = SystemClock.elapsedRealtime()
                                if (time - lastUpdate >= 500 || count == release.size) {
                                    synchronized(this) {
                                        if (ticket == generation) {
                                            downloaded = count
                                            publish()
                                            progress((100 * count / release.size).toInt())
                                        }
                                    }
                                    lastUpdate = time
                                }
                            }
                        }
                    }
                }
                check(count == release.size && digest.digest().hex().equals(release.hash, true)) {
                    "The APK checksum did not match the release."
                }
                verify(part, release)
                synchronized(this) {
                    check(ticket == generation) { "Download stopped." }
                    apk.delete()
                    check(part.renameTo(apk)) { "Could not save the verified update." }
                }
            }
            part.delete()
            synchronized(this) {
                running = false
                if (ticket == generation) {
                    phase = if (result.isSuccess) "ready" else "error"
                    message = if (result.isFailure) "Could not download or verify the update. Try again." else null
                    publish()
                    done()
                }
            }
        }
        return true
    }

    @Synchronized fun stop() {
        generation++
        pending = null
        phase = "error"
        message = "Android stopped the update download. Try again when connected."
        publish()
    }

    @Synchronized fun installerApk(): File? = apk.takeIf { phase == "ready" && it.isFile }

    @Synchronized fun installFailed() {
        message = "Android could not install the update. Try again."
        publish()
    }

    private fun verify(file: File, release: Release) {
        val candidate = context.packageManager.getPackageArchiveInfo(file.path, signatureFlags())
            ?: error("Android could not verify the APK.")
        check(candidate.packageName == context.packageName && versionCode(candidate) == release.code &&
            candidate.versionName == release.version && candidate.applicationInfo?.minSdkVersion?.let {
                it <= Build.VERSION.SDK_INT
            } == true) { "The APK package, version or Android compatibility does not match the release." }
        val expected = signers(installed)
        check(expected.isNotEmpty() && signers(candidate) == expected) {
            "The APK is signed with a different key from the installed Ftorrent app."
        }
    }

    private fun fetchRelease(): Release? {
        val api = URI("https://api.github.com/repos/$REPOSITORY/releases/latest")
        val info = read(api, 2 * 1024 * 1024, SystemClock.elapsedRealtime() + 20_000, allowMissing = true) {
            json(it, 2 * 1024 * 1024)
        } ?: return null
        if (info.getBoolean("draft") || info.getBoolean("prerelease")) return null
        val tag = info.getString("tag_name")
        if (!tag.startsWith("android-v") || !VERSION.matches(tag.removePrefix("android-v"))) return null
        val assets = info.getJSONArray("assets")
        val byName = (0 until assets.length()).map(assets::getJSONObject).associateBy { it.getString("name") }
        val metadata = byName[METADATA] ?: return null
        val version = tag.removePrefix("android-v")
        val metaUrl = assetUrl(metadata, tag, METADATA)
        val values = read(metaUrl, 64 * 1024, SystemClock.elapsedRealtime() + 20_000) { json(it, 64 * 1024) }!!
        check(values.getInt("schema") == 1 && values.getString("applicationId") == context.packageName &&
            values.getString("versionName") == version) { "The Android release metadata is invalid." }
        val code = values.getLong("versionCode")
        val minSdk = values.getInt("minSdk")
        val supported = values.getJSONArray("abis")
        val abis = (0 until supported.length()).map(supported::getString)
        if (code <= versionCode(installed) || minSdk > Build.VERSION.SDK_INT ||
            Build.SUPPORTED_ABIS.none(abis::contains)) return null
        val name = values.getString("apkFilename")
        check(name == "Ftorrent-$version.apk") { "The release APK filename is invalid." }
        val asset = byName[name] ?: error("The release is missing its APK.")
        val size = asset.getLong("size")
        val hash = values.getString("sha256")
        check(size in 1..MAX_APK && hash.matches(HASH)) { "The release APK size or checksum is invalid." }
        val githubDigest = asset.optString("digest")
        if (githubDigest.isNotBlank() && githubDigest != "null") {
            check(githubDigest.equals("sha256:$hash", true)) { "GitHub's APK digest differs from the release metadata." }
        }
        return Release(code, version, size, hash, assetUrl(asset, tag, name))
    }

    private fun releaseAssetUri(tag: String, name: String) =
        URI("https://github.com/$REPOSITORY/releases/download/$tag/$name")

    private fun assetUrl(asset: JSONObject, tag: String, name: String): URI {
        val expected = releaseAssetUri(tag, name)
        check(URI(asset.getString("browser_download_url")) == expected) { "The GitHub asset URL is unexpected." }
        return expected
    }

    private fun json(connection: HttpURLConnection, max: Int): JSONObject = JSONObject(connection.inputStream.use {
        val data = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (true) {
            val count = it.read(buffer)
            if (count < 0) break
            check(data.size() + count <= max) { "GitHub response was too large." }
            data.write(buffer, 0, count)
        }
        data.toString("UTF-8")
    })

    private fun <T> read(start: URI, max: Long, deadline: Long, allowMissing: Boolean = false,
                         consume: (HttpURLConnection) -> T): T? {
        var uri = start
        repeat(5) { hop ->
            check(uri.scheme == "https" && uri.userInfo == null && uri.port == -1 && uri.host in setOf(
                "api.github.com", "github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com",
            )) { "GitHub returned an unsupported redirect." }
            check(SystemClock.elapsedRealtime() < deadline) { "GitHub request timed out." }
            val connection = connect(uri)
            try {
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.connectTimeout = 8_000
                connection.readTimeout = 8_000
                connection.setRequestProperty("User-Agent", "Ftorrent-Android")
                connection.setRequestProperty("Accept-Encoding", "identity")
                if (uri.host == "api.github.com") connection.setRequestProperty("Accept", "application/vnd.github+json")
                when (val status = connection.responseCode) {
                    301, 302, 303, 307, 308 -> {
                        val next = connection.getHeaderField("Location")
                        check(next != null && hop < 4) { "GitHub redirected too many times." }
                        uri = uri.resolve(next)
                    }
                    404 -> if (allowMissing) return null else throw IOException("The release asset is unavailable.")
                    200 -> {
                        check(connection.contentLengthLong <= max) { "GitHub response exceeded its size limit." }
                        return consume(connection)
                    }
                    403, 429 -> {
                        if (uri.host == "api.github.com") {
                            val now = nowMillis()
                            val retryAfter = connection.getHeaderField("Retry-After")?.toLongOrNull()
                                ?.coerceIn(0, UPDATE_REMINDER_INTERVAL / 1000)?.times(1000)
                                ?: (connection.getHeaderFieldDate("Retry-After", 0) - now).takeIf { it > 0 }
                            val rateLimitReset = if (connection.getHeaderField("X-RateLimit-Remaining") == "0") {
                                connection.getHeaderField("X-RateLimit-Reset")?.toLongOrNull()
                                    ?.let { (it - now / 1000).coerceIn(0, UPDATE_REMINDER_INTERVAL / 1000) * 1000 }
                            } else null
                            val delay = maxOf(retryAfter ?: 0, rateLimitReset ?: 0)
                            throw ReleaseRateLimited(
                                if (delay > 0) delay.coerceIn(60_000, UPDATE_REMINDER_INTERVAL) else RATE_LIMIT_RETRY_INTERVAL,
                            )
                        }
                        throw IOException("GitHub returned HTTP $status.")
                    }
                    else -> throw IOException("GitHub returned HTTP $status.")
                }
            } finally { connection.disconnect() }
        }
        error("GitHub request did not complete.")
    }

    @Suppress("DEPRECATION")
    private fun signatureFlags() = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
        else PackageManager.GET_SIGNATURES

    @Suppress("DEPRECATION")
    private fun signers(info: PackageInfo) = (if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners
        else info.signatures).orEmpty().map { MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).hex() }.toSet()

    @Suppress("DEPRECATION")
    private fun versionCode(info: PackageInfo) = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
}

@android.annotation.TargetApi(34)
private fun scheduleUpdate(context: Context, bytes: Long): Boolean = runCatching {
    val request = JobInfo.Builder(UpdateJob.ID, ComponentName(context, UpdateJob::class.java))
        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setEstimatedNetworkBytes(bytes, 0)
        .setUserInitiated(true).build()
    context.getSystemService(JobScheduler::class.java).schedule(request) == JobScheduler.RESULT_SUCCESS
}.getOrDefault(false)

class UpdateJob : JobService() {
    private val updates get() = (application as FtorrentApplication).updates

    @android.annotation.TargetApi(34)
    override fun onStartJob(params: JobParameters): Boolean {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Ftorrent updates", NotificationManager.IMPORTANCE_LOW))
        fun notification(value: Int) = TransferNotifications.builder(this, CHANNEL).setContentTitle("Downloading Ftorrent update")
            .setProgress(100, value, value == 0).setContentText("$value%").setContentIntent(TransferNotifications.openApp(this)).build()
        setNotification(params, ID, notification(0), JOB_END_NOTIFICATION_POLICY_REMOVE)
        val active = updates.startPending({ manager.notify(ID, notification(it)) }, {
            android.os.Handler(mainLooper).post { jobFinished(params, false) }
        })
        if (!active) manager.cancel(ID)
        return active
    }

    override fun onStopJob(params: JobParameters): Boolean {
        updates.stop()
        return false
    }

    companion object {
        const val ID = 410
        private const val CHANNEL = "app_updates"
    }
}
