package com.hdlee73.englishstudy.listening

import android.content.Context
import android.net.Uri
import java.io.BufferedInputStream
import java.io.InputStream

/**
 * Measures the true length of an MP3 by walking its frame headers.
 *
 * Players estimate the length of an MP3 without a Xing/VBRI header from the first frame's bitrate, which is far off for
 * VBR files (a 39 minute file showed up as 70 minutes). Adding up the real frame durations is exact for CBR and VBR alike
 * and only reads the file once, sequentially.
 */
object Mp3FrameScanner {
    private val br1L1 = intArrayOf(0, 32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448)
    private val br1L2 = intArrayOf(0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384)
    private val br1L3 = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
    private val br2L1 = intArrayOf(0, 32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256)
    private val br2L23 = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)
    private val rates = arrayOf(intArrayOf(44100, 48000, 32000), intArrayOf(22050, 24000, 16000), intArrayOf(11025, 12000, 8000))

    /** Duration in ms, or null if [uri] is not a plain MP3 stream we can trust (other formats, free-format bitrate, unreadable). */
    fun durationMs(context: Context, uri: Uri): Long? = runCatching {
        val resolver = context.contentResolver
        val size = resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
        resolver.openInputStream(uri)?.use { scan(BufferedInputStream(it, 64 * 1024), size) }
    }.getOrNull()

    internal fun scan(raw: InputStream, fileSize: Long): Long? {
        val input = java.io.PushbackInputStream(raw, 10)
        val probe = ByteArray(10)
        var tagBytes = 0L
        if (!readFully(input, probe)) return null
        if (probe[0] == 'I'.code.toByte() && probe[1] == 'D'.code.toByte() && probe[2] == '3'.code.toByte()) {
            // Skip the ID3v2 tag (synchsafe size in bytes 6..9).
            val tagSize = ((probe[6].toInt() and 0x7F) shl 21) or ((probe[7].toInt() and 0x7F) shl 14) or
                ((probe[8].toInt() and 0x7F) shl 7) or (probe[9].toInt() and 0x7F)
            if (!skipFully(input, tagSize.toLong())) return null
            tagBytes = 10L + tagSize
        } else {
            input.unread(probe)
        }
        val b = ByteArray(4)
        if (!readFully(input, b)) return null
        var header = toInt(b)
        var micros = 0.0
        var frames = 0
        var framedBytes = 0L
        while (true) {
            val len = frameLength(header)
            if (len > 0) {
                micros += samplesPerFrame(header) * 1_000_000.0 / sampleRate(header)
                frames++
                framedBytes += len
                if (!skipFully(input, (len - 4).toLong())) break
                if (!readFully(input, b)) break
                header = toInt(b)
            } else {
                val n = input.read()
                if (n < 0) break
                header = (header shl 8) or n
            }
        }
        return finish(micros, frames, framedBytes + tagBytes, fileSize)
    }

    private fun toInt(b: ByteArray) =
        ((b[0].toInt() and 0xFF) shl 24) or ((b[1].toInt() and 0xFF) shl 16) or ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF)

    private fun finish(micros: Double, frames: Int, framedBytes: Long, fileSize: Long): Long? {
        if (frames < 100) return null
        // Most of the file must be MP3 frames, otherwise this is some other format that happened to contain sync-like bytes.
        if (fileSize > 0 && framedBytes < fileSize * 0.85) return null
        return (micros / 1000.0).toLong().takeIf { it > 0 }
    }

    private fun version(h: Int) = (h shr 19) and 3   // 3 = MPEG1, 2 = MPEG2, 0 = MPEG2.5
    private fun layer(h: Int) = (h shr 17) and 3     // 3 = I, 2 = II, 1 = III

    private fun sampleRate(h: Int): Int = rates[if (version(h) == 3) 0 else if (version(h) == 2) 1 else 2][(h shr 10) and 3]

    private fun samplesPerFrame(h: Int): Int = when (layer(h)) {
        3 -> 384
        2 -> 1152
        else -> if (version(h) == 3) 1152 else 576
    }

    /** Frame size in bytes, or 0 if [h] is not a valid (non free-format) frame header. */
    private fun frameLength(h: Int): Int {
        if ((h ushr 21) and 0x7FF != 0x7FF) return 0
        val v = version(h)
        val l = layer(h)
        if (v == 1 || l == 0) return 0
        val bi = (h shr 12) and 15
        val si = (h shr 10) and 3
        if (bi == 0 || bi == 15 || si == 3) return 0
        val bitrate = 1000 * when {
            v == 3 && l == 3 -> br1L1[bi]
            v == 3 && l == 2 -> br1L2[bi]
            v == 3 -> br1L3[bi]
            l == 3 -> br2L1[bi]
            else -> br2L23[bi]
        }
        val rate = sampleRate(h)
        val pad = (h shr 9) and 1
        return if (l == 3) (12 * bitrate / rate + pad) * 4
        else (if (l == 1 && v != 3) 72 else 144) * bitrate / rate + pad
    }

    private fun readFully(input: InputStream, buf: ByteArray): Boolean {
        var n = 0
        while (n < buf.size) {
            val r = input.read(buf, n, buf.size - n)
            if (r < 0) return false
            n += r
        }
        return true
    }

    private fun skipFully(input: InputStream, count: Long): Boolean {
        var left = count
        while (left > 0) {
            val s = input.skip(left)
            if (s > 0) { left -= s; continue }
            if (input.read() < 0) return false
            left--
        }
        return true
    }
}
