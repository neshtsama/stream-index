package com.streamindex.app

import android.util.Log
import java.io.File
import java.io.RandomAccessFile

/**
 * Seek index for downloaded fragmented MP4 (init segment + moof/mdat pairs).
 * Walks the top-level boxes, reads each moof's start time, and returns the same
 * TsIndex the player already uses, so seeking, duration and resume work.
 */
object Fmp4IndexBuilder {
    private const val TAG = "Fmp4Index"
    private const val MAX_BOX_BYTES = 8L * 1024 * 1024

    private class Track(var id: Int = -1, var timescale: Long = 0L, var handler: String = "")
    private class Frag(var trackId: Int = -1, var base: Long = -1L, var dur: Long = 0L)

    fun isFmp4(file: File): Boolean {
        return try {
            RandomAccessFile(file, "r").use { raf ->
                if (raf.length() < 16L) {
                    false
                } else {
                    val h = ByteArray(8)
                    raf.readFully(h)
                    val type = fourcc(h, 4)
                    type == "ftyp" || type == "styp"
                }
            }
        } catch (e: Exception) {
            false
        }
    }

    private fun u32(b: ByteArray, o: Int): Long =
        ((b[o].toLong() and 0xFF) shl 24) or ((b[o + 1].toLong() and 0xFF) shl 16) or
            ((b[o + 2].toLong() and 0xFF) shl 8) or (b[o + 3].toLong() and 0xFF)

    private fun u64(b: ByteArray, o: Int): Long = (u32(b, o) shl 32) or u32(b, o + 4)

    private fun fourcc(b: ByteArray, o: Int): String = String(b, o, 4, Charsets.ISO_8859_1)

    private fun walk(b: ByteArray, start: Int, end: Int, onBox: (String, Int, Int) -> Unit) {
        var p = start
        while (p + 8 <= end) {
            var size = u32(b, p)
            val type = fourcc(b, p + 4)
            var header = 8
            if (size == 1L) {
                if (p + 16 > end) return
                size = u64(b, p + 8)
                header = 16
            } else if (size == 0L) {
                size = (end - p).toLong()
            }
            if (size < header || p + size > end) return
            onBox(type, p + header, (p + size).toInt())
            p = (p + size).toInt()
        }
    }

    private fun parseMoov(b: ByteArray, tracks: MutableList<Track>) {
        walk(b, 0, b.size) { type, s, e ->
            if (type == "moov") {
                walk(b, s, e) { t2, s2, e2 ->
                    if (t2 == "trak") {
                        val tr = Track()
                        walk(b, s2, e2) { t3, s3, e3 ->
                            if (t3 == "tkhd") {
                                val v = b[s3].toInt() and 0xFF
                                tr.id = u32(b, s3 + (if (v == 1) 20 else 12)).toInt()
                            } else if (t3 == "mdia") {
                                walk(b, s3, e3) { t4, s4, _ ->
                                    if (t4 == "mdhd") {
                                        val v = b[s4].toInt() and 0xFF
                                        tr.timescale = u32(b, s4 + (if (v == 1) 20 else 12))
                                    } else if (t4 == "hdlr") {
                                        tr.handler = fourcc(b, s4 + 8)
                                    }
                                }
                            }
                        }
                        tracks.add(tr)
                    }
                }
            }
        }
    }

    private fun parseMoof(b: ByteArray): List<Frag> {
        val out = ArrayList<Frag>()
        walk(b, 0, b.size) { type, s, e ->
            if (type == "moof") {
                walk(b, s, e) { t2, s2, e2 ->
                    if (t2 == "traf") {
                        val f = Frag()
                        var defDur = 0L
                        walk(b, s2, e2) { t3, s3, e3 ->
                            if (t3 == "tfhd") {
                                val flags = u32(b, s3).toInt() and 0xFFFFFF
                                f.trackId = u32(b, s3 + 4).toInt()
                                var o = s3 + 8
                                if ((flags and 0x1) != 0) o += 8
                                if ((flags and 0x2) != 0) o += 4
                                if ((flags and 0x8) != 0) defDur = u32(b, o)
                            } else if (t3 == "tfdt") {
                                val v = b[s3].toInt() and 0xFF
                                f.base = if (v == 1) u64(b, s3 + 4) else u32(b, s3 + 4)
                            } else if (t3 == "trun") {
                                val flags = u32(b, s3).toInt() and 0xFFFFFF
                                val count = u32(b, s3 + 4).toInt()
                                var o = s3 + 8
                                if ((flags and 0x1) != 0) o += 4
                                if ((flags and 0x4) != 0) o += 4
                                val perSample = (if ((flags and 0x100) != 0) 4 else 0) +
                                    (if ((flags and 0x200) != 0) 4 else 0) +
                                    (if ((flags and 0x400) != 0) 4 else 0) +
                                    (if ((flags and 0x800) != 0) 4 else 0)
                                if ((flags and 0x100) != 0) {
                                    for (i in 0 until count) {
                                        val at = o + i * perSample
                                        if (at + 4 > e3) break
                                        f.dur += u32(b, at)
                                    }
                                } else {
                                    f.dur += defDur * count
                                }
                            }
                        }
                        out.add(f)
                    }
                }
            }
        }
        return out
    }

    fun build(file: File): TsIndex? {
        val started = System.currentTimeMillis()
        val positions = ArrayList<Long>()
        val times = ArrayList<Long>()
        var timescale = 0L
        var videoId = -1
        var endTicks = 0L

        RandomAccessFile(file, "r").use { raf ->
            val length = raf.length()
            val head = ByteArray(16)
            var pos = 0L
            while (pos + 8 <= length) {
                raf.seek(pos)
                raf.readFully(head, 0, 8)
                var size = u32(head, 0)
                val type = fourcc(head, 4)
                if (size == 1L) {
                    if (pos + 16 > length) break
                    raf.readFully(head, 8, 8)
                    size = u64(head, 8)
                } else if (size == 0L) {
                    size = length - pos
                }
                if (size < 8 || pos + size > length) break

                if ((type == "moov" || type == "moof") && size <= MAX_BOX_BYTES) {
                    val box = ByteArray(size.toInt())
                    raf.seek(pos)
                    raf.readFully(box)
                    if (type == "moov") {
                        val tracks = ArrayList<Track>()
                        parseMoov(box, tracks)
                        val video = tracks.firstOrNull { it.handler == "vide" } ?: tracks.firstOrNull()
                        if (video != null) {
                            videoId = video.id
                            timescale = video.timescale
                        }
                    } else if (timescale > 0L) {
                        val frags = parseMoof(box)
                        val f = frags.firstOrNull { it.trackId == videoId } ?: frags.firstOrNull()
                        if (f != null && f.base >= 0L) {
                            val us = f.base * 1_000_000L / timescale
                            if (times.isEmpty() || us > times[times.size - 1]) {
                                positions.add(pos)
                                times.add(us)
                            }
                            endTicks = maxOf(endTicks, f.base + f.dur)
                        }
                    }
                }
                pos += size
            }
        }

        if (positions.size < 2 || timescale <= 0L) {
            Log.w(TAG, "no usable fragments in ${file.name} (points=${positions.size}, timescale=$timescale)")
            return null
        }
        var durationUs = endTicks * 1_000_000L / timescale
        if (durationUs <= times[times.size - 1]) durationUs = times[times.size - 1] + 1
        Log.d(TAG, "fMP4 index for ${file.name}: ${positions.size} fragments, duration=${durationUs / 1_000_000}s, " +
            "built in ${System.currentTimeMillis() - started} ms")
        return TsIndex(positions.toLongArray(), times.toLongArray(), durationUs)
    }
}
