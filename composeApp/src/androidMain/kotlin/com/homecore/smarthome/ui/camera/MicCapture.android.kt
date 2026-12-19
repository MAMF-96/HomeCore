package com.homecore.smarthome.ui.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import com.homecore.smarthome.HomeCoreApplication
import com.homecore.smarthome.media.AndroidAppContext

actual val micCaptureSupported: Boolean = true

actual fun micPermissionGranted(): Boolean =
    AndroidAppContext.context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

actual fun requestMicPermission() {
    (AndroidAppContext.context as? HomeCoreApplication)?.micPermissionRequester?.invoke()
}

@SuppressLint("MissingPermission") // checked by micPermissionGranted()
actual fun openMicCapture(): MicCapture? {
    if (!micPermissionGranted()) return null
    var rec: AudioRecord? = null
    val effects = mutableListOf<android.media.audiofx.AudioEffect>()
    return try {
        val min = AudioRecord.getMinBufferSize(MIC_SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val r = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION, MIC_SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            maxOf(min, 1280) * 2,
        )
        rec = r
        if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); return null }
        // Phone-side 3A, as the vendor app's init3A(): the camera's speaker is next to its microphone, so echo matters.
        val id = r.audioSessionId
        if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(id)?.let { it.enabled = true; effects += it }
        if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(id)?.let { it.enabled = true; effects += it }
        if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(id)?.let { it.enabled = true; effects += it }
        r.startRecording()
        object : MicCapture {
            override fun read(buf: ByteArray, off: Int, len: Int): Int = r.read(buf, off, len).let { if (it < 0) -1 else it }
            override fun close() {
                effects.forEach { runCatching { it.release() } }
                runCatching { r.stop() }
                r.release()
            }
        }
    } catch (e: Throwable) {
        effects.forEach { runCatching { it.release() } }
        runCatching { rec?.release() }
        null
    }
}
