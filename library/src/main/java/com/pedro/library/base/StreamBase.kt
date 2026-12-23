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

package com.pedro.library.base

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.SurfaceView
import android.view.TextureView
import androidx.annotation.RequiresApi
import com.pedro.common.AudioCodec
import com.pedro.common.TimeUtils
import com.pedro.common.VideoCodec
import com.pedro.common.tryClear
import com.pedro.encoder.BaseEncoder
import com.pedro.encoder.CodecErrorCallback
import com.pedro.encoder.EncoderFault
import com.pedro.encoder.EncoderRecoveryOwner
import com.pedro.encoder.Frame
import com.pedro.encoder.TimestampMode
import com.pedro.encoder.audio.AudioEncoder
import com.pedro.encoder.audio.GetAudioData
import com.pedro.encoder.input.audio.GetMicrophoneData
import com.pedro.encoder.input.sources.audio.AudioSource
import com.pedro.encoder.input.sources.audio.NoAudioSource
import com.pedro.encoder.input.sources.video.NoVideoSource
import com.pedro.encoder.input.sources.video.VideoSource
import com.pedro.encoder.utils.CodecUtil
import com.pedro.encoder.video.FormatVideoEncoder
import com.pedro.encoder.video.GetVideoData
import com.pedro.encoder.video.VideoEncoder
import com.pedro.library.base.recording.RecordController
import com.pedro.library.util.EncoderRecoveryListener
import com.pedro.library.util.EncoderRecoveryOutcome
import com.pedro.library.util.EncoderRecoveryReport
import com.pedro.library.util.AndroidMuxerRecordController
import com.pedro.library.util.FpsListener
import com.pedro.library.util.PreviewCallback
import com.pedro.library.util.RecoveredEncoder
import com.pedro.library.util.StreamVideoFrameTiming
import com.pedro.library.util.StreamVideoFrameTimingListener
import com.pedro.library.util.streamclient.StreamBaseClient
import com.pedro.library.view.GlStreamInterface
import com.pedro.library.view.preview.MultiPreviewConfig
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.math.max


/**
 * Created by pedro on 21/2/22.
 *
 * Allow:
 * - video source camera1, camera2 or screen.
 * - audio source microphone or internal.
 * - Rotation on realtime.
 *
 * ---
 *
 * **GPX — this file carries the largest concentration of fork changes, applied as one group.**
 * They reference each other's fields, so they were re-applied together rather than as separate
 * items (see `.claude/gpx-reapply-plan-2.8.0.md`, "Two plan revisions made while applying R1-R11").
 * Present here:
 *
 * - **R4** — a keyframe on `startStream()` and on `startRecord()`.
 * - **R9** — the non-resetting stop that keeps timestamps continuous across a codec change.
 * - **R15** — the [warmSources] seam.
 * - **R18** — the negotiated-format seam ([setStreamVideoFormatListener], [getLastStreamVideoFormat]).
 * - **R19** — the record codec applied coherently on a prepared encoder ([applyVideoRecCodec],
 *   [recordCodecNeedsReprepare], and the `recordCodecPrepared` claim it maintains).
 * - **R28** — the scoped per-encoder re-prepare ([applyVideoStreamConfig],
 *   [applyVideoRecConfig]): rebuild one video encoder while the other encoder and the muxer
 *   keep running (gpxstream-app S8 gate, F2).
 * - **R66** — a caller-held timestamp origin ([setTimestampOrigin]), so the stream timestamps carry
 *   on across a stop and start and into a new instance.
 * - **R69** — an encoder that faults is restarted on a recovery thread of this class, which gives
 *   the new surface to the graphics layer ([setEncoderRecoveryListener]).
 * - **R83** — a released instance refuses every start with [StreamReleasedException] until it is
 *   prepared again, and a stop on it skips the re-prepare.
 * - **GPX patch** — a `sourcesRunning` flag making `startSources`/`stopSources` idempotent and
 *   transactional, and an `isOnPreview` ordering fix in `startPreview`. The same lifecycle paths sit
 *   under R30's mutual exclusion and R45's serialized GL and video-source start.
 *
 * Individual regions below carry their own `GPX` marker; `git diff 9a9ca124f -- <this file>` is
 * the authority.
 */
@RequiresApi(Build.VERSION_CODES.LOLLIPOP)
abstract class StreamBase(
    context: Context,
    vSource: VideoSource,
    aSource: AudioSource
) {

  // GPX R69 — an encoder that faults is restarted on recoveryExecutor and not on its codec thread, so
  // the restart can take lifecycleLock and give the new surface to the graphics layer.
  private val encoderRecoveryOwner = EncoderRecoveryOwner { encoder, fault ->
    handOffEncoderFault(encoder, fault)
  }
  // GPX R69 — a thread of its own: a codec thread waiting on lifecycleLock would stall a stop that
  // holds it and joins that thread. The thread is created with the first fault; release() shuts it
  // down, and startSources makes a new one for an instance used again.
  @Volatile
  private var recoveryExecutor: Executor = newRecoveryExecutor()

  private fun newRecoveryExecutor(): Executor =
    Executors.newSingleThreadExecutor { Thread(it, "GPX encoder recovery") }

  // GPX R69 — see setEncoderRecoveryListener.
  @Volatile
  private var encoderRecoveryListener: EncoderRecoveryListener? = null

  private val getMicrophoneData = object: GetMicrophoneData {
    override fun inputPCMData(frame: Frame) {
      audioEncoder.inputPCMData(frame)
    }
  }
  //video and audio encoders
  // GPX R69 — each encoder hands its faults to this class.
  private val videoEncoder by lazy {
    VideoEncoder(getVideoData).also { it.setRecoveryOwner(encoderRecoveryOwner) }
  }
  private val videoEncoderRecord by lazy {
    VideoEncoder(getVideoDataRecord).also { it.setRecoveryOwner(encoderRecoveryOwner) }
  }
  private val audioEncoder by lazy {
    AudioEncoder(getAacData).also { it.setRecoveryOwner(encoderRecoveryOwner) }
  }
  //video render
  private val glInterface = GlStreamInterface(context)
  //video/audio record
  private var recordController: RecordController = AndroidMuxerRecordController()
  private val fpsListener = FpsListener()
  // GPX R66 — see setTimestampOrigin.
  private val streamClock = StreamClock()
  private var lastVideoFormat: MediaFormat? = null
  private var lastAudioFormat: MediaFormat? = null

  /**
   * GPX R18 — the stream encoder's negotiated MediaFormat.
   *
   * Separate from [lastVideoFormat], which means "the format of whichever encoder feeds recording"
   * and is replayed into a newly installed controller by [setRecordController]. Writing the stream
   * encoder's format into that field while the record encoder is the one recording would hand a
   * record controller the wrong SPS/PPS for the bitstream it is muxing.
   *
   * Volatile: written on the MediaCodec callback thread, read from app threads.
   */
  @Volatile
  private var lastStreamVideoFormat: MediaFormat? = null

  /** GPX R18 — see [setStreamVideoFormatListener]. Volatile as for [lastStreamVideoFormat]. */
  @Volatile
  private var streamVideoFormatListener: ((MediaFormat) -> Unit)? = null

  /** GPX R32 — invoked once for every non-config stream-encoder output frame. */
  @Volatile
  private var streamVideoFrameTimingListener: StreamVideoFrameTimingListener? = null

  /**
   * GPX R19 — the codec the record encoder was last successfully prepared with, as observed here.
   * Null means
   * not known to be prepared with anything.
   *
   * A fact, never an intention. Only a site that applies a codec together with a profile and level
   * derived for that codec may set it: [prepareVideo]'s record branch, [applyVideoRecCodec] and
   * [applyVideoRecConfig] (R28).
   * Every other site that prepares the record encoder is a replay ([prepareEncoders],
   * [resetVideoEncoder]) that reuses whatever codec and stored pair are on the encoder, so it can
   * move the codec without moving the pair, and may only leave this alone or clear it. A replay that
   * set it would let an encoder running H265 with H264-namespace profile and level be treated as
   * correctly configured.
   *
   * Not sufficient on its own: it can outlive the encoder it describes, because stop() clears the
   * encoder's prepared state without touching this. Every consumer must also check
   * videoEncoderRecord.isPrepared().
   *
   * A recovery of the record encoder is one of these replays, and reconciles the same way
   * (recoverEncoderLocked).
   *
   * Volatile: written on the configure thread, read and written on the caller's thread.
   */
  @Volatile
  private var recordCodecPrepared: VideoCodec? = null

  /** GPX R19 — the codec the record encoder currently holds. */
  private fun recordEncoderCodec(): VideoCodec? = videoEncoderRecord.type as? VideoCodec

  /**
   * GPX R19 — a replay just re-prepared the record encoder from its stored fields. Keep
   * [recordCodecPrepared]
   * only if the replayed codec still matches it; otherwise the encoder moved to a codec whose
   * profile and level were never derived for it, so drop the claim and force the next caller to
   * re-prepare properly. Never sets: see [recordCodecPrepared].
   */
  private fun reconcileRecordCodecAfterReplay(replaySucceeded: Boolean) {
    if (!replaySucceeded || recordEncoderCodec() != recordCodecPrepared) {
      recordCodecPrepared = null
    }
  }

  // GPX R30 — volatile: read cross-lane by the record lane's stopRecord tail to decide whether to
  // tear the shared sources down, so the read must see the engine thread's latest write.
  @Volatile
  var isStreaming = false
    private set
  var isOnPreview = false
    private set
  val isRecording: Boolean
    get() = recordController.isRunning()
  var videoSource: VideoSource = vSource
    private set
  var audioSource: AudioSource = aSource
    private set
  private var differentRecordResolution = false
  private val previewCallback = PreviewCallback(
    // GPX R83 — a released instance's callback stays registered; a surface created after the release starts nothing.
    onCreated = { surface, width, height -> if (!isOnPreview && !released) startPreview(surface, width, height) },
    onChanged = { width, height -> getGlInterface().setPreviewResolution(width, height) },
    onDestroyed = { if (isOnPreview) stopPreview(true) }
  )

  /**
   * Necessary only one time before start preview, stream or record.
   * If you want change values stop preview, stream and record is necessary.
   *
   * @param profile codec value from MediaCodecInfo.CodecProfileLevel class
   * @param level codec value from MediaCodecInfo.CodecProfileLevel class
   * @param recordProfile profile for the record encoder, which may run a different codec than the
   * stream encoder. The MediaCodecInfo.CodecProfileLevel constants are codec-namespaced -- 1 is
   * AVCProfileBaseline for H264 and HEVCProfileMain for H265, 2048 is AVCLevel4 and
   * HEVCHighTierLevel4 -- so one pair cannot be correct for both encoders whenever the two codecs
   * differ. Defaults to [profile], so an existing caller keeps the shared-pair behaviour.
   * @param recordLevel level for the record encoder. See [recordProfile]; defaults to [level].
   * @param recordCodec the codec the recording will be in, applied inside this prepare rather than
   * by a setter before it. Null keeps whatever codec the record encoder already holds. Here the
   * codec and the muxer label cannot separate: the codec is set immediately before the prepare that
   * realises it, and the label is advanced only after that prepare succeeded.
   *
   * When no record dimensions are passed, no record encoder is prepared and recording taps the
   * stream encoder, so only the label is set -- pass the stream codec on that path, not a codec the
   * bitstream will not be in.
   * @param forceRecordVbr when the record encoder is prepared at its own resolution, force it into
   * VBR instead of the device default. Independent of the resolution-difference check, so a caller
   * decides it explicitly rather than receiving it as a side effect.
   *
   * @throws IllegalArgumentException if current video parameters are not supported by the VideoSource
   * @throws IllegalArgumentException if you use differentRecordResolution but the aspect ratio is not the same than stream resolution
   * @return True if success, False if failed
   */
  @Throws(IllegalArgumentException::class)
  @JvmOverloads
  fun prepareVideo(
    width: Int, height: Int, bitrate: Int, fps: Int = 30, iFrameInterval: Int = 2,
    rotation: Int = 0, profile: Int = -1, level: Int = -1,
    // GPX R19 — the record encoder's own bitrate mode, profile, level and codec; the defaults follow
    // the stream values.
    recordWidth: Int = 0, recordHeight: Int = 0, recordBitrate: Int = bitrate,
    forceRecordVbr: Boolean = false,
    recordProfile: Int = profile, recordLevel: Int = level,
    recordCodec: VideoCodec? = null
    // GPX R69 — under lifecycleLock, like the other encoder changes here, so a recovery cannot
    // interleave.
  ): Boolean = synchronized(lifecycleLock) {
    if (isStreaming || isRecording || isOnPreview) {
      throw IllegalStateException("Stream, record and preview must be stopped before prepareVideo")
    }
    // GPX R83 — preparing a released instance again is how a caller says it uses it again.
    released = false
    // GPX R18 — a new prepare means a new negotiated format is coming. Drop the old one so
    // getLastStreamVideoFormat() reports null rather than the previous configuration's format.
    lastStreamVideoFormat = null
    differentRecordResolution = false
    if (recordWidth > 0 && recordHeight > 0) {
      if (recordWidth.toDouble() / recordHeight.toDouble() != width.toDouble() / height.toDouble()) {
        throw IllegalArgumentException("The aspect ratio of record and stream resolution must be the same")
      }
      differentRecordResolution = true
    }
    // GPX R19 — no record dimensions means recording will tap the stream encoder, so any claim about a record
    // encoder's codec is void from here, however this call ends. A claim left standing would let a
    // caller label a recording with a codec the stream encoder is not producing.
    if (!differentRecordResolution) recordCodecPrepared = null
    val videoResult = videoSource.init(max(width, recordWidth), max(height, recordHeight), fps, rotation)
    if (videoResult) {
      if (differentRecordResolution) {
        //using different record resolution
        if (rotation == 90 || rotation == 270) glInterface.setEncoderRecordSize(recordHeight, recordWidth)
        else glInterface.setEncoderRecordSize(recordWidth, recordHeight)
      }
      if (rotation == 90 || rotation == 270) glInterface.setEncoderSize(height, width)
      else glInterface.setEncoderSize(width, height)
      val isPortrait = rotation == 90 || rotation == 270
      glInterface.setIsPortrait(isPortrait)
      glInterface.setCameraOrientation(if (rotation == 0) 270 else rotation - 90)
      glInterface.setOrientationConfig(videoSource.getOrientationConfig())
      if (differentRecordResolution) {
        videoEncoderRecord.setTryForceVBRBitrateMode(forceRecordVbr)
        // GPX R19 — the codec moves immediately before the prepare that realises it, so the two cannot be
        // observed apart. The muxer label is not advanced here; see below.
        if (recordCodec != null) videoEncoderRecord.type = recordCodec
        val result = videoEncoderRecord.prepareVideoEncoder(recordWidth, recordHeight, fps, recordBitrate, rotation,
          iFrameInterval, FormatVideoEncoder.SURFACE, recordProfile, recordLevel)
        // This site applies a codec together with a profile and level derived for it, so it may set
        // the claim. Failing before here never touched the record encoder, so it must leave the
        // claim untouched.
        recordCodecPrepared = if (result) recordEncoderCodec() else null
        if (!result) return false
        // GPX R19 — label last, the same discipline applyVideoRecCodec uses: the muxer only ever names a codec
        // whose bitstream already exists. A failed prepare above returns with the label still
        // describing the last bitstream that was real.
        if (recordCodec != null) recordController.setVideoCodec(recordCodec)
      }
      val result = videoEncoder.prepareVideoEncoder(width, height, fps, bitrate, rotation,
        iFrameInterval, FormatVideoEncoder.SURFACE, profile, level)
      // GPX R19 — with no record encoder, recording taps the stream encoder, so the label is all there is to
      // set, and only once that encoder is prepared.
      if (result && !differentRecordResolution && recordCodec != null) {
        recordController.setVideoCodec(recordCodec)
      }
      forceFpsLimit(true)
      return result
    }
    return false
  }

  /**
   * Necessary only one time before start stream or record.
   * If you want change values stop stream and record is necessary.
   *
   * @throws IllegalArgumentException if current video parameters are not supported by the AudioSource
   * @return True if success, False if failed
   */
  @Throws(IllegalArgumentException::class)
  @JvmOverloads
  fun prepareAudio(sampleRate: Int, isStereo: Boolean, bitrate: Int, echoCanceler: Boolean = false,
    noiseSuppressor: Boolean = false
    // GPX R69 — see prepareVideo.
  ): Boolean = synchronized(lifecycleLock) {
    if (isStreaming || isRecording) {
      throw IllegalStateException("Stream and record must be stopped before prepareAudio")
    }
    val audioResult = audioSource.init(sampleRate, isStereo, echoCanceler, noiseSuppressor)
    if (audioResult) {
      onAudioInfoImp(sampleRate, isStereo)
      return audioEncoder.prepareAudioEncoder(bitrate, sampleRate, isStereo)
    }
    return false
  }

  /**
   * Start stream.
   *
   * Must be called after prepareVideo and prepareAudio
   */
  fun startStream(endPoint: String) {
    refuseIfReleased("startStream") // GPX R83
    if (isStreaming) throw IllegalStateException("Stream already started, stopStream before startStream again")
    isStreaming = true
    // Keep the flag and the transport consistent if source startup fails.
    var transportStarted = false
    try {
      startStreamImp(endPoint)
      transportStarted = true
      // GPX patch — startSources() is idempotent on its own state (sourcesRunning), so it is called
      // unconditionally. isRecording answers a different question and can be false while the sources
      // run.
      startSources()
      // GPX R4 — unconditional keyframe so a viewer joining at connect gets a decodable picture
      // rather than waiting for the next one in the GOP.
      requestKeyframe()
    } catch (e: RuntimeException) {
      isStreaming = false
      if (transportStarted) {
        try {
          stopStreamImp()
        } catch (cleanup: RuntimeException) {
          e.addSuppressed(cleanup)
        }
      }
      throw e
    }
  }

  /**
   * Force VideoEncoder to produce a keyframe. Ignored if not recording or streaming.
   * This could be ignored depend of the Codec implementation in each device.
   */
  fun requestKeyframe() {
    if (videoEncoder.isRunning) {
      videoEncoder.requestKeyframe()
    }
    if (videoEncoderRecord.isRunning) {
      videoEncoderRecord.requestKeyframe()
    }
  }

  /**
   * Set video bitrate in bits per second while streaming.
   *
   * @param bitrate in bits per second.
   */
  fun setVideoBitrateOnFly(bitrate: Int) {
    videoEncoder.setVideoBitrateOnFly(bitrate)
  }

  /**
   * Force stream to work with fps selected in prepareVideo method. Must be called before prepareVideo.
   * Must be called after prepareVideo
   *
   * @param enabled true to enabled, false to disable, enabled by default.
   */
  fun forceFpsLimit(enabled: Boolean) {
    val fps = if (enabled) videoEncoder.fps else 0
    videoEncoder.setForceFps(fps)
    videoEncoderRecord.setForceFps(fps)
    glInterface.forceFpsLimit(fps)
  }

  /**
   * @param codecTypeVideo force type codec used. FIRST_COMPATIBLE_FOUND, SOFTWARE, HARDWARE
   * @param codecTypeAudio force type codec used. FIRST_COMPATIBLE_FOUND, SOFTWARE, HARDWARE
   */
  fun forceCodecType(codecTypeVideo: CodecUtil.CodecType, codecTypeAudio: CodecUtil.CodecType) {
    videoEncoder.forceCodecType(codecTypeVideo)
    videoEncoderRecord.forceCodecType(codecTypeVideo)
    audioEncoder.forceCodecType(codecTypeAudio)
  }

  /**
   * Stop stream.
   *
   * @return True if encoders prepared successfully with previous parameters. False other way
   * If return is false you will need call prepareVideo and prepareAudio manually again before startStream or StartRecord
   *
   * Must be called after prepareVideo and prepareAudio.
   */
  fun stopStream(): Boolean {
    isStreaming = false
    stopStreamImp()
    // GPX R30 — the "is anyone else using the sources?" check and the teardown it gates must be one
    // critical section: otherwise the record lane's startRecord could set isRecording and start the
    // sources between this `!isRecording` read and stopSources(), and this would then tear a live
    // recording's sources down. Holds no muxer join (stopStreamImp is transport only).
    return synchronized(lifecycleLock) {
      when {
        // GPX R83 — a released instance's encoders are not prepared again: nothing will use them,
        // and release() tears the sources down itself.
        released -> false
        !isRecording -> {
          stopSources()
          prepareEncoders()
        }
        else -> true
      }
    }
  }

  /**
   * Start record.
   *
   * Must be called after prepareVideo and prepareAudio.
   */
  @JvmOverloads
  fun startRecord(path: String, tracks: RecordController.RecordTracks? = null, listener: RecordController.Listener) {
    refuseIfReleased("startRecord") // GPX R83 — before the controller opens a file
    if (isRecording) throw IllegalStateException("Record already started, stopRecord before startRecord again")
    val usedTracks = tracks ?: if (videoSource is NoVideoSource) RecordController.RecordTracks.AUDIO
        else if (audioSource is NoAudioSource) RecordController.RecordTracks.VIDEO
        else RecordController.RecordTracks.ALL
    recordController.setRequestKeyFrame {
      videoEncoder.requestKeyframe()
      videoEncoderRecord.requestKeyframe()
    }
    recordController.startRecord(path, listener, usedTracks)
    // Keep recording state consistent if source startup fails. Unconditional for the same reason as
    // startStream: startSources() owns its own idempotency and stops whatever it started before
    // rethrowing, so this catch does not have to.
    try {
      startSources()
      // GPX R4 — unconditional keyframe so the file is decodable and seekable from its first frame.
      requestKeyframe()
    } catch (e: RuntimeException) {
      try {
        recordController.stopRecord()
      } catch (cleanup: RuntimeException) {
        e.addSuppressed(cleanup)
      }
      throw e
    }
  }

  /**
   * @return True if encoders prepared successfully with previous parameters. False other way
   * If return is false you will need call prepareVideo and prepareAudio manually again before startStream or StartRecord
   *
   * Must be called after prepareVideo and prepareAudio.
   */
  fun stopRecord(): Boolean {
    // The muxer join happens inside recordController.stopRecord() — deliberately OUTSIDE the lock
    // (GPX R29/R30): a lock held across a parked join would block the engine thread.
    recordController.stopRecord()
    // GPX R30 — same critical-section reasoning as stopStream, mirrored: the engine thread's
    // startStream could set isStreaming and start the sources between this `!isStreaming` read and
    // stopSources(), tearing a live stream's sources down. Runs after the join, so it wraps no join.
    return synchronized(lifecycleLock) {
      when {
        released -> false // GPX R83 — as in stopStream
        !isStreaming -> {
          stopSources()
          prepareEncoders()
        }
        else -> true
      }
    }
  }

  /**
   * Pause record. Ignored if you are not recording.
   */
  fun pauseRecord() {
    recordController.pauseRecord()
  }

  /**
   * Resume record. Ignored if you are not recording and in pause mode.
   */
  fun resumeRecord() {
    recordController.resumeRecord()
  }

  /**
   * Start preview in the selected TextureView.
   * Must be called after prepareVideo.
   */
  @JvmOverloads
  fun startPreview(textureView: TextureView, autoHandle: Boolean = false) {
    if (autoHandle) {
      previewCallback.setTextureView(textureView)
      if (textureView.isAvailable && !isOnPreview) startPreview(textureView)
    } else {
      startPreview(Surface(textureView.surfaceTexture), textureView.width, textureView.height)
    }
  }

  /**
   * Start preview in the selected SurfaceView.
   * Must be called after prepareVideo.
   */
  @JvmOverloads
  fun startPreview(surfaceView: SurfaceView, autoHandle: Boolean = false) {
    if (autoHandle) {
      previewCallback.setSurfaceView(surfaceView)
      if (surfaceView.holder.surface.isValid && !isOnPreview) startPreview(surfaceView)
    } else {
      startPreview(surfaceView.holder.surface, surfaceView.width, surfaceView.height)
    }
  }

  /**
   * Start preview in the selected SurfaceTexture.
   * Must be called after prepareVideo.
   */
  fun startPreview(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
    startPreview(Surface(surfaceTexture), width, height)
  }

  /**
   * Start preview in the selected Surface.
   * Must be called after prepareVideo.
   */
  fun startPreview(surface: Surface, width: Int, height: Int) {
    refuseIfReleased("startPreview") // GPX R83
    if (!surface.isValid) throw IllegalArgumentException("Make sure the Surface is valid")
    if (isOnPreview) throw IllegalStateException("Preview already started, stopPreview before startPreview again")
    // GPX patch — isOnPreview flips only once the sources have started. stopSources() reads it to
    // decide whether to stop the video source, so a flag set before a failed start would leave the
    // source unstoppable.
    // GPX R45 — glInterface.start() is idempotent and serialized (GlStartGate), and the video-source
    // check-plus-start is serialized by startVideoSourceIfNeeded(); this call site takes no other lock.
    if (!glInterface.isRunning) glInterface.start()
    startVideoSourceIfNeededOrUndoGraphics() // GPX R83
    isOnPreview = true
    glInterface.attachPreview(surface)
    glInterface.setPreviewResolution(width, height)
  }

  /**
   * Stop preview.
   * Must be called after prepareVideo.
   */
  @JvmOverloads
  fun stopPreview(removeCallbacks: Boolean = false) {
    isOnPreview = false
    if (!isStreaming && !isRecording) videoSource.stop()
    glInterface.deAttachPreview()
    if (!isStreaming && !isRecording) glInterface.stop()
    if (removeCallbacks) previewCallback.removeCallbacks()
  }

  fun addPreviewSurface(surface: Surface, config: MultiPreviewConfig) {
    if (!surface.isValid) throw IllegalArgumentException("Make sure the Surface is valid")
    if (!isOnPreview) throw IllegalStateException("Preview must be started before adding surfaces")
    glInterface.addMultiPreviewSurface(surface, config)
  }

  fun removeMultiPreviewSurface(surface: Surface) {
    glInterface.removeMultiPreviewSurface(surface)
  }

  fun removeAllMultiPreviewSurfaces() {
    glInterface.removeAllMultiPreviewSurfaces()
  }

  fun updateMultiPreviewConfig(surface: Surface, config: MultiPreviewConfig): Boolean {
    return glInterface.updateMultiPreviewConfig(surface, config)
  }

  fun hasMultiPreviewSurface(surface: Surface): Boolean {
    return glInterface.hasMultiPreviewSurface(surface)
  }

  fun getMultiPreviewSurfaceCount(): Int = glInterface.getMultiPreviewSurfaceCount()

  /**
   * Change video source to Camera1 or Camera2.
   * Must be called after prepareVideo.
   *
   * @throws IllegalArgumentException if current video parameters are not supported by the VideoSource
   */
  @Throws(IllegalArgumentException::class)
  fun changeVideoSource(source: VideoSource) {
    val wasRunning = videoSource.isRunning()
    val wasCreated = videoSource.created
    if (wasCreated) {
      var width = videoEncoder.width
      var height = videoEncoder.height
      if (differentRecordResolution) {
        width = max(width, videoEncoderRecord.width)
        height = max(height, videoEncoderRecord.height)
      }
      source.init(width, height, videoEncoder.fps, videoEncoder.rotation)
    }
    videoSource.stop()
    if (glInterface.isRunning) glInterface.surfaceTexture.tryClear()
    if (wasRunning) {
      runCatching { source.start(glInterface.surfaceTexture) }.getOrElse {
        runCatching { videoSource.start(glInterface.surfaceTexture) }
        throw it
      }
    }
    videoSource.release()
    glInterface.setOrientationConfig(source.getOrientationConfig())
    videoSource = source
  }

  /**
   * Change audio source.
   * Must be called after prepareAudio.
   *
   * @throws IllegalArgumentException if current video parameters are not supported by the AudioSource
   */
  @Throws(IllegalArgumentException::class)
  fun changeAudioSource(source: AudioSource) {
    val wasRunning = audioSource.isRunning()
    val wasCreated = audioSource.created
    if (wasCreated) source.init(audioSource.sampleRate, audioSource.isStereo, audioSource.echoCanceler, audioSource.noiseSuppressor)
    audioSource.stop()
    if (wasRunning) {
      runCatching { source.start(getMicrophoneData) }.getOrElse {
        runCatching { audioSource.start(getMicrophoneData) }
        throw it
      }
    }
    audioSource.release()
    audioSource = source
  }

  /**
   * Set the mode to calculate timestamp. By default CLOCK.
   * Must be called before startRecord/startStream or it will be ignored.
   */
  fun setTimestampMode(timestampModeVideo: TimestampMode, timestampModeAudio: TimestampMode) {
    videoEncoder.setTimestampMode(timestampModeVideo)
    videoEncoderRecord.setTimestampMode(timestampModeVideo)
    audioEncoder.setTimestampMode(timestampModeAudio)
  }

  /**
   * GPX R66 — count the encoded timestamps from [originUs] instead of from each start, so they keep
   * rising across a stop and start, such as a reconnect, with no recording running. Give a new
   * StreamBase the same value and its timestamps carry on from the one it replaces. One value goes to
   * the stream video, record video and audio encoders, so they keep one time base. A recording still
   * starts at zero, because the record controller counts from the first frame it is given.
   *
   * A timestamp is then the time since the origin, off-air time included, and not the length of this
   * stream. What each protocol does when that grows large is in the R66 record.
   *
   * With an origin, each video encoder also counts a surface frame from it however late its output
   * is: any surface stamp between 1 s before the origin and 1 s after now is taken to be on the
   * [TimeUtils] clock ([VideoEncoder.setTimestampOriginHeld]). A surface fed on another clock whose
   * stamps fall there would be offset from the audio.
   *
   * Set it before this instance's first start of the stream or a recording, and do not raise it
   * afterwards, on this instance or on one that replaces it: a later origin makes later timestamps
   * smaller than ones already sent. A value set while the sources run takes effect at their next
   * start. 0, the default, counts from each start.
   *
   * The clock restarts at a reboot, so do not store an origin and use it again: one from before a
   * reboot can be later than now, which is refused, and one that happens not to be is still wrong.
   * A caller must not let the refusal end its process.
   *
   * @param originUs a [TimeUtils.getCurrentTimeMicro] reading from this boot, or 0.
   * @throws IllegalArgumentException if it is negative or later than now.
   */
  fun setTimestampOrigin(originUs: Long) {
    streamClock.setOrigin(originUs, TimeUtils.getCurrentTimeMicro())
    // After setOrigin, so a refused origin changes nothing.
    videoEncoder.setTimestampOriginHeld(originUs > 0)
    videoEncoderRecord.setTimestampOriginHeld(originUs > 0)
  }

  /**
   * Set a callback to know errors related with Video/Audio encoders
   * @param encoderErrorCallback callback to use, null to remove
   */
  fun setEncoderErrorCallback(encoderErrorCallback: CodecErrorCallback?) {
    videoEncoder.setEncoderErrorCallback(encoderErrorCallback)
    videoEncoderRecord.setEncoderErrorCallback(encoderErrorCallback)
    audioEncoder.setEncoderErrorCallback(encoderErrorCallback)
  }

  fun forceBt709Color(enabled: Boolean) {
    videoEncoder.forceBt709Color(enabled)
  }

  /**
   * @param callback get fps while record or stream
   */
  fun setFpsListener(callback: FpsListener.Callback?) {
    fpsListener.setCallback(callback)
  }

  /**
   * GPX R32 — observe each encoded STREAM video frame with both its encoded PTS and, for Surface
   * input, its original Android elapsed-realtime timestamp. The listener runs on the MediaCodec
   * callback thread, must be non-blocking, and is isolated so diagnostics cannot break encoding.
   *
   * Pass null to clear. This observes the stream encoder even when a separate record encoder is in
   * use; it never modifies buffers, timestamps, recording, or network delivery.
   */
  fun setStreamVideoFrameTimingListener(listener: StreamVideoFrameTimingListener?) {
    streamVideoFrameTimingListener = listener
  }

  /**
   * Change stream orientation depend of activity orientation.
   * This method affect to preview and stream.
   * Must be called after prepareVideo.
   */
  fun setOrientation(orientation: Int) {
    glInterface.setCameraOrientation(orientation)
  }

  /**
   * Get glInterface used to render video.
   * This is useful to send filters to stream.
   * Must be called after prepareVideo.
   */
  fun getGlInterface(): GlStreamInterface = glInterface

  /**
   * Replace the current BaseRecordController.
   * This method allow record in other format or even create your custom implementation and record in a new format.
   */
  fun setRecordController(recordController: RecordController) {
    if (!isRecording) {
      recordController.updateInfo(this.recordController.getVideoCodec(), this.recordController.getAudioCodec())
      this.recordController = recordController
      // A controller installed mid-session receives no initial formats of its own. Replay the last
      // ones so it can build codec config immediately.
      lastAudioFormat?.let { this.recordController.setAudioFormat(it) }
      lastVideoFormat?.let { this.recordController.setVideoFormat(it) }
      if (isStreaming) {
        requestKeyframe()
      }
    }
  }

  /**
   * GPX R18 — observe the stream encoder's negotiated MediaFormat.
   *
   * [setRecordController] only ever surfaces the format of whichever encoder feeds recording, and
   * when record dimensions are passed that is the record encoder, so the stream encoder's own agreed
   * format previously reached no consumer.
   *
   * Register before prepareVideo: the encoder's callback thread is created during prepare, and
   * registering first is what publishes the listener to it. [listener] is invoked on that callback
   * thread, so keep it short and non-blocking. It is called inside a catch-and-log, so a throw
   * cannot kill the encoder callback, but it also cannot be retried.
   *
   * Pass null to clear. Registering does not replay the last format; a late registrant should read
   * [getLastStreamVideoFormat].
   */
  fun setStreamVideoFormatListener(listener: ((MediaFormat) -> Unit)?) {
    streamVideoFormatListener = listener
  }

  /**
   * GPX R18 — the stream encoder's most recently negotiated MediaFormat, or null if it has not
   * produced one
   * since the last prepareVideo. Cleared on prepare, so a format from a previous configuration is
   * never mistaken for the current one.
   */
  fun getLastStreamVideoFormat(): MediaFormat? = lastStreamVideoFormat

  /**
   * return surface texture that can be used to render and encode custom data. Return null if video not prepared.
   * start and stop rendering must be managed by the user.
   */
  fun getSurfaceTexture(): SurfaceTexture {
    if (videoSource !is NoVideoSource) {
      throw IllegalStateException("getSurfaceTexture only available with VideoManager.Source.DISABLED")
    }
    return glInterface.surfaceTexture
  }

  protected fun getVideoResolution(): Size {
    val portrait = videoEncoder.rotation == 90 || videoEncoder.rotation == 270
    return if (portrait) Size(videoEncoder.height, videoEncoder.width)
    else Size(videoEncoder.width, videoEncoder.height)
  }

  protected fun getVideoFps() = videoEncoder.fps

  /**
   * GPX R15 — start the camera and GL half of [startSources] without connecting or starting the
   * encoders, so a
   * caller can warm a released camera before [startStream] and the outbound connect does not begin
   * on a cold camera. It reuses the same guards as [startSources], so the later real [startSources]
   * no-ops on the camera and GL lines and still starts audio and the encoders.
   *
   * Does not set [isOnPreview], so it cannot stop a real preview surface attaching later. Does not
   * wait for the capture session to be able to produce frames, only for the camera device to open;
   * a caller must still wait for frame readiness before connecting.
   *
   * No-op while streaming or on preview.
   */
  fun warmSources() {
    refuseIfReleased("warmSources") // GPX R83
    if (isStreaming || isOnPreview) return
    // GPX R45 — same serialization as startPreview: takes only the video-source start lock.
    if (!glInterface.isRunning) glInterface.start()
    startVideoSourceIfNeededOrUndoGraphics() // GPX R83
  }

  /**
   * Whether [startSources] has brought the shared source lifecycle up and [stopSources] has not yet
   * taken it down.
   *
   * The three entry points into that one lifecycle were each guarded on a consumer flag --
   * startStream and stopStream on isStreaming, startRecord and stopRecord on isRecording -- with
   * nothing keeping either flag consistent with whether the sources were actually running.
   * startRecord's catch cleared isRecording without stopping them, so the sources could be left
   * running with both flags false; a later startStream then took the !isRecording branch, called
   * startSources() again, and reached codec.start() on an already-started MediaCodec:
   *
   *     IllegalStateException: start() is valid only at Configured state; currently at Running state
   *
   * The consumer flags still answer "is anyone else using the sources?", which is what the stop-side
   * guards need. This one answers "are they up?", which is what the start side needs.
   *
   * Volatile: written and read on whichever app thread drives start and stop.
   */
  @Volatile
  private var sourcesRunning = false

  /**
   * GPX R83 — set as [release] begins and cleared by [prepareVideo]. While set, [startStream],
   * [startRecord], [startPreview] and [warmSources] throw [StreamReleasedException], and [stopStream]
   * and [stopRecord] skip the re-prepare that follows their stop. A start refused at its entry has
   * changed nothing. A start a release overtook is refused at its source start and undoes what it
   * did: a stream start stops its transport (one more `onDisconnect`), a record start stops the
   * controller (a file it opened can remain), a preview or warm start stops the graphics it started.
   * The encoder resets and the scoped re-prepares are not refused. A caller that read this instance on one thread and starts it
   * on another (gpxstream-app's record lane) could otherwise open a file, start the graphics and the
   * shared video source on a released instance, fail on its unprepared encoders, and stop that video
   * source under the instance that replaced this one.
   */
  @Volatile
  private var released = false

  private fun refuseIfReleased(doing: String) {
    if (released) throw StreamReleasedException("Cannot $doing: this stream was released")
  }

  /**
   * GPX R30 — serializes the shared source/encoder lifecycle mutations across the two threads the
   * gpxstream-app tier flip drives them from, and the encoder recovery thread (R69): the engine thread ([startStream]/[stopStream],
   * [applyVideoStreamConfig]/[applyVideoRecConfig], [prepareEncoders], release) and the record lane
   * ([startRecord]/[stopRecord]). Those methods are plain volatile check-then-act, written for one
   * driving thread; concurrent calls could double-start an encoder ([startSources] racing itself →
   * `videoEncoder.start()` twice → IllegalStateException) or reconfigure a MediaCodec under a
   * starting stream (a native crash the app's try/catch cannot catch). This monitor guards the
   * source/encoder mutations only. It is deliberately NOT held across the muxer join in
   * [stopRecord] (`recordController.stopRecord()`): a lock held across that join would let a record
   * lane parked in a non-cancellable write (the F1/R29 case) block the engine thread that wants the
   * lock — so only the source/encoder sub-methods [stopRecord] calls after the join take it, never
   * the join itself. Reentrant (a plain object monitor), so [startStream]→[startSources] nests fine.
   */
  private val lifecycleLock = Any()

  /**
   * GPX R45 — serializes the video source's check-plus-start. [startPreview] (Main thread),
   * [warmSources] and [startSources] (record or engine thread) each asked `isRunning()` and then
   * called `start()`, so two of them arriving together could both open the camera.
   *
   * **Lock order, strictly one-way:** [lifecycleLock] may be held when this lock is taken
   * ([startSources] does), never the reverse. [startPreview] and [warmSources] take only this lock
   * and never [lifecycleLock]. Nothing that holds this lock waits on [lifecycleLock] or on
   * GlStreamInterface's start/stop gate: the only things run under it are `videoSource.isRunning()`,
   * `glInterface.surfaceTexture` and `videoSource.start(...)`, which is the operation being serialized.
   * A waiter on Main is held for at most the camera-open bound (3 s, R23), the same as it would be
   * as the only caller. This class invokes no listener itself while holding it, but
   * `videoSource.start()` can: Camera2ApiManager reports `onCameraChanged` and (on an abandoned open)
   * `onCameraError` on the calling thread, so those run under this lock. A callback that re-enters on
   * the same thread is fine (monitors are reentrant); one that hands work to another thread which then
   * needs this lock waits until the start returns, which is bounded. Stop paths deliberately do not
   * take it; see the R45 record.
   */
  private val videoSourceStartLock = Any()

  private fun startVideoSourceIfNeeded() = synchronized(videoSourceStartLock) {
    // GPX R83 — checked under the lock release() sets the flag under, so either this start sees the
    // release, or it finished before the flag was set and release()'s final stop ends it.
    refuseIfReleased("start the video source")
    if (!videoSource.isRunning()) {
      videoSource.start(glInterface.surfaceTexture)
    }
  }

  /**
   * GPX R83 — for [startPreview] and [warmSources], which start the graphics outside any lock before
   * the video source: when the video source start is refused because a release began meanwhile, the
   * graphics this call may have started after release()'s own stop are stopped again, unless a stream
   * or recording holds them.
   */
  private fun startVideoSourceIfNeededOrUndoGraphics() {
    try {
      startVideoSourceIfNeeded()
    } catch (e: StreamReleasedException) {
      if (!isStreaming && !isRecording) runCatching { glInterface.stop() }.exceptionOrNull()?.let(e::addSuppressed)
      throw e
    }
  }

  /**
   * Idempotent and transactional.
   *
   * Idempotent so a caller does not have to infer from a consumer flag whether the sources are
   * already up; a second call does nothing rather than crashing on MediaCodec state. Transactional
   * so a partial failure cannot leave half a lifecycle running, which is what turned one failed
   * attempt into a permanent wedge.
   *
   * [sourcesRunning] is set before the body so the cleanup path can run, and every line of
   * [stopSourcesImp] is individually safe against a component that never started.
   */
  // GPX R30 — synchronized: the shared source/encoder bring-up must not interleave with a
  // concurrent bring-up, teardown or re-prepare on the other thread.
  private fun startSources() = synchronized(lifecycleLock) {
    // GPX R83 — checked again under the lock: a release that began after the caller's own check
    // must not have the sources started again on this instance (the video source can be shared with
    // the instance that replaces this one).
    refuseIfReleased("start the sources")
    if (sourcesRunning) return
    // GPX R69 — see recoveryExecutor.
    if ((recoveryExecutor as? ExecutorService)?.isShutdown == true) {
      recoveryExecutor = newRecoveryExecutor()
    }
    // GPX R74 — replay only what the caller prepared. prepareEncoders() re-uses stored values, which
    // for an encoder nobody prepared are the encoder's defaults, so a never-prepared encoder must keep
    // failing the start loudly instead of being prepared quietly for the retry.
    val replayable = videoEncoder.isPrepared &&
      (!differentRecordResolution || videoEncoderRecord.isPrepared) &&
      (!audioRequested || audioEncoder.isPrepared)
    sourcesRunning = true
    try {
      // GPX R45 — lifecycleLock is already held here; startVideoSourceIfNeeded() takes
      // videoSourceStartLock inside it, the one permitted nesting order.
      if (!glInterface.isRunning) glInterface.start()
      startVideoSourceIfNeeded()
      audioSource.start(getMicrophoneData)
      // GPX R66 — the origin when one is set, otherwise now.
      val startTs = streamClock.startTimestampUs(TimeUtils.getCurrentTimeMicro())
      videoEncoder.start(startTs)
      if (differentRecordResolution) videoEncoderRecord.start(startTs)
      // GPX R74 — see audioRequested.
      if (audioRequested) audioEncoder.start(startTs)
      glInterface.addMediaCodecSurface(videoEncoder.inputSurface)
      if (differentRecordResolution) glInterface.addMediaCodecRecordSurface(videoEncoderRecord.inputSurface)
    } catch (e: RuntimeException) {
      try {
        stopSourcesImp()
      } catch (cleanup: RuntimeException) {
        e.addSuppressed(cleanup)
      } finally {
        sourcesRunning = false
      }
      // GPX R74 — stopSourcesImp stops every encoder, and a stopped encoder is no longer prepared.
      // Nothing else prepares them again after a failed start, because stopStream only runs for a
      // stream that is streaming, so the retry would fail on "not prepared yet" for ever.
      // GPX R83 — not for a released instance: release() stops the encoders, and nothing will use them.
      if (replayable && e !is StreamReleasedException) {
        try {
          if (!prepareEncoders()) Log.w("StreamBase", "re-prepare after a failed start returned false")
        } catch (cleanup: RuntimeException) {
          e.addSuppressed(cleanup)
        }
      }
      throw e
    }
  }

  /**
   * GPX R74 — whether anything asked for audio. An audio source of [NoAudioSource] is how a caller
   * says "no audio": it never calls [prepareAudio], so the audio encoder is never prepared and must
   * not be started or re-prepared with the encoder's default values. [startRecord] already reads the
   * same fact to choose its tracks. A caller that did ask for audio and did not prepare it still
   * fails the start with the encoder's own "not prepared yet".
   */
  private val audioRequested: Boolean
    get() = audioSource !is NoAudioSource

  // GPX R30 — synchronized for the same reason as startSources.
  private fun stopSources() = synchronized(lifecycleLock) {
    if (!sourcesRunning) return
    sourcesRunning = false
    stopSourcesImp()
  }

  /**
   * The teardown without the [sourcesRunning] guard. [release] calls this so a release on a
   * never-started stream still runs every line.
   */
  // GPX R30 — synchronized: this is the teardown half of the shared source/encoder lifecycle, and
  // release() reaches it directly (outside stopSources). Reentrant from stopSources/startSources.
  private fun stopSourcesImp() = synchronized(lifecycleLock) {
    if (!isOnPreview) videoSource.stop()
    audioSource.stop()
    glInterface.removeMediaCodecSurface()
    glInterface.removeMediaCodecRecordSurface()
    videoEncoder.stop()
    videoEncoderRecord.stop()
    audioEncoder.stop()
    if (!isOnPreview) glInterface.stop()
    if (!isRecording) recordController.resetFormats()
  }

  /**
   * Stop stream, record and preview and then release all resources.
   * You must call it after finish all the work.
   */
  fun release() {
    // GPX R83 — first, so a start that arrives from another thread while this runs is refused; under
    // the video-source start lock, so a preview or warm start that is starting the camera finishes
    // before the flag is set (and is stopped below) or sees it.
    synchronized(videoSourceStartLock) { released = true }
    if (isStreaming) stopStream()
    if (isRecording) stopRecord()
    if (isOnPreview) stopPreview()
    // The unguarded teardown: a release on a never-started stream must still run every line.
    // GPX R69 — one critical section, so a recovery cannot see the sources up between the two lines.
    synchronized(lifecycleLock) {
      sourcesRunning = false
      stopSourcesImp()
      // GPX R83 — whatever isOnPreview says: a preview start that finished as this release began set it
      // after the stopPreview check above.
      videoSource.stop()
      glInterface.stop()
    }
    // GPX R69 — a recovery still queued runs, finds the sources down and does nothing.
    (recoveryExecutor as? ExecutorService)?.shutdown()
    videoSource.release()
    audioSource.release()
    if (glInterface.isRunning) glInterface.surfaceTexture.tryClear()
  }

  /**
   * Reset VideoEncoder. Only recommended if a VideoEncoder class error is received in the EncoderErrorCallback
   *
   * @return true if success, false if failed
   */
  fun resetVideoEncoder(): Boolean = synchronized(lifecycleLock) {
    // GPX R69 — see prepareVideo.
    if (differentRecordResolution) {
      glInterface.removeMediaCodecRecordSurface()
      val result = videoEncoderRecord.reset()
      // reset() is a replay -- stop, no-arg prepare, restart -- so it may only leave the claim alone
      // or clear it, never set it. Same reasoning as prepareEncoders().
      reconcileRecordCodecAfterReplay(result)
      if (!result) return false
      glInterface.addMediaCodecRecordSurface(videoEncoderRecord.inputSurface)
    }
    glInterface.removeMediaCodecSurface()
    val result = videoEncoder.reset()
    if (!result) return false
    glInterface.addMediaCodecSurface(videoEncoder.inputSurface)
    return true
  }

  /**
   * Reset AudioEncoder. Only recommended if an AudioEncoder class error is received in the EncoderErrorCallback
   *
   * @return true if success, false if failed
   */
  // GPX R69 — see prepareVideo.
  fun resetAudioEncoder(): Boolean = synchronized(lifecycleLock) { audioEncoder.reset() }

  /**
   * GPX R69 — report how each encoder recovery ended: which encoder, then restarted, restart failed
   * or gave up, and the cause. In the last two the encoder is left stopped, with its surface removed,
   * until a re-prepare or the next start of the sources.
   *
   * Called on the recovery thread, outside the lifecycle lock. A throw is caught. A recovery that a
   * stop, a release or a re-prepare overtook reports nothing. RESTARTED means the codec started and
   * its surface was handed to the graphics layer, which attaches it later on its own thread, so it
   * does not prove that pictures reach the encoder. Pass null to clear.
   */
  fun setEncoderRecoveryListener(listener: EncoderRecoveryListener?) {
    encoderRecoveryListener = listener
  }

  /** GPX R69 — runs on the codec's thread, so it only queues. */
  private fun handOffEncoderFault(encoder: BaseEncoder, fault: EncoderFault) {
    try {
      recoveryExecutor.execute { recoverEncoder(encoder, fault) }
    } catch (e: RejectedExecutionException) {
      Log.w("StreamBase", "encoder fault after release; not recovering", e)
      encoder.endRecovery(fault)
    }
  }

  /** GPX R69 — the whole task of the recovery thread: nothing leaves it. */
  private fun recoverEncoder(encoder: BaseEncoder, fault: EncoderFault) {
    var report: EncoderRecoveryReport? = null
    try {
      report = synchronized(lifecycleLock) { recoverEncoderLocked(encoder, fault) }
    } catch (t: Throwable) {
      Log.e("StreamBase", "encoder recovery failed", t)
    } finally {
      encoder.endRecovery(fault)
    }
    val finished = report ?: return
    try {
      encoderRecoveryListener?.onEncoderRecovery(finished)
    } catch (t: Throwable) {
      Log.e("StreamBase", "encoderRecoveryListener threw; ignoring", t)
    }
  }

  /**
   * GPX R69 — remove the faulted encoder's surface, restart it, add the new surface: the order
   * [resetVideoEncoder] uses, for one encoder. Null when there was nothing to do.
   */
  private fun recoverEncoderLocked(encoder: BaseEncoder, fault: EncoderFault): EncoderRecoveryReport? {
    // A stop, a release or a re-prepare that got the lock first wins.
    if (!sourcesRunning || !encoder.isCurrentFault(fault)) return null
    val which = when {
      encoder === videoEncoder -> RecoveredEncoder.STREAM_VIDEO
      encoder === videoEncoderRecord -> RecoveredEncoder.RECORD_VIDEO
      else -> RecoveredEncoder.AUDIO
    }
    fun report(outcome: EncoderRecoveryOutcome, restartFailure: Throwable? = null) =
      EncoderRecoveryReport(which, outcome, fault.cause, restartFailure)
    return try {
      if (!encoder.allowRestart(fault)) {
        Log.e("StreamBase", "$which encoder crashed, stopping it")
        stopFaultedEncoder(which, encoder)
        report(EncoderRecoveryOutcome.GAVE_UP)
      } else {
        detachEncoderSurface(which)
        val restarted = encoder.reset()
        // reset() is a replay; see reconcileRecordCodecAfterReplay.
        if (which == RecoveredEncoder.RECORD_VIDEO) reconcileRecordCodecAfterReplay(restarted)
        if (restarted) {
          attachEncoderSurface(which)
          report(EncoderRecoveryOutcome.RESTARTED)
        } else {
          stopFaultedEncoder(which, encoder)
          report(EncoderRecoveryOutcome.RESTART_FAILED)
        }
      }
    } catch (t: Throwable) {
      // A restart that throws is an external fault: it must not end the process.
      Log.e("StreamBase", "$which encoder restart failed, stopping it", t)
      if (which == RecoveredEncoder.RECORD_VIDEO) reconcileRecordCodecAfterReplay(false)
      stopFaultedEncoder(which, encoder)
      report(EncoderRecoveryOutcome.RESTART_FAILED, t)
    }
  }

  // GPX R69 — see recoverEncoderLocked.
  private fun detachEncoderSurface(which: RecoveredEncoder) {
    when (which) {
      RecoveredEncoder.STREAM_VIDEO -> glInterface.removeMediaCodecSurface()
      RecoveredEncoder.RECORD_VIDEO -> glInterface.removeMediaCodecRecordSurface()
      RecoveredEncoder.AUDIO -> Unit
    }
  }

  // GPX R69 — see recoverEncoderLocked.
  private fun attachEncoderSurface(which: RecoveredEncoder) {
    when (which) {
      RecoveredEncoder.STREAM_VIDEO -> glInterface.addMediaCodecSurface(videoEncoder.inputSurface)
      RecoveredEncoder.RECORD_VIDEO ->
        glInterface.addMediaCodecRecordSurface(videoEncoderRecord.inputSurface)
      RecoveredEncoder.AUDIO -> Unit
    }
  }

  /**
   * GPX R69 — each step on its own, so one that throws does not skip the other. stop(false) leaves
   * the timestamp baseline for a later in-place re-prepare. A video encoder keeps it through a
   * restart whose prepare failed (R70). The audio encoder's failed prepare has already reset it, by
   * that prepare's own stop().
   */
  private fun stopFaultedEncoder(which: RecoveredEncoder, encoder: BaseEncoder) {
    runCatching { detachEncoderSurface(which) }
      .onFailure { Log.e("StreamBase", "removing the $which surface failed", it) }
    runCatching { encoder.stop(false) }
      .onFailure { Log.e("StreamBase", "stopping the $which encoder failed", it) }
  }

  // GPX R30 — synchronized: re-prepares both encoders, so it must not interleave with a source
  // bring-up/teardown or a per-encoder re-prepare on the other thread.
  private fun prepareEncoders(): Boolean = synchronized(lifecycleLock) {
    if (differentRecordResolution) {
      val result = videoEncoderRecord.prepareVideoEncoder()
      // A replay: it re-sends the stored profile and level while reading the current codec, so if
      // anything moved the codec since the last real prepare, the encoder now runs a codec whose
      // profile and level were never derived for it. Leave the claim alone or clear it, never set.
      reconcileRecordCodecAfterReplay(result)
      if (!result) return false
    }
    // GPX R74 — see audioRequested.
    return videoEncoder.prepareVideoEncoder() && (!audioRequested || audioEncoder.prepareAudioEncoder())
  }

  private val getAacData: GetAudioData = object : GetAudioData {
    override fun getAudioData(audioBuffer: ByteBuffer, info: MediaCodec.BufferInfo) {
      encodedAudioFrames.incrementAndGet()
      encodedAudioBytes.addAndGet(info.size.toLong())
      getAudioDataImp(audioBuffer, info)
      recordController.recordAudio(audioBuffer, info)
    }

    override fun onAudioFormat(mediaFormat: MediaFormat) {
      lastAudioFormat = mediaFormat
      recordController.setAudioFormat(mediaFormat)
    }
  }

  /**
   * GPX R66 — a video encoder output that is codec configuration and no picture. It goes to neither a
   * sender nor the record controller: it carries no frame time, so it can come out stamped 0 in the
   * middle of a stream or a file, as when an encoder restarts itself under a running sender. The
   * parameter sets it holds reach both another way, through onVideoInfo and the negotiated format. A
   * keyframe that carries the flag too is a picture.
   *
   * Filtered here and not in VideoEncoder, whose other user, BufferVideoSource, hands every output to
   * a decoder that is given no parameter sets any other way.
   */
  private fun isCodecConfigOnly(info: MediaCodec.BufferInfo): Boolean =
    info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0 &&
      info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME == 0

  // GPX diagnostic (gpxstream-app #1220), not for release: what the stream encoders put out.
  private val encodedVideoFrames = java.util.concurrent.atomic.AtomicLong()
  private val encodedVideoBytes = java.util.concurrent.atomic.AtomicLong()
  private val encodedKeyframes = java.util.concurrent.atomic.AtomicLong()
  private val encodedAudioFrames = java.util.concurrent.atomic.AtomicLong()
  private val encodedAudioBytes = java.util.concurrent.atomic.AtomicLong()

  /** Running totals: video frames, video bytes, keyframes, audio frames, audio bytes. */
  fun getEncoderOutputCounts(): LongArray = longArrayOf(
    encodedVideoFrames.get(), encodedVideoBytes.get(), encodedKeyframes.get(),
    encodedAudioFrames.get(), encodedAudioBytes.get(),
  )

  private val getVideoData: GetVideoData = object : GetVideoData {
    override fun onVideoInfo(sps: ByteBuffer, pps: ByteBuffer?, vps: ByteBuffer?) {
      onVideoInfoImp(sps.duplicate(), pps?.duplicate(), vps?.duplicate())
    }

    override fun getVideoData(videoBuffer: ByteBuffer, info: MediaCodec.BufferInfo) {
      // GPX R66 — see isCodecConfigOnly.
      if (isCodecConfigOnly(info)) return
      fpsListener.calculateFps()
      // GPX R32 — frame-timing observation; isolated so a listener fault cannot break encoding.
      if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
        try {
          val sourceUs = videoEncoder.lastSourceElapsedRealtimeUs
          streamVideoFrameTimingListener?.onFrame(
            StreamVideoFrameTiming(
              presentationTimeUs = info.presentationTimeUs,
              sourceElapsedRealtimeNs = sourceUs.takeIf { it >= 0 }?.times(1_000L),
              encodedElapsedRealtimeNs = android.os.SystemClock.elapsedRealtimeNanos(),
              flags = info.flags,
            )
          )
        } catch (e: Exception) {
          Log.e("StreamBase", "streamVideoFrameTimingListener threw; ignoring", e)
        }
      }
      if (!differentRecordResolution) recordController.recordVideo(videoBuffer, info)
      encodedVideoFrames.incrementAndGet()
      encodedVideoBytes.addAndGet(info.size.toLong())
      if (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0) encodedKeyframes.incrementAndGet()
      getVideoDataImp(videoBuffer, info)
    }

    override fun onVideoFormat(mediaFormat: MediaFormat) {
      // Surface the stream encoder's negotiated format unconditionally. The record routing below is
      // gated on !differentRecordResolution, so a caller that passes record dimensions previously
      // had no way to see this format at all.
      lastStreamVideoFormat = mediaFormat
      try {
        streamVideoFormatListener?.invoke(mediaFormat)
      } catch (e: Exception) {
        // This runs on the MediaCodec callback thread. BaseEncoder hands a throw from a callback to the
        // codec recovery (R87); catching it here keeps a listener fault from restarting the encoder. Error
        // is deliberately not caught: an unsurvivable JVM state should not be turned into a silently
        // wedged pipeline.
        Log.e("StreamBase", "streamVideoFormatListener threw; ignoring", e)
      }
      if (!differentRecordResolution) {
        lastVideoFormat = mediaFormat
        recordController.setVideoFormat(mediaFormat)
      }
    }
  }

  private val getVideoDataRecord: GetVideoData = object : GetVideoData {
    override fun onVideoInfo(sps: ByteBuffer, pps: ByteBuffer?, vps: ByteBuffer?) {
    }

    override fun getVideoData(videoBuffer: ByteBuffer, info: MediaCodec.BufferInfo) {
      // GPX R66 — see isCodecConfigOnly.
      if (isCodecConfigOnly(info)) return
      recordController.recordVideo(videoBuffer, info)
    }

    override fun onVideoFormat(mediaFormat: MediaFormat) {
      // GPX R19 — the format of whichever encoder feeds recording (see lastVideoFormat).
      lastVideoFormat = mediaFormat
      recordController.setVideoFormat(mediaFormat)
    }
  }

  protected abstract fun onAudioInfoImp(sampleRate: Int, isStereo: Boolean)
  protected abstract fun startStreamImp(endPoint: String)
  protected abstract fun stopStreamImp()
  protected abstract fun onVideoInfoImp(sps: ByteBuffer, pps: ByteBuffer?, vps: ByteBuffer?)
  protected abstract fun getVideoDataImp(videoBuffer: ByteBuffer, info: MediaCodec.BufferInfo)
  protected abstract fun getAudioDataImp(audioBuffer: ByteBuffer, info: MediaCodec.BufferInfo)

  abstract fun getStreamClient(): StreamBaseClient

  /**
   * GPX R2 — force VBR bitrate mode on the next prepare of either encoder.
   */
  fun setTryForceVBRBitrateMode(forVideoEncoder: Boolean, forVideoEncoderRecord: Boolean) {
    if (forVideoEncoder) videoEncoder.setTryForceVBRBitrateMode(true)
    if (forVideoEncoderRecord) videoEncoderRecord.setTryForceVBRBitrateMode(true)
  }

  /**
   * GPX R18 — a codec-namespaced profile and level pair, kept together because the
   * MediaCodecInfo.CodecProfileLevel constants mean different things per codec, and a pair that
   * travels apart from its codec is how a cross-namespace mismatch happens.
   */
  data class ProfileLevel(val profile: Int, val level: Int)

  /**
   * GPX R19 — true if [applyVideoRecCodec] would have to re-prepare the record encoder.
   *
   * Lets a caller decide whether it needs to derive a profile and level before calling. It is the
   * same predicate applyVideoRecCodec uses internally, exposed once so the two cannot diverge.
   *
   * False has two distinct meanings: already prepared with this codec, so the apply is a label-only
   * no-op, and there is no record encoder at all, where the apply refuses and returns false. A
   * caller using this to ask "is the record encoder already on this codec?" must therefore treat the
   * apply's own false as authoritative.
   */
  fun recordCodecNeedsReprepare(codec: VideoCodec): Boolean {
    if (!differentRecordResolution) return false
    return recordCodecPrepared != codec || !videoEncoderRecord.isPrepared()
  }

  /**
   * GPX R19 — apply the record codec coherently to an already-prepared encoder.
   *
   * Either the record encoder's codec, its profile and level, and the muxer's label all describe
   * [codec] when this returns true, or nothing is claimed and it returns false. Setting the codec
   * and the label separately is how a container ends up declaring a codec its bitstream does not
   * match.
   *
   * @param pair profile and level derived for [codec]. May be null only when the caller believes
   *   this is a no-op; if a re-prepare turns out to be needed, this fails rather than preparing with
   *   a sentinel.
   * @return true if the encoder and the label now agree on [codec]. False means do not start
   *   recording: the label was left describing the last bitstream that actually existed.
   */
  // GPX R69 — synchronized: see prepareVideo.
  fun applyVideoRecCodec(codec: VideoCodec, pair: ProfileLevel?): Boolean = synchronized(lifecycleLock) {
    if (isRecording) {
      throw IllegalStateException("stopRecord before changing the record codec")
    }
    // Recording taps the stream encoder when no record encoder is prepared, so the record codec is
    // not this method's to set. Keyed on differentRecordResolution rather than isPrepared(): that
    // flag alone governs whether the record encoder is started, attached and read.
    if (!differentRecordResolution) return false

    if (!recordCodecNeedsReprepare(codec)) {
      recordController.setVideoCodec(codec)
      return true
    }
    if (pair == null) {
      // The caller expected a no-op and derived no pair. Preparing with a sentinel would hand the
      // encoder a profile and level in no particular codec namespace.
      recordCodecPrepared = null
      return false
    }

    val wasRunning = videoEncoderRecord.isRunning
    // Start and attach here exactly when startRecord's own startSources() will not: while streaming
    // it is a no-op, so this is the only thing that can, and that holds even when the encoder is not
    // currently running after a previously failed apply.
    val mustStartHere = wasRunning || isStreaming

    glInterface.removeMediaCodecRecordSurface()
    // GPX R9 — stop(false), not stop(): preserves the timestamp baseline so a recording spanning a
    // codec
    // change keeps monotonic PTS. prepareVideoEncoder() would stop() it anyway; this is what makes
    // that stop non-resetting.
    videoEncoderRecord.stop(false)

    // From here the encoder's codec no longer matches recordCodecPrepared, so every exit, including
    // an exception, must leave the claim correct. restart() reaches MediaCodec.start(), which
    // genuinely throws on this path: it brings up a second hardware video encoder while the stream
    // encoder and camera are live, which is at or past the concurrent-encoder limit on some SoCs.
    //
    // Clearing on the way out is the safe direction. Leaving the old codec's name against an encoder
    // now holding the new one is an over-report: a later change back to the old codec would see a
    // match, take the label-only no-op branch, and write that codec's label over this codec's
    // bitstream, visible only in the written file.
    try {
      videoEncoderRecord.type = codec
      val prepared = videoEncoderRecord.prepareVideoEncoder(pair.profile, pair.level)
      if (!prepared) {
        recordCodecPrepared = null
        return false
      }
      // A new prepare means a new negotiated format is coming; the old one describes the previous
      // codec and would otherwise be replayed into a freshly installed record controller. Cleared on
      // this branch only: clearing it on the no-op branch would starve a fresh controller of any
      // format at all, because no second onOutputFormatChanged is coming.
      lastVideoFormat = null
      if (mustStartHere) {
        videoEncoderRecord.restart()
        glInterface.addMediaCodecRecordSurface(videoEncoderRecord.inputSurface)
      }
      recordCodecPrepared = codec
      // Label last, so it is only advanced once the bitstream behind it exists.
      recordController.setVideoCodec(codec)
      return true
    } catch (t: Throwable) {
      recordCodecPrepared = null
      throw t
    }
  }

  /**
   * GPX R28 — re-prepare the STREAM video encoder with new parameters while the record encoder,
   * the sources and the muxer keep running (gpxstream-app S8 gate, F2; R-STR-14's stream-encoder
   * tier).
   *
   * [prepareVideo] refuses unless stream, record and preview are all stopped, so a stream-side
   * change while a recording rolls would force the recording down. This is the scoped
   * alternative: only the stream encoder is detached, re-prepared and (if the sources are up)
   * restarted; the record encoder, its surface and the muxer are never touched.
   *
   * Preconditions, each thrown as the caller's error:
   * - the stream must be stopped ([isStreaming] false) — the caller's quiesce; re-preparing the
   *   encoder under a live sender would swap the bitstream mid-connection.
   * - a dedicated record encoder must exist ([prepareVideo] with record dimensions): with a
   *   shared encoder the recording taps this encoder, so there is nothing scoped to rebuild —
   *   use the full [prepareVideo] path there.
   * - [width]x[height] must keep the record encoder's aspect ratio — the same invariant
   *   [prepareVideo] establishes between the two encoders.
   *
   * Fps and rotation are deliberately not parameters: both are shared-engine facts (the GL
   * plane and both encoders read them), so a change to either is a full [prepareVideo] rebuild.
   * The shared video source is not re-inited — it keeps capturing at the size [prepareVideo]
   * chose, so a [width]x[height] larger than that capture is upscaled by the GL plane until the
   * next full rebuild.
   *
   * [codec] non-null moves the stream codec: it is applied to the encoder immediately before
   * the prepare that realises it and to the protocol layer ([setVideoCodecImp]) only after that
   * prepare succeeded — the [setVideoCodec] ordering, without its [resetVideoEncoder] call that
   * would also bounce the record encoder mid-recording.
   *
   * @return true when the encoder is prepared (and restarted, surface re-attached, when the
   * sources are up). False means nothing is claimed: the encoder is stopped and the caller must
   * go through [prepareVideo] before the next start.
   */
  @JvmOverloads
  fun applyVideoStreamConfig(
    width: Int, height: Int, bitrate: Int,
    iFrameInterval: Int = 2,
    profile: Int = -1, level: Int = -1,
    codec: VideoCodec? = null,
    // GPX R30 — synchronized: re-prepares the stream encoder, must not race a source bring-up on
    // the record lane. Never wraps a muxer join (this touches no record controller).
  ): Boolean = synchronized(lifecycleLock) {
    if (isStreaming) {
      throw IllegalStateException("stopStream before changing the stream encoder")
    }
    if (!differentRecordResolution) {
      throw IllegalStateException("no dedicated record encoder; use prepareVideo")
    }
    val recordWidth = videoEncoderRecord.width
    val recordHeight = videoEncoderRecord.height
    if (width.toDouble() / height.toDouble() != recordWidth.toDouble() / recordHeight.toDouble()) {
      throw IllegalArgumentException("The aspect ratio of record and stream resolution must be the same")
    }

    val wasRunning = videoEncoder.isRunning
    // Start and attach below exactly when no start path will: while the sources are up (a live
    // recording holds them), nothing else restarts this encoder — the applyVideoRecCodec rule,
    // mirrored to the stream side.
    val mustStartHere = wasRunning || sourcesRunning
    glInterface.removeMediaCodecSurface()
    // GPX R9's discipline: stop(false) preserves the timestamp baseline, so the record encoder's
    // clock and this one stay on the same epoch when both feed one session later.
    videoEncoder.stop(false)
    // A new prepare means a new negotiated format is coming; the old one describes the previous
    // configuration.
    lastStreamVideoFormat = null
    if (codec != null) videoEncoder.type = codec
    val rotation = videoEncoder.rotation
    val prepared = videoEncoder.prepareVideoEncoder(width, height, videoEncoder.fps, bitrate,
      rotation, iFrameInterval, FormatVideoEncoder.SURFACE, profile, level)
    if (!prepared) return false
    if (rotation == 90 || rotation == 270) glInterface.setEncoderSize(height, width)
    else glInterface.setEncoderSize(width, height)
    // The protocol layer moves only once the bitstream behind it exists — setVideoCodec's
    // label-last ordering.
    if (codec != null) setVideoCodecImp(codec)
    if (mustStartHere) {
      videoEncoder.restart()
      glInterface.addMediaCodecSurface(videoEncoder.inputSurface)
    }
    return true
  }

  /**
   * GPX R28 — re-prepare the RECORD video encoder with new parameters while the stream encoder
   * and the sources keep running (gpxstream-app S8 gate, F2; the record-encoder tier).
   *
   * The full-parameter generalization of [applyVideoRecCodec]: resolution, bitrate, VBR, codec
   * and the codec-namespaced profile/level move together under the same claim-and-label
   * discipline — either the encoder, [recordCodecPrepared] and the muxer's label all describe
   * the new configuration on true, or nothing is claimed. The recording itself must be stopped
   * first (the caller stop-confirms; a mid-file parameter change is not a muxable event), but
   * the stream, the sources and the stream encoder are never touched.
   *
   * Preconditions: record stopped (thrown), a dedicated record encoder (false, the
   * [applyVideoRecCodec] rule — with a shared encoder the record parameters are not this
   * method's to set), and the stream encoder's aspect ratio kept (thrown). The shared video
   * source is not re-inited; see [applyVideoStreamConfig] on capture-size upscaling.
   *
   * @param recordProfile profile derived for the codec the encoder will hold ([recordCodec], or
   * the current one when null) — the pair travels with its codec, never across namespaces.
   * @return true when the encoder is prepared (and restarted, surface re-attached, when the
   * sources are up). False means nothing is claimed and recording must not start until a
   * successful prepare.
   */
  @JvmOverloads
  fun applyVideoRecConfig(
    recordWidth: Int, recordHeight: Int, recordBitrate: Int,
    forceRecordVbr: Boolean,
    iFrameInterval: Int = 2,
    recordProfile: Int = -1, recordLevel: Int = -1,
    recordCodec: VideoCodec? = null,
    // GPX R30 — synchronized: re-prepares the record encoder, must not race a source bring-up or a
    // stream re-prepare on the engine thread. The caller stop-confirms the recording first, so the
    // muxer join has already happened off-lock before this runs.
  ): Boolean = synchronized(lifecycleLock) {
    if (isRecording) {
      throw IllegalStateException("stopRecord before changing the record encoder")
    }
    if (!differentRecordResolution) return false
    val streamWidth = videoEncoder.width
    val streamHeight = videoEncoder.height
    if (recordWidth.toDouble() / recordHeight.toDouble() != streamWidth.toDouble() / streamHeight.toDouble()) {
      throw IllegalArgumentException("The aspect ratio of record and stream resolution must be the same")
    }

    val wasRunning = videoEncoderRecord.isRunning
    // The applyVideoRecCodec rule: while streaming, startRecord's startSources() is a no-op, so
    // this is the only site that can restart and re-attach the record encoder.
    val mustStartHere = wasRunning || isStreaming
    glInterface.removeMediaCodecRecordSurface()
    // GPX R9 — stop(false) preserves the timestamp baseline across the re-prepare.
    videoEncoderRecord.stop(false)
    // From here the encoder no longer matches recordCodecPrepared; every exit must leave the
    // claim correct (the applyVideoRecCodec reasoning — clearing is the safe direction).
    try {
      videoEncoderRecord.setTryForceVBRBitrateMode(forceRecordVbr)
      if (recordCodec != null) videoEncoderRecord.type = recordCodec
      val rotation = videoEncoderRecord.rotation
      val prepared = videoEncoderRecord.prepareVideoEncoder(recordWidth, recordHeight,
        videoEncoderRecord.fps, recordBitrate, rotation, iFrameInterval,
        FormatVideoEncoder.SURFACE, recordProfile, recordLevel)
      if (!prepared) {
        recordCodecPrepared = null
        return false
      }
      // A new prepare means a new negotiated format is coming; the old one describes the
      // previous configuration and would otherwise be replayed into a fresh record controller.
      lastVideoFormat = null
      if (rotation == 90 || rotation == 270) glInterface.setEncoderRecordSize(recordHeight, recordWidth)
      else glInterface.setEncoderRecordSize(recordWidth, recordHeight)
      if (mustStartHere) {
        videoEncoderRecord.restart()
        glInterface.addMediaCodecRecordSurface(videoEncoderRecord.inputSurface)
      }
      // This site applies the codec together with a profile and level derived for it, so it may
      // set the claim (see recordCodecPrepared's KDoc).
      recordCodecPrepared = recordEncoderCodec()
      // Label last, so the muxer only ever names a codec whose bitstream already exists.
      if (recordCodec != null) recordController.setVideoCodec(recordCodec)
      return true
    } catch (t: Throwable) {
      recordCodecPrepared = null
      throw t
    }
  }

  /**
   * Change VideoCodec used.
   * This could fail depend of the Codec supported in each Protocol. For example AV1 is not supported in SRT
   */
  fun setVideoCodec(codec: VideoCodec) {
    videoEncoder.type = codec
    // The record codec is controlled separately: see prepareVideo's recordCodec parameter and
    // [applyVideoRecCodec].
    //
    // Guarded on whether the encoder is running, not on isStreaming. startRecord starts the stream
    // encoder too, through startSources, so record-without-stream runs it with isStreaming false,
    // and a guard on isStreaming would move the codec on a live encoder with no reset. The codec is
    // read at runtime, not only at the next prepare, because VideoEncoder.sendSPSandPPS branches on
    // it, so the SPS/PPS handed to the record controller would be parsed under the new codec's rules
    // against the old codec's bitstream.
    if (videoEncoder.isRunning) {
      Log.i("StreamBase", "setVideoCodec: encoder running, resetting video encoder for codec=${codec.name}")
      if (!resetVideoEncoder()) {
        throw IllegalStateException("Failed to reset video encoder after codec change")
      }
    }
    // After the reset: a failed reset would otherwise throw with the publisher already advanced to a
    // codec the encoder is not producing. Still before requestKeyframe, so the SPS/PPS that keyframe
    // drives out reach a publisher already on the new codec.
    setVideoCodecImp(codec)
    if (videoEncoder.isRunning) requestKeyframe()
  }

  /**
   * Change AudioCodec used.
   * This could fail depend of the Codec supported in each Protocol. For example G711 is not supported in SRT
   */
  fun setAudioCodec(codec: AudioCodec) {
    audioEncoder.type = codec
    // GPX R19 — the audio twin of setVideoCodec. The publisher's sender and the muxer's label take
    // effect immediately, while the encoder's codec takes effect at the next prepareAudioEncoder, so
    // a call made while the audio encoder runs would label the container with one codec over another
    // codec's bitstream. A running encoder is therefore reset first.
    //
    // The codec is also read at runtime by the running pipeline, in BaseEncoder's G711 branches in
    // setCallback, initCodec and getDataFromEncoder, so a deferred change is not merely late: it
    // makes live code branch under the new codec's rules against a codec object built for the old.
    if (audioEncoder.isRunning) {
      Log.i("StreamBase", "setAudioCodec: encoder running, resetting audio encoder for codec=${codec.name}")
      if (!resetAudioEncoder()) {
        throw IllegalStateException("Failed to reset audio encoder after codec change")
      }
    }
    setAudioCodecImp(codec)
    recordController.setAudioCodec(codec)
  }

  protected abstract fun setVideoCodecImp(codec: VideoCodec)
  protected abstract fun setAudioCodecImp(codec: AudioCodec)
}