/*
 * Copyright (C) 2024 pedroSG94.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.pedro.encoder.input.video

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import androidx.annotation.RequiresApi
import com.pedro.common.secureGet
import com.pedro.encoder.input.video.Camera2ResolutionCalculator.getOptimalResolution
import com.pedro.encoder.input.video.CameraHelper.Facing
import com.pedro.encoder.input.video.facedetector.FaceDetectorCallback
import com.pedro.encoder.input.video.facedetector.mapCamera2Faces
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Created by pedro on 4/03/17.
 *
 *
 *
 * Class for use surfaceEncoder to buffer encoder.
 * Advantage = you can use all resolutions.
 * Disadvantages = you cant control fps of the stream, because you cant know when the inputSurface
 * was renderer.
 *
 *
 * Note: you can use opengl for surfaceEncoder to buffer encoder on devices 21 < API > 16:
 * https://github.com/google/grafika
 *
 * GPX R41 — nothing in this class assumes it is the only instance: `openGeneration`,
 * `captureSessionExecutor`, `cameraDevice` and every other piece of open/close state are
 * per-instance fields. Two independent instances, each prepared with its own `SurfaceTexture` and
 * opened with its own camera id, run fully isolated from one another — that is the supported way
 * to hold two cameras open at once (gpxstream-app issue #272, Decision 4). See
 * [Companion.canOpenConcurrently] before assuming a device's camera HAL actually allows it.
 */
@RequiresApi(api = Build.VERSION_CODES.LOLLIPOP)
class Camera2ApiManager(context: Context) {
    private val TAG = "Camera2ApiManager"

    private var cameraDevice: CameraDevice? = null
    private var surfaceEncoder: Surface? = null
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var cameraCaptureSession: CameraCaptureSession? = null
    // GPX R88 — volatile: a consumer reads it without [runningLock].
    @Volatile
    var isPrepared: Boolean = false
        private set
    private var cameraId: String = "0"
    private var physicalCameraId: String? = null
    private var facing = Facing.BACK
    private var builderInputSurface: CaptureRequest.Builder? = null
    var templateType: Int = CameraDevice.TEMPLATE_RECORD
    private var initialRequestCustomizer: ((CaptureRequest.Builder, CameraCharacteristics?) -> Unit)? = null
    private var fingerSpacing = 0f
    private var zoomLevel = 0f
    var isLanternEnabled: Boolean = false
        private set
    var isVideoStabilizationEnabled: Boolean = false
        private set
    var isOpticalStabilizationEnabled: Boolean = false
        private set
    var isAutoFocusEnabled: Boolean = true
        private set
    var isAutoExposureEnabled: Boolean = false
        private set
    var isExposureLockEnabled: Boolean = false
        private set
    var isAutoWhiteBalanceEnabled: Boolean = true
        private set
    var isWhiteBalanceLockEnabled: Boolean = false
        private set
    // GPX R82 — volatile: read on the caller's thread, written by an open and a close on others.
    @Volatile
    var isRunning: Boolean = false
        private set
    private var fps = 30

    /**
     * GPX R23 — names the open attempt this manager currently wants. A state callback registered
     * under it carries the generation it was registered under and speaks only while that is still
     * the current one; giving up on an open, or closing the camera, moves it on. [openCameraId]'s
     * own `CameraDevice.StateCallback` guards on it directly; GPX R37 extends the same guard to
     * the `CameraCaptureSession.StateCallback` registered downstream of it in
     * [createCaptureSession].
     *
     * The framework keeps a state callback registered after the caller has stopped waiting for
     * it, so without this a success arriving late would assign [cameraDevice] and start a
     * preview over whichever open replaced it — and a discard attempted from outside would close
     * that replacement rather than the abandoned camera, having no way to tell them apart.
     */
    private val openGeneration = AtomicLong(0)

    /**
     * GPX R82 — orders an open's check-and-set of [isRunning] against [closeCamera]'s generation move.
     * GPX R88 — a close and a reopen change the open state, and an open claims its generation, under it too.
     */
    private val runningLock = Any()

    /**
     * GPX R23 — how long [openCameraId] waits for the framework to resolve an open. The open
     * callback was measured at 13-19 ms on every input of a PDT-FP1 — HDMI capture card, USB
     * camera and the built-in sensor — so this is a liveness bound on a camera service that has
     * stopped answering, not a latency budget a healthy open comes anywhere near.
     */
    private val openTimeoutMs = 3_000L

    /**
     * GPX R36 — one callback executor for this manager's whole life, not one per
     * [createCaptureSession] call. `SessionConfiguration` accepts any `Executor`, but a real,
     * permanently running thread backs whichever one it is given, and nothing here ever shut it
     * down — so a camera that fails and reopens repeatedly (a stale/abandoned target `Surface`,
     * a flapping input) leaked one live thread per attempt. Thousands of identically-named
     * `pool-N-thread-1` threads piled up in an hour-long field incident with no log line naming
     * the cause; the named factory here is so the next `ps -T` dump is self-explanatory. A single
     * reused executor still serializes this manager's own session callbacks, the same as a fresh
     * one per attempt did, just across every attempt instead of within one.
     */
    private val captureSessionExecutor =
        Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "$TAG CaptureSession") }
    private var cameraCallbacks: CameraCallbacks? = null
    private var requiredSize: Size? = null
    var dynamicFps = false

    interface ImageCallback {
        fun onImageAvailable(image: Image)
    }

    private var sensorOrientation = 0
    private var faceSensorScale: Rect? = null
    private var faceDetectorCallback: FaceDetectorCallback? = null
    private var frameCapturedCallback: FrameCapturedCallback? = null
    private var faceDetectionEnabled = false
    private var faceDetectionMode = 0
    private var imageReader: ImageReader? = null
    private var availabilityCallback: CameraManager.AvailabilityCallback? = null

    private var customCaptureCompletedCallback: ((session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) -> Unit)? = null

    init {
        cameraId = try { getCameraIdForFacing(Facing.BACK) } catch (_: Exception) { "0" }
    }

    fun prepareCamera(surfaceTexture: SurfaceTexture, width: Int, height: Int, fps: Int) {
        val optimalResolution = requiredSize ?: getOptimalResolution(Size(width, height), getCameraResolutions(facing))
        Log.i(TAG, "optimal resolution set to: " + optimalResolution.width + "x" + optimalResolution.height)
        surfaceTexture.setDefaultBufferSize(optimalResolution.width, optimalResolution.height)
        // GPX R93 — the old surface's release and the new one's store are one step against closeCamera, which takes
        // and releases the surface under this lock.
        synchronized(runningLock) {
            if (!isRunning) this.surfaceEncoder?.release()
            this.surfaceEncoder = Surface(surfaceTexture)
            this.fps = fps
            isPrepared = true
        }
    }

    fun prepareCamera(surfaceTexture: SurfaceTexture, width: Int, height: Int, fps: Int, facing: Facing) {
        this.facing = facing
        prepareCamera(surfaceTexture, width, height, fps)
    }

    fun prepareCamera(surfaceTexture: SurfaceTexture, width: Int, height: Int, fps: Int, cameraId: String) {
        this.cameraId = cameraId
        this.facing = getFacingByCameraId(cameraManager, cameraId)
        prepareCamera(surfaceTexture, width, height, fps)
    }

    fun prepareCamera(surface: Surface, fps: Int) {
        synchronized(runningLock) { // GPX R93
            this.surfaceEncoder = surface
            this.fps = fps
            isPrepared = true
        }
    }

    // GPX R38 — the camera id travels with the callbacks so a listener can tell which camera reported.
    // GPX R82 — so does the open's tag, set around the session callbacks that run later.
    // GPX R89 — so does the open's verdict, which a session that cannot be built marks failed.
    private fun startPreview(cameraDevice: CameraDevice, handler: Handler, generation: Long, cameraId: String, tag: Any?, verdict: OpenVerdict) {
        try {
            val surface = surfaceEncoder ?: run {
                failOpen(cameraDevice, generation, cameraId, verdict, "You need prepare camera before open it")
                return
            }
            val listSurfaces = mutableListOf<Surface>()
            listSurfaces.add(surface)
            imageReader?.let { listSurfaces.add(it.surface) }
            val captureRequest = drawSurface(cameraDevice, listSurfaces)
            createCaptureSession(
                cameraDevice,
                listSurfaces,
                generation,
                tag,
                onConfigured = onConfigured@{
                    // GPX R93 — the generation check and the store are one step against a close, which would
                    // otherwise miss a session stored just after it and leave it held.
                    val current = synchronized(runningLock) {
                        (openGeneration.get() == generation).also { held -> if (held) cameraCaptureSession = it }
                    }
                    if (!current) {
                        closeStaleSession(it, "Capture session configured after the attempt was abandoned")
                        return@onConfigured
                    }
                    try {
                        it.setRepeatingRequest(
                            captureRequest,
                            if (faceDetectionEnabled || frameCapturedCallback != null || customCaptureCompletedCallback != null) cb else null,
                            handler
                        )
                    } catch (_: IllegalStateException) {
                        // GPX R38 follow-up — cameraId here is the id *this* attempt was opened
                        // for, captured in openCameraId's own closure, not a live re-read. A
                        // newer attempt can already be under way by the time this synchronous
                        // throw is handled (its own openCameraId call racing this one on a
                        // different thread) — reopening this attempt's camera regardless would
                        // waste a hardware cycle and contend with whatever the app actually wants
                        // now, exactly the interference this generation check exists elsewhere in
                        // this file to prevent. Only retry if this attempt is still the current one.
                        reOpen(cameraId, startedFor = generation)
                    } catch (e: Exception) {
                        // GPX R36 — this session just configured successfully, then failed to
                        // start; nothing else on this path was going to close it, unlike the
                        // sibling onConfiguredFailed below. Left open, the next retry's
                        // createCaptureSession call could still be racing this session's own
                        // teardown against the platform. Guarded, not a bare call: close() is a
                        // framework call inside a callback already handling a fault, and letting
                        // it throw here would crash the process over the same failure this catch
                        // exists to survive. Cleared back to null after — every other reader
                        // (applyRequest, tapToFocus, enableAutoFocus/WhiteBalanceLock) already
                        // treats a null session as "nothing to act on", so a closed one left
                        // behind here would just be logging IllegalStateExceptions until the next
                        // open, not misbehaving — but there is no reason to leave that trap set.
                        try {
                            it.close()
                        } catch (closeFault: Exception) {
                            Log.e(TAG, "failed to close the session that failed to start", closeFault)
                        }
                        synchronized(runningLock) { if (cameraCaptureSession === it) cameraCaptureSession = null } // GPX R93
                        failOpen(cameraDevice, generation, cameraId, verdict, "Create capture session failed: " + e.message)
                        Log.e(TAG, "Error", e)
                    }
                },
                onConfiguredFailed = {
                    it.close()
                    failOpen(cameraDevice, generation, cameraId, verdict, "Configuration failed")
                    Log.e(TAG, "Configuration failed")
                },
                handler
            )
        } catch (_: IllegalStateException) {
            // GPX R38 follow-up — same reasoning as the inner onConfigured catch above: only
            // retry this attempt's own camera if it is still the current one.
            reOpen(cameraId, startedFor = generation)
        } catch (e: Exception) {
            failOpen(cameraDevice, generation, cameraId, verdict, "Create capture session failed: " + e.message)
            Log.e(TAG, "Error", e)
        }
    }

    // GPX R89 — an open whose capture session cannot be built ends here: the camera is closed and no longer held
    // or running, and the failure is the last thing the open reports. One failure can arrive twice (the platform
    // both throws from createCaptureSession and posts onConfigureFailed), and a close or a later open may already
    // have taken the device: only the call that takes the device here reports.
    private fun failOpen(cameraDevice: CameraDevice, generation: Long, cameraId: String, verdict: OpenVerdict, error: String) {
        verdict.fail {
            val held = synchronized(runningLock) {
                (openGeneration.get() == generation && this.cameraDevice === cameraDevice).also {
                    if (it) {
                        this.cameraDevice = null
                        cameraCaptureSession = null
                        isRunning = false
                    }
                }
            }
            if (!held) {
                Log.i(TAG, "A session failure of an open already failed or ended; not reported: $error")
                return@fail
            }
            resetControls()
            try {
                cameraDevice.close()
            } catch (closeFault: Exception) {
                Log.e(TAG, "failed to close the camera whose session failed", closeFault)
            }
            cameraCallbacks?.onCameraError(cameraId, error)
        }
    }

    /**
     * GPX R89 — whether one open's capture session has failed. The session reports on its own thread, so marking it
     * failed with its report, and the "opened" report, take turns: "opened" is never said after the failure.
     */
    private class OpenVerdict {
        @Volatile var failed = false
            private set

        @Synchronized
        fun fail(report: () -> Unit) {
            failed = true
            report()
        }

        @Synchronized
        fun unlessFailed(report: () -> Unit) {
            if (!failed) report()
        }
    }



    @Throws(IllegalStateException::class, Exception::class)
    private fun drawSurface(cameraDevice: CameraDevice, surfaces: List<Surface>): CaptureRequest {
        val builderInputSurface = cameraDevice.createCaptureRequest(templateType)
        for (surface in surfaces) builderInputSurface.addTarget(surface)
        builderInputSurface.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        if (dynamicFps) adaptFpsRangeDynamic(fps, builderInputSurface) else adaptFpsRange(fps, builderInputSurface)
        initialRequestCustomizer?.invoke(builderInputSurface, cameraCharacteristics)
        this.builderInputSurface = builderInputSurface
        return builderInputSurface.build()
    }

    private fun adaptFpsRange(expectedFps: Int, builderInputSurface: CaptureRequest.Builder) {
        // GPX R25 — ask the camera actually being opened, not a facing. `facing` has only two
        // values here while Android has three: an external camera (a capture card, a USB camera)
        // reports LENS_FACING_EXTERNAL, which this class squeezes into front-or-back in three
        // different places and gets three different answers. Resolving a facing back to an id
        // therefore lands on the built-in sensor whatever was opened, so every external input had
        // its capture request's frame-rate range negotiated from the phone's own camera.
        val fpsRanges = getSupportedFps(null, cameraId)
        if (fpsRanges.isNotEmpty()) {
            var closestRange = fpsRanges[0]
            var measure = (abs((closestRange.lower - expectedFps).toDouble()) + abs(
                (closestRange.upper - expectedFps).toDouble()
            )).toInt()
            for (range in fpsRanges) {
                if (CameraHelper.discardCamera2Fps(range, facing)) continue
                if (range.lower <= expectedFps && range.upper >= expectedFps) {
                    val curMeasure = abs((((range.lower + range.upper) / 2) - expectedFps).toDouble()).toInt()
                    if (curMeasure < measure) {
                        closestRange = range
                        measure = curMeasure
                    } else if (curMeasure == measure) {
                        if (abs((range.upper - expectedFps).toDouble()) < abs((closestRange.upper - expectedFps).toDouble())) {
                            closestRange = range
                            measure = curMeasure
                        }
                    }
                }
            }
            Log.i(TAG, "fps: " + closestRange.lower + " - " + closestRange.upper)
            builderInputSurface.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, closestRange)
        }
    }

    private fun adaptFpsRangeDynamic(fps: Int, builderInputSurface: CaptureRequest.Builder) {
        val validFps = min(60, fps)
        // Find best FPS range instead of forcing strict [30, 30] which causes HAL duplication stutter
        var bestRange = Range(validFps, validFps)
        try {
            // GPX R25 — was `if (cameraId == "1") FRONT else BACK`, a hardcoded id working around
            // the same two-values-for-three-cases problem. Asking by id removes the guess.
            val supportedRanges = getSupportedFps(null, cameraId)

            // Look for a range that maxes out at our target FPS, but allows dipping to save light (e.g. [24, 30] or [15, 30])
            for (range in supportedRanges) {
                if (range.upper == validFps && range.lower < validFps) {
                    // Try to avoid dropping too low (e.g. [15, 30] can be too choppy, prefer [24, 30])
                    if (range.lower >= 24) {
                        bestRange = range
                        break
                    } else if (bestRange.lower == validFps || range.lower > bestRange.lower) {
                        bestRange = range
                    }
                }
            }
            Log.i(TAG, "Selected dynamic FPS range: $bestRange for target $validFps")
        } catch (e: Exception) {
            Log.e(TAG, "Error finding dynamic FPS range", e)
        }
        builderInputSurface.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, bestRange)
    }

    fun pauseRepeating(): Boolean {
        val session = cameraCaptureSession ?: return false
        return try {
            session.stopRepeating()
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping repeating request", e)
            false
        }
    }

    fun resumeRepeating(): Boolean {
        val session = cameraCaptureSession ?: return false
        val builder = builderInputSurface ?: return false
        return try {
            session.setRepeatingRequest(
                builder.build(),
                if (faceDetectionEnabled || frameCapturedCallback != null || customCaptureCompletedCallback != null) cb else null,
                null
            )
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error resuming repeating request", e)
            false
        }
    }
        
    fun setInitialRequestCustomizer(
        customizer: ((CaptureRequest.Builder, CameraCharacteristics?) -> Unit)?
    ) {
        this.initialRequestCustomizer = customizer
    }

    fun setCustomRequest(request: (CaptureRequest.Builder) -> Unit): Boolean {
        val builderInputSurface = this.builderInputSurface ?: return false
        request(builderInputSurface)
        return applyRequest(builderInputSurface)
    }

    fun setCustomOnCaptureCompletedCallback(
        callback: ((CameraCaptureSession, CaptureRequest, TotalCaptureResult) -> Unit)?
    ) {
        this.customCaptureCompletedCallback = callback
    }

    fun getSupportedFps(size: Size?, facing: Facing): List<Range<Int>> =
        getSupportedFps(size, getCameraIdForFacing(facing))

    /**
     * GPX R25 — the ranges a **named** camera supports.
     *
     * The facing-taking overload above cannot answer this for an external camera: `Facing` has two
     * values and Android has three, so resolving a facing back to an id returns the built-in
     * sensor whatever is actually open. Callers that know which camera they mean should use this.
     */
    fun getSupportedFps(size: Size?, cameraId: String): List<Range<Int>> {
        try {
            val characteristics = cameraManager.getCameraCharacteristics(cameraId)
            val fpsSupported = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return emptyList()
            return if (size != null) {
                val streamConfigurationMap = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val list = mutableListOf<Range<Int>>()
                val fd = streamConfigurationMap?.getOutputMinFrameDuration(SurfaceTexture::class.java, size) ?: return emptyList()
                val maxFPS = (1e9 / fd).toInt()
                for (r in fpsSupported) { if (r.upper <= maxFPS) { list.add(r) } }
                list
            } else listOf(*fpsSupported)
        } catch (e: Exception) {
            Log.e(TAG, "Error", e)
            return emptyList()
        }
    }

    val levelSupported: Int
        get() {
            val characteristics = cameraCharacteristics ?: return -1
            return characteristics.secureGet(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) ?: -1
        }

    fun setRequiredResolution(size: Size?) {
        requiredSize = size
    }

    fun openCameraBack() {
        openCameraFacing(Facing.BACK)
    }

    fun openCameraFront() {
        openCameraFacing(Facing.FRONT)
    }

    fun openLastCamera() {
        openCameraId(cameraId)
    }

    fun setCameraId(cameraId: String) {
        this.cameraId = cameraId
    }

    fun setAvailabilityCallback(callback: CameraManager.AvailabilityCallback?) {
        if (callback == null) {
            availabilityCallback?.let { cameraManager.unregisterAvailabilityCallback(it) }
        } else {
            cameraManager.registerAvailabilityCallback(callback, null)
            availabilityCallback = callback
        }
    }

    var cameraFacing: Facing
        get() = facing
        set(cameraFacing) {
            try {
                val cameraId = getCameraIdForFacing(cameraFacing)
                facing = cameraFacing
                this.cameraId = cameraId
            } catch (e: Exception) {
                Log.e(TAG, "Error", e)
            }
        }

    val cameraResolutionsBack: Array<Size>
        get() = getCameraResolutions(Facing.BACK)

    val cameraResolutionsFront: Array<Size>
        get() = getCameraResolutions(Facing.FRONT)

    fun getCameraResolutions(facing: Facing): Array<Size> = getCameraResolutions(getCameraIdForFacing(facing))

    fun getCameraResolutions(cameraId: String): Array<Size> {
        try {
            val characteristics = cameraManager.getCameraCharacteristics(cameraId)
            val streamConfigurationMap = characteristics.secureGet(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return arrayOf()
            val outputSizes = streamConfigurationMap.getOutputSizes(SurfaceTexture::class.java)
            return outputSizes ?: arrayOf()
        } catch (e: Exception) {
            Log.e(TAG, "Error", e)
            return arrayOf()
        }
    }

    val cameraCharacteristics: CameraCharacteristics?
        get() {
            try {
                return cameraManager.getCameraCharacteristics(cameraId)
            } catch (e: Exception) {
                Log.e(TAG, "Error", e)
                return null
            }
        }

    @RequiresApi(Build.VERSION_CODES.P)
    fun getPhysicalCamerasAvailable(): List<String> {
        return cameraCharacteristics?.physicalCameraIds?.toList() ?: emptyList()
    }

    @RequiresApi(Build.VERSION_CODES.P)
    fun setPhysicalCamera(id: String?) {
        physicalCameraId = id
    }

    @RequiresApi(Build.VERSION_CODES.P)
    fun openPhysicalCamera(id: String?) {
        setPhysicalCamera(id)
        if (isRunning) reOpenCamera(cameraId)
        else openCameraId(cameraId)
    }

    private fun applyRequest(builder: CaptureRequest.Builder): Boolean {
        this.builderInputSurface = builder
        val cameraCaptureSession = this.cameraCaptureSession ?: return false
        try {
            cameraCaptureSession.setRepeatingRequest(
                builder.build(),
                if (faceDetectionEnabled || frameCapturedCallback != null || customCaptureCompletedCallback != null) cb else null, null
            )
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Error", e)
            return false
        }
    }

    private fun clearRegions(): Array<MeteringRectangle>? {
        val sensor = cameraCharacteristics?.secureGet(
            CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return null
        return arrayOf(MeteringRectangle(0, 0, sensor.width(), sensor.height(),
            MeteringRectangle.METERING_WEIGHT_DONT_CARE))
    }

    /**
     * @param mode value from CameraCharacteristics.CONTROL_AWB_MODE_*
     */
    fun enableAutoWhiteBalance(mode: Int): Boolean {
        val characteristics = cameraCharacteristics ?: return false
        val builderInputSurface = this.builderInputSurface ?: return false
        val modes = characteristics.secureGet(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: return false
        if (!modes.contains(mode)) return false
        val maxRegionsAwb = characteristics.secureGet(CameraCharacteristics.CONTROL_MAX_REGIONS_AWB) ?: 0
        if (maxRegionsAwb > 0) {
            clearRegions()?.let { builderInputSurface.set(CaptureRequest.CONTROL_AWB_REGIONS, it) }
        }
        builderInputSurface.set(CaptureRequest.CONTROL_AWB_MODE, mode)
        isAutoWhiteBalanceEnabled = applyRequest(builderInputSurface)
        return isAutoWhiteBalanceEnabled
    }

    fun disableAutoWhiteBalance() {
        val characteristics = cameraCharacteristics ?: return
        val builderInputSurface = this.builderInputSurface ?: return
        val modes = characteristics.secureGet(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: return
        if (!modes.contains(CaptureRequest.CONTROL_AWB_MODE_OFF)) return
        builderInputSurface.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
        applyRequest(builderInputSurface)
        isAutoWhiteBalanceEnabled = false
    }

    fun getAutoWhiteBalanceModesAvailable(): List<Int> {
        val characteristics = cameraCharacteristics ?: return listOf()
        return characteristics.secureGet(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.toList() ?: listOf()
    }

    fun getWhiteBalance(): Int {
        val default = CameraCharacteristics.CONTROL_AWB_MODE_AUTO
        val builderInputSurface = this.builderInputSurface ?: return default
        return builderInputSurface.secureGet(CaptureRequest.CONTROL_AWB_MODE) ?: default
    }

    fun setColorCorrectionGains(red: Float, greenEven: Float, greenOdd: Float, blue: Float): Boolean {
        val characteristics = cameraCharacteristics ?: return false
        val builderInputSurface = this.builderInputSurface ?: return false
        val modes = characteristics.secureGet(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES) ?: return false
        if (!modes.contains(CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)) return false
        builderInputSurface.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
        builderInputSurface.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
        builderInputSurface.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, characteristics.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1))
        val vector = RggbChannelVector(red, greenEven, greenOdd, blue)
        builderInputSurface.set(CaptureRequest.COLOR_CORRECTION_GAINS, vector)
        return applyRequest(builderInputSurface)
    }

    fun enableAutoExposure(): Boolean {
        val characteristics = cameraCharacteristics ?: return false
        val builderInputSurface = this.builderInputSurface ?: return false
        val modes = characteristics.secureGet(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES) ?: return false
        if (!modes.contains(CaptureRequest.CONTROL_AE_MODE_ON)) return false
        val maxRegionsAe = characteristics.secureGet(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
        if (maxRegionsAe > 0) {
            clearRegions()?.let { builderInputSurface.set(CaptureRequest.CONTROL_AE_REGIONS, it) }
        }
        builderInputSurface.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        isAutoExposureEnabled = applyRequest(builderInputSurface)
        return isAutoExposureEnabled
    }

    fun disableAutoExposure() {
        val characteristics = cameraCharacteristics ?: return
        val builderInputSurface = this.builderInputSurface ?: return
        val modes = characteristics.secureGet(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES) ?: return
        if (!modes.contains(CaptureRequest.CONTROL_AE_MODE_ON)) return
        builderInputSurface.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
        applyRequest(builderInputSurface)
        isAutoExposureEnabled = false
    }

    /**
     * Lock auto exposure to the current value. The camera will stop adjusting exposure
     * automatically (useful to avoid exposure changes produced by faces or lighting changes).
     * @return true if success, false if fail (not supported or called before start camera)
     */
    fun enableExposureLock(): Boolean {
        val characteristics = cameraCharacteristics ?: return false
        val builderInputSurface = this.builderInputSurface ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val available = characteristics.secureGet(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) ?: return false
            if (!available) return false
        }
        builderInputSurface.set(CaptureRequest.CONTROL_AE_LOCK, true)
        isExposureLockEnabled = applyRequest(builderInputSurface)
        return isExposureLockEnabled
    }

    fun disableExposureLock() {
        val builderInputSurface = this.builderInputSurface ?: return
        builderInputSurface.set(CaptureRequest.CONTROL_AE_LOCK, false)
        applyRequest(builderInputSurface)
        isExposureLockEnabled = false
    }

    /**
     * Lock auto white balance to the current value. The camera will stop adjusting white balance
     * automatically (useful to avoid color shifts from lighting changes).
     * @return true if success, false if fail (not supported or called before start camera)
     */
    fun enableWhiteBalanceLock(): Boolean {
        val characteristics = cameraCharacteristics ?: return false
        val builderInputSurface = this.builderInputSurface ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val available = characteristics.secureGet(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) ?: return false
            if (!available) return false
        }
        builderInputSurface.set(CaptureRequest.CONTROL_AWB_LOCK, true)
        isWhiteBalanceLockEnabled = applyRequest(builderInputSurface)
        return isWhiteBalanceLockEnabled
    }

    fun disableWhiteBalanceLock() {
        val builderInputSurface = this.builderInputSurface ?: return
        builderInputSurface.set(CaptureRequest.CONTROL_AWB_LOCK, false)
        applyRequest(builderInputSurface)
        isWhiteBalanceLockEnabled = false
    }

    fun enableVideoStabilization(): Boolean {
        val characteristics = cameraCharacteristics ?: return false
        val builderInputSurface = this.builderInputSurface ?: return false
        val modes = characteristics.secureGet(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: return false
        if (!modes.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)) return false
        builderInputSurface.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
        isVideoStabilizationEnabled = applyRequest(builderInputSurface)
        return isVideoStabilizationEnabled
    }

    fun disableVideoStabilization() {
        val characteristics = cameraCharacteristics ?: return
        val builderInputSurface = this.builderInputSurface ?: return
        val modes = characteristics.secureGet(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: return
        if (!modes.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)) return
        builderInputSurface.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        applyRequest(builderInputSurface)
        isVideoStabilizationEnabled = false
    }

    fun enableOpticalVideoStabilization(): Boolean {
        val characteristics = cameraCharacteristics ?: return false
        val builderInputSurface = this.builderInputSurface ?: return false
        val opticalStabilizationModes = characteristics.secureGet(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: return false
        if (!opticalStabilizationModes.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)) return false
        builderInputSurface.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
        isOpticalStabilizationEnabled = applyRequest(builderInputSurface)
        return isOpticalStabilizationEnabled
    }

    fun disableOpticalVideoStabilization() {
        val characteristics = cameraCharacteristics ?: return
        val builderInputSurface = this.builderInputSurface ?: return
        val modes = characteristics.secureGet(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: return
        if (!modes.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)) return
        builderInputSurface.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
        applyRequest(builderInputSurface)
        isOpticalStabilizationEnabled = false
    }

    fun setFocusDistance(distance: Float) {
        val builderInputSurface = this.builderInputSurface ?: return
        builderInputSurface.set(CaptureRequest.LENS_FOCUS_DISTANCE, max(0f, distance))
        applyRequest(builderInputSurface)
    }

    fun getCurrentCameraId()  = cameraId

    var exposure: Int
        get() {
            val builderInputSurface = this.builderInputSurface ?: return 0
            return builderInputSurface.secureGet(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION) ?: 0
        }
        set(value) {
            val characteristics = cameraCharacteristics ?: return
            val builderInputSurface = this.builderInputSurface ?: return
            val supportedExposure = characteristics.secureGet(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: return
            val v = value.coerceIn(supportedExposure.lower, supportedExposure.upper)
            builderInputSurface.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, v)
            applyRequest(builderInputSurface)
        }


    val maxExposure: Int
        get() {
            val characteristics = cameraCharacteristics ?: return 0
            val supportedExposure = characteristics.secureGet(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)?.upper ?: 0
            return supportedExposure
        }

    val minExposure: Int
        get() {
            val characteristics = cameraCharacteristics ?: return 0
            val supportedExposure = characteristics.secureGet(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)?.lower ?: 0
            return supportedExposure
        }

    private fun getTapRect(view: View, event: MotionEvent): MeteringRectangle? {
        val characteristics = cameraCharacteristics ?: return null
        val sensorArraySize = characteristics.secureGet(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return null

        val x = event.x
        val y = event.y
        val focusX = (x / view.width.toFloat()) * sensorArraySize.width()
        val focusY = (y / view.height.toFloat()) * sensorArraySize.height()
        return MeteringRectangle(
            (focusX - 100).toInt().coerceIn(0, sensorArraySize.width()),
            (focusY - 100).toInt().coerceIn(0, sensorArraySize.height()),
            (100 * 2).coerceIn(0, sensorArraySize.width()),
            (100 * 2).coerceIn(0, sensorArraySize.height()),
            MeteringRectangle.METERING_WEIGHT_MAX
        )
    }

    fun tapToFocus(view: View, event: MotionEvent): Boolean {
        val builderInputSurface = this.builderInputSurface ?: return false
        val session = cameraCaptureSession ?: return false
        val characteristics = cameraCharacteristics ?: return false
        if ((characteristics.secureGet(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) == 0) return false
        val focusRect = getTapRect(view, event) ?: return false
        val focusTag = "focus"

        val captureCallbackHandler: CameraCaptureSession.CaptureCallback =
            object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    super.onCaptureCompleted(session, request, result)
                    if (request.tag == focusTag) {
                        session.stopRepeating()
                        val area = request.get(CaptureRequest.CONTROL_AF_REGIONS)
                        builderInputSurface.setTag("")
                        builderInputSurface.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
                        builderInputSurface.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                        builderInputSurface.set(CaptureRequest.CONTROL_AF_REGIONS, area)
                        applyRequest(builderInputSurface)
                    }
                }
            }
        try {
            session.stopRepeating()
            builderInputSurface.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
            builderInputSurface.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            session.capture(builderInputSurface.build(), captureCallbackHandler, null)

            builderInputSurface.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(focusRect))
            builderInputSurface.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
            builderInputSurface.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            builderInputSurface.setTag(focusTag)
            session.capture(builderInputSurface.build(), captureCallbackHandler, null)
            isAutoFocusEnabled = true
            return true
        } catch (_: Exception) {
            return false
        }
    }

    /**
     * Tap to meter exposure at a specific point.
     *
     * @param view The view where the touch event occurred
     * @param event The touch event containing coordinates
     * @return true if successful, false otherwise
     */
    fun tapToMeterExposure(view: View, event: MotionEvent): Boolean {
        if (isExposureLockEnabled) return false
        val builderInputSurface = this.builderInputSurface ?: return false
        val characteristics = cameraCharacteristics ?: return false
        if ((characteristics.secureGet(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0) == 0) return false
        val aeRect = getTapRect(view, event) ?: return false

        return try {
            builderInputSurface.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(aeRect))
            builderInputSurface.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            isAutoExposureEnabled = applyRequest(builderInputSurface)
            isAutoExposureEnabled
        } catch (e: Exception) {
            Log.e(TAG, "Error setting AE region", e)
            false
        }
    }

    /**
     * Tap to meter white balance at a specific point.
     *
     * @param view The view where the touch event occurred
     * @param event The touch event containing coordinates
     * @return true if successful, false otherwise
     */
    fun tapToMeterWhiteBalance(view: View, event: MotionEvent): Boolean {
        if (isWhiteBalanceLockEnabled) return false
        val builderInputSurface = this.builderInputSurface ?: return false
        val characteristics = cameraCharacteristics ?: return false
        if ((characteristics.secureGet(CameraCharacteristics.CONTROL_MAX_REGIONS_AWB) ?: 0) == 0) return false
        val awbRect = getTapRect(view, event) ?: return false

        return try {
            builderInputSurface.set(CaptureRequest.CONTROL_AWB_REGIONS, arrayOf(awbRect))
            builderInputSurface.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
            isAutoWhiteBalanceEnabled = applyRequest(builderInputSurface)
            isAutoWhiteBalanceEnabled
        } catch (e: Exception) {
            Log.e(TAG, "Error setting AWB region", e)
            false
        }
    }

    /**
     * Select camera facing
     *
     * @param selectedCameraFacing - CameraCharacteristics.LENS_FACING_FRONT,
     * CameraCharacteristics.LENS_FACING_BACK,
     * CameraCharacteristics.LENS_FACING_EXTERNAL
     */
    fun openCameraFacing(selectedCameraFacing: Facing) {
        try {
            val cameraId = getCameraIdForFacing(selectedCameraFacing)
            openCameraId(cameraId)
        } catch (e: Exception) {
            Log.e(TAG, "Error", e)
        }
    }

    val isLanternSupported: Boolean
        get() {
            val characteristics = cameraCharacteristics ?: return false
            val available = characteristics.secureGet(CameraCharacteristics.FLASH_INFO_AVAILABLE) ?: return false
            return available
        }

    /**
     * @required: <uses-permission android:name="android.permission.FLASHLIGHT"></uses-permission>
     */
    @Throws(Exception::class)
    fun enableLantern() {
        val builderInputSurface = this.builderInputSurface ?: return
        if (isLanternSupported) {
            try {
                builderInputSurface.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_TORCH)
                isLanternEnabled = applyRequest(builderInputSurface)
            } catch (e: Exception) {
                Log.e(TAG, "Error", e)
            }
        } else {
            Log.e(TAG, "Lantern unsupported")
            throw Exception("Lantern unsupported")
        }
    }

    /**
     * @required: <uses-permission android:name="android.permission.FLASHLIGHT"></uses-permission>
     */
    fun disableLantern() {
        val characteristics = cameraCharacteristics ?: return
        val builderInputSurface = this.builderInputSurface ?: return
        val available = characteristics.secureGet(CameraCharacteristics.FLASH_INFO_AVAILABLE) ?: return
        if (available) {
            try {
                builderInputSurface.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF)
                applyRequest(builderInputSurface)
                isLanternEnabled = false
            } catch (e: Exception) {
                Log.e(TAG, "Error", e)
            }
        }
    }

    fun enableAutoFocus(): Boolean {
        var result = false
        val characteristics = cameraCharacteristics ?: return false
        val supportedFocusModes = characteristics.secureGet(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: return false
        val builderInputSurface = this.builderInputSurface ?: return false
        try {
            if (supportedFocusModes.isNotEmpty()) {
                //cancel any existing AF trigger and clear the regions set by tapToFocus.
                builderInputSurface.setTag("")
                val maxRegionsAf = characteristics.secureGet(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
                if (maxRegionsAf > 0) {
                    clearRegions()?.let { builderInputSurface.set(CaptureRequest.CONTROL_AF_REGIONS, it) }
                }
                builderInputSurface.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
                builderInputSurface.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                runCatching {
                    cameraCaptureSession?.capture(builderInputSurface.build(), null, null)
                }.onFailure { Log.e(TAG, "Error", it) }
                // Prefer CONTINUOUS_VIDEO: same smooth AF as CONTINUOUS_PICTURE but defers
                // fine adjustments to not interrupt frame delivery (no dropped frames on focus hunt).
                if (supportedFocusModes.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)) {
                    builderInputSurface.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                    isAutoFocusEnabled = true
                } else if (supportedFocusModes.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)) {
                    builderInputSurface.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    isAutoFocusEnabled = true
                } else if (supportedFocusModes.contains(CaptureRequest.CONTROL_AF_MODE_AUTO)) {
                    builderInputSurface.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                    isAutoFocusEnabled = true
                } else {
                    builderInputSurface.set(CaptureRequest.CONTROL_AF_MODE, supportedFocusModes[0])
                    isAutoFocusEnabled = false
                }
                builderInputSurface.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                applyRequest(builderInputSurface)
            }
            result = isAutoFocusEnabled
        } catch (e: Exception) {
            isAutoFocusEnabled = false
            Log.e(TAG, "Error", e)
        }
        return result
    }

    fun disableAutoFocus(): Boolean {
        val characteristics = cameraCharacteristics ?: return false
        val builderInputSurface = this.builderInputSurface ?: return false
        val supportedFocusModes = characteristics.secureGet(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: return false
        for (mode in supportedFocusModes) {
            runCatching {
                if (mode == CaptureRequest.CONTROL_AF_MODE_OFF) {
                    builderInputSurface.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                    applyRequest(builderInputSurface)
                    isAutoFocusEnabled = false
                    return true
                }
            }.onFailure { Log.e(TAG, "Error", it) }
        }
        return false
    }

    fun enableFaceDetection(faceDetectorCallback: FaceDetectorCallback?): Boolean {
        val characteristics = cameraCharacteristics ?: return false
        val builderInputSurface = this.builderInputSurface ?: return false
        faceSensorScale = characteristics.secureGet(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        sensorOrientation = characteristics.secureGet(CameraCharacteristics.SENSOR_ORIENTATION) ?: return false
        val fd = characteristics.secureGet(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES) ?: return false
        val maxFD = characteristics.secureGet(CameraCharacteristics.STATISTICS_INFO_MAX_FACE_COUNT) ?: return false
        if (fd.isEmpty() || maxFD <= 0) return false
        this.faceDetectorCallback = faceDetectorCallback
        faceDetectionEnabled = true
        faceDetectionMode = fd.toList().max()
        builderInputSurface.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, faceDetectionMode)
        applyRequest(builderInputSurface)
        return true
    }


    fun enableFrameCaptureCallback(frameCapturedCallback: FrameCapturedCallback?) {
        this.frameCapturedCallback = frameCapturedCallback
    }

    fun disableFaceDetection() {
        if (faceDetectionEnabled) {
            faceDetectorCallback = null
            faceDetectionEnabled = false
            faceDetectionMode = 0
            builderInputSurface?.let {
                it.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF)
                applyRequest(it)
            }
        }
    }

    fun isFaceDetectionEnabled() = faceDetectionEnabled

    fun setCameraCallbacks(cameraCallbacks: CameraCallbacks?) {
        this.cameraCallbacks = cameraCallbacks
    }

    private val cb: CameraCaptureSession.CaptureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            customCaptureCompletedCallback?.invoke(session, request, result)

            val faces = result.get(CaptureResult.STATISTICS_FACES) ?: return
            faceDetectorCallback?.onGetFaces(
                faces = mapCamera2Faces(faces = faces),
                scaleSensor = faceSensorScale,
                sensorOrientation = sensorOrientation
            )
        }

        override fun onCaptureStarted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            timestamp: Long,
            frameNumber: Long
        ) {
            frameCapturedCallback?.onFrameCaptured(
                frameNumber = frameNumber,
                timestamp = timestamp
            )
        }
    }

    @SuppressLint("MissingPermission")
    fun openCameraId(cameraId: String) {
        this.cameraId = cameraId
        // GPX R88 — the prepared check, the claim and taking a device still held are one step against
        // closeCamera and a reopen. Left in place, a held device would be assigned over and never closed.
        val device: CameraDevice?
        val session: CameraCaptureSession?
        val generation: Long
        synchronized(runningLock) {
            if (!isPrepared) throw IllegalStateException("You need prepare camera before open it")
            device = cameraDevice
            cameraDevice = null
            session = cameraCaptureSession
            cameraCaptureSession = null
            isRunning = false
            generation = openGeneration.incrementAndGet()
        }
        if (device != null) {
            resetControls()
            session?.close()
            device.close()
        }
        openClaimed(cameraId, generation)
    }

    /** GPX R88 — opens [cameraId] as [generation]. A close or a later open since the claim leaves nothing to do. */
    private fun openClaimed(cameraId: String, generation: Long) {
        if (openGeneration.get() == generation) {
            // GPX R23 — one latch per attempt, so an abandoned open cannot hand a spare permit to
            // the next one. The shared semaphore this replaces could: a camera that opened and
            // later disconnected released twice against the one acquire its open consumed, and
            // the following open then returned immediately with nothing open.
            val resolved = CountDownLatch(1)
            // GPX R82 — the caller's open tag, set around every report this open makes, and whether
            // this open's own onOpened resolved the wait (an error, a disconnect or a discard also do).
            val tag = CameraOpenTag.current()
            val openedHere = AtomicBoolean(false)
            val verdict = OpenVerdict() // GPX R89
            val cameraHandlerThread = HandlerThread("$TAG Id = $cameraId")
            cameraHandlerThread.start()
            val handler = Handler(cameraHandlerThread.looper)
            try {
                // GPX R36 — this specific call, not the wider try block below, is wrapped so a
                // synchronous throw here can quit cameraHandlerThread's looper before propagating.
                // openCamera can throw before the framework ever registers the callback below (an
                // id the camera service no longer knows, most often an input that was just
                // unplugged) — nothing will ever call onClosed to quit this attempt's handler
                // thread otherwise, and it is left running forever. Scoped to just this call:
                // getCameraCharacteristics further down can also throw, after a genuinely
                // successful open, and quitting there would drop that live device's own later
                // callbacks.
                try {
                    cameraManager.openCamera(cameraId, object: CameraDevice.StateCallback() {
                    override fun onOpened(cameraDevice: CameraDevice) {
                        // GPX R82 — the generation check and the device assignment are one step against
                        // closeCamera's generation move, so a close cannot land between them and leave
                        // a device assigned that nothing closes.
                        val current = synchronized(runningLock) {
                            (openGeneration.get() == generation).also { if (it) this@Camera2ApiManager.cameraDevice = cameraDevice }
                        }
                        if (!current) {
                            // GPX R23 — given up on, and now open regardless. Closing it here
                            // rather than leaving that to the caller is the point of the
                            // generation: by now the manager's own field may hold a later,
                            // legitimate camera, and a discard from outside would close that one.
                            // onClosed then quits this attempt's handler thread.
                            cameraDevice.close()
                            resolved.countDown()
                            Log.i(TAG, "Camera opened after the attempt was abandoned; discarded")
                            return
                        }
                        CameraOpenTag.withTag(tag) { // GPX R82
                            startPreview(cameraDevice, handler, generation, cameraId, tag, verdict)
                            // GPX R89 — not for a session that failed, nor for one startPreview replaced with a
                            // reopen (or a close overtook): that reopen reports for itself.
                            val opened = !verdict.failed && openGeneration.get() == generation
                            openedHere.set(opened)
                            resolved.countDown()
                            if (opened) {
                                verdict.unlessFailed { cameraCallbacks?.onCameraOpened(cameraId) }
                                Log.i(TAG, "Camera opened")
                            }
                        }
                    }

                    override fun onClosed(camera: CameraDevice) {
                        super.onClosed(camera)
                        handler.looper.quitSafely()
                    }

                    override fun onDisconnected(cameraDevice: CameraDevice) {
                        cameraDevice.close()
                        resolved.countDown()
                        // GPX R23 — an abandoned attempt reports to nobody; the consumer is
                        // holding a later camera and would read this as that one failing.
                        if (openGeneration.get() != generation) {
                            Log.i(TAG, "An abandoned attempt disconnected; not reported")
                            return
                        }
                        CameraOpenTag.withTag(tag) { cameraCallbacks?.onCameraDisconnected(cameraId) } // GPX R82
                        Log.i(TAG, "Camera disconnected")
                    }

                    override fun onError(cameraDevice: CameraDevice, i: Int) {
                        cameraDevice.close()
                        resolved.countDown()
                        // GPX R23 — as onDisconnected: an abandoned attempt reports to nobody.
                        if (openGeneration.get() != generation) {
                            Log.i(TAG, "An abandoned attempt failed: $i; not reported")
                            return
                        }
                        CameraOpenTag.withTag(tag) { cameraCallbacks?.onCameraError(cameraId, "Open camera failed: $i") } // GPX R82
                        Log.e(TAG, "Open failed: $i")
                    }

                }, handler)
                } catch (e: Exception) {
                    cameraHandlerThread.looper.quitSafely()
                    throw e
                }
                // GPX R23 — a bounded wait in place of `semaphore.acquireUninterruptibly()`, which
                // had no time limit: a camera that never reported itself open parked this thread
                // for good, freezing the app on a switch with no way back.
                val abandonReason = try {
                    if (resolved.await(openTimeoutMs, TimeUnit.MILLISECONDS)) null
                    else "did not open within $openTimeoutMs ms"
                } catch (e: InterruptedException) {
                    // Restore what the wait cleared. Abandoning the attempt below is the same
                    // handling a timeout gets, because it is equally unresolved.
                    Thread.currentThread().interrupt()
                    "was interrupted while opening"
                }
                if (abandonReason != null) {
                    // GPX R23 — move the generation on, so a success arriving later recognises
                    // itself as stale. Everything below is skipped deliberately: it sets isRunning
                    // and reports a camera change, and a camera that has not answered has neither.
                    //
                    // This attempt's handler thread is left running on purpose. It is the only
                    // route the framework has to deliver a late result, and that result is what
                    // closes the camera; quitting the looper here would strand an open device
                    // with nothing able to release it. A thread parked this way costs one stack
                    // and ends when the framework finally answers.
                    openGeneration.incrementAndGet()
                    CameraOpenTag.withTag(tag) { cameraCallbacks?.onCameraError(cameraId, "Camera $cameraId $abandonReason") } // GPX R82
                    Log.e(TAG, "Camera $cameraId $abandonReason; open abandoned")
                    return
                }
                // GPX R82 — the flag says a camera runs only when this open's own onOpened resolved the
                // wait and no close or later open has moved past it. An error or a disconnect also
                // resolves the wait, and was reported; an open a close overtook was discarded. In those
                // cases there is no open camera, and nothing more to report. Checked and set under the
                // lock closeCamera moves the generation under, so a close cannot land in between and
                // be undone. Set before the characteristics read, which can throw after a real open.
                val opened = synchronized(runningLock) {
                    (openedHere.get() && !verdict.failed && openGeneration.get() == generation).also { if (it) isRunning = true }
                }
                if (!opened) return
                val cameraCharacteristics = cameraManager.getCameraCharacteristics(cameraId)
                val facing = cameraCharacteristics.secureGet(CameraCharacteristics.LENS_FACING) ?: return
                this.facing = if (CameraMetadata.LENS_FACING_FRONT == facing) Facing.FRONT else Facing.BACK
                CameraOpenTag.withTag(tag) { cameraCallbacks?.onCameraChanged(this.facing) } // GPX R82
            } catch (e: Exception) {
                CameraOpenTag.withTag(tag) { cameraCallbacks?.onCameraError(cameraId, openFailureText(cameraId, e)) } // GPX R82
                Log.e(TAG, "Error", e)
            }
        }
    }

    val camerasAvailable: Array<String> = cameraManager.cameraIdList

    fun switchCamera() {
        try {
            val cameraId = if (cameraDevice == null || facing == Facing.FRONT) {
                getCameraIdForFacing(Facing.BACK)
            } else {
                getCameraIdForFacing(Facing.FRONT)
            }
            reOpenCamera(cameraId)
        } catch (e: Exception) {
            Log.e(TAG, "Error", e)
        }
    }

    fun reOpenCamera(cameraId: String) = reOpen(cameraId, startedFor = null)

    // GPX R88 — the check, the teardown's state and the new open's claim are one step, so a close
    // after it moves the generation and the new open does nothing. [startedFor] is the generation of
    // an open retrying itself: a close or a later open since then ends the retry.
    private fun reOpen(cameraId: String, startedFor: Long?) {
        val device: CameraDevice
        val session: CameraCaptureSession?
        val generation: Long
        synchronized(runningLock) {
            if (startedFor != null && openGeneration.get() != startedFor) return
            device = cameraDevice ?: return
            if (surfaceEncoder == null) return
            cameraDevice = null
            session = cameraCaptureSession
            cameraCaptureSession = null
            isRunning = false
            isPrepared = true
            this.cameraId = cameraId
            generation = openGeneration.incrementAndGet()
        }
        resetControls()
        session?.close()
        device.close()
        openClaimed(cameraId, generation)
    }

    val zoomRange: Range<Float>
        get() {
            val characteristics = cameraCharacteristics ?: return Range(1f, 1f)
            var zoomRanges: Range<Float>? = null
            //only camera limited or better support this feature.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && levelSupported != CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY) {
                zoomRanges = characteristics.secureGet(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            }
            if (zoomRanges == null) {
                val maxZoom = characteristics.secureGet(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
                zoomRanges = Range(1f, maxZoom)
            }
            return zoomRanges
        }

    var zoom: Float
        get() = zoomLevel
        set(level) {
            val characteristics = cameraCharacteristics ?: return
            val builderInputSurface = this.builderInputSurface ?: return
            val l = level.coerceIn(zoomRange.lower, zoomRange.upper)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && levelSupported != CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY) {
                    builderInputSurface.set(CaptureRequest.CONTROL_ZOOM_RATIO, l)
                } else {
                    val rect = characteristics.secureGet(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
                    //This ratio is the ratio of cropped Rect to Camera's original(Maximum) Rect
                    val ratio = 1f / l
                    //croppedWidth and croppedHeight are the pixels cropped away, not pixels after cropped
                    val croppedWidth = rect.width() - (rect.width().toFloat() * ratio).roundToInt()
                    val croppedHeight = rect.height() - (rect.height().toFloat() * ratio).roundToInt()
                    //Finally, zoom represents the zoomed visible area
                    val zoom = Rect(
                        croppedWidth / 2, croppedHeight / 2, rect.width() - croppedWidth / 2,
                        rect.height() - croppedHeight / 2
                    )
                    builderInputSurface.set(CaptureRequest.SCALER_CROP_REGION, zoom)
                }
                applyRequest(builderInputSurface)
                zoomLevel = l
            } catch (e: Exception) {
                Log.e(TAG, "Error", e)
            }
        }

    fun getOpticalZooms(): Array<Float> {
        val characteristics = cameraCharacteristics ?: return arrayOf()
        return characteristics.secureGet(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.toTypedArray() ?: arrayOf()
    }

    fun setOpticalZoom(level: Float) {
        val builderInputSurface = this.builderInputSurface ?: return
        try {
            builderInputSurface.set(CaptureRequest.LENS_FOCAL_LENGTH, level)
            applyRequest(builderInputSurface)
        } catch (e: Exception) {
            Log.e(TAG, "Error", e)
        }
    }

    @JvmOverloads
    fun setZoom(event: MotionEvent, delta: Float = 0.1f) {
        if (event.pointerCount < 2 || event.action != MotionEvent.ACTION_MOVE) return
        val currentFingerSpacing = CameraHelper.getFingerSpacing(event)
        if (currentFingerSpacing > fingerSpacing) {
            zoom += delta
        } else if (currentFingerSpacing < fingerSpacing) {
            zoom -= delta
        }
        fingerSpacing = currentFingerSpacing
    }

    @JvmOverloads
    fun closeCamera(resetSurface: Boolean = true) {
        // GPX R23 — abandons any open still in flight before tearing the current one down. A close
        // asks for no camera to be held, so an open that resolves after this point must discard
        // itself rather than assign cameraDevice and start a preview over a closed camera.
        // GPX R82 — under the lock an open assigns its device and sets the running flag under, so that
        // open sees the move, and the device taken here is the one to close.
        // GPX R88 — the flags and the surface change in the same step, so nothing opens in between
        // and no reopen is handed a surface this close releases. The platform closes run outside it.
        val device: CameraDevice?
        val session: CameraCaptureSession?
        var surface: Surface? = null
        synchronized(runningLock) {
            openGeneration.incrementAndGet()
            device = cameraDevice
            cameraDevice = null
            session = cameraCaptureSession
            cameraCaptureSession = null
            if (resetSurface) {
                surface = surfaceEncoder
                surfaceEncoder = null
                builderInputSurface = null
            }
            isPrepared = false
            isRunning = false
        }
        resetControls()
        session?.close()
        device?.close() // GPX R82
        surface?.release()
    }

    private fun resetControls() {
        isExposureLockEnabled = false
        isWhiteBalanceLockEnabled = false
        isLanternEnabled = false
        zoomLevel = 1.0f
    }

    fun addImageListener(width: Int, height: Int, format: Int, maxImages: Int, autoClose: Boolean, listener: ImageCallback) {
        val wasRunning = isRunning
        closeCamera(false)
        this.imageReader?.close()
        val imageThread = HandlerThread("$TAG imageThread")
        imageThread.start()
        val imageReader = ImageReader.newInstance(width, height, format, maxImages)
        imageReader.setOnImageAvailableListener({ reader: ImageReader ->
            val image = reader.acquireLatestImage()
            if (image != null) {
                listener.onImageAvailable(image)
                if (autoClose) image.close()
            }
        }, Handler(imageThread.looper))
        this.imageReader = imageReader
        val surface = surfaceEncoder
        if (wasRunning && surface != null) {
            prepareCamera(surface, fps)
            openLastCamera()
        }
    }

    fun removeImageListener() {
        val imageReader = this.imageReader ?: return
        val wasRunning = isRunning
        if (wasRunning) closeCamera(false)
        imageReader.close()
        this.imageReader = null
        val surface = surfaceEncoder
        if (wasRunning && surface != null) {
            prepareCamera(surface, fps)
            openLastCamera()
        }
    }

    @JvmOverloads
    fun getCameraIdForFacing(facing: Facing, cameraManager: CameraManager = this.cameraManager): String {
        val selectedFacing = if (facing == Facing.BACK) CameraMetadata.LENS_FACING_BACK else CameraMetadata.LENS_FACING_FRONT
        val ids = cameraManager.cameraIdList
        for (cameraId in ids) {
            val cameraFacing = cameraManager.getCameraCharacteristics(cameraId).get(CameraCharacteristics.LENS_FACING)
            if (cameraFacing != null && cameraFacing == selectedFacing) {
                return cameraId
            }
        }
        if (ids.isEmpty()) throw CameraOpenException("Camera no detected")
        return ids[0]
    }

    private fun getFacingByCameraId(cameraManager: CameraManager, cameraId: String): Facing {
        try {
            for (id in cameraManager.cameraIdList) {
                if (id == cameraId) {
                    val cameraFacing = cameraManager.getCameraCharacteristics(cameraId).get(CameraCharacteristics.LENS_FACING)
                    return if (cameraFacing == CameraMetadata.LENS_FACING_BACK) Facing.BACK
                    else Facing.FRONT
                }
            }
            return Facing.BACK
        } catch (_: Exception) {
            return Facing.BACK
        }
    }

    /**
     * GPX R37 — closes a [CameraCaptureSession] that belongs to an open attempt the manager has
     * already moved past, in place of acting on it. Used by [createCaptureSession]'s state
     * callback once it finds [openGeneration] has moved on from the generation it was registered
     * under.
     */
    private fun closeStaleSession(session: CameraCaptureSession, reason: String) {
        Log.i(TAG, "$reason; discarded")
        try {
            session.close()
        } catch (closeFault: Exception) {
            Log.e(TAG, "failed to close a stale capture session", closeFault)
        }
    }

    @Suppress("DEPRECATION")
    @RequiresApi(Build.VERSION_CODES.LOLLIPOP)
    private fun createCaptureSession(
        cameraDevice: CameraDevice,
        surfaces: List<Surface>,
        generation: Long,
        tag: Any?, // GPX R82 — the open's tag, set around the session callbacks
        onConfigured: (CameraCaptureSession) -> Unit,
        onConfiguredFailed: (CameraCaptureSession) -> Unit,
        handler: Handler?
    ) {
        val callback = object: CameraCaptureSession.StateCallback() {
            override fun onConfigured(cameraCaptureSession: CameraCaptureSession) {
                // GPX R37 — completes R23's generation guard onto this callback. R36 made
                // captureSessionExecutor one shared, permanent executor instead of one per
                // attempt, so a stale session's onConfigured can now sit queued behind a live
                // one's for the whole openTimeoutMs bound instead of firing within ordinary
                // scheduler jitter — long enough to matter. Acting on it would run onConfigured,
                // which assigns cameraCaptureSession and calls setRepeatingRequest (or, on that
                // call throwing, reOpen) against whatever camera the manager currently
                // holds, not the one this session was built for.
                if (openGeneration.get() != generation) {
                    closeStaleSession(cameraCaptureSession, "Capture session configured after the attempt was abandoned")
                    return
                }
                // GPX R82 — this session's reports, and a reopen it starts, carry its open's tag
                CameraOpenTag.withTag(tag) { onConfigured(cameraCaptureSession) }
            }

            override fun onConfigureFailed(cameraCaptureSession: CameraCaptureSession) {
                // GPX R37 — as onConfigured: an abandoned attempt's failure reports to nobody.
                if (openGeneration.get() != generation) {
                    closeStaleSession(cameraCaptureSession, "Capture session configuration failed after the attempt was abandoned")
                    return
                }
                CameraOpenTag.withTag(tag) { onConfiguredFailed(cameraCaptureSession) } // GPX R82
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val configurations = surfaces.map { OutputConfiguration(it) }
            configurations.forEach { it.setPhysicalCameraId(physicalCameraId) }
            val config = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                configurations,
                captureSessionExecutor,
                callback
            )
            cameraDevice.createCaptureSession(config)
        } else {
            cameraDevice.createCaptureSession(surfaces, callback, handler)
        }
    }

    companion object {
        /**
         * GPX R94 — the text of an open that threw. A throw that says the camera is busy reads as the device
         * callback's own report of it, "Open camera failed: <code>", so a consumer can tell a camera another
         * client holds from one that will not work.
         */
        internal fun openFailureText(cameraId: String, fault: Exception): String {
            val code = (fault as? CameraAccessException)?.let { busyErrorCode(it.reason) }
            return if (code == null) "Open camera $cameraId failed" else "Open camera failed: $code"
        }

        /** GPX R94 — the device callback's code for a thrown reason that means busy, or null for any other. */
        internal fun busyErrorCode(reason: Int): Int? = when (reason) {
            CameraAccessException.CAMERA_IN_USE -> CameraDevice.StateCallback.ERROR_CAMERA_IN_USE
            CameraAccessException.MAX_CAMERAS_IN_USE -> CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE
            else -> null
        }

        /**
         * GPX R41 — whether [cameraId] and [otherCameraId] can each be held open by their own
         * [Camera2ApiManager] instance at the same time (gpxstream-app issue #272, Decision 4's
         * "gap this decision didn't address"). Nothing in this class prevents two independent
         * instances from being constructed and opened concurrently — every piece of open/close
         * state here (`openGeneration`, `captureSessionExecutor`, `cameraDevice`, and so on) is a
         * per-instance field, not shared — but whether the *device's camera HAL* actually
         * supports two sessions at once is a real, per-device constraint no fork change can
         * assume away. Backed by [CameraManager.getConcurrentCameraIds] (API 30+), which reports
         * the id combinations this specific device guarantees. Below API 30, or if the platform
         * reports no combination containing both ids, this returns false — the caller's second
         * open path must treat that the same as any other camera the device refuses: report it
         * through [CameraCallbacks.onCameraError], never crash, never assume success.
         */
        @JvmStatic
        fun canOpenConcurrently(context: Context, cameraId: String, otherCameraId: String): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
            return try {
                val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                cameraManager.concurrentCameraIds.any { combination ->
                    cameraId in combination && otherCameraId in combination
                }
            } catch (e: Exception) {
                Log.e("Camera2ApiManager", "Error querying concurrent camera support", e)
                false
            }
        }
    }
}