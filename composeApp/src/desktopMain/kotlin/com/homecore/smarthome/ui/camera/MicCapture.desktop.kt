package com.homecore.smarthome.ui.camera

import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem

actual val micCaptureSupported: Boolean = true

actual fun micPermissionGranted(): Boolean = true

actual fun requestMicPermission() = Unit

actual fun openMicCapture(): MicCapture? = runCatching {
    val format = AudioFormat(MIC_SAMPLE_RATE.toFloat(), 16, 1, true, false)
    val line = AudioSystem.getTargetDataLine(format)
    try {
        line.open(format, 1280 * 4)
        line.start()
    } catch (e: Throwable) {
        runCatching { line.close() }
        throw e
    }
    object : MicCapture {
        override fun read(buf: ByteArray, off: Int, len: Int): Int = line.read(buf, off, len).let { if (it < 0) -1 else it }
        override fun close() { runCatching { line.stop() }; line.close() }
    }
}.getOrNull()
