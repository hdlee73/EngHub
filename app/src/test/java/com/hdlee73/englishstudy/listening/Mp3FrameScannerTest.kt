package com.hdlee73.englishstudy.listening

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class Mp3FrameScannerTest {
    // MPEG1 Layer III, 44.1 kHz, no padding. Bitrate index 4 = 56k, 9 = 128k, 14 = 320k.
    private fun frame(bitrateIndex: Int, kbps: Int): ByteArray {
        val len = 144 * kbps * 1000 / 44100
        val f = ByteArray(len)
        f[0] = 0xFF.toByte(); f[1] = 0xFB.toByte(); f[2] = (bitrateIndex shl 4).toByte(); f[3] = 0x00
        return f
    }

    private fun mp3(withId3: Boolean, vbr: Boolean, count: Int): ByteArray {
        val out = ByteArrayOutputStream()
        if (withId3) { out.write(byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0, 0, 0, 1, 0)); out.write(ByteArray(128)) }
        repeat(count) { i ->
            out.write(if (vbr && i < count / 2) frame(4, 56) else if (vbr) frame(14, 320) else frame(9, 128))
        }
        return out.toByteArray()
    }

    private fun scan(b: ByteArray) = Mp3FrameScanner.scan(ByteArrayInputStream(b), b.size.toLong())

    @Test fun cbrDuration() {
        assertEquals(200 * 1152 * 1000L / 44100, scan(mp3(false, false, 200)))
    }

    @Test fun vbrDurationIgnoresBitrateMix() {
        // Duration depends on frame count only, not on the (very different) bitrates.
        assertEquals(200 * 1152 * 1000L / 44100, scan(mp3(true, true, 200)))
    }

    @Test fun id3TagIsSkipped() {
        assertEquals(300 * 1152 * 1000L / 44100, scan(mp3(true, false, 300)))
    }

    @Test fun nonMp3IsRejected() {
        assertNull(scan(ByteArray(50_000) { (it * 31).toByte() }))
    }
}
