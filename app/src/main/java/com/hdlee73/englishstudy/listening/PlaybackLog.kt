package com.hdlee73.englishstudy.listening

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A small text log of what stopped the player (errors, pauses and their reason, the service being destroyed), so a
 * "playback stopped in the middle" report can be traced afterwards. The file is `playback.log` in the app's
 * Android/data folder (Samsung My Files can open it); it is trimmed to the newest ~100 KB.
 */
object PlaybackLog {
    private const val MAX_BYTES = 200_000L
    private const val KEEP_BYTES = 100_000
    private val lock = Any()

    fun file(context: Context): File {
        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        return File(dir, "playback.log")
    }

    fun write(context: Context, message: String) {
        runCatching {
            synchronized(lock) {
                val file = file(context)
                if (file.length() > MAX_BYTES) {
                    val tail = file.readBytes().let { it.copyOfRange(it.size - KEEP_BYTES, it.size) }
                    file.writeBytes(tail)
                }
                val time = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
                file.appendText("$time $message\n")
            }
        }
    }
}
