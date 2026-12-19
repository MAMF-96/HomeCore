package com.homecore.smarthome.ui.camera

import com.homecore.smarthome.integration.camera.v720.V720
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

/** Blocking microphone read, 8 kHz mono 16-bit little-endian PCM. */
interface MicCapture {
    /** Fills up to [len] bytes at [off]; blocks until some are available. Returns the count, or -1 when the device is gone. */
    fun read(buf: ByteArray, off: Int, len: Int): Int
    fun close()
}

/** Sample rate of talk-back audio (the camera plays 8 kHz A-law). */
const val MIC_SAMPLE_RATE = 8_000

/** True where [openMicCapture] can record (Android AudioRecord, desktop javax.sound). */
expect val micCaptureSupported: Boolean

/** Android: RECORD_AUDIO granted. Desktop: true (the device is only known once opened). Elsewhere: false. */
expect fun micPermissionGranted(): Boolean

/** Android: asks for RECORD_AUDIO via the activity's launcher (answer arrives later: the user holds the button again). */
expect fun requestMicPermission()

/**
 * Opens the microphone: 8 kHz mono PCM16. Android uses VOICE_COMMUNICATION plus echo canceller / noise suppressor /
 * automatic gain control where the device has them. Null without permission, device, or platform support.
 */
expect fun openMicCapture(): MicCapture?

/** Own single thread for blocking mic reads: the speaker's [audioDispatcher] must never wait behind (or block) them. */
@OptIn(ExperimentalCoroutinesApi::class)
private val micDispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1)

class MicUnavailableException(message: String) : Exception(message)

/**
 * Microphone as [V720.TALK_PCM_BYTES]-byte PCM chunks (80 ms each), paced by the device in real time. Opens on collection,
 * closes on cancellation. Reads block, so they run on a dedicated thread.
 */
fun micChunks(open: () -> MicCapture? = ::openMicCapture): Flow<ByteArray> = flow {
    val mic = open() ?: throw MicUnavailableException("Microphone unavailable")
    try {
        val buf = ByteArray(V720.TALK_PCM_BYTES)
        while (true) {
            var got = 0
            while (got < buf.size) {
                currentCoroutineContext().ensureActive()
                val n = mic.read(buf, got, buf.size - got)
                if (n < 0) return@flow
                got += n
            }
            emit(buf.copyOf())
        }
    } finally {
        mic.close()
    }
}.flowOn(micDispatcher)
