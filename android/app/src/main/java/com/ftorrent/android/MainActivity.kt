package com.ftorrent.android

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.provider.Settings
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.window.OnBackInvokedDispatcher
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.IOException
import kotlin.math.roundToInt

class MainActivity : Activity() {
    private val runner get() = (application as FtorrentApplication).torrents
    private val updates get() = (application as FtorrentApplication).updates
    private lateinit var web: WebView
    private var pickerReply: ((Any?, String?) -> Unit)? = null
    private var fileReply: ValueCallback<Array<Uri>>? = null
    private var pendingSelection: (() -> Unit)? = null
    private var pendingPermissionReply: ((Any?, String?) -> Unit)? = null
    private var resumed = false
    private val updateTimer = Handler(android.os.Looper.getMainLooper())
    private val checkForUpdates = object : Runnable {
        override fun run() {
            updates.check()
            updateTimer.postDelayed(this, UPDATE_CHECK_INTERVAL)
        }
    }

    @Suppress("SetJavaScriptEnabled", "DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val background = Color.rgb(3, 7, 18)
        window.statusBarColor = background
        window.navigationBarColor = background
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        WebView.setWebContentsDebuggingEnabled(applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        web = WebView(this).apply {
            setBackgroundColor(background)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.textZoom = (resources.configuration.fontScale * 100).roundToInt()
            settings.allowFileAccess = false
            settings.allowContentAccess = true
            settings.setSupportMultipleWindows(false)
            settings.javaScriptCanOpenWindowsAutomatically = false
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse =
                    assetResponse(request.url)
            }
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    webView: WebView, callback: ValueCallback<Array<Uri>>, parameters: FileChooserParams,
                ): Boolean {
                    fileReply?.onReceiveValue(null)
                    fileReply = callback
                    try {
                        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "*/*"
                            putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                        }, TORRENT_PICKER)
                    } catch (failure: RuntimeException) {
                        callback.onReceiveValue(null)
                        fileReply = null
                    }
                    return true
                }
            }
            addJavascriptInterface(Bridge(), "FtorrentAndroid")
        }
        val content = FrameLayout(this).apply {
            setBackgroundColor(background)
            addView(web, FrameLayout.LayoutParams(-1, -1))
        }
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.setSystemBarsAppearance(0,
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS)
            content.setOnApplyWindowInsetsListener { view, insets ->
                val system = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                val keyboard = insets.getInsets(WindowInsets.Type.ime())
                view.setPadding(system.left, system.top, system.right, maxOf(system.bottom, keyboard.bottom))
                WindowInsets.CONSUMED
            }
        }
        setContentView(content)
        content.requestApplyInsets()
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) {
                dispatchBack { moveTaskToBack(true) }
            }
        }
        web.loadUrl("https://$APP_HOST/")
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        checkForUpdates.run()
    }

    override fun onPause() {
        resumed = false
        updateTimer.removeCallbacks(checkForUpdates)
        super.onPause()
    }

    override fun onPostResume() {
        super.onPostResume()
        val path = intent?.data?.takeIf {
            it.scheme == "ftorrent-internal" && it.authority == "resume"
        }?.lastPathSegment
        if (path != null) {
            intent.setData(null)
            startTransfer("action", JSONObject().put("id", path).put("action", "resume")) { _, failure ->
                if (failure != null) android.widget.Toast.makeText(this, failure, android.widget.Toast.LENGTH_LONG).show()
            }
        } else if ((application as FtorrentApplication).takeRecovery()) {
            runner.hasInterrupted { interrupted ->
                if (interrupted) runOnUiThread {
                    if (!isDestroyed && resumed) runCatching {
                        startForegroundService(Intent(this, TransferService::class.java).setAction(TransferService.RECOVER))
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    @Deprecated("Required for Android 8 and dialog Back handling")
    @SuppressLint("GestureBackNavigation")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        dispatchBack { super.onBackPressed() }
    }

    private fun dispatchBack(fallback: () -> Unit) {
        web.evaluateJavascript("""
            (() => {
                const dialog = document.querySelector('dialog[open]');
                if (!dialog) return false;
                dialog.dispatchEvent(new Event('cancel', { cancelable: true }));
                return true;
            })()
        """.trimIndent()) { handled ->
            if (handled != "true" && !isFinishing && !isDestroyed) fallback()
        }
    }

    private fun assetResponse(uri: Uri): WebResourceResponse {
        val path = uri.path.orEmpty().trim('/')
        if (uri.scheme != "https" || uri.host != APP_HOST || uri.port != -1 ||
            path.split('/').any { it == "." || it == ".." || it.contains('\\') }) {
            return WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))
        }
        val name = path.ifBlank { "index.html" }
        val type = when (name.substringAfterLast('.')) {
            "html" -> "text/html"
            "js" -> "text/javascript"
            "css" -> "text/css"
            "svg" -> "image/svg+xml"
            "woff2" -> "font/woff2"
            "png" -> "image/png"
            "ico" -> "image/x-icon"
            else -> "application/octet-stream"
        }
        return try {
            val input = assets.open("web/$name")
            WebResourceResponse(type, if (type.startsWith("text/")) "UTF-8" else null, 200, "OK",
                mapOf("Content-Security-Policy" to "default-src 'self'; connect-src 'none'; frame-src 'none'; " +
                    "object-src 'none'; base-uri 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; " +
                    "img-src 'self' data:; font-src 'self'"), input)
        } catch (_: IOException) {
            WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
        }
    }

    inner class Bridge {
        @JavascriptInterface
        fun snapshot(): String = runner.snapshot

        @JavascriptInterface
        fun updateSnapshot(): String = updates.snapshot

        @JavascriptInterface
        fun request(id: Int, operation: String, json: String) {
            val reply: (Any?, String?) -> Unit = { value, failure ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        val message = JSONObject()
                            .put("value", value ?: JSONObject.NULL).put("error", failure ?: JSONObject.NULL)
                            .toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
                        web.evaluateJavascript("window.ftorrentAndroidReply?.($id, $message)", null)
                    }
                }
            }
            runOnUiThread {
                try {
                    val body = JSONObject(json)
                    when (operation) {
                        "updateLater" -> { updates.later(); reply(null, null) }
                        "updateDownload" -> { updates.download(); reply(null, null) }
                        "updateInstall" -> installUpdate(reply)
                        "clipboard" -> {
                            val clipboard = getSystemService(ClipboardManager::class.java)
                            val clip = clipboard.primaryClip
                            reply(if (clip == null || clip.itemCount == 0) "" else clip.getItemAt(0).coerceToText(this@MainActivity).toString(), null)
                        }
                        "chooseFolder" -> chooseFolder(reply)
                        "resetFolder" -> {
                            val destination = runner.storage.reset().json()
                            runner.storageChanged()
                            reply(destination, null)
                        }
                        "open" -> runner.request(operation, body) { uri, failure ->
                            runOnUiThread {
                                if (failure != null || uri !is String) reply(null, failure)
                                else openFile(Uri.parse(uri), reply)
                            }
                        }
                        "select" -> withStoragePermission(reply) { startTransfer(operation, body, reply) }
                        "add" -> startTransfer(operation, body, reply)
                        "action" -> {
                            if (body.optString("action") in setOf("resume", "retry")) startTransfer(operation, body, reply)
                            else runner.request(operation, body, reply)
                        }
                        else -> runner.request(operation, body, reply)
                    }
                } catch (failure: Exception) {
                    reply(null, failure.message ?: "Android could not complete this operation.")
                }
            }
        }
    }

    private fun installUpdate(reply: (Any?, String?) -> Unit) {
        check(resumed) { "Return to Ftorrent to install the update." }
        checkNotNull(updates.installerApk()) { "The verified update is unavailable." }
        runner.prepareInstall { safe ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (!resumed) {
                    reply(null, "Return to Ftorrent to install the update.")
                    return@runOnUiThread
                }
                if (!safe) {
                    reply(null, "Pause or finish active downloads before installing.")
                    return@runOnUiThread
                }
                try {
                    if (!packageManager.canRequestPackageInstalls()) {
                        startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                        reply(null, "Allow Ftorrent to install updates, then tap Install update.")
                    } else {
                        @Suppress("DEPRECATION")
                        startActivityForResult(Intent(Intent.ACTION_INSTALL_PACKAGE, Uri.parse("content://$packageName.updates/update.apk"))
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            .putExtra(Intent.EXTRA_RETURN_RESULT, true), UPDATE_INSTALLER)
                        reply(null, null)
                    }
                } catch (failure: RuntimeException) {
                    reply(null, "Could not open the Android installer.")
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun chooseFolder(reply: (Any?, String?) -> Unit) {
        check(pickerReply == null) { "A destination picker is already open." }
        pickerReply = reply
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
            }, FOLDER_PICKER)
        } catch (failure: RuntimeException) {
            pickerReply = null
            throw failure
        }
    }

    private fun openFile(uri: Uri, reply: (Any?, String?) -> Unit) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, contentResolver.getType(uri) ?: "application/octet-stream")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
            reply(null, null)
        } catch (failure: RuntimeException) {
            reply(null, "Android could not open this file. Find it in your File Manager.")
        }
    }

    private fun startTransfer(operation: String, body: JSONObject, reply: (Any?, String?) -> Unit) {
        try {
            startForegroundService(Intent(this, TransferService::class.java))
            runner.request(operation, body, reply)
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
                !getPreferences(MODE_PRIVATE).getBoolean("asked_notifications", false)) {
                getPreferences(MODE_PRIVATE).edit().putBoolean("asked_notifications", true).apply()
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFICATION_PERMISSION)
            }
        } catch (failure: RuntimeException) {
            reply(null, "Android could not start background downloading. Keep Ftorrent open and retry.")
        }
    }

    @Suppress("DEPRECATION")
    private fun withStoragePermission(reply: (Any?, String?) -> Unit, start: () -> Unit) {
        if (Build.VERSION.SDK_INT <= 28 && runner.storage.destination.uri == null &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            pendingSelection = start
            pendingPermissionReply = reply
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), STORAGE_PERMISSION)
        } else start()
    }

    @Deprecated("Required for the Android 8 compatible platform activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = if (resultCode == RESULT_OK) data?.data else null
        when (requestCode) {
            UPDATE_INSTALLER -> if (resultCode == RESULT_FIRST_USER) updates.installFailed()
            TORRENT_PICKER -> {
                val callback = fileReply
                fileReply = null
                callback?.onReceiveValue(uri?.let { arrayOf(it) })
            }
            FOLDER_PICKER -> {
                val reply = pickerReply
                pickerReply = null
                if (uri == null) {
                    reply?.invoke(runner.storage.destination.json(), null)
                } else try {
                    val destination = runner.storage.pick(uri, requireNotNull(data).flags).json()
                    runner.storageChanged()
                    reply?.invoke(destination, null)
                } catch (failure: Exception) {
                    reply?.invoke(null, failure.message ?: "Android could not open that folder.")
                }
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == STORAGE_PERMISSION) {
            val start = pendingSelection
            val reply = pendingPermissionReply
            pendingSelection = null
            pendingPermissionReply = null
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) start?.invoke()
            else reply?.invoke(null, "Allow storage access or choose a folder before starting the download.")
        }
    }

    override fun onDestroy() {
        fileReply?.onReceiveValue(null)
        web.removeJavascriptInterface("FtorrentAndroid")
        web.destroy()
        super.onDestroy()
    }

    companion object {
        private const val APP_HOST = "ftorrent.local"
        private const val TORRENT_PICKER = 10
        private const val FOLDER_PICKER = 11
        private const val STORAGE_PERMISSION = 12
        private const val NOTIFICATION_PERMISSION = 13
        private const val UPDATE_INSTALLER = 14
    }
}
