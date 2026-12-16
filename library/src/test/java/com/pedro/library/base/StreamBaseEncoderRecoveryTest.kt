package com.pedro.library.base

import android.media.MediaCodec
import android.os.Build
import android.os.SystemClock
import android.view.Surface
import com.pedro.common.VideoCodec
import com.pedro.encoder.BaseEncoder
import com.pedro.encoder.CodecErrorCallback
import com.pedro.encoder.EncoderRecoveryOwner
import com.pedro.encoder.audio.AudioEncoder
import com.pedro.encoder.input.sources.audio.AudioSource
import com.pedro.encoder.input.sources.video.VideoSource
import com.pedro.encoder.video.VideoEncoder
import com.pedro.library.base.recording.RecordController
import com.pedro.library.util.EncoderRecoveryOutcome
import com.pedro.library.util.EncoderRecoveryReport
import com.pedro.library.util.RecoveredEncoder
import com.pedro.library.view.GlStreamInterface
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.MockedStatic
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * GPX R69 — an encoder that faults is restarted by StreamBase, which gives the new encoder's surface
 * to the graphics layer.
 *
 * The encoders are real objects, spied, so the fault goes in through the real MediaCodec callback and
 * the real stop. Only what needs a device codec is stood in: reset() and the output path that throws.
 * StreamBase is built without its constructor, as in StreamBaseTimestampOriginTest. [Held] is the
 * recovery thread: nothing runs until the test says so, which is how a stop or a re-prepare is put
 * between a fault and its recovery.
 */
class StreamBaseEncoderRecoveryTest {

  private class Held : Executor {
    val pending = ArrayDeque<Runnable>()
    override fun execute(command: Runnable) {
      pending.addLast(command)
    }
    fun run() {
      while (pending.isNotEmpty()) pending.removeFirst().run()
    }
  }

  private var nowMs = 3_600_000L
  private lateinit var systemClock: MockedStatic<SystemClock>
  private val held = Held()
  private val gl = mock<GlStreamInterface>()
  private val reports = mutableListOf<EncoderRecoveryReport>()
  private var sdk = 0

  @Before
  fun setUp() {
    systemClock = Mockito.mockStatic(SystemClock::class.java)
    systemClock.`when`<Long> { SystemClock.elapsedRealtime() }.thenAnswer { nowMs }
    sdk = Build.VERSION.SDK_INT
  }

  @After
  fun tearDown() {
    setSdk(sdk)
    systemClock.close()
  }

  /** One encoder with a codec that "runs", whose reset() swaps in a new codec as the real one does. */
  private inner class Rig<T : BaseEncoder>(real: T) {
    val encoder: T = Mockito.spy(real)
    var codec: MediaCodec = mock()
    var surface: Surface = mock()
    var resets = 0

    init {
      run(codec)
      doThrow(IllegalStateException("boom")).whenever(encoder).outputAvailable(any(), any(), any())
      if (encoder is VideoEncoder) whenever(encoder.inputSurface).thenAnswer { surface }
      doAnswer {
        resets++
        encoder.stop(false)
        codec = mock()
        surface = mock()
        run(codec)
        true
      }.whenever(encoder).reset()
    }

    fun run(codec: MediaCodec) {
      encoder.setBase("codec", codec)
      encoder.setBase("running", true)
    }

    /** The codec's output callback, on whatever thread this test is on. */
    fun fault(from: MediaCodec = codec) {
      callback().onOutputBufferAvailable(from, 0, MediaCodec.BufferInfo())
    }

    fun callback(): MediaCodec.Callback {
      val create = BaseEncoder::class.java.getDeclaredMethod("createAsyncCallback")
      create.isAccessible = true
      create.invoke(encoder)
      val field = BaseEncoder::class.java.getDeclaredField("callback")
      field.isAccessible = true
      return field.get(encoder) as MediaCodec.Callback
    }
  }

  private fun BaseEncoder.setBase(name: String, value: Any?) {
    val field = BaseEncoder::class.java.getDeclaredField(name)
    field.isAccessible = true
    field.set(this, value)
  }

  private fun StreamBase.set(name: String, value: Any?) {
    val field = StreamBase::class.java.getDeclaredField(name)
    field.isAccessible = true
    field.set(this, value)
  }

  private fun StreamBase.get(name: String): Any? {
    val field = StreamBase::class.java.getDeclaredField(name)
    field.isAccessible = true
    return field.get(this)
  }

  private val video = lazy { Rig(VideoEncoder(mock())) }
  private val record = lazy { Rig(VideoEncoder(mock())) }
  private val audio = lazy { Rig(AudioEncoder(mock())) }
  private lateinit var stream: StreamBase
  private val lifecycleLock = Any()

  private fun newStream(): StreamBase {
    val stream = Mockito.mock(StreamBase::class.java, Mockito.CALLS_REAL_METHODS)
    stream.set("videoEncoder\$delegate", lazyOf(video.value.encoder))
    stream.set("videoEncoderRecord\$delegate", lazyOf(record.value.encoder))
    stream.set("audioEncoder\$delegate", lazyOf(audio.value.encoder))
    stream.set("glInterface", gl)
    stream.set("videoSource", mock<VideoSource>())
    stream.set("audioSource", mock<AudioSource>())
    stream.set("recordController", mock<RecordController>())
    stream.set("lifecycleLock", lifecycleLock)
    stream.set("videoSourceStartLock", Any())
    stream.set("differentRecordResolution", true)
    stream.set("sourcesRunning", true)
    stream.set("recoveryExecutor", held)
    // The owner StreamBase's constructor builds, built here the same way.
    val owner = EncoderRecoveryOwner { encoder, fault -> stream.invokeHandOff(encoder, fault) }
    stream.set("encoderRecoveryOwner", owner)
    listOf(video.value.encoder, record.value.encoder, audio.value.encoder)
      .forEach { it.setRecoveryOwner(owner) }
    stream.setEncoderRecoveryListener {
      assertFalse("the listener runs outside the lifecycle lock", Thread.holdsLock(lifecycleLock))
      reports.add(it)
    }
    this.stream = stream
    return stream
  }

  private fun StreamBase.invokeHandOff(encoder: BaseEncoder, fault: com.pedro.encoder.EncoderFault) {
    val method = StreamBase::class.java.declaredMethods.first { it.name == "handOffEncoderFault" }
    method.isAccessible = true
    method.invoke(this, encoder, fault)
  }

  private fun outcomes() = reports.map { it.encoder to it.outcome }

  /** Build.VERSION.SDK_INT is 0 on the plain JVM, which skips the CodecException branches. */
  private fun setSdk(value: Int) {
    val unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe")
    unsafeField.isAccessible = true
    val unsafe = unsafeField.get(null) as sun.misc.Unsafe
    val field = Build.VERSION::class.java.getDeclaredField("SDK_INT")
    unsafe.putInt(unsafe.staticFieldBase(field), unsafe.staticFieldOffset(field), value)
  }

  private fun codecException(transient: Boolean = false, recoverable: Boolean = false) =
    mock<MediaCodec.CodecException>().also {
      whenever(it.isTransient).thenReturn(transient)
      whenever(it.isRecoverable).thenReturn(recoverable)
    }

  @Test
  fun `after the stream encoder's recovery the graphics layer holds the new surface`() {
    newStream()
    val old = video.value.surface

    video.value.fault()
    held.run()

    val order = Mockito.inOrder(gl)
    order.verify(gl).removeMediaCodecSurface()
    order.verify(gl).addMediaCodecSurface(video.value.surface)
    assertFalse(old === video.value.surface)
    verify(gl, never()).removeMediaCodecRecordSurface()
    assertEquals(listOf(RecoveredEncoder.STREAM_VIDEO to EncoderRecoveryOutcome.RESTARTED), outcomes())
  }

  @Test
  fun `after the record encoder's recovery the graphics layer holds the new surface`() {
    newStream()

    record.value.fault()
    held.run()

    val order = Mockito.inOrder(gl)
    order.verify(gl).removeMediaCodecRecordSurface()
    order.verify(gl).addMediaCodecRecordSurface(record.value.surface)
    verify(gl, never()).removeMediaCodecSurface()
    assertEquals(listOf(RecoveredEncoder.RECORD_VIDEO to EncoderRecoveryOutcome.RESTARTED), outcomes())
  }

  @Test
  fun `the audio encoder's recovery touches no surface`() {
    newStream()

    audio.value.fault()
    held.run()

    assertEquals(1, audio.value.resets)
    Mockito.verifyNoInteractions(gl)
    assertEquals(listOf(RecoveredEncoder.AUDIO to EncoderRecoveryOutcome.RESTARTED), outcomes())
  }

  @Test
  fun `nothing restarts on the codec thread`() {
    newStream()

    video.value.fault()

    assertEquals(0, video.value.resets)
    assertEquals(1, held.pending.size)
  }

  // GPX R87 — a throw that leaves a codec callback ends the process
  @Test
  fun `a throw from the format callback goes to the recovery`() {
    newStream()
    doThrow(IllegalArgumentException("vps")).whenever(video.value.encoder).formatChanged(any(), any())

    video.value.callback().onOutputFormatChanged(video.value.codec, mock())
    held.run()

    assertEquals(1, video.value.resets)
  }

  @Test
  fun `a throw of any runtime kind from an output callback goes to the recovery`() {
    newStream()
    doThrow(IllegalArgumentException("pps")).whenever(video.value.encoder).outputAvailable(any(), any(), any())

    video.value.fault()
    held.run()

    assertEquals(1, video.value.resets)
  }

  @Test
  fun `a stop that runs before a pending recovery wins, and a later codec is still recovered`() {
    newStream()
    video.value.fault()

    video.value.encoder.stop(false)
    held.run()

    assertEquals(0, video.value.resets)
    assertEquals(emptyList<Any>(), outcomes())

    video.value.codec = mock()
    video.value.run(video.value.codec)
    video.value.fault()
    held.run()

    assertEquals(1, video.value.resets)
  }

  @Test
  fun `a re-prepare that runs before a pending recovery wins`() {
    newStream()
    video.value.fault()

    // What a scoped re-prepare does to the encoder: stop(false), then a new codec, running.
    video.value.encoder.stop(false)
    video.value.codec = mock()
    video.value.run(video.value.codec)
    held.run()

    assertEquals(0, video.value.resets)
    assertEquals(emptyList<Any>(), outcomes())
  }

  @Test
  fun `a release of the sources before a pending recovery wins`() {
    val stream = newStream()
    video.value.fault()

    stream.set("sourcesRunning", false)
    held.run()

    assertEquals(0, video.value.resets)
    Mockito.verifyNoInteractions(gl)
  }

  @Test
  fun `a late fault from a replaced codec is ignored`() {
    newStream()
    val replaced = video.value.codec
    video.value.fault()
    held.run()

    video.value.fault(from = replaced)

    assertTrue(held.pending.isEmpty())
  }

  @Test
  fun `faults while a recovery is pending count once`() {
    newStream()
    var asked = 0
    video.value.encoder.setEncoderErrorCallback(object : CodecErrorCallback {
      override fun onCodecError(
        type: com.pedro.encoder.utils.CodecUtil.CodecTypeError,
        e: MediaCodec.CodecException,
      ) = Unit

      override fun onEncodeError(
        type: com.pedro.encoder.utils.CodecUtil.CodecTypeError,
        e: IllegalStateException,
      ): Boolean {
        asked++
        return true
      }
    })

    repeat(5) { video.value.fault() }

    assertEquals(1, held.pending.size)
    assertEquals(1, asked)
    held.run()
    assertEquals(1, video.value.resets)
  }

  @Test
  fun `a restart that throws escapes nothing, stops the encoder and is reported`() {
    newStream()
    val failure = IllegalStateException("start() is valid only at Configured state")
    doThrow(failure).whenever(video.value.encoder).reset()
    video.value.fault()

    held.run()

    assertFalse(video.value.encoder.isRunning)
    verify(video.value.encoder).stop(false)
    verify(gl, never()).addMediaCodecSurface(any())
    assertEquals(listOf(RecoveredEncoder.STREAM_VIDEO to EncoderRecoveryOutcome.RESTART_FAILED), outcomes())
    assertEquals(failure, reports.single().restartFailure)
  }

  @Test
  fun `a restart that answers false stops the encoder and is reported`() {
    newStream()
    doAnswer { false }.whenever(record.value.encoder).reset()
    record.value.fault()

    held.run()

    assertFalse(record.value.encoder.isRunning)
    verify(gl, never()).addMediaCodecRecordSurface(any())
    assertEquals(listOf(RecoveredEncoder.RECORD_VIDEO to EncoderRecoveryOutcome.RESTART_FAILED), outcomes())
    assertNull(reports.single().restartFailure)
  }

  @Test
  fun `a graphics layer that throws is reported and escapes nothing`() {
    newStream()
    doThrow(java.util.concurrent.RejectedExecutionException("shut down")).whenever(gl)
      .addMediaCodecSurface(any())
    video.value.fault()

    held.run()

    assertFalse(video.value.encoder.isRunning)
    assertEquals(listOf(RecoveredEncoder.STREAM_VIDEO to EncoderRecoveryOutcome.RESTART_FAILED), outcomes())
  }

  @Test
  fun `past the limit the encoder is stopped, its surface removed and the give-up reported`() {
    newStream()
    repeat(4) {
      video.value.fault()
      held.run()
      nowMs += 1_000
    }

    assertEquals(3, video.value.resets)
    assertFalse(video.value.encoder.isRunning)
    verify(gl, times(4)).removeMediaCodecSurface()
    verify(gl, times(3)).addMediaCodecSurface(any())
    assertEquals(EncoderRecoveryOutcome.GAVE_UP, reports.last().outcome)
  }

  // GPX patch — the 30 s window the tries are counted in, on both sides of its edge.
  @Test
  fun `faults more than 30 seconds apart are each restarted, with no limit`() {
    newStream()
    repeat(8) {
      video.value.fault()
      held.run()
      nowMs += 30_001
    }

    assertEquals(8, video.value.resets)
    assertTrue(video.value.encoder.isRunning)
    assertFalse(reports.any { it.outcome == EncoderRecoveryOutcome.GAVE_UP })
  }

  @Test
  fun `a fault exactly 30 seconds after three others still counts against them`() {
    newStream()
    repeat(3) {
      video.value.fault()
      held.run()
    }
    nowMs += 30_000
    video.value.fault()
    held.run()

    assertEquals(3, video.value.resets)
    assertEquals(EncoderRecoveryOutcome.GAVE_UP, reports.last().outcome)
  }

  // GPX R80 — the window starts at its first fault, so a later fault does not stretch it.
  @Test
  fun `faults 29 seconds apart keep being restarted`() {
    newStream()
    repeat(8) {
      video.value.fault()
      held.run()
      nowMs += 29_000
    }

    assertEquals(8, video.value.resets)
    assertTrue(video.value.encoder.isRunning)
    assertFalse(reports.any { it.outcome == EncoderRecoveryOutcome.GAVE_UP })
  }

  @Test
  fun `the fourth fault within 30 seconds of the first is a give-up`() {
    newStream()
    val start = nowMs
    listOf(0L, 10_000L, 20_000L, 30_000L).forEach {
      nowMs = start + it
      video.value.fault()
      held.run()
    }

    assertEquals(3, video.value.resets)
    assertEquals(EncoderRecoveryOutcome.GAVE_UP, reports.last().outcome)
  }

  @Test
  fun `a fault after the window opens a new one with a count of one`() {
    newStream()
    val start = nowMs
    fun faultAt(offsetMs: Long) {
      nowMs = start + offsetMs
      video.value.fault()
      held.run()
    }
    listOf(0L, 15_000L, 29_000L).forEach(::faultAt)

    // The fault at 31 s opens a second window, which holds the faults at 40 s and 50 s too. The
    // fault at 61 s, 30 s after it opened, is its fourth.
    listOf(31_000L, 40_000L, 50_000L).forEach(::faultAt)
    assertEquals(6, video.value.resets)

    faultAt(61_000L)
    assertEquals(6, video.value.resets)
    assertEquals(EncoderRecoveryOutcome.GAVE_UP, reports.last().outcome)
  }

  // A clock under 30 s is within the window's length of its unset start of zero.
  @Test
  fun `the first fault opens the window even when the clock reads under 30 seconds`() {
    newStream()
    listOf(5_000L, 15_000L, 25_000L, 33_000L).forEach {
      nowMs = it
      video.value.fault()
      held.run()
    }

    assertEquals(3, video.value.resets)
    assertEquals(EncoderRecoveryOutcome.GAVE_UP, reports.last().outcome)
  }

  @Test
  fun `a restart the error callback declines is a give-up`() {
    newStream()
    video.value.encoder.setEncoderErrorCallback(object : CodecErrorCallback {
      override fun onCodecError(
        type: com.pedro.encoder.utils.CodecUtil.CodecTypeError,
        e: MediaCodec.CodecException,
      ) = Unit

      override fun onEncodeError(
        type: com.pedro.encoder.utils.CodecUtil.CodecTypeError,
        e: IllegalStateException,
      ) = false
    })
    video.value.fault()

    held.run()

    assertEquals(0, video.value.resets)
    assertEquals(EncoderRecoveryOutcome.GAVE_UP, reports.single().outcome)
  }

  @Test
  fun `a give-up keeps the timestamp baseline`() {
    newStream()
    video.value.encoder.setBase("presentTimeUs", 42L)
    repeat(4) {
      video.value.fault()
      held.run()
    }

    val field = BaseEncoder::class.java.getDeclaredField("presentTimeUs")
    field.isAccessible = true
    assertEquals(42L, field.get(video.value.encoder))
  }

  @Test
  fun `the codec's own error report goes into the same recovery`() {
    setSdk(34)
    newStream()
    val error = codecException()

    video.value.callback().onError(video.value.codec, error)
    // The buffer callback of the same failure folds into the pending one.
    video.value.fault()

    assertEquals(1, held.pending.size)
    held.run()
    assertEquals(1, video.value.resets)
    assertEquals(error, reports.single().cause)
    verify(gl).addMediaCodecSurface(video.value.surface)
  }

  @Test
  fun `a transient codec error report is ignored`() {
    setSdk(34)
    newStream()

    video.value.callback().onError(video.value.codec, codecException(transient = true))

    assertTrue(held.pending.isEmpty())
  }

  @Test
  fun `a recoverable crash counts against the tries`() {
    setSdk(34)
    newStream()
    val error = codecException(recoverable = true)
    doThrow(error).whenever(video.value.encoder).outputAvailable(any(), any(), any())

    repeat(4) {
      video.value.fault()
      held.run()
    }

    assertEquals(3, video.value.resets)
    assertEquals(EncoderRecoveryOutcome.GAVE_UP, reports.last().outcome)
  }

  @Test
  fun `with no owner the encoder restarts itself where it faulted`() {
    val alone = Rig(VideoEncoder(mock()))

    alone.fault()

    assertEquals(1, alone.resets)
  }

  @Test
  fun `a listener that throws is caught and the next fault is still recovered`() {
    val stream = newStream()
    stream.setEncoderRecoveryListener { throw AssertionError("listener") }
    video.value.fault()
    held.run()

    video.value.fault()
    held.run()

    assertEquals(2, video.value.resets)
  }

  @Test
  fun `a fault after the recovery thread is shut down is caught and does not stay pending`() {
    val stream = newStream()
    val shut = Executors.newSingleThreadExecutor().also { it.shutdown() }
    stream.set("recoveryExecutor", shut)
    video.value.fault()

    stream.set("recoveryExecutor", held)
    video.value.fault()

    assertEquals(1, held.pending.size)
  }

  @Test
  fun `a stop releases a codec whose stop throws`() {
    val encoder = Rig(VideoEncoder(mock()))
    val crashed = encoder.codec
    whenever(crashed.stop()).thenThrow(IllegalStateException("crashed"))

    encoder.encoder.stop(false)

    verify(crashed).release()
  }

  @Test
  fun `a bitrate set while the encoder is stopped is kept`() {
    val encoder = VideoEncoder(mock())

    encoder.setVideoBitrateOnFly(5_000_000)

    assertEquals(5_000_000, encoder.bitRate)
  }

  @Test
  fun `a bitrate set between configure and start reaches the started codec`() {
    setSdk(34)
    val rig = Rig(VideoEncoder(mock()))
    val encoder = rig.encoder
    // Configured, not yet started, and then asked for another bitrate.
    encoder.setBase("running", false)
    encoder.setVideoBitrateOnFly(5_000_000)
    verify(rig.codec, never()).setParameters(any())

    val initCodec = BaseEncoder::class.java.getDeclaredMethod("initCodec")
    initCodec.isAccessible = true
    initCodec.invoke(encoder)

    val order = Mockito.inOrder(rig.codec)
    order.verify(rig.codec).start()
    order.verify(rig.codec).setParameters(any())
    assertEquals(5_000_000, encoder.bitRate)
  }

  @Test
  fun `a record encoder recovery drops a codec claim the replay does not match`() {
    val stream = newStream()
    stream.set("recordCodecPrepared", VideoCodec.H265)
    record.value.fault()

    held.run()

    assertNull(stream.get("recordCodecPrepared"))
  }

  @Test
  fun `sources started after a release get a recovery thread again`() {
    val stream = newStream()
    val shut = Executors.newSingleThreadExecutor().also { it.shutdown() }
    stream.set("recoveryExecutor", shut)
    stream.set("sourcesRunning", false)
    stream.set("streamClock", StreamClock())
    listOf(video.value.encoder, record.value.encoder, audio.value.encoder).forEach {
      Mockito.doNothing().whenever(it).start(Mockito.anyLong())
    }

    val startSources = StreamBase::class.java.getDeclaredMethod("startSources")
    startSources.isAccessible = true
    startSources.invoke(stream)

    val replaced = stream.get("recoveryExecutor") as ExecutorService
    assertFalse(replaced.isShutdown)
    replaced.shutdown()
  }

  @Test
  fun `keyframe and bitrate requests with the codec gone do not throw`() {
    val encoder = VideoEncoder(mock())
    encoder.setBase("running", true)
    encoder.setBase("codec", null)
    val setted = VideoEncoder::class.java.getDeclaredField("spsPpsSetted")
    setted.isAccessible = true
    setted.set(encoder, true)
    val sps = VideoEncoder::class.java.getDeclaredField("oldSps")
    sps.isAccessible = true
    sps.set(encoder, java.nio.ByteBuffer.allocate(4))

    encoder.requestKeyframe()
    encoder.setVideoBitrateOnFly(1_000_000)
  }
}
