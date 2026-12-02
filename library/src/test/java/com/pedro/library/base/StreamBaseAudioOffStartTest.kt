package com.pedro.library.base

import android.media.MediaCodec
import android.view.Surface
import com.pedro.encoder.BaseEncoder
import com.pedro.encoder.audio.AudioEncoder
import com.pedro.encoder.input.sources.audio.AudioSource
import com.pedro.encoder.input.sources.audio.NoAudioSource
import com.pedro.encoder.input.sources.video.VideoSource
import com.pedro.encoder.video.VideoEncoder
import com.pedro.library.base.recording.RecordController
import com.pedro.library.view.GlStreamInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doNothing
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * GPX R74 — a stream with no audio source starts, retries and records.
 *
 * The three encoders are real [BaseEncoder] objects, spied, so the "not prepared yet" check in
 * `BaseEncoder.start(long)` and the prepared flag that `stop()` clears are the real ones. Only what
 * needs a device codec is stood in: the prepare calls (they mark the encoder prepared with a mock
 * codec) and the subclass `start(boolean)`. StreamBase is built without its constructor, as in
 * [StreamBaseEncoderRecoveryTest]. [audioOff] is a [NoAudioSource], which is what the app builds
 * for the "Stream audio off" setting.
 */
class StreamBaseAudioOffStartTest {

  private inner class Rig<T : BaseEncoder>(real: T) {
    val encoder: T = Mockito.spy(real)
    var prepares = 0
    var starts = 0

    fun prepare() {
      prepares++
      encoder.setBase("prepared", true)
      encoder.setBase("codec", mock<MediaCodec>())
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

  private val video = Rig(VideoEncoder(mock()))
  private val record = Rig(VideoEncoder(mock()))
  private val audio = Rig(AudioEncoder(mock()))
  private val surface = mock<Surface>()

  private fun wire(rig: Rig<*>) {
    val encoder = rig.encoder
    when (encoder) {
      is VideoEncoder -> {
        doAnswer { rig.prepare(); true }.whenever(encoder).prepareVideoEncoder()
        doAnswer { rig.starts++ }.whenever(encoder).start(any<Boolean>())
        whenever(encoder.inputSurface).thenReturn(surface)
      }
      is AudioEncoder -> {
        doAnswer { rig.prepare(); true }.whenever(encoder).prepareAudioEncoder()
        doAnswer { rig.prepare(); true }.whenever(encoder).prepareAudioEncoder(any(), any(), any())
        doAnswer { rig.starts++ }.whenever(encoder).start(any<Boolean>())
      }
    }
  }

  /** A stream whose encoders are prepared the way the app prepares them: video always, audio only when asked for. */
  private fun newStream(audioOn: Boolean): StreamBase {
    listOf(video, record, audio).forEach { wire(it) }
    val stream = Mockito.mock(StreamBase::class.java, Mockito.CALLS_REAL_METHODS)
    stream.set("videoEncoder\$delegate", lazyOf(video.encoder))
    stream.set("videoEncoderRecord\$delegate", lazyOf(record.encoder))
    stream.set("audioEncoder\$delegate", lazyOf(audio.encoder))
    stream.set("glInterface", mock<GlStreamInterface>())
    stream.set("videoSource", mock<VideoSource>())
    stream.set("audioSource", if (audioOn) mock<AudioSource>() else mock<NoAudioSource>())
    stream.set("recordController", mock<RecordController>())
    stream.set("lifecycleLock", Any())
    stream.set("videoSourceStartLock", Any())
    stream.set("differentRecordResolution", true)
    stream.set("sourcesRunning", false)
    stream.set("streamClock", StreamClock())
    video.prepare()
    record.prepare()
    if (audioOn) audio.prepare()
    return stream
  }

  private fun failure(block: () -> Unit): RuntimeException {
    try {
      block()
    } catch (e: RuntimeException) {
      return e
    }
    fail("expected the start to throw")
    throw AssertionError()
  }

  @Test
  fun `a start with the audio source off connects without starting an audio encoder`() {
    val stream = newStream(audioOn = false)

    stream.startStream("rtmp://example/live")

    assertTrue(stream.isStreaming)
    assertEquals(1, video.starts)
    assertEquals(1, record.starts)
    assertEquals(0, audio.starts)
  }

  @Test
  fun `a start with the audio source on starts the audio encoder`() {
    val stream = newStream(audioOn = true)

    stream.startStream("rtmp://example/live")

    assertEquals(1, audio.starts)
    assertEquals(1, video.starts)
  }

  @Test
  fun `a real audio encoder that was never prepared still fails the start loudly`() {
    val stream = newStream(audioOn = true)
    audio.encoder.setBase("prepared", false)

    val error = failure { stream.startStream("rtmp://example/live") }

    assertTrue(error.message, error.message!!.contains("not prepared yet"))
    assertFalse(stream.isStreaming)
  }

  @Test
  fun `an encoder nobody prepared is not prepared quietly for the retry`() {
    val stream = newStream(audioOn = true)
    audio.encoder.setBase("prepared", false)
    val before = audio.prepares

    failure { stream.startStream("rtmp://example/live") }
    val second = failure { stream.startStream("rtmp://example/live") }

    assertTrue(second.message, second.message!!.contains("not prepared yet"))
    assertEquals(before, audio.prepares)
  }

  @Test
  fun `a start that fails leaves the encoders prepared so the retry can start`() {
    val stream = newStream(audioOn = false)
    doThrow(IllegalStateException("camera lost")).whenever(stream.glInterfaceForTest()).start()
    failure { stream.startStream("rtmp://example/live") }
    assertTrue("the video encoder is prepared again after the failed start", video.encoder.isPrepared)
    assertTrue(record.encoder.isPrepared)
    doNothing().whenever(stream.glInterfaceForTest()).start()

    stream.startStream("rtmp://example/live")

    assertTrue(stream.isStreaming)
  }

  @Test
  fun `a stop and a second start with audio off keep the audio encoder unprepared and unstarted`() {
    val stream = newStream(audioOn = false)
    stream.startStream("rtmp://example/live")

    stream.stopStream()
    stream.startStream("rtmp://example/live")

    assertEquals("audio is never prepared by the stop's re-prepare", 0, audio.prepares)
    assertEquals(0, audio.starts)
    assertEquals(2, video.starts)
  }

  @Test
  fun `a stop with audio on re-prepares the audio encoder`() {
    val stream = newStream(audioOn = true)
    stream.startStream("rtmp://example/live")
    val before = audio.prepares

    stream.stopStream()

    assertEquals(before + 1, audio.prepares)
  }

  @Test
  fun `a record start with the audio source off starts without an audio encoder`() {
    val stream = newStream(audioOn = false)

    stream.startRecord("/tmp/x.mp4", null, mock())

    assertEquals(1, video.starts)
    assertEquals(0, audio.starts)
  }

  private fun StreamBase.glInterfaceForTest(): GlStreamInterface {
    val field = StreamBase::class.java.getDeclaredField("glInterface")
    field.isAccessible = true
    return field.get(this) as GlStreamInterface
  }
}
