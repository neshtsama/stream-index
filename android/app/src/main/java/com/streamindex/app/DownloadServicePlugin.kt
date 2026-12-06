package com.streamindex.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import org.json.JSONArray
import java.io.File

@CapacitorPlugin(name = "DownloadServicePlugin")
class DownloadServicePlugin : Plugin() {

    private var receiver: BroadcastReceiver? = null

    override fun load() {
        super.load()

        receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val fileName = intent.getStringExtra("fileName") ?: return
                val data = JSObject()
                data.put("fileName", fileName)
                data.put("pct", intent.getIntExtra("pct", 0))
                data.put("done", intent.getBooleanExtra("done", false))
                data.put("status", intent.getStringExtra("status") ?: "progress")
                data.put("message", intent.getStringExtra("message") ?: "")
                notifyListeners("onProgress", data)
            }
        }

        val filter = IntentFilter(DownloadService.ACTION_PROGRESS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
    }

    override fun handleOnDestroy() {
        super.handleOnDestroy()
        receiver?.let { try { context.unregisterReceiver(it) } catch (e: Exception) { } }
    }

    private fun downloadDir(): File =
        File(context.applicationContext.filesDir, "StreamIndex").also { if (!it.exists()) it.mkdirs() }

    private fun writeChunkFile(fileName: String, urls: com.getcapacitor.JSArray) {
        val dir = downloadDir()
        val tmp = File(dir, "$fileName.chunks.tmp")
        tmp.bufferedWriter().use { w ->
            for (i in 0 until urls.length()) {
                val line = urls.optString(i, "").trim()
                if (line.isNotEmpty()) {
                    w.write(line)
                    w.newLine()
                }
            }
        }
        val target = File(dir, "$fileName.chunks")
        if (!tmp.renameTo(target)) {
            target.delete()
            tmp.renameTo(target)
        }
    }

    // Android 13+ keeps a freshly installed app's notifications switched off until it asks.
    // Ask once, the first time a download starts (not at launch, next to the battery prompt).
    private fun askNotificationPermissionOnce() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val act = activity ?: return
        try {
            val granted = androidx.core.content.ContextCompat.checkSelfPermission(
                act, android.Manifest.permission.POST_NOTIFICATIONS
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (granted) return
            val prefs = context.getSharedPreferences("streamindex_prefs", Context.MODE_PRIVATE)
            if (prefs.getBoolean("notif_prompt_asked", false)) return
            prefs.edit().putBoolean("notif_prompt_asked", true).apply()
            act.runOnUiThread {
                try {
                    androidx.core.app.ActivityCompat.requestPermissions(
                        act, arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 4207
                    )
                } catch (e: Exception) { }
            }
        } catch (e: Exception) { }
    }

    @PluginMethod
    fun startService(call: PluginCall) {
        val title = call.getString("title", "StreamIndex Download")
        val fileName = call.getString("fileName")?.let { File(it).name }
        val referer = call.getString("referer", "")
        val headersJson = call.getString("headersJson", "") ?: ""
        val chunkUrlsArray = call.getArray("chunkUrls")

        // Sync wifiOnly setting whenever a download is started
        if (call.data.has("wifiOnly")) {
            val wifiOnly = call.data.optBoolean("wifiOnly", false)
            context.getSharedPreferences("streamindex_prefs", Context.MODE_PRIVATE)
                .edit().putBoolean("wifi_only", wifiOnly).commit()
        }

        if (fileName.isNullOrEmpty()) {
            call.reject("fileName is required")
            return
        }

        val hasUrls = chunkUrlsArray != null && chunkUrlsArray.length() > 0
        try {
            if (hasUrls) {
                writeChunkFile(fileName, chunkUrlsArray!!)
            } else if (!File(downloadDir(), "$fileName.chunks").exists()) {
                call.reject("No segment list for $fileName")
                return
            }
        } catch (e: Exception) {
            call.reject("Could not write segment list: ${e.message}")
            return
        }

        askNotificationPermissionOnce()

        val appContext = context.applicationContext
        val intent = Intent(appContext, DownloadService::class.java).apply {
            putExtra("title", title)
            putExtra("fileName", fileName)
            putExtra("referer", referer)
            putExtra("headersJson", headersJson)
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appContext.startForegroundService(intent)
            } else {
                appContext.startService(intent)
            }
            call.resolve()
        } catch (e: Exception) {
            call.reject("Failed to start foreground service: ${e.message}")
        }
    }

    @PluginMethod
    fun enqueueService(call: PluginCall) {
        val fileName = call.getString("fileName")?.let { File(it).name }
        val chunkUrlsArray = call.getArray("chunkUrls")
        if (fileName.isNullOrEmpty() || chunkUrlsArray == null || chunkUrlsArray.length() == 0) {
            call.reject("fileName and chunkUrls are required")
            return
        }
        try {
            writeChunkFile(fileName, chunkUrlsArray)
            DownloadService.enqueue(
                downloadDir(),
                fileName,
                call.getString("title", "StreamIndex Download") ?: "StreamIndex Download",
                call.getString("referer", "") ?: "",
                call.getString("headersJson", "") ?: ""
            )
            call.resolve()
        } catch (e: Exception) {
            call.reject("Could not queue download: ${e.message}")
        }
    }

    @PluginMethod
    fun stopService(call: PluginCall) {
        try {
            val appContext = context.applicationContext
            appContext.startService(Intent(appContext, DownloadService::class.java).apply {
                action = DownloadService.ACTION_STOP
            })
        } catch (e: Exception) { }
        call.resolve()
    }

    @PluginMethod
    fun cancelService(call: PluginCall) {
        val fileName = call.getString("fileName")
        try {
            val appContext = context.applicationContext
            appContext.startService(Intent(appContext, DownloadService::class.java).apply {
                action = DownloadService.ACTION_CANCEL
                putExtra("fileName", fileName)
            })
        } catch (e: Exception) {
            if (!fileName.isNullOrEmpty()) {
                val name = File(fileName).name
                val dir = downloadDir()
                listOf(name, "$name.vtt", "$name.state", "$name.state.tmp", "$name.chunks").forEach {
                    File(dir, it).delete()
                }
                DownloadService.removeQueued(dir, name)
            }
        }
        call.resolve()
    }

    @PluginMethod
    fun setWifiOnly(call: PluginCall) {
        val enabled = if (call.data.has("enabled")) call.data.optBoolean("enabled", false) else false
        context.getSharedPreferences("streamindex_prefs", Context.MODE_PRIVATE)
            .edit().putBoolean("wifi_only", enabled).commit()
        call.resolve()
    }

    private fun dirSize(f: File): Long {
        if (f.isFile) return f.length()
        var total = 0L
        f.listFiles()?.forEach { total += dirSize(it) }
        return total
    }

    @PluginMethod
    fun clearCache(call: PluginCall) {
        val dir = downloadDir()
        val protectedNames = HashSet<String>()
        try {
            val arr = call.getArray("protectedNames")
            if (arr != null) for (i in 0 until arr.length()) protectedNames.add(File(arr.getString(i)).name)
        } catch (e: Exception) { }
        try {
            val marker = File(dir, "active.job")
            if (marker.isFile) marker.readText().trim().takeIf { it.isNotEmpty() }?.let { protectedNames.add(File(it).name) }
        } catch (e: Exception) { }
        try {
            val q = File(dir, "queue.json")
            if (q.isFile) {
                val a = JSONArray(q.readText())
                for (i in 0 until a.length()) protectedNames.add(File(a.getJSONObject(i).optString("fileName")).name)
            }
        } catch (e: Exception) { }
        val completedText = try {
            val c = File(dir, "completed.json")
            if (c.isFile) c.readText() else ""
        } catch (e: Exception) { "" }

        val now = System.currentTimeMillis()
        val minAgeMs = 10 * 60 * 1000L
        var freedFromDownloads = 0L
        fun remove(f: File) {
            if (!f.isFile) return
            val n = f.length()
            if (f.delete()) freedFromDownloads += n
        }

        val files = dir.listFiles() ?: emptyArray()

        for (f in files) {
            if (f.isFile && f.name.endsWith(".tmp") && now - f.lastModified() > minAgeMs) remove(f)
        }

        for (f in files) {
            if (!f.isFile) continue
            val base = when {
                f.name.endsWith(".state") -> f.name.removeSuffix(".state")
                f.name.endsWith(".chunks") -> f.name.removeSuffix(".chunks")
                else -> continue
            }
            if (base in protectedNames) continue
            if (completedText.contains(base)) continue
            val video = File(dir, base)
            if (now - f.lastModified() < minAgeMs) continue
            if (video.exists() && now - video.lastModified() < minAgeMs) continue
            remove(video)
            remove(File(dir, "$base.vtt"))
            remove(File(dir, "$base.state"))
            remove(File(dir, "$base.state.tmp"))
            remove(File(dir, "$base.chunks"))
        }

        val cacheBefore = dirSize(context.cacheDir)
        File(context.cacheDir, "ts-index").listFiles()?.forEach { try { it.delete() } catch (e: Exception) { } }
        activity?.runOnUiThread { try { bridge.webView.clearCache(true) } catch (e: Exception) { } }

        Handler(Looper.getMainLooper()).postDelayed({
            val cacheFreed = (cacheBefore - dirSize(context.cacheDir)).coerceAtLeast(0L)
            val out = JSObject()
            out.put("freedBytes", freedFromDownloads + cacheFreed)
            out.put("downloadBytes", freedFromDownloads)
            call.resolve(out)
        }, 600)
    }
}