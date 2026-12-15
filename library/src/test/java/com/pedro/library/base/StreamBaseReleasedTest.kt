package com.pedro.library.base

import android.media.MediaCodec
import android.view.Surface
import com.pedro.encoder.BaseEncoder
import com.pedro.encoder.audio.AudioEncoder
import com.pedro.encoder.input.sources.audio.AudioSource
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
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * GPX R83 — a released [StreamBase] refuses every start before it changes anything, and a stop on
 * it does not prepare its encoders again. Built like [StreamBaseAudioOffStartTest]: real encoders,
 * spied, on an instance made without its constructor.
 */
class StreamBaseReleasedTest {

  private inner class Rig<T : BaseEncoder>(real: T) {
    val encoder: T = Mockito.spy(real)
    var prepares = 0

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
  private val videoSource = mock<VideoSource>()
  private val recordController = mock<RecordController>()

  private fun wire(rig: Rig<*>) {
    when (val encoder = rig.encoder) {
      is VideoEncoder -> {
        doAnswer { rig.prepare(); true }.whenever(encoder).prepareVideoEncoder()
        doAnswer { }.whenever(encoder).start(any<Boolean>())
        whenever(encoder.inputSurface).thenReturn(surface)
      }
      is AudioEncoder -> {
        doAnswer { rig.prepare(); true }.whenever(encoder).prepareAudioEncoder()
        doAnswer { rig.prepare(); true }.whenever(encoder).prepareAudioEncoder(any(), any(), any())
        doAnswer { }.whenever(encoder).start(any<Boolean>())
      }
    }
  }

  private fun newStream(): StreamBase {
    listOf(video, record, audio).forEach { wire(it) }
    val stream = Mockito.mock(StreamBase::class.java, Mockito.CALLS_REAL_METHODS)
    stream.set("videoEncoder\$delegate", lazyOf(video.encoder))
    stream.set("videoEncoderRecord\$delegate", lazyOf(record.encoder))
    stream.set("audioEncoder\$delegate", lazyOf(audio.encoder))
    stream.set("glInterface", mock<GlStreamInterface>())
    stream.set("videoSource", videoSource)
    stream.set("audioSource", mock<AudioSource>())
    stream.set("recordController", recordController)
    stream.set("lifecycleLock", Any())
    stream.set("videoSourceStartLock", Any())
    stream.set("differentRecordResolution", true)
    stream.set("sourcesRunning", false)
    stream.set("streamClock", StreamClock())
    listOf(video, record, audio).forEach { it.prepare() }
    return stream
  }

  private fun refusal(block: () -> Unit): StreamReleasedException {
    try {
      block()
    } catch (e: StreamReleasedException) {
      return e
    }
    fail("expected the start to be refused")
    throw AssertionError()
  }

  @Test
  fun `a record start on a released stream is refused before it opens a file or starts a source`() {
    val stream = newStream()
    stream.release()
    Mockito.clearInvocations(videoSource, recordController)

    refusal { stream.startRecord("/tmp/x.ts", null, mock()) }

    verify(recordController, never()).startRecord(any<String>(), any(), any())
    verify(videoSource, never()).start(any())
    verify(videoSource, never()).stop()
    assertFalse(stream.isRecording)
  }

  @Test
  fun `a stream start on a released stream is refused and starts nothing`() {
    val stream = newStream()
    stream.release()
    Mockito.clearInvocations(videoSource)

    refusal { stream.startStream("rtmp://example/live") }

    assertFalse(stream.isStreaming)
    verify(videoSource, never()).start(any())
  }

  @Test
  fun `a preview start and a warm start on a released stream are refused`() {
    val stream = newStream()
    stream.release()
    val valid = mock<Surface> { on { isValid } doAnswer { true } }

    refusal { stream.startPreview(valid, 10, 10) }
    refusal { stream.warmSources() }
    assertFalse(stream.isOnPreview)
  }

  @Test
  fun `a release that begins inside a record start keeps the sources down and the shared camera untouched`() {
    val stream = newStream()
    // The release begins after startRecord's own check, while the controller opens the file.
    doAnswer { stream.set("released", true) }.whenever(recordController).startRecord(any<String>(), any(), any())

    refusal { stream.startRecord("/tmp/x.ts", null, mock()) }

    verify(videoSource, never()).start(any())
    verify(videoSource, never()).stop()
    verify(recordController).stopRecord()
    assertEquals("no encoder was started", 0, Mockito.mockingDetails(video.encoder).invocations.count { it.method.name == "start" })
  }

  @Test
  fun `a stop on a released stream does not prepare its encoders again`() {
    val stream = newStream()
    stream.startRecord("/tmp/x.ts", null, mock())
    whenever(recordController.isRecording()).thenReturn(true)
    stream.set("released", true)
    val before = video.prepares

    val prepared = stream.stopRecord()

    assertFalse("a released stream's encoders are not prepared", prepared)
    assertEquals(before, video.prepares)
  }

  @Test
  fun `a stop on a stream that was not released prepares its encoders again`() {
    val stream = newStream()
    stream.startRecord("/tmp/x.ts", null, mock())
    val before = video.prepares

    assertTrue(stream.stopRecord())
    assertEquals(before + 1, video.prepares)
  }

  @Test
  fun `a preview start a release overtook does not start the camera and stops the graphics it started`() {
    val stream = newStream()
    val gl = mock<GlStreamInterface>()
    stream.set("glInterface", gl)
    // The release begins while the preview start is starting the graphics, before the camera.
    whenever(gl.start()).doAnswer { stream.set("released", true) }
    val valid = mock<Surface> { on { isValid } doAnswer { true } }

    refusal { stream.startPreview(valid, 10, 10) }

    verify(videoSource, never()).start(any())
    verify(gl).stop()
    assertFalse(stream.isOnPreview)
  }
}

