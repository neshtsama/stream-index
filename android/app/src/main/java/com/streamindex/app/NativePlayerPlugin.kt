package com.streamindex.app

import android.content.Intent
import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import java.io.File

@CapacitorPlugin(name = "NativePlayer")
class NativePlayerPlugin : Plugin() {

    /**
     * Returns the file only if it is a regular, existing file inside filesDir.
     * The trailing separator blocks sibling folders like "files_evil/".
     */
    private fun resolveSafeFile(relative: String): File? {
        val baseDir = context.filesDir.canonicalPath + File.separator
        val candidate = File(context.filesDir, relative)
        return if (candidate.canonicalPath.startsWith(baseDir)
            && candidate.exists()
            && candidate.isFile
        ) candidate else null
    }

    @PluginMethod
    fun playOfflineVideo(call: PluginCall) {
        val currentActivity = activity
        if (currentActivity == null) {
            call.reject("Activity is null")
            return
        }

        val relativePath = call.getString("relativePath")
        if (relativePath.isNullOrEmpty()) {
            call.reject("Relative path is required")
            return
        }

        val primary = resolveSafeFile(relativePath)
        if (primary == null) {
            call.reject("Invalid or missing file path.")
            return
        }

        // Optional playlist (for "next episode"). Every entry goes through the same
        // safety check; entries that fail are skipped. The requested file must be in
        // the list, otherwise we fall back to playing just that one file.
        val playlist = ArrayList<String>()
        try {
            val requested: List<String> = call.getArray("relativePaths")?.toList<String>() ?: emptyList()
            if (requested.size in 2..MAX_PLAYLIST) {
                for (entry in requested) {
                    resolveSafeFile(entry)?.let { playlist.add(it.absolutePath) }
                }
            }
        } catch (e: Exception) {
            playlist.clear()
        }
        if (!playlist.contains(primary.absolutePath)) {
            playlist.clear()
            playlist.add(primary.absolutePath)
        }
        val startIndex = playlist.indexOf(primary.absolutePath)

        val intent = Intent(context, VideoPlayerActivity::class.java).apply {
            putExtra("EXTRA_FILE_PATH", primary.absolutePath)
            putStringArrayListExtra("EXTRA_FILE_PATHS", playlist)
            putExtra("EXTRA_START_INDEX", startIndex)
        }

        currentActivity.startActivity(intent)
        call.resolve()
    }

    /**
     * Returns where the player left each video since the last call, so the web pages can
     * save it as Continue Watching. Only file names are returned, never full paths.
     */
    @PluginMethod
    fun consumePlaybackReports(call: PluginCall) {
        val reports = JSArray()
        for (r in PlaybackReport.drain()) {
            reports.put(JSObject().apply {
                put("fileName", r.fileName)
                put("positionMs", r.positionMs)
                put("durationMs", r.durationMs)
                put("finished", r.finished)
                put("at", r.at)
            })
        }
        call.resolve(JSObject().apply { put("reports", reports) })
    }

    companion object {
        private const val MAX_PLAYLIST = 200
    }
}