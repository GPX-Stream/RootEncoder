package com.pedro.encoder.video

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.SystemClock
import com.pedro.encoder.BaseEncoder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.MockedStatic
import org.mockito.Mockito
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.nio.ByteBuffer

/**
 * GPX R66 — the video encoder's own output path, [VideoEncoder.checkBuffer], with Surface input.
 *
 * In this package for that method, and in `library` because Mockito is a test dependency there. The
 * start timestamp is written into the encoder directly: start() needs a real MediaCodec.
 */
class VideoEncoderTimestampOriginTest {

  private var nowMs = 0L
  private lateinit var systemClock: MockedStatic<SystemClock>

  private val encoder = VideoEncoder(object : GetVideoData {
    override fun onVideoInfo(sps: ByteBuffer, pps: ByteBuffer?, vps: ByteBuffer?) {}
    override fun getVideoData(videoBuffer: ByteBuffer, info: MediaCodec.BufferInfo) {}
    override fun onVideoFormat(mediaFormat: MediaFormat) {}
  })

  @Before
  fun setUp() {
    // TimeUtils reads this on the JVM, where Build.VERSION.SDK_INT is 0.
    systemClock = Mockito.mockStatic(SystemClock::class.java)
    systemClock.`when`<Long> { SystemClock.elapsedRealtime() }.thenAnswer { nowMs }
    set(VideoEncoder::class.java, "formatVideoEncoder", FormatVideoEncoder.SURFACE)
    set(VideoEncoder::class.java, "spsPpsSetted", true)
  }

  @After
  fun tearDown() {
    systemClock.close()
  }

  private fun set(owner: Class<*>, name: String, value: Any) {
    val field = owner.getDeclaredField(name)
    field.isAccessible = true
    field.set(encoder, value)
  }

  /** The state a start leaves: counting from [startTsUs], which is the origin when one is held. */
  private fun startedFrom(startTsUs: Long, originHeld: Boolean) {
    encoder.setTimestampOriginHeld(originHeld)
    set(BaseEncoder::class.java, "presentTimeUs", startTsUs)
  }

  private class Output(val forwarded: Boolean, val timestampUs: Long)

  /** One buffer stamped [stampUs] by its surface, coming out of the codec at [atUs]. */
  private fun output(stampUs: Long, atUs: Long, flags: Int = 0, bytes: ByteArray = FRAME): Output {
    nowMs = atUs / 1_000
    val info = MediaCodec.BufferInfo()
    info.presentationTimeUs = stampUs
    info.flags = flags
    info.size = bytes.size
    val forwarded = encoder.checkBuffer(ByteBuffer.wrap(bytes), info)
    return Output(forwarded, info.presentationTimeUs)
  }

  @Test
  fun `with an origin, a first output more than a second late is still counted from the origin`() {
    startedFrom(ORIGIN_US, originHeld = true)
    val stamp = ORIGIN_US + HOUR

    val first = output(stampUs = stamp, atUs = stamp + 1_500_000)
    val next = output(stampUs = stamp + 33_000, atUs = stamp + 1_510_000)

    assertTrue(first.forwarded)
    assertEquals(HOUR, first.timestampUs)
    assertEquals(HOUR + 33_000, next.timestampUs)
  }

  @Test
  fun `with an origin, a stamp from another clock is counted from its first frame`() {
    startedFrom(ORIGIN_US, originHeld = true)

    // A media timestamp near zero, as a decoder-fed surface gives.
    val first = output(stampUs = 5_000_000, atUs = ORIGIN_US + HOUR)
    val next = output(stampUs = 5_033_000, atUs = ORIGIN_US + HOUR + 33_000)

    assertEquals(0, first.timestampUs)
    assertEquals(33_000, next.timestampUs)
  }

  @Test
  fun `with an origin, a stamp well ahead of the clock is not taken for the shared clock`() {
    startedFrom(ORIGIN_US, originHeld = true)
    val now = ORIGIN_US + HOUR

    assertEquals(0, output(stampUs = now + 5_000_000, atUs = now).timestampUs)
  }

  @Test
  fun `with no origin, an on-time first output is counted from the start`() {
    val startedAt = ORIGIN_US
    startedFrom(startedAt, originHeld = false)

    assertEquals(40_000, output(stampUs = startedAt + 40_000, atUs = startedAt + 60_000).timestampUs)
  }

  @Test
  fun `with no origin, a late first output is counted from its own frame, as before`() {
    startedFrom(ORIGIN_US, originHeld = false)

    assertEquals(0, output(stampUs = ORIGIN_US + 40_000, atUs = ORIGIN_US + 1_540_000).timestampUs)
  }

  @Test
  fun `with an origin, a first output stamped 0 does not change how the next frame is counted`() {
    startedFrom(ORIGIN_US, originHeld = true)
    val now = ORIGIN_US + HOUR

    // What a codec-config buffer with no frame time looks like to the rebase. It comes out as 0.
    val unstamped = output(stampUs = 0, atUs = now, flags = MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
    val frame = output(stampUs = now, atUs = now + 20_000)

    assertEquals(0, unstamped.timestampUs)
    assertEquals(HOUR, frame.timestampUs)
  }

  @Test
  fun `a restart that keeps the baseline carries on from the origin`() {
    startedFrom(ORIGIN_US, originHeld = true)
    val before = ORIGIN_US + HOUR
    assertEquals(HOUR, output(stampUs = before, atUs = before + 20_000).timestampUs)

    // What the crash recovery (reset) and the scoped re-prepare do around the codec: stop(false), then
    // restart(), whose first step is start(false). restart() itself needs a real MediaCodec.
    encoder.stop(false)
    encoder.start(false)
    // The start timestamp is kept in its own right: the rebase reference alone also carries the output
    // across, until the next start that resets it.
    val startTs = BaseEncoder::class.java.getDeclaredField("presentTimeUs").apply { isAccessible = true }
    assertEquals(ORIGIN_US, startTs.getLong(encoder))
    set(VideoEncoder::class.java, "formatVideoEncoder", FormatVideoEncoder.SURFACE)
    set(VideoEncoder::class.java, "spsPpsSetted", true)

    val after = before + 5_000_000
    assertEquals(HOUR + 5_000_000, output(stampUs = after, atUs = after + 20_000).timestampUs)
  }

  @Test
  fun `a restart whose prepare throws keeps the baseline`() {
    val spied = Mockito.spy(encoder)
    val info = mock<MediaCodecInfo>()
    whenever(info.name).thenReturn("fake.encoder")
    doReturn(info).whenever(spied).chooseEncoder(anyOrNull())
    val startTs = BaseEncoder::class.java.getDeclaredField("presentTimeUs").apply { isAccessible = true }
    startTs.set(spied, ORIGIN_US)

    Mockito.mockStatic(MediaCodec::class.java).use { codecs ->
      codecs.`when`<MediaCodec> { MediaCodec.createByCodecName(Mockito.anyString()) }
        .thenThrow(IllegalStateException("no codec"))
      assertFalse(spied.reset())
    }

    assertFalse(spied.isPrepared)
    assertEquals(ORIGIN_US, startTs.getLong(spied))
  }

  private companion object {
    const val ORIGIN_US = 3_600_000_000L
    const val HOUR = 3_600_000_000L
    val FRAME = byteArrayOf(0, 0, 0, 1, 0x41, 1, 2, 3)
  }
}
