package com.homecore.smarthome

import com.homecore.smarthome.media.MediaItem
import com.homecore.smarthome.media.cameraOfFileName
import com.homecore.smarthome.media.groupMediaByCamera
import com.homecore.smarthome.model.CameraStreamKind
import com.homecore.smarthome.model.DeviceType
import com.homecore.smarthome.model.RoomId
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.model.camerasOnly
import com.homecore.smarthome.model.onlineCameraCount
import com.homecore.smarthome.model.smartHomeOnly
import com.homecore.smarthome.repository.SeedData
import com.homecore.smarthome.ui.cameras.MAX_LIVE_TILES
import com.homecore.smarthome.ui.cameras.normalizeGridColumns
import com.homecore.smarthome.ui.cameras.planLiveTiles
import com.homecore.smarthome.voice.VoiceCommandHandler
import com.homecore.smarthome.voice.VoiceIntent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CamerasTabTest {
    private fun cam(id: String, kind: CameraStreamKind?, online: Boolean = true, stream: String? = "http://x/$id", snap: String? = null) =
        SmartDevice(id, id, id, RoomId.ALL, DeviceType.CAMERA, isOnline = online, streamUrl = stream, snapshotUrl = snap, streamKind = kind)

    @Test fun camerasAreSplitFromSmartHomeLists() {
        val all = SeedData.devices + cam("c1", CameraStreamKind.MJPEG) + cam("c2", CameraStreamKind.RTSP, online = false)
        val smart = all.smartHomeOnly()
        assertTrue(smart.none { it.type == DeviceType.CAMERA })
        assertEquals(all.count { it.type != DeviceType.CAMERA }, smart.size)
        assertEquals(listOf("c1", "c2"), all.camerasOnly().map { it.id })
        assertEquals(1, all.onlineCameraCount())
        assertEquals(all.size, smart.size + all.camerasOnly().size)
    }

    @Test fun voiceNeverControlsCameras() {
        val devices = listOf(cam("cam_front", CameraStreamKind.MJPEG)).let { it.map { c -> c.copy(name = "front door", nameAr = "الباب") } } + SeedData.devices
        val intent = VoiceCommandHandler().parse("turn on front door", devices.smartHomeOnly(), SeedData.scenes)
        if (intent is VoiceIntent.Control) assertTrue(intent.commands.none { it.deviceId == "cam_front" })
        else assertIs<VoiceIntent.Unknown>(intent)
    }

    @Test fun onlyStreamingKindsGoLive() {
        val cams = listOf(
            cam("rtsp", CameraStreamKind.RTSP), cam("hls", CameraStreamKind.HLS), cam("snap", CameraStreamKind.SNAPSHOT, stream = null, snap = "http://x/s.jpg"),
            cam("mjpeg", CameraStreamKind.MJPEG), cam("v720", CameraStreamKind.V720), cam("off", CameraStreamKind.MJPEG, online = false),
        )
        val live = planLiveTiles(cams, cams.map { it.id })
        assertEquals(setOf("mjpeg", "v720"), live)
    }

    @Test fun liveTilesAreLimitedToFourInVisibleOrder() {
        val cams = (1..7).map { cam("m$it", CameraStreamKind.MJPEG) }
        val live = planLiveTiles(cams, cams.map { it.id })
        assertEquals(MAX_LIVE_TILES, live.size)
        assertEquals(setOf("m1", "m2", "m3", "m4"), live)
        // Scrolled: only what is visible counts, and the first four of those win.
        assertEquals(setOf("m4", "m5", "m6", "m7"), planLiveTiles(cams, listOf("m4", "m5", "m6", "m7", "m1")).let { it - "m1" })
        assertEquals(4, planLiveTiles(cams, listOf("m4", "m5", "m6", "m7", "m1")).size)
    }

    @Test fun focusedCameraStaysAThumbnailAndFreesASlot() {
        val cams = (1..5).map { cam("m$it", CameraStreamKind.V720) }
        val live = planLiveTiles(cams, cams.map { it.id }, focusedId = "m1")
        assertFalse("m1" in live)
        assertEquals(setOf("m2", "m3", "m4", "m5"), live)
        assertTrue(planLiveTiles(cams, listOf("zzz", "m2"), max = 0).isEmpty())
    }

    @Test fun gridColumnsFallBackToTwo() {
        assertEquals(1, normalizeGridColumns(1)); assertEquals(4, normalizeGridColumns(4))
        assertEquals(2, normalizeGridColumns(3)); assertEquals(2, normalizeGridColumns(null))
    }

    @Test fun mediaFilesAreGroupedByCamera() {
        assertEquals("Front door", cameraOfFileName("HomeCore_Front_door_20260105-163600.jpg"))
        assertEquals("Cup", cameraOfFileName("HomeCore_Cup_SD_20260105_163600.avi"))
        assertEquals("", cameraOfFileName("random.jpg"))
        fun m(n: String, t: Long) = MediaItem(n, n, "image/jpeg", false, 1, t)
        val groups = groupMediaByCamera(listOf(
            m("HomeCore_A_20260101-000001.jpg", 1), m("other.jpg", 99), m("HomeCore_B_20260101-000002.jpg", 5), m("HomeCore_A_20260102-000001.jpg", 7),
        ))
        assertEquals(listOf("A", "B", ""), groups.map { it.first })
        assertEquals(listOf(7L, 1L), groups.first().second.map { it.modifiedMs })
    }
}
