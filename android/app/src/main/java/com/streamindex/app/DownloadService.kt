package com.streamindex.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread

/**
 * Native HLS segment downloader.
 *
 * Files in filesDir/StreamIndex:
 *   <name>          stitched video (partial until complete)
 *   <name>.chunks   segment URLs, one per line (written by DownloadServicePlugin)
 *   <name>.state    resume point: next segment + bytes safely on disk
 *   active.job      name of the download to continue if the OS restarts the service
 *   completed.json  finished downloads, read by JS on startup
 *
 * Terminal statuses sent to JS: complete | paused | cancelled | expired | error
 */
class DownloadService : Service() {

    private class JobHandle {
        @Volatile var stopReason: String? = null      // paused | cancelled | superseded | interrupted
        @Volatile var activeConn: HttpURLConnection? = null
    }

    private class SavedState(
        val title: String, val referer: String, val total: Int, val next: Int, val bytes: Long
    )

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val lifecycleLock = Any()
    private val networkLock = ReentrantLock()
    private val networkCondition = networkLock.newCondition()

    @Volatile private var currentJob: JobHandle? = null
    @Volatile private var currentThread: Thread? = null
    @Volatile private var currentFileName: String? = null
    @Volatile private var lastStartId = 0

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Downloads", NotificationManager.IMPORTANCE_LOW
            ).apply { description = "Active StreamIndex background downloads" }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { handleStop(); return START_NOT_STICKY }
            ACTION_CANCEL -> { handleCancel(intent?.getStringExtra("fileName")); return START_NOT_STICKY }
        }

        lastStartId = startId

        var title = intent?.getStringExtra("title") ?: getString(R.string.app_name)
        enterForeground(buildNotification(title, "Starting download...", 0))

        var fileName = intent?.getStringExtra("fileName")?.let { File(it).name }?.takeIf { it.isNotEmpty() }
        var referer = intent?.getStringExtra("referer") ?: ""

        if (fileName == null) {
            fileName = readMarker()
            if (fileName != null) {
                readState(fileName)?.let { title = it.title; referer = it.referer }
            }
        }
        if (fileName == null) { shutDown(); return START_NOT_STICKY }

        val urls = readChunkFile(fileName)
        if (urls.isEmpty()) { clearMarker(); shutDown(); return START_NOT_STICKY }

        synchronized(lifecycleLock) {
            val job = currentJob
            if (job != null && job.stopReason == null &&
                currentFileName == fileName && currentThread?.isAlive == true
            ) {
                return START_STICKY
            }
            acquireLocks()
            removeQueued(downloadDir(), fileName)
            startNativeDownload(title, fileName, urls, referer)
        }
        return START_STICKY
    }

    // ---------------------------------------------------------------- control

    private fun wakeNetworkWait() {
        try {
            networkLock.lock()
            networkCondition.signalAll()
        } catch (e: Exception) {
        } finally {
            try { if (networkLock.isHeldByCurrentThread) networkLock.unlock() } catch (e: Exception) { }
        }
    }

    private fun requestStop(job: JobHandle, reason: String) {
        if (reason == "cancelled" || job.stopReason == null) job.stopReason = reason
        try { job.activeConn?.disconnect() } catch (e: Exception) { }
        wakeNetworkWait()
    }

    private fun handleStop() {
        val job = synchronized(lifecycleLock) { currentJob }
        if (job != null && currentThread?.isAlive == true) requestStop(job, "paused") else shutDown()
    }

    private fun handleCancel(rawName: String?) {
        val fileName = rawName?.let { File(it).name }
        if (fileName != null) removeQueued(downloadDir(), fileName)
        synchronized(lifecycleLock) {
            val job = currentJob
            if (job != null && fileName != null && fileName == currentFileName && currentThread?.isAlive == true) {
                requestStop(job, "cancelled")
                return
            }
        }
        if (fileName != null) deleteJobFiles(fileName, deleteVideo = true)
        if (currentThread?.isAlive != true) shutDown()
    }

    private fun startNativeDownload(title: String, fileName: String, urls: List<String>, referer: String) {
        val previousJob = currentJob
        val previousThread = currentThread
        previousJob?.let { requestStop(it, "superseded") }

        val handle = JobHandle()
        currentJob = handle
        currentFileName = fileName
        writeMarker(fileName)
        currentThread = thread(start = true, name = "StreamIndexDownload") {
            runDownload(handle, previousThread, title, fileName, urls, referer)
        }
    }

    // ----------------------------------------------------------------- worker

    private fun runDownload(
        handle: JobHandle, previous: Thread?, title: String,
        fileName: String, urls: List<String>, referer: String
    ) {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_FOREGROUND)
        try { previous?.join() } catch (e: InterruptedException) { }

        val dest = File(downloadDir(), fileName)
        val total = urls.size

        var next = 0
        var committed = 0L
        val saved = readState(fileName)
        if (saved != null && saved.total == total && saved.next in 0..total &&
            dest.exists() && dest.length() >= saved.bytes
        ) {
            next = saved.next
            committed = saved.bytes
        } else {
            dest.delete()
            deleteState(fileName)
        }

        fun pctOf(n: Int) = if (total == 0) 0 else (n * 100) / total

        var outcome = "complete"
        var message = ""
        var lastCode = 0
        var lastBroadcastPct = pctOf(next)
        var lastBroadcastTime = System.currentTimeMillis()
        var lastNotifyPct = -1

        broadcast(fileName, "progress", pctOf(next))
        updateNotification(title, if (next > 0) "Resuming… ${pctOf(next)}%" else "Starting download...", pctOf(next))

        try {
            FileOutputStream(dest, true).use { out ->
                val channel = out.channel
                while (next < total) {
                    if (handle.stopReason != null) break
                    if (!awaitAllowedNetwork(handle, fileName, title, pctOf(next))) break

                    var success = false
                    var retries = 5
                    while (!success && retries > 0 && handle.stopReason == null) {
                        if (!awaitAllowedNetwork(handle, fileName, title, pctOf(next))) break
                        channel.truncate(committed)
                        val t0 = System.currentTimeMillis()
                        var err: Exception? = null
                        val code = try {
                            fetchChunk(handle, urls[next], referer, out)
                        } catch (e: Exception) { err = e; -1 }
                        val dt = System.currentTimeMillis() - t0
                        if (code !in 200..299 && handle.stopReason == null) {
                            Log.w(TAG, "seg $next failed code=$code err=${err?.javaClass?.simpleName}:${err?.message} took=${dt}ms retries=$retries ${powerDesc()}")
                        } else if (dt > 8000) {
                            Log.w(TAG, "seg $next slow ${dt}ms ${powerDesc()}")
                        }
                        lastCode = code
                        when {
                            code in 200..299 -> success = true
                            code == 401 || code == 403 -> retries = 0
                            else -> { retries--; if (retries > 0) sleepChecking(handle, 1000) }
                        }
                    }

                    if (!success) {
                        if (handle.stopReason == null) {
                            if (lastCode == 401 || lastCode == 403) {
                                outcome = "expired"
                                message = "Link expired. Reopen the title and tap Download to resume."
                            } else {
                                outcome = "error"
                                message = "Network error. Will retry when you reopen the app."
                            }
                        }
                        break
                    }

                    committed = dest.length()
                    next++
                    if (next % 10 == 0) writeState(fileName, title, referer, total, next, committed)
                    if (next % 20 == 0) Log.i(TAG, "seg $next/$total ok, ${committed / 1024}KB ${powerDesc()}")

                    val pct = pctOf(next)
                    val now = System.currentTimeMillis()
                    if (pct != lastNotifyPct) {
                        lastNotifyPct = pct
                        updateNotification(title, "Downloading… $pct%", pct)
                    }
                    if (next < total && pct >= lastBroadcastPct + 1 && now - lastBroadcastTime >= 1000) {
                        lastBroadcastPct = pct
                        lastBroadcastTime = now
                        broadcast(fileName, "progress", pct)
                    }
                }
            }
        } catch (e: Exception) {
            outcome = "error"
            message = "Download failed: ${e.message}"
        }

        val stop = handle.stopReason
        if (stop != null && (next < total || stop == "cancelled")) outcome = stop

        synchronized(lifecycleLock) {
            when (outcome) {
                "complete" -> {
                    saveCompletedManifest(title, fileName)
                    deleteJobFiles(fileName, deleteVideo = false)
                }
                "cancelled" -> deleteJobFiles(fileName, deleteVideo = true)
                else -> writeState(fileName, title, referer, total, next, committed)
            }

            if (currentJob !== handle || outcome == "superseded" || outcome == "interrupted") return@synchronized

            val pct = if (outcome == "complete") 100 else pctOf(next)
            broadcast(fileName, outcome, pct, message)

            if (outcome == "complete" || outcome == "cancelled") {
                val nextItem = takeNextQueued()
                if (nextItem != null) {
                    if (outcome == "complete") notifyFinished(title)
                    currentJob = null
                    startNativeDownload(nextItem.title, nextItem.fileName, nextItem.urls, nextItem.referer)
                    return@synchronized
                }
            }

            currentJob = null
            currentThread = null
            currentFileName = null
            clearMarker()

            releaseLocks()
            when (outcome) {
                "complete" -> finishWithNotification(title, "Download complete", 100, done = true)
                "expired", "error" -> finishWithNotification(title, message, pct, done = false)
                else -> stopForeground(STOP_FOREGROUND_REMOVE)
            }
            stopSelf(lastStartId)
        }
    }

    private class QueuedItem(val title: String, val fileName: String, val referer: String, val urls: List<String>)

    private fun takeNextQueued(): QueuedItem? {
        while (true) {
            val e = popQueued(downloadDir()) ?: return null
            val name = File(e.optString("fileName")).name
            val urls = if (name.isNotEmpty()) readChunkFile(name) else emptyList()
            if (urls.isNotEmpty()) {
                return QueuedItem(e.optString("title", getString(R.string.app_name)), name, e.optString("referer"), urls)
            }
        }
    }

    private fun notifyFinished(title: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(
            NOTIFICATION_ID + 1 + (title.hashCode() and 0xFFFF),
            buildNotification(title, "Download complete", 100, ongoing = false, done = true)
        )
    }

    private fun fetchChunk(handle: JobHandle, url: String, referer: String, out: OutputStream): Int {
        var currentUrl = url
        var redirects = 0
        while (true) {
            if (handle.stopReason != null) return -1 

            val conn = URL(currentUrl).openConnection() as HttpURLConnection
            handle.activeConn = conn
            try {
                conn.connectTimeout = 25000
                conn.readTimeout = 25000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("Connection", "keep-alive")
                conn.setRequestProperty("Accept-Encoding", "identity")
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 10; Mobile)")
                if (referer.isNotEmpty()) conn.setRequestProperty("Referer", referer)

                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location")
                    conn.disconnect()
                    if (!loc.isNullOrEmpty() && redirects < 5) {
                        currentUrl = URL(URL(currentUrl), loc).toString()
                        redirects++
                        continue
                    }
                    return code
                }
                if (code in 200..299) {
                    conn.inputStream.use { input ->
                        val buffer = ByteArray(64 * 1024)
                        var bytes = input.read(buffer)
                        while (bytes >= 0) {
                            if (handle.stopReason != null) return -1 
                            out.write(buffer, 0, bytes)
                            bytes = input.read(buffer)
                        }
                    }
                    return code
                }
                conn.disconnect()
                return code
            } finally {
                handle.activeConn = null
            }
        }
    }

    // ------------------------------------------------------------ Network Checks

    private fun networkAllowed(): Boolean {
        val prefs = getSharedPreferences("streamindex_prefs", Context.MODE_PRIVATE)
        val wifiOnly = prefs.getBoolean("wifi_only", false)
        if (!wifiOnly) return true

        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
            val activeNet = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(activeNet) ?: return false
            val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            if (!hasInternet) return false

            val isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            val isEthernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            isWifi || isEthernet
        } catch (e: Exception) {
            false
        }
    }

    private fun awaitAllowedNetwork(handle: JobHandle, fileName: String, title: String, pct: Int): Boolean {
        if (networkAllowed()) return true

        val prefs = getSharedPreferences("streamindex_prefs", Context.MODE_PRIVATE)
        val wifiOnly = prefs.getBoolean("wifi_only", false)
        val statusMsg = if (wifiOnly) "Waiting for Wi-Fi..." else "Waiting for network..."

        updateNotification(title, statusMsg, pct)
        broadcast(fileName, "progress", pct, statusMsg)
        releaseLocks()

        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { wakeNetworkWait() }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { wakeNetworkWait() }
            override fun onLost(network: Network) { wakeNetworkWait() }
        }
        try { cm?.registerDefaultNetworkCallback(callback) } catch (e: Exception) { }
        try {
            while (handle.stopReason == null && !networkAllowed()) {
                try {
                    networkLock.lock()
                    networkCondition.await(1, TimeUnit.SECONDS)
                } catch (e: InterruptedException) {
                } finally {
                    try { if (networkLock.isHeldByCurrentThread) networkLock.unlock() } catch (e: Exception) { }
                }
            }
        } finally {
            try { cm?.unregisterNetworkCallback(callback) } catch (e: Exception) { }
            acquireLocks()
        }

        if (handle.stopReason != null) return false
        updateNotification(title, "Resuming $pct%", pct)
        broadcast(fileName, "progress", pct)
        return true
    }

    private fun powerDesc(): String {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val caps = try { cm?.getNetworkCapabilities(cm.activeNetwork) } catch (e: Exception) { null }
        val net = when {
            caps == null -> "none"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
            else -> "other"
        }
        val validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        return "screenOn=${pm.isInteractive} doze=${pm.isDeviceIdleMode} net=$net validated=$validated wakeLockHeld=${wakeLock?.isHeld}"
    }

    private fun sleepChecking(handle: JobHandle, ms: Long) {
        var left = ms
        while (left > 0 && handle.stopReason == null) {
            try { Thread.sleep(100) } catch (e: InterruptedException) { return }
            left -= 100
        }
    }

    // ------------------------------------------------------------ persistence

    private fun downloadDir(): File = File(filesDir, "StreamIndex").also { if (!it.exists()) it.mkdirs() }
    private fun stateFile(name: String) = File(downloadDir(), "$name.state")
    private fun chunkFile(name: String) = File(downloadDir(), "$name.chunks")
    private fun markerFile() = File(downloadDir(), "active.job")

    private fun writeState(name: String, title: String, referer: String, total: Int, next: Int, bytes: Long) {
        try {
            val json = JSONObject()
                .put("title", title).put("referer", referer)
                .put("total", total).put("next", next).put("bytes", bytes)
            atomicWrite(stateFile(name), json.toString())
        } catch (e: Exception) { Log.w(TAG, "writeState failed: ${e.message}") }
    }

    private fun readState(name: String): SavedState? = try {
        val f = stateFile(name)
        if (!f.exists()) null else {
            val j = JSONObject(f.readText())
            SavedState(j.optString("title"), j.optString("referer"), j.getInt("total"), j.getInt("next"), j.getLong("bytes"))
        }
    } catch (e: Exception) { null }

    private fun deleteState(name: String) { stateFile(name).delete() }

    private fun deleteJobFiles(name: String, deleteVideo: Boolean) {
        stateFile(name).delete()
        chunkFile(name).delete()
        File(downloadDir(), "$name.state.tmp").delete()
        if (deleteVideo) File(downloadDir(), name).delete()
    }

    private fun readChunkFile(name: String): List<String> = try {
        val f = chunkFile(name)
        if (f.exists()) f.readLines().map { it.trim() }.filter { it.isNotEmpty() } else emptyList()
    } catch (e: Exception) { emptyList() }

    private fun writeMarker(name: String) { try { atomicWrite(markerFile(), name) } catch (e: Exception) { } }
    private fun clearMarker() { markerFile().delete() }
    private fun readMarker(): String? = try {
        markerFile().takeIf { it.exists() }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
    } catch (e: Exception) { null }

    private fun saveCompletedManifest(title: String, fileName: String) {
        synchronized(MANIFEST_LOCK) {
            try {
                val manifest = File(downloadDir(), "completed.json")
                var array = JSONArray()
                if (manifest.exists()) {
                    try {
                        array = JSONArray(manifest.readText())
                    } catch (e: Exception) {
                        manifest.renameTo(File(manifest.parentFile, "completed.json.bad"))
                    }
                }
                array.put(JSONObject().apply {
                    put("title", title)
                    put("fileName", fileName)
                    put("completedAt", System.currentTimeMillis())
                })
                atomicWrite(manifest, array.toString())
            } catch (e: Exception) { Log.w(TAG, "manifest write failed: ${e.message}") }
        }
    }

    // --------------------------------------------------------------- plumbing

    private fun broadcast(fileName: String, status: String, pct: Int, message: String = "") {
        sendBroadcast(Intent(ACTION_PROGRESS).apply {
            setPackage(packageName)
            putExtra("fileName", fileName)
            putExtra("status", status)
            putExtra("pct", pct)
            putExtra("done", status != "progress")
            putExtra("message", message)
        })
    }

    private fun enterForeground(notification: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Log.w(TAG, "startForeground not allowed: ${e.message}")
        }
    }

    private fun updateNotification(title: String, statusText: String, progress: Int) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(title, statusText, progress))
    }

    private fun finishWithNotification(title: String, text: String, progress: Int, done: Boolean) {
        stopForeground(STOP_FOREGROUND_DETACH)
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(title, text, progress, ongoing = false, done = done))
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        currentJob?.let { requestStop(it, "paused") }
        shutDown()
    }

    override fun onDestroy() {
        currentJob?.let { requestStop(it, "interrupted") }
        releaseLocks()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun shutDown() {
        releaseLocks()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun acquireLocks() {
        if (wakeLock?.isHeld != true) Log.i(TAG, "acquireLocks() wake lock not held, acquiring", Throwable("caller"))
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "StreamIndex:DownloadWakeLock")
        }
        if (wakeLock?.isHeld == false) wakeLock?.acquire(6 * 60 * 60 * 1000L)

        if (wifiLock == null) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "StreamIndex:WifiLock")
        }
        if (wifiLock?.isHeld == false) wifiLock?.acquire()
    }

    private fun releaseLocks() {
        if (wakeLock?.isHeld == true) Log.w(TAG, "releaseLocks() releasing held wake lock", Throwable("caller"))
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (e: Exception) { }
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (e: Exception) { }
    }

    private fun buildNotification(
        title: String, statusText: String = "Downloading…", progress: Int = 0,
        ongoing: Boolean = true, done: Boolean = false
    ): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(if (done) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(statusText)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
        if (done) builder.setProgress(0, 0, false) else builder.setProgress(100, progress, ongoing && progress == 0)
        return builder.build()
    }

    companion object {
        const val ACTION_STOP = "com.streamindex.app.action.STOP_DOWNLOAD"
        const val ACTION_CANCEL = "com.streamindex.app.action.CANCEL_DOWNLOAD"
        const val ACTION_PROGRESS = "STREAMINDEX_DOWNLOAD_PROGRESS"
        private const val TAG = "StreamIndexDownload"
        private const val CHANNEL_ID = "downloads"
        private const val NOTIFICATION_ID = 1001
        private val MANIFEST_LOCK = Any()
        private val QUEUE_LOCK = Any()

        fun atomicWrite(target: File, text: String) {
            val tmp = File(target.parentFile, target.name + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(target)) {
                target.delete()
                tmp.renameTo(target)
            }
        }

        private fun queueFile(dir: File) = File(dir, "queue.json")

        private fun readQueue(dir: File): JSONArray = try {
            val f = queueFile(dir)
            if (f.exists()) JSONArray(f.readText()) else JSONArray()
        } catch (e: Exception) { JSONArray() }

        fun enqueue(dir: File, fileName: String, title: String, referer: String) {
            synchronized(QUEUE_LOCK) {
                val arr = readQueue(dir)
                for (i in 0 until arr.length()) {
                    if (arr.getJSONObject(i).optString("fileName") == fileName) return
                }
                arr.put(JSONObject().put("fileName", fileName).put("title", title).put("referer", referer))
                atomicWrite(queueFile(dir), arr.toString())
            }
        }

        fun popQueued(dir: File): JSONObject? = synchronized(QUEUE_LOCK) {
            val arr = readQueue(dir)
            if (arr.length() == 0) {
                null
            } else {
                val first = arr.getJSONObject(0)
                arr.remove(0)
                atomicWrite(queueFile(dir), arr.toString())
                first
            }
        }

        fun removeQueued(dir: File, fileName: String) {
            synchronized(QUEUE_LOCK) {
                val arr = readQueue(dir)
                val kept = JSONArray()
                var changed = false
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    if (o.optString("fileName") == fileName) changed = true else kept.put(o)
                }
                if (changed) atomicWrite(queueFile(dir), kept.toString())
            }
        }

        fun clearQueue(dir: File) {
            synchronized(QUEUE_LOCK) {
                val arr = readQueue(dir)
                for (i in 0 until arr.length()) {
                    File(dir, arr.getJSONObject(i).optString("fileName") + ".chunks").delete()
                }
                queueFile(dir).delete()
            }
        }
    }
}