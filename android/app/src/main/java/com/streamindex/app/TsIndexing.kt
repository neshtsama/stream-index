@file:OptIn(UnstableApi::class)

package com.streamindex.app

import android.net.Uri
import android.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.ts.TsExtractor
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream

/**
 * Downloaded HLS segments joined into one .ts file contain no PCR timestamps, so
 * ExoPlayer cannot work out the duration or seek on its own.
 *
 * TsIndexBuilder scans the file, realigns stream sync if chunk boundaries break alignment,
 * tracks clock discontinuities across concatenated segments, and records seek points.
 */
class TsIndex(val positions: LongArray, val timesUs: LongArray, val durationUs: Long)

object TsIndexBuilder {
    private const val TAG = "TsIndex"
    private const val PACKET = 188
    private const val SYNC: Byte = 0x47
    private const val CACHE_MAGIC = 0x54534958 // "TSIX"
    private const val CACHE_VERSION = "v2" // v2: seek points are keyframes only

    fun loadOrBuild(file: File, cacheRoot: File): TsIndex? {
        return try {
            val dir = File(cacheRoot, "ts-index")
            dir.mkdirs()
            val cacheFile = File(dir, "${file.name}_${file.length()}_${file.lastModified()}.$CACHE_VERSION.idx")

            val cached = readCache(cacheFile)
            if (cached != null) {
                Log.d(TAG, "index from cache: ${cached.positions.size} points, duration=${cached.durationUs / 1_000_000}s")
                return cached
            }

            val started = System.currentTimeMillis()
            val built = if (Fmp4IndexBuilder.isFmp4(file)) Fmp4IndexBuilder.build(file) else build(file)
            if (built == null) {
                Log.w(TAG, "could not build an index for ${file.name}; seeking disabled")
                return null
            }
            Log.d(TAG, "index built in ${System.currentTimeMillis() - started} ms: " +
                "${built.positions.size} points, duration=${built.durationUs / 1_000_000}s")

            writeCache(cacheFile, built)
            dir.listFiles()?.forEach {
                if (it.name.startsWith(file.name + "_") && it != cacheFile) it.delete()
            }
            built
        } catch (e: Exception) {
            Log.w(TAG, "index failed: ${e.message}")
            null
        }
    }

    fun cachedIndex(file: File, cacheRoot: File): TsIndex? =
        readCache(File(File(cacheRoot, "ts-index"), "${file.name}_${file.length()}_${file.lastModified()}.$CACHE_VERSION.idx"))

    fun snapToSeekPoint(index: TsIndex, positionMs: Long): Long {
        val targetUs = positionMs * 1000L
        var low = 0
        var high = index.timesUs.size - 1
        while (low < high) {
            val mid = (low + high + 1) ushr 1
            if (index.timesUs[mid] <= targetUs) low = mid else high = mid - 1
        }
        return index.timesUs[low] / 1000L
    }

    private fun readCache(f: File): TsIndex? {
        if (!f.isFile) return null
        return try {
            DataInputStream(BufferedInputStream(FileInputStream(f))).use { input ->
                if (input.readInt() != CACHE_MAGIC) return null
                val duration = input.readLong()
                val count = input.readInt()
                if (count < 2 || count > 200_000) return null
                val positions = LongArray(count)
                val times = LongArray(count)
                for (i in 0 until count) {
                    positions[i] = input.readLong()
                    times[i] = input.readLong()
                }
                TsIndex(positions, times, duration)
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun writeCache(f: File, index: TsIndex) {
        try {
            val tmp = File(f.path + ".tmp")
            DataOutputStream(FileOutputStream(tmp)).use { out ->
                out.writeInt(CACHE_MAGIC)
                out.writeLong(index.durationUs)
                out.writeInt(index.positions.size)
                for (i in index.positions.indices) {
                    out.writeLong(index.positions[i])
                    out.writeLong(index.timesUs[i])
                }
            }
            if (!tmp.renameTo(f)) tmp.delete()
        } catch (e: Exception) {
            Log.w(TAG, "could not write index cache: ${e.message}")
        }
    }

    private fun readPacket(input: InputStream, packet: ByteArray): Boolean {
        var read = 0
        while (read < PACKET) {
            val n = input.read(packet, read, PACKET - read)
            if (n < 0) return false
            read += n
        }
        return true
    }

    private fun readPts(p: ByteArray, o: Int): Long =
        ((p[o].toLong() and 0x0E) shl 29) or
            ((p[o + 1].toLong() and 0xFF) shl 22) or
            ((p[o + 2].toLong() and 0xFE) shl 14) or
            ((p[o + 3].toLong() and 0xFF) shl 7) or
            ((p[o + 4].toLong() and 0xFE) shr 1)

    /**
     * True when this video PES start begins a keyframe: the adaptation field's random-access
     * flag is set, or an H.264 IDR slice (NAL type 5) starts in this packet's payload.
     * Seeking to anything else leaves the decoder without a reference frame, so the picture
     * freezes until the next keyframe while the audio carries on.
     */
    private fun isKeyframeStart(p: ByteArray, afc: Int, payloadStart: Int): Boolean {
        if (afc >= 2 && (p[4].toInt() and 0xFF) > 0 && (p[5].toInt() and 0x40) != 0) return true
        var i = payloadStart + 9 + (p[payloadStart + 8].toInt() and 0xFF)
        while (i + 3 < PACKET) {
            if (p[i].toInt() == 0 && p[i + 1].toInt() == 0 && p[i + 2].toInt() == 1 &&
                (p[i + 3].toInt() and 0x1F) == 5
            ) return true
            i++
        }
        return false
    }

    private fun build(file: File): TsIndex? {
        Log.d(TAG, "scanning file=${file.name}, totalSize=${file.length()} bytes")
        // anyFrame lists: a point every 0.5 s (old behaviour, kept as a fallback).
        // key lists: keyframes only, which are the only safe places to start decoding.
        val anyPositions = ArrayList<Long>()
        val anyTimes = ArrayList<Long>()
        val keyPositions = ArrayList<Long>()
        val keyTimes = ArrayList<Long>()
        var videoStarts = 0L
        var keyStarts = 0L
        var firstPts = -1L
        var maxPts = -1L
        var segmentOffset = 0L
        var highestPtsInSegment = 0L
        var position = 0L
        var totalPackets = 0L
        var syncLossCount = 0
        val packet = ByteArray(PACKET)

        BufferedInputStream(FileInputStream(file), 1 shl 20).use { input ->
            while (readPacket(input, packet)) {
                var syncOffset = 0
                while (syncOffset < PACKET && packet[syncOffset] != SYNC) {
                    syncOffset++
                }

                if (syncOffset > 0) {
                    syncLossCount++
                    if (syncOffset == PACKET) {
                        position += PACKET
                        continue
                    }
                    position += syncOffset
                    System.arraycopy(packet, syncOffset, packet, 0, PACKET - syncOffset)
                    var filled = PACKET - syncOffset
                    var eof = false
                    while (filled < PACKET) {
                        val n = input.read(packet, filled, PACKET - filled)
                        if (n < 0) { eof = true; break }
                        filled += n
                    }
                    if (eof || filled < PACKET) break
                }

                val at = position
                position += PACKET
                totalPackets++

                val b1 = packet[1].toInt() and 0xFF
                val pid = ((b1 and 0x1F) shl 8) or (packet[2].toInt() and 0xFF)
                val payloadStartFlag = (b1 and 0x40) != 0
                if (!payloadStartFlag || pid == 0) continue

                val afc = (packet[3].toInt() shr 4) and 0x3
                if ((afc and 1) == 0) continue

                var payloadStart = 4
                if (afc >= 2) payloadStart = 5 + (packet[4].toInt() and 0xFF)

                if (payloadStart + 14 > PACKET) continue
                if (packet[payloadStart].toInt() != 0 ||
                    packet[payloadStart + 1].toInt() != 0 ||
                    packet[payloadStart + 2].toInt() != 1
                ) continue

                val streamId = packet[payloadStart + 3].toInt() and 0xFF
                if (streamId < 0xE0 || streamId > 0xEF) continue
                if ((packet[payloadStart + 7].toInt() and 0x80) == 0) continue

                val rawPts = readPts(packet, payloadStart + 9)

                if (firstPts >= 0 && rawPts < highestPtsInSegment - 180_000L) {
                    segmentOffset += highestPtsInSegment
                    highestPtsInSegment = 0L
                }

                if (rawPts > highestPtsInSegment) {
                    highestPtsInSegment = rawPts
                }

                val pts = rawPts + segmentOffset

                if (firstPts < 0) firstPts = pts
                if (pts > maxPts) maxPts = pts

                val timeUs = ((pts - firstPts) * 1_000_000L / 90_000L).coerceAtLeast(0L)

                videoStarts++
                if (anyTimes.isEmpty() || timeUs >= anyTimes[anyTimes.size - 1] + 500_000L) {
                    anyPositions.add(at)
                    anyTimes.add(timeUs)
                }
                if (isKeyframeStart(packet, afc, payloadStart)) {
                    keyStarts++
                    if (keyTimes.isEmpty() || timeUs >= keyTimes[keyTimes.size - 1] + 500_000L) {
                        keyPositions.add(at)
                        keyTimes.add(timeUs)
                    }
                }
            }
        }

        // Use keyframes when the file has enough of them (at least one per ~15 s of video);
        // otherwise fall back to the old every-0.5-s points so seeking still works.
        val useKeys = keyPositions.size >= 2 && keyPositions.size * 30 >= anyPositions.size
        val positions = if (useKeys) keyPositions else anyPositions
        val times = if (useKeys) keyTimes else anyTimes
        Log.d(TAG, "keyframes: videoStarts=$videoStarts keyStarts=$keyStarts keyAnchors=${keyPositions.size} " +
            "anyAnchors=${anyPositions.size} -> using ${if (useKeys) "KEYFRAMES" else "ANY-FRAME FALLBACK"}")

        Log.d(TAG, "scan complete: fileSize=${file.length()}, scannedBytes=$position, totalPackets=$totalPackets, resyncs=$syncLossCount, anchors=${anyPositions.size}")

        if (positions.size < 2 || firstPts < 0 || maxPts <= firstPts) return null

        if (positions[0] != 0L) {
            if (times[0] == 0L) {
                positions[0] = 0L
            } else {
                positions.add(0, 0L)
                times.add(0, 0L)
            }
        }

        var durationUs = (maxPts - firstPts) * 1_000_000L / 90_000L + 40_000L
        if (durationUs <= times[times.size - 1]) durationUs = times[times.size - 1] + 1
        return TsIndex(positions.toLongArray(), times.toLongArray(), durationUs)
    }
}

private class IndexSeekMap(private val index: TsIndex) : SeekMap {
    override fun isSeekable(): Boolean = true

    override fun getDurationUs(): Long = index.durationUs

    override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
        val times = index.timesUs
        val target = timeUs.coerceIn(0L, index.durationUs)
        var low = 0
        var high = times.size - 1
        while (low < high) {
            val mid = (low + high + 1) ushr 1
            if (times[mid] <= target) low = mid else high = mid - 1
        }
        val first = SeekPoint(times[low], index.positions[low])
        return if (low + 1 < times.size) {
            SeekMap.SeekPoints(first, SeekPoint(times[low + 1], index.positions[low + 1]))
        } else {
            SeekMap.SeekPoints(first)
        }
    }
}

private class IndexedTsExtractor(
    private val delegate: Extractor,
    private val index: TsIndex
) : Extractor {

    override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)

    override fun init(output: ExtractorOutput) {
        output.seekMap(IndexSeekMap(index))
        delegate.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput = output.track(id, type)
            override fun endTracks() = output.endTracks()
            override fun seekMap(seekMap: SeekMap) {}
        })
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int =
        delegate.read(input, seekPosition)

    override fun seek(position: Long, timeUs: Long) {
        delegate.seek(position, timeUs)
    }

    override fun release() {
        delegate.release()
    }
}

class TsIndexExtractorsFactory(private val cacheRoot: File) : ExtractorsFactory {

    override fun createExtractors(): Array<Extractor> =
        DefaultExtractorsFactory().createExtractors()

    override fun createExtractors(
        uri: Uri,
        responseHeaders: Map<String, List<String>>
    ): Array<Extractor> {
        val defaults = DefaultExtractorsFactory()
        val path = if (uri.scheme == "file") uri.path else null
        if (path != null) {
            val index = TsIndexBuilder.loadOrBuild(File(path), cacheRoot)
            if (index != null) {
                val wantFmp4 = Fmp4IndexBuilder.isFmp4(File(path))
                val tsExtractor = defaults.createExtractors(uri, responseHeaders)
                    .firstOrNull {
                        if (wantFmp4) it.underlyingImplementation is FragmentedMp4Extractor
                        else it.underlyingImplementation is TsExtractor
                    }
                if (tsExtractor != null) {
                    return arrayOf<Extractor>(IndexedTsExtractor(tsExtractor, index))
                }
            }
        }
        return defaults.createExtractors(uri, responseHeaders)
    }
}