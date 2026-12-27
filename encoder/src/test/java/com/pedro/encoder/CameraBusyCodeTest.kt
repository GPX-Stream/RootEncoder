package com.pedro.encoder

import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraDevice
import com.pedro.encoder.input.video.Camera2ApiManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** GPX R94 — which thrown open reasons read as busy. */
class CameraBusyCodeTest {

    @Test
    fun `a busy reason reads as the device callback's code for it`() {
        assertEquals(
            CameraDevice.StateCallback.ERROR_CAMERA_IN_USE,
            Camera2ApiManager.busyErrorCode(CameraAccessException.CAMERA_IN_USE),
        )
        assertEquals(
            CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE,
            Camera2ApiManager.busyErrorCode(CameraAccessException.MAX_CAMERAS_IN_USE),
        )
    }

    @Test
    fun `every other reason is not busy, the callback codes included`() {
        listOf(
            CameraAccessException.CAMERA_DISABLED,
            CameraAccessException.CAMERA_DISCONNECTED,
            CameraAccessException.CAMERA_ERROR,
            0,
            -1,
            Int.MAX_VALUE,
        ).forEach { assertNull(Camera2ApiManager.busyErrorCode(it)) }
    }

    @Test
    fun `a throw that is not a camera access fault keeps its text`() {
        assertEquals("Open camera 163 failed", Camera2ApiManager.openFailureText("163", IllegalArgumentException()))
    }
}
