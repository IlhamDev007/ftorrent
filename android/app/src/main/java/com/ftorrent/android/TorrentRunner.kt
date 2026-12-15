package com.ftorrent.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Base64
import android.util.Log
import com.frostwire.jlibtorrent.AddTorrentParams
import com.frostwire.jlibtorrent.AlertListener
import com.frostwire.jlibtorrent.InfoHash
import com.frostwire.jlibtorrent.Priority
import com.frostwire.jlibtorrent.SessionManager
import com.frostwire.jlibtorrent.SessionParams
import com.frostwire.jlibtorrent.SettingsPack
import com.frostwire.jlibtorrent.TorrentFlags
import com.frostwire.jlibtorrent.TorrentHandle
import com.frostwire.jlibtorrent.TorrentInfo
import com.frostwire.jlibtorrent.TorrentStatus
import com.frostwire.jlibtorrent.Vectors
import com.frostwire.jlibtorrent.alerts.Alert
import com.frostwire.jlibtorrent.alerts.AlertType
import com.frostwire.jlibtorrent.alerts.DhtErrorAlert
import com.frostwire.jlibtorrent.alerts.ListenFailedAlert
import com.frostwire.jlibtorrent.alerts.ListenSucceededAlert
import com.frostwire.jlibtorrent.alerts.TrackerErrorAlert
import com.frostwire.jlibtorrent.alerts.TrackerReplyAlert
import com.frostwire.jlibtorrent.swig.error_code
import com.frostwire.jlibtorrent.swig.file_storage
import com.frostwire.jlibtorrent.swig.libtorrent
import com.frostwire.jlibtorrent.swig.settings_pack
import com.frostwire.jlibtorrent.swig.torrent_handle
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InterruptedIOException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

private data class TorrentEntry(val index: Int, val path: String, val size: Long) {
    fun json() = JSONObject().put("index", index).put("path", path).put("size", size)
}

private class Job(val directory: File, val magnet: String?) {
    val id: String = directory.name
    val data = File(directory, "data")
    val metadata = File(directory, "source.torrent")
    val resume = File(directory, "resume")
    var handle: TorrentHandle? = null
    var info: TorrentInfo? = null
    var hashes = emptySet<String>()
    var name = "Magnet link"
    var entries = emptyList<TorrentEntry>()
    var selected = emptySet<Int>()
    var destination = Destination()
    val exported = mutableMapOf<Int, String?>()
    var phase = "metadata"
    var error: String? = null
    var timeout = 0L
    var lastRecoveryAnnounce: Long? = null
    var checkpoint = 0L
    var received = 0L
    var wasRunning = false
    var peers = 0
    var downloadRate = 0
    var uploadRate = 0
    val chosen get() = entries.filter { it.index in selected }
    val total get() = chosen.sumOf { it.size }

    fun json(): JSONObject {
        val visible = if (selected.isEmpty()) entries else chosen
        val bytes = if (selected.isEmpty()) entries.sumOf { it.size } else total
        val remaining = (bytes - received).coerceAtLeast(0)
        return JSONObject().put("id", id).put("name", name).put("status", phase)
            .put("error", error ?: JSONObject.NULL).put("total", bytes).put("received", received)
            .put("progress", if (bytes == 0L) { if (phase == "completed") 100 else 0 } else 100.0 * received / bytes)
            .put("peers", peers).put("downloadRate", downloadRate).put("uploadRate", uploadRate)
            .put("eta", if (downloadRate > 0 && remaining > 0) (remaining + downloadRate - 1) / downloadRate else JSONObject.NULL)
            .put("files", JSONArray(visible.map(TorrentEntry::json)))
    }
}

internal class TorrentRunner(private val context: Context) {
    val storage = DeviceStorage(context)
    private val root = File(context.filesDir, "transfers")
    private val engine = Executors.newSingleThreadScheduledExecutor()
    private val network = Executors.newFixedThreadPool(2)
    private val publisher = Executors.newSingleThreadExecutor()
    private val jobs = linkedMapOf<String, Job>()
    private var session: SessionManager? = null
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private var defaultNetwork = connectivity.activeNetwork
    private var defaultLink = defaultNetwork?.let(connectivity::getLinkProperties)
    // If we start offline, defer initial router lookups until a default network is available.
    private var dhtEnabled = defaultNetwork != null
    private var networkRefresh: ScheduledFuture<*>? = null
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) {
            engine.execute { networkChanged(network, link) }
        }

        override fun onLost(network: Network) {
            engine.execute {
                if (network == defaultNetwork) {
                    defaultNetwork = null
                    defaultLink = null
                    networkRefresh?.cancel(false)
                    Log.d(NETWORK_LOG, "Default network lost; retaining the torrent session and DHT state")
                }
            }
        }
    }
    private var startupError: String? = null
    private var lastNotifiedAt = 0L
    private val notified = mutableMapOf<String, String>()
    private var resolving = 0
    @Volatile private var foregroundEpoch = 0L
    @Volatile var busy = false
        private set
    @Volatile var activeCount = 0
        private set
    @Volatile var snapshot = """{"ready":false,"transfers":[],"destination":{"label":"Downloads","custom":false}}"""
        private set

    init {
        engine.execute {
            try {
                val settings = SettingsPack().listenInterfaces("0.0.0.0:0,[::]:0").connectionsLimit(160)
                    .setInteger(settings_pack.int_types.min_reconnect_time.swigValue(), 8)
                    .setInteger(settings_pack.int_types.resolver_cache_timeout.swigValue(), 60)
                settings.setEnableDht(dhtEnabled)
                settings.setMaxMetadataSize(MAX_TORRENT_BYTES)
                session = SessionManager().apply {
                    addListener(discoveryAlerts)
                    start(SessionParams(settings))
                }
                check(root.isDirectory || root.mkdirs()) { "Ftorrent could not open its temporary storage." }
                root.listFiles()?.filter(File::isDirectory)?.forEach(::restore)
            } catch (failure: Throwable) {
                startupError = failure.message ?: "The native torrent engine could not start."
                Log.e("Ftorrent", "Native engine initialization failed", failure)
            }
            updateSnapshot()
        }
        engine.scheduleWithFixedDelay({
            try {
                jobs.values.toList().forEach { job ->
                    try {
                        refresh(job)
                    } catch (failure: Exception) {
                        fail(job, failure)
                    }
                }
                updateSnapshot()
            } catch (failure: Exception) {
                Log.e("Ftorrent", "Could not refresh downloads", failure)
            }
        }, 300, 500, TimeUnit.MILLISECONDS)
        runCatching { connectivity.registerDefaultNetworkCallback(networkCallback) }
            .onFailure { Log.w(NETWORK_LOG, "Could not observe Android network changes") }
    }

    fun storageChanged() = engine.execute { updateSnapshot() }

    private fun networkChanged(network: Network, link: LinkProperties) {
        val previousNetwork = defaultNetwork
        val previousLink = defaultLink
        defaultNetwork = network
        defaultLink = link

        // The first LinkProperties callback can simply describe the network used at startup.
        if (network == previousNetwork && (previousLink == null || sameSocketRoutes(previousLink, link))) return

        if (previousNetwork == null) jobs.values.filter { it.phase == "metadata" }.forEach {
            it.timeout = SystemClock.elapsedRealtime() + METADATA_TIMEOUT
        }

        networkRefresh?.cancel(false)
        networkRefresh = engine.schedule({
            if (defaultNetwork != network) return@schedule
            val manager = session ?: return@schedule
            runCatching {
                manager.reopenNetworkSockets()
                if (!dhtEnabled) {
                    manager.startDht()
                    dhtEnabled = true
                }
                val caps = connectivity.getNetworkCapabilities(network)
                val transport = when {
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true -> "vpn"
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "wifi"
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "cellular"
                    else -> "other"
                }
                Log.d(NETWORK_LOG, "Refreshed torrent sockets after a route change (transport=$transport)")
                val now = SystemClock.elapsedRealtime()
                for (job in jobs.values) {
                    // Let libtorrent schedule private and still-unidentified torrents itself.
                    if (job.phase != "waiting" || job.info?.isPrivate != false ||
                        job.lastRecoveryAnnounce?.let { now - it < MIN_RECOVERY_ANNOUNCE_INTERVAL } == true) continue
                    val handle = job.handle ?: continue
                    job.lastRecoveryAnnounce = now
                    runCatching { handle.forceReannounce() }
                        .onFailure { Log.w(NETWORK_LOG, "Could not request tracker announce after recovery") }
                }
            }.onFailure { Log.w(NETWORK_LOG, "Could not refresh torrent sockets after a route change") }
        }, 500, TimeUnit.MILLISECONDS)
    }

    private fun sameSocketRoutes(before: LinkProperties, after: LinkProperties): Boolean =
        before.interfaceName == after.interfaceName &&
            before.linkAddresses.toSet() == after.linkAddresses.toSet() &&
            before.routes.toSet() == after.routes.toSet()

    fun recoverInterrupted() = engine.execute {
        jobs.values.filter { it.wasRunning && it.phase == "paused" }.forEach {
            runCatching { action(it, "resume") }.onFailure { failure -> fail(it, failure) }
        }
        updateSnapshot()
    }

    fun hasInterrupted(reply: (Boolean) -> Unit) = engine.execute {
        reply(jobs.values.any { it.wasRunning && it.phase == "paused" })
    }

    fun prepareInstall(reply: (Boolean) -> Unit) = engine.execute {
        val safe = !busy && jobs.values.none { it.phase in runningPhases }
        if (safe) jobs.values.filter { it.phase == "paused" }.forEach { runCatching { checkpoint(it) } }
        reply(safe)
    }

    fun foregroundStopped() {
        foregroundEpoch++
        engine.execute {
            jobs.values.filter { it.phase in runningPhases && it.phase != "saving" }.forEach {
                runCatching {
                    if (it.selected.isEmpty()) fail(it, IllegalStateException("Metadata retrieval stopped. Retry from the app."))
                    else pause(it)
                }.onFailure { failure -> fail(it, failure) }
            }
            updateSnapshot()
        }
    }

    fun request(operation: String, data: JSONObject, reply: (Any?, String?) -> Unit) {
        engine.execute {
            try {
                startupError?.let { error(it) }
                if (operation == "add" && data.getString("source") == "url") {
                    addUrl(data.getString("value"), reply)
                } else {
                    val result = when (operation) {
                        "add" -> add(data.getString("source"), data.getString("value")).json()
                        "select" -> select(job(data), data.getJSONArray("indices")).json()
                        "action" -> action(job(data), data.getString("action")).json()
                        "dismiss" -> dismiss(job(data))
                        "inspect" -> inspect(job(data), data.getInt("index"))
                        "open" -> job(data).exported[data.getInt("index")]
                            ?: error("Open this file from the Android File Manager.")
                        else -> error("Unknown Ftorrent command.")
                    }
                    updateSnapshot()
                    reply(result, null)
                }
            } catch (failure: Exception) {
                updateSnapshot()
                reply(null, failure.message ?: "Ftorrent could not complete this operation.")
            }
        }
    }

    private fun addUrl(url: String, reply: (Any?, String?) -> Unit) {
        check(resolving < 2) { "Two torrent links are already loading. Try again shortly." }
        resolving++
        updateSnapshot()
        network.execute {
            val result = runCatching { fetchTorrentMetadata(url) }
            engine.execute {
                resolving--
                val added = result.mapCatching { addMetadata(it).json() }
                updateSnapshot()
                reply(added.getOrNull(), added.exceptionOrNull()?.let {
                    "Could not load the torrent URL. ${it.message ?: "Check the address and connection."}"
                })
            }
        }
    }

    private fun newJob(magnet: String? = null): Job {
        check(jobs.values.count { it.phase !in setOf("completed", "cancelled") } < 24) {
            "Finish or dismiss a transfer before adding another torrent."
        }
        val job = Job(File(root, UUID.randomUUID().toString()), magnet)
        check(job.data.mkdirs()) { "Could not create temporary storage for this torrent." }
        return job
    }

    private fun add(type: String, value: String): Job = when (type) {
        "magnet" -> {
            val magnet = value.trim()
            check(magnet.startsWith("magnet:?", ignoreCase = true) && magnet.length <= 32_768) {
                "Enter a valid magnet link."
            }
            val job = newJob(magnet)
            register(job) { attach(job, false) }
        }
        "file" -> {
            check(value.length <= (MAX_TORRENT_BYTES + 2) / 3 * 4) { "The torrent metadata exceeds 16 MiB." }
            addMetadata(Base64.decode(value, Base64.DEFAULT))
        }
        else -> error("Choose a magnet link, torrent file, or torrent URL.")
    }

    private fun addMetadata(bytes: ByteArray): Job {
        check(bytes.isNotEmpty() && bytes.size <= MAX_TORRENT_BYTES) { "The torrent file is empty or exceeds 16 MiB." }
        val job = newJob()
        return register(job) {
            job.metadata.writeBytes(bytes)
            attach(job, false)
        }
    }

    private fun register(job: Job, start: () -> Unit): Job {
        try {
            start()
            jobs[job.id] = job
            return job
        } catch (failure: Exception) {
            detach(job)
            job.directory.deleteRecursively()
            throw failure
        }
    }

    private fun readSource(job: Job): AddTorrentParams {
        if (job.metadata.isFile) {
            val code = error_code()
            val params = AddTorrentParams(libtorrent.load_torrent_buffer_ex(Vectors.bytes2byte_vector(job.metadata.readBytes()), code))
            check(!code.op_bool() && params.torrentInfo()?.isValid == true) { "The response is not valid torrent metadata." }
            return params
        }
        return AddTorrentParams.parseMagnetUri(job.magnet ?: error("The torrent source is unavailable."))
    }

    private fun attach(job: Job, useResume: Boolean) {
        val source = readSource(job)
        val sourceInfo = source.torrentInfo()
        job.hashes = keys(sourceInfo?.let { InfoHash(it.infoHashType()) } ?: source.getInfoHashes())
        check(job.hashes.isNotEmpty()) { "The torrent source contains no valid info hash." }
        check(jobs.values.none { it !== job && it.phase != "cancelled" && it.hashes.any(job.hashes::contains) }) {
            "This torrent has already been added."
        }
        val restored = if (useResume && job.resume.isFile) runCatching {
            val code = error_code()
            val value = AddTorrentParams(libtorrent.read_resume_data_ex(Vectors.bytes2byte_vector(job.resume.readBytes()), code))
            if (code.op_bool() || keys(value.getInfoHashes()).none(job.hashes::contains)) null else value
        }.getOrNull() else null
        val params = restored ?: source
        val info = sourceInfo ?: restored?.torrentInfo()
        if (info != null) {
            setMetadata(job, info)
            params.torrentInfo(info)
        }
        params.savePath(job.data.path)
        val metadataOnly = TorrentFlags.DUPLICATE_IS_ERROR.or_(TorrentFlags.UPLOAD_MODE)
        params.flags(if (info == null) metadataOnly else metadataOnly.or_(TorrentFlags.PAUSED))
        val code = error_code()
        val native = checkNotNull(session).swig().add_torrent(params.swig(), code)
        check(!code.op_bool()) { code.message() }
        job.handle = TorrentHandle(native)
        if (useResume && info != null && job.received > 0L) job.handle?.forceRecheck()
        job.error = null
        val now = SystemClock.elapsedRealtime()
        job.timeout = now + METADATA_TIMEOUT
        job.phase = if (info == null) "metadata" else "selecting"
        if (info == null) {
            job.name = source.name().ifBlank { "Magnet link" }
        } else {
            job.handle?.pause()
            if (job.selected.isNotEmpty()) activate(job)
        }
    }

    private fun keys(hashes: InfoHash): Set<String> = buildSet {
        if (hashes.hasV1()) add(hashes.v1.toHex())
        if (hashes.hasV2()) add(hashes.v2.toHex())
    }

    private fun setMetadata(job: Job, info: TorrentInfo) {
        val files = info.files()
        check(info.numFiles() in 1..25_000) { "This torrent has an unsupported number of files." }
        val entries = (0 until info.numFiles()).mapNotNull { index ->
            if (files.padFileAt(index)) return@mapNotNull null
            check(!files.fileFlags(index).and_(file_storage.flag_symlink).nonZero()) {
                "Torrents containing symbolic links are unsupported."
            }
            val path = files.filePath(index)
            check(path.isNotBlank() && path.split('/', '\\').none { it.isBlank() || it == "." || it == ".." }) {
                "The torrent contains an unsafe file path."
            }
            safeFile(job, path)
            TorrentEntry(index, path, files.fileSize(index))
        }
        check(entries.isNotEmpty() && entries.all { it.size >= 0L }) { "The torrent contains no supported files." }
        entries.fold(0L) { total, entry ->
            check(entry.size <= Long.MAX_VALUE / 64 - total) { "The torrent is too large for this device." }
            total + entry.size
        }
        job.info = info
        job.name = info.name()
        job.entries = entries
    }

    private fun safeFile(job: Job, relative: String): File {
        val file = File(job.data, relative).canonicalFile
        check(file.path.startsWith(job.data.canonicalPath + File.separator)) { "The torrent contains an unsafe file path." }
        return file
    }

    private fun select(job: Job, indices: JSONArray): Job {
        check(job.phase == "selecting") { "The torrent is waiting for metadata or already started." }
        val selected = (0 until indices.length()).map(indices::getInt).toSet()
        val allowed = job.entries.map(TorrentEntry::index).toSet()
        check(selected.isNotEmpty() && allowed.containsAll(selected)) { "Select at least one available file." }
        job.selected = selected
        job.destination = storage.destination
        try {
            checkSpace(job)
            persist(job)
            activate(job)
        } catch (failure: Exception) {
            job.selected = emptySet()
            throw failure
        }
        return job
    }

    private fun checkSpace(job: Job) {
        val reservations = jobs.values.filter {
            it !== job && it.selected.isNotEmpty() && it.phase in runningPhases
        }
        val volume = storage.volumeOf(job.destination)
        fun exportBytes(other: Job) = other.chosen.filter { it.index !in other.exported }.sumOf { it.size }
        storage.checkSpace(
            job.destination, (job.total - job.received).coerceAtLeast(0), exportBytes(job),
            reservations.sumOf { (it.total - it.received).coerceAtLeast(0) },
            reservations.filter { storage.volumeOf(it.destination).equals("primary", true) }.sumOf(::exportBytes),
            reservations.filter { storage.volumeOf(it.destination).equals(volume, true) }.sumOf(::exportBytes),
        )
    }

    private fun activate(job: Job) {
        val handle = checkNotNull(job.handle)
        val info = checkNotNull(job.info)
        handle.prioritizeFiles(Array(info.numFiles()) { if (it in job.selected) Priority.NORMAL else Priority.IGNORE })
        handle.unsetFlags(TorrentFlags.UPLOAD_MODE)
        handle.resume()
        handle.forceReannounce()
        job.phase = "preparing"
        job.wasRunning = true
        job.error = null
        persist(job)
    }

    private fun action(job: Job, action: String): Job {
        when (action) {
            "pause" -> if (job.phase in runningPhases && job.phase != "saving") pause(job)
            "resume", "retry" -> {
                check(job.phase == "paused" || job.phase == "error") { "This torrent cannot be resumed right now." }
                if (job.phase == "error" && job.selected.isNotEmpty() && job.exported.isEmpty()) {
                    job.destination = storage.destination
                }
                if (job.selected.isNotEmpty()) {
                    try {
                        checkSpace(job)
                    } catch (failure: Exception) {
                        val current = storage.destination
                        if (job.exported.isNotEmpty() || current == job.destination) throw failure
                        job.destination = current
                        checkSpace(job)
                    }
                }
                if (job.handle == null || job.phase == "error") {
                    detach(job)
                    attach(job, true)
                } else {
                    activate(job)
                }
            }
            "cancel" -> {
                check(job.phase != "saving" && job.phase != "completed") { "This file is already being saved or completed." }
                detach(job)
                job.directory.deleteRecursively()
                job.phase = "cancelled"
                job.wasRunning = false
                job.error = null
                clearStats(job)
            }
            else -> error("Unknown torrent action.")
        }
        return job
    }

    private fun pause(job: Job) {
        job.wasRunning = false
        job.handle?.pause()
        if (job.selected.isNotEmpty()) {
            job.phase = "paused"
            checkpoint(job)
        } else if (job.info != null) {
            job.phase = "selecting"
        } else {
            fail(job, IllegalStateException("Metadata retrieval stopped. Retry from the app."))
        }
        clearStats(job)
    }

    private fun checkpoint(job: Job) {
        job.handle?.let { handle ->
            runCatching {
                val flags = torrent_handle.save_info_dict.or_(torrent_handle.flush_disk_cache)
                val params = handle.swig().get_resume_data(flags)
                writeAtomic(job.resume, Vectors.byte_vector2bytesAndDelete(libtorrent.write_resume_data_buf_ex(params)))
            }.onFailure { Log.w("Ftorrent", "Could not save libtorrent resume data", it) }
        }
        persist(job)
        job.checkpoint = SystemClock.elapsedRealtime()
    }

    private fun refresh(job: Job) {
        if (job.phase !in runningPhases || job.phase == "saving") return
        val handle = job.handle ?: return
        val status = handle.status(true)
        val now = SystemClock.elapsedRealtime()
        if (status.errorCode().isError) error(status.errorCode().message())
        if (job.phase == "metadata") {
            if (status.hasMetadata()) {
                val info = handle.torrentFile() ?: return
                setMetadata(job, info)
                job.hashes = keys(InfoHash(info.infoHashType()))
                check(jobs.values.none { it !== job && it.phase != "cancelled" && it.hashes.any(job.hashes::contains) }) {
                    "This torrent has already been added."
                }
                handle.pause()
                if (job.selected.isEmpty()) job.phase = "selecting" else {
                    checkSpace(job)
                    activate(job)
                }
            } else {
                job.peers = status.numPeers()
                if (defaultNetwork != null) {
                    check(now < job.timeout) { "Metadata timed out. Retry when peers are online or use a torrent file." }
                }
            }
            return
        }
        if (job.selected.isEmpty()) return
        val progress = handle.fileProgress(TorrentHandle.PIECE_GRANULARITY)
        val received = job.chosen.sumOf { progress.getOrElse(it.index) { 0L }.coerceIn(0L, it.size) }
        job.received = received
        job.peers = status.numPeers()
        job.downloadRate = status.downloadPayloadRate()
        job.uploadRate = status.uploadPayloadRate()
        val priorities = handle.filePriorities()
        val selectionApplied = job.entries.all {
            (priorities.getOrNull(it.index) != Priority.IGNORE) == (it.index in job.selected)
        }
        val checking = status.state() in setOf(TorrentStatus.State.CHECKING_FILES, TorrentStatus.State.CHECKING_RESUME_DATA)
        if (!checking && selectionApplied && job.received == job.total && (status.isFinished || status.isSeeding)) {
            publish(job)
            return
        }
        job.phase = when {
            checking -> "checking"
            !selectionApplied -> "preparing"
            job.peers == 0 && job.downloadRate == 0 -> "waiting"
            else -> "downloading"
        }
        if (now - job.checkpoint > 15_000L) checkpoint(job)
    }

    private fun publish(job: Job) {
        job.handle?.pause()
        job.phase = "saving"
        clearStats(job)
        checkpoint(job)
        val entries = job.chosen.filter { it.index !in job.exported }
        val destination = job.destination
        val epoch = foregroundEpoch
        publisher.execute {
            val result = runCatching {
                entries.forEach { entry ->
                    val source = safeFile(job, entry.path)
                    val name = entry.path.substringAfterLast('/').substringAfterLast('\\')
                    val saved = storage.publish(destination, source, name, entry.size) {
                        if (epoch != foregroundEpoch) throw InterruptedIOException("Android paused background downloading.")
                    }
                    engine.submit {
                        job.exported[entry.index] = saved
                        persist(job)
                    }.get()
                }
            }
            engine.execute {
                result.fold({
                    detach(job)
                    job.phase = "completed"
                    job.directory.deleteRecursively()
                }, { failure ->
                    if (failure is InterruptedIOException) pause(job) else fail(job, failure)
                })
                updateSnapshot()
            }
        }
    }

    private fun persist(job: Job) {
        if (job.selected.isEmpty()) return
        val outputs = JSONArray(job.exported.map { (index, uri) ->
            JSONObject().put("index", index).put("uri", uri ?: JSONObject.NULL)
        })
        val record = JSONObject().put("magnet", job.magnet ?: JSONObject.NULL)
            .put("name", job.name).put("received", job.received)
            .put("wasRunning", job.wasRunning)
            .put("indices", JSONArray(job.selected.toList())).put("destination", job.destination.json())
            .put("entries", JSONArray(job.entries.map(TorrentEntry::json))).put("outputs", outputs)
            .put("hashes", JSONArray(job.hashes.toList()))
        writeAtomic(File(job.directory, "job.json"), record.toString().toByteArray(Charsets.UTF_8))
    }

    private fun restore(directory: File) {
        try {
            val file = AtomicFile(File(directory, "job.json"))
            val saved = JSONObject(String(file.readFully(), Charsets.UTF_8))
            val job = Job(directory, if (saved.isNull("magnet")) null else saved.getString("magnet"))
            job.name = saved.getString("name")
            job.destination = Destination.from(saved.getJSONObject("destination"))
            job.received = saved.getLong("received")
            job.wasRunning = saved.optBoolean("wasRunning")
            val indices = saved.getJSONArray("indices")
            job.selected = (0 until indices.length()).map(indices::getInt).toSet()
            val entries = saved.getJSONArray("entries")
            job.entries = (0 until entries.length()).map { index ->
                entries.getJSONObject(index).let { TorrentEntry(it.getInt("index"), it.getString("path"), it.getLong("size")) }
            }
            val hashes = saved.getJSONArray("hashes")
            job.hashes = (0 until hashes.length()).map(hashes::getString).toSet()
            val outputs = saved.getJSONArray("outputs")
            for (index in 0 until outputs.length()) {
                val output = outputs.getJSONObject(index)
                job.exported[output.getInt("index")] = if (output.isNull("uri")) null else output.getString("uri")
            }
            job.phase = "paused"
            if (job.chosen.all { it.index in job.exported }) directory.deleteRecursively()
            else jobs[job.id] = job
        } catch (failure: Exception) {
            Log.w("Ftorrent", "Discarding incomplete temporary metadata", failure)
            directory.deleteRecursively()
        }
    }

    private fun writeAtomic(dest: File, bytes: ByteArray) {
        val target = AtomicFile(dest)
        val output = target.startWrite()
        try {
            output.write(bytes)
            target.finishWrite(output)
        } catch (failure: Exception) {
            target.failWrite(output)
            throw failure
        }
    }

    private fun inspect(job: Job, index: Int): JSONObject {
        val entry = job.entries.firstOrNull { it.index == index } ?: error("File not found.")
        val info = job.info
        val handle = job.handle
        val availability = handle?.pieceAvailability()
        val coverage = if (availability != null && info != null && availability.isNotEmpty() && entry.size > 0) {
            val start = info.files().fileOffset(index)
            val first = (start / info.pieceLength()).toInt()
            val last = ((start + entry.size - 1) / info.pieceLength()).toInt().coerceAtMost(availability.lastIndex)
            if (first <= last) (first..last).count { availability[it] > 0 }.toDouble() / (last - first + 1) else null
        } else null
        return JSONObject().put("preview", JSONObject.NULL).put("coverage", coverage ?: JSONObject.NULL)
    }

    private fun job(data: JSONObject) = jobs[data.getString("id")] ?: error("Torrent not found.")

    private fun dismiss(job: Job) {
        check(job.phase in setOf("error", "cancelled", "completed")) { "Cancel the torrent before dismissing it." }
        detach(job)
        jobs.remove(job.id)
        notified.remove(job.id)
        TransferNotifications.remove(context, job.id)
        job.directory.deleteRecursively()
    }

    private fun detach(job: Job) {
        job.handle?.let { handle ->
            runCatching { session?.remove(handle) }
            job.handle = null
        }
    }

    private fun fail(job: Job, failure: Throwable) {
        job.handle?.let { runCatching { it.pause() } }
        job.phase = "error"
        job.error = failure.message ?: "The torrent could not continue."
        clearStats(job)
        if (job.selected.isNotEmpty()) runCatching { checkpoint(job) }
    }

    private fun clearStats(job: Job) {
        job.peers = 0
        job.downloadRate = 0
        job.uploadRate = 0
    }

    private fun updateSnapshot() {
        val now = SystemClock.elapsedRealtime()
        val periodic = now - lastNotifiedAt >= 1_800
        jobs.values.forEach { job ->
            val changed = notified[job.id] != job.phase
            if (changed || (periodic && job.phase in runningPhases)) {
                if (notified.isEmpty()) TransferNotifications.channels(context)
                runCatching { TransferNotifications.show(context, job.json(), job.exported.values.firstOrNull(), job.destination.uri) }
                notified[job.id] = job.phase
            }
        }
        if (periodic) lastNotifiedAt = now
        activeCount = jobs.values.count { it.phase in runningPhases } + resolving
        busy = activeCount > 0
        snapshot = JSONObject().put("ready", session != null && startupError == null)
            .put("error", startupError ?: JSONObject.NULL).put("destination", storage.destination.json())
            .put("transfers", JSONArray(jobs.values.map(Job::json))).toString()
    }

    private companion object {
        const val NETWORK_LOG = "FtorrentDiscovery"
        const val MIN_RECOVERY_ANNOUNCE_INTERVAL = 60_000L
        const val METADATA_TIMEOUT = 120_000L
        val discoveryPhases = setOf("metadata", "preparing", "waiting", "downloading")
        val runningPhases = discoveryPhases + setOf("checking", "saving")

        val discoveryAlerts = object : AlertListener {
            override fun types() = intArrayOf(
                AlertType.TRACKER_ERROR.swig(), AlertType.TRACKER_REPLY.swig(),
                AlertType.LISTEN_FAILED.swig(), AlertType.LISTEN_SUCCEEDED.swig(),
                AlertType.DHT_BOOTSTRAP.swig(), AlertType.DHT_ERROR.swig(),
            )

            override fun alert(alert: Alert<*>) {
                when (alert) {
                    is TrackerErrorAlert -> {
                        val scheme = alert.trackerUrl().substringBefore(':').lowercase()
                            .takeIf { it in setOf("http", "https", "udp") } ?: "other"
                        Log.w(NETWORK_LOG, "Tracker announce failed (transport=$scheme, code=${alert.error().value()}, attempts=${alert.timesInRow()})")
                    }
                    is TrackerReplyAlert -> Log.d(NETWORK_LOG, "Tracker returned ${alert.numPeers()} peer candidates")
                    is ListenFailedAlert -> Log.w(NETWORK_LOG, "Socket listen failed (transport=${alert.socketType()}, operation=${alert.operation()}, code=${alert.error().value()})")
                    is DhtErrorAlert -> Log.d(NETWORK_LOG, "DHT operation failed (operation=${alert.operation()}, code=${alert.error().value()})")
                    is ListenSucceededAlert -> Log.d(NETWORK_LOG, "Torrent socket listening (transport=${alert.socketType()})")
                    else -> if (alert.type() == AlertType.DHT_BOOTSTRAP) Log.d(NETWORK_LOG, "DHT bootstrap completed")
                }
            }
        }
    }
}
