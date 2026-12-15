package com.ftorrent.android

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.ContentValues
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.provider.MediaStore
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class TorrentSmoke : Instrumentation() {
    private lateinit var arguments: Bundle
    private var peakPeers = 0
    private var peakDownloadRate = 0

    override fun onCreate(arguments: Bundle) {
        super.onCreate(arguments)
        this.arguments = arguments
        start()
    }

    override fun onStart() {
        val report = Bundle()
        try {
            val mode = arguments.getString("mode")
            val result = if (mode == "update") {
                verifyUpdate()
            } else if (mode == "appearance" || mode == "layout") {
                verifyAppearance(mode)
            } else {
                verifyTransfer()
                when (arguments.getString("mode")) {
                    "connectivity" -> "Real transfer completed and SHA-256 matched. Peak connected peers: $peakPeers. Peak payload rate: $peakDownloadRate B/s."
                    "notification" -> "Pause, Resume and Cancel notification PendingIntents verified."
                    "background" -> "Transfer advanced while Android Settings was in the foreground and the screen was off. Published SHA-256 verified."
                    "checkpoint" -> "Saved a nonzero checkpoint for a paused real transfer."
                    "recover" -> "Restored the same nonzero checkpoint after restart; published SHA-256 verified."
                    else -> "Real torrent transfer, file selection and published SHA-256 verified."
                }
            }
            report.putString("stream", "\n$result\n")
            finish(Activity.RESULT_OK, report)
        } catch (failure: Throwable) {
            report.putString("stream", "\n" + failure.stackTraceToString())
            finish(Activity.RESULT_CANCELED, report)
        }
    }

    private fun openApp(): Pair<Activity, android.webkit.WebView> {
        val activity = startActivitySync(Intent(targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val root = activity.findViewById<android.view.ViewGroup>(android.R.id.content)
        val content = root.getChildAt(0) as android.view.ViewGroup
        return activity to (content.getChildAt(0) as android.webkit.WebView)
    }

    private fun javascript(view: android.webkit.WebView, source: String): String {
        val result = CompletableFuture<String>()
        runOnMainSync { view.evaluateJavascript(source) { result.complete(it) } }
        return result.get(5, TimeUnit.SECONDS)
    }

    private fun awaitUi(view: android.webkit.WebView, expression: String) {
        repeat(100) {
            if (javascript(view, expression) == "true") return
            Thread.sleep(150)
        }
        error("Timed out waiting for $expression")
    }

    @android.annotation.TargetApi(29)
    private fun screenshot(name: String) {
        if (arguments.getString("screenshots") != "true") return
        Thread.sleep(320)
        val resolver = targetContext.contentResolver
        val uri = requireNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.png")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/Ftorrent-QA")
        }))
        val image = checkNotNull(uiAutomation.takeScreenshot())
        try {
            requireNotNull(resolver.openOutputStream(uri)).use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            image.recycle()
        }
    }

    private fun verifyAppearance(mode: String): String {
        val (activity, view) = openApp()
        awaitUi(view, "Boolean(document.querySelector('.android-app .source-tabs'))")
        val sizes = javascript(view, """
            (() => {
                const brand = document.querySelector('.wordmark').getBoundingClientRect();
                const settings = document.querySelector('.android-settings-trigger').getBoundingClientRect();
                return brand.left >= 16 && innerWidth - settings.right >= 16 && settings.height >= 48 &&
                    document.documentElement.scrollWidth <= innerWidth && !document.querySelector('.connection');
            })()
        """.trimIndent())
        check(sizes == "true") { "Android header positioning or horizontal overflow check failed." }
        if (android.os.Build.VERSION.SDK_INT >= 30) runOnMainSync {
            val decor = activity.window.decorView
            val safe = decor.rootWindowInsets.getInsets(android.view.WindowInsets.Type.systemBars() or
                android.view.WindowInsets.Type.displayCutout())
            val location = IntArray(2)
            view.getLocationInWindow(location)
            check(location[0] >= safe.left && location[1] >= safe.top)
            check(location[0] + view.width <= decor.width - safe.right)
            check(location[1] + view.height <= decor.height - safe.bottom)
        }
        screenshot("01-main")
        javascript(view, "document.querySelector('.android-settings-trigger').click()")
        val installed = JSONObject.quote(targetContext.packageManager.getPackageInfo(targetContext.packageName, 0).versionName)
        awaitUi(view, """
            (() => {
                const dialog = document.querySelector('dialog[open]');
                if (!dialog) return false;
                const rect = dialog.getBoundingClientRect();
                return dialog.innerText.trim().replace(/\s+/g, ' ') === 'Settings App Version ' + $installed &&
                    dialog.querySelectorAll('button').length === 1 && rect.left >= 0 && rect.top >= 0 &&
                    rect.bottom <= innerHeight && rect.right <= innerWidth;
            })()
        """.trimIndent())
        screenshot("04-settings")
        shell("input keyevent KEYCODE_BACK")
        awaitUi(view, "!document.querySelector('dialog[open]')")
        if (mode == "layout") {
            val initialHeight = view.height
            val point = javascript(view, """
                (() => {
                    const field = document.querySelector('#magnet').getBoundingClientRect();
                    return [Math.round(field.left + field.width / 2), Math.round(field.top + field.height / 2)];
                })()
            """.trimIndent())
            val coordinates = JSONArray(point)
            val position = IntArray(2)
            view.getLocationOnScreen(position)
            val density = activity.resources.displayMetrics.density
            shell("input tap ${position[0] + (coordinates.getInt(0) * density).toInt()} ${position[1] + (coordinates.getInt(1) * density).toInt()}")
            repeat(40) {
                if (view.height < initialHeight) return@repeat
                Thread.sleep(150)
            }
            check(view.height < initialHeight) { "The keyboard did not resize the WebView." }
            awaitUi(view, "document.activeElement.id === 'magnet' && document.activeElement.getBoundingClientRect().bottom <= innerHeight")
            shell("input keyevent KEYCODE_BACK")
            repeat(40) {
                if (view.height == initialHeight) return@repeat
                Thread.sleep(150)
            }
            check(view.height == initialHeight) { "The WebView did not recover its height after keyboard dismissal." }
            return "Android safe insets, compact header, Settings, Back, and real keyboard resize verified."
        }
        val source = JSONObject.quote(requireNotNull(arguments.getString("source")))
        javascript(view, "document.querySelector('#source-tab-url').click()")
        awaitUi(view, "Boolean(document.querySelector('#url'))")
        javascript(view, """
            (() => {
                const field = document.querySelector('#url');
                Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set.call(field, $source);
                field.dispatchEvent(new Event('input', { bubbles: true }));
            })()
        """.trimIndent())
        awaitUi(view, "!document.querySelector('.start-button').disabled")
        screenshot("02-download-interface")
        javascript(view, "document.querySelector('.start-button').click()")
        awaitUi(view, "document.querySelector('dialog[open]')?.getAttribute('aria-label') === 'Select torrent files'")
        check(javascript(view, "document.querySelector('dialog[open]').innerText.includes('selected.bin')") == "true")
        javascript(view, """
            [...document.querySelectorAll('dialog[open] .file-select')]
                .find(row => row.innerText.includes('skip.bin')).querySelector('input').click()
        """.trimIndent())
        awaitUi(view, "document.querySelector('.selection-controls').innerText.includes('1 of 2 selected')")
        javascript(view, "document.querySelector('dialog[open] .primary').click()")
        awaitUi(view, """
            Boolean(document.querySelector('.status-downloading')) &&
                Number(document.querySelector('.download-card [role=progressbar]').getAttribute('aria-valuenow')) > 0 &&
                !document.querySelector('[title="Download speed"]').innerText.startsWith('0 B')
        """.trimIndent())
        screenshot("03-active-download")
        return "Real torrent URL, file selection, and live transfer UI verified on Android."
    }

    private fun verifyUpdate(): String {
        val variant = arguments.getString("case") ?: "valid"
        val candidate = File(targetContext.filesDir, requireNotNull(arguments.getString("candidate")))
        arguments.getString("candidateUrl")?.let { source ->
            val uri = URI(source)
            check(uri.scheme == "http" && uri.host == "127.0.0.1") { "The test APK server must be on loopback." }
            val connection = uri.toURL().openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 5_000
            connection.readTimeout = 10_000
            try {
                check(connection.responseCode == 200)
                connection.inputStream.use { input -> candidate.outputStream().use { input.copyTo(it) } }
            } finally { connection.disconnect() }
        }
        check(candidate.isFile) { "Copy the candidate APK to the app's files directory first." }
        val archive = checkNotNull(targetContext.packageManager.getPackageArchiveInfo(candidate.path, 0))
        val version = checkNotNull(archive.versionName)
        @Suppress("DEPRECATION")
        val code = if (android.os.Build.VERSION.SDK_INT >= 28) archive.longVersionCode else archive.versionCode.toLong()
        val tag = "android-v$version"
        val apkName = "Ftorrent-$version.apk"
        val checksum = MessageDigest.getInstance("SHA-256")
        candidate.inputStream().use { stream ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                checksum.update(buffer, 0, count)
            }
        }
        val actualHash = checksum.digest().joinToString("") { "%02x".format(it) }
        val publishedHash = if (variant == "checksum") "a".repeat(64) else actualHash
        val base = "https://github.com/IlhamDev007/ftorrent/releases/download/$tag/"
        fun asset(name: String, size: Long) = JSONObject().put("name", name).put("size", size)
            .put("browser_download_url", base + name)
        val metadata = JSONObject().put("schema", 1).put("applicationId", "com.ftorrent.android")
            .put("versionCode", if (variant == "old") 1 else code).put("versionName", version)
            .put("minSdk", 26).put("abis", JSONArray(listOf("x86_64", "arm64-v8a")))
            .put("apkFilename", apkName).put("sha256", publishedHash).toString().toByteArray()
        val release = JSONObject().put("draft", variant == "draft").put("prerelease", variant == "prerelease")
            .put("tag_name", tag).put("published_at", "2026-01-01T12:00:00Z")
            .put("body", "Verified test release notes.").put("assets", JSONArray(listOf(
                asset("ftorrent-android-release.json", metadata.size.toLong()), asset(apkName, candidate.length()),
            ))).toString().toByteArray()
        val application = targetContext.applicationContext as FtorrentApplication
        val prefs = application.getSharedPreferences("app_updates", android.content.Context.MODE_PRIVATE)
        prefs.edit().remove("next_release_check").remove("deferred_version").remove("deferred_until")
            .remove("available_release").commit()
        val offset = AtomicLong(0)
        val now = { System.currentTimeMillis() + offset.get() }
        val attempts = AtomicInteger(0)
        val field = FtorrentApplication::class.java.getDeclaredField("updates").apply { isAccessible = true }
        fun installUpdater(): AppUpdates = AppUpdates(application, now) { uri ->
            when {
                uri.host == "api.github.com" -> {
                    val attempt = attempts.incrementAndGet()
                    when {
                        variant == "offline" || (variant == "recovery" && attempt == 1) ->
                            throw java.io.IOException("Unavailable test connection")
                        variant == "rate" && attempt == 1 -> response(
                            uri, 0, status = 429, headers = mapOf("Retry-After" to "90"),
                        ) { byteArrayOf().inputStream() }
                        else -> response(uri, release.size.toLong()) { release.inputStream() }
                    }
                }
                uri.path.endsWith(".json") -> response(uri, metadata.size.toLong()) { metadata.inputStream() }
                else -> response(uri, candidate.length()) { candidate.inputStream() }
            }
        }.also { field.set(application, it) }
        fun approach(deadline: Long) {
            offset.addAndGet(deadline - now() - 10_000)
        }
        installUpdater()
        val startedAt = now()
        val (activity, webView) = openApp()
        fun state() = JSONObject(application.updates.snapshot)
        fun waitFor(vararg phases: String): JSONObject {
            repeat(200) {
                val current = state()
                if (current.getString("phase") in phases) return current
                Thread.sleep(150)
            }
            error("Unexpected updater state ${state()}")
        }
        if (variant in setOf("old", "draft", "prerelease", "offline")) {
            if (variant != "offline") waitFor("current")
            awaitUi(webView, "Boolean(document.querySelector('.android-settings-trigger') && !document.querySelector('dialog[open]'))")
            check(state().isNull("release") && state().isNull("message"))
            check(javascript(webView, "!document.querySelector('.android-update-dot')") == "true")
            return "Ignored $variant GitHub release metadata and left the Settings indicator hidden."
        }
        fun awaitPopup(view: android.webkit.WebView) = awaitUi(view, """
            (() => {
                const popup = document.querySelector('.android-update[open]');
                return Boolean(popup && popup.innerText.trim().replace(/\s+/g, ' ') ===
                    'Update Available $version Later Update Now' && popup.querySelectorAll('button').length === 2 &&
                    document.querySelectorAll('.android-update[open]').length === 1);
            })()
        """.trimIndent())
        if (variant == "recovery" || variant == "rate") {
            val interval = if (variant == "rate") 90_000L else 300_000L
            val due = (1..80).firstNotNullOfOrNull {
                val saved = prefs.getLong("next_release_check", 0)
                if (attempts.get() == 1 && saved in (startedAt + interval)..(now() + interval)) saved
                else {
                    Thread.sleep(100)
                    null
                }
            } ?: error("Expected retry delay $interval, attempts=" + attempts.get() +
                ", deadline=" + prefs.getLong("next_release_check", 0) + ", started=" + startedAt)
            awaitUi(webView, "Boolean(document.querySelector('.android-settings-trigger') && !document.querySelector('dialog[open]'))")
            check(state().isNull("message"))
            runOnMainSync { check(activity.moveTaskToBack(true)) }
            waitForIdleSync()
            approach(due)
            shell("am start -W -n com.ftorrent.android/.MainActivity")
            Thread.sleep(450)
            check(attempts.get() == 1) { "Resume retried before its deadline." }
            awaitPopup(webView)
            check(attempts.get() == 2) { "Expected exactly one automatic recovery request." }
            return "Silent startup failure, retry deadline, resume and automatic recovery verified ($variant)."
        }
        waitFor("available")
        awaitPopup(webView)
        screenshot("05-update-available")
        awaitUi(webView, "Boolean(document.querySelector('.android-update-dot'))")
        val fromSettings = variant in setOf("settings", "confirm")
        var updateView = webView
        if (variant == "later" || fromSettings) {
            javascript(webView, "document.querySelector('dialog[open] .secondary').click()")
            awaitUi(webView, "!document.querySelector('dialog[open]')")
            check(prefs.getLong("deferred_version", 0) == code)
            val deadline = prefs.getLong("deferred_until", 0)
            check(deadline - now() in 86_380_000L..86_400_000L) { "Later did not persist a 24-hour snooze." }
            runOnMainSync { activity.finish() }
            waitForIdleSync()
            if (!fromSettings) approach(deadline)
            val restartedUpdater = installUpdater()
            val (_, restarted) = openApp()
            updateView = restarted
            awaitUi(restarted, "Boolean(document.querySelector('.android-update-dot') && !document.querySelector('.android-update[open]'))")
            check(now() < deadline && prefs.getLong("deferred_until", 0) == deadline) { "The popup returned before the snooze expired." }
            if (!fromSettings) {
                awaitPopup(restarted)
                check(attempts.get() >= 3 && prefs.getLong("deferred_until", 0) == 0L) { "The expiry did not check and reveal the release." }
                return "Later snoozed for 24 hours, survived updater and Activity recreation, and automatically rechecked at expiry."
            }
            check(JSONObject(restartedUpdater.snapshot).getBoolean("deferred"))
            javascript(restarted, "document.querySelector('.android-settings-trigger').click()")
            awaitUi(restarted, """
                (() => {
                    const section = document.querySelector('.android-settings[open] .settings-update');
                    return Boolean(section && section.innerText.trim().replace(/\s+/g, ' ') ===
                        'Update Available $version Update Now' && !document.querySelector('.android-update[open]'));
                })()
            """.trimIndent())
            screenshot("06-snoozed-update-settings")
        }
        if (variant == "installer" || fromSettings) {
            javascript(updateView, "document.querySelector('dialog[open] .primary').click()")
        } else runOnMainSync { application.updates.download() }
        val status = waitFor("ready", "error")
        if (variant in setOf("checksum", "signer")) {
            check(status.getString("phase") == "error")
            check(status.getString("message") == "Could not download or verify the update. Try again.") { status.toString() }
            return "Update popup rendered and $variant APK rejected."
        }
        check(status.getString("phase") == "ready") { status.toString() }
        check(status.getLong("received") == candidate.length())
        requireNotNull(targetContext.contentResolver.openInputStream(
            Uri.parse("content://com.ftorrent.android.updates/update.apk"),
        )).use { check(it.read() == 0x50) }
        if (variant == "installer" || fromSettings) {
            repeat(60) {
                val installer = uiAutomation.rootInActiveWindow?.packageName?.toString().orEmpty()
                if (installer.endsWith("packageinstaller")) {
                    if (variant != "confirm") {
                        shell("input keyevent KEYCODE_BACK")
                    } else {
                        sendStatus(1, Bundle().apply { putString("stream", "Android's installer is ready for confirmation.") })
                        // Give the host time to accept the OS confirmation before instrumentation exits.
                        Thread.sleep(30_000)
                    }
                    return if (fromSettings) "Snoozed update persisted across recreation; Settings downloaded, verified, and opened the installer."
                    else "Update Now downloaded and verified the APK, then opened Android's confirmation screen."
                }
                Thread.sleep(150)
            }
            error("Android's confirmation screen did not appear after Update Now.")
        }
        return "Update popup, download, SHA-256, matching APK signer and installer content URI verified."
    }

    private fun response(
        uri: URI, size: Long, status: Int = 200, headers: Map<String, String> = emptyMap(), body: () -> InputStream,
    ) = object : HttpURLConnection(uri.toURL()) {
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun connect() = Unit
        override fun getResponseCode() = status
        override fun getHeaderField(name: String) = headers[name]
        override fun getContentLengthLong() = size
        override fun getInputStream() = body()
    }

    private fun verifyTransfer() {
        val source = requireNotNull(arguments.getString("source")) { "Pass a URL, magnet link or Base64 metadata with -e source." }
        val digest = requireNotNull(arguments.getString("sha256")) { "Pass the original file's SHA-256 with -e sha256." }
        val fileName = requireNotNull(arguments.getString("name64")).let { String(Base64.decode(it, Base64.DEFAULT)) }
        val type = arguments.getString("type") ?: "url"
        val mode = arguments.getString("mode")

        startActivitySync(Intent(targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val runner = (targetContext.applicationContext as FtorrentApplication).torrents
        runOnMainSync {
            targetContext.startForegroundService(Intent(targetContext, TransferService::class.java))
        }
        fun command(operation: String, data: JSONObject): Any? {
            val result = CompletableFuture<Any?>()
            runner.request(operation, data) { value, error ->
                if (error == null) result.complete(value) else result.completeExceptionally(IllegalStateException(error))
            }
            return result.get(45, TimeUnit.SECONDS)
        }

        val checkpoint = File(targetContext.filesDir, "test-transfer-checkpoint.json")
        val id: String
        val metadata: JSONObject
        if (mode == "recover") {
            val expected = JSONObject(checkpoint.readText())
            id = expected.getString("id")
            metadata = wait(runner, id, "paused")
            check(metadata.getLong("received") == expected.getLong("received") && metadata.getLong("received") > 0)
        } else {
            val added = command("add", JSONObject().put("source", type).put("value", source)) as JSONObject
            id = added.getString("id")
            metadata = wait(runner, id, "selecting")
        }
        val entries = metadata.getJSONArray("files")
        val wanted = (0 until entries.length()).map(entries::getJSONObject)
            .single { it.getString("path").substringAfterLast('/') == fileName }
        val index = wanted.getInt("index")
        val job = JSONObject().put("id", id)
        if (mode == "recover") command("action", job.put("action", "resume"))
        else command("select", job.put("indices", JSONArray(listOf(index))))
        if (mode == "checkpoint") {
            check(progressBeyond(runner, id, 0L) > 0)
            command("action", job.put("action", "pause"))
            checkpoint.writeText(wait(runner, id, "paused").toString())
            return
        }
        if (mode == "notification") {
            val manager = targetContext.getSystemService(android.app.NotificationManager::class.java)
            fun notificationAction(label: String) {
                repeat(80) {
                    val notification = manager.activeNotifications.firstOrNull { it.tag == id }?.notification
                    val action = notification?.actions?.firstOrNull { it.title.toString() == label }
                    if (action != null) {
                        action.actionIntent.send()
                        return
                    }
                    Thread.sleep(150)
                }
                error("Notification action $label was unavailable.")
            }
            notificationAction("Pause")
            wait(runner, id, "paused")
            notificationAction("Resume")
            wait(runner, id, "downloading", "waiting", "checking", "preparing")
            notificationAction("Cancel")
            wait(runner, id, "cancelled")
            return
        }
        if (mode == "background") {
            val started = progressBeyond(runner, id, 0L)
            shell("am start -W -a android.settings.SETTINGS")
            val background = progressBeyond(runner, id, started)
            val power = targetContext.getSystemService(PowerManager::class.java)
            try {
                shell("input keyevent KEYCODE_SLEEP")
                repeat(30) { if (power.isInteractive) Thread.sleep(100) }
                check(!power.isInteractive) { "Android did not turn the screen off." }
                progressBeyond(runner, id, background)
                check(!power.isInteractive) { "The screen woke during the background check." }
                wait(runner, id, "completed")
            } finally {
                shell("input keyevent KEYCODE_WAKEUP")
                shell("input keyevent KEYCODE_MENU")
            }
        } else wait(runner, id, "completed")
        val uri = command("open", job.put("index", index)) as String
        val hash = MessageDigest.getInstance("SHA-256")
        requireNotNull(targetContext.contentResolver.openInputStream(Uri.parse(uri))).use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                hash.update(buffer, 0, read)
            }
        }
        val actual = hash.digest().joinToString("") { "%02x".format(it) }
        check(actual.equals(digest, ignoreCase = true)) { "Expected $digest, downloaded $actual." }
        if (mode == "connectivity") {
            check(peakPeers > 0 && peakDownloadRate > 0) { "The transfer did not report connected peers and a real payload rate." }
        }
        if (mode == "recover") checkpoint.delete()
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }

    private fun progressBeyond(runner: TorrentRunner, id: String, previous: Long): Long {
        repeat(100) {
            val jobs = JSONObject(runner.snapshot).getJSONArray("transfers")
            val job = (0 until jobs.length()).map(jobs::getJSONObject).firstOrNull { it.getString("id") == id }
            val received = job?.getLong("received") ?: 0L
            if (received > previous) return received
            check(job?.getString("status") != "error") { job.toString() }
            Thread.sleep(300)
        }
        error("Transfer $id did not advance past $previous bytes.")
    }

    private fun wait(runner: TorrentRunner, id: String, vararg phases: String): JSONObject {
        var last: JSONObject? = null
        val seconds = arguments.getString("waitSeconds")?.toIntOrNull()?.coerceIn(1, 1_200) ?: 100
        repeat(seconds * 2) {
            val jobs = JSONObject(runner.snapshot).getJSONArray("transfers")
            last = (0 until jobs.length()).map(jobs::getJSONObject).firstOrNull { it.getString("id") == id }
            last?.let { job ->
                peakPeers = maxOf(peakPeers, job.getInt("peers"))
                peakDownloadRate = maxOf(peakDownloadRate, job.getInt("downloadRate"))
            }
            if (last?.getString("status") in phases) return requireNotNull(last)
            check(last?.getString("status") != "error") { last.toString() }
            Thread.sleep(500)
        }
        error("Timed out waiting for ${phases.joinToString()}: $last")
    }
}
