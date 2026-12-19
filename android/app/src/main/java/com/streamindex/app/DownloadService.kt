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
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebSettings
import androidx.core.app.NotificationCompat
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.URL
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread

/**
 * Native HLS segment and direct MP4 downloader powered by OkHttp.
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
        @Volatile var activeCall: Call? = null
    }

    private class SavedState(
        val title: String,
        val referer: String,
        val headersJson: String,
        val total: Int,
        val next: Int,
        val bytes: Long,
        val totalBytes: Long = 0L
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
    private val wrapperHeadBuffer = ByteArray(4 * 1024 * 1024)

    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(25, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(25, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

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
            ACTION_CANCEL -> { handleCancel(intent.getStringExtra("fileName")); return START_NOT_STICKY }
        }

        lastStartId = startId

        var title = intent?.getStringExtra("title") ?: getString(R.string.app_name)
        enterForeground(buildNotification(title, "Starting download...", 0))

        var fileName = intent?.getStringExtra("fileName")?.let { File(it).name }?.takeIf { it.isNotEmpty() }
        var referer = intent?.getStringExtra("referer") ?: ""
        var headersJson = intent?.getStringExtra("headersJson") ?: ""

        if (fileName == null) {
            fileName = readMarker()
            if (fileName != null) {
                readState(fileName)?.let {
                    title = it.title
                    referer = it.referer
                    headersJson = it.headersJson
                }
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
            startNativeDownload(title, fileName, urls, referer, headersJson)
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
        try { job.activeCall?.cancel() } catch (e: Exception) { }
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

    private fun startNativeDownload(
        title: String,
        fileName: String,
        urls: List<String>,
        referer: String,
        headersJson: String
    ) {
        val previousJob = currentJob
        val previousThread = currentThread
        previousJob?.let { requestStop(it, "superseded") }

        val handle = JobHandle()
        currentJob = handle
        currentFileName = fileName
        writeMarker(fileName)
        currentThread = thread(start = true, name = "StreamIndexDownload") {
            runDownload(handle, previousThread, title, fileName, urls, referer, headersJson)
        }
    }

    private fun isDirectMp4(fileName: String, urls: List<String>): Boolean {
        if (fileName.endsWith(".mp4", ignoreCase = true)) return true
        return urls.size == 1 && urls[0].substringBefore('?').endsWith(".mp4", ignoreCase = true)
    }

    // ----------------------------------------------------------------- worker

    private fun runDownload(
        handle: JobHandle,
        previous: Thread?,
        title: String,
        fileName: String,
        urls: List<String>,
        referer: String,
        headersJson: String
    ) {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_FOREGROUND)
        try { previous?.join() } catch (e: InterruptedException) { }

        val dest = File(downloadDir(), fileName)
        val total = urls.size
        val directMp4 = isDirectMp4(fileName, urls)

        var next = 0
        var committed = 0L
        var knownTotalBytes = 0L
        val saved = readState(fileName)
        if (saved != null && saved.total == total && saved.next in 0..total &&
            dest.exists() && dest.length() >= saved.bytes
        ) {
            next = saved.next
            committed = saved.bytes
            knownTotalBytes = saved.totalBytes
        } else {
            dest.delete()
            deleteState(fileName)
        }

        fun currentPct(): Int = if (directMp4) {
            if (knownTotalBytes > 0L) ((committed * 100L) / knownTotalBytes).toInt().coerceIn(0, 99) else 0
        } else {
            if (total == 0) 0 else (next * 100) / total
        }

        var outcome = "complete"
        var message = ""
        var lastCode = 0
        var lastBroadcastPct = currentPct()
        var lastBroadcastTime = System.currentTimeMillis()
        var lastNotifyPct = -1

        val initialPct = currentPct()
        val resumed = if (directMp4) committed > 0L else next > 0
        broadcast(fileName, "progress", initialPct)
        updateNotification(title, if (resumed) "Resuming… $initialPct%" else "Starting download...", initialPct)

        try {
            FileOutputStream(dest, true).use { out ->
                val channel = out.channel

                if (directMp4) {
                    var completedDirect = false
                    var retries = 5
                    var lastSavedBytes = committed

                    while (!completedDirect && retries > 0 && handle.stopReason == null) {
                        if (!awaitAllowedNetwork(handle, fileName, title, currentPct())) break

                        val t0 = System.currentTimeMillis()
                        var err: Exception? = null
                        val code = try {
                            fetchDirectMp4(
                                handle = handle,
                                url = urls[0],
                                referer = referer,
                                headersJson = headersJson,
                                out = out,
                                resumeFromBytes = committed,
                                initialTotalBytes = knownTotalBytes
                            ) { bytesNow, totalNow ->
                                committed = bytesNow
                                if (totalNow > 0L) knownTotalBytes = totalNow

                                val now = System.currentTimeMillis()
                                if (committed - lastSavedBytes >= 256 * 1024L) {
                                    lastSavedBytes = committed
                                    writeState(fileName, title, referer, headersJson, total, 0, committed, knownTotalBytes)
                                }

                                val pct = currentPct()
                                if (pct != lastNotifyPct) {
                                    lastNotifyPct = pct
                                    val label = if (knownTotalBytes > 0L) "Downloading… $pct%" else "Downloading… ${committed / (1024 * 1024)} MB"
                                    updateNotification(title, label, pct)
                                }
                                if (pct >= lastBroadcastPct + 1 && now - lastBroadcastTime >= 1000L) {
                                    lastBroadcastPct = pct
                                    lastBroadcastTime = now
                                    broadcast(fileName, "progress", pct)
                                }
                            }
                        } catch (e: Exception) {
                            err = e
                            -1
                        }

                        val dt = System.currentTimeMillis() - t0
                        lastCode = code

                        when {
                            code in 200..299 && handle.stopReason == null -> {
                                out.flush()
                                committed = dest.length()
                                if (knownTotalBytes <= 0L) knownTotalBytes = committed
                                next = total
                                completedDirect = true
                                Log.i(TAG, "mp4 complete ${committed / 1024}KB in ${dt}ms")
                            }
                            code == -2 -> {
                                // Network disallowed mid-stream (e.g., Wi-Fi dropped); outer loop will awaitAllowedNetwork
                                writeState(fileName, title, referer, headersJson, total, 0, committed, knownTotalBytes)
                            }
                            code == 416 && committed > 0L -> {
                                Log.w(TAG, "mp4 HTTP 416 at offset=$committed, restarting from 0")
                                committed = 0L
                                knownTotalBytes = 0L
                                lastSavedBytes = 0L
                                channel.truncate(0L)
                            }
                            code == 401 || code == 403 -> {
                                Log.w(TAG, "mp4 expired code=$code")
                                retries = 0
                            }
                            handle.stopReason != null -> break
                            else -> {
                                Log.w(TAG, "mp4 failed code=$code err=${err?.javaClass?.simpleName}:${err?.message} retries=$retries ${powerDesc()}")
                                retries--
                                if (retries > 0) sleepChecking(handle, 1500)
                            }
                        }
                    }

                    if (!completedDirect && handle.stopReason == null) {
                        if (lastCode == 401 || lastCode == 403) {
                            outcome = "expired"
                            message = "Link expired. Reopen the title and tap Download to resume."
                        } else {
                            outcome = "error"
                            message = "Network error. Will retry when you reopen the app."
                        }
                    }
                } else {
                    while (next < total) {
                        if (handle.stopReason != null) break
                        if (!awaitAllowedNetwork(handle, fileName, title, currentPct())) break

                        var success = false
                        var retries = 5
                        while (!success && retries > 0 && handle.stopReason == null) {
                            if (!awaitAllowedNetwork(handle, fileName, title, currentPct())) break
                            channel.truncate(committed)
                            val t0 = System.currentTimeMillis()
                            var err: Exception? = null
                            val code = try {
                                fetchChunk(handle, urls[next], referer, headersJson, out)
                            } catch (e: Exception) {
                                err = e
                                -1
                            }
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
                        if (next % 10 == 0) writeState(fileName, title, referer, headersJson, total, next, committed)
                        if (next % 20 == 0) Log.i(TAG, "seg $next/$total ok, ${committed / 1024}KB ${powerDesc()}")

                        val pct = currentPct()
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
                else -> writeState(fileName, title, referer, headersJson, total, next, committed, knownTotalBytes)
            }

            if (currentJob !== handle || outcome == "superseded" || outcome == "interrupted") return@synchronized

            val pct = if (outcome == "complete") 100 else currentPct()
            broadcast(fileName, outcome, pct, message)

                       if (outcome == "complete" || outcome == "cancelled") {
                if (outcome == "complete") removeQueued(downloadDir(), fileName)
                val nextItem = takeNextQueued()
                if (nextItem != null) {
                    if (outcome == "complete") notifyFinished(title)
                    currentJob = null
                    startNativeDownload(
                        nextItem.title,
                        nextItem.fileName,
                        nextItem.urls,
                        nextItem.referer,
                        nextItem.headersJson
                    )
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

    private class QueuedItem(
        val title: String,
        val fileName: String,
        val referer: String,
        val headersJson: String,
        val urls: List<String>
    )

    private fun takeNextQueued(): QueuedItem? {
        while (true) {
            val e = popQueued(downloadDir()) ?: return null
            val name = File(e.optString("fileName")).name
            val urls = if (name.isNotEmpty()) readChunkFile(name) else emptyList()
            if (urls.isNotEmpty()) {
                return QueuedItem(
                    e.optString("title", getString(R.string.app_name)),
                    name,
                    e.optString("referer"),
                    e.optString("headersJson"),
                    urls
                )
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

    // --------------------------------------------------- OkHttp + Headers/Cookies

    private fun buildRequest(
        currentUrl: String,
        initialUrl: String,
        referer: String,
        headersJson: String,
        resumeFromBytes: Long = 0L
    ): Request {
        val parsedHeaders = try {
            if (headersJson.isNotBlank()) JSONObject(headersJson) else null
        } catch (e: Exception) { null }

        val defaultUa = try {
            WebSettings.getDefaultUserAgent(this)
        } catch (e: Exception) {
            DEFAULT_USER_AGENT
        }

        val builder = Request.Builder()
            .url(currentUrl)
            .header("Connection", "keep-alive")
            .header("Accept-Encoding", "identity")

        val presentLowerKeys = mutableSetOf<String>()
        var capturedCookie: String? = null

        if (parsedHeaders != null) {
            val keys = parsedHeaders.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = parsedHeaders.optString(key, "")
                if (value.isBlank()) continue
                val lower = key.lowercase()
                when (lower) {
                    "host", "connection", "content-length", "accept-encoding", "range" -> Unit
                    "cookie" -> capturedCookie = value
                    else -> {
                        presentLowerKeys.add(lower)
                        builder.header(key, value)
                    }
                }
            }
        }

        // Apply browser-like Sec-Fetch-* / Sec-Ch-Ua-* headers if not already supplied
        for ((key, value) in BROWSER_HEADERS) {
            if (key.lowercase() !in presentLowerKeys) {
                builder.header(key, value)
            }
        }

        if ("user-agent" !in presentLowerKeys) {
            builder.header("User-Agent", defaultUa)
        }
        if ("referer" !in presentLowerKeys && referer.isNotEmpty()) {
            builder.header("Referer", referer)
        }
        if ("origin" !in presentLowerKeys && referer.isNotEmpty()) {
            val origin = extractOrigin(referer)
            if (origin.isNotEmpty()) {
                builder.header("Origin", origin)
            }
        }
        if ("accept" !in presentLowerKeys) {
            builder.header("Accept", "*/*")
        }

        // Merge live WebView CookieManager cookies with same-host captured cookies
        val liveCookie = try {
            CookieManager.getInstance().getCookie(currentUrl)
        } catch (e: Exception) { null }

        val sameInitialHost = try {
            URL(currentUrl).host.equals(URL(initialUrl).host, ignoreCase = true)
        } catch (e: Exception) { true }

        val cookieToSend = mergeCookies(
            capturedCookie = if (sameInitialHost) capturedCookie else null,
            liveCookie = liveCookie
        )
        if (!cookieToSend.isNullOrBlank()) {
            builder.header("Cookie", cookieToSend)
        }

        if (resumeFromBytes > 0L) {
            builder.header("Range", "bytes=$resumeFromBytes-")
        }

        return builder.build()
    }

    private fun mergeCookies(capturedCookie: String?, liveCookie: String?): String? {
        if (capturedCookie.isNullOrBlank() && liveCookie.isNullOrBlank()) return null
        if (capturedCookie.isNullOrBlank()) return liveCookie
        if (liveCookie.isNullOrBlank()) return capturedCookie

        val merged = linkedMapOf<String, String>()
        for (source in listOf(capturedCookie, liveCookie)) {
            source.split(";")
                .map { it.trim() }
                .filter { it.contains("=") }
                .forEach { pair ->
                    val name = pair.substringBefore("=").trim()
                    val value = pair.substringAfter("=").trim()
                    if (name.isNotEmpty()) {
                        merged[name] = value
                    }
                }
        }
        return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun syncResponseCookies(url: String, response: Response) {
        val setCookies = response.headers("Set-Cookie")
        if (setCookies.isEmpty()) return
        try {
            val cm = CookieManager.getInstance()
            for (cookie in setCookies) {
                cm.setCookie(url, cookie)
            }
            cm.flush()
        } catch (e: Exception) { }
    }

    private fun extractOrigin(referer: String): String {
        return try {
            val uri = Uri.parse(referer)
            val scheme = uri.scheme ?: return ""
            val host = uri.host ?: return ""
            val port = uri.port
            if (port != -1) "$scheme://$host:$port" else "$scheme://$host"
        } catch (e: Exception) {
            ""
        }
    }

    private fun fetchDirectMp4(
        handle: JobHandle,
        url: String,
        referer: String,
        headersJson: String,
        out: FileOutputStream,
        resumeFromBytes: Long,
        initialTotalBytes: Long,
        onProgress: (committedBytes: Long, totalBytes: Long) -> Unit
    ): Int {
        var currentUrl = url
        var redirects = 0
        out.channel.truncate(resumeFromBytes)

        while (true) {
            if (handle.stopReason != null) return -1

            val request = buildRequest(
                currentUrl = currentUrl,
                initialUrl = url,
                referer = referer,
                headersJson = headersJson,
                resumeFromBytes = resumeFromBytes
            )
            val call = okHttpClient.newCall(request)
            handle.activeCall = call

            try {
                call.execute().use { response ->
                    syncResponseCookies(currentUrl, response)
                    val code = response.code

                    if (code in 300..399) {
                        val loc = response.header("Location")
                        if (!loc.isNullOrEmpty() && redirects < 5) {
                            currentUrl = URL(URL(currentUrl), loc).toString()
                            redirects++
                            return@use
                        }
                        return code
                    }

                    if (code in 200..299) {
                        val body = response.body ?: return -1
                        var currentBytes = resumeFromBytes
                        val totalBytes: Long

                        if (code == 206) {
                            val contentRange = response.header("Content-Range") ?: ""
                            val parsedTotal = contentRange.substringAfter('/', "").trim().toLongOrNull() ?: -1L
                            val contentLen = body.contentLength()
                            totalBytes = when {
                                parsedTotal > 0L -> parsedTotal
                                contentLen > 0L -> resumeFromBytes + contentLen
                                else -> initialTotalBytes
                            }
                        } else {
                            // Server ignored Range and sent full stream from byte 0
                            if (resumeFromBytes > 0L) {
                                out.flush()
                                out.channel.truncate(0L)
                                currentBytes = 0L
                            }
                            val contentLen = body.contentLength()
                            totalBytes = if (contentLen > 0L) contentLen else initialTotalBytes
                        }

                        onProgress(currentBytes, totalBytes)

                        var sinceNetCheck = 0L
                        body.byteStream().use { input ->
                            val buffer = ByteArray(64 * 1024)
                            var bytes = input.read(buffer)
                            while (bytes >= 0) {
                                if (handle.stopReason != null) return -1
                                out.write(buffer, 0, bytes)
                                currentBytes += bytes
                                sinceNetCheck += bytes
                                onProgress(currentBytes, totalBytes)

                                if (sinceNetCheck >= 256 * 1024L) {
                                    sinceNetCheck = 0L
                                    if (!networkAllowed()) {
                                        out.flush()
                                        return -2
                                    }
                                }
                                bytes = input.read(buffer)
                            }
                        }
                        out.flush()
                        return code
                    }

                    if (code == 401 || code == 403) {
                        val errSnippet = try {
                            response.body?.string()?.take(200) ?: ""
                        } catch (e: Exception) { "" }
                        Log.w(TAG, "HTTP $code for $currentUrl body=$errSnippet")
                    }
                    return code
                }
            } finally {
                handle.activeCall = null
            }
        }
    }

    private fun isImageWrapped(b: ByteArray, n: Int): Boolean {
        if (n < 4) return false
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        val b2 = b[2].toInt() and 0xFF
        val b3 = b[3].toInt() and 0xFF
        return (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) || (b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47)
    }

    private fun isBoxAt(b: ByteArray, i: Int, n: Int): Boolean {
        if (i + 8 > n) return false
        val size = ((b[i].toLong() and 0xFF) shl 24) or ((b[i + 1].toLong() and 0xFF) shl 16) or
            ((b[i + 2].toLong() and 0xFF) shl 8) or (b[i + 3].toLong() and 0xFF)
        if (size < 8L || size > 64L * 1024 * 1024) return false
        val t = String(b, i + 4, 4, Charsets.ISO_8859_1)
        return t == "ftyp" || t == "styp" || t == "moof" || t == "moov"
    }

    private fun findPayloadStart(b: ByteArray, n: Int): Int {
        var i = 2
        while (i + 8 <= n) {
            if (i + 1316 < n &&
                b[i] == 0x47.toByte() && b[i + 188] == 0x47.toByte() &&
                b[i + 376] == 0x47.toByte() && b[i + 564] == 0x47.toByte() && b[i + 752] == 0x47.toByte() && b[i + 940] == 0x47.toByte() && b[i + 1128] == 0x47.toByte() && b[i + 1316] == 0x47.toByte()
            ) return i
            if (isBoxAt(b, i, n)) return i
            i++
        }
        return -1
    }

    private fun fetchChunk(
        handle: JobHandle,
        url: String,
        referer: String,
        headersJson: String,
        out: OutputStream
    ): Int {
        var currentUrl = url
        var redirects = 0

        while (true) {
            if (handle.stopReason != null) return -1

            val request = buildRequest(
                currentUrl = currentUrl,
                initialUrl = url,
                referer = referer,
                headersJson = headersJson
            )
            val call = okHttpClient.newCall(request)
            handle.activeCall = call

            try {
                call.execute().use { response ->
                    syncResponseCookies(currentUrl, response)
                    val code = response.code

                    if (code in 300..399) {
                        val loc = response.header("Location")
                        if (!loc.isNullOrEmpty() && redirects < 5) {
                            currentUrl = URL(URL(currentUrl), loc).toString()
                            redirects++
                            return@use
                        }
                        return code
                    }

                    if (code in 200..299) {
                        val body = response.body ?: return -1
                        body.byteStream().use { input ->
                            val buffer = ByteArray(64 * 1024)
                            var bytes = input.read(buffer)
                            if (bytes > 0 && isImageWrapped(buffer, bytes)) {
                                val head = wrapperHeadBuffer
                                System.arraycopy(buffer, 0, head, 0, bytes)
                                var have = bytes
                                while (have < head.size) {
                                    val n = input.read(head, have, head.size - have)
                                    if (n < 0) break
                                    have += n
                                }
                                val skip = findPayloadStart(head, have)
                                if (skip < 0) {
                                    Log.e(TAG, "wrapper: payload start not found in first $have bytes for $currentUrl")
                                    throw java.io.IOException("Image wrapper strip failed (payload not found)")
                                }
                                Log.d(TAG, "wrapper: stripped $skip bytes")
                                out.write(head, skip, have - skip)
                                bytes = input.read(buffer)
                            }
                            while (bytes >= 0) {
                                if (handle.stopReason != null) return -1
                                out.write(buffer, 0, bytes)
                                bytes = input.read(buffer)
                            }
                        }
                        return code
                    }

                    if (code == 401 || code == 403) {
                        val errSnippet = try {
                            response.body?.string()?.take(200) ?: ""
                        } catch (e: Exception) { "" }
                        Log.w(TAG, "HTTP $code for $currentUrl body=$errSnippet")
                    }
                    return code
                }
            } finally {
                handle.activeCall = null
            }
        }
    }

    // ------------------------------------------------------------ NetworkChecks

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

    private fun writeState(
        name: String,
        title: String,
        referer: String,
        headersJson: String,
        total: Int,
        next: Int,
        bytes: Long,
        totalBytes: Long = 0L
    ) {
        try {
            val json = JSONObject()
                .put("title", title)
                .put("referer", referer)
                .put("headersJson", headersJson)
                .put("total", total)
                .put("next", next)
                .put("bytes", bytes)
                .put("totalBytes", totalBytes)
            atomicWrite(stateFile(name), json.toString())
        } catch (e: Exception) { Log.w(TAG, "writeState failed: ${e.message}") }
    }

    private fun readState(name: String): SavedState? = try {
        val f = stateFile(name)
        if (!f.exists()) null else {
            val j = JSONObject(f.readText())
            SavedState(
                j.optString("title"),
                j.optString("referer"),
                j.optString("headersJson"),
                j.getInt("total"),
                j.getInt("next"),
                j.getLong("bytes"),
                j.optLong("totalBytes", 0L)
            )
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

        private const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13; Pixel 6) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

        // Browser-like headers to mimic Chrome/Android WebView
        private val BROWSER_HEADERS = mapOf(
            "Sec-Fetch-Dest" to "stream",
            "Sec-Fetch-Mode" to "cors",
            "Sec-Fetch-Site" to "same-site",
            "Accept-Language" to "en-US,en;q=0.9",
            "Sec-Ch-Ua" to "\"Chromium\";v=\"120\", \"Not A(Brand\";v=\"24\"",
            "Sec-Ch-Ua-Mobile" to "?0",
            "Sec-Ch-Ua-Platform" to "\"Android\""
        )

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

        fun enqueue(dir: File, fileName: String, title: String, referer: String, headersJson: String = "") {
            synchronized(QUEUE_LOCK) {
                val arr = readQueue(dir)
                for (i in 0 until arr.length()) {
                    if (arr.getJSONObject(i).optString("fileName") == fileName) return
                }
                arr.put(
                    JSONObject()
                        .put("fileName", fileName)
                        .put("title", title)
                        .put("referer", referer)
                        .put("headersJson", headersJson)
                )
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
