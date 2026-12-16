package com.pedro.encoder

import android.media.MediaCodec
import android.media.MediaFormat
import com.pedro.common.VideoCodec
import com.pedro.encoder.video.GetVideoData
import com.pedro.encoder.video.VideoEncoder
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.nio.ByteBuffer

/** GPX R87 — an H265 csd-0 the parser cannot read gives no parameter sets, not a throw. */
class VideoEncoderCsdTest {

  @Test
  fun `an unreadable h265 csd-0 is not handed on`() {
    val data = mock<GetVideoData>()
    val encoder = VideoEncoder(data)
    encoder.type = VideoCodec.H265
    val format = mock<MediaFormat>()
    whenever(format.getByteBuffer("csd-0")).thenReturn(ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4, 5, 6)))

    encoder.formatChanged(mock<MediaCodec>(), format)

    verify(data, never()).onVideoInfo(any(), anyOrNull(), anyOrNull())
  }
}
