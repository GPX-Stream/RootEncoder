package com.pedro.library.base

import com.pedro.encoder.video.VideoEncoder
import com.pedro.library.view.GlStreamInterface
import org.junit.Assert.assertFalse
import org.junit.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * GPX R98 — what preparing one video encoder again in place does to its surface and the encoder, and that a
 * replay which fails stops before the other encoder. The object under test is built as in
 * [StreamBaseTimestampOriginTest].
 */
class StreamBaseReprepareTest {

  private val video = mock<VideoEncoder>()
  private val recordVideo = mock<VideoEncoder>()
  private val gl = mock<GlStreamInterface>()

  private fun newStream(): StreamBase {
    val stream = Mockito.mock(StreamBase::class.java, Mockito.CALLS_REAL_METHODS)
    val surface = mock<android.view.Surface>()
    listOf(video, recordVideo).forEach { encoder ->
      whenever(encoder.inputSurface).thenReturn(surface)
      whenever(encoder.width).thenReturn(1_280)
      whenever(encoder.height).thenReturn(720)
    }
    stream.set("videoEncoder\$delegate", lazyOf(video))
    stream.set("videoEncoderRecord\$delegate", lazyOf(recordVideo))
    stream.set("glInterface", gl)
    stream.set("recordController", mock<com.pedro.library.base.recording.RecordController>())
    stream.set("lifecycleLock", Any())
    stream.set("differentRecordResolution", true)
    // The sources are up, held by a recording, and the stream is stopped.
    stream.set("sourcesRunning", true)
    return stream
  }

  private fun StreamBase.set(name: String, value: Any) {
    val field = StreamBase::class.java.getDeclaredField(name)
    field.isAccessible = true
    field.set(this, value)
  }

  private fun answerPrepare(encoder: VideoEncoder, prepared: Boolean) {
    whenever(
      encoder.prepareVideoEncoder(
        Mockito.anyInt(), Mockito.anyInt(), Mockito.anyInt(), Mockito.anyInt(), Mockito.anyInt(),
        Mockito.anyInt(), any(), Mockito.anyInt(), Mockito.anyInt(),
      ),
    ).thenReturn(prepared)
  }

  @Test
  fun `a stream re-prepare removes the surface, stops, restarts and adds the new surface`() {
    answerPrepare(video, true)

    newStream().applyVideoStreamConfig(1_920, 1_080, 4_000_000)

    val order = Mockito.inOrder(gl, video)
    order.verify(gl).removeMediaCodecSurface()
    order.verify(video).stop(false)
    order.verify(gl).setEncoderSize(1_920, 1_080)
    order.verify(video).restart()
    order.verify(gl).addMediaCodecSurface(any())
    Mockito.verify(gl, Mockito.never()).removeMediaCodecRecordSurface()
  }

  @Test
  fun `a refused prepare leaves the encoder stopped with no surface`() {
    answerPrepare(video, false)

    assertFalse(newStream().applyVideoStreamConfig(1_920, 1_080, 4_000_000))

    Mockito.verify(video).stop(false)
    Mockito.verify(video, Mockito.never()).restart()
    Mockito.verify(gl, Mockito.never()).addMediaCodecSurface(any())
    Mockito.verify(gl, Mockito.never()).setEncoderSize(Mockito.anyInt(), Mockito.anyInt())
  }

  @Test
  fun `a record encoder that will not replay leaves the stream encoder alone`() {
    whenever(recordVideo.reset()).thenReturn(false)

    assertFalse(newStream().resetVideoEncoder())

    Mockito.verify(gl).removeMediaCodecRecordSurface()
    Mockito.verify(gl, Mockito.never()).addMediaCodecRecordSurface(any())
    Mockito.verify(gl, Mockito.never()).removeMediaCodecSurface()
    Mockito.verify(video, Mockito.never()).reset()
  }
}
